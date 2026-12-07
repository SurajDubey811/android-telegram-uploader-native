package com.suraj.telethonuploader.feature.authentication

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.suraj.telethonuploader.data.repository.AuthRepository
import com.suraj.telethonuploader.data.repository.SettingsRepository
import com.suraj.telethonuploader.domain.model.ChannelPermissionStatus
import com.suraj.telethonuploader.domain.model.TargetChannel
import com.suraj.telethonuploader.domain.model.TelegramAuthState
import com.suraj.telethonuploader.domain.model.UploadSettings
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

data class TelegramAuthUiState(
    val authState: TelegramAuthState = TelegramAuthState.Unconfigured,
    val settings: UploadSettings = UploadSettings(),
    val writableChannels: List<TargetChannel> = emptyList(),
    val permissionStatus: ChannelPermissionStatus? = null,
    val isBusy: Boolean = false,
    val message: String? = null,
    val error: String? = null,
)

@HiltViewModel
class TelegramAuthViewModel @Inject constructor(
    private val authRepository: AuthRepository,
    settingsRepository: SettingsRepository,
) : ViewModel() {

    private val channelsFlow = MutableStateFlow<List<TargetChannel>>(emptyList())
    private val permissionFlow = MutableStateFlow<ChannelPermissionStatus?>(null)
    private val busyFlow = MutableStateFlow(false)
    private val msgFlow = MutableStateFlow<String?>(null)
    private val errFlow = MutableStateFlow<String?>(null)

    val uiState: StateFlow<TelegramAuthUiState> = combine(
        authRepository.authState,
        settingsRepository.settingsFlow,
        channelsFlow,
        permissionFlow,
        combine(busyFlow, msgFlow, errFlow) { b, m, e -> Triple(b, m, e) },
    ) { auth, settings, channels, perm, extra ->
        TelegramAuthUiState(
            authState = auth,
            settings = settings,
            writableChannels = channels,
            permissionStatus = perm,
            isBusy = extra.first,
            message = extra.second,
            error = extra.third,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = TelegramAuthUiState(),
    )

    fun saveApiCredentials(apiIdRaw: String, apiHash: String) {
        val apiId = apiIdRaw.trim().toIntOrNull()
        if (apiId == null || apiId <= 0 || apiHash.trim().length < 16) {
            errFlow.value = "Enter numeric API ID and valid API Hash from my.telegram.org."
            return
        }
        runAuthAction {
            authRepository.saveCredentialsAndInit(apiId, apiHash)
            msgFlow.value = "Encrypted API credentials saved. Waiting for TDLib..."
        }
    }

    fun submitPhoneNumber(phone: String) = runAuthAction {
        authRepository.submitPhoneNumber(phone)
        msgFlow.value = "Verification code requested."
    }

    fun submitOtpCode(code: String) = runAuthAction {
        authRepository.submitOtpCode(code)
    }

    fun submit2FaPassword(password: String) = runAuthAction {
        authRepository.submit2FaPassword(password)
    }

    fun logout() = runAuthAction {
        authRepository.logout()
        permissionFlow.value = null
        channelsFlow.value = emptyList()
        msgFlow.value = "Logged out of Telegram session safely."
    }

    fun resolveChannel(query: String) = runAuthAction {
        val (channel, permission) = authRepository.resolveAndSelectChannel(query)
        permissionFlow.value = permission
        msgFlow.value = "Selected ${channel.title} (${channel.chatId})"
    }

    fun loadWritableChannels() = runAuthAction {
        val channels = authRepository.listWritableChannels()
        channelsFlow.value = channels
        msgFlow.value = "Found ${channels.size} writable channel/group(s)."
    }

    fun recheckSelectedPermission() {
        val chatId = uiState.value.settings.selectedChannelId ?: return
        runAuthAction {
            permissionFlow.value = authRepository.checkChannelPermission(chatId)
        }
    }

    private fun runAuthAction(block: suspend () -> Unit) {
        viewModelScope.launch {
            busyFlow.value = true
            errFlow.value = null
            runCatching { block() }
                .onFailure { errFlow.value = it.message ?: "Telegram operation failed" }
            busyFlow.value = false
        }
    }
}
