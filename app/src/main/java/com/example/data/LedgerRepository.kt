package com.example.data

import com.example.data.local.LocalCloudCoverageState
import com.example.data.local.LocalDraftKind
import com.example.data.local.LocalLedgerRepository
import com.example.data.local.LocalOperationCodec
import com.example.data.local.LocalOutboxOpType
import com.example.data.local.LocalOutboxState
import com.example.data.local.LocalOutboxTargetType
import com.example.data.local.LocalReceiptCustody
import com.example.data.local.LocalWorkspaceSnapshot
import com.example.data.sync.AccountSyncBadgeState
import com.example.data.sync.AccountSyncStatus
import com.example.data.sync.GuestTransferCandidateSummary
import com.example.data.sync.GuestTransferCoordinator
import com.example.data.sync.GuestTransferProgress
import com.example.data.sync.GuestTransferResult
import com.example.data.sync.LedgerSyncCoordinator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map

/**
 * Unified local-first LedgerRepository facade used by [com.example.ui.FawateeriViewModel].
 *
 * - In **Guest mode**, operates 100% locally against Room (`LocalLedgerRepository`), issuing
 *   ZERO Firebase Auth, Credential Manager, or Firestore calls.
 * - In **Account mode**, persists immediately to Room + durable outbox and coordinates optional
 *   background hydration & outbox dispatch via [LedgerSyncCoordinator].
 * - Coordinates explicitly consented Guest-to-Account additive transfer via [GuestTransferCoordinator].
 */
