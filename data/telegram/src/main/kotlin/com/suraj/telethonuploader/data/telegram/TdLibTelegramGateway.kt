package com.suraj.telethonuploader.data.telegram

import android.os.Build
import com.suraj.telethonuploader.core.common.AppDispatchers
import com.suraj.telethonuploader.core.common.Formatting
import com.suraj.telethonuploader.core.common.RedactingLogger
import com.suraj.telethonuploader.core.network.ConnectivityObserver
import com.suraj.telethonuploader.core.network.NetworkState
import com.suraj.telethonuploader.core.storage.AppDirectoryProvider
import com.suraj.telethonuploader.core.storage.CredentialStore
import com.suraj.telethonuploader.domain.model.ChannelPermissionStatus
import com.suraj.telethonuploader.domain.model.TargetChannel
import com.suraj.telethonuploader.domain.model.TelegramAccount
import com.suraj.telethonuploader.domain.model.TelegramAuthState
import com.suraj.telethonuploader.domain.model.TelegramCredentials
import com.suraj.telethonuploader.domain.model.TelegramLimits
import com.suraj.telethonuploader.domain.upload.ChannelHistoryMatch
import com.suraj.telethonuploader.domain.upload.TelegramGateway
import com.suraj.telethonuploader.domain.upload.TelegramSendResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.drinkless.tdlib.Client
import org.drinkless.tdlib.TdApi
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Low-level TDLib client abstraction enabling deterministic JVM unit testing without JNI loading.
 */
interface TdClientTransport {
    val updates: SharedFlow<TdApi.Update>
    suspend fun ensureStarted(credentials: TelegramCredentials, tdlibRootDir: File)
    suspend fun <T : TdApi.Object> send(function: TdApi.Function<T>): T
    suspend fun shutdown()
}

@Singleton
class AndroidTdClientTransport @Inject constructor(
    private val dispatchers: AppDispatchers,
    private val logger: RedactingLogger,
) : TdClientTransport {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val startMutex = Mutex()
    private val _updates = MutableSharedFlow<TdApi.Update>(extraBufferCapacity = Channel.UNLIMITED)
    override val updates: SharedFlow<TdApi.Update> = _updates.asSharedFlow()

    @Volatile
    private var nativeClient: Client? = null

    @Volatile
    private var activeCredentials: TelegramCredentials? = null

    @Volatile
    private var activeRootDir: File? = null

    override suspend fun ensureStarted(credentials: TelegramCredentials, tdlibRootDir: File) {
        startMutex.withLock {
            activeCredentials = credentials
            activeRootDir = tdlibRootDir
            if (nativeClient != null) return
            logger.registerSecret(credentials.apiHash)
            runCatching {
                Client.setLogMessageHandler(1) { verbosity, msg ->
                    if (verbosity <= 1 && !msg.isNullOrBlank()) {
                        logger.warn("TDLibNative", msg.trim())
                    }
                }
            }
            runCatching { Client.execute(TdApi.SetLogVerbosityLevel(1)) }
            nativeClient = Client.create(
                { obj ->
                    if (obj is TdApi.Update) {
                        if (obj is TdApi.UpdateAuthorizationState &&
                            obj.authorizationState is TdApi.AuthorizationStateWaitTdlibParameters
                        ) {
                            scope.launch { applyTdlibParameters() }
                        }
                        _updates.tryEmit(obj)
                    }
                },
                { err -> logger.warn("TDLibNative", "Update exception", err) },
                { err -> logger.warn("TDLibNative", "Default exception", err) },
            )
        }
    }

    private suspend fun applyTdlibParameters() {
        val creds = activeCredentials ?: return
        val rootDir = activeRootDir ?: return
        val dbDir = File(rootDir, "db").apply { mkdirs() }
        val filesDir = File(rootDir, "files").apply { mkdirs() }
        runCatching {
            send(
                TdApi.SetTdlibParameters(
                    /* useTestDc = */ false,
                    /* databaseDirectory = */ dbDir.absolutePath,
                    /* filesDirectory = */ filesDir.absolutePath,
                    /* databaseEncryptionKey = */ ByteArray(0),
                    /* useFileDatabase = */ true,
                    /* useChatInfoDatabase = */ true,
                    /* useMessageDatabase = */ true,
                    /* useSecretChats = */ false,
                    /* apiId = */ creds.apiId,
                    /* apiHash = */ creds.apiHash,
                    /* systemLanguageCode = */ "en",
                    /* deviceModel = */ Build.MODEL ?: "Android",
                    /* systemVersion = */ Build.VERSION.RELEASE ?: "Android",
                    /* applicationVersion = */ "1.0.0",
                )
            )
        }.onFailure { err ->
            logger.error("TDLibNative", "Failed applying TDLib parameters", err)
        }
    }

    @Suppress("UNCHECKED_CAST")
    override suspend fun <T : TdApi.Object> send(function: TdApi.Function<T>): T {
        val client = nativeClient
            ?: throw IllegalStateException("TDLib client not started yet")
        val deferred = CompletableDeferred<T>()
        client.send(function) { response ->
            when (response) {
                is TdApi.Error -> {
                    val waitSec = FloodWaitParser.extractWaitSeconds(response.code, response.message)
                    val ex = if (waitSec != null) {
                        TelegramFloodWaitException(waitSec, response.code, response.message.orEmpty())
                    } else {
                        TelegramGatewayException(response.code, response.message ?: "TDLib error ${response.code}")
                    }
                    deferred.completeExceptionally(ex)
                }
                else -> deferred.complete(response as T)
            }
        }
        return deferred.await()
    }

    override suspend fun shutdown() {
        startMutex.withLock {
            val client = nativeClient ?: return
            nativeClient = null
            runCatching { client.send(TdApi.Close(), null, null) }
        }
    }
}

