package com.example.ui

import com.example.data.CyclePeriod
import com.example.data.DraftLineItem
import com.example.data.Invoice
import com.example.data.InvoiceCurrencyCode
import com.example.data.InvoiceDraftLogic
import com.example.data.InvoiceEditBase
import com.example.ui.components.MainTab

/**
 * Session-scoped authenticated route owned by FawateeriViewModel (A01, A02, A12).
 * Survives Activity configuration changes / recreation within the live process,
 * while strictly resetting on sign-out, account switch, or same-UID re-login.
 */
sealed interface AuthenticatedRoute {
    data class Main(val tab: MainTab = MainTab.INVOICES) : AuthenticatedRoute

    data class InvoiceEditor(
        val editorRouteId: String,
        val editingInvoiceId: String? = null,
    ) : AuthenticatedRoute

    data class IncomeEntry(
        val incomeRouteId: String,
    ) : AuthenticatedRoute
}

/**
 * Immutable invoice editor draft state held inside the authenticated session ViewModel.
 * Never places bitmaps or large objects into Android saved-instance Bundles.
 */
data class InvoiceEditorDraftState(
    val editorRouteId: String,
    val editingInvoiceId: String?,
    val initialInvoice: Invoice?,
    val editBase: InvoiceEditBase?,
    val rows: List<DraftLineItem>,
    val nextRowId: Long,
    val currencyCode: InvoiceCurrencyCode,
    val customCurrencyLabel: String,
    val analysisExpanded: Boolean = false,
    val notes: String = "",
    val receiptPhotoUri: String? = null,
    val hasReceiptPhoto: Boolean = false,
    val stagedReceiptRef: String? = null,
    val committedReceiptRef: String? = null,
    val invoiceDateMs: Long,
    val legacyReconciliationRequired: Boolean = false,
    val legacyReasonMessage: String? = null,
    val legacyReconciliationAcknowledged: Boolean = true,
    val draftVersion: Long = 0L,
) {
    val isEditingExisting: Boolean
        get() = (editBase?.invoiceId ?: editingInvoiceId) != null

    fun withRows(newRows: List<DraftLineItem>, newNextRowId: Long = nextRowId): InvoiceEditorDraftState =
        copy(rows = newRows, nextRowId = newNextRowId, draftVersion = draftVersion + 1L)

    companion object {
        fun createNew(
            editorRouteId: String,
            nowMs: Long,
        ): InvoiceEditorDraftState {
            val init = InvoiceDraftLogic.draftFromInvoice(null)
            return InvoiceEditorDraftState(
                editorRouteId = editorRouteId,
                editingInvoiceId = null,
                initialInvoice = null,
                editBase = null,
                rows = init.rows,
                nextRowId = init.nextRowId,
                currencyCode = init.currencyCode,
                customCurrencyLabel = init.customCurrencyLabel,
                analysisExpanded = false,
                notes = "",
                receiptPhotoUri = null,
                hasReceiptPhoto = false,
                stagedReceiptRef = null,
                committedReceiptRef = null,
                invoiceDateMs = nowMs,
                legacyReconciliationRequired = false,
                legacyReasonMessage = null,
                legacyReconciliationAcknowledged = true,
                draftVersion = 0L,
            )
        }

        fun fromExisting(
            editorRouteId: String,
            invoice: Invoice,
            editBase: InvoiceEditBase = invoice.toEditBase(),
            fallbackNowMs: Long,
        ): InvoiceEditorDraftState {
            val init = InvoiceDraftLogic.draftFromInvoice(invoice)
            val stableDateMs = editBase.originalInvoiceDateMs.takeIf { it > 0L }
                ?: invoice.invoiceDateMs.takeIf { it > 0L }
                ?: fallbackNowMs
            val committedRef = if (invoice.hasReceiptPhoto) {
                invoice.receiptPhotoUri?.trim()?.takeIf { it.isNotEmpty() }
            } else {
                null
            }
            return InvoiceEditorDraftState(
                editorRouteId = editorRouteId,
                editingInvoiceId = editBase.invoiceId,
                initialInvoice = invoice,
                editBase = editBase,
                rows = init.rows,
                nextRowId = init.nextRowId,
                currencyCode = init.currencyCode,
                customCurrencyLabel = init.customCurrencyLabel,
                analysisExpanded = false,
                notes = invoice.notes.orEmpty(),
                receiptPhotoUri = invoice.receiptPhotoUri,
                hasReceiptPhoto = invoice.hasReceiptPhoto,
                stagedReceiptRef = null,
                committedReceiptRef = committedRef,
                invoiceDateMs = stableDateMs,
                legacyReconciliationRequired = init.legacyReconciliationRequired,
                legacyReasonMessage = init.legacyReasonMessage,
                legacyReconciliationAcknowledged = !init.legacyReconciliationRequired,
                draftVersion = 0L,
            )
        }
    }
}

/**
 * Immutable income entry form draft owned by the authenticated session ViewModel (A01, A04, A09).
 * Captures [intendedRecordedAtMs] lazily on first submit rather than on stale screen open,
 * and preserves that exact timestamp across ambiguous retries.
 */
data class IncomeEntryDraftState(
    val incomeRouteId: String = "income_initial",
    val amountText: String = "",
    val period: CyclePeriod = CyclePeriod.MONTHLY,
    val periodTouchedByUser: Boolean = false,
    val intendedRecordedAtMs: Long? = null,
    val draftVersion: Long = 0L,
)

/**
 * Explicit UI banner state for confirmed pending-create conflict (A03).
 * Exposes safe resolution actions: open the saved invoice or deliberately start a new invoice.
 */
data class PendingCreateConflictUiState(
    val message: String,
    val confirmedExistingInvoiceId: String? = null,
    val canRetryOriginalImmutable: Boolean = false,
)

/**
 * Explicit UI status for pending income operations (A04).
 */
data class PendingIncomeStatusUiState(
    val message: String,
    val canRetryPreferenceOnly: Boolean = false,
    val canStartNewIncome: Boolean = false,
    val canRestoreOriginal: Boolean = false,
)

/**
 * Explicit operation ownership token binding every async mutation to the active
 * authenticated session, owning route, and submitted draft revision (A02).
 */
data class OperationOwnerToken(
    val operationId: Long,
    val routeOwnerId: String,
    val submittedDraftVersion: Long,
)
