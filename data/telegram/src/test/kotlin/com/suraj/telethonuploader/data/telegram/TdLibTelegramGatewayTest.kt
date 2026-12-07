package com.suraj.telethonuploader.data.telegram

import com.suraj.telethonuploader.core.common.AppDispatchers
import com.suraj.telethonuploader.core.common.Clock
import com.suraj.telethonuploader.core.common.RedactingLogger
import com.suraj.telethonuploader.core.network.ConnectivityObserver
import com.suraj.telethonuploader.core.network.NetworkState
import com.suraj.telethonuploader.core.storage.AppDirectoryProvider
import com.suraj.telethonuploader.core.storage.CredentialStore
import com.suraj.telethonuploader.domain.model.TelegramAuthState
import com.suraj.telethonuploader.domain.model.TelegramCredentials
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.drinkless.tdlib.TdApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.junit.runner.RunWith
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TdLibTelegramGatewayTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var logger: RedactingLogger
    private lateinit var transport: FakeTdClientTransport
    private lateinit var credStore: InMemoryCredentialStore
    private lateinit var connectivityObserver: FakeConnectivityObserver
    private lateinit var gateway: TdLibTelegramGateway

    @Before
    fun setup() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        logger = RedactingLogger(object : Clock { override fun nowMs(): Long = 1000L })
        transport = FakeTdClientTransport()
        credStore = InMemoryCredentialStore()
        connectivityObserver = FakeConnectivityObserver()
        gateway = TdLibTelegramGateway(
            transport = transport,
            credentialStore = credStore,
            directoryProvider = AppDirectoryProvider(context),
            connectivityObserver = connectivityObserver,
            dispatchers = AppDispatchers(Dispatchers.IO, Dispatchers.Default, Dispatchers.Main),
            logger = logger,
        )
    }

    @Test
    fun parsesAllFloodWaitFormats() {
        assertEquals(42L, FloodWaitParser.extractWaitSeconds(429, "FLOOD_WAIT_42"))
        assertEquals(18L, FloodWaitParser.extractWaitSeconds(429, "Too Many Requests: retry after 18"))
        assertEquals(65L, FloodWaitParser.extractWaitSeconds(420, "A wait of 65 seconds is required"))
        assertNull(FloodWaitParser.extractWaitSeconds(403, "CHAT_WRITE_FORBIDDEN"))
    }

    @Test
    fun authFlowTransitionsOtpTo2FaToReadyWithSecretRedaction() = runTest {
        gateway.saveCredentialsAndInit(TelegramCredentials(123456, "0123456789abcdef0123456789abcdef"))
        assertTrue(transport.started)

        transport.emit(TdApi.UpdateAuthorizationState(TdApi.AuthorizationStateWaitPhoneNumber()))
        waitUntil { gateway.authState.value is TelegramAuthState.WaitPhoneNumber }

        gateway.submitPhoneNumber("+15551112222")
        transport.emit(TdApi.UpdateAuthorizationState(TdApi.AuthorizationStateWaitCode(null)))
        waitUntil { gateway.authState.value is TelegramAuthState.WaitCode }

        gateway.submitOtpCode("98765")
        transport.emit(
            TdApi.UpdateAuthorizationState(
                TdApi.AuthorizationStateWaitPassword("pet name", false, false, null)
            )
        )
        waitUntil { gateway.authState.value is TelegramAuthState.WaitPassword }
        assertEquals("pet name", (gateway.authState.value as TelegramAuthState.WaitPassword).hint)

        gateway.submit2FaPassword("SuperSecret2FA")
        transport.nextGetMe = TdApi.User().apply {
            id = 999L
            firstName = "Suraj"
            lastName = ""
            phoneNumber = "+15551112222"
            isPremium = true
        }
        transport.emit(TdApi.UpdateAuthorizationState(TdApi.AuthorizationStateReady()))
        waitUntil { gateway.authState.value is TelegramAuthState.Ready }

        val ready = gateway.authState.value as TelegramAuthState.Ready
        assertEquals("Suraj", ready.account.displayName)
        assertTrue(ready.account.isPremium)
        assertEquals("********2222", ready.account.maskedPhone)

        // Ensure redactor hides secrets
        val redacted = logger.redact("hash=0123456789abcdef0123456789abcdef phone=+15551112222 pass=SuperSecret2FA")
        assertFalse(redacted.contains("0123456789abcdef"))
        assertFalse(redacted.contains("SuperSecret2FA"))
    }

    @Test
    fun syncsConnectivityObserverChangesToTdLibSetNetworkType() = runTest {
        connectivityObserver.stateFlow.value = NetworkState(
            isConnected = true,
            isUnmeteredWifi = true,
            isWifi = true,
            description = "Wi-Fi (Unmetered)",
        )
        gateway.saveCredentialsAndInit(TelegramCredentials(123456, "0123456789abcdef0123456789abcdef"))
        waitUntil { transport.sentNetworkTypes.any { it is TdApi.NetworkTypeWiFi } }

        connectivityObserver.stateFlow.value = NetworkState(
            isConnected = true,
            isUnmeteredWifi = false,
            isWifi = false,
            isMetered = true,
            description = "Cellular",
        )
        waitUntil { transport.sentNetworkTypes.any { it is TdApi.NetworkTypeMobile } }

        connectivityObserver.stateFlow.value = NetworkState(isConnected = false, description = "Offline")
        waitUntil { transport.sentNetworkTypes.any { it is TdApi.NetworkTypeNone } }
    }

    @Test
    fun resolvesChannelsAndChecksPermissionsSafely() = runTest {
        val channelChat = TdApi.Chat().apply {
            id = -100777888L
            title = "My Uploads"
            type = TdApi.ChatTypeSupergroup(777888L, true)
        }
        val adminRights = TdApi.ChatAdministratorRights().apply { canPostMessages = true }
        transport.chatsById[-100777888L] = channelChat
        transport.supergroupsById[777888L] = TdApi.Supergroup().apply {
            id = 777888L
            isChannel = true
            status = TdApi.ChatMemberStatusAdministrator(false, adminRights)
            usernames = TdApi.Usernames().apply { editableUsername = "my_uploads" }
        }
        transport.publicChats["my_uploads"] = channelChat

        val byUsername = gateway.resolveChannel("@my_uploads")
        assertEquals(-100777888L, byUsername.chatId)

        val byId = gateway.resolveChannel("777888")
        assertEquals(-100777888L, byId.chatId)

        val permOk = gateway.checkChannelPermission(-100777888L)
        assertTrue(permOk.canPost)
        assertTrue(permOk.isAdmin)

        // Disable post messages permission
        transport.supergroupsById[777888L] = TdApi.Supergroup().apply {
            id = 777888L
            isChannel = true
            status = TdApi.ChatMemberStatusAdministrator(false, TdApi.ChatAdministratorRights().apply { canPostMessages = false })
        }
        val permDenied = gateway.checkChannelPermission(-100777888L)
        assertFalse(permDenied.canPost)
    }

    @Test
    fun sendVideoWaitsForUpdateMessageSendSucceededInsteadOfProvisionalId() = runTest {
        val staged = tempFolder.newFile("video.mp4").apply { writeBytes(ByteArray(2048)) }
        val progressEvents = mutableListOf<Pair<Long, Long>>()

        transport.onSendMessage = { req ->
            val videoFile = TdApi.File(55, 2048L, 2048L, TdApi.LocalFile(), TdApi.RemoteFile())
            val msg = TdApi.Message().apply {
                id = 1001L // Provisional ID!
                chatId = req.chatId
                sendingState = TdApi.MessageSendingStatePending(1)
                content = TdApi.MessageVideo().apply {
                    video = TdApi.Video().apply { video = videoFile }
                }
            }
            // Schedule UpdateFile + final UpdateMessageSendSucceeded
            launch(Dispatchers.Default) {
                transport.emit(
                    TdApi.UpdateFile(
                        TdApi.File(55, 2048L, 2048L, TdApi.LocalFile(), TdApi.RemoteFile("r1", "u1", true, false, 1024L))
                    )
                )
                val finalMsg = TdApi.Message().apply {
                    id = 99000123L // Confirmed server ID!
                    chatId = req.chatId
                    sendingState = null
                }
                transport.emit(TdApi.UpdateMessageSendSucceeded(finalMsg, 1001L))
            }
            msg
        }

        val result = gateway.sendVideo(
            chatId = -100777888L,
            stagedFilePath = staged.absolutePath,
            caption = "video.mp4\n[vid:abc123]",
            durationSeconds = 12,
            width = 1920,
            height = 1080,
            onUploadProgress = { up, tot -> progressEvents += (up to tot) },
        )

        assertEquals(99000123L, result.messageId)
        assertTrue(progressEvents.any { it.first == 1024L && it.second == 2048L })
    }

    @Test
    fun findMessageByMarkerMatchesCaptionAndPropagatesHistoryFailure() = runTest {
        transport.chatHistoryMessages = arrayOf(
            TdApi.Message().apply {
                id = 8888L
                chatId = -1001L
                sendingState = null
                date = 1_700_000_000
                content = TdApi.MessageVideo().apply {
                    caption = TdApi.FormattedText("clip.mp4\n[vid:deadbeef12345678]", emptyArray())
                }
            }
        )
        val match = gateway.findMessageByMarker(-1001L, "[vid:deadbeef12345678]")
        assertNotNull(match)
        assertEquals(8888L, match!!.messageId)

        // When channel lookup fails, error MUST propagate so engine refuses blind re-upload
        transport.failHistoryWith = TelegramGatewayException(500, "Connection lost")
        var threw = false
        try {
            gateway.findMessageByMarker(-1001L, "[vid:deadbeef12345678]")
        } catch (_: TelegramGatewayException) {
            threw = true
        }
        assertTrue(threw)
    }

    private suspend fun waitUntil(predicate: () -> Boolean) {
        repeat(50) {
            if (predicate()) return
            kotlinx.coroutines.withContext(Dispatchers.Default) {
                kotlinx.coroutines.delay(20)
            }
        }
        assertTrue("Condition timed out", predicate())
    }
}

