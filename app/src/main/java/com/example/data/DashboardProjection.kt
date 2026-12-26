package com.example.data

import java.util.Calendar
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.roundToInt

data class ForeignCurrencySubtotal(
    val currencyCode: InvoiceCurrencyCode,
    val symbol: String,
    val amountMinor: Long,
    val invoiceCount: Int,
)

data class IncomePoint(
    val label: String,
    val amountMinor: Long,
) {
    val amount: Double
        get() = InvoiceDraftLogic.minorUnitsToDouble(amountMinor)
}

data class IncomeHistorySeries(
    val hasHistory: Boolean,
    val points: List<IncomePoint>,
    val currentIncomeMinor: Long,
    val previousIncomeMinor: Long?,
    val deltaPercent: Int?,
    val cycleStartLabel: String?,
) {
    val currentIncome: Double
        get() = InvoiceDraftLogic.minorUnitsToDouble(currentIncomeMinor)

    val previousIncome: Double
        get() = previousIncomeMinor?.let { InvoiceDraftLogic.minorUnitsToDouble(it) } ?: 0.0
}

data class ProductSpendItem(
    val normalizedName: String,
    val displayName: String,
    val category: InvoiceCategory,
    val amountMinor: Long,
    val shareOfTotalPercent: Double,
)

data class CategoryAnalyticsGroup(
    val category: InvoiceCategory,
    val amountMinor: Long,
    val shareOfTotalPercent: Double,
    val products: List<ProductSpendItem>,
)

data class TopProductInsight(
    val normalizedName: String,
    val displayName: String,
    val amountMinor: Long,
    val shareOfTotalPercent: Double,
    val previousComparableMinor: Long?,
    val deltaPercent: Int?,
)

data class SpendingTrendPoint(
    val label: String,
    val amountMinor: Long,
    val isCurrent: Boolean,
)

data class SpendingTrendSeries(
    val currentTotalMinor: Long,
    val previousComparableMinor: Long?,
    val deltaPercent: Int?,
    val hasPreviousCycle: Boolean,
    val comparisonLabel: String?,
    val points: List<SpendingTrendPoint>,
)

data class AnalyticsProjection(
    val period: CyclePeriod,
    val hasActiveCycle: Boolean,
    val hasPreviousCycle: Boolean,
    val totalSpendMinor: Long,
    val unallocatedLegacyMinor: Long,
    val unallocatedLegacyCount: Int,
    val topProduct: TopProductInsight?,
    val spendingTrend: SpendingTrendSeries,
    val categories: List<CategoryAnalyticsGroup>,
    val excludedForeignCurrencies: List<ForeignCurrencySubtotal>,
)

data class DashboardData(
    val selectedPeriod: CyclePeriod,
    val searchQuery: String,
    val sortOrder: InvoiceSortOrder,
    val allInvoices: List<Invoice>,
    val filteredInvoices: List<Invoice>,
    val allIncomes: List<IncomeRecord>,
    val periodIncomes: List<IncomeRecord>,
    val hasActiveCycle: Boolean,
    val cycleStartMs: Long?,
    val cycleIncomeMinor: Long,
    val cycleExpensesMinor: Long,
    val remainingBalanceMinor: Long,
    val todayExpensesMinor: Long,
    val weekExpensesMinor: Long,
    val monthExpensesMinor: Long,
    val otherCurrencyTotals: List<ForeignCurrencySubtotal>,
    val incomeHistory: IncomeHistorySeries,
    val analytics: AnalyticsProjection,
) {
    val cycleIncome: Double get() = InvoiceDraftLogic.minorUnitsToDouble(cycleIncomeMinor)
    val cycleExpenses: Double get() = InvoiceDraftLogic.minorUnitsToDouble(cycleExpensesMinor)
    val remainingBalance: Double get() = InvoiceDraftLogic.minorUnitsToDouble(remainingBalanceMinor)
    val todayExpenses: Double get() = InvoiceDraftLogic.minorUnitsToDouble(todayExpensesMinor)
    val weekExpenses: Double get() = InvoiceDraftLogic.minorUnitsToDouble(weekExpensesMinor)
    val monthExpenses: Double get() = InvoiceDraftLogic.minorUnitsToDouble(monthExpensesMinor)
}

