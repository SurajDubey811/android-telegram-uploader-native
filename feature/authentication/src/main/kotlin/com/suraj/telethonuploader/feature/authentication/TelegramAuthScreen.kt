package com.suraj.telethonuploader.feature.authentication

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.suraj.telethonuploader.core.ui.KeyValueRow
import com.suraj.telethonuploader.core.ui.SectionCard
import com.suraj.telethonuploader.domain.model.TelegramAuthState

@Composable
fun TelegramAuthRoute(
    onContinueToLibrary: () -> Unit,
    viewModel: TelegramAuthViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    TelegramAuthScreen(
        state = state,
        onSaveCredentials = viewModel::saveApiCredentials,
        onSubmitPhone = viewModel::submitPhoneNumber,
        onSubmitOtp = viewModel::submitOtpCode,
        onSubmitPassword = viewModel::submit2FaPassword,
        onLogout = viewModel::logout,
        onResolveChannel = viewModel::resolveChannel,
        onLoadChannels = viewModel::loadWritableChannels,
        onCheckPermission = viewModel::recheckSelectedPermission,
        onContinueToLibrary = onContinueToLibrary,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TelegramAuthScreen(
    state: TelegramAuthUiState,
    onSaveCredentials: (String, String) -> Unit,
    onSubmitPhone: (String) -> Unit,
    onSubmitOtp: (String) -> Unit,
    onSubmitPassword: (String) -> Unit,
    onLogout: () -> Unit,
    onResolveChannel: (String) -> Unit,
    onLoadChannels: () -> Unit,
    onCheckPermission: () -> Unit,
    onContinueToLibrary: () -> Unit = {},
) {
    var apiIdInput by remember { mutableStateOf("") }
    var apiHashInput by remember { mutableStateOf("") }
    var showCredentialEditor by remember { mutableStateOf(false) }
    var phoneInput by remember { mutableStateOf("") }
    var otpInput by remember { mutableStateOf("") }
    var passwordInput by remember { mutableStateOf("") }
    var channelQuery by remember(state.settings.selectedChannelQuery) {
        mutableStateOf(state.settings.selectedChannelQuery)
    }
    val accountConnected = state.authState is TelegramAuthState.Ready
    val channelSelected = state.settings.selectedChannelId != null
    val setupStep = when {
        !accountConnected -> 1
        !channelSelected -> 2
        else -> 2
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            SectionCard(title = "Telegram Setup · Step $setupStep of 2") {
                Text(
                    if (!accountConnected) {
                        "Connect your Telegram account, then choose a channel where you can post."
                    } else if (!channelSelected) {
                        "Your account is connected. Choose a writable channel to continue."
                    } else {
                        "Your account and destination are ready. Continue to choose a video folder."
                    },
                    style = MaterialTheme.typography.bodyMedium,
                )
                LinearProgressIndicator(
                    progress = {
                        when {
                            !accountConnected -> 0.5f
                            !channelSelected -> 0.75f
                            else -> 1f
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                if (accountConnected && channelSelected) {
                    Button(onClick = onContinueToLibrary, modifier = Modifier.fillMaxWidth()) {
                        Text("Continue: Choose Folder")
                    }
                }
            }
        }

        state.message?.let { msg ->
            item {
                ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                    Text(msg, modifier = Modifier.padding(12.dp), color = MaterialTheme.colorScheme.secondary)
                }
            }
        }
        state.error?.let { err ->
            item {
                ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                    Text(err, modifier = Modifier.padding(12.dp), color = MaterialTheme.colorScheme.error)
                }
            }
        }

        if (state.authState is TelegramAuthState.Unconfigured || showCredentialEditor) {
            item {
                SectionCard(title = "Telegram API Credentials (my.telegram.org)") {
                    Text(
                        "Stored exclusively on-device using Android Keystore AES-256 encryption. Never logged or bundled in the APK.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = apiIdInput,
                        onValueChange = { apiIdInput = it.filter { ch -> ch.isDigit() } },
                        label = { Text("API ID") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = apiHashInput,
                        onValueChange = { apiHashInput = it },
                        label = { Text("API Hash") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                showCredentialEditor = false
                                onSaveCredentials(apiIdInput, apiHashInput)
                            },
                            enabled = !state.isBusy,
                        ) {
                            Text("Save & Connect TDLib")
                        }
                        if (showCredentialEditor) {
                            OutlinedButton(onClick = { showCredentialEditor = false }) {
                                Text("Cancel")
                            }
                        }
                    }
                }
            }
        }

        item {
            SectionCard(title = "Telegram Personal Account") {
                when (val auth = state.authState) {
                    TelegramAuthState.Unconfigured -> {
                        Text("Enter API credentials above to sign in with TDLib.", style = MaterialTheme.typography.bodyMedium)
                    }
                    TelegramAuthState.Initializing -> {
                        Text("Initializing TDLib session...", style = MaterialTheme.typography.bodyMedium)
                        CircularProgressIndicator()
                    }
                    TelegramAuthState.WaitPhoneNumber -> {
                        OutlinedTextField(
                            value = phoneInput,
                            onValueChange = { phoneInput = it },
                            label = { Text("Phone Number (+countrycode...)") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { onSubmitPhone(phoneInput) }, enabled = !state.isBusy) {
                                Text("Send Verification Code")
                            }
                            OutlinedButton(onClick = { showCredentialEditor = true }) {
                                Text("Edit API Keys")
                            }
                        }
                    }
                    is TelegramAuthState.WaitCode -> {
                        Text(
                            "Verification code sent${auth.deliveryType?.let { " via $it" } ?: ""}.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        OutlinedTextField(
                            value = otpInput,
                            onValueChange = { otpInput = it },
                            label = { Text("Verification Code (OTP)") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Button(onClick = { onSubmitOtp(otpInput) }, enabled = !state.isBusy) {
                            Text("Verify Code")
                        }
                    }
                    is TelegramAuthState.WaitPassword -> {
                        if (auth.hint.isNotBlank()) {
                            Text("2FA Hint: ${auth.hint}", style = MaterialTheme.typography.bodySmall)
                        }
                        OutlinedTextField(
                            value = passwordInput,
                            onValueChange = { passwordInput = it },
                            label = { Text("Two-Step Verification Password") },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Button(onClick = { onSubmitPassword(passwordInput) }, enabled = !state.isBusy) {
                            Text("Submit 2FA Password")
                        }
                    }
                    is TelegramAuthState.Ready -> {
                        KeyValueRow("Signed In As", auth.account.displayName)
                        KeyValueRow("Username", auth.account.username?.let { "@$it" } ?: "None")
                        KeyValueRow("Phone", auth.account.maskedPhone)
                        KeyValueRow("Telegram Premium", if (auth.account.isPremium) "Yes (4,000 MiB)" else "Standard (2,000 MiB)")
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = onLogout,
                                enabled = !state.isBusy,
                                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                            ) {
                                Text("Log Out")
                            }
                            OutlinedButton(onClick = { showCredentialEditor = true }) {
                                Text("Rotate API Keys")
                            }
                        }
                    }
                    TelegramAuthState.LoggingOut -> Text("Signing out...")
                    TelegramAuthState.Closed -> Text("TDLib session closed.")
                    is TelegramAuthState.Error -> {
                        Text(auth.message, color = MaterialTheme.colorScheme.error)
                        OutlinedButton(onClick = { showCredentialEditor = true }) { Text("Update Credentials") }
                    }
                }
            }
        }

        if (state.authState is TelegramAuthState.Ready) {
            item {
                SectionCard(title = "Target Channel & Write Permissions") {
                    OutlinedTextField(
                        value = channelQuery,
                        onValueChange = { channelQuery = it },
                        label = { Text("@username, Numeric ID (-100...), or Exact Title") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Button(onClick = { onResolveChannel(channelQuery) }, enabled = !state.isBusy && channelQuery.isNotBlank()) {
                            Text("Resolve & Select")
                        }
                        FilledTonalButton(onClick = onLoadChannels, enabled = !state.isBusy) {
                            Text("List Writable Channels")
                        }
                        if (state.settings.selectedChannelId != null) {
                            OutlinedButton(onClick = onCheckPermission, enabled = !state.isBusy) {
                                Text("Check Permissions")
                            }
                        }
                    }

                    state.settings.selectedChannelId?.let { id ->
                        KeyValueRow("Active Channel", state.settings.selectedChannelTitle ?: id.toString())
                        KeyValueRow("Chat ID", id.toString())
                    }
                    state.permissionStatus?.let { perm ->
                        Text(
                            text = "${if (perm.canPost) "Allowed" else "Blocked"}: ${perm.summary}",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (perm.canPost) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }

            items(state.writableChannels, key = { it.chatId }) { channel ->
                ElevatedCard(
                    onClick = {
                        val ref = channel.username?.let { "@$it" } ?: channel.chatId.toString()
                        channelQuery = ref
                        onResolveChannel(ref)
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text(channel.title, style = MaterialTheme.typography.titleSmall)
                        Text(
                            "${channel.username?.let { "@$it" } ?: "Private"} • ID ${channel.chatId}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}
