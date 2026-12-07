package com.suraj.telethonuploader.core.storage

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.suraj.telethonuploader.core.common.RedactingLogger
import com.suraj.telethonuploader.domain.model.TelegramCredentials
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

interface CredentialStore {
    fun saveCredentials(credentials: TelegramCredentials)
    fun loadCredentials(): TelegramCredentials?
    fun clearCredentials()
}

@Singleton
class EncryptedCredentialStore @Inject constructor(
    @ApplicationContext private val context: Context,
    private val logger: RedactingLogger,
) : CredentialStore {
    private val prefs: SharedPreferences by lazy {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            context,
            PREFS_FILE_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }

    override fun saveCredentials(credentials: TelegramCredentials) {
        require(credentials.isValid) { "Invalid Telegram API credentials" }
        logger.registerSecret(credentials.apiHash)
        logger.registerSecret(credentials.apiId.toString())
        prefs.edit()
            .putInt(KEY_API_ID, credentials.apiId)
            .putString(KEY_API_HASH, credentials.apiHash.trim())
            .apply()
    }

    override fun loadCredentials(): TelegramCredentials? {
        return runCatching {
            val apiId = prefs.getInt(KEY_API_ID, 0)
            val apiHash = prefs.getString(KEY_API_HASH, null).orEmpty().trim()
            val creds = TelegramCredentials(apiId = apiId, apiHash = apiHash)
            if (creds.isValid) {
                logger.registerSecret(creds.apiHash)
                logger.registerSecret(creds.apiId.toString())
                creds
            } else {
                null
            }
        }.onFailure { err ->
            logger.error(TAG, "Failed reading encrypted credentials; clearing corrupted entry", err)
            runCatching { clearCredentials() }
        }.getOrNull()
    }

    override fun clearCredentials() {
        prefs.edit().remove(KEY_API_ID).remove(KEY_API_HASH).apply()
    }

    companion object {
        private const val TAG = "CredentialStore"
        private const val PREFS_FILE_NAME = "telegram_credentials_encrypted"
        private const val KEY_API_ID = "api_id"
        private const val KEY_API_HASH = "api_hash"
    }
}