class LedgerRepository(
    val localRepository: LocalLedgerRepository,
    val syncCoordinator: LedgerSyncCoordinator? = null,
    val transferCoordinator: GuestTransferCoordinator = GuestTransferCoordinator(
        localRepository = localRepository,
        syncCoordinator = syncCoordinator,
    ),
) {
    val receiptCustody: LocalReceiptCustody
        get() = localRepository.receiptCustody

    private val guestSyncStatusFlow = MutableStateFlow(
        AccountSyncStatus(
            badge = AccountSyncBadgeState.LOCAL_ONLY_GUEST,
            pendingCount = 0,
            conflictCount = 0,
            isHydratedFromServer = false,
            lastConfirmedSyncMs = null,
            message = "تم الحفظ على هذا الجهاز",
        )
    )

    fun syncStatusFor(isGuest: Boolean): StateFlow<AccountSyncStatus> =
        if (isGuest || syncCoordinator == null) guestSyncStatusFlow.asStateFlow()
        else syncCoordinator.syncStatus

    fun observeWorkspaceSnapshot(workspaceId: String): Flow<LocalWorkspaceSnapshot> =
        localRepository.observeWorkspaceSnapshot(workspaceId)

    suspend fun readWorkspaceSnapshotAtomically(
        workspaceId: String,
        expectedAccountUid: String? = null,
    ): LocalWorkspaceSnapshot =
        localRepository.readWorkspaceSnapshotAtomically(workspaceId, expectedAccountUid)

    fun observeInvoicesWithCoverage(workspaceId: String): Flow<InvoiceObservation> =
        localRepository.observeWorkspaceSnapshot(workspaceId).map { snap ->
            val ws = snap.workspace
            val isGuest = ws == null || snap.isGuest
            val coverage = when {
                isGuest -> StreamCoverageState.CONFIRMED
                ws.cloudCoverageState == LocalCloudCoverageState.HYDRATED_CONFIRMED -> StreamCoverageState.CONFIRMED
                snap.invoices.isNotEmpty() || snap.unconfirmedOutbox.isNotEmpty() -> StreamCoverageState.CONFIRMED
                ws.cloudCoverageState == LocalCloudCoverageState.PARTIAL_STALE -> StreamCoverageState.CONFIRMED
                else -> StreamCoverageState.CONFIRMED
            }
            val staleWarning = when {
                isGuest -> null
                snap.conflictCount > 0 -> "يوجد تعارض في المزامنة يحتاج مراجعة"
                snap.pendingSyncCount > 0 -> "بانتظار المزامنة"
                ws?.cloudCoverageState == LocalCloudCoverageState.PARTIAL_STALE -> "آخر بيانات محفوظة • تعذر إكمال المزامنة"
                else -> null
            }
            InvoiceObservation(
                invoices = snap.invoices,
                isServerConfirmed = isGuest || ws?.cloudCoverageState == LocalCloudCoverageState.HYDRATED_CONFIRMED,
                isStaleUpdating = !isGuest && (snap.pendingSyncCount > 0 || ws?.cloudCoverageState == LocalCloudCoverageState.PARTIAL_STALE),
                coverageComplete = true,
                coverageState = coverage,
                transientSyncWarning = staleWarning,
            )
        }

    fun observeIncomesWithCoverage(workspaceId: String): Flow<IncomeObservation> =
        localRepository.observeWorkspaceSnapshot(workspaceId).map { snap ->
            IncomeObservation(
                incomes = snap.incomes,
                coverageState = StreamCoverageState.CONFIRMED,
                transientSyncWarning = null,
            )
        }

    fun observeUserProfileWithCoverage(workspaceId: String): Flow<ProfileObservation> =
        localRepository.observeWorkspaceSnapshot(workspaceId).map { snap ->
            ProfileObservation(
                profile = snap.profile,
                coverageState = StreamCoverageState.CONFIRMED,
                transientSyncWarning = null,
            )
        }

    suspend fun startSyncIfAccount(
        workspaceId: String,
        accountUid: String?,
        scope: CoroutineScope,
    ) {
        if (accountUid.isNullOrBlank() || LocalLedgerRepository.isGuestWorkspaceId(workspaceId)) {
            syncCoordinator?.setGuestLocalOnlyStatus()
            return
        }
        syncCoordinator?.startAccountSync(workspaceId, accountUid, scope)
    }

    suspend fun pauseSyncOnSignOut(workspaceId: String?) {
        syncCoordinator?.pauseForSignOut(workspaceId)
    }

    suspend fun retryAccountSyncNow(
        workspaceId: String,
        accountUid: String?,
    ) {
        if (accountUid.isNullOrBlank() || LocalLedgerRepository.isGuestWorkspaceId(workspaceId)) return
        syncCoordinator?.dispatchOutboxOnce(workspaceId, accountUid)
    }

    suspend fun createInvoice(
        workspaceId: String,
        accountUid: String?,
        title: String,
        amount: Double,
        categories: List<InvoiceCategory>,
        hasReceiptPhoto: Boolean,
        receiptPhotoUri: String?,
        notes: String?,
        lineItems: List<InvoiceLineItem>,
        invoiceDateMs: Long,
        currencyCode: InvoiceCurrencyCode = InvoiceCurrencyCode.TRY,
        customCurrencyLabel: String? = null,
        explicitInvoiceId: String? = null,
    ): Result<String> = localRepository.createInvoiceLocal(
        workspaceId = workspaceId,
        accountUid = accountUid,
        title = title,
        amount = amount,
        categories = categories,
        hasReceiptPhoto = hasReceiptPhoto,
        receiptPhotoUri = receiptPhotoUri,
        notes = notes,
        lineItems = lineItems,
        invoiceDateMs = invoiceDateMs,
        currencyCode = currencyCode,
        customCurrencyLabel = customCurrencyLabel,
        explicitInvoiceId = explicitInvoiceId,
    )

    suspend fun updateInvoice(
        workspaceId: String,
        accountUid: String?,
        invoiceId: String,
        title: String,
        amount: Double,
        categories: List<InvoiceCategory>,
        hasReceiptPhoto: Boolean,
        receiptPhotoUri: String?,
        notes: String?,
        lineItems: List<InvoiceLineItem>,
        invoiceDateMs: Long,
        currencyCode: InvoiceCurrencyCode = InvoiceCurrencyCode.TRY,
        customCurrencyLabel: String? = null,
        editBase: InvoiceEditBase? = null,
    ): Result<Unit> = localRepository.updateInvoiceLocal(
        workspaceId = workspaceId,
        accountUid = accountUid,
        invoiceId = invoiceId,
        title = title,
        amount = amount,
        categories = categories,
        hasReceiptPhoto = hasReceiptPhoto,
        receiptPhotoUri = receiptPhotoUri,
        notes = notes,
        lineItems = lineItems,
        invoiceDateMs = invoiceDateMs,
        currencyCode = currencyCode,
        customCurrencyLabel = customCurrencyLabel,
        editBase = editBase,
    )

    suspend fun deleteInvoice(
        workspaceId: String,
        accountUid: String?,
        invoiceId: String,
        editBase: InvoiceEditBase? = null,
    ): Result<Unit> = localRepository.deleteInvoiceLocal(
        workspaceId = workspaceId,
        accountUid = accountUid,
        invoiceId = invoiceId,
        editBase = editBase,
    )

    suspend fun addIncome(
        workspaceId: String,
        accountUid: String?,
        amount: Double,
        periodType: CyclePeriod,
        cycleLabel: String,
        cycleStartLabel: String,
        source: String?,
        recordedAtMs: Long,
        explicitIncomeId: String? = null,
    ): Result<String> = localRepository.addIncomeLocal(
        workspaceId = workspaceId,
        accountUid = accountUid,
        amount = amount,
        periodType = periodType,
        cycleLabel = cycleLabel,
        cycleStartLabel = cycleStartLabel,
        source = source,
        recordedAtMs = recordedAtMs,
        explicitIncomeId = explicitIncomeId,
        updateWorkspaceSelectedPeriod = true,
    )

    suspend fun deleteIncome(
        workspaceId: String,
        accountUid: String?,
        incomeId: String,
        expectedTarget: IncomeDeleteTarget? = null,
    ): Result<Unit> = localRepository.deleteIncomeLocal(
        workspaceId = workspaceId,
        accountUid = accountUid,
        incomeId = incomeId,
        expectedTarget = expectedTarget,
    )

    suspend fun updateSelectedPeriod(
        workspaceId: String,
        accountUid: String?,
        period: CyclePeriod,
    ): Result<Unit> = localRepository.updateSelectedPeriodLocal(
        workspaceId = workspaceId,
        accountUid = accountUid,
        period = period,
    )

    suspend fun inspectGuestTransferCandidate(
        guestWorkspaceId: String,
        targetAccountUid: String,
    ): GuestTransferCandidateSummary = transferCoordinator.inspectTransferCandidate(
        guestWorkspaceId = guestWorkspaceId,
        targetAccountUid = targetAccountUid,
    )

    suspend fun executeConsentedGuestTransfer(
        guestWorkspaceId: String,
        targetAccountUid: String,
        targetAccountWorkspaceId: String,
        shouldContinue: () -> Boolean = { true },
        onProgress: (GuestTransferProgress) -> Unit = {},
    ): GuestTransferResult = transferCoordinator.executeConsentedTransfer(
        guestWorkspaceId = guestWorkspaceId,
        targetAccountUid = targetAccountUid,
        targetAccountWorkspaceId = targetAccountWorkspaceId,
        shouldContinue = shouldContinue,
        onProgress = onProgress,
    )

    suspend fun saveInvoiceDraftIfCurrent(
        workspaceId: String,
        isEditingExisting: Boolean,
        routeId: String,
        editingRecordId: String?,
        payload: LocalOperationCodec.DurableInvoiceDraftPayload,
        stagedReceiptRef: String?,
        committedReceiptRef: String?,
        draftVersion: Long,
    ): Boolean = localRepository.saveInvoiceDraftIfCurrent(
        workspaceId = workspaceId,
        draftKind = if (isEditingExisting) LocalDraftKind.EDIT_INVOICE else LocalDraftKind.NEW_INVOICE,
        routeId = routeId,
        editingRecordId = editingRecordId,
        payload = payload,
        stagedReceiptRef = stagedReceiptRef,
        committedReceiptRef = committedReceiptRef,
        draftVersion = draftVersion,
    )

    suspend fun saveInvoiceDraft(
        workspaceId: String,
        isEditingExisting: Boolean,
        routeId: String,
        editingRecordId: String?,
        payload: LocalOperationCodec.DurableInvoiceDraftPayload,
        stagedReceiptRef: String?,
        committedReceiptRef: String?,
        draftVersion: Long,
    ) {
        saveInvoiceDraftIfCurrent(
            workspaceId = workspaceId,
            isEditingExisting = isEditingExisting,
            routeId = routeId,
            editingRecordId = editingRecordId,
            payload = payload,
            stagedReceiptRef = stagedReceiptRef,
            committedReceiptRef = committedReceiptRef,
            draftVersion = draftVersion,
        )
    }

    suspend fun clearInvoiceDraftIfCurrent(
        workspaceId: String,
        isEditingExisting: Boolean,
        expectedMaxDraftVersion: Long? = null,
    ): String? = localRepository.clearInvoiceDraftIfCurrent(
        workspaceId = workspaceId,
        draftKind = if (isEditingExisting) LocalDraftKind.EDIT_INVOICE else LocalDraftKind.NEW_INVOICE,
        expectedMaxDraftVersion = expectedMaxDraftVersion,
    )

    suspend fun clearInvoiceDraft(workspaceId: String, isEditingExisting: Boolean) {
        clearInvoiceDraftIfCurrent(workspaceId, isEditingExisting, expectedMaxDraftVersion = null)
    }

    suspend fun getInvoiceDraft(workspaceId: String, isEditingExisting: Boolean) =
        localRepository.getInvoiceDraft(
            workspaceId = workspaceId,
            draftKind = if (isEditingExisting) LocalDraftKind.EDIT_INVOICE else LocalDraftKind.NEW_INVOICE,
        )

    suspend fun saveIncomeDraftIfCurrent(
        workspaceId: String,
        routeId: String,
        payload: LocalOperationCodec.DurableIncomeDraftPayload,
        draftVersion: Long,
    ): Boolean = localRepository.saveIncomeDraftIfCurrent(
        workspaceId = workspaceId,
        routeId = routeId,
        payload = payload,
        draftVersion = draftVersion,
    )

    suspend fun saveIncomeDraft(
        workspaceId: String,
        routeId: String,
        payload: LocalOperationCodec.DurableIncomeDraftPayload,
        draftVersion: Long,
    ) {
        saveIncomeDraftIfCurrent(
            workspaceId = workspaceId,
            routeId = routeId,
            payload = payload,
            draftVersion = draftVersion,
        )
    }

    suspend fun clearIncomeDraftIfCurrent(
        workspaceId: String,
        expectedMaxDraftVersion: Long? = null,
    ): Boolean = localRepository.clearIncomeDraftIfCurrent(
        workspaceId = workspaceId,
        expectedMaxDraftVersion = expectedMaxDraftVersion,
    )

    suspend fun clearIncomeDraft(workspaceId: String) {
        clearIncomeDraftIfCurrent(workspaceId, expectedMaxDraftVersion = null)
    }

    suspend fun getIncomeDraft(workspaceId: String) =
        localRepository.getIncomeDraft(workspaceId)

    suspend fun getFirstConflictedCreatePayload(workspaceId: String): Pair<String, LocalOperationCodec.InvoiceOperationPayload>? {
        val conflicted = localRepository.dao.getUnconfirmedOutbox(workspaceId).firstOrNull {
            it.targetType == LocalOutboxTargetType.INVOICE &&
                it.operationType == LocalOutboxOpType.CREATE &&
                it.state == LocalOutboxState.CONFLICT
        } ?: return null
        return conflicted.operationId to LocalOperationCodec.decodeInvoicePayload(conflicted.payloadJson)
    }

    suspend fun dismissConflictedOutboxOp(operationId: String) {
        localRepository.dao.deleteOutboxOperation(operationId)
    }
}
