package com.example.ui

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.CyclePeriod
import com.example.data.FawateeriFormatters
import com.example.data.FawateeriRepository
import com.example.data.IncomeRecord
import com.example.data.Invoice
import com.example.data.InvoiceCategory
import com.example.data.InvoiceLineItem
import com.example.data.InvoiceSortOrder
import com.example.data.UserProfile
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
import java.util.Calendar
import kotlin.math.roundToInt

sealed interface FawateeriUiState {
    data object Loading : FawateeriUiState
    data class Error(val message: String) : FawateeriUiState
    data class Success(val data: DashboardData) : FawateeriUiState
}

data class IncomeHistorySeries(
    val points: List<IncomePoint>,
    val currentIncome: Double,
    val previousIncome: Double,
    val deltaPercent: Int?,
    val cycleStartLabel: String,
)

data class IncomePoint(
    val label: String,
    val amount: Double,
)

data class CategorySpendSummary(
    val category: InvoiceCategory,
    val amount: Double,
    val percentage: Float,
    val invoiceCount: Int,
)

data class DailySpendBar(
    val label: String,
    val amount: Double,
)

data class DashboardData(
    val selectedPeriod: CyclePeriod,
    val searchQuery: String,
    val sortOrder: InvoiceSortOrder,
    val allInvoices: List<Invoice>,
    val filteredInvoices: List<Invoice>,
    val allIncomes: List<IncomeRecord>,
    val periodIncomes: List<IncomeRecord>,
    val cycleIncome: Double,
    val cycleExpenses: Double,
    val remainingBalance: Double,
    val todayExpenses: Double,
    val weekExpenses: Double,
    val monthExpenses: Double,
    val incomeHistory: IncomeHistorySeries,
    val categoryBreakdown: List<CategorySpendSummary>,
    val dailyTrend: List<DailySpendBar>,
)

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
            buildDashboardData(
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
        onComplete: () -> Unit,
    ) {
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
                _events.tryEmit("تمت إضافة الدخل بنجاح")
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

    private fun buildDashboardData(
        invoices: List<Invoice>,
        incomes: List<IncomeRecord>,
        period: CyclePeriod,
        query: String,
        sortOrder: InvoiceSortOrder,
    ): DashboardData {
        val startToday = FawateeriFormatters.startOfTodayMs()
        val startWeek = FawateeriFormatters.startOfWeekMs()
        val startMonth = FawateeriFormatters.startOfMonthMs()

        val todayExpenses = invoices.filter { it.invoiceDateMs >= startToday }.sumOf { it.amount }
        val weekExpenses = invoices.filter { it.invoiceDateMs >= startWeek }.sumOf { it.amount }
        val monthExpenses = invoices.filter { it.invoiceDateMs >= startMonth }.sumOf { it.amount }

        val periodIncomes = incomes
            .filter { it.parsedPeriod() == period }
            .sortedBy { it.recordedAtMs }

        val lastFourIncomes = periodIncomes.takeLast(4)
        val currentIncome = lastFourIncomes.lastOrNull()?.amount ?: 0.0
        val previousIncome = if (lastFourIncomes.size >= 2) {
            lastFourIncomes[lastFourIncomes.size - 2].amount
        } else {
            0.0
        }
        val deltaPercent = if (previousIncome > 0.0) {
            (((currentIncome - previousIncome) / previousIncome) * 100.0).roundToInt()
        } else {
            null
        }
        val defaultStartLabel = if (period == CyclePeriod.MONTHLY) {
            FawateeriFormatters.currentMonthStartArabic()
        } else {
            FawateeriFormatters.currentWeekStartArabic()
        }
        val cycleStartLabel = lastFourIncomes.lastOrNull()?.cycleStartLabel
            ?.takeIf { it.isNotBlank() }
            ?: defaultStartLabel

        val cycleExpenses = when (period) {
            CyclePeriod.MONTHLY -> monthExpenses
            CyclePeriod.WEEKLY -> weekExpenses
        }
        val remainingBalance = currentIncome - cycleExpenses

        val historyPoints = lastFourIncomes.map { record ->
            IncomePoint(
                label = record.cycleLabel,
                amount = record.amount,
            )
        }

        val normalizedQuery = query.trim().lowercase()
        val searched = if (normalizedQuery.isEmpty()) {
            invoices
        } else {
            invoices.filter { inv ->
                inv.title.lowercase().contains(normalizedQuery) ||
                    (inv.notes?.lowercase()?.contains(normalizedQuery) == true) ||
                    inv.lineItems.any { it.name.lowercase().contains(normalizedQuery) } ||
                    inv.parsedCategories().any { cat ->
                        categoryArabicName(cat).contains(normalizedQuery)
                    } ||
                    (inv.isMixed() && "مختلطة".contains(normalizedQuery))
            }
        }

        val sortedInvoices = when (sortOrder) {
            InvoiceSortOrder.NEWEST -> searched.sortedByDescending { it.invoiceDateMs }
            InvoiceSortOrder.HIGHEST_AMOUNT -> searched.sortedByDescending { it.amount }
            InvoiceSortOrder.LOWEST_AMOUNT -> searched.sortedBy { it.amount }
        }

        // Analytics: Category Breakdown for active cycle
        val cycleStartMs = if (period == CyclePeriod.MONTHLY) startMonth else startWeek
        val cycleInvoices = invoices.filter { it.invoiceDateMs >= cycleStartMs }
        val totalsByCategory = mutableMapOf<InvoiceCategory, Double>()
        val countsByCategory = mutableMapOf<InvoiceCategory, Int>()

        cycleInvoices.forEach { invoice ->
            val cats = invoice.parsedCategories()
            val share = invoice.amount / cats.size.coerceAtLeast(1)
            cats.forEach { cat ->
                totalsByCategory[cat] = (totalsByCategory[cat] ?: 0.0) + share
                countsByCategory[cat] = (countsByCategory[cat] ?: 0) + 1
            }
        }
        val totalCycleForChart = totalsByCategory.values.sum().coerceAtLeast(0.01)
        val breakdown = totalsByCategory.entries
            .sortedByDescending { it.value }
            .map { (cat, sum) ->
                CategorySpendSummary(
                    category = cat,
                    amount = sum,
                    percentage = (sum / totalCycleForChart).toFloat().coerceIn(0f, 1f),
                    invoiceCount = countsByCategory[cat] ?: 0,
                )
            }

        // Analytics: Last 5 days spending trend
        val dailyBars = (4 downTo 0).map { daysBack ->
            val dayStart = Calendar.getInstance().apply {
                set(Calendar.HOUR_OF_DAY, 0)
                set(Calendar.MINUTE, 0)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
                add(Calendar.DAY_OF_YEAR, -daysBack)
            }.timeInMillis
            val dayEnd = dayStart + 86_400_000L
            val daySum = invoices
                .filter { it.invoiceDateMs in dayStart until dayEnd }
                .sumOf { it.amount }
            val shortLabel = if (daysBack == 0) {
                "اليوم"
            } else {
                FawateeriFormatters.formatArabicDayMonth(dayStart).substringBefore(" ")
            }
            DailySpendBar(label = shortLabel, amount = daySum)
        }

        return DashboardData(
            selectedPeriod = period,
            searchQuery = query,
            sortOrder = sortOrder,
            allInvoices = invoices,
            filteredInvoices = sortedInvoices,
            allIncomes = incomes,
            periodIncomes = periodIncomes.reversed(),
            cycleIncome = currentIncome,
            cycleExpenses = cycleExpenses,
            remainingBalance = remainingBalance,
            todayExpenses = todayExpenses,
            weekExpenses = weekExpenses,
            monthExpenses = monthExpenses,
            incomeHistory = IncomeHistorySeries(
                points = historyPoints,
                currentIncome = currentIncome,
                previousIncome = previousIncome,
                deltaPercent = deltaPercent,
                cycleStartLabel = cycleStartLabel,
            ),
            categoryBreakdown = breakdown,
            dailyTrend = dailyBars,
        )
    }

    private fun categoryArabicName(category: InvoiceCategory): String = when (category) {
        InvoiceCategory.GROCERIES -> "مواد غذائية"
        InvoiceCategory.CLEANING -> "منظفات"
        InvoiceCategory.TRANSPORT -> "مواصلات"
        InvoiceCategory.SERVICES -> "خدمات"
        InvoiceCategory.OTHER -> "أخرى"
    }

    private companion object {
        const val TAG = "FawateeriVM"
        const val STOP_TIMEOUT_MILLIS = 5000L
    }
}
