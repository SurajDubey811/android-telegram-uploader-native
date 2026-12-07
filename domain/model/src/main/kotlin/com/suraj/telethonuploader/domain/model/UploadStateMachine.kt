package com.suraj.telethonuploader.domain.model

enum class UploadStatus {
    PENDING,
    DOWNLOADING,
    UPLOADING,
    UPLOADED,
    FAILED,
    AMBIGUOUS;

    val isTerminal: Boolean
        get() = this == UPLOADED

    val isActive: Boolean
        get() = this == DOWNLOADING || this == UPLOADING

    val canAutoRetryFailed: Boolean
        get() = this == FAILED

    val requiresManualOrVerifiedRecovery: Boolean
        get() = this == AMBIGUOUS
}

enum class TransitionReason {
    NORMAL,
    CRASH_RECOVERY,
    SAFE_CHANNEL_DEDUP,
    EXPLICIT_USER_CONFIRMED_REQUEUE,
    EXPLICIT_USER_MARK_UPLOADED,
}

class IllegalStateTransitionException(
    val from: UploadStatus,
    val to: UploadStatus,
    val reason: TransitionReason,
    message: String = "Illegal transition $from -> $to ($reason)",
) : IllegalStateException(message)

object UploadStateMachine {
    private val standardAllowed: Map<UploadStatus, Set<UploadStatus>> = mapOf(
        UploadStatus.PENDING to setOf(
            UploadStatus.DOWNLOADING,
            UploadStatus.UPLOADED,
            UploadStatus.FAILED,
        ),
        UploadStatus.DOWNLOADING to setOf(
            UploadStatus.PENDING,
            UploadStatus.UPLOADING,
            UploadStatus.FAILED,
        ),
        UploadStatus.UPLOADING to setOf(
            UploadStatus.UPLOADED,
            UploadStatus.AMBIGUOUS,
            UploadStatus.FAILED,
        ),
        UploadStatus.FAILED to setOf(
            UploadStatus.PENDING,
        ),
        UploadStatus.AMBIGUOUS to setOf(
            UploadStatus.UPLOADED,
        ),
        UploadStatus.UPLOADED to emptySet(),
    )

    fun canTransition(
        from: UploadStatus,
        to: UploadStatus,
        reason: TransitionReason = TransitionReason.NORMAL,
    ): Boolean {
        if (from == to) return true
        if (from == UploadStatus.DOWNLOADING && to == UploadStatus.UPLOADED) {
            return reason == TransitionReason.SAFE_CHANNEL_DEDUP
        }
        if (from == UploadStatus.AMBIGUOUS && to == UploadStatus.PENDING) {
            return reason == TransitionReason.EXPLICIT_USER_CONFIRMED_REQUEUE
        }
        return standardAllowed[from]?.contains(to) == true
    }

    fun assertCanTransition(
        from: UploadStatus,
        to: UploadStatus,
        reason: TransitionReason = TransitionReason.NORMAL,
    ) {
        if (!canTransition(from, to, reason)) {
            throw IllegalStateTransitionException(from, to, reason)
        }
    }

    /**
     * Crash/restart recovery mapping:
     * - DOWNLOADING never transmitted bytes to Telegram -> reset cleanly to PENDING.
     * - UPLOADING had started transmission before kill -> conservatively become AMBIGUOUS.
     */
    fun startupRecoveryTarget(current: UploadStatus): UploadStatus = when (current) {
        UploadStatus.DOWNLOADING -> UploadStatus.PENDING
        UploadStatus.UPLOADING -> UploadStatus.AMBIGUOUS
        else -> current
    }
}
