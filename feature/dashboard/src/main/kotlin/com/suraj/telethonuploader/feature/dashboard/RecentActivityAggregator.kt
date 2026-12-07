package com.suraj.telethonuploader.feature.dashboard

import com.suraj.telethonuploader.domain.model.UploadActivityEvent

enum class ActivityTone {
    SUCCESS,
    ACTIVE,
    STAGING,
    WARNING,
    ERROR,
    NEUTRAL,
}

data class RecentActivityEntry(
    val key: String,
    val title: String,
    val subtitle: String,
    val badgeLabel: String,
    val tone: ActivityTone,
    val timestampMs: Long,
)

object RecentActivityAggregator {
    private val msgIdRegex = Regex("""\(msg (\d+)\)""")

    fun aggregate(
        events: List<UploadActivityEvent>,
        itemNamesById: Map<Long, String> = emptyMap(),
        limit: Int = 15,
    ): List<RecentActivityEntry> {
        if (events.isEmpty()) return emptyList()

        val orderedNewestFirst = events.sortedWith(
            compareByDescending<UploadActivityEvent> { it.createdAtMs }
                .thenByDescending { it.id }
        )

        val buckets = mutableListOf<ActivityBucket>()
        val openItemBuckets = mutableMapOf<Long, ActivityBucket.ItemRun>()

        for (event in orderedNewestFirst) {
            val itemId = event.uploadItemId
            if (itemId == null) {
                buckets += ActivityBucket.Global(event)
                continue
            }

            val existing = openItemBuckets[itemId]
            val bucket = existing ?: ActivityBucket.ItemRun(itemId).also {
                openItemBuckets[itemId] = it
                buckets += it
            }
            bucket.eventsNewestFirst += event

            // STAGE_START marks the earliest boundary of a single upload attempt;
            // seal this bucket so an earlier attempt for the same item stays separate.
            if (event.eventType == "STAGE_START") {
                openItemBuckets.remove(itemId)
            }
        }

        return buckets
            .take(limit)
            .map { bucket ->
                when (bucket) {
                    is ActivityBucket.Global -> formatGlobal(bucket.event)
                    is ActivityBucket.ItemRun -> formatItemRun(bucket, itemNamesById)
                }
            }
    }

    private sealed interface ActivityBucket {
        data class Global(val event: UploadActivityEvent) : ActivityBucket
        data class ItemRun(
            val itemId: Long,
            val eventsNewestFirst: MutableList<UploadActivityEvent> = mutableListOf(),
        ) : ActivityBucket
    }

    private fun formatGlobal(event: UploadActivityEvent): RecentActivityEntry {
        val (title, badge, tone) = when (event.eventType) {
            "SCAN" -> Triple("Folder Scanned", "Scan", ActivityTone.NEUTRAL)
            "SOURCE_CLEANUP" -> Triple("Phone Storage Cleanup", "Cleanup", ActivityTone.NEUTRAL)
            "RECONCILED" -> Triple("Startup Recovery", "Recovery", ActivityTone.WARNING)
            "FAILED" -> Triple("Upload Blocked", "Blocked", ActivityTone.ERROR)
            else -> Triple(event.eventType.replace('_', ' '), event.eventType, ActivityTone.NEUTRAL)
        }
        return RecentActivityEntry(
            key = "global_${event.id}",
            title = title,
            subtitle = event.message,
            badgeLabel = badge,
            tone = tone,
            timestampMs = event.createdAtMs,
        )
    }