object DashboardProjection {

    fun project(
        invoices: List<Invoice>,
        incomes: List<IncomeRecord>,
        period: CyclePeriod,
        query: String,
        sortOrder: InvoiceSortOrder,
        nowMs: Long = System.currentTimeMillis(),
        timeZone: TimeZone = TimeZone.getDefault(),
    ): DashboardData {
        val tryInvoices = invoices.filter { it.isTryCurrency() }
        val nonTryInvoices = invoices.filterNot { it.isTryCurrency() }

        // Independent calendar window summaries in device timezone (TRY only), strictly bounded <= nowMs (A09)
        val startToday = FawateeriFormatters.startOfTodayMs(nowMs, timeZone)
        val startWeek = FawateeriFormatters.startOfWeekMs(nowMs, timeZone)
        val startMonth = FawateeriFormatters.startOfMonthMs(nowMs, timeZone)

        val todayExpensesMinor = sumInvoicesMinor(
            tryInvoices.filter { it.invoiceDateMs in startToday..nowMs }
        )
        val weekExpensesMinor = sumInvoicesMinor(
            tryInvoices.filter { it.invoiceDateMs in startWeek..nowMs }
        )
        val monthExpensesMinor = sumInvoicesMinor(
            tryInvoices.filter { it.invoiceDateMs in startMonth..nowMs }
        )

        // Separate non-TRY subtotals up to evaluation instant (never converted or summed across currencies)
        val otherCurrencyTotals = aggregateForeignCurrencies(
            nonTryInvoices.filter { it.invoiceDateMs <= nowMs }
        )

        // Same-period incomes ordered chronologically; only records <= nowMs can start an active cycle (A09)
        val periodIncomesAsc = incomes
            .filter { it.parsedPeriod() == period && it.recordedAtMs <= nowMs }
            .sortedWith(compareBy<IncomeRecord> { it.recordedAtMs }.thenBy { it.id })

        val activeIncome = periodIncomesAsc.lastOrNull()
        val hasActiveCycle = activeIncome != null
        val cycleStartMs = activeIncome?.recordedAtMs
        val cycleIncomeMinor = activeIncome?.let { toMinorSafe(it.amount) } ?: 0L

        val activeCycleTryInvoices = if (cycleStartMs != null) {
            tryInvoices.filter { it.invoiceDateMs in cycleStartMs..nowMs }
        } else {
            emptyList()
        }
        val cycleExpensesMinor = sumInvoicesMinor(activeCycleTryInvoices)
        val remainingBalanceMinor = if (hasActiveCycle) {
            InvoiceV2Codec.checkedSubtractMinor(cycleIncomeMinor, cycleExpensesMinor)
        } else {
            0L
        }

        // Income history series (real records only, up to last 4 same-period cycles)
        val lastFourIncomes = periodIncomesAsc.takeLast(4)
        val previousIncomeMinor = if (periodIncomesAsc.size >= 2) {
            toMinorSafe(periodIncomesAsc[periodIncomesAsc.size - 2].amount)
        } else {
            null
        }
        val incomeDeltaPercent = if (hasActiveCycle && previousIncomeMinor != null && previousIncomeMinor > 0L) {
            val diff = InvoiceV2Codec.checkedSubtractMinor(cycleIncomeMinor, previousIncomeMinor)
            ((diff.toDouble() / previousIncomeMinor.toDouble()) * 100.0).roundToInt()
        } else {
            null
        }
        val activeStartLabel = activeIncome?.let { rec ->
            rec.cycleStartLabel.trim().takeIf { it.isNotEmpty() }
                ?: FawateeriFormatters.formatArabicDayMonth(rec.recordedAtMs, timeZone)
        }
        val incomeHistory = IncomeHistorySeries(
            hasHistory = hasActiveCycle,
            points = lastFourIncomes.map { rec ->
                IncomePoint(
                    label = rec.cycleLabel.trim().ifEmpty {
                        FawateeriFormatters.formatArabicDayMonth(rec.recordedAtMs, timeZone)
                    },
                    amountMinor = toMinorSafe(rec.amount),
                )
            },
            currentIncomeMinor = cycleIncomeMinor,
            previousIncomeMinor = previousIncomeMinor,
            deltaPercent = incomeDeltaPercent,
            cycleStartLabel = activeStartLabel,
        )

        // Full-history search & currency-safe sort (derived independently from current cycle)
        val filteredInvoices = filterAndSortInvoices(
            invoices = invoices,
            query = query,
            sortOrder = sortOrder,
        )

        // Canonical Analytics projection reusing the exact same cycle & currency boundaries
        val analytics = buildAnalyticsProjection(
            tryInvoices = tryInvoices,
            nonTryInvoices = nonTryInvoices,
            periodIncomesAsc = periodIncomesAsc,
            period = period,
            nowMs = nowMs,
            timeZone = timeZone,
            startWeek = startWeek,
            startMonth = startMonth,
        )

        return DashboardData(
            selectedPeriod = period,
            searchQuery = query,
            sortOrder = sortOrder,
            allInvoices = invoices,
            filteredInvoices = filteredInvoices,
            allIncomes = incomes,
            periodIncomes = periodIncomesAsc.reversed(),
            hasActiveCycle = hasActiveCycle,
            cycleStartMs = cycleStartMs,
            cycleIncomeMinor = cycleIncomeMinor,
            cycleExpensesMinor = cycleExpensesMinor,
            remainingBalanceMinor = remainingBalanceMinor,
            todayExpensesMinor = todayExpensesMinor,
            weekExpensesMinor = weekExpensesMinor,
            monthExpensesMinor = monthExpensesMinor,
            otherCurrencyTotals = otherCurrencyTotals,
            incomeHistory = incomeHistory,
            analytics = analytics,
        )
    }