@Singleton
class TdLibTelegramGateway @Inject constructor(
    private val transport: TdClientTransport,
    private val credentialStore: CredentialStore,
    private val directoryProvider: AppDirectoryProvider,
    private val connectivityObserver: ConnectivityObserver,
    private val dispatchers: AppDispatchers,
    private val logger: RedactingLogger,
) : TelegramGateway {

    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val initMutex = Mutex()
    private var updatesCollectorJob: Job? = null
    private var networkSyncJob: Job? = null

    private val _authState = MutableStateFlow<TelegramAuthState>(TelegramAuthState.Unconfigured)
    override val authState: StateFlow<TelegramAuthState> = _authState.asStateFlow()

    @Volatile
    private var cachedAccount: TelegramAccount? = null

    override suspend fun initializeIfConfigured() {
        val creds = credentialStore.loadCredentials()
        if (creds == null || !creds.isValid) {
            _authState.value = TelegramAuthState.Unconfigured
            return
        }
        startTransport(creds)
    }

    override suspend fun saveCredentialsAndInit(credentials: TelegramCredentials) {
        require(credentials.isValid) { "Valid Telegram API ID and 16+ char API Hash required." }
        credentialStore.saveCredentials(credentials)
        startTransport(credentials)
    }

    private suspend fun startTransport(credentials: TelegramCredentials) {
        initMutex.withLock {
            if (_authState.value is TelegramAuthState.Unconfigured ||
                _authState.value is TelegramAuthState.Closed ||
                _authState.value is TelegramAuthState.Error
            ) {
                _authState.value = TelegramAuthState.Initializing
            }
            if (updatesCollectorJob == null) {
                updatesCollectorJob = scope.launch {
                    transport.updates.collect { update ->
                        if (update is TdApi.UpdateAuthorizationState) {
                            handleAuthStateUpdate(update.authorizationState)
                        }
                    }
                }
            }
            transport.ensureStarted(credentials, directoryProvider.tdlibRootDir())
            syncNetworkTypeToTdLib(connectivityObserver.currentState())
            if (networkSyncJob == null) {
                networkSyncJob = scope.launch {
                    connectivityObserver.networkState.collect { state ->
                        syncNetworkTypeToTdLib(state)
                    }
                }
            }
        }
    }

    private suspend fun syncNetworkTypeToTdLib(state: NetworkState) {
        val tdNetworkType: TdApi.NetworkType = when {
            !state.isConnected -> TdApi.NetworkTypeNone()
            state.isWifi || state.isUnmeteredWifi -> TdApi.NetworkTypeWiFi()
            state.isMetered -> TdApi.NetworkTypeMobile()
            else -> TdApi.NetworkTypeOther()
        }
        runCatching { transport.send(TdApi.SetNetworkType(tdNetworkType)) }
    }

    private suspend fun handleAuthStateUpdate(state: TdApi.AuthorizationState) {
        when (state) {
            is TdApi.AuthorizationStateWaitTdlibParameters -> {
                _authState.value = TelegramAuthState.Initializing
            }
            is TdApi.AuthorizationStateWaitPhoneNumber -> {
                cachedAccount = null
                _authState.value = TelegramAuthState.WaitPhoneNumber
            }
            is TdApi.AuthorizationStateWaitCode -> {
                val delivery = state.codeInfo?.type?.javaClass?.simpleName?.removePrefix("AuthenticationCodeType")
                _authState.value = TelegramAuthState.WaitCode(deliveryType = delivery)
            }
            is TdApi.AuthorizationStateWaitPassword -> {
                _authState.value = TelegramAuthState.WaitPassword(
                    hint = state.passwordHint.orEmpty(),
                    recoveryPattern = state.recoveryEmailAddressPattern,
                )
            }
            is TdApi.AuthorizationStateReady -> {
                syncNetworkTypeToTdLib(connectivityObserver.currentState())
                val account = runCatching { fetchCurrentAccount() }.getOrElse {
                    TelegramAccount(
                        userId = 0L,
                        displayName = "Telegram Account",
                        username = null,
                        maskedPhone = "Connected",
                        isPremium = false,
                    )
                }
                cachedAccount = account
                _authState.value = TelegramAuthState.Ready(account)
            }
            is TdApi.AuthorizationStateLoggingOut -> {
                cachedAccount = null
                _authState.value = TelegramAuthState.LoggingOut
            }
            is TdApi.AuthorizationStateClosed -> {
                cachedAccount = null
                _authState.value = TelegramAuthState.Closed
            }
            else -> Unit
        }
    }

    override suspend fun submitPhoneNumber(phone: String) {
        val cleanPhone = phone.trim()
        require(cleanPhone.isNotBlank()) { "Phone number is required" }
        logger.registerSecret(cleanPhone)
        transport.send(TdApi.SetAuthenticationPhoneNumber(cleanPhone, null))
    }

    override suspend fun submitOtpCode(code: String) {
        val cleanCode = code.trim()
        require(cleanCode.isNotBlank()) { "Verification code is required" }
        logger.registerSecret(cleanCode)
        transport.send(TdApi.CheckAuthenticationCode(cleanCode))
    }

    override suspend fun submit2FaPassword(password: String) {
        require(password.isNotEmpty()) { "2FA password is required" }
        logger.registerSecret(password)
        transport.send(TdApi.CheckAuthenticationPassword(password))
    }

    override suspend fun logout() {
        cachedAccount = null
        runCatching { transport.send(TdApi.LogOut()) }
            .onFailure { logger.warn(TAG, "Logout error", it) }
        transport.shutdown()
        // Re-initialize cleanly so WaitPhoneNumber appears if credentials are still stored
        initializeIfConfigured()
    }

    override suspend fun getCurrentAccount(refresh: Boolean): TelegramAccount? {
        if (!refresh && cachedAccount != null) return cachedAccount
        val creds = credentialStore.loadCredentials() ?: return null
        if (_authState.value !is TelegramAuthState.Ready) {
            return null
        }
        return runCatching { fetchCurrentAccount() }.onSuccess { cachedAccount = it }.getOrNull()
    }

    private suspend fun fetchCurrentAccount(): TelegramAccount {
        val user = transport.send(TdApi.GetMe())
        val isPremiumOption = runCatching {
            val opt = transport.send(TdApi.GetOption("is_premium"))
            (opt as? TdApi.OptionValueBoolean)?.value == true
        }.getOrDefault(false)
        val fullName = listOfNotNull(
            user.firstName?.takeIf { it.isNotBlank() },
            user.lastName?.takeIf { it.isNotBlank() },
        ).joinToString(" ").ifBlank { "Telegram User" }
        val username = user.usernames?.editableUsername?.takeIf { it.isNotBlank() }
        user.phoneNumber?.takeIf { it.isNotBlank() }?.let { logger.registerSecret(it) }
        return TelegramAccount(
            userId = user.id,
            displayName = fullName,
            username = username,
            maskedPhone = Formatting.maskPhone(user.phoneNumber),
            isPremium = user.isPremium || isPremiumOption,
        )
    }

    override suspend fun listWritableChannels(): List<TargetChannel> {
        runCatching { transport.send(TdApi.LoadChats(TdApi.ChatListMain(), 100)) }
        val chats = transport.send(TdApi.GetChats(TdApi.ChatListMain(), 100))
        val results = mutableListOf<TargetChannel>()
        for (chatId in chats.chatIds) {
            val chat = runCatching { transport.send(TdApi.GetChat(chatId)) }.getOrNull() ?: continue
            val target = mapChatToTargetChannel(chat) ?: continue
            val perm = runCatching { checkChannelPermission(chat.id) }.getOrNull()
            if (perm?.canPost == true) {
                results += target
            }
        }
        return results.sortedBy { it.title.lowercase() }
    }

    override suspend fun resolveChannel(query: String): TargetChannel {
        val raw = query.trim()
        if (raw.isEmpty()) throw ChannelNotFoundException("Channel identifier is empty")

        // 1. Numeric ID (-100..., negative group ID, or positive channel ID)
        val numericId = raw.toLongOrNull()
        if (numericId != null) {
            val candidates = if (numericId > 0L) {
                listOf(numericId, "-100$numericId".toLong())
            } else {
                listOf(numericId)
            }
            for (candidateId in candidates) {
                val chat = runCatching { transport.send(TdApi.GetChat(candidateId)) }.getOrNull()
                if (chat != null) {
                    return mapChatToTargetChannel(chat)
                        ?: TargetChannel(chat.id, chat.title ?: candidateId.toString(), null, false, false)
                }
            }
            throw ChannelNotFoundException("No accessible Telegram chat matches ID $raw")
        }

        // 2. Public @username
        val normalizedUsername = raw.removePrefix("@").trim()
        if (!raw.contains(' ') && (raw.startsWith("@") || normalizedUsername.matches(Regex("^[A-Za-z0-9_]{4,}$")))) {
            val publicChat = runCatching { transport.send(TdApi.SearchPublicChat(normalizedUsername)) }.getOrNull()
            if (publicChat != null) {
                return mapChatToTargetChannel(publicChat)
                    ?: TargetChannel(publicChat.id, publicChat.title ?: normalizedUsername, normalizedUsername, false, false)
            }
        }

        // 3. Title or subscribed chat lookup (exact case-insensitive check avoiding ambiguity)
        runCatching { transport.send(TdApi.LoadChats(TdApi.ChatListMain(), 100)) }
        val mainChats = runCatching { transport.send(TdApi.GetChats(TdApi.ChatListMain(), 100)).chatIds }.getOrDefault(longArrayOf())
        val searchChats = runCatching { transport.send(TdApi.SearchChats(raw, null, 50)).chatIds }.getOrDefault(longArrayOf())
        val serverChats = runCatching { transport.send(TdApi.SearchChatsOnServer(raw, null, 50)).chatIds }.getOrDefault(longArrayOf())
        val uniqueIds = (mainChats.toList() + searchChats.toList() + serverChats.toList()).distinct()

        val matched = mutableListOf<TargetChannel>()
        for (chatId in uniqueIds) {
            val chat = runCatching { transport.send(TdApi.GetChat(chatId)) }.getOrNull() ?: continue
            val target = mapChatToTargetChannel(chat) ?: continue
            if (target.title.equals(raw, ignoreCase = true) ||
                (!target.username.isNullOrBlank() && target.username.equals(normalizedUsername, ignoreCase = true))
            ) {
                matched += target
            }
        }

        return when {
            matched.isEmpty() -> throw ChannelNotFoundException("No Telegram channel or group matched \"$raw\"")
            matched.size == 1 -> matched.single()
            else -> throw ChannelAmbiguousException(
                "Multiple chats match \"$raw\" (${matched.joinToString { "${it.title} [${it.chatId}]" }}). Use @username or numeric chat ID."
            )
        }
    }

    private suspend fun mapChatToTargetChannel(chat: TdApi.Chat): TargetChannel? {
        return when (val type = chat.type) {
            is TdApi.ChatTypeSupergroup -> {
                val sg = runCatching { transport.send(TdApi.GetSupergroup(type.supergroupId)) }.getOrNull()
                val username = sg?.usernames?.editableUsername?.takeIf { it.isNotBlank() }
                TargetChannel(
                    chatId = chat.id,
                    title = chat.title.orEmpty().ifBlank { "Channel ${chat.id}" },
                    username = username,
                    isChannel = type.isChannel,
                    isSupergroup = true,
                )
            }
            is TdApi.ChatTypeBasicGroup -> TargetChannel(
                chatId = chat.id,
                title = chat.title.orEmpty().ifBlank { "Group ${chat.id}" },
                username = null,
                isChannel = false,
                isSupergroup = false,
            )
            else -> null
        }
    }

    override suspend fun checkChannelPermission(chatId: Long): ChannelPermissionStatus {
        val chat = transport.send(TdApi.GetChat(chatId))
        return when (val type = chat.type) {
            is TdApi.ChatTypeSupergroup -> {
                val sg = transport.send(TdApi.GetSupergroup(type.supergroupId))
                evaluateMemberPermission(
                    status = sg.status,
                    isChannel = type.isChannel,
                    defaultPermissions = chat.permissions,
                )
            }
            is TdApi.ChatTypeBasicGroup -> {
                val bg = transport.send(TdApi.GetBasicGroup(type.basicGroupId))
                evaluateMemberPermission(
                    status = bg.status,
                    isChannel = false,
                    defaultPermissions = chat.permissions,
                )
            }
            else -> ChannelPermissionStatus(
                canPost = false,
                isCreator = false,
                isAdmin = false,
                summary = "Target chat is not a channel or group.",
            )
        }
    }

    override suspend fun findMessageByMarker(
        chatId: Long,
        marker: String,
        limit: Int,
    ): ChannelHistoryMatch? {
        require(marker.isNotBlank()) { "Upload marker cannot be blank" }
        val boundedLimit = limit.coerceIn(1, 100)
        // Must NOT swallow errors silently: engine relies on history lookup errors to abort safely instead of double uploading.
        val found = transport.send(
            TdApi.SearchChatMessages(
                /* chatId = */ chatId,
                /* topicId = */ null,
                /* query = */ marker,
                /* senderId = */ null,
                /* fromMessageId = */ 0L,
                /* offset = */ 0,
                /* limit = */ boundedLimit,
                /* filter = */ TdApi.SearchMessagesFilterEmpty(),
            )
        )
        val history = transport.send(TdApi.GetChatHistory(chatId, 0L, 0, boundedLimit, false))
        val combined = (found.messages.orEmpty().toList() + history.messages.orEmpty().toList())
            .distinctBy { it.id }

        for (message in combined) {
            if (message.sendingState != null || message.id <= 0L) continue
            val text = extractMessageText(message.content)
            if (text.contains(marker)) {
                return ChannelHistoryMatch(
                    messageId = message.id,
                    captionText = text,
                    dateEpochSec = message.date,
                )
            }
        }
        return null
    }

    override suspend fun sendVideo(
        chatId: Long,
        stagedFilePath: String,
        caption: String,
        durationSeconds: Int,
        width: Int,
        height: Int,
        onUploadProgress: (uploadedBytes: Long, totalBytes: Long) -> Unit,
        thumbnailPath: String?,
        thumbnailWidth: Int,
        thumbnailHeight: Int,
    ): TelegramSendResult {
        val stagedFile = File(stagedFilePath)
        require(stagedFile.exists() && stagedFile.isFile) { "Staged video missing: $stagedFilePath" }
        val totalBytes = stagedFile.length()

        val sendResultDeferred = CompletableDeferred<TelegramSendResult>()
        val watchedTempMessageId = AtomicReference<Long?>(null)
        val watchedFileId = AtomicReference<Int?>(null)
        val lastActivityAtMs = AtomicLong(System.currentTimeMillis())

        // Subscribe BEFORE calling SendMessage so fast updates cannot race past subscription.
        val collectorJob = scope.launch {
            transport.updates.collect { update ->
                when (update) {
                    is TdApi.UpdateFile -> {
                        val targetFileId = watchedFileId.get()
                        val file = update.file
                        if (targetFileId != null && file.id == targetFileId) {
                            lastActivityAtMs.set(System.currentTimeMillis())
                            val uploaded = file.remote?.uploadedSize?.coerceAtLeast(0L) ?: 0L
                            val expected = file.size.takeIf { it > 0L } ?: totalBytes
                            onUploadProgress(uploaded.coerceAtMost(expected), expected)
                        }
                    }
                    is TdApi.UpdateMessageSendSucceeded -> {
                        val expectedTempId = watchedTempMessageId.get()
                        if (expectedTempId != null &&
                            update.oldMessageId == expectedTempId &&
                            update.message.chatId == chatId
                        ) {
                            lastActivityAtMs.set(System.currentTimeMillis())
                            if (update.message.id > 0L) {
                                onUploadProgress(totalBytes, totalBytes)
                                sendResultDeferred.complete(
                                    TelegramSendResult(
                                        messageId = update.message.id,
                                        captionSent = caption,
                                    )
                                )
                            } else {
                                sendResultDeferred.completeExceptionally(
                                    TelegramGatewayException(500, "Telegram confirmed message without valid message ID")
                                )
                            }
                        }
                    }
                    is TdApi.UpdateMessageSendFailed -> {
                        val expectedTempId = watchedTempMessageId.get()
                        if (expectedTempId != null && update.oldMessageId == expectedTempId) {
                            val err = update.error
                            val code = err?.code ?: 500
                            val msg = err?.message ?: "TDLib message send failed"
                            val waitSec = FloodWaitParser.extractWaitSeconds(code, msg)
                            val ex = if (waitSec != null) {
                                TelegramFloodWaitException(waitSec, code, msg)
                            } else {
                                TelegramGatewayException(code, msg)
                            }
                            sendResultDeferred.completeExceptionally(ex)
                        }
                    }
                }
            }
        }

        val stallJob = scope.launch {
            while (!sendResultDeferred.isCompleted) {
                delay(STALL_CHECK_INTERVAL_MS)
                val idleMs = System.currentTimeMillis() - lastActivityAtMs.get()
                if (idleMs >= UPLOAD_STALL_TIMEOUT_MS) {
                    sendResultDeferred.completeExceptionally(
                        TelegramUploadStallException(
                            "Telegram upload stalled with no progress for ${idleMs / 1000L}s"
                        )
                    )
                    break
                }
            }
        }

        try {
            val inputThumbnail = thumbnailPath
                ?.takeIf { File(it).exists() && File(it).isFile }
                ?.let { path ->
                    TdApi.InputThumbnail(
                        TdApi.InputFileLocal(path),
                        thumbnailWidth.coerceAtLeast(0),
                        thumbnailHeight.coerceAtLeast(0),
                    )
                }
            val content = TdApi.InputMessageVideo(
                /* video = */ TdApi.InputVideo(
                    /* video = */ TdApi.InputFileLocal(stagedFilePath),
                    /* thumbnail = */ inputThumbnail,
                    /* cover = */ null,
                    /* startTimestamp = */ 0,
                    /* addedStickerFileIds = */ intArrayOf(),
                    /* duration = */ durationSeconds.coerceAtLeast(0),
                    /* width = */ width.coerceAtLeast(0),
                    /* height = */ height.coerceAtLeast(0),
                    /* supportsStreaming = */ true,
                ),
                /* caption = */ TdApi.FormattedText(caption, emptyArray()),
                /* showCaptionAboveMedia = */ false,
                /* selfDestructType = */ null,
                /* hasSpoiler = */ false,
            )

            val provisional = transport.send(
                TdApi.SendMessage(
                    /* chatId = */ chatId,
                    /* topicId = */ null,
                    /* replyTo = */ null,
                    /* options = */ null,
                    /* replyMarkup = */ null,
                    /* inputMessageContent = */ content,
                )
            )
            lastActivityAtMs.set(System.currentTimeMillis())
            watchedTempMessageId.set(provisional.id)
            watchedFileId.set((provisional.content as? TdApi.MessageVideo)?.video?.video?.id)

            if (provisional.sendingState == null && provisional.id > 0L) {
                onUploadProgress(totalBytes, totalBytes)
                return TelegramSendResult(provisional.id, caption)
            }

            if (provisional.sendingState is TdApi.MessageSendingStateFailed) {
                val failed = provisional.sendingState as TdApi.MessageSendingStateFailed
                val code = failed.error?.code ?: 500
                val msg = failed.error?.message ?: "Immediate send failure"
                val waitSec = FloodWaitParser.extractWaitSeconds(code, msg)
                if (waitSec != null) throw TelegramFloodWaitException(waitSec, code, msg)
                throw TelegramGatewayException(code, msg)
            }

            return sendResultDeferred.await()
        } catch (cancel: CancellationException) {
            throw cancel
        } finally {
            stallJob.cancel()
            collectorJob.cancel()
        }
    }

    private fun evaluateMemberPermission(
        status: TdApi.ChatMemberStatus?,
        isChannel: Boolean,
        defaultPermissions: TdApi.ChatPermissions?,
    ): ChannelPermissionStatus = when (status) {
        is TdApi.ChatMemberStatusCreator -> ChannelPermissionStatus(
            canPost = true,
            isCreator = true,
            isAdmin = true,
            summary = "Channel creator (full posting access)",
        )
        is TdApi.ChatMemberStatusAdministrator -> {
            val canPost = if (isChannel) {
                status.rights?.canPostMessages == true
            } else {
                true
            }
            ChannelPermissionStatus(
                canPost = canPost,
                isCreator = false,
                isAdmin = true,
                summary = if (canPost) "Administrator with message posting permission" else "Administrator lacks Post Messages permission",
            )
        }
        is TdApi.ChatMemberStatusMember -> {
            val allowed = !isChannel && (defaultPermissions?.canSendVideos == true || defaultPermissions?.canSendBasicMessages == true)
            ChannelPermissionStatus(
                canPost = allowed,
                isCreator = false,
                isAdmin = false,
                summary = when {
                    isChannel -> "Subscriber only (channels require creator or admin Post Messages permission)"
                    allowed -> "Group member with video send access"
                    else -> "Group permissions disable sending videos"
                },
            )
        }
        is TdApi.ChatMemberStatusRestricted -> {
            val allowed = !isChannel && status.isMember && status.permissions?.canSendVideos == true
            ChannelPermissionStatus(
                canPost = allowed,
                isCreator = false,
                isAdmin = false,
                summary = if (allowed) "Member (videos allowed)" else "Restricted member without video posting rights",
            )
        }
        is TdApi.ChatMemberStatusBanned -> ChannelPermissionStatus(
            canPost = false,
            isCreator = false,
            isAdmin = false,
            summary = "Account is banned from this chat",
        )
        is TdApi.ChatMemberStatusLeft, null -> ChannelPermissionStatus(
            canPost = false,
            isCreator = false,
            isAdmin = false,
            summary = "Account has not joined this channel/group",
        )
        else -> ChannelPermissionStatus(
            canPost = false,
            isCreator = false,
            isAdmin = false,
            summary = "Unable to verify write permission",
        )
    }

    private fun extractMessageText(content: TdApi.MessageContent?): String = when (content) {
        is TdApi.MessageVideo -> content.caption?.text.orEmpty()
        is TdApi.MessageDocument -> content.caption?.text.orEmpty()
        is TdApi.MessageText -> content.text?.text.orEmpty()
        else -> ""
    }

    companion object {
        private const val TAG = "TdLibGateway"
        private const val STALL_CHECK_INTERVAL_MS = 10_000L
        private const val UPLOAD_STALL_TIMEOUT_MS = 300_000L
    }
}
