package com.suraj.telethonuploader.feature.settings

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import com.suraj.telethonuploader.core.ui.TelethonUploaderTheme
import com.suraj.telethonuploader.domain.model.PhoneStorageStatus
import com.suraj.telethonuploader.domain.model.ThemeMode
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsScreenTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun rendersPhoneStorageStatusAndConfirmsCleanupInSettings() {
        var deleted = false
        composeRule.setContent {
            TelethonUploaderTheme(themeMode = ThemeMode.LIGHT, dynamicColor = false) {
                SettingsScreen(
                    state = SettingsUiState(
                        storageStatus = PhoneStorageStatus(
                            totalDeviceBytes = 128L * 1024L * 1024L * 1024L,
                            availableDeviceBytes = 24L * 1024L * 1024L * 1024L,
                            stagingUsedBytes = 512L * 1024L * 1024L,
                            tdlibCacheBytes = 128L * 1024L * 1024L,
                            reclaimableUploadedCount = 3,
                            reclaimableUploadedBytes = 2L * 1024L * 1024L * 1024L,
                        ),
                        deletableUploadedCount = 3,
                        deletableUploadedBytes = 2L * 1024L * 1024L * 1024L,
                    ),
                    onThemeSelected = {},
                    onWifiOnlyChanged = {},
                    onRequireChargingChanged = {},
                    onAutoResumeChanged = {},
                    onDedupChanged = {},
                    onMaxRetriesChanged = {},
                    onPremiumOverrideChanged = {},
                    onDeleteSourceAfterUploadChanged = {},
                    onDeleteUploadedFiles = { deleted = true },
                    onRefreshStorage = {},
                    onRunSafeCleanup = {},
                    onClearLogs = {},
                )
            }
        }

        composeRule.onNodeWithTag("settings_list").performScrollToNode(hasText("Phone Storage Status"))
        composeRule.onNodeWithText("Phone Storage Status").assertIsDisplayed()
        composeRule.onNodeWithText("24.00 GB").assertIsDisplayed()
        composeRule.onNodeWithTag("settings_list").performScrollToNode(hasText("Free 2.00 GB (3 Uploaded Files)"))
        composeRule.onNode(hasText("Free 2.00 GB (3 Uploaded Files)")).performClick()
        composeRule.onNodeWithText("Delete Uploaded Videos from Phone?").assertIsDisplayed()
        composeRule.onNodeWithText("Delete from Phone").performClick()
        assertTrue(deleted)
    }
}