    fun filterAndSortInvoices(
        invoices: List<Invoice>,
        query: String,
        sortOrder: InvoiceSortOrder,
    ): List<Invoice> {
        val normalizedQuery = query.trim().lowercase()
        val searched = if (normalizedQuery.isEmpty()) {
            invoices
        } else {
            invoices.filter { inv ->
                inv.title.lowercase().contains(normalizedQuery) ||
                    (inv.notes?.lowercase()?.contains(normalizedQuery) == true) ||
                    inv.lineItems.any { it.name.lowercase().contains(normalizedQuery) } ||
                    inv.parsedCategories().any { cat ->
                        FawateeriFormatters.categoryArabicName(cat).lowercase().contains(normalizedQuery)
                    } ||
                    (inv.isMixed() && "مختلطة".contains(normalizedQuery)) ||
                    inv.displayCurrencySymbol().lowercase().contains(normalizedQuery) ||
                    inv.resolvedCurrencyCode().wireValue.lowercase().contains(normalizedQuery)
            }
        }

        return when (sortOrder) {
            InvoiceSortOrder.NEWEST -> searched.sortedWith(
                compareByDescending<Invoice> { it.invoiceDateMs }.thenByDescending { it.id }
            )
            InvoiceSortOrder.HIGHEST_AMOUNT -> sortByAmountWithinSameCurrency(searched, descending = true)
            InvoiceSortOrder.LOWEST_AMOUNT -> sortByAmountWithinSameCurrency(searched, descending = false)
        }
    }

