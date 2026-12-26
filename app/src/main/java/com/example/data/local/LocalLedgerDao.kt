package com.example.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

data class LocalWorkspaceAtomicBundle(
    val workspace: LocalWorkspaceEntity?,
    val invoicesWithItems: List<LocalInvoiceWithItems>,
    val incomes: List<LocalIncomeEntity>,
    val unconfirmedOutbox: List<LocalOutboxOperationEntity>,
)

data class LocalReceiptRefCheckBundle(
    val invoiceCount: Int,
    val draftCount: Int,
    val transferCount: Int,
    val unconfirmedInvoiceOutbox: List<LocalOutboxOperationEntity>,
    val receiptEntity: LocalReceiptEntity?,
)

@Dao
interface LocalLedgerDao {

    // ---- Workspace Choice ----

    @Query("SELECT * FROM app_workspace_choice WHERE singletonId = 1 LIMIT 1")
    suspend fun getWorkspaceChoice(): AppWorkspaceChoiceEntity?

    @Query("SELECT * FROM app_workspace_choice WHERE singletonId = 1 LIMIT 1")
    fun observeWorkspaceChoice(): Flow<AppWorkspaceChoiceEntity?>

    @Upsert
    suspend fun upsertWorkspaceChoice(choice: AppWorkspaceChoiceEntity)

    // ---- Workspaces ----

    @Query("SELECT * FROM local_workspaces WHERE workspaceId = :workspaceId LIMIT 1")
    suspend fun getWorkspace(workspaceId: String): LocalWorkspaceEntity?

    @Query("SELECT * FROM local_workspaces WHERE workspaceId = :workspaceId LIMIT 1")
    fun observeWorkspace(workspaceId: String): Flow<LocalWorkspaceEntity?>

    @Query("SELECT * FROM local_workspaces WHERE accountUid = :accountUid LIMIT 1")
    suspend fun getWorkspaceByAccountUid(accountUid: String): LocalWorkspaceEntity?

    @Upsert
    suspend fun upsertWorkspace(workspace: LocalWorkspaceEntity)

    @Query(
        """
        UPDATE local_workspaces
        SET selectedPeriod = :period, localGeneration = localGeneration + 1, updatedAtMs = :updatedAtMs
        WHERE workspaceId = :workspaceId
        """
    )
    suspend fun updateWorkspacePeriod(workspaceId: String, period: String, updatedAtMs: Long)

    @Query(
        """
        UPDATE local_workspaces
        SET selectedPeriod = :period, localGeneration = :nextGeneration, updatedAtMs = :updatedAtMs
        WHERE workspaceId = :workspaceId
        """
    )
    suspend fun updateWorkspacePeriodWithGeneration(
        workspaceId: String,
        period: String,
        nextGeneration: Long,
        updatedAtMs: Long,
    )

    @Query(
        """
        UPDATE local_workspaces
        SET localGeneration = CASE WHEN localGeneration < :nextGeneration THEN :nextGeneration ELSE localGeneration END,
            updatedAtMs = :updatedAtMs
        WHERE workspaceId = :workspaceId
        """
    )
    suspend fun bumpWorkspaceGeneration(
        workspaceId: String,
        nextGeneration: Long,
        updatedAtMs: Long,
    )

    @Query(
        """
        UPDATE local_workspaces
        SET cloudCoverageState = :coverageState,
            lastConfirmedSyncMs = COALESCE(:lastConfirmedSyncMs, lastConfirmedSyncMs),
            updatedAtMs = :updatedAtMs
        WHERE workspaceId = :workspaceId
        """
    )
    suspend fun updateWorkspaceCoverage(
        workspaceId: String,
        coverageState: String,
        lastConfirmedSyncMs: Long?,
        updatedAtMs: Long,
    )

