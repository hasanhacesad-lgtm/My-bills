package com.example.data

import androidx.annotation.Keep
import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentId
import com.google.firebase.firestore.Exclude
import com.google.firebase.firestore.IgnoreExtraProperties
import com.google.firebase.firestore.ServerTimestamp

enum class CyclePeriod(val wireValue: String) {
    MONTHLY("MONTHLY"),
    WEEKLY("WEEKLY");

    companion object {
        fun fromWire(raw: String?): CyclePeriod =
            entries.firstOrNull { it.wireValue == raw } ?: MONTHLY

        fun fromWireStrict(raw: String?): CyclePeriod? =
            entries.firstOrNull { it.wireValue == raw }
    }
}

enum class InvoiceCategory(val wireValue: String) {
    GROCERIES("GROCERIES"),
    CLEANING("CLEANING"),
    TRANSPORT("TRANSPORT"),
    SERVICES("SERVICES"),
    CLOTHING_SHOES("CLOTHING_SHOES"),
    OTHER("OTHER");

    companion object {
        fun fromWire(raw: String?): InvoiceCategory =
            entries.firstOrNull { it.wireValue == raw } ?: OTHER

        fun fromWireStrict(raw: String?): InvoiceCategory? =
            entries.firstOrNull { it.wireValue == raw }
    }
}

enum class InvoiceCurrencyCode(
    val wireValue: String,
    val defaultSymbol: String,
) {
    TRY("TRY", "\u20BA"),
    USD("USD", "$"),
    EUR("EUR", "\u20AC"),
    CUSTOM("CUSTOM", "");

    companion object {
        fun fromWire(raw: String?): InvoiceCurrencyCode =
            entries.firstOrNull { it.wireValue == raw?.trim()?.uppercase() } ?: TRY

        fun fromWireStrict(raw: String?): InvoiceCurrencyCode? =
            entries.firstOrNull { it.wireValue == raw }
    }
}

enum class InvoiceSortOrder {
    NEWEST,
    HIGHEST_AMOUNT,
    LOWEST_AMOUNT,
}

enum class InvoiceStorageFormat {
    LEGACY_V1,
    V2_SUBCOLLECTION,
}

/**
 * Immutable provenance captured at editor open so background updates, rehydration,
 * or remote deletion never silently mutate the optimistic concurrency base or reset
 * an edit session into a new invoice create.
 */
data class InvoiceEditBase(
    val invoiceId: String,
    val storageFormat: InvoiceStorageFormat,
    val baseRevision: Int? = null,
    val baseItemCount: Int? = null,
    val originalCreatedAt: Timestamp? = null,
    val originalInvoiceDateMs: Long = 0L,
    val legacyFingerprint: String? = null,
)

/**
 * Explicit session-scoped freshness and coverage state for dashboard Firestore streams.
 * Never promotes cold cache, local pending writes, or partial hydration to CONFIRMED.
 */
enum class StreamCoverageState {
    PENDING_INITIAL,
    CONFIRMED,
    REFRESHING_STALE,
}

/**
 * Explicit coverage & freshness metadata for invoice stream emissions.
 * Never presents cold cache, pending local writes, or partial hydration as authoritative.
 */
data class InvoiceObservation(
    val invoices: List<Invoice>,
    val isServerConfirmed: Boolean = true,
    val isStaleUpdating: Boolean = false,
    val coverageComplete: Boolean = true,
    val coverageState: StreamCoverageState = when {
        isServerConfirmed && coverageComplete && !isStaleUpdating -> StreamCoverageState.CONFIRMED
        isStaleUpdating -> StreamCoverageState.REFRESHING_STALE
        else -> StreamCoverageState.PENDING_INITIAL
    },
    val transientSyncWarning: String? = null,
)

/**
 * Explicit coverage metadata for the incomes collection stream.
 */
data class IncomeObservation(
    val incomes: List<IncomeRecord>,
    val coverageState: StreamCoverageState = StreamCoverageState.CONFIRMED,
    val transientSyncWarning: String? = null,
)

/**
 * Explicit coverage metadata for the user profile document stream.
 * Distinguishes server-confirmed absent profile (profile == null, CONFIRMED)
 * from unconfirmed cold cache or pending local writes.
 */
data class ProfileObservation(
    val profile: UserProfile?,
    val coverageState: StreamCoverageState = StreamCoverageState.CONFIRMED,
    val transientSyncWarning: String? = null,
)

/**
 * Transient normalized ordered line item intent captured for exact pending-create reconciliation.
 * Never persisted to Firestore.
 */
