package com.example.ui

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.CyclePeriod
import com.example.data.DashboardData
import com.example.data.DashboardProjection
import com.example.data.FawateeriRepository
import com.example.data.InvoiceCategory
import com.example.data.InvoiceCurrencyCode
import com.example.data.InvoiceLineItem
import com.example.data.InvoiceSortOrder
import com.google.firebase.firestore.FirebaseFirestoreException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

sealed interface FawateeriUiState {
    data object Loading : FawateeriUiState
    data class Error(val message: String) : FawateeriUiState
    data class Success(val data: DashboardData) : FawateeriUiState
}

class FawateeriViewModel(
    private val repository: FawateeriRepository,
    private val currentUserId: String,
) : ViewModel() {

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _sortOrder = MutableStateFlow(InvoiceSortOrder.NEWEST)
    val sortOrder: StateFlow<InvoiceSortOrder> = _sortOrder.asStateFlow()

    private val _localPeriodOverride = MutableStateFlow<CyclePeriod?>(null)

    private val _isSaving = MutableStateFlow(false)
    val isSaving: StateFlow<Boolean> = _isSaving.asStateFlow()

    private val _events = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val events: SharedFlow<String> = _events.asSharedFlow()

    init {
        viewModelScope.launch {
            repository.ensureWorkspaceInitialized(currentUserId)
                .onFailure { err ->
                    Log.w(TAG, "Failed initializing workspace", err)
                }
        }
    }

    private val profileFlow = repository.observeUserProfile(currentUserId)
        .catch { error ->
            unwrapOrThrowCancellation(error)
            emit(null)
        }

    private val dataStreamsFlow = combine(
        repository.observeInvoices(currentUserId),
        repository.observeIncomes(currentUserId),
        profileFlow,
    ) { invoices, incomes, profile ->
        Triple(invoices, incomes, profile)
    }

    private val filterStateFlow = combine(
        _searchQuery,
        _sortOrder,
        _localPeriodOverride,
    ) { query, sort, localPeriod ->
        Triple(query, sort, localPeriod)
    }

    val uiState: StateFlow<FawateeriUiState> = combine(
        dataStreamsFlow,
        filterStateFlow,
    ) { (invoices, incomes, profile), (query, sort, localPeriod) ->
        val activePeriod = localPeriod
            ?: CyclePeriod.fromWire(profile?.selectedPeriod)
        FawateeriUiState.Success(
            DashboardProjection.project(
                invoices = invoices,
                incomes = incomes,
                period = activePeriod,
                query = query,
                sortOrder = sort,
            )
        ) as FawateeriUiState
    }
        .catch { error ->
            val rootError = unwrapOrThrowCancellation(error)
            Log.w(TAG, "Error observing Fawateeri data", rootError)
            emit(FawateeriUiState.Error(rootError.localizedMessage ?: "تعذر تحميل بياناتك."))
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
            initialValue = FawateeriUiState.Loading,
        )

    private fun unwrapOrThrowCancellation(error: Throwable): Throwable {
        val firestoreError = generateSequence(error) { it.cause }
            .filterIsInstance<FirebaseFirestoreException>()
            .firstOrNull()
        if (firestoreError == null && error is CancellationException) throw error
        return firestoreError ?: error
    }

    fun onSearchQueryChanged(query: String) {
        _searchQuery.value = query
    }

    fun onSortOrderChanged(order: InvoiceSortOrder) {
        _sortOrder.value = order
    }

    fun onPeriodSelected(period: CyclePeriod) {
        _localPeriodOverride.value = period
        viewModelScope.launch {
            repository.updateSelectedPeriod(currentUserId, period)
        }
    }

    fun saveInvoice(
        editingInvoiceId: String?,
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
        onComplete: () -> Unit,
    ) {
        if (_isSaving.value) return
        viewModelScope.launch {
            _isSaving.value = true
            val result = if (editingInvoiceId.isNullOrBlank()) {
                repository.addInvoice(
                    userId = currentUserId,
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
                )
            } else {
                repository.updateInvoice(
                    userId = currentUserId,
                    invoiceId = editingInvoiceId,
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
                )
            }
            _isSaving.value = false
            result.onSuccess {
                _events.tryEmit(
                    if (editingInvoiceId.isNullOrBlank()) "تم حفظ الفاتورة بنجاح"
                    else "تم تحديث الفاتورة"
                )
                onComplete()
            }.onFailure {
                _events.tryEmit("تعذر حفظ الفاتورة، حاول مرة أخرى")
            }
        }
    }

    fun deleteInvoice(invoiceId: String, onComplete: () -> Unit) {
        viewModelScope.launch {
            _isSaving.value = true
            val result = repository.deleteInvoice(currentUserId, invoiceId)
            _isSaving.value = false
            result.onSuccess {
                _events.tryEmit("تم حذف الفاتورة")
                onComplete()
            }.onFailure {
                _events.tryEmit("تعذر حذف الفاتورة")
            }
        }
    }

    fun saveIncome(
        amount: Double,
        periodType: CyclePeriod,
        cycleLabel: String,
        cycleStartLabel: String,
        source: String?,
        onComplete: () -> Unit,
    ) {
        if (_isSaving.value) return
        viewModelScope.launch {
            _isSaving.value = true
            val result = repository.addIncome(
                userId = currentUserId,
                amount = amount,
                periodType = periodType,
                cycleLabel = cycleLabel,
                cycleStartLabel = cycleStartLabel,
                source = source,
            )
            _isSaving.value = false
            result.onSuccess {
                _localPeriodOverride.value = periodType
                repository.updateSelectedPeriod(currentUserId, periodType)
                _events.tryEmit("تمت إضافة الدخل وبدء الدورة الجديدة")
                onComplete()
            }.onFailure {
                _events.tryEmit("تعذر حفظ سجل الدخل")
            }
        }
    }

    fun deleteIncome(incomeId: String) {
        viewModelScope.launch {
            repository.deleteIncome(currentUserId, incomeId)
                .onSuccess { _events.tryEmit("تم حذف سجل الدخل") }
                .onFailure { _events.tryEmit("تعذر حذف سجل الدخل") }
        }
    }

    private companion object {
        const val TAG = "FawateeriVM"
        const val STOP_TIMEOUT_MILLIS = 5000L
    }
}
