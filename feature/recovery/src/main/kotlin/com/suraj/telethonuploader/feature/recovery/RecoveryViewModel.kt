package com.suraj.telethonuploader.feature.recovery

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.suraj.telethonuploader.data.repository.UploadRepository
import com.suraj.telethonuploader.domain.model.ReconciliationDecision
import com.suraj.telethonuploader.domain.model.ReconciliationOutcome
import com.suraj.telethonuploader.domain.model.UploadItem
import com.suraj.telethonuploader.domain.usecase.ReconcileAmbiguousUseCase
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

data class RecoveryUiState(
    val ambiguousItems: List<UploadItem> = emptyList(),
    val checkingItemId: Long? = null,
    val verifiedMissingItemIds: Set<Long> = emptySet(),
    val statusBanner: String? = null,
)

@HiltViewModel
class RecoveryViewModel @Inject constructor(
    uploadRepository: UploadRepository,
    private val reconcileUseCase: ReconcileAmbiguousUseCase,
) : ViewModel() {

    private val checkingIdFlow = MutableStateFlow<Long?>(null)
    private val verifiedMissingIdsFlow = MutableStateFlow<Set<Long>>(emptySet())
    private val bannerFlow = MutableStateFlow<String?>(null)

    val uiState: StateFlow<RecoveryUiState> = combine(
        uploadRepository.ambiguousItems,
        checkingIdFlow,
        verifiedMissingIdsFlow,
        bannerFlow,
    ) { items, checkingId, verifiedIds, banner ->
        RecoveryUiState(
            ambiguousItems = items,
            checkingItemId = checkingId,
            verifiedMissingItemIds = verifiedIds,
            statusBanner = banner,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = RecoveryUiState(),
    )

    fun checkTelegramChannel(itemId: Long) {
        viewModelScope.launch {
            checkingIdFlow.value = itemId
            bannerFlow.value = null
            when (val outcome = reconcileUseCase.checkTelegramChannel(itemId)) {
                is ReconciliationOutcome.MatchedOnTelegram -> {
                    verifiedMissingIdsFlow.value = verifiedMissingIdsFlow.value - itemId
                    bannerFlow.value = "Found video on Telegram (msg ${outcome.messageId}). Reconciled as UPLOADED without duplicate!"
                }
                ReconciliationOutcome.ConfirmedMissingFromChannel -> {
                    verifiedMissingIdsFlow.value = verifiedMissingIdsFlow.value + itemId
                    bannerFlow.value = "Marker was not found in recent channel history. Safe Re-queue is now unlocked for this item."
                }
                is ReconciliationOutcome.ChannelCheckFailed -> {
                    bannerFlow.value = "Channel check failed (${outcome.error}). Status preserved as AMBIGUOUS."
                }
                is ReconciliationOutcome.UpdatedManually -> Unit
            }
            checkingIdFlow.value = null
        }
    }

    fun confirmSafeRequeue(itemId: Long) {
        viewModelScope.launch {
            reconcileUseCase.applyDecision(
                itemId = itemId,
                decision = ReconciliationDecision.CONFIRMED_MISSING_REQUEUE,
            )
            verifiedMissingIdsFlow.value = verifiedMissingIdsFlow.value - itemId
            bannerFlow.value = "Re-queued safely after channel verification."
        }
    }

    fun markUploadedManually(itemId: Long, messageId: Long) {
        viewModelScope.launch {
            when (
                val outcome = reconcileUseCase.applyDecision(
                    itemId = itemId,
                    decision = ReconciliationDecision.MARK_UPLOADED_MANUAL,
                    manualMessageId = messageId,
                )
            ) {
                is ReconciliationOutcome.ChannelCheckFailed -> bannerFlow.value = outcome.error
                else -> bannerFlow.value = "Marked UPLOADED manually with message ID $messageId."
            }
        }
    }
}