    /**
     * Never compare unlike currency units numerically. Keep TRY first and preserve
     * deterministic currency grouping when multiple currencies exist, sorting by exact minor amount
     * strictly inside each currency bucket.
     */
    private fun sortByAmountWithinSameCurrency(
        invoices: List<Invoice>,
        descending: Boolean,
    ): List<Invoice> {
        if (invoices.size <= 1) return invoices
        val groups = linkedMapOf<String, MutableList<Invoice>>()
        invoices.sortedByDescending { it.invoiceDateMs }.forEach { inv ->
            groups.getOrPut(inv.currencyGroupingKey()) { mutableListOf() }.add(inv)
        }
        val orderedKeys = groups.keys.sortedWith(
            compareBy<String> { if (it == InvoiceCurrencyCode.TRY.wireValue) 0 else 1 }
        )
        val result = mutableListOf<Invoice>()
        orderedKeys.forEach { key ->
            val bucket = groups[key].orEmpty()
            val sortedBucket = if (descending) {
                bucket.sortedWith(compareByDescending<Invoice> { invoiceAmountMinorExact(it) }.thenByDescending { it.invoiceDateMs })
            } else {
                bucket.sortedWith(compareBy<Invoice> { invoiceAmountMinorExact(it) }.thenByDescending { it.invoiceDateMs })
            }
            result.addAll(sortedBucket)
        }
        return result
    }

