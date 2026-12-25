package com.example.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class DashboardProjectionTest {

    private fun utcTime(year: Int, monthZeroBased: Int, day: Int, hour: Int = 12, minute: Int = 0): Long {
        return Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            set(Calendar.YEAR, year)
            set(Calendar.MONTH, monthZeroBased)
            set(Calendar.DAY_OF_MONTH, day)
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, minute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    }

    @Test
    fun initialProfilePayload_containsProfileOnlyAndNoDemoSeedFlag() {
        val payload = FawateeriRepository.buildInitialProfilePayload("user_123")
        assertEquals("user_123", payload["userId"])
        assertEquals(CyclePeriod.MONTHLY.wireValue, payload["selectedPeriod"])
        assertEquals(false, payload["seededDefaults"])
        assertTrue(payload.containsKey("createdAt"))
        assertTrue(payload.containsKey("updatedAt"))
        assertEquals(5, payload.size)
    }

    @Test
    fun emptyWorkspace_distinguishesNoActiveCycleFromZeroAndProducesEmptySeries() {
        val tz = TimeZone.getTimeZone("UTC")
        val now = utcTime(2026, Calendar.MARCH, 15, 14, 0)

        val result = DashboardProjection.project(
            invoices = emptyList(),
            incomes = emptyList(),
            period = CyclePeriod.MONTHLY,
            query = "",
            sortOrder = InvoiceSortOrder.NEWEST,
            nowMs = now,
            timeZone = tz,
        )

        assertFalse(result.hasActiveCycle)
        assertNull(result.cycleStartMs)
        assertEquals(0L, result.cycleIncomeMinor)
        assertEquals(0L, result.cycleExpensesMinor)
        assertEquals(0L, result.remainingBalanceMinor)
        assertEquals(0L, result.todayExpensesMinor)
        assertEquals(0L, result.weekExpensesMinor)
        assertEquals(0L, result.monthExpensesMinor)
        assertFalse(result.incomeHistory.hasHistory)
        assertTrue(result.incomeHistory.points.isEmpty())
        assertNull(result.incomeHistory.previousIncomeMinor)
        assertNull(result.incomeHistory.deltaPercent)
        assertTrue(result.otherCurrencyTotals.isEmpty())
    }

    @Test
    fun newIncomeStartsNewCycle_excludesPriorExpenses_retainsAllHistory_andAllowsNegativeRemaining() {
        val tz = TimeZone.getTimeZone("UTC")
        val oldIncomeMs = utcTime(2026, Calendar.FEBRUARY, 1, 9, 0)
        val oldExpenseMs = utcTime(2026, Calendar.FEBRUARY, 20, 11, 0)
        val newIncomeMs = utcTime(2026, Calendar.MARCH, 1, 10, 0)
        val beforeBoundaryMs = utcTime(2026, Calendar.MARCH, 1, 9, 59)
        val onBoundaryMs = utcTime(2026, Calendar.MARCH, 1, 10, 0)
        val afterBoundaryMs = utcTime(2026, Calendar.MARCH, 10, 15, 0)
        val now = utcTime(2026, Calendar.MARCH, 12, 18, 0)

        val incomes = listOf(
            IncomeRecord(
                id = "inc_feb",
                amount = 4000.0,
                periodType = CyclePeriod.MONTHLY.wireValue,
                cycleLabel = "فبراير",
                cycleStartLabel = "1 فبراير",
                recordedAtMs = oldIncomeMs,
            ),
            IncomeRecord(
                id = "inc_mar",
                amount = 5000.0,
                periodType = CyclePeriod.MONTHLY.wireValue,
                cycleLabel = "مارس",
                cycleStartLabel = "1 مارس",
                recordedAtMs = newIncomeMs,
            ),
        )
        val invoices = listOf(
            Invoice(id = "inv_feb", title = "قديمة", amount = 800.0, invoiceDateMs = oldExpenseMs, currencyCode = "TRY"),
            Invoice(id = "inv_before", title = "قبل البدء", amount = 250.0, invoiceDateMs = beforeBoundaryMs, currencyCode = "TRY"),
            Invoice(id = "inv_on", title = "عند البدء", amount = 2200.0, invoiceDateMs = onBoundaryMs, currencyCode = "TRY"),
            Invoice(id = "inv_after", title = "بعد البدء", amount = 3400.0, invoiceDateMs = afterBoundaryMs, currencyCode = "TRY"),
        )

        val result = DashboardProjection.project(
            invoices = invoices,
            incomes = incomes,
            period = CyclePeriod.MONTHLY,
            query = "",
            sortOrder = InvoiceSortOrder.NEWEST,
            nowMs = now,
            timeZone = tz,
        )

        assertTrue(result.hasActiveCycle)
        assertEquals(newIncomeMs, result.cycleStartMs)
        assertEquals(500_000L, result.cycleIncomeMinor)
        // Only inv_on (2200) + inv_after (3400) = 5600 TRY inside active cycle
        assertEquals(560_000L, result.cycleExpensesMinor)
        // Negative remaining allowed: 5000 - 5600 = -600 TRY
        assertEquals(-60_000L, result.remainingBalanceMinor)
        // All 4 invoices and both incomes retained
        assertEquals(4, result.allInvoices.size)
        assertEquals(2, result.allIncomes.size)
        // Month calendar summary includes inv_before (250) + inv_on (2200) + inv_after (3400) = 5850 TRY
        assertEquals(585_000L, result.monthExpensesMinor)
        // Income history compares March (5000) vs February (4000) -> +25%
        assertTrue(result.incomeHistory.hasHistory)
        assertEquals(2, result.incomeHistory.points.size)
        assertEquals(400_000L, result.incomeHistory.previousIncomeMinor)
        assertEquals(25, result.incomeHistory.deltaPercent)
    }

    @Test
    fun calendarSummaries_areDstSafeAndIndependentOfCycleStart() {
        // America/New_York springs forward on Sunday March 8, 2026 at 02:00 -> 03:00 (23-hour day).
        val nyTz = TimeZone.getTimeZone("America/New_York")
        fun nyTime(month: Int, day: Int, hour: Int, minute: Int): Long {
            return Calendar.getInstance(nyTz).apply {
                set(Calendar.YEAR, 2026)
                set(Calendar.MONTH, month)
                set(Calendar.DAY_OF_MONTH, day)
                set(Calendar.HOUR_OF_DAY, hour)
                set(Calendar.MINUTE, minute)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }.timeInMillis
        }

        // Now is Tuesday March 10, 2026 14:00 EDT; Arabic calendar week starts Saturday March 7 00:00 EST (crosses DST!)
        val now = nyTime(Calendar.MARCH, 10, 14, 0)
        // Active cycle started earlier today at 13:00 (after morning invoices)
        val activeIncome = IncomeRecord(
            id = "inc_1",
            amount = 1000.0,
            periodType = CyclePeriod.WEEKLY.wireValue,
            cycleLabel = "10 مارس",
            recordedAtMs = nyTime(Calendar.MARCH, 10, 13, 0),
        )
        val invoices = listOf(
            // Friday March 6 23:30 EST -> in March ONLY (before Saturday Mar 7 week start)
            Invoice(id = "inv_fri", title = "الجمعة", amount = 100.0, invoiceDateMs = nyTime(Calendar.MARCH, 6, 23, 30)),
            // Sunday March 8 23:30 EDT (DST spring-forward day) -> in this week (Sat Mar 7..Tue Mar 10) & this month, NOT today
            Invoice(id = "inv_dst", title = "أحد التوقيت", amount = 200.0, invoiceDateMs = nyTime(Calendar.MARCH, 8, 23, 30)),
            // Tuesday March 10 08:00 EDT -> TODAY, before cycle start -> in calendar today/week/month, NOT in cycleExpenses
            Invoice(id = "inv_tue_am", title = "صباح اليوم", amount = 50.0, invoiceDateMs = nyTime(Calendar.MARCH, 10, 8, 0)),
            // Tuesday March 10 13:30 EDT -> TODAY, after cycle start -> in cycleExpenses AND today/week/month
            Invoice(id = "inv_tue_pm", title = "مساء اليوم", amount = 75.0, invoiceDateMs = nyTime(Calendar.MARCH, 10, 13, 30)),
        )

        val result = DashboardProjection.project(
            invoices = invoices,
            incomes = listOf(activeIncome),
            period = CyclePeriod.WEEKLY,
            query = "",
            sortOrder = InvoiceSortOrder.NEWEST,
            nowMs = now,
            timeZone = nyTz,
        )

        assertEquals(7_500L, result.cycleExpensesMinor)
        assertEquals(92_500L, result.remainingBalanceMinor)
        assertEquals(12_500L, result.todayExpensesMinor) // 50 + 75
        assertEquals(32_500L, result.weekExpensesMinor)  // 200 (Sun DST) + 50 + 75
        assertEquals(42_500L, result.monthExpensesMinor) // 100 (Fri) + 200 + 50 + 75
    }

    @Test
    fun differingPeriodAndNonTryCurrencies_areNeverMixedIntoTryTotalsAndAreDisclosedSeparately() {
        val tz = TimeZone.getTimeZone("UTC")
        val cycleStart = utcTime(2026, Calendar.MARCH, 1, 8, 0)
        val now = utcTime(2026, Calendar.MARCH, 5, 16, 0)

        val incomes = listOf(
            IncomeRecord(
                id = "inc_monthly",
                amount = 10_000.0,
                periodType = CyclePeriod.MONTHLY.wireValue,
                cycleLabel = "مارس",
                recordedAtMs = cycleStart,
            ),
            IncomeRecord(
                id = "inc_weekly",
                amount = 2_000.0,
                periodType = CyclePeriod.WEEKLY.wireValue,
                cycleLabel = "الأسبوع الأول",
                recordedAtMs = utcTime(2026, Calendar.MARCH, 2, 8, 0),
            ),
        )
        val invoices = listOf(
            Invoice(id = "inv_try", title = "سوبرماركت", amount = 400.0, invoiceDateMs = utcTime(2026, Calendar.MARCH, 5, 10, 0), currencyCode = "TRY"),
            Invoice(id = "inv_usd", title = "تسوق دولي", amount = 50.0, invoiceDateMs = utcTime(2026, Calendar.MARCH, 5, 11, 0), currencyCode = "USD"),
            Invoice(id = "inv_eur", title = "تطبيق", amount = 20.0, invoiceDateMs = utcTime(2026, Calendar.MARCH, 5, 12, 0), currencyCode = "EUR"),
            Invoice(id = "inv_custom", title = "عملة مخصصة", amount = 100.0, invoiceDateMs = utcTime(2026, Calendar.MARCH, 5, 13, 0), currencyCode = "CUSTOM", customCurrencyLabel = "SAR"),
        )

        val monthly = DashboardProjection.project(
            invoices = invoices,
            incomes = incomes,
            period = CyclePeriod.MONTHLY,
            query = "",
            sortOrder = InvoiceSortOrder.NEWEST,
            nowMs = now,
            timeZone = tz,
        )

        // Monthly picks monthly income only (10,000), NOT weekly income (2,000)
        assertEquals(1_000_000L, monthly.cycleIncomeMinor)
        // TRY only -> 400 TRY (USD/EUR/SAR never summed into TRY)
        assertEquals(40_000L, monthly.cycleExpensesMinor)
        assertEquals(960_000L, monthly.remainingBalanceMinor)
        assertEquals(40_000L, monthly.todayExpensesMinor)
        // Disclosed separately per currency
        assertEquals(3, monthly.otherCurrencyTotals.size)
        assertEquals(5_000L, monthly.otherCurrencyTotals.first { it.currencyCode == InvoiceCurrencyCode.USD }.amountMinor)
        assertEquals(2_000L, monthly.otherCurrencyTotals.first { it.currencyCode == InvoiceCurrencyCode.EUR }.amountMinor)
        assertEquals(10_000L, monthly.otherCurrencyTotals.first { it.currencyCode == InvoiceCurrencyCode.CUSTOM }.amountMinor)
        assertEquals("SAR", monthly.otherCurrencyTotals.first { it.currencyCode == InvoiceCurrencyCode.CUSTOM }.symbol)

        // Switching to WEEKLY isolates weekly income (2,000) cleanly
        val weekly = DashboardProjection.project(
            invoices = invoices,
            incomes = incomes,
            period = CyclePeriod.WEEKLY,
            query = "",
            sortOrder = InvoiceSortOrder.NEWEST,
            nowMs = now,
            timeZone = tz,
        )
        assertEquals(200_000L, weekly.cycleIncomeMinor)
        assertEquals(40_000L, weekly.cycleExpensesMinor)
        assertEquals(160_000L, weekly.remainingBalanceMinor)
    }

    @Test
    fun sortByAmount_keepsDifferentCurrenciesGroupedWithoutCrossCurrencyComparison() {
        val now = utcTime(2026, Calendar.MARCH, 10, 12, 0)
        val invoices = listOf(
            Invoice(id = "try_small", title = "تري صغير", amount = 25.0, invoiceDateMs = now - 4000, currencyCode = "TRY"),
            Invoice(id = "usd_big", title = "دولار كبير", amount = 500.0, invoiceDateMs = now - 3000, currencyCode = "USD"),
            Invoice(id = "try_big", title = "تري كبير", amount = 150.0, invoiceDateMs = now - 2000, currencyCode = "TRY"),
            Invoice(id = "usd_small", title = "دولار صغير", amount = 10.0, invoiceDateMs = now - 1000, currencyCode = "USD"),
        )

        val highest = DashboardProjection.filterAndSortInvoices(invoices, "", InvoiceSortOrder.HIGHEST_AMOUNT)
        assertEquals(listOf("try_big", "try_small", "usd_big", "usd_small"), highest.map { it.id })

        val lowest = DashboardProjection.filterAndSortInvoices(invoices, "", InvoiceSortOrder.LOWEST_AMOUNT)
        assertEquals(listOf("try_small", "try_big", "usd_small", "usd_big"), lowest.map { it.id })
    }

    // ---- Gate C: Analytics Projection Tests ----

    @Test
    fun analytics_computesRealTopProductByNormalizedName_exactNonEqualShares_andComparableIntervalDelta() {
        val tz = TimeZone.getTimeZone("UTC")
        val prevCycleStart = utcTime(2026, Calendar.FEBRUARY, 1, 9, 0)
        val currCycleStart = utcTime(2026, Calendar.MARCH, 1, 9, 0)
        // 10 days elapsed into March cycle -> comparable Feb window is Feb 1..Feb 11
        val now = utcTime(2026, Calendar.MARCH, 11, 9, 0)

        val incomes = listOf(
            IncomeRecord(
                id = "inc_feb",
                amount = 5000.0,
                periodType = CyclePeriod.MONTHLY.wireValue,
                cycleLabel = "فبراير",
                recordedAtMs = prevCycleStart,
            ),
            IncomeRecord(
                id = "inc_mar",
                amount = 6000.0,
                periodType = CyclePeriod.MONTHLY.wireValue,
                cycleLabel = "مارس",
                recordedAtMs = currCycleStart,
            ),
        )

        val invoices = listOf(
            // Previous cycle INSIDE comparable elapsed window (Feb 5): coffee = 200, total = 800
            Invoice(
                id = "inv_feb_in",
                title = "فبراير مبكر",
                amount = 800.0,
                categories = listOf(InvoiceCategory.GROCERIES.wireValue),
                invoiceDateMs = utcTime(2026, Calendar.FEBRUARY, 5, 10, 0),
                lineItems = listOf(
                    InvoiceLineItem(name = "قهوة", price = 200.0, category = InvoiceCategory.GROCERIES.wireValue),
                    InvoiceLineItem(name = "خبز", price = 600.0, category = InvoiceCategory.GROCERIES.wireValue),
                ),
            ),
            // Previous cycle AFTER comparable elapsed window (Feb 25): MUST NOT enter comparable elapsed total!
            Invoice(
                id = "inv_feb_late",
                title = "فبراير متأخر",
                amount = 2000.0,
                categories = listOf(InvoiceCategory.GROCERIES.wireValue),
                invoiceDateMs = utcTime(2026, Calendar.FEBRUARY, 25, 10, 0),
                lineItems = listOf(
                    InvoiceLineItem(name = "قهوة", price = 2000.0, category = InvoiceCategory.GROCERIES.wireValue),
                ),
            ),
            // Current cycle invoice 1 (Mar 3): mixed Groceries (400: coffee 250 + bread 150) + Clothing (600: shoes 600) = 1000
            // Wait: we want NO equal split -> Groceries 40% (400), Clothing 60% (600)!
            Invoice(
                id = "inv_mar_1",
                title = "تسوق مارس",
                amount = 850.0,
                categories = listOf(InvoiceCategory.GROCERIES.wireValue, InvoiceCategory.CLOTHING_SHOES.wireValue),
                invoiceDateMs = utcTime(2026, Calendar.MARCH, 3, 12, 0),
                lineItems = listOf(
                    InvoiceLineItem(name = "  قهوة  ", price = 250.0, category = InvoiceCategory.GROCERIES.wireValue),
                    InvoiceLineItem(name = "حذاء شتوي", price = 600.0, category = InvoiceCategory.CLOTHING_SHOES.wireValue),
                ),
            ),
            // Current cycle invoice 2 (Mar 8): repeated "قهوة" (150) -> total coffee = 250 + 150 = 400!
            // Total March TRY = 1000. Clothing = 600 (60%), Groceries = 400 (40%).
            // Top product: "حذاء شتوي" = 600 (60%) vs "قهوة" = 400 (40%). Wait: let's add one more coffee so coffee = 400, jacket = 350, bread = 250 -> total 1000!
            Invoice(
                id = "inv_mar_2",
                title = "مقهى",
                amount = 150.0,
                categories = listOf(InvoiceCategory.GROCERIES.wireValue),
                invoiceDateMs = utcTime(2026, Calendar.MARCH, 8, 12, 0),
                lineItems = listOf(
                    InvoiceLineItem(name = "قهوة", price = 150.0, category = InvoiceCategory.GROCERIES.wireValue),
                ),
            ),
            // Non-TRY invoice in March -> excluded from TRY analytics & disclosed separately
            Invoice(
                id = "inv_mar_usd",
                title = "اشتراك دولار",
                amount = 30.0,
                categories = listOf(InvoiceCategory.SERVICES.wireValue),
                invoiceDateMs = utcTime(2026, Calendar.MARCH, 6, 12, 0),
                currencyCode = "USD",
            ),
        )

        val projected = DashboardProjection.project(
            invoices = invoices,
            incomes = incomes,
            period = CyclePeriod.MONTHLY,
            query = "",
            sortOrder = InvoiceSortOrder.NEWEST,
            nowMs = now,
            timeZone = tz,
        )
        val analytics = projected.analytics

        // Total current TRY spend = 850 + 150 = 1000 TRY (30 USD excluded)
        assertEquals(100_000L, analytics.totalSpendMinor)
        assertEquals(0L, analytics.unallocatedLegacyMinor)
        assertEquals(1, analytics.excludedForeignCurrencies.size)
        assertEquals(3_000L, analytics.excludedForeignCurrencies.first().amountMinor)

        // Exact non-equal category shares: Clothing 60% (600 TRY), Groceries 40% (400 TRY)
        assertEquals(2, analytics.categories.size)
        val clothing = analytics.categories[0]
        val groceries = analytics.categories[1]
        assertEquals(InvoiceCategory.CLOTHING_SHOES, clothing.category)
        assertEquals(60_000L, clothing.amountMinor)
        assertEquals(60.0, clothing.shareOfTotalPercent, 0.001)
        assertEquals(InvoiceCategory.GROCERIES, groceries.category)
        assertEquals(40_000L, groceries.amountMinor)
        assertEquals(40.0, groceries.shareOfTotalPercent, 0.001)

        // Repeated normalized "قهوة" rows merged into 400 TRY (40% of total)
        assertEquals(1, groceries.products.size)
        assertEquals(40_000L, groceries.products.first().amountMinor)
        assertEquals(40.0, groceries.products.first().shareOfTotalPercent, 0.001)

        // Top product is "حذاء شتوي" (600 TRY = 60%), absent in comparable Feb window -> deltaPercent is null (honest no comparison)
        assertEquals("حذاء شتوي", analytics.topProduct?.displayName)
        assertEquals(60_000L, analytics.topProduct?.amountMinor)
        assertEquals(60.0, analytics.topProduct?.shareOfTotalPercent ?: -1.0, 0.001)
        assertNull(analytics.topProduct?.deltaPercent)

        // Spending trend compares March (1000) vs comparable elapsed Feb (800, NOT 2800!) -> +25%
        assertTrue(analytics.hasPreviousCycle)
        assertEquals(80_000L, analytics.spendingTrend.previousComparableMinor)
        assertEquals(25, analytics.spendingTrend.deltaPercent)
        assertEquals(2, analytics.spendingTrend.points.size)
        // Plotted comparable points MUST reflect matched elapsed interval 800 -> 1000 (not 2800 -> 1000)
        assertEquals(listOf(80_000L, 100_000L), analytics.spendingTrend.points.map { it.amountMinor })
    }

    @Test
    fun analytics_reportsLegacyMixedWithoutLineItemsHonestlyAsUnallocatedWithoutEqualSplit() {
        val tz = TimeZone.getTimeZone("UTC")
        val start = utcTime(2026, Calendar.MARCH, 1, 9, 0)
        val now = utcTime(2026, Calendar.MARCH, 10, 12, 0)

        val incomes = listOf(
            IncomeRecord(
                id = "inc_1",
                amount = 3000.0,
                periodType = CyclePeriod.MONTHLY.wireValue,
                cycleLabel = "مارس",
                recordedAtMs = start,
            )
        )
        val invoices = listOf(
            // Single-category legacy invoice without lineItems -> allocated directly to TRANSPORT (200)
            Invoice(
                id = "legacy_single",
                title = "مواصلات قديمة",
                amount = 200.0,
                categories = listOf(InvoiceCategory.TRANSPORT.wireValue),
                lineItems = emptyList(),
                invoiceDateMs = utcTime(2026, Calendar.MARCH, 2, 10, 0),
            ),
            // Mixed legacy invoice WITHOUT lineItems -> MUST NOT be split 50/50 -> unallocated (300)
            Invoice(
                id = "legacy_mixed",
                title = "فاتورة مختلطة قديمة",
                amount = 300.0,
                categories = listOf(InvoiceCategory.GROCERIES.wireValue, InvoiceCategory.CLEANING.wireValue),
                lineItems = emptyList(),
                invoiceDateMs = utcTime(2026, Calendar.MARCH, 4, 10, 0),
            ),
        )

        val analytics = DashboardProjection.project(
            invoices = invoices,
            incomes = incomes,
            period = CyclePeriod.MONTHLY,
            query = "",
            sortOrder = InvoiceSortOrder.NEWEST,
            nowMs = now,
            timeZone = tz,
        ).analytics

        assertEquals(50_000L, analytics.totalSpendMinor)
        assertEquals(30_000L, analytics.unallocatedLegacyMinor)
        assertEquals(1, analytics.unallocatedLegacyCount)
        assertEquals(1, analytics.categories.size)
        assertEquals(InvoiceCategory.TRANSPORT, analytics.categories.first().category)
        assertEquals(20_000L, analytics.categories.first().amountMinor)
        // Denominator is TOTAL 500 TRY -> Transport is 40% (200 / 500), Unallocated is 60% (300 / 500)
        assertEquals(40.0, analytics.categories.first().shareOfTotalPercent, 0.001)
        // No previous cycle -> no fake comparison percentage
        assertFalse(analytics.hasPreviousCycle)
        assertNull(analytics.spendingTrend.deltaPercent)
        assertNull(analytics.spendingTrend.comparisonLabel)
    }

    @Test
    fun mandatoryOffpageFixture_200TryIncome_40Recent_80OlderCoffee_10PreCycle() {
        val tz = TimeZone.getTimeZone("UTC")
        val cycleStart = utcTime(2026, Calendar.MARCH, 1, 9, 0)
        val now = utcTime(2026, Calendar.MARCH, 20, 12, 0)

        val incomes = listOf(
            IncomeRecord(
                id = "inc_try_200",
                amount = 200.0,
                periodType = CyclePeriod.MONTHLY.wireValue,
                cycleLabel = "مارس",
                recordedAtMs = cycleStart,
            )
        )
        // Simulate many recent non-coffee invoices + 40 TRY recent + older 80 TRY coffee + 10 TRY pre-cycle
        val invoices = listOf(
            Invoice(
                id = "inv_recent_40",
                title = "خبز وحليب",
                amount = 40.0,
                amountMinor = 4_000L,
                storageFormat = InvoiceStorageFormat.V2_SUBCOLLECTION,
                revision = 1,
                categories = listOf(InvoiceCategory.GROCERIES.wireValue),
                invoiceDateMs = utcTime(2026, Calendar.MARCH, 19, 10, 0),
                currencyCode = InvoiceCurrencyCode.TRY.wireValue,
                lineItems = listOf(
                    InvoiceLineItem(
                        name = "خبز وحليب",
                        price = 40.0,
                        category = InvoiceCategory.GROCERIES.wireValue,
                        quantity = 1,
                        unitPrice = 40.0,
                        unitPriceMinor = 4_000L,
                        lineTotalMinor = 4_000L,
                        slot = 0,
                    )
                ),
            ),
            Invoice(
                id = "inv_older_80_coffee",
                title = "قهوة",
                amount = 80.0,
                amountMinor = 8_000L,
                storageFormat = InvoiceStorageFormat.V2_SUBCOLLECTION,
                revision = 1,
                categories = listOf(InvoiceCategory.GROCERIES.wireValue),
                invoiceDateMs = utcTime(2026, Calendar.MARCH, 2, 10, 0),
                currencyCode = InvoiceCurrencyCode.TRY.wireValue,
                lineItems = listOf(
                    InvoiceLineItem(
                        name = "قهوة",
                        price = 80.0,
                        category = InvoiceCategory.GROCERIES.wireValue,
                        quantity = 2,
                        unitPrice = 40.0,
                        unitPriceMinor = 4_000L,
                        lineTotalMinor = 8_000L,
                        slot = 0,
                    )
                ),
            ),
            Invoice(
                id = "inv_pre_cycle_10",
                title = "مواصلات قديمة",
                amount = 10.0,
                amountMinor = 1_000L,
                storageFormat = InvoiceStorageFormat.V2_SUBCOLLECTION,
                revision = 1,
                categories = listOf(InvoiceCategory.TRANSPORT.wireValue),
                invoiceDateMs = utcTime(2026, Calendar.FEBRUARY, 25, 10, 0),
                currencyCode = InvoiceCurrencyCode.TRY.wireValue,
                lineItems = listOf(
                    InvoiceLineItem(
                        name = "مواصلات قديمة",
                        price = 10.0,
                        category = InvoiceCategory.TRANSPORT.wireValue,
                        quantity = 1,
                        unitPrice = 10.0,
                        unitPriceMinor = 1_000L,
                        lineTotalMinor = 1_000L,
                        slot = 0,
                    )
                ),
            ),
        )

        val projectedAll = DashboardProjection.project(
            invoices = invoices,
            incomes = incomes,
            period = CyclePeriod.MONTHLY,
            query = "",
            sortOrder = InvoiceSortOrder.NEWEST,
            nowMs = now,
            timeZone = tz,
        )
        // Cycle spending = 40 + 80 = 120 TRY (pre-cycle 10 TRY excluded); remaining = 200 - 120 = 80 TRY
        assertEquals(20_000L, projectedAll.cycleIncomeMinor)
        assertEquals(12_000L, projectedAll.cycleExpensesMinor)
        assertEquals(8_000L, projectedAll.remainingBalanceMinor)
        assertEquals(3, projectedAll.allInvoices.size)

        // Full-history search finds older 80 TRY "قهوة" invoice even if it would be offpage on Home
        val searched = DashboardProjection.project(
            invoices = invoices,
            incomes = incomes,
            period = CyclePeriod.MONTHLY,
            query = "قهوة",
            sortOrder = InvoiceSortOrder.NEWEST,
            nowMs = now,
            timeZone = tz,
        )
        assertEquals(listOf("inv_older_80_coffee"), searched.filteredInvoices.map { it.id })
        // Search query must NOT corrupt cycle balance or spending totals
        assertEquals(12_000L, searched.cycleExpensesMinor)
        assertEquals(8_000L, searched.remainingBalanceMinor)
    }

    @Test
    fun distinctCustomCurrencyLabels_remainSeparateAndNeverMixIntoTryBalance() {
        val tz = TimeZone.getTimeZone("UTC")
        val cycleStart = utcTime(2026, Calendar.MARCH, 1, 8, 0)
        val now = utcTime(2026, Calendar.MARCH, 10, 12, 0)

        val incomes = listOf(
            IncomeRecord(
                id = "inc_try",
                amount = 1000.0,
                periodType = CyclePeriod.MONTHLY.wireValue,
                cycleLabel = "مارس",
                recordedAtMs = cycleStart,
            )
        )
        val invoices = listOf(
            Invoice(
                id = "inv_try",
                title = "خبز",
                amount = 100.0,
                amountMinor = 10_000L,
                storageFormat = InvoiceStorageFormat.V2_SUBCOLLECTION,
                revision = 1,
                categories = listOf(InvoiceCategory.GROCERIES.wireValue),
                invoiceDateMs = utcTime(2026, Calendar.MARCH, 4, 10, 0),
                currencyCode = InvoiceCurrencyCode.TRY.wireValue,
                lineItems = listOf(
                    InvoiceLineItem("خبز", 100.0, InvoiceCategory.GROCERIES.wireValue, 1, 100.0, slot = 0, unitPriceMinor = 10_000L, lineTotalMinor = 10_000L)
                ),
            ),
            Invoice(
                id = "inv_sar",
                title = "هدية",
                amount = 250.0,
                amountMinor = 25_000L,
                storageFormat = InvoiceStorageFormat.V2_SUBCOLLECTION,
                revision = 1,
                categories = listOf(InvoiceCategory.OTHER.wireValue),
                invoiceDateMs = utcTime(2026, Calendar.MARCH, 5, 10, 0),
                currencyCode = InvoiceCurrencyCode.CUSTOM.wireValue,
                customCurrencyLabel = "SAR",
                lineItems = listOf(
                    InvoiceLineItem("هدية", 250.0, InvoiceCategory.OTHER.wireValue, 1, 250.0, slot = 0, unitPriceMinor = 25_000L, lineTotalMinor = 25_000L)
                ),
            ),
            Invoice(
                id = "inv_jod",
                title = "عشاء",
                amount = 50.0,
                amountMinor = 5_000L,
                storageFormat = InvoiceStorageFormat.V2_SUBCOLLECTION,
                revision = 1,
                categories = listOf(InvoiceCategory.GROCERIES.wireValue),
                invoiceDateMs = utcTime(2026, Calendar.MARCH, 6, 10, 0),
                currencyCode = InvoiceCurrencyCode.CUSTOM.wireValue,
                customCurrencyLabel = "د.أ",
                lineItems = listOf(
                    InvoiceLineItem("عشاء", 50.0, InvoiceCategory.GROCERIES.wireValue, 1, 50.0, slot = 0, unitPriceMinor = 5_000L, lineTotalMinor = 5_000L)
                ),
            ),
        )

        val result = DashboardProjection.project(
            invoices = invoices,
            incomes = incomes,
            period = CyclePeriod.MONTHLY,
            query = "",
            sortOrder = InvoiceSortOrder.NEWEST,
            nowMs = now,
            timeZone = tz,
        )

        assertEquals(10_000L, result.cycleExpensesMinor)
        assertEquals(90_000L, result.remainingBalanceMinor)
        assertEquals(2, result.otherCurrencyTotals.size)
        assertEquals(25_000L, result.otherCurrencyTotals.first { it.symbol == "SAR" }.amountMinor)
        assertEquals(5_000L, result.otherCurrencyTotals.first { it.symbol == "د.أ" }.amountMinor)
        assertEquals(2, result.analytics.excludedForeignCurrencies.size)
    }

    @Test(expected = InvoiceArithmeticOverflowException::class)
    fun checkedCumulativeTotals_surfaceOverflowInsteadOfWrappingOrReturningZero() {
        val tz = TimeZone.getTimeZone("UTC")
        val cycleStart = utcTime(2026, Calendar.MARCH, 1, 8, 0)
        val now = utcTime(2026, Calendar.MARCH, 10, 12, 0)
        val incomes = listOf(
            IncomeRecord(
                id = "inc_1",
                amount = 100.0,
                periodType = CyclePeriod.MONTHLY.wireValue,
                cycleLabel = "مارس",
                recordedAtMs = cycleStart,
            )
        )
        val hugeInvoices = listOf(
            Invoice(
                id = "inv_huge_1",
                title = "ضخم 1",
                amount = 1.0,
                amountMinor = Long.MAX_VALUE,
                storageFormat = InvoiceStorageFormat.V2_SUBCOLLECTION,
                revision = 1,
                categories = listOf(InvoiceCategory.OTHER.wireValue),
                invoiceDateMs = utcTime(2026, Calendar.MARCH, 2, 10, 0),
                currencyCode = InvoiceCurrencyCode.TRY.wireValue,
                lineItems = listOf(
                    InvoiceLineItem("ضخم 1", 1.0, InvoiceCategory.OTHER.wireValue, 1, 1.0, slot = 0, unitPriceMinor = Long.MAX_VALUE, lineTotalMinor = Long.MAX_VALUE)
                ),
            ),
            Invoice(
                id = "inv_huge_2",
                title = "ضخم 2",
                amount = 1.0,
                amountMinor = 1L,
                storageFormat = InvoiceStorageFormat.V2_SUBCOLLECTION,
                revision = 1,
                categories = listOf(InvoiceCategory.OTHER.wireValue),
                invoiceDateMs = utcTime(2026, Calendar.MARCH, 3, 10, 0),
                currencyCode = InvoiceCurrencyCode.TRY.wireValue,
                lineItems = listOf(
                    InvoiceLineItem("ضخم 2", 1.0, InvoiceCategory.OTHER.wireValue, 1, 1.0, slot = 0, unitPriceMinor = 1L, lineTotalMinor = 1L)
                ),
            ),
        )

        DashboardProjection.project(
            invoices = hugeInvoices,
            incomes = incomes,
            period = CyclePeriod.MONTHLY,
            query = "",
            sortOrder = InvoiceSortOrder.NEWEST,
            nowMs = now,
            timeZone = tz,
        )
    }
}

