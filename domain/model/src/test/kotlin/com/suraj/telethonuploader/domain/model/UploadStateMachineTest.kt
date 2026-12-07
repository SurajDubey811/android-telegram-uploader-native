package com.suraj.telethonuploader.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UploadStateMachineTest {
    @Test
    fun enforcesLegalAndBlocksAmbiguousBlindRetryTransitions() {
        assertTrue(UploadStateMachine.canTransition(UploadStatus.PENDING, UploadStatus.DOWNLOADING))
        assertTrue(UploadStateMachine.canTransition(UploadStatus.DOWNLOADING, UploadStatus.UPLOADING))
        assertTrue(UploadStateMachine.canTransition(UploadStatus.UPLOADING, UploadStatus.UPLOADED))
        assertTrue(UploadStateMachine.canTransition(UploadStatus.UPLOADING, UploadStatus.AMBIGUOUS))
        assertTrue(UploadStateMachine.canTransition(UploadStatus.FAILED, UploadStatus.PENDING))

        // AMBIGUOUS cannot be blindly transitioned to PENDING without explicit user verification
        assertFalse(
            UploadStateMachine.canTransition(
                UploadStatus.AMBIGUOUS,
                UploadStatus.PENDING,
                TransitionReason.NORMAL,
            )
        )
        assertTrue(
            UploadStateMachine.canTransition(
                UploadStatus.AMBIGUOUS,
                UploadStatus.PENDING,
                TransitionReason.EXPLICIT_USER_CONFIRMED_REQUEUE,
            )
        )
        assertTrue(UploadStateMachine.canTransition(UploadStatus.AMBIGUOUS, UploadStatus.UPLOADED))

        // UPLOADED is terminal
        assertFalse(UploadStateMachine.canTransition(UploadStatus.UPLOADED, UploadStatus.FAILED))
        assertFalse(UploadStateMachine.canTransition(UploadStatus.UPLOADED, UploadStatus.PENDING))
    }

    @Test(expected = IllegalStateTransitionException::class)
    fun throwsOnIllegalTransition() {
        UploadStateMachine.assertCanTransition(UploadStatus.UPLOADED, UploadStatus.PENDING)
    }

    @Test
    fun startupRecoveryMapsDownloadingToPendingAndUploadingToAmbiguous() {
        assertEquals(UploadStatus.PENDING, UploadStateMachine.startupRecoveryTarget(UploadStatus.DOWNLOADING))
        assertEquals(UploadStatus.AMBIGUOUS, UploadStateMachine.startupRecoveryTarget(UploadStatus.UPLOADING))
        assertEquals(UploadStatus.UPLOADED, UploadStateMachine.startupRecoveryTarget(UploadStatus.UPLOADED))
        assertEquals(UploadStatus.FAILED, UploadStateMachine.startupRecoveryTarget(UploadStatus.FAILED))
        assertEquals(UploadStatus.AMBIGUOUS, UploadStateMachine.startupRecoveryTarget(UploadStatus.AMBIGUOUS))
    }

    @Test
    fun mediaFilterMatchesExactSupportedExtensionsAndIgnoresHiddenFiles() {
        assertTrue(MediaFilter.isSupportedVideo("clip.MP4"))
        assertTrue(MediaFilter.isSupportedVideo("movie.mkv"))
        assertTrue(MediaFilter.isSupportedVideo("archive.m2ts"))
        assertFalse(MediaFilter.isSupportedVideo(".hidden.mp4"))
        assertFalse(MediaFilter.isSupportedVideo("photo.jpg"))
        assertFalse(MediaFilter.isSupportedVideo("README"))
        assertEquals(16, MediaFilter.DEFAULT_SUPPORTED_EXTENSIONS.size)
        assertEquals(2_097_152_000L, TelegramLimits.maxUploadBytes(isPremium = false))
        assertEquals(4_194_304_000L, TelegramLimits.maxUploadBytes(isPremium = true))
    }
}
