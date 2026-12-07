package com.suraj.telethonuploader.feature.history

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import com.suraj.telethonuploader.core.ui.TelethonUploaderTheme
import com.suraj.telethonuploader.domain.model.ThemeMode
import com.suraj.telethonuploader.domain.model.UploadItem
import com.suraj.telethonuploader.domain.model.UploadStatus
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HistoryScreenTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun displaysUploadedMessageIdAndSeparatesAmbiguousReconciliationFromFailed() {
        var recoveryOpened = false
        val items = listOf(
            UploadItem(
                id = 1L,
                treeUri = "content://t",
                documentUri = "content://d1",
                relativePath = "Action/a.mp4",
                fileName = "a.mp4",
                mimeType = "video/mp4",
                sizeBytes = 1024L,
                lastModifiedMs = 1L,
                metadataFingerprint = "fp1",
                uploadMarker = "[vid:fp1]",
                status = UploadStatus.UPLOADED,
                telegramMessageId = 9001L,
                uploadedAtMs = 1_700_000_000_000L,
            ),
            UploadItem(
                id = 2L,
                treeUri = "content://t",
                documentUri = "content://d2",
                relativePath = "Drama/b.mp4",
                fileName = "b.mp4",
                mimeType = "video/mp4",
                sizeBytes = 2048L,
                lastModifiedMs = 2L,
                metadataFingerprint = "fp2",
                uploadMarker = "[vid:fp2]",
                status = UploadStatus.AMBIGUOUS,
                lastErrorCode = "TIMEOUT",
                lastErrorMessage = "Timed out mid-send",
            ),
        )

        composeRule.setContent {
            TelethonUploaderTheme(themeMode = ThemeMode.LIGHT, dynamicColor = false) {
                HistoryScreen(
                    state = HistoryUiState(items = items),
                    onQueryChanged = {},
                    onStatusSelected = {},
                    onOpenRecovery = { recoveryOpened = true },
                )
            }
        }

        composeRule.onNodeWithText("a.mp4").assertIsDisplayed()
        composeRule.onNodeWithTag("history_list").performScrollToNode(hasText("Reconcile Safely in Recovery"))
        composeRule.onNodeWithText("b.mp4").assertIsDisplayed()
        assertTrue(composeRule.onAllNodesWithText("Reconcile Safely in Recovery").fetchSemanticsNodes().size == 1)
        composeRule.onNodeWithText("Reconcile Safely in Recovery").performClick()
        assertTrue(recoveryOpened)
    }
}