    private fun buildAnalyticsProjection(
        tryInvoices: List<Invoice>,
        nonTryInvoices: List<Invoice>,
        periodIncomesAsc: List<IncomeRecord>,
        period: CyclePeriod,
        nowMs: Long,
        timeZone: TimeZone,
        startWeek: Long,
        startMonth: Long,
    ): AnalyticsProjection {
        val activeIncome = periodIncomesAsc.lastOrNull()
        val hasActiveCycle = activeIncome != null
        val currentStartMs = activeIncome?.recordedAtMs
            ?: if (period == CyclePeriod.MONTHLY) startMonth else startWeek

        val currentInvoices = tryInvoices.filter { it.invoiceDateMs in currentStartMs..nowMs }
        val currentNonTry = nonTryInvoices.filter { it.invoiceDateMs in currentStartMs..nowMs }

        val elapsedMs = (nowMs - currentStartMs).coerceAtLeast(1L)
        val previousIncome = if (periodIncomesAsc.size >= 2) {
            periodIncomesAsc[periodIncomesAsc.size - 2]
        } else {
            null
        }
        val hasPreviousCycle = previousIncome != null && activeIncome != null

        val previousComparableInvoices = if (hasPreviousCycle) {
            val prevStart = previousIncome.recordedAtMs
            val prevFullEnd = activeIncome.recordedAtMs
            val prevComparableEnd = minOf(prevFullEnd, saturatingElapsedEnd(prevStart, elapsedMs))
            tryInvoices.filter { it.invoiceDateMs in prevStart until prevComparableEnd }
        } else {
            emptyList()
        }

        val totalSpendMinor = sumInvoicesMinor(currentInvoices)
        val previousComparableTotalMinor = if (hasPreviousCycle) {
            sumInvoicesMinor(previousComparableInvoices)
        } else {
            null
        }

        // Exact line-item allocation without ever dividing scalar invoices equally across categories
        val categoryTotals = linkedMapOf<InvoiceCategory, Long>()
        val categoryProducts = linkedMapOf<InvoiceCategory, MutableMap<String, Pair<String, Long>>>()
        val globalProducts = linkedMapOf<String, Pair<String, Long>>()
        var unallocatedMinor = 0L
        var unallocatedCount = 0

        for (invoice in currentInvoices) {
            val invMinor = invoiceAmountMinorExact(invoice)
            if (invMinor <= 0L) continue

            if (invoice.lineItems.isNotEmpty()) {
                val itemsMinorSum = sumLineItemsMinor(invoice.lineItems)
                val exactMatch = if (invoice.isV2()) {
                    itemsMinorSum == invMinor
                } else {
                    abs(itemsMinorSum - invMinor) <= 1L
                }
                if (exactMatch) {
                    invoice.lineItems.forEach { item ->
                        val itemMinor = lineItemAmountMinorExact(item)
                        if (itemMinor <= 0L) return@forEach
                        val cat = InvoiceCategory.fromWire(item.category)
                        categoryTotals[cat] = InvoiceV2Codec.checkedAddMinor(categoryTotals[cat] ?: 0L, itemMinor)

                        val norm = normalizeProductName(item.name)
                        if (norm.isNotEmpty()) {
                            val display = item.name.trim()
                            val catMap = categoryProducts.getOrPut(cat) { linkedMapOf() }
                            val prevCat = catMap[norm]
                            catMap[norm] = (prevCat?.first ?: display) to
                                InvoiceV2Codec.checkedAddMinor(prevCat?.second ?: 0L, itemMinor)

                            val prevGlobal = globalProducts[norm]
                            globalProducts[norm] = (prevGlobal?.first ?: display) to
                                InvoiceV2Codec.checkedAddMinor(prevGlobal?.second ?: 0L, itemMinor)
                        }
                    }
                } else {
                    // Inconsistent legacy line-item subtotal -> report honestly as unallocated
                    unallocatedMinor = InvoiceV2Codec.checkedAddMinor(unallocatedMinor, invMinor)
                    unallocatedCount++
                }
            } else {
                val cats = invoice.parsedCategories()
                if (cats.size == 1) {
                    val onlyCat = cats.first()
                    categoryTotals[onlyCat] = InvoiceV2Codec.checkedAddMinor(categoryTotals[onlyCat] ?: 0L, invMinor)
                } else {
                    // Legacy mixed invoice without lineItems -> never invent an equal split
                    unallocatedMinor = InvoiceV2Codec.checkedAddMinor(unallocatedMinor, invMinor)
                    unallocatedCount++
                }
            }
        }

        // Build previous comparable product totals (for top-product comparison)
        val previousProducts = mutableMapOf<String, Long>()
        if (hasPreviousCycle) {
            for (invoice in previousComparableInvoices) {
                val invMinor = invoiceAmountMinorExact(invoice)
                if (invoice.lineItems.isNotEmpty()) {
                    val itemsMinorSum = sumLineItemsMinor(invoice.lineItems)
                    val exactMatch = if (invoice.isV2()) {
                        itemsMinorSum == invMinor
                    } else {
                        abs(itemsMinorSum - invMinor) <= 1L
                    }
                    if (exactMatch) {
                        invoice.lineItems.forEach { item ->
                            val itemMinor = lineItemAmountMinorExact(item)
                            val norm = normalizeProductName(item.name)
                            if (norm.isNotEmpty() && itemMinor > 0L) {
                                previousProducts[norm] =
                                    InvoiceV2Codec.checkedAddMinor(previousProducts[norm] ?: 0L, itemMinor)
                            }
                        }
                    }
                }
            }
        }

        val topProductEntry = globalProducts.entries
            .maxWithOrNull(compareBy<Map.Entry<String, Pair<String, Long>>> { it.value.second }.thenByDescending { it.key })

        val topProduct = if (topProductEntry != null && totalSpendMinor > 0L) {
            val (normName, pair) = topProductEntry
            val (displayName, prodMinor) = pair
            val prevProdMinor = if (hasPreviousCycle) previousProducts[normName] ?: 0L else null
            val deltaPct = if (hasPreviousCycle && prevProdMinor != null && prevProdMinor > 0L) {
                val diff = InvoiceV2Codec.checkedSubtractMinor(prodMinor, prevProdMinor)
                ((diff.toDouble() / prevProdMinor.toDouble()) * 100.0).roundToInt()
            } else {
                null
            }
            TopProductInsight(
                normalizedName = normName,
                displayName = displayName,
                amountMinor = prodMinor,
                shareOfTotalPercent = (prodMinor.toDouble() / totalSpendMinor.toDouble()) * 100.0,
                previousComparableMinor = prevProdMinor,
                deltaPercent = deltaPct,
            )
        } else {
            null
        }

        // Category groups with nested product lines sharing the SAME totalSpendMinor denominator
        val categoryGroups = if (totalSpendMinor > 0L) {
            categoryTotals.entries
                .sortedByDescending { it.value }
                .map { (cat, catMinor) ->
                    val nestedProducts = categoryProducts[cat].orEmpty().entries
                        .sortedByDescending { it.value.second }
                        .map { (norm, pPair) ->
                            ProductSpendItem(
                                normalizedName = norm,
                                displayName = pPair.first,
                                category = cat,
                                amountMinor = pPair.second,
                                shareOfTotalPercent = (pPair.second.toDouble() / totalSpendMinor.toDouble()) * 100.0,
                            )
                        }
                    CategoryAnalyticsGroup(
                        category = cat,
                        amountMinor = catMinor,
                        shareOfTotalPercent = (catMinor.toDouble() / totalSpendMinor.toDouble()) * 100.0,
                        products = nestedProducts,
                    )
                }
        } else {
            emptyList()
        }

        // Spending trend series across real same-period cycles (up to 4 points).
        // Prior cycles use the matched elapsed interval capped by each prior cycle's real end
        // so plotted points, percentage delta, and comparison label stay strictly consistent.
        val trendPoints = if (periodIncomesAsc.isNotEmpty()) {
            val windowIncomes = periodIncomesAsc.takeLast(4)
            windowIncomes.mapIndexed { idx, rec ->
                val start = rec.recordedAtMs
                val isLast = idx == windowIncomes.lastIndex
                val cycleSum = if (isLast) {
                    sumInvoicesMinor(
                        tryInvoices.filter { it.invoiceDateMs in start..nowMs }
                    )
                } else {
                    val fullCycleEnd = windowIncomes[idx + 1].recordedAtMs
                    val endExclusive = minOf(fullCycleEnd, saturatingElapsedEnd(start, elapsedMs))
                    sumInvoicesMinor(
                        tryInvoices.filter { it.invoiceDateMs >= start && it.invoiceDateMs < endExclusive }
                    )
                }
                SpendingTrendPoint(
                    label = rec.cycleLabel.trim().ifEmpty {
                        FawateeriFormatters.formatArabicDayMonth(rec.recordedAtMs, timeZone)
                    },
                    amountMinor = cycleSum,
                    isCurrent = isLast,
                )
            }
        } else {
            emptyList()
        }

        val trendDeltaPercent = if (hasPreviousCycle && previousComparableTotalMinor != null && previousComparableTotalMinor > 0L) {
            val diff = InvoiceV2Codec.checkedSubtractMinor(totalSpendMinor, previousComparableTotalMinor)
            ((diff.toDouble() / previousComparableTotalMinor.toDouble()) * 100.0).roundToInt()
        } else {
            null
        }

        val elapsedDays = computeElapsedDays(currentStartMs, nowMs, timeZone)
        val comparisonLabel = if (hasPreviousCycle && previousComparableTotalMinor != null && previousComparableTotalMinor > 0L) {
            val prevLabel = previousIncome.cycleLabel.trim().ifEmpty {
                if (period == CyclePeriod.MONTHLY) "الدورة السابقة" else "الأسبوع السابق"
            }
            val daysText = when (elapsedDays) {
                1 -> "أول يوم"
                2 -> "أول يومين"
                in 3..10 -> "أول ${FawateeriFormatters.toArabicIndicDigits(elapsedDays)} أيام"
                else -> "أول ${FawateeriFormatters.toArabicIndicDigits(elapsedDays)} يوماً"
            }
            "مقارنة بـ $daysText من $prevLabel"
        } else {
            null
        }

        return AnalyticsProjection(
            period = period,
            hasActiveCycle = hasActiveCycle,
            hasPreviousCycle = hasPreviousCycle,
            totalSpendMinor = totalSpendMinor,
            unallocatedLegacyMinor = unallocatedMinor,
            unallocatedLegacyCount = unallocatedCount,
            topProduct = topProduct,
            spendingTrend = SpendingTrendSeries(
                currentTotalMinor = totalSpendMinor,
                previousComparableMinor = previousComparableTotalMinor,
                deltaPercent = trendDeltaPercent,
                hasPreviousCycle = hasPreviousCycle,
                comparisonLabel = comparisonLabel,
                points = trendPoints,
            ),
            categories = categoryGroups,
            excludedForeignCurrencies = aggregateForeignCurrencies(currentNonTry),
        )
    }