data class NormalizedLineIntent(
    val slot: Int,
    val name: String,
    val category: InvoiceCategory,
    val quantity: Int,
    val unitPriceMinor: Long,
    val lineTotalMinor: Long,
)

/**
 * Transient normalized create intent matching canonical V2 parent + ordered child writer semantics
 * (excluding server-generated timestamps). Used exclusively for exact retry reconciliation.
 */
data class NormalizedInvoiceCreateIntent(
    val invoiceDateMs: Long,
    val currencyCode: InvoiceCurrencyCode,
    val customCurrencyLabel: String?,
    val hasReceiptPhoto: Boolean,
    val receiptPhotoUri: String?,
    val notes: String?,
    val amountMinor: Long,
    val lineItems: List<NormalizedLineIntent>,
)

enum class PendingCreateStatus {
    IN_FLIGHT,
    AMBIGUOUS,
    CONFLICT_CONFIRMED,
}

/**
 * Session-local pending create operation identity & immutable submitted intent.
 * Preserved across ambiguous failures and Back/reopen within the same authenticated session
 * until exact confirmed replay/ack or explicit safe user resolution after confirmed conflict.
 */
data class PendingCreateOperation(
    val pendingInvoiceId: String,
    val submittedIntent: NormalizedInvoiceCreateIntent,
    val status: PendingCreateStatus,
    val confirmedExistingInvoiceId: String? = null,
    val confirmedAbsentModifiedDraft: Boolean = false,
)

/**
 * Transient normalized income create intent captured for exact stable-ID retry reconciliation.
 * Never persisted to Firestore; wire fields remain unchanged.
 */
data class NormalizedIncomeCreateIntent(
    val amountMinor: Long,
    val periodType: CyclePeriod,
    val cycleLabel: String,
    val cycleStartLabel: String,
    val source: String?,
    val recordedAtMs: Long,
)

enum class PendingIncomeStatus {
    IN_FLIGHT,
    AMBIGUOUS,
    INCOME_CONFIRMED_PREF_FAILED,
    CONFLICT_CONFIRMED,
}

data class PendingIncomeOperation(
    val pendingIncomeId: String,
    val submittedIntent: NormalizedIncomeCreateIntent,
    val status: PendingIncomeStatus,
)

sealed interface IncomeSaveOutcome {
    data class FullSuccess(val incomeId: String) : IncomeSaveOutcome
    data class IncomeSavedPeriodUpdateFailed(
        val incomeId: String,
        val periodType: CyclePeriod,
        val cause: Throwable? = null,
    ) : IncomeSaveOutcome
}

data class IncomeDeleteTarget(
    val incomeId: String,
    val amountMinor: Long,
    val periodType: CyclePeriod,
    val recordedAtMs: Long,
    val cycleLabel: String,
)

