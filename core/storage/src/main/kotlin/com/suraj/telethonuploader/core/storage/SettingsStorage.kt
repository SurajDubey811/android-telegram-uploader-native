package com.suraj.telethonuploader.core.storage

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.suraj.telethonuploader.domain.model.CaptionStyle
import com.suraj.telethonuploader.domain.model.QueueSortOrder
import com.suraj.telethonuploader.domain.model.ThemeMode
import com.suraj.telethonuploader.domain.model.UploadSettings
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(name = "uploader_settings")

@Singleton
class SettingsStorage @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    val settingsFlow: Flow<UploadSettings> = context.settingsDataStore.data.map { prefs ->
        val premiumOverrideRaw = prefs[KEY_PREMIUM_OVERRIDE] ?: -1
        UploadSettings(
            maxRetries = prefs[KEY_MAX_RETRIES] ?: 5,
            baseRetryDelayMs = prefs[KEY_BASE_RETRY_DELAY_MS] ?: 2_000L,
            maxRetryDelayMs = prefs[KEY_MAX_RETRY_DELAY_MS] ?: 120_000L,
            wifiOnly = prefs[KEY_WIFI_ONLY] ?: false,
            requireCharging = prefs[KEY_REQUIRE_CHARGING] ?: false,
            autoResumeOnNetworkRecovery = prefs[KEY_AUTO_RESUME_RECOVERY] ?: false,
            deduplicateByContentHash = prefs[KEY_DEDUP_CONTENT_HASH] ?: true,
            forcePremiumOverride = when (premiumOverrideRaw) {
                1 -> true
                0 -> false
                else -> null
            },
            maxStagingCapBytes = prefs[KEY_MAX_STAGING_CAP_BYTES] ?: (4L * 1024L * 1024L * 1024L),
            selectedChannelQuery = prefs[KEY_CHANNEL_QUERY].orEmpty(),
            selectedChannelId = prefs[KEY_CHANNEL_ID],
            selectedChannelTitle = prefs[KEY_CHANNEL_TITLE],
            themeMode = runCatching {
                ThemeMode.valueOf(prefs[KEY_THEME_MODE] ?: ThemeMode.SYSTEM.name)
            }.getOrDefault(ThemeMode.SYSTEM),
            floodWaitMaxSeconds = prefs[KEY_FLOOD_WAIT_MAX_SECONDS] ?: 3_600L,
            deleteSourceAfterUpload = prefs[KEY_DELETE_SOURCE_AFTER_UPLOAD] ?: false,
            queueSortOrder = runCatching {
                QueueSortOrder.valueOf(prefs[KEY_QUEUE_SORT_ORDER] ?: QueueSortOrder.DEFAULT_OLDEST_FIRST.name)
            }.getOrDefault(QueueSortOrder.DEFAULT_OLDEST_FIRST),
            captionStyle = runCatching {
                CaptionStyle.valueOf(prefs[KEY_CAPTION_STYLE] ?: CaptionStyle.FILENAME_AND_MARKER.name)
            }.getOrDefault(CaptionStyle.FILENAME_AND_MARKER),
        )
    }

    suspend fun getCurrentSettings(): UploadSettings = settingsFlow.first()

    suspend fun updateSettings(transform: (UploadSettings) -> UploadSettings) {
        val current = getCurrentSettings()
        val next = transform(current)
        context.settingsDataStore.edit { prefs ->
            prefs[KEY_MAX_RETRIES] = next.maxRetries.coerceIn(0, 20)
            prefs[KEY_BASE_RETRY_DELAY_MS] = next.baseRetryDelayMs.coerceIn(500L, 60_000L)
            prefs[KEY_MAX_RETRY_DELAY_MS] = next.maxRetryDelayMs.coerceIn(2_000L, 600_000L)
            prefs[KEY_WIFI_ONLY] = next.wifiOnly
            prefs[KEY_REQUIRE_CHARGING] = next.requireCharging
            prefs[KEY_AUTO_RESUME_RECOVERY] = next.autoResumeOnNetworkRecovery
            prefs[KEY_DEDUP_CONTENT_HASH] = next.deduplicateByContentHash
            prefs[KEY_PREMIUM_OVERRIDE] = when (next.forcePremiumOverride) {
                true -> 1
                false -> 0
                null -> -1
            }
            prefs[KEY_MAX_STAGING_CAP_BYTES] = next.maxStagingCapBytes.coerceAtLeast(512L * 1024L * 1024L)
            prefs[KEY_CHANNEL_QUERY] = next.selectedChannelQuery
            if (next.selectedChannelId != null) {
                prefs[KEY_CHANNEL_ID] = next.selectedChannelId!!
            } else {
                prefs.remove(KEY_CHANNEL_ID)
            }
            if (!next.selectedChannelTitle.isNullOrBlank()) {
                prefs[KEY_CHANNEL_TITLE] = next.selectedChannelTitle!!
            } else {
                prefs.remove(KEY_CHANNEL_TITLE)
            }
            prefs[KEY_THEME_MODE] = next.themeMode.name
            prefs[KEY_FLOOD_WAIT_MAX_SECONDS] = next.floodWaitMaxSeconds.coerceIn(60L, 86_400L)
            prefs[KEY_DELETE_SOURCE_AFTER_UPLOAD] = next.deleteSourceAfterUpload
            prefs[KEY_QUEUE_SORT_ORDER] = next.queueSortOrder.name
            prefs[KEY_CAPTION_STYLE] = next.captionStyle.name
        }
    }

    companion object {
        private val KEY_MAX_RETRIES = intPreferencesKey("max_retries")
        private val KEY_BASE_RETRY_DELAY_MS = longPreferencesKey("base_retry_delay_ms")
        private val KEY_MAX_RETRY_DELAY_MS = longPreferencesKey("max_retry_delay_ms")
        private val KEY_WIFI_ONLY = booleanPreferencesKey("wifi_only")
        private val KEY_REQUIRE_CHARGING = booleanPreferencesKey("require_charging")
        private val KEY_AUTO_RESUME_RECOVERY = booleanPreferencesKey("auto_resume_recovery")
        private val KEY_DEDUP_CONTENT_HASH = booleanPreferencesKey("dedup_content_hash")
        private val KEY_PREMIUM_OVERRIDE = intPreferencesKey("premium_override")
        private val KEY_MAX_STAGING_CAP_BYTES = longPreferencesKey("max_staging_cap_bytes")
        private val KEY_CHANNEL_QUERY = stringPreferencesKey("selected_channel_query")
        private val KEY_CHANNEL_ID = longPreferencesKey("selected_channel_id")
        private val KEY_CHANNEL_TITLE = stringPreferencesKey("selected_channel_title")
        private val KEY_THEME_MODE = stringPreferencesKey("theme_mode")
        private val KEY_FLOOD_WAIT_MAX_SECONDS = longPreferencesKey("flood_wait_max_seconds")
        private val KEY_DELETE_SOURCE_AFTER_UPLOAD = booleanPreferencesKey("delete_source_after_upload")
        private val KEY_QUEUE_SORT_ORDER = stringPreferencesKey("queue_sort_order")
        private val KEY_CAPTION_STYLE = stringPreferencesKey("caption_style")
    }
}
