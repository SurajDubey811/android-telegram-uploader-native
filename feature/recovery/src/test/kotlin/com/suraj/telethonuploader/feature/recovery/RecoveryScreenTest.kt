package com.suraj.telethonuploader.feature.recovery

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.junit.Assert.assertTrue
import com.suraj.telethonuploader.core.ui.TelethonUploaderTheme
import com.suraj.telethonuploader.domain.model.ThemeMode
import com.suraj.telethonuploader.domain.model.UploadItem
import com.suraj.telethonuploader.domain.model.UploadStatus
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RecoveryScreenTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val ambiguousItem = UploadItem(
        id = 101L,
        treeUri = "content://tree/1",
        documentUri = "content://doc/101",
        relativePath = "Movies/trip.mp4",
        fileName = "trip.mp4",
        mimeType = "video/mp4",
        sizeBytes = 20_480L,
        lastModifiedMs = 1_000L,
        metadataFingerprint = "abcd1234",
        uploadMarker = "[vid:abcd1234]",
        status = UploadStatus.AMBIGUOUS,
        lastErrorMessage = "Timed out mid-upload",
    )

    @Test
    fun hidesRequeueUntilChannelVerifiedMissingThenRequiresConfirmationDialog() {
        var requeuedId: Long? = null
        var checkedId: Long? = null

        composeRule.setContent {
            TelethonUploaderTheme(themeMode = ThemeMode.LIGHT, dynamicColor = false) {
                RecoveryScreen(
                    state = RecoveryUiState(
                        ambiguousItems = listOf(ambiguousItem),
                        verifiedMissingItemIds = emptySet(),
                    ),
                    onCheckChannel = { checkedId = it },
                    onConfirmRequeue = { requeuedId = it },
                    onMarkManualUploaded = { _, _ -> },
                )
            }
        }

        // Blind requeue MUST NOT be shown before checking Telegram
        composeRule.onNodeWithText(" Check Telegram Channel").performScrollTo().assertIsDisplayed()
        assertTrue(composeRule.onAllNodesWithText("Re-Queue Safely").fetchSemanticsNodes().isEmpty())
        composeRule.onNodeWithText(" Check Telegram Channel").performClick()
        assertEquals(101L, checkedId)
    }

    @Test
    fun showsSafeRequeueWithConfirmationOnceVerifiedMissing() {
        var requeuedId: Long? = null

        composeRule.setContent {
            TelethonUploaderTheme(themeMode = ThemeMode.LIGHT, dynamicColor = false) {
                RecoveryScreen(
                    state = RecoveryUiState(
                        ambiguousItems = listOf(ambiguousItem),
                        verifiedMissingItemIds = setOf(101L),
                    ),
                    onCheckChannel = {},
                    onConfirmRequeue = { requeuedId = it },
                    onMarkManualUploaded = { _, _ -> },
                )
            }
        }

        composeRule.onNodeWithText("Re-Queue Safely").performScrollTo().assertIsDisplayed().performClick()
        composeRule.onNodeWithText("Confirm Safe Re-Queue?").assertIsDisplayed()
        composeRule.onAllNodesWithText("Re-Queue Safely")[1].performClick()
        assertEquals(101L, requeuedId)
    }
}
