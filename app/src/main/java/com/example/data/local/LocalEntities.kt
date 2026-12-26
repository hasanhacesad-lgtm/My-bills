package com.example.data.local

import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.Relation

object LocalWorkspaceMode {
    const val UNDECIDED = "UNDECIDED"
    const val GUEST = "GUEST"
    const val ACCOUNT = "ACCOUNT"
}

object LocalWorkspaceType {
    const val GUEST = "GUEST"
    const val ACCOUNT = "ACCOUNT"
}

object LocalCloudCoverageState {
    const val LOCAL_ONLY = "LOCAL_ONLY"
    const val COLD_UNKNOWN = "COLD_UNKNOWN"
    const val HYDRATED_CONFIRMED = "HYDRATED_CONFIRMED"
    const val PARTIAL_STALE = "PARTIAL_STALE"
}

object LocalSyncStatus {
    const val LOCAL_ONLY = "LOCAL_ONLY"
    const val SYNCED = "SYNCED"
    const val PENDING_SYNC = "PENDING_SYNC"
    const val AMBIGUOUS = "AMBIGUOUS"
    const val CONFLICT = "CONFLICT"
}

object LocalReceiptCustodyState {
    const val STAGED = "STAGED"
    const val COMMITTED = "COMMITTED"
    const val HELD_BY_OUTBOX = "HELD_BY_OUTBOX"
    const val HELD_BY_DRAFT = "HELD_BY_DRAFT"
    const val HELD_BY_TRANSFER = "HELD_BY_TRANSFER"
    const val ORPHAN_DELETABLE = "ORPHAN_DELETABLE"
}

object LocalOutboxTargetType {
    const val INVOICE = "INVOICE"
    const val INCOME = "INCOME"
    const val PROFILE_PERIOD = "PROFILE_PERIOD"
}

object LocalOutboxOpType {
    const val CREATE = "CREATE"
    const val UPDATE = "UPDATE"
    const val DELETE = "DELETE"
    const val UPGRADE_V1_TO_V2 = "UPGRADE_V1_TO_V2"
    const val HISTORICAL_INCOME_CREATE = "HISTORICAL_INCOME_CREATE"
    const val UPDATE_PERIOD = "UPDATE_PERIOD"
}

object LocalOutboxState {
    const val PENDING = "PENDING"
    const val IN_FLIGHT = "IN_FLIGHT"
    const val AMBIGUOUS = "AMBIGUOUS"
    const val CONFIRMED = "CONFIRMED"
    const val CONFLICT = "CONFLICT"
    const val PAUSED_AUTH = "PAUSED_AUTH"
}

object LocalDraftKind {
    const val NEW_INVOICE = "NEW_INVOICE"
    const val EDIT_INVOICE = "EDIT_INVOICE"
    const val INCOME_ENTRY = "INCOME_ENTRY"
}

object LocalTransferBatchState {
    const val CONSENTED = "CONSENTED"
    const val IN_PROGRESS = "IN_PROGRESS"
    const val PARTIAL_PAUSED = "PARTIAL_PAUSED"
    const val COMPLETED = "COMPLETED"
    const val CONFLICT = "CONFLICT"
}

object LocalTransferItemState {
    const val FROZEN = "FROZEN"
    const val COPIED_LOCAL = "COPIED_LOCAL"
    const val QUEUED_REMOTE = "QUEUED_REMOTE"
    const val CONFIRMED = "CONFIRMED"
    const val CONFLICT = "CONFLICT"
    const val PAUSED = "PAUSED"
}

object LocalTransferRecordType {
    const val INVOICE = "INVOICE"
    const val INCOME = "INCOME"
}

@Entity(tableName = "app_workspace_choice")
data class AppWorkspaceChoiceEntity(
    @PrimaryKey val singletonId: Int = 1,
    val activeMode: String,
    val guestWorkspaceId: String,
    val lastAccountUid: String?,
    val updatedAtMs: Long,
)