    @Transaction
    suspend fun readWorkspaceSnapshotAtomically(workspaceId: String): LocalWorkspaceAtomicBundle {
        val ws = getWorkspace(workspaceId)
        val invoices = getActiveInvoicesWithItems(workspaceId)
        val incomes = getActiveIncomes(workspaceId)
        val outbox = getUnconfirmedOutbox(workspaceId)
        return LocalWorkspaceAtomicBundle(
            workspace = ws,
            invoicesWithItems = invoices,
            incomes = incomes,
            unconfirmedOutbox = outbox,
        )
    }

    // ---- Invoices & Line Items ----

    @Transaction
    @Query(
        """
        SELECT * FROM local_invoices
        WHERE workspaceId = :workspaceId
          AND deletedLocally = 0
          AND remoteDeletedTombstone = 0
        ORDER BY invoiceDateMs DESC, invoiceId DESC
        """
    )
    fun observeActiveInvoicesWithItems(workspaceId: String): Flow<List<LocalInvoiceWithItems>>

    @Transaction
    @Query(
        """
        SELECT * FROM local_invoices
        WHERE workspaceId = :workspaceId
          AND deletedLocally = 0
          AND remoteDeletedTombstone = 0
        ORDER BY invoiceDateMs DESC, invoiceId DESC
        """
    )
    suspend fun getActiveInvoicesWithItems(workspaceId: String): List<LocalInvoiceWithItems>

    @Transaction
    @Query(
        """
        SELECT * FROM local_invoices
        WHERE workspaceId = :workspaceId
        ORDER BY invoiceDateMs DESC, invoiceId DESC
        """
    )
    suspend fun getAllInvoicesWithItems(workspaceId: String): List<LocalInvoiceWithItems>

    @Transaction
    @Query(
        """
        SELECT * FROM local_invoices
        WHERE workspaceId = :workspaceId AND invoiceId = :invoiceId
        LIMIT 1
        """
    )
    suspend fun getInvoiceWithItems(workspaceId: String, invoiceId: String): LocalInvoiceWithItems?

    @Query("SELECT * FROM local_invoices WHERE workspaceId = :workspaceId AND invoiceId = :invoiceId LIMIT 1")
    suspend fun getInvoiceEntity(workspaceId: String, invoiceId: String): LocalInvoiceEntity?

    @Query(
        """
        SELECT COUNT(*) FROM local_invoices
        WHERE workspaceId = :workspaceId AND deletedLocally = 0 AND remoteDeletedTombstone = 0
        """
    )
    suspend fun countActiveInvoices(workspaceId: String): Int

