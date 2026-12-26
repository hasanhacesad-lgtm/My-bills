package com.example.data.sync

import androidx.room.withTransaction
import com.example.data.CyclePeriod
import com.example.data.InvoiceCurrencyCode
import com.example.data.InvoiceStorageFormat
import com.example.data.InvoiceV2Codec
import com.example.data.NormalizedLineIntent
import com.example.data.ReceiptAttachmentStore
import com.example.data.local.LocalGuestTransferBatchEntity
import com.example.data.local.LocalGuestTransferItemEntity
import com.example.data.local.LocalIncomeEntity
import com.example.data.local.LocalInvoiceEntity
import com.example.data.local.LocalInvoiceLineItemEntity
import com.example.data.local.LocalLedgerDao
import com.example.data.local.LocalLedgerRepository
import com.example.data.local.LocalOperationCodec
import com.example.data.local.LocalOutboxOpType
import com.example.data.local.LocalOutboxOperationEntity
import com.example.data.local.LocalOutboxState
import com.example.data.local.LocalOutboxTargetType
import com.example.data.local.LocalSyncStatus
import com.example.data.local.LocalTransferBatchState
import com.example.data.local.LocalTransferItemState
import com.example.data.local.LocalTransferRecordType
import com.example.data.local.LocalWorkspaceType
import java.security.MessageDigest

data class GuestTransferCandidateSummary(
    val sourceGuestWorkspaceId: String,
    val targetAccountUid: String,
    val invoiceCount: Int,
    val incomeCount: Int,
    val receiptCount: Int,
    val resumableBatchId: String?,
) {
    val totalRecords: Int get() = invoiceCount + incomeCount
    val hasTransferableData: Boolean get() = totalRecords > 0
}

data class GuestTransferProgress(
    val batchId: String,
    val totalItems: Int,
    val completedItems: Int,
    val failedItems: Int,
    val state: String,
)

data class GuestTransferResult(
    val batchId: String,
    val totalItems: Int,
    val completedItems: Int,
    val queuedPendingSyncItems: Int,
    val conflictItems: Int,
    val pausedOrFailedItems: Int,
    val finalState: String,
    val receiptFailureCount: Int,
)

/**
 * Explicit consented Guest-to-Account additive transfer coordinator.
 *
 * Strict invariants:
 * - NEVER transfers automatically on sign-in; executes ONLY after explicit user consent.
 * - Freezes source record IDs, local generations, immutable snapshots, deterministic collision-safe
 *   target IDs, and target account UID in Room BEFORE copying or uploading anything.
 * - Additive merge only: preserves existing cloud/account records and NEVER deletes or overwrites
 *   the target account's `selectedPeriod` or active cycle (uses `HISTORICAL_INCOME_CREATE`).
 * - Copies verified local receipts into account-owned storage without deleting Guest source receipts.
 * - Retains private Guest source records with durable transfer mapping so re-runs / resume after
 *   interruption or DB close/reopen produce zero duplicates and identical IDs/counts/balances.
 * - Account B can NEVER take over or resume a partial transfer created for Account A.
 */