class InvoiceConflictException(
    message: String,
    val existingInvoiceId: String? = null,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

class InvoiceAuthoritativeReadException(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

class TransientSyncException(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

class InvoiceDataIntegrityException(
    val invoiceId: String?,
    val reason: String,
    cause: Throwable? = null,
) : IllegalStateException("Invoice data integrity error (${invoiceId ?: "collection"}): $reason", cause)

class IncomeDataIntegrityException(
    val recordId: String?,
    val reason: String,
    cause: Throwable? = null,
) : IllegalStateException("Income/profile data integrity error (${recordId ?: "collection"}): $reason", cause)

class InvoiceArithmeticOverflowException(
    message: String,
    cause: Throwable? = null,
) : ArithmeticException(message)

@Keep
@IgnoreExtraProperties
data class UserProfile(
    @DocumentId val id: String = "",
    val userId: String = "",
    val selectedPeriod: String = CyclePeriod.MONTHLY.wireValue,
    val seededDefaults: Boolean = false,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null,
)

@Keep
@IgnoreExtraProperties
data class InvoiceLineItem(
    val name: String = "",
    val price: Double = 0.0,
    val category: String = InvoiceCategory.GROCERIES.wireValue,
    val quantity: Int = 1,
    val unitPrice: Double? = null,
    @get:Exclude val slot: Int? = null,
    @get:Exclude val unitPriceMinor: Long? = null,
    @get:Exclude val lineTotalMinor: Long? = null,
) {
    fun effectiveQuantity(): Int = if (quantity >= 1) quantity else 1

    fun effectiveUnitPrice(): Double {
        val exactMinor = unitPriceMinor
        if (exactMinor != null && exactMinor > 0L) {
            return InvoiceDraftLogic.minorUnitsToDouble(exactMinor)
        }
        val explicit = unitPrice
        if (explicit != null && explicit.isFinite() && explicit > 0.0) {
            return explicit
        }
        val qty = effectiveQuantity()
        return if (qty > 1 && price.isFinite() && price > 0.0) {
            price / qty
        } else {
            price
        }
    }

    fun resolvedUnitPriceMinor(): Long? {
        val exact = unitPriceMinor
        if (exact != null) return exact.takeIf { it in 1L..InvoiceV2Codec.MAX_AMOUNT_MINOR }
        return InvoiceDraftLogic.doubleToMinorUnits(effectiveUnitPrice())
            ?.takeIf { it in 1L..InvoiceV2Codec.MAX_AMOUNT_MINOR }
    }

    fun resolvedLineTotalMinor(): Long? {
        val exact = lineTotalMinor
        if (exact != null) return exact.takeIf { it in 1L..InvoiceV2Codec.MAX_AMOUNT_MINOR }
        return InvoiceDraftLogic.doubleToMinorUnits(price)
            ?.takeIf { it in 1L..InvoiceV2Codec.MAX_AMOUNT_MINOR }
    }
}

@Keep
@IgnoreExtraProperties
data class Invoice(
    @DocumentId val id: String = "",
    val userId: String = "",
    val title: String = "",
    val amount: Double = 0.0,
    val categories: List<String> = listOf(InvoiceCategory.GROCERIES.wireValue),
    val hasReceiptPhoto: Boolean = false,
    val invoiceDateMs: Long = 0L,
    val notes: String? = null,
    val receiptPhotoUri: String? = null,
    val lineItems: List<InvoiceLineItem> = emptyList(),
    val currencyCode: String? = null,
    val customCurrencyLabel: String? = null,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null,
    @get:Exclude val amountMinor: Long? = null,
    @get:Exclude val storageFormat: InvoiceStorageFormat = InvoiceStorageFormat.LEGACY_V1,
    @get:Exclude val schemaVersion: Int? = null,
    @get:Exclude val revision: Int? = null,
    @get:Exclude val itemCount: Int? = null,
    @get:Exclude val legacyFingerprint: String? = null,
) {
    fun parsedCategories(): List<InvoiceCategory> {
        val mapped = categories.map { InvoiceCategory.fromWire(it) }.distinct()
        return if (mapped.isEmpty()) listOf(InvoiceCategory.OTHER) else mapped
    }

    fun isMixed(): Boolean = parsedCategories().size > 1

    fun resolvedCurrencyCode(): InvoiceCurrencyCode = InvoiceCurrencyCode.fromWire(currencyCode)

    fun isTryCurrency(): Boolean = resolvedCurrencyCode() == InvoiceCurrencyCode.TRY

    fun isV2(): Boolean =
        storageFormat == InvoiceStorageFormat.V2_SUBCOLLECTION && schemaVersion == InvoiceV2Codec.SCHEMA_VERSION_V2

    fun resolvedAmountMinor(): Long? {
        val exact = amountMinor
        if (exact != null) return exact
        return InvoiceDraftLogic.doubleToMinorUnits(amount)
    }

    fun toEditBase(): InvoiceEditBase = InvoiceEditBase(
        invoiceId = id,
        storageFormat = storageFormat,
        baseRevision = revision,
        baseItemCount = itemCount,
        originalCreatedAt = createdAt,
        originalInvoiceDateMs = invoiceDateMs,
        legacyFingerprint = legacyFingerprint,
    )

    fun displayCurrencySymbol(): String {
        val code = resolvedCurrencyCode()
        return if (code == InvoiceCurrencyCode.CUSTOM) {
            customCurrencyLabel?.trim()?.takeIf { it.isNotEmpty() } ?: "عملة"
        } else {
            code.defaultSymbol
        }
    }

    fun currencyGroupingKey(): String {
        val code = resolvedCurrencyCode()
        return if (code == InvoiceCurrencyCode.CUSTOM) {
            "CUSTOM:${displayCurrencySymbol()}"
        } else {
            code.wireValue
        }
    }
}

@Keep
@IgnoreExtraProperties
data class IncomeRecord(
    @DocumentId val id: String = "",
    val userId: String = "",
    val amount: Double = 0.0,
    val periodType: String = CyclePeriod.MONTHLY.wireValue,
    val cycleLabel: String = "",
    val cycleStartLabel: String = "",
    val source: String? = null,
    val recordedAtMs: Long = 0L,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null,
) {
    fun parsedPeriod(): CyclePeriod = CyclePeriod.fromWire(periodType)
}