private class InMemoryCredentialStore : CredentialStore {
    private var saved: TelegramCredentials? = null
    override fun saveCredentials(credentials: TelegramCredentials) { saved = credentials }
    override fun loadCredentials(): TelegramCredentials? = saved
    override fun clearCredentials() { saved = null }
}

private class FakeTdClientTransport : TdClientTransport {
    private val _updates = MutableSharedFlow<TdApi.Update>(extraBufferCapacity = Channel.UNLIMITED)
    override val updates: SharedFlow<TdApi.Update> = _updates.asSharedFlow()

    var started = false
    var nextGetMe: TdApi.User = TdApi.User()
    val chatsById = mutableMapOf<Long, TdApi.Chat>()
    val supergroupsById = mutableMapOf<Long, TdApi.Supergroup>()
    val publicChats = mutableMapOf<String, TdApi.Chat>()
    var chatHistoryMessages: Array<TdApi.Message> = emptyArray()
    var failHistoryWith: Throwable? = null
    var onSendMessage: (suspend (TdApi.SendMessage) -> TdApi.Message)? = null
    val sentNetworkTypes = CopyOnWriteArrayList<TdApi.NetworkType>()

    suspend fun emit(update: TdApi.Update) {
        _updates.emit(update)
    }

    override suspend fun ensureStarted(credentials: TelegramCredentials, tdlibRootDir: File) {
        started = true
    }