    private fun formatItemRun(
        bucket: ActivityBucket.ItemRun,
        itemNamesById: Map<Long, String>,
    ): RecentActivityEntry {
        val newest = bucket.eventsNewestFirst.first()
        val chronological = bucket.eventsNewestFirst.asReversed()
        val types = chronological.map { it.eventType }.toSet()

        val primaryEvent = chronological.lastOrNull {
            it.eventType in PRIMARY_EVENT_ORDER
        } ?: newest

        val fileName = itemNamesById[bucket.itemId]
            ?: extractFileNameFallback(chronological)
            ?: "Video #${bucket.itemId}"

        val hasStaged = "STAGE_START" in types || "STAGE_DONE" in types
        val wasDeletedFromPhone = "SOURCE_DELETED" in types
        val cleanupWarning = chronological.lastOrNull { it.eventType == "CLEANUP_WARNING" }

        val msgId = chronological.firstNotNullOfOrNull { ev ->
            msgIdRegex.find(ev.message)?.groupValues?.getOrNull(1)
        }

        val (badgeLabel, tone, baseStageText) = when (primaryEvent.eventType) {
            "UPLOAD_CONFIRMED" -> {
                val msgSuffix = msgId?.let { " (msg $it)" }.orEmpty()
                val stage = if (hasStaged) "Staged → Uploaded$msgSuffix" else "Uploaded$msgSuffix"
                Triple("Uploaded", ActivityTone.SUCCESS, stage)
            }
            "RECONCILED" -> {
                val msgSuffix = msgId?.let { " (msg $it)" }.orEmpty()
                val stage = if (primaryEvent.message.contains("Requeued", ignoreCase = true)) {
                    "Re-queued after check"
                } else if (hasStaged) {
                    "Staged → Verified$msgSuffix"
                } else {
                    "Verified on Telegram$msgSuffix"
                }
                Triple("Verified", ActivityTone.SUCCESS, stage)
            }
            "UPLOAD_START" -> {
                val stage = if (hasStaged) "Staged → Uploading..." else "Uploading..."
                Triple("Uploading", ActivityTone.ACTIVE, stage)
            }
            "STAGE_DONE" -> Triple("Staged", ActivityTone.STAGING, "Verified in staging cache")
            "STAGE_START" -> Triple("Staging", ActivityTone.STAGING, "Copying to staging cache...")
            "FLOOD_WAIT" -> Triple("Rate Limit", ActivityTone.WARNING, primaryEvent.message)
            "AMBIGUOUS_MARKED" -> {
                val reason = extractReasonAfterColon(primaryEvent.message, fileName)
                Triple("Needs Check", ActivityTone.WARNING, reason)
            }
            "FAILED" -> {
                val reason = extractReasonAfterColon(primaryEvent.message, fileName)
                val prefix = if (hasStaged) "Staged → Failed: " else ""
                Triple("Failed", ActivityTone.ERROR, "$prefix$reason")
            }
            else -> Triple(primaryEvent.eventType, ActivityTone.NEUTRAL, primaryEvent.message)
        }

        val extras = buildList {
            if (wasDeletedFromPhone) add("Deleted from phone")
            if (cleanupWarning != null) add("Cleanup warning")
        }
        val subtitle = if (extras.isEmpty()) {
            baseStageText
        } else {
            "$baseStageText • ${extras.joinToString(" • ")}"
        }

        return RecentActivityEntry(
            key = "item_${bucket.itemId}_${newest.id}",
            title = fileName,
            subtitle = subtitle,
            badgeLabel = badgeLabel,
            tone = tone,
            timestampMs = newest.createdAtMs,
        )
    }

    private fun extractReasonAfterColon(message: String, fileName: String): String {
        val prefix = "$fileName: "
        return if (message.startsWith(prefix)) message.removePrefix(prefix) else message
    }

    private fun extractFileNameFallback(events: List<UploadActivityEvent>): String? {
        for (ev in events) {
            val msg = ev.message
            when (ev.eventType) {
                "STAGE_START" -> if (msg.startsWith("Staging ")) return msg.removePrefix("Staging ").trim()
                "STAGE_DONE" -> if (msg.startsWith("Verified staged copy for ")) return msg.removePrefix("Verified staged copy for ").trim()
                "UPLOAD_START" -> if (msg.startsWith("Uploading ")) {
                    return msg.removePrefix("Uploading ").substringBefore(" [vid:").substringBefore(" ([vid:").trim()
                }
                "UPLOAD_CONFIRMED" -> if (msg.startsWith("Uploaded ")) {
                    return msg.removePrefix("Uploaded ").substringBefore(" (msg ").trim()
                }
                "FAILED", "AMBIGUOUS_MARKED" -> if (msg.contains(": ")) {
                    return msg.substringBefore(": ").trim()
                }
            }
        }
        return null
    }

    private val PRIMARY_EVENT_ORDER = setOf(
        "STAGE_START",
        "STAGE_DONE",
        "UPLOAD_START",
        "FLOOD_WAIT",
        "AMBIGUOUS_MARKED",
        "FAILED",
        "RECONCILED",
        "UPLOAD_CONFIRMED",
    )
}