    @Upsert
    suspend fun upsertInvoice(invoice: LocalInvoiceEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertInvoiceLineItems(items: List<LocalInvoiceLineItemEntity>)

    @Query("DELETE FROM local_invoice_line_items WHERE workspaceId = :workspaceId AND invoiceId = :invoiceId")
    suspend fun deleteLineItemsForInvoice(workspaceId: String, invoiceId: String)

    @Query("DELETE FROM local_invoices WHERE workspaceId = :workspaceId AND invoiceId = :invoiceId")
    suspend fun deleteInvoiceHard(workspaceId: String, invoiceId: String)

    @Transaction
    suspend fun upsertInvoiceAtomically(
        invoice: LocalInvoiceEntity,
        lineItems: List<LocalInvoiceLineItemEntity>,
    ) {
        upsertInvoice(invoice)
        deleteLineItemsForInvoice(invoice.workspaceId, invoice.invoiceId)
        if (lineItems.isNotEmpty()) {
            upsertInvoiceLineItems(lineItems)
        }
    }

    @Transaction
    suspend fun saveInvoiceWithOptionalOutbox(
        invoice: LocalInvoiceEntity,
        lineItems: List<LocalInvoiceLineItemEntity>,
        outboxOp: LocalOutboxOperationEntity?,
    ) {
        upsertInvoiceAtomically(invoice, lineItems)
        if (outboxOp != null) {
            upsertOutboxOperation(outboxOp)
        }
    }

    @Transaction
    suspend fun markInvoiceDeletedWithOptionalOutbox(
        workspaceId: String,
        invoiceId: String,
        updatedAtMs: Long,
        syncStatus: String,
        hardDeleteLocal: Boolean,
        outboxOp: LocalOutboxOperationEntity?,
    ) {
        if (hardDeleteLocal) {
            deleteInvoiceHard(workspaceId, invoiceId)
        } else {
            val existing = getInvoiceEntity(workspaceId, invoiceId)
            if (existing != null) {
                upsertInvoice(
                    existing.copy(
                        deletedLocally = true,
                        updatedAtMs = updatedAtMs,
                        localGeneration = existing.localGeneration + 1L,
                        syncStatus = syncStatus,
                        conflictMessage = null,
                    )
                )
            }
        }
        if (outboxOp != null) {
            upsertOutboxOperation(outboxOp)
        }
    }

    // ---- Incomes ----

    @Query(
        """
        SELECT * FROM local_incomes
        WHERE workspaceId = :workspaceId AND deletedLocally = 0
        ORDER BY recordedAtMs ASC, incomeId ASC
        """
    )
    fun observeActiveIncomes(workspaceId: String): Flow<List<LocalIncomeEntity>>

    @Query(
        """
        SELECT * FROM local_incomes
        WHERE workspaceId = :workspaceId AND deletedLocally = 0
        ORDER BY recordedAtMs ASC, incomeId ASC
        """
    )
    suspend fun getActiveIncomes(workspaceId: String): List<LocalIncomeEntity>

    @Query(
        """
        SELECT * FROM local_incomes
        WHERE workspaceId = :workspaceId
        ORDER BY recordedAtMs ASC, incomeId ASC
        """
    )
    suspend fun getAllIncomes(workspaceId: String): List<LocalIncomeEntity>

    @Query("SELECT * FROM local_incomes WHERE workspaceId = :workspaceId AND incomeId = :incomeId LIMIT 1")
    suspend fun getIncomeEntity(workspaceId: String, incomeId: String): LocalIncomeEntity?

    @Query("SELECT COUNT(*) FROM local_incomes WHERE workspaceId = :workspaceId AND deletedLocally = 0")
    suspend fun countActiveIncomes(workspaceId: String): Int

    @Upsert
    suspend fun upsertIncome(income: LocalIncomeEntity)

    @Query("DELETE FROM local_incomes WHERE workspaceId = :workspaceId AND incomeId = :incomeId")
    suspend fun deleteIncomeHard(workspaceId: String, incomeId: String)

    @Transaction
    suspend fun saveIncomeAndPeriodWithOptionalOutbox(
        income: LocalIncomeEntity,
        updateWorkspacePeriodTo: String?,
        outboxOp: LocalOutboxOperationEntity?,
    ) {
        upsertIncome(income)
        if (updateWorkspacePeriodTo != null) {
            updateWorkspacePeriod(
                workspaceId = income.workspaceId,
                period = updateWorkspacePeriodTo,
                updatedAtMs = income.updatedAtMs,
            )
        }
        if (outboxOp != null) {
            upsertOutboxOperation(outboxOp)
        }
    }

    @Transaction
    suspend fun markIncomeDeletedWithOptionalOutbox(
        workspaceId: String,
        incomeId: String,
        updatedAtMs: Long,
        syncStatus: String,
        hardDeleteLocal: Boolean,
        outboxOp: LocalOutboxOperationEntity?,
    ) {
        if (hardDeleteLocal) {
            deleteIncomeHard(workspaceId, incomeId)
        } else {
            val existing = getIncomeEntity(workspaceId, incomeId)
            if (existing != null) {
                upsertIncome(
                    existing.copy(
                        deletedLocally = true,
                        updatedAtMs = updatedAtMs,
                        localGeneration = existing.localGeneration + 1L,
                        syncStatus = syncStatus,
                        conflictMessage = null,
                    )
                )
            }
        }
        if (outboxOp != null) {
            upsertOutboxOperation(outboxOp)
        }
    }

    // ---- Receipts Custody ----

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertReceipt(receipt: LocalReceiptEntity)

    @Query("SELECT * FROM local_receipts WHERE workspaceId = :workspaceId AND receiptRef = :receiptRef LIMIT 1")
    suspend fun getReceipt(workspaceId: String, receiptRef: String): LocalReceiptEntity?

    @Query("SELECT * FROM local_receipts WHERE workspaceId = :workspaceId")
    suspend fun getReceiptsForWorkspace(workspaceId: String): List<LocalReceiptEntity>

    @Query(
        """
        UPDATE local_receipts
        SET custodyState = :custodyState, ownerRecordId = :ownerRecordId, updatedAtMs = :updatedAtMs
        WHERE workspaceId = :workspaceId AND receiptRef = :receiptRef
        """
    )
    suspend fun updateReceiptCustody(
        workspaceId: String,
        receiptRef: String,
        custodyState: String,
        ownerRecordId: String?,
        updatedAtMs: Long,
    )

    @Query("DELETE FROM local_receipts WHERE workspaceId = :workspaceId AND receiptRef = :receiptRef")
    suspend fun deleteReceiptRow(workspaceId: String, receiptRef: String)

    @Query(
        """
        SELECT COUNT(*) FROM local_invoices
        WHERE workspaceId = :workspaceId AND receiptRef = :receiptRef AND remoteDeletedTombstone = 0
        """
    )
    suspend fun countInvoicesReferencingReceipt(workspaceId: String, receiptRef: String): Int

    @Query(
        """
        SELECT COUNT(*) FROM local_drafts
        WHERE workspaceId = :workspaceId
          AND (stagedReceiptRef = :receiptRef OR committedReceiptRef = :receiptRef)
        """
    )
    suspend fun countDraftsReferencingReceipt(workspaceId: String, receiptRef: String): Int

    @Query(
        """
        SELECT COUNT(*) FROM local_outbox_operations
        WHERE workspaceId = :workspaceId
          AND state != 'CONFIRMED'
          AND payloadJson LIKE '%' || :receiptRef || '%'
        """
    )
    suspend fun countActiveOutboxReferencingReceipt(workspaceId: String, receiptRef: String): Int

    @Query(
        """
        SELECT COUNT(*) FROM local_guest_transfer_items
        WHERE (sourceGuestWorkspaceId = :workspaceId AND sourceReceiptRef = :receiptRef)
           OR (targetReceiptRef = :receiptRef)
        """
    )
    suspend fun countTransferItemsReferencingReceipt(workspaceId: String, receiptRef: String): Int

    @Query(
        """
        SELECT * FROM local_outbox_operations
        WHERE workspaceId = :workspaceId
          AND targetType = 'INVOICE'
          AND state != 'CONFIRMED'
        """
    )
    suspend fun getUnconfirmedInvoiceOutbox(workspaceId: String): List<LocalOutboxOperationEntity>

    @Transaction
    suspend fun readReceiptRefCheckAtomically(
        workspaceId: String,
        receiptRef: String,
    ): LocalReceiptRefCheckBundle = LocalReceiptRefCheckBundle(
        invoiceCount = countInvoicesReferencingReceipt(workspaceId, receiptRef),
        draftCount = countDraftsReferencingReceipt(workspaceId, receiptRef),
        transferCount = countTransferItemsReferencingReceipt(workspaceId, receiptRef),
        unconfirmedInvoiceOutbox = getUnconfirmedInvoiceOutbox(workspaceId),
        receiptEntity = getReceipt(workspaceId, receiptRef),
    )

    // ---- Outbox Operations ----

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertOutboxOperation(op: LocalOutboxOperationEntity)

    @Query(
        """
        SELECT * FROM local_outbox_operations
        WHERE workspaceId = :workspaceId AND state != 'CONFIRMED'
        ORDER BY createdAtMs ASC, operationId ASC
        """
    )
    fun observeUnconfirmedOutbox(workspaceId: String): Flow<List<LocalOutboxOperationEntity>>

    @Query(
        """
        SELECT * FROM local_outbox_operations
        WHERE workspaceId = :workspaceId AND state != 'CONFIRMED'
        ORDER BY createdAtMs ASC, operationId ASC
        """
    )
    suspend fun getUnconfirmedOutbox(workspaceId: String): List<LocalOutboxOperationEntity>

    @Query(
        """
        SELECT * FROM local_outbox_operations
        WHERE workspaceId = :workspaceId
          AND targetType = :targetType
          AND targetRecordId = :targetRecordId
          AND state != 'CONFIRMED'
        ORDER BY createdAtMs ASC, operationId ASC
        """
    )
    suspend fun getUnconfirmedOutboxForRecord(
        workspaceId: String,
        targetType: String,
        targetRecordId: String,
    ): List<LocalOutboxOperationEntity>

    @Query("SELECT * FROM local_outbox_operations WHERE operationId = :operationId LIMIT 1")
    suspend fun getOutboxOperation(operationId: String): LocalOutboxOperationEntity?

    @Query(
        """
        UPDATE local_outbox_operations
        SET state = :newState, updatedAtMs = :updatedAtMs
        WHERE workspaceId = :workspaceId AND state = :currentState
        """
    )
    suspend fun transitionOutboxStateBulk(
        workspaceId: String,
        currentState: String,
        newState: String,
        updatedAtMs: Long,
    ): Int

    @Query(
        """
        UPDATE local_outbox_operations
        SET state = :newState,
            attemptCount = :attemptCount,
            lastAttemptMs = :lastAttemptMs,
            lastErrorMessage = :lastErrorMessage,
            conflictExistingId = :conflictExistingId,
            updatedAtMs = :updatedAtMs
        WHERE operationId = :operationId
        """
    )
    suspend fun updateOutboxOperationStatus(
        operationId: String,
        newState: String,
        attemptCount: Int,
        lastAttemptMs: Long?,
        lastErrorMessage: String?,
        conflictExistingId: String?,
        updatedAtMs: Long,
    )

    @Query("DELETE FROM local_outbox_operations WHERE operationId = :operationId")
    suspend fun deleteOutboxOperation(operationId: String)

    @Query("SELECT operationId FROM local_outbox_operations WHERE workspaceId = :workspaceId")
    suspend fun getAllOutboxOperationIds(workspaceId: String): List<String>

    @Query(
        """
        UPDATE local_outbox_operations
        SET state = 'IN_FLIGHT',
            attemptCount = :nextAttempt,
            lastAttemptMs = :attemptNowMs,
            lastErrorMessage = NULL,
            updatedAtMs = :attemptNowMs
        WHERE operationId = :operationId
          AND workspaceId = :workspaceId
          AND accountUid = :accountUid
          AND state IN ('PENDING', 'AMBIGUOUS')
        """
    )
    suspend fun claimOutboxOperation(
        operationId: String,
        workspaceId: String,
        accountUid: String,
        nextAttempt: Int,
        attemptNowMs: Long,
    ): Int

    @Query(
        """
        UPDATE local_outbox_operations
        SET payloadJson = :payloadJson, updatedAtMs = :updatedAtMs
        WHERE operationId = :operationId
        """
    )
    suspend fun updateOutboxPayloadJson(
        operationId: String,
        payloadJson: String,
        updatedAtMs: Long,
    )

    @Query(
        """
        DELETE FROM local_outbox_operations
        WHERE workspaceId = :workspaceId
          AND targetType = 'PROFILE_PERIOD'
          AND state IN ('PENDING', 'PAUSED_AUTH')
        """
    )
    suspend fun supersedePendingPeriodOutbox(workspaceId: String)

    @Query(
        """
        DELETE FROM local_outbox_operations
        WHERE workspaceId = :workspaceId
          AND targetType = 'PROFILE_PERIOD'
          AND state IN ('PENDING', 'PAUSED_AUTH')
          AND attemptCount = 0
        """
    )
    suspend fun supersedeUnattemptedPendingPeriodOutbox(workspaceId: String)

    // ---- Durable Drafts ----

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertDraft(draft: LocalDraftEntity)

    @Query("SELECT * FROM local_drafts WHERE workspaceId = :workspaceId AND draftKind = :draftKind LIMIT 1")
    suspend fun getDraft(workspaceId: String, draftKind: String): LocalDraftEntity?

    @Query("DELETE FROM local_drafts WHERE workspaceId = :workspaceId AND draftKind = :draftKind")
    suspend fun deleteDraft(workspaceId: String, draftKind: String)

    // ---- Guest Transfer Batches & Items ----

    @Upsert
    suspend fun upsertTransferBatch(batch: LocalGuestTransferBatchEntity)

    @Query("SELECT * FROM local_guest_transfer_batches WHERE batchId = :batchId LIMIT 1")
    suspend fun getTransferBatch(batchId: String): LocalGuestTransferBatchEntity?

    @Query(
        """
        SELECT * FROM local_guest_transfer_batches
        WHERE sourceGuestWorkspaceId = :sourceGuestWorkspaceId
          AND targetAccountUid = :targetAccountUid
        ORDER BY consentedAtMs DESC
        LIMIT 1
        """
    )
    suspend fun getLatestTransferBatch(
        sourceGuestWorkspaceId: String,
        targetAccountUid: String,
    ): LocalGuestTransferBatchEntity?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertTransferItemsIgnore(items: List<LocalGuestTransferItemEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertTransferItem(item: LocalGuestTransferItemEntity)

    @Query("SELECT * FROM local_guest_transfer_items WHERE batchId = :batchId ORDER BY sourceRecordType ASC, sourceRecordId ASC")
    suspend fun getTransferItemsForBatch(batchId: String): List<LocalGuestTransferItemEntity>

    @Query(
        """
        SELECT * FROM local_guest_transfer_items
        WHERE sourceGuestWorkspaceId = :sourceGuestWorkspaceId
          AND targetAccountUid = :targetAccountUid
        """
    )
    suspend fun getTransferItemsForAccount(
        sourceGuestWorkspaceId: String,
        targetAccountUid: String,
    ): List<LocalGuestTransferItemEntity>

    @Query(
        """
        SELECT * FROM local_guest_transfer_items
        WHERE sourceGuestWorkspaceId = :sourceGuestWorkspaceId
          AND sourceRecordType = :sourceRecordType
          AND sourceRecordId = :sourceRecordId
          AND sourceGeneration = :sourceGeneration
          AND targetAccountUid = :targetAccountUid
        LIMIT 1
        """
    )
    suspend fun findTransferItem(
        sourceGuestWorkspaceId: String,
        sourceRecordType: String,
        sourceRecordId: String,
        sourceGeneration: Long,
        targetAccountUid: String,
    ): LocalGuestTransferItemEntity?

    @Transaction
    suspend fun createTransferBatchAtomically(
        batch: LocalGuestTransferBatchEntity,
        items: List<LocalGuestTransferItemEntity>,
    ) {
        upsertTransferBatch(batch)
        if (items.isNotEmpty()) {
            insertTransferItemsIgnore(items)
        }
    }

    @Transaction
    suspend fun applyTransferredInvoiceAtomically(
        targetInvoice: LocalInvoiceEntity,
        targetLines: List<LocalInvoiceLineItemEntity>,
        outboxOp: LocalOutboxOperationEntity,
        transferItem: LocalGuestTransferItemEntity,
    ) {
        upsertInvoiceAtomically(targetInvoice, targetLines)
        upsertOutboxOperation(outboxOp)
        upsertTransferItem(transferItem)
    }

    @Transaction
    suspend fun applyTransferredIncomeAtomically(
        targetIncome: LocalIncomeEntity,
        outboxOp: LocalOutboxOperationEntity,
        transferItem: LocalGuestTransferItemEntity,
    ) {
        // Deliberately NEVER modifies target workspace selectedPeriod!
        upsertIncome(targetIncome)
        upsertOutboxOperation(outboxOp)
        upsertTransferItem(transferItem)
    }
}