    @Suppress("UNCHECKED_CAST")
    override suspend fun <T : TdApi.Object> send(function: TdApi.Function<T>): T {
        return when (function) {
            is TdApi.SetAuthenticationPhoneNumber -> TdApi.Ok() as T
            is TdApi.CheckAuthenticationCode -> TdApi.Ok() as T
            is TdApi.CheckAuthenticationPassword -> TdApi.Ok() as T
            is TdApi.GetMe -> nextGetMe as T
            is TdApi.GetOption -> TdApi.OptionValueBoolean(nextGetMe.isPremium) as T
            is TdApi.GetChat -> (chatsById[function.chatId] ?: throw TelegramGatewayException(404, "Chat not found")) as T
            is TdApi.GetSupergroup -> (supergroupsById[function.supergroupId] ?: throw TelegramGatewayException(404, "Supergroup not found")) as T
            is TdApi.SearchPublicChat -> (publicChats[function.username] ?: throw TelegramGatewayException(404, "Not found")) as T
            is TdApi.SearchChatMessages -> {
                failHistoryWith?.let { throw it }
                TdApi.FoundChatMessages(chatHistoryMessages.size, chatHistoryMessages, 0L) as T
            }
            is TdApi.GetChatHistory -> {
                failHistoryWith?.let { throw it }
                TdApi.Messages(chatHistoryMessages.size, chatHistoryMessages) as T
            }
            is TdApi.SendMessage -> (onSendMessage?.invoke(function) ?: throw IllegalStateException("No handler")) as T
            is TdApi.SetNetworkType -> {
                sentNetworkTypes += function.type
                TdApi.Ok() as T
            }
            else -> TdApi.Ok() as T
        }
    }

    override suspend fun shutdown() {
        started = false
    }
}

private class FakeConnectivityObserver : ConnectivityObserver {
    val stateFlow = MutableStateFlow(NetworkState(isConnected = true, isUnmeteredWifi = true, isWifi = true, description = "Wi-Fi"))
    override val networkState: StateFlow<NetworkState> = stateFlow.asStateFlow()
    override fun currentState(): NetworkState = stateFlow.value
}