    fun normalizeProductName(raw: String): String {
        return raw.trim()
            .replace(Regex("\\s+"), " ")
            .lowercase()
    }

    private fun saturatingElapsedEnd(startMs: Long, elapsedMs: Long): Long {
        return if (startMs > Long.MAX_VALUE - elapsedMs) Long.MAX_VALUE else startMs + elapsedMs
    }

    private fun aggregateForeignCurrencies(invoices: List<Invoice>): List<ForeignCurrencySubtotal> {
        if (invoices.isEmpty()) return emptyList()
        val grouped = linkedMapOf<String, Triple<InvoiceCurrencyCode, String, Pair<Long, Int>>>()
        invoices.forEach { inv ->
            val key = inv.currencyGroupingKey()
            val minor = invoiceAmountMinorExact(inv)
            val prev = grouped[key]
            val nextMinor = InvoiceV2Codec.checkedAddMinor(prev?.third?.first ?: 0L, minor)
            val nextCount = (prev?.third?.second ?: 0) + 1
            grouped[key] = Triple(inv.resolvedCurrencyCode(), inv.displayCurrencySymbol(), nextMinor to nextCount)
        }
        return grouped.values.map { (code, symbol, pair) ->
            ForeignCurrencySubtotal(
                currencyCode = code,
                symbol = symbol,
                amountMinor = pair.first,
                invoiceCount = pair.second,
            )
        }
    }