@Entity(
    tableName = "local_workspaces",
    indices = [
        Index(value = ["accountUid"], unique = true),
        Index(value = ["workspaceType"]),
    ],
)
data class LocalWorkspaceEntity(
    @PrimaryKey val workspaceId: String,
    val workspaceType: String,
    val accountUid: String?,
    val selectedPeriod: String,
    val seededDefaults: Boolean,
    val cloudCoverageState: String,
    val lastConfirmedSyncMs: Long?,
    val localGeneration: Long,
    val updatedAtMs: Long,
)

@Entity(
    tableName = "local_invoices",
    primaryKeys = ["workspaceId", "invoiceId"],
    foreignKeys = [
        ForeignKey(
            entity = LocalWorkspaceEntity::class,
            parentColumns = ["workspaceId"],
            childColumns = ["workspaceId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["workspaceId", "invoiceDateMs", "invoiceId"]),
        Index(value = ["workspaceId", "syncStatus"]),
        Index(value = ["workspaceId", "deletedLocally"]),
        Index(value = ["workspaceId", "receiptRef"]),
    ],
)
data class LocalInvoiceEntity(
    val workspaceId: String,
    val invoiceId: String,
    val title: String,
    val amountMinor: Long,
    val categoriesJson: String,
    val currencyCode: String,
    val customCurrencyLabel: String?,
    val invoiceDateMs: Long,
    val notes: String?,
    val hasReceiptPhoto: Boolean,
    val receiptRef: String?,
    val storageFormat: String,
    val schemaVersion: Int?,
    val remoteRevision: Int?,
    val remoteItemCount: Int?,
    val legacyFingerprint: String?,
    val createdAtSeconds: Long?,
    val createdAtNanos: Int?,
    val updatedAtMs: Long,
    val localGeneration: Long,
    val deletedLocally: Boolean,
    val remoteDeletedTombstone: Boolean,
    val syncStatus: String,
    val conflictMessage: String?,
)

@Entity(
    tableName = "local_invoice_line_items",
    primaryKeys = ["workspaceId", "invoiceId", "slot"],
    foreignKeys = [
        ForeignKey(
            entity = LocalInvoiceEntity::class,
            parentColumns = ["workspaceId", "invoiceId"],
            childColumns = ["workspaceId", "invoiceId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["workspaceId", "invoiceId", "slot"]),
    ],
)
data class LocalInvoiceLineItemEntity(
    val workspaceId: String,
    val invoiceId: String,
    val slot: Int,
    val name: String,
    val category: String,
    val quantity: Int,
    val unitPriceMinor: Long,
    val lineTotalMinor: Long,
)

data class LocalInvoiceWithItems(
    @Embedded val invoice: LocalInvoiceEntity,
    @Relation(
        entity = LocalInvoiceLineItemEntity::class,
        parentColumn = "invoiceId",
        entityColumn = "invoiceId",
    )
    val rawLineItems: List<LocalInvoiceLineItemEntity>,
) {
    /**
     * Strictly filters child rows by matching [workspaceId] and orders by [slot] ASC
     * so two workspaces with identical invoice IDs never cross-contaminate line items.
     */
    fun orderedLineItems(): List<LocalInvoiceLineItemEntity> =
        rawLineItems
            .filter { it.workspaceId == invoice.workspaceId }
            .sortedBy { it.slot }
}

@Entity(
    tableName = "local_incomes",
    primaryKeys = ["workspaceId", "incomeId"],
    foreignKeys = [
        ForeignKey(
            entity = LocalWorkspaceEntity::class,
            parentColumns = ["workspaceId"],
            childColumns = ["workspaceId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["workspaceId", "recordedAtMs", "incomeId"]),
        Index(value = ["workspaceId", "syncStatus"]),
        Index(value = ["workspaceId", "deletedLocally"]),
    ],
)
data class LocalIncomeEntity(
    val workspaceId: String,
    val incomeId: String,
    val amountMinor: Long,
    val periodType: String,
    val cycleLabel: String,
    val cycleStartLabel: String,
    val source: String?,
    val recordedAtMs: Long,
    val createdAtSeconds: Long?,
    val createdAtNanos: Int?,
    val updatedAtMs: Long,
    val localGeneration: Long,
    val deletedLocally: Boolean,
    val syncStatus: String,
    val conflictMessage: String?,
)

@Entity(
    tableName = "local_receipts",
    primaryKeys = ["workspaceId", "receiptRef"],
    foreignKeys = [
        ForeignKey(
            entity = LocalWorkspaceEntity::class,
            parentColumns = ["workspaceId"],
            childColumns = ["workspaceId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["workspaceId", "custodyState"]),
        Index(value = ["workspaceId", "ownerRecordId"]),
    ],
)
data class LocalReceiptEntity(
    val workspaceId: String,
    val receiptRef: String,
    val localId: String,
    val relativePath: String,
    val sha256: String,
    val sizeBytes: Long,
    val mimeType: String,
    val custodyState: String,
    val ownerRecordId: String?,
    val createdAtMs: Long,
    val updatedAtMs: Long,
)

@Entity(
    tableName = "local_outbox_operations",
    foreignKeys = [
        ForeignKey(
            entity = LocalWorkspaceEntity::class,
            parentColumns = ["workspaceId"],
            childColumns = ["workspaceId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["workspaceId", "targetType", "targetRecordId", "createdAtMs"]),
        Index(value = ["workspaceId", "state", "createdAtMs"]),
    ],
)
data class LocalOutboxOperationEntity(
    @PrimaryKey val operationId: String,
    val workspaceId: String,
    val accountUid: String,
    val targetType: String,
    val operationType: String,
    val targetRecordId: String,
    val payloadJson: String,
    val expectedRemoteRevision: Int?,
    val expectedLegacyFingerprint: String?,
    val expectedIncomeTargetJson: String?,
    val state: String,
    val attemptCount: Int,
    val lastAttemptMs: Long?,
    val lastErrorMessage: String?,
    val conflictExistingId: String?,
    val createdAtMs: Long,
    val updatedAtMs: Long,
)

@Entity(
    tableName = "local_drafts",
    primaryKeys = ["workspaceId", "draftKind"],
    foreignKeys = [
        ForeignKey(
            entity = LocalWorkspaceEntity::class,
            parentColumns = ["workspaceId"],
            childColumns = ["workspaceId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["workspaceId", "stagedReceiptRef"]),
        Index(value = ["workspaceId", "committedReceiptRef"]),
    ],
)
data class LocalDraftEntity(
    val workspaceId: String,
    val draftKind: String,
    val routeId: String,
    val editingRecordId: String?,
    val payloadJson: String,
    val stagedReceiptRef: String?,
    val committedReceiptRef: String?,
    val draftVersion: Long,
    val updatedAtMs: Long,
)

@Entity(
    tableName = "local_guest_transfer_batches",
    indices = [
        Index(value = ["sourceGuestWorkspaceId", "targetAccountUid"]),
        Index(value = ["targetAccountUid", "state"]),
    ],
)
data class LocalGuestTransferBatchEntity(
    @PrimaryKey val batchId: String,
    val sourceGuestWorkspaceId: String,
    val targetAccountUid: String,
    val targetAccountWorkspaceId: String,
    val consentedAtMs: Long,
    val state: String,
    val totalItems: Int,
    val completedItems: Int,
    val failedItems: Int,
    val updatedAtMs: Long,
)

@Entity(
    tableName = "local_guest_transfer_items",
    primaryKeys = [
        "sourceGuestWorkspaceId",
        "sourceRecordType",
        "sourceRecordId",
        "sourceGeneration",
        "targetAccountUid",
    ],
    foreignKeys = [
        ForeignKey(
            entity = LocalGuestTransferBatchEntity::class,
            parentColumns = ["batchId"],
            childColumns = ["batchId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["batchId", "state"]),
        Index(value = ["sourceGuestWorkspaceId", "sourceReceiptRef"]),
        Index(value = ["targetAccountUid", "targetReceiptRef"]),
    ],
)
data class LocalGuestTransferItemEntity(
    val batchId: String,
    val sourceGuestWorkspaceId: String,
    val sourceRecordType: String,
    val sourceRecordId: String,
    val sourceGeneration: Long,
    val targetAccountUid: String,
    val targetRecordId: String,
    val targetReceiptRef: String?,
    val sourceReceiptRef: String?,
    val snapshotJson: String,
    val state: String,
    val errorMessage: String?,
    val updatedAtMs: Long,
)
