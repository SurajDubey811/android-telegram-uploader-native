package com.suraj.telethonuploader.feature.dashboard

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import com.suraj.telethonuploader.core.network.NetworkState
import com.suraj.telethonuploader.core.ui.TelethonUploaderTheme
import com.suraj.telethonuploader.domain.model.QueueSummary
import com.suraj.telethonuploader.domain.model.TelegramAccount
import com.suraj.telethonuploader.domain.model.TelegramAuthState
import com.suraj.telethonuploader.domain.model.ThemeMode
import com.suraj.telethonuploader.domain.model.UploadProgressSnapshot
import com.suraj.telethonuploader.domain.model.UploadSettings
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DashboardScreenTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun startUploadRequiresConfirmationDialogAndRendersAmbiguousAlert() {
        var started = false
        composeRule.setContent {
            TelethonUploaderTheme(themeMode = ThemeMode.LIGHT, dynamicColor = false) {
                DashboardScreen(
                    state = DashboardUiState(
                        queueSummary = QueueSummary(
                            totalDiscovered = 10,
                            uploadedCount = 4,
                            pendingCount = 5,
                            ambiguousCount = 1,
                        ),
                        progress = UploadProgressSnapshot(),
                        networkState = NetworkState(true, true, false, "Wi-Fi"),
                        authState = TelegramAuthState.Ready(
                            TelegramAccount(1L, "Suraj", "suraj", "******1234", isPremium = true)
                        ),
                        settings = UploadSettings(
                            selectedChannelId = -1001L,
                            selectedChannelTitle = "My Channel",
                        ),
                    ),
                    onStartUpload = { started = true },
                    onPauseAfterCurrent = {},
                    onStopNow = {},
                    onRetryFailed = {},
                    onOpenLibrary = {},
                    onOpenRecovery = {},
                    onOpenTelegramSetup = {},
                )
            }
        }

        composeRule.onNodeWithTag("dashboard_list").performScrollToNode(hasText("1 Ambiguous Upload(s)"))
        composeRule.onNodeWithText("1 Ambiguous Upload(s)").assertIsDisplayed()
        composeRule.onNodeWithTag("dashboard_list").performScrollToNode(hasText(" Start Upload"))
        composeRule.onNodeWithText(" Start Upload").performClick()
        composeRule.onNodeWithText("Start Sequential Upload?").assertIsDisplayed()
        composeRule.onAllNodesWithText("Start Upload")[0].performClick()
        assertTrue(started)
    }

    @Test
    fun rendersCombinedRecentActivityEntry() {
        composeRule.setContent {
            TelethonUploaderTheme(themeMode = ThemeMode.LIGHT, dynamicColor = false) {
                DashboardScreen(
                    state = DashboardUiState(
                        recentActivity = listOf(
                            RecentActivityEntry(
                                key = "item_1_4",
                                title = "vacation.mp4",
                                subtitle = "Staged → Uploaded (msg 901)",
                                badgeLabel = "Uploaded",
                                tone = ActivityTone.SUCCESS,
                                timestampMs = 1_700_000_000_000L,
                            )
                        ),
                    ),
                    onStartUpload = {},
                    onPauseAfterCurrent = {},
                    onStopNow = {},
                    onRetryFailed = {},
                    onOpenLibrary = {},
                    onOpenRecovery = {},
                    onOpenTelegramSetup = {},
                )
            }
        }

        composeRule.onNodeWithTag("dashboard_list").performScrollToNode(hasText("vacation.mp4"))
        composeRule.onNodeWithText("vacation.mp4").assertIsDisplayed()
        composeRule.onNodeWithText("Staged → Uploaded (msg 901)").assertIsDisplayed()
    }
}