class GuestTransferCoordinator(
    private val localRepository: LocalLedgerRepository,
    private val syncCoordinator: LedgerSyncCoordinator? = null,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val dao: LocalLedgerDao = localRepository.dao

    companion object {
        fun deterministicTargetId(
            sourceGuestWorkspaceId: String,
            recordType: String,
            sourceRecordId: String,
            sourceGeneration: Long,
            targetAccountUid: String,
        ): String {
            val material = "$sourceGuestWorkspaceId|$recordType|$sourceRecordId|$sourceGeneration|$targetAccountUid"
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(material.toByteArray(Charsets.UTF_8))
            val hex20 = buildString(20) {
                for (i in 0 until 10) {
                    append(((digest[i].toInt() and 0xFF) or 0x100).toString(16).substring(1))
                }
            }
            val prefix = if (recordType == LocalTransferRecordType.INVOICE) "tr_inv" else "tr_inc"
            return "${prefix}_$hex20"
        }

        private fun deterministicBatchId(
            sourceGuestWorkspaceId: String,
            targetAccountUid: String,
            nowMs: Long,
        ): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest("$sourceGuestWorkspaceId|$targetAccountUid|$nowMs".toByteArray(Charsets.UTF_8))
            val hex12 = buildString(12) {
                for (i in 0 until 6) {
                    append(((digest[i].toInt() and 0xFF) or 0x100).toString(16).substring(1))
                }
            }
            return "txb_${nowMs}_$hex12"
        }
    }

    suspend fun inspectTransferCandidate(
        guestWorkspaceId: String,
        targetAccountUid: String,
    ): GuestTransferCandidateSummary {
        val guestWs = dao.getWorkspace(guestWorkspaceId)
        if (guestWs == null || guestWs.workspaceType != LocalWorkspaceType.GUEST || targetAccountUid.isBlank()) {
            return GuestTransferCandidateSummary(
                sourceGuestWorkspaceId = guestWorkspaceId,
                targetAccountUid = targetAccountUid,
                invoiceCount = 0,
                incomeCount = 0,
                receiptCount = 0,
                resumableBatchId = null,
            )
        }

        val activeInvoices = dao.getActiveInvoicesWithItems(guestWorkspaceId)
        val activeIncomes = dao.getActiveIncomes(guestWorkspaceId)
        val existingMappings = dao.getTransferItemsForAccount(guestWorkspaceId, targetAccountUid)
            .associateBy { Triple(it.sourceRecordType, it.sourceRecordId, it.sourceGeneration) }

        val untransferredInvoices = activeInvoices.filter { inv ->
            val key = Triple(LocalTransferRecordType.INVOICE, inv.invoice.invoiceId, inv.invoice.localGeneration)
            val mapping = existingMappings[key]
            mapping == null || mapping.state != LocalTransferItemState.CONFIRMED
        }
        val untransferredIncomes = activeIncomes.filter { inc ->
            val key = Triple(LocalTransferRecordType.INCOME, inc.incomeId, inc.localGeneration)
            val mapping = existingMappings[key]
            mapping == null || mapping.state != LocalTransferItemState.CONFIRMED
        }
        val receipts = untransferredInvoices
            .mapNotNull { it.invoice.receiptRef?.takeIf { ref -> ref.isNotBlank() } }
            .distinct()
            .size

        val latestBatch = dao.getLatestTransferBatch(guestWorkspaceId, targetAccountUid)
        val resumableBatchId = latestBatch?.takeIf {
            it.state == LocalTransferBatchState.PARTIAL_PAUSED ||
                it.state == LocalTransferBatchState.IN_PROGRESS ||
                it.state == LocalTransferBatchState.CONSENTED
        }?.batchId

        return GuestTransferCandidateSummary(
            sourceGuestWorkspaceId = guestWorkspaceId,
            targetAccountUid = targetAccountUid,
            invoiceCount = untransferredInvoices.size,
            incomeCount = untransferredIncomes.size,
            receiptCount = receipts,
            resumableBatchId = resumableBatchId,
        )
    }

    suspend fun executeConsentedTransfer(
        guestWorkspaceId: String,
        targetAccountUid: String,
        targetAccountWorkspaceId: String,
        shouldContinue: () -> Boolean = { true },
        onProgress: (GuestTransferProgress) -> Unit = {},
    ): GuestTransferResult {
        require(LocalLedgerRepository.isGuestWorkspaceId(guestWorkspaceId)) {
            "Transfer source must be a Guest workspace"
        }
        require(targetAccountUid.isNotBlank()) { "Target account UID required" }
        val accountWs = localRepository.ensureAccountWorkspace(targetAccountUid)
        require(accountWs.workspaceId == targetAccountWorkspaceId) {
            "Target workspace ID mismatch"
        }

        val now = clockMs()
        // 1. Reuse existing incomplete batch for THIS exact (guest, targetAccountUid) or freeze a new one.
        val existingBatch = dao.getLatestTransferBatch(guestWorkspaceId, targetAccountUid)?.takeIf {
            it.state != LocalTransferBatchState.COMPLETED
        }
        val batchId = existingBatch?.batchId ?: deterministicBatchId(guestWorkspaceId, targetAccountUid, now)

        val existingMappings = dao.getTransferItemsForAccount(guestWorkspaceId, targetAccountUid)
            .associateBy { Triple(it.sourceRecordType, it.sourceRecordId, it.sourceGeneration) }

        val frozenItemsToInsert = mutableListOf<LocalGuestTransferItemEntity>()

        // Freeze active guest invoices not already mapped for this target account
        val activeInvoices = dao.getActiveInvoicesWithItems(guestWorkspaceId)
        for (invWithItems in activeInvoices) {
            val inv = invWithItems.invoice
            val key = Triple(LocalTransferRecordType.INVOICE, inv.invoiceId, inv.localGeneration)
            if (key in existingMappings) continue

            val targetId = deterministicTargetId(
                sourceGuestWorkspaceId = guestWorkspaceId,
                recordType = LocalTransferRecordType.INVOICE,
                sourceRecordId = inv.invoiceId,
                sourceGeneration = inv.localGeneration,
                targetAccountUid = targetAccountUid,
            )
            val orderedLines = invWithItems.orderedLineItems()
            val payload = LocalOperationCodec.InvoiceOperationPayload(
                invoiceId = targetId,
                title = inv.title,
                amountMinor = inv.amountMinor,
                categories = LocalOperationCodec.decodeStringList(inv.categoriesJson),
                currencyCode = InvoiceCurrencyCode.fromWire(inv.currencyCode),
                customCurrencyLabel = inv.customCurrencyLabel,
                invoiceDateMs = inv.invoiceDateMs,
                notes = inv.notes,
                hasReceiptPhoto = inv.hasReceiptPhoto,
                receiptRef = inv.receiptRef,
                storageFormat = InvoiceStorageFormat.V2_SUBCOLLECTION,
                baseRevision = null,
                baseItemCount = orderedLines.size,
                originalCreatedAtSeconds = inv.createdAtSeconds,
                originalCreatedAtNanos = inv.createdAtNanos,
                legacyFingerprint = null,
                lineItems = orderedLines.map { line ->
                    NormalizedLineIntent(
                        slot = line.slot,
                        name = line.name,
                        category = com.example.data.InvoiceCategory.fromWire(line.category),
                        quantity = line.quantity,
                        unitPriceMinor = line.unitPriceMinor,
                        lineTotalMinor = line.lineTotalMinor,
                    )
                },
            )
            frozenItemsToInsert.add(
                LocalGuestTransferItemEntity(
                    batchId = batchId,
                    sourceGuestWorkspaceId = guestWorkspaceId,
                    sourceRecordType = LocalTransferRecordType.INVOICE,
                    sourceRecordId = inv.invoiceId,
                    sourceGeneration = inv.localGeneration,
                    targetAccountUid = targetAccountUid,
                    targetRecordId = targetId,
                    targetReceiptRef = null,
                    sourceReceiptRef = inv.receiptRef,
                    snapshotJson = LocalOperationCodec.encodeInvoicePayload(payload),
                    state = LocalTransferItemState.FROZEN,
                    errorMessage = null,
                    updatedAtMs = now,
                )
            )
        }

        // Freeze active guest incomes not already mapped for this target account
        val activeIncomes = dao.getActiveIncomes(guestWorkspaceId)
        for (inc in activeIncomes) {
            val key = Triple(LocalTransferRecordType.INCOME, inc.incomeId, inc.localGeneration)
            if (key in existingMappings) continue

            val targetId = deterministicTargetId(
                sourceGuestWorkspaceId = guestWorkspaceId,
                recordType = LocalTransferRecordType.INCOME,
                sourceRecordId = inc.incomeId,
                sourceGeneration = inc.localGeneration,
                targetAccountUid = targetAccountUid,
            )
            val payload = LocalOperationCodec.IncomeOperationPayload(
                incomeId = targetId,
                amountMinor = inc.amountMinor,
                periodType = CyclePeriod.fromWire(inc.periodType),
                cycleLabel = inc.cycleLabel,
                cycleStartLabel = inc.cycleStartLabel,
                source = inc.source,
                recordedAtMs = inc.recordedAtMs,
                updatesSelectedPeriod = false, // CRITICAL: NEVER overwrite target account selectedPeriod!
            )
            frozenItemsToInsert.add(
                LocalGuestTransferItemEntity(
                    batchId = batchId,
                    sourceGuestWorkspaceId = guestWorkspaceId,
                    sourceRecordType = LocalTransferRecordType.INCOME,
                    sourceRecordId = inc.incomeId,
                    sourceGeneration = inc.localGeneration,
                    targetAccountUid = targetAccountUid,
                    targetRecordId = targetId,
                    targetReceiptRef = null,
                    sourceReceiptRef = null,
                    snapshotJson = LocalOperationCodec.encodeIncomePayload(payload),
                    state = LocalTransferItemState.FROZEN,
                    errorMessage = null,
                    updatedAtMs = now,
                )
            )
        }

        val allItemsBeforeRun = (existingMappings.values + frozenItemsToInsert).filter {
            it.batchId == batchId || it.state != LocalTransferItemState.CONFIRMED
        }
        val batchEntity = LocalGuestTransferBatchEntity(
            batchId = batchId,
            sourceGuestWorkspaceId = guestWorkspaceId,
            targetAccountUid = targetAccountUid,
            targetAccountWorkspaceId = targetAccountWorkspaceId,
            consentedAtMs = existingBatch?.consentedAtMs ?: now,
            state = LocalTransferBatchState.IN_PROGRESS,
            totalItems = allItemsBeforeRun.size,
            completedItems = allItemsBeforeRun.count { it.state == LocalTransferItemState.CONFIRMED },
            failedItems = 0,
            updatedAtMs = now,
        )
        dao.createTransferBatchAtomically(batchEntity, frozenItemsToInsert)

        val itemsToProcess = dao.getTransferItemsForAccount(guestWorkspaceId, targetAccountUid)
            .filter { it.state != LocalTransferItemState.CONFIRMED }

        var receiptFailureCount = 0
        var pausedEarly = false

        // 2. Phase 2: Copy receipts + atomically merge each frozen record into target account workspace + outbox.
        for (item in itemsToProcess) {
            if (!shouldContinue() || (syncCoordinator != null && !syncCoordinator.isAuthorizedFor(targetAccountUid))) {
                pausedEarly = true
                dao.upsertTransferItem(
                    item.copy(
                        state = if (item.state == LocalTransferItemState.FROZEN) LocalTransferItemState.PAUSED else item.state,
                        updatedAtMs = clockMs(),
                    )
                )
                break
            }

            if (item.state == LocalTransferItemState.FROZEN || item.state == LocalTransferItemState.PAUSED) {
                val itemNow = clockMs()
                when (item.sourceRecordType) {
                    LocalTransferRecordType.INVOICE -> {
                        val frozenPayload = LocalOperationCodec.decodeInvoicePayload(item.snapshotJson)
                        var copiedTargetReceiptRef = item.targetReceiptRef
                        var effectiveHasReceipt = frozenPayload.hasReceiptPhoto

                        if (!item.sourceReceiptRef.isNullOrBlank() && copiedTargetReceiptRef == null) {
                            if (ReceiptAttachmentStore.isLocalReceiptRef(item.sourceReceiptRef)) {
                                val copyRes = localRepository.receiptCustody.copyGuestReceiptToAccount(
                                    guestWorkspaceId = guestWorkspaceId,
                                    guestOwnerScopeId = guestWorkspaceId,
                                    sourceReceiptRef = item.sourceReceiptRef,
                                    accountWorkspaceId = targetAccountWorkspaceId,
                                    targetAccountUid = targetAccountUid,
                                    targetRecordId = item.targetRecordId,
                                )
                                if (copyRes.isSuccess) {
                                    copiedTargetReceiptRef = copyRes.getOrThrow()
                                } else {
                                    // Preserve invoice financial record accurately; report missing local receipt honestly.
                                    receiptFailureCount++
                                    copiedTargetReceiptRef = null
                                    effectiveHasReceipt = false
                                }
                            } else {
                                // Legacy content:// URI preserved if permitted
                                copiedTargetReceiptRef = item.sourceReceiptRef
                            }
                        }

                        val targetPayload = frozenPayload.copy(
                            invoiceId = item.targetRecordId,
                            hasReceiptPhoto = effectiveHasReceipt,
                            receiptRef = copiedTargetReceiptRef,
                        )

                        val targetInvoice = LocalInvoiceEntity(
                            workspaceId = targetAccountWorkspaceId,
                            invoiceId = item.targetRecordId,
                            title = targetPayload.title,
                            amountMinor = targetPayload.amountMinor,
                            categoriesJson = LocalOperationCodec.encodeStringList(targetPayload.categories),
                            currencyCode = targetPayload.currencyCode.wireValue,
                            customCurrencyLabel = targetPayload.customCurrencyLabel,
                            invoiceDateMs = targetPayload.invoiceDateMs,
                            notes = targetPayload.notes,
                            hasReceiptPhoto = targetPayload.hasReceiptPhoto,
                            receiptRef = targetPayload.receiptRef,
                            storageFormat = InvoiceStorageFormat.V2_SUBCOLLECTION.name,
                            schemaVersion = InvoiceV2Codec.SCHEMA_VERSION_V2,
                            remoteRevision = null,
                            remoteItemCount = targetPayload.lineItems.size,
                            legacyFingerprint = null,
                            createdAtSeconds = targetPayload.originalCreatedAtSeconds ?: (itemNow / 1000L),
                            createdAtNanos = targetPayload.originalCreatedAtNanos ?: 0,
                            updatedAtMs = itemNow,
                            localGeneration = 1L,
                            deletedLocally = false,
                            remoteDeletedTombstone = false,
                            syncStatus = LocalSyncStatus.PENDING_SYNC,
                            conflictMessage = null,
                        )
                        val targetLines = targetPayload.lineItems.map { line ->
                            LocalInvoiceLineItemEntity(
                                workspaceId = targetAccountWorkspaceId,
                                invoiceId = item.targetRecordId,
                                slot = line.slot,
                                name = line.name,
                                category = line.category.wireValue,
                                quantity = line.quantity,
                                unitPriceMinor = line.unitPriceMinor,
                                lineTotalMinor = line.lineTotalMinor,
                            )
                        }
                        val outboxId = "op_tr_${item.targetRecordId}"
                        localRepository.database.withTransaction {
                            val existingOutbox = dao.getOutboxOperation(outboxId)
                            val outboxOp = if (existingOutbox != null) {
                                existingOutbox
                            } else {
                                val seq = localRepository.nextMonotonicOutboxSequenceInTx(
                                    workspaceId = targetAccountWorkspaceId,
                                    nowMs = itemNow,
                                )
                                val sequencedPayload = targetPayload.copy(
                                    intentSeq = seq,
                                    targetLocalGeneration = 1L,
                                    hasExplicitPreviousReceiptMetadata = true,
                                )
                                LocalOutboxOperationEntity(
                                    operationId = outboxId,
                                    workspaceId = targetAccountWorkspaceId,
                                    accountUid = targetAccountUid,
                                    targetType = LocalOutboxTargetType.INVOICE,
                                    operationType = LocalOutboxOpType.CREATE,
                                    targetRecordId = item.targetRecordId,
                                    payloadJson = LocalOperationCodec.encodeInvoicePayload(sequencedPayload),
                                    expectedRemoteRevision = null,
                                    expectedLegacyFingerprint = null,
                                    expectedIncomeTargetJson = null,
                                    state = LocalOutboxState.PENDING,
                                    attemptCount = 0,
                                    lastAttemptMs = null,
                                    lastErrorMessage = null,
                                    conflictExistingId = null,
                                    createdAtMs = itemNow,
                                    updatedAtMs = itemNow,
                                )
                            }
                            val updatedItem = item.copy(
                                targetReceiptRef = copiedTargetReceiptRef,
                                state = LocalTransferItemState.QUEUED_REMOTE,
                                errorMessage = null,
                                updatedAtMs = itemNow,
                            )
                            dao.applyTransferredInvoiceAtomically(
                                targetInvoice = targetInvoice,
                                targetLines = targetLines,
                                outboxOp = outboxOp,
                                transferItem = updatedItem,
                            )
                        }
                    }

                    LocalTransferRecordType.INCOME -> {
                        val frozenPayload = LocalOperationCodec.decodeIncomePayload(item.snapshotJson)
                            .copy(incomeId = item.targetRecordId, updatesSelectedPeriod = false)
                        val targetIncome = LocalIncomeEntity(
                            workspaceId = targetAccountWorkspaceId,
                            incomeId = item.targetRecordId,
                            amountMinor = frozenPayload.amountMinor,
                            periodType = frozenPayload.periodType.wireValue,
                            cycleLabel = frozenPayload.cycleLabel,
                            cycleStartLabel = frozenPayload.cycleStartLabel,
                            source = frozenPayload.source,
                            recordedAtMs = frozenPayload.recordedAtMs,
                            createdAtSeconds = itemNow / 1000L,
                            createdAtNanos = 0,
                            updatedAtMs = itemNow,
                            localGeneration = 1L,
                            deletedLocally = false,
                            syncStatus = LocalSyncStatus.PENDING_SYNC,
                            conflictMessage = null,
                        )
                        val outboxId = "op_tr_${item.targetRecordId}"
                        localRepository.database.withTransaction {
                            val existingOutbox = dao.getOutboxOperation(outboxId)
                            val outboxOp = if (existingOutbox != null) {
                                existingOutbox
                            } else {
                                val seq = localRepository.nextMonotonicOutboxSequenceInTx(
                                    workspaceId = targetAccountWorkspaceId,
                                    nowMs = itemNow,
                                )
                                val sequencedPayload = frozenPayload.copy(
                                    intentSeq = seq,
                                    targetLocalGeneration = 1L,
                                )
                                LocalOutboxOperationEntity(
                                    operationId = outboxId,
                                    workspaceId = targetAccountWorkspaceId,
                                    accountUid = targetAccountUid,
                                    targetType = LocalOutboxTargetType.INCOME,
                                    operationType = LocalOutboxOpType.HISTORICAL_INCOME_CREATE,
                                    targetRecordId = item.targetRecordId,
                                    payloadJson = LocalOperationCodec.encodeIncomePayload(sequencedPayload),
                                    expectedRemoteRevision = null,
                                    expectedLegacyFingerprint = null,
                                    expectedIncomeTargetJson = null,
                                    state = LocalOutboxState.PENDING,
                                    attemptCount = 0,
                                    lastAttemptMs = null,
                                    lastErrorMessage = null,
                                    conflictExistingId = null,
                                    createdAtMs = itemNow,
                                    updatedAtMs = itemNow,
                                )
                            }
                            val updatedItem = item.copy(
                                state = LocalTransferItemState.QUEUED_REMOTE,
                                errorMessage = null,
                                updatedAtMs = itemNow,
                            )
                            dao.applyTransferredIncomeAtomically(
                                targetIncome = targetIncome,
                                outboxOp = outboxOp,
                                transferItem = updatedItem,
                            )
                        }
                    }
                }
            }

            onProgress(
                GuestTransferProgress(
                    batchId = batchId,
                    totalItems = batchEntity.totalItems,
                    completedItems = dao.getTransferItemsForAccount(guestWorkspaceId, targetAccountUid)
                        .count { it.state == LocalTransferItemState.CONFIRMED || it.state == LocalTransferItemState.QUEUED_REMOTE },
                    failedItems = receiptFailureCount,
                    state = LocalTransferBatchState.IN_PROGRESS,
                )
            )
        }

        // 3. Phase 3: Dispatch queued outbox operations to cloud if syncCoordinator is attached & authorized.
        if (!pausedEarly && syncCoordinator != null && syncCoordinator.isAuthorizedFor(targetAccountUid)) {
            syncCoordinator.dispatchOutboxOnce(targetAccountWorkspaceId, targetAccountUid)
        }

        // 4. Reconcile exact transfer item states against durable outbox status.
        val allAccountItems = dao.getTransferItemsForAccount(guestWorkspaceId, targetAccountUid)
        var confirmedCount = 0
        var queuedCount = 0
        var conflictCount = 0
        var pausedOrFailedCount = 0

        for (item in allAccountItems) {
            if (item.state == LocalTransferItemState.CONFIRMED) {
                confirmedCount++
                continue
            }
            val outboxOp = dao.getOutboxOperation("op_tr_${item.targetRecordId}")
            val reconciledState = when (outboxOp?.state) {
                LocalOutboxState.CONFIRMED -> LocalTransferItemState.CONFIRMED
                LocalOutboxState.CONFLICT -> LocalTransferItemState.CONFLICT
                LocalOutboxState.PAUSED_AUTH -> LocalTransferItemState.PAUSED
                LocalOutboxState.PENDING,
                LocalOutboxState.IN_FLIGHT,
                LocalOutboxState.AMBIGUOUS -> LocalTransferItemState.QUEUED_REMOTE
                null -> item.state
                else -> item.state
            }
            if (reconciledState != item.state || outboxOp?.lastErrorMessage != item.errorMessage) {
                dao.upsertTransferItem(
                    item.copy(
                        state = reconciledState,
                        errorMessage = outboxOp?.lastErrorMessage,
                        updatedAtMs = clockMs(),
                    )
                )
            }
            when (reconciledState) {
                LocalTransferItemState.CONFIRMED -> confirmedCount++
                LocalTransferItemState.QUEUED_REMOTE -> queuedCount++
                LocalTransferItemState.CONFLICT -> conflictCount++
                else -> pausedOrFailedCount++
            }
        }

        val finalState = when {
            conflictCount > 0 -> LocalTransferBatchState.CONFLICT
            pausedEarly || pausedOrFailedCount > 0 || queuedCount > 0 -> LocalTransferBatchState.PARTIAL_PAUSED
            else -> LocalTransferBatchState.COMPLETED
        }

        dao.upsertTransferBatch(
            batchEntity.copy(
                state = finalState,
                totalItems = allAccountItems.size,
                completedItems = confirmedCount,
                failedItems = conflictCount + pausedOrFailedCount,
                updatedAtMs = clockMs(),
            )
        )

        onProgress(
            GuestTransferProgress(
                batchId = batchId,
                totalItems = allAccountItems.size,
                completedItems = confirmedCount,
                failedItems = conflictCount + pausedOrFailedCount,
                state = finalState,
            )
        )

        return GuestTransferResult(
            batchId = batchId,
            totalItems = allAccountItems.size,
            completedItems = confirmedCount,
            queuedPendingSyncItems = queuedCount,
            conflictItems = conflictCount,
            pausedOrFailedItems = pausedOrFailedCount,
            finalState = finalState,
            receiptFailureCount = receiptFailureCount,
        )
    }
}