    private fun sumInvoicesMinor(invoices: List<Invoice>): Long {
        var total = 0L
        for (inv in invoices) {
            total = InvoiceV2Codec.checkedAddMinor(total, invoiceAmountMinorExact(inv))
        }
        return total
    }

    private fun sumLineItemsMinor(items: List<InvoiceLineItem>): Long {
        var total = 0L
        for (item in items) {
            total = InvoiceV2Codec.checkedAddMinor(total, lineItemAmountMinorExact(item))
        }
        return total
    }

    private fun invoiceAmountMinorExact(invoice: Invoice): Long {
        val exact = invoice.amountMinor
        if (exact != null) {
            if (exact < 0L) throw InvoiceArithmeticOverflowException("Negative exact invoice minor amount")
            return exact
        }
        return toMinorSafe(invoice.amount)
    }

    private fun lineItemAmountMinorExact(item: InvoiceLineItem): Long {
        val exact = item.lineTotalMinor
        if (exact != null) {
            if (exact < 0L) throw InvoiceArithmeticOverflowException("Negative exact line-item minor amount")
            return exact
        }
        return toMinorSafe(item.price)
    }

    private fun toMinorSafe(amount: Double): Long {
        if (!amount.isFinite() || amount <= 0.0) return 0L
        return InvoiceDraftLogic.doubleToMinorUnits(amount)
            ?: throw InvoiceArithmeticOverflowException("Amount cannot be represented in exact minor units")
    }

    private fun computeElapsedDays(startMs: Long, endMs: Long, timeZone: TimeZone): Int {
        if (endMs <= startMs) return 1
        val startCal = Calendar.getInstance(timeZone).apply {
            timeInMillis = startMs
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val endCal = Calendar.getInstance(timeZone).apply {
            timeInMillis = endMs
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        var days = 1
        val cursor = startCal.clone() as Calendar
        while (cursor.timeInMillis < endCal.timeInMillis && days < 366) {
            cursor.add(Calendar.DAY_OF_YEAR, 1)
            days++
        }
        return days
    }
}
