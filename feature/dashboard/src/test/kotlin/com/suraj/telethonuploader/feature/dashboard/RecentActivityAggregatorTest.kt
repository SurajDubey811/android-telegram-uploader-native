package com.suraj.telethonuploader.feature.dashboard

import com.suraj.telethonuploader.domain.model.UploadActivityEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RecentActivityAggregatorTest {

    @Test
    fun collapsesStagingAndUploadingEventsForSameFileIntoSingleEntry() {
        val events = listOf(
            UploadActivityEvent(1L, 10L, "STAGE_START", "Staging clip_01.mp4", 1_000L),
            UploadActivityEvent(2L, 10L, "STAGE_DONE", "Verified staged copy for clip_01.mp4", 2_000L),
            UploadActivityEvent(3L, 10L, "UPLOAD_START", "Uploading clip_01.mp4 ([vid:abc])", 3_000L),
            UploadActivityEvent(4L, 10L, "UPLOAD_CONFIRMED", "Uploaded clip_01.mp4 (msg 777)", 4_000L),
            UploadActivityEvent(5L, 10L, "SOURCE_DELETED", "Deleted uploaded file clip_01.mp4 from phone storage", 5_000L),
            UploadActivityEvent(6L, 20L, "STAGE_START", "Staging clip_02.mp4", 6_000L),
            UploadActivityEvent(7L, 20L, "STAGE_DONE", "Verified staged copy for clip_02.mp4", 7_000L),
            UploadActivityEvent(8L, 20L, "UPLOAD_START", "Uploading clip_02.mp4 ([vid:def])", 8_000L),
            UploadActivityEvent(9L, null, "SCAN", "Scanned \"Movies\": 2 video(s) found", 500L),
        )

        val entries = RecentActivityAggregator.aggregate(
            events = events,
            itemNamesById = mapOf(10L to "clip_01.mp4", 20L to "clip_02.mp4"),
            limit = 15,
        )

        assertEquals(3, entries.size)
        assertEquals("clip_02.mp4", entries[0].title)
        assertEquals("Uploading", entries[0].badgeLabel)
        assertEquals("Staged → Uploading...", entries[0].subtitle)
        assertEquals(ActivityTone.ACTIVE, entries[0].tone)

        assertEquals("clip_01.mp4", entries[1].title)
        assertEquals("Uploaded", entries[1].badgeLabel)
        assertTrue(entries[1].subtitle.contains("Staged → Uploaded (msg 777)"))
        assertTrue(entries[1].subtitle.contains("Deleted from phone"))
        assertEquals(ActivityTone.SUCCESS, entries[1].tone)

        assertEquals("Folder Scanned", entries[2].title)
        assertEquals("Scan", entries[2].badgeLabel)
    }

    @Test
    fun keepsSeparateUploadAttemptsForSameItemDistinct() {
        val events = listOf(
            // Earlier failed attempt
            UploadActivityEvent(1L, 10L, "STAGE_START", "Staging retry_clip.mp4", 1_000L),
            UploadActivityEvent(2L, 10L, "FAILED", "retry_clip.mp4: Network error", 2_000L),
            // Later successful attempt
            UploadActivityEvent(3L, 10L, "STAGE_START", "Staging retry_clip.mp4", 10_000L),
            UploadActivityEvent(4L, 10L, "STAGE_DONE", "Verified staged copy for retry_clip.mp4", 11_000L),
            UploadActivityEvent(5L, 10L, "UPLOAD_START", "Uploading retry_clip.mp4 ([vid:111])", 12_000L),
            UploadActivityEvent(6L, 10L, "UPLOAD_CONFIRMED", "Uploaded retry_clip.mp4 (msg 888)", 13_000L),
        )

        val entries = RecentActivityAggregator.aggregate(
            events = events,
            itemNamesById = mapOf(10L to "retry_clip.mp4"),
        )

        assertEquals(2, entries.size)
        assertEquals("Uploaded", entries[0].badgeLabel)
        assertEquals("Failed", entries[1].badgeLabel)
        assertTrue(entries[1].subtitle.contains("Staged → Failed: Network error"))
    }
}
