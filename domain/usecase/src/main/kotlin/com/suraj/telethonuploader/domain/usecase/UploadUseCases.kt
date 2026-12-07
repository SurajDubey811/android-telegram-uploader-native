package com.suraj.telethonuploader.domain.usecase

import com.suraj.telethonuploader.data.repository.UploadRepository
import com.suraj.telethonuploader.domain.model.DryRunReport
import com.suraj.telethonuploader.domain.model.ReconciliationDecision
import com.suraj.telethonuploader.domain.model.ReconciliationOutcome
import com.suraj.telethonuploader.domain.model.ScanSummary
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Abstraction implemented by :app to launch ForegroundService / WorkManager safely without coupling feature modules to Android Service classes.
 */
interface UploadServiceController {
    fun startUpload(includeFailed: Boolean = false)
    fun pauseAfterCurrent()
    fun stopNow()
    fun scheduleRecoveryCheck()
    fun cancelScheduledRecovery()
}

@Singleton
class ScanFolderUseCase @Inject constructor(
    private val uploadRepository: UploadRepository,
) {
    suspend operator fun invoke(treeUriString: String): ScanSummary =
        uploadRepository.scanFolder(treeUriString, takePermission = true)
}

@Singleton
class DryRunUseCase @Inject constructor(
    private val uploadRepository: UploadRepository,
) {
    suspend operator fun invoke(): DryRunReport = uploadRepository.dryRun()
}

@Singleton
class RetryFailedUseCase @Inject constructor(
    private val uploadRepository: UploadRepository,
    private val serviceController: UploadServiceController,
) {
    suspend fun retryAllFailedAndStart(): Int {
        val count = uploadRepository.retryFailedItems()
        if (count > 0) {
            serviceController.startUpload(includeFailed = false)
        }
        return count
    }

    suspend fun retrySingleFailedOnly(itemId: Long) {
        uploadRepository.retrySingleFailedItem(itemId)
    }
}

@Singleton
class ReconcileAmbiguousUseCase @Inject constructor(
    private val uploadRepository: UploadRepository,
) {
    suspend fun checkTelegramChannel(itemId: Long): ReconciliationOutcome =
        uploadRepository.reconcileCheckTelegram(itemId)

    suspend fun applyDecision(
        itemId: Long,
        decision: ReconciliationDecision,
        manualMessageId: Long? = null,
    ): ReconciliationOutcome = uploadRepository.reconcileManualDecision(itemId, decision, manualMessageId)
}
