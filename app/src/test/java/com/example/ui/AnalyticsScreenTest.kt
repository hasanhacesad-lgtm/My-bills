package com.example.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToKey
import com.example.data.CyclePeriod
import com.example.data.DashboardProjection
import com.example.data.IncomeRecord
import com.example.data.Invoice
import com.example.data.InvoiceCategory
import com.example.data.InvoiceLineItem
import com.example.data.InvoiceSortOrder
import com.example.ui.screens.AnalyticsScreen
import com.example.ui.theme.FawateeriTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Calendar
import java.util.TimeZone

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w412dp-h915dp-xxhdpi")
class AnalyticsScreenTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun utcTime(year: Int, monthZeroBased: Int, day: Int, hour: Int = 12): Long {
        return Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            set(Calendar.YEAR, year)
            set(Calendar.MONTH, monthZeroBased)
            set(Calendar.DAY_OF_MONTH, day)
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    }

    @Test
    fun analyticsScreen_rendersDotMatrixTopProduct_trendSlide_periodSwitch_andNestedCategoryShares() {
        val tz = TimeZone.getTimeZone("UTC")
        val now = utcTime(2026, Calendar.MARCH, 20, 14)

        val incomes = listOf(
            IncomeRecord(
                id = "inc_feb",
                amount = 10_000.0,
                periodType = CyclePeriod.MONTHLY.wireValue,
                cycleLabel = "فبراير",
                recordedAtMs = utcTime(2026, Calendar.FEBRUARY, 1, 9),
            ),
            IncomeRecord(
                id = "inc_mar",
                amount = 12_000.0,
                periodType = CyclePeriod.MONTHLY.wireValue,
                cycleLabel = "مارس",
                recordedAtMs = utcTime(2026, Calendar.MARCH, 1, 9),
            ),
            IncomeRecord(
                id = "inc_wk",
                amount = 3_000.0,
                periodType = CyclePeriod.WEEKLY.wireValue,
                cycleLabel = "الأسبوع الحالي",
                recordedAtMs = utcTime(2026, Calendar.MARCH, 15, 9),
            ),
        )

        val invoices = listOf(
            // Prior monthly cycle comparable window (Feb 10): total 800, coffee 250
            Invoice(
                id = "inv_feb",
                title = "فبراير",
                amount = 800.0,
                categories = listOf(InvoiceCategory.GROCERIES.wireValue),
                invoiceDateMs = utcTime(2026, Calendar.FEBRUARY, 10, 10),
                lineItems = listOf(
                    InvoiceLineItem(name = "قهوة", price = 250.0, category = InvoiceCategory.GROCERIES.wireValue),
                    InvoiceLineItem(name = "خبز", price = 550.0, category = InvoiceCategory.GROCERIES.wireValue),
                ),
            ),
            // Current monthly (before weekly start): coffee 350, jacket 250 -> 600 TRY
            Invoice(
                id = "inv_mar_early",
                title = "تسوق مبكر",
                amount = 600.0,
                categories = listOf(InvoiceCategory.GROCERIES.wireValue, InvoiceCategory.CLOTHING_SHOES.wireValue),
                invoiceDateMs = utcTime(2026, Calendar.MARCH, 5, 10),
                lineItems = listOf(
                    InvoiceLineItem(name = "قهوة", price = 350.0, category = InvoiceCategory.GROCERIES.wireValue),
                    InvoiceLineItem(name = "سترة", price = 250.0, category = InvoiceCategory.CLOTHING_SHOES.wireValue),
                ),
            ),
            // Inside BOTH monthly and weekly cycle (Mar 18): bus 400 -> Monthly total = 1000 TRY, Weekly total = 400 TRY
            Invoice(
                id = "inv_mar_wk",
                title = "مواصلات",
                amount = 400.0,
                categories = listOf(InvoiceCategory.TRANSPORT.wireValue),
                invoiceDateMs = utcTime(2026, Calendar.MARCH, 18, 10),
                lineItems = listOf(
                    InvoiceLineItem(name = "مواصلات عامة", price = 400.0, category = InvoiceCategory.TRANSPORT.wireValue),
                ),
            ),
            // Non-TRY invoice -> excluded and disclosed
            Invoice(
                id = "inv_usd",
                title = "خدمة سحابية",
                amount = 20.0,
                categories = listOf(InvoiceCategory.SERVICES.wireValue),
                invoiceDateMs = utcTime(2026, Calendar.MARCH, 18, 11),
                currencyCode = "USD",
            ),
        )

        var selectedPeriod by mutableStateOf(CyclePeriod.MONTHLY)

        composeRule.setContent {
            val projected = DashboardProjection.project(
                invoices = invoices,
                incomes = incomes,
                period = selectedPeriod,
                query = "",
                sortOrder = InvoiceSortOrder.NEWEST,
                nowMs = now,
                timeZone = tz,
            )
            FawateeriTheme {
                AnalyticsScreen(
                    data = projected,
                    onPeriodSelected = { selectedPeriod = it },
                    onBackToInvoices = {},
                )
            }
        }

        // Slide 0: Monthly top product is "مواصلات عامة" (400 TRY = 40% of 1000)
        composeRule.onNodeWithTag("analytics_top_product_card").assertIsDisplayed()
        composeRule.onNodeWithTag("analytics_dot_matrix").assertIsDisplayed()
        composeRule.onNodeWithTag("analytics_top_product_name").assertTextContains("مواصلات عامة")

        // Switch carousel to Slide 1: Spending Trend (1,000 vs 800 -> +25%)
        composeRule.onNodeWithTag("analytics_carousel_dot_1").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("analytics_spending_trend_card").assertIsDisplayed()
        composeRule.onNodeWithTag("analytics_trend_delta_pill").assertTextContains("+25%")
        composeRule.onNodeWithTag("analytics_trend_chart").assertIsDisplayed()

        // Switch back to Slide 0 and verify nested category rows & foreign disclosure
        composeRule.onNodeWithTag("analytics_carousel_dot_0").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("analytics_screen").performScrollToKey("analytics_categories_list")
        composeRule.onNodeWithTag("analytics_category_TRANSPORT").assertIsDisplayed()
        composeRule.onNodeWithTag("analytics_category_GROCERIES").assertIsDisplayed()
        composeRule.onNodeWithTag("analytics_category_CLOTHING_SHOES").assertIsDisplayed()
        composeRule.onNodeWithText("سترة").assertIsDisplayed()

        composeRule.onNodeWithTag("analytics_screen").performScrollToKey("analytics_foreign_disclosure")
        composeRule.onNodeWithTag("analytics_excluded_currencies").assertIsDisplayed()

        // Switch to WEEKLY period -> only 400 TRY (مواصلات عامة 100%), no prior weekly cycle -> honest no comparison
        composeRule.onNodeWithTag("analytics_screen").performScrollToKey("analytics_header")
        composeRule.onNodeWithTag("analytics_period_weekly").performClick()
        composeRule.waitForIdle()
        assertEquals(CyclePeriod.WEEKLY, selectedPeriod)
        composeRule.onNodeWithTag("analytics_top_product_insight")
            .assertTextContains("لا توجد بيانات للمقارنة", substring = true)
    }

    @Test
    fun analyticsScreen_displaysHonestUnallocatedLegacyRowWhenMixedLegacyInvoiceExists() {
        val tz = TimeZone.getTimeZone("UTC")
        val now = utcTime(2026, Calendar.MARCH, 10, 12)
        val incomes = listOf(
            IncomeRecord(
                id = "inc_1",
                amount = 2000.0,
                periodType = CyclePeriod.MONTHLY.wireValue,
                cycleLabel = "مارس",
                recordedAtMs = utcTime(2026, Calendar.MARCH, 1, 9),
            )
        )
        val invoices = listOf(
            Invoice(
                id = "legacy_mixed",
                title = "مختلطة قديمة",
                amount = 500.0,
                categories = listOf(InvoiceCategory.GROCERIES.wireValue, InvoiceCategory.CLEANING.wireValue),
                lineItems = emptyList(),
                invoiceDateMs = utcTime(2026, Calendar.MARCH, 5, 10),
            )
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

        composeRule.setContent {
            FawateeriTheme {
                AnalyticsScreen(
                    data = projected,
                    onPeriodSelected = {},
                    onBackToInvoices = {},
                )
            }
        }

        composeRule.onNodeWithTag("analytics_screen").performScrollToKey("analytics_categories_list")
        composeRule.onNodeWithTag("analytics_unallocated_legacy_row").assertIsDisplayed()
        composeRule.onNodeWithText("غير موزّع (فواتير سابقة)").assertIsDisplayed()
    }

    @Test
    fun hAuditAnalyticsExactDecimalAndCycleWording() {
        val tz = TimeZone.getTimeZone("UTC")
        val now = utcTime(2026, Calendar.MARCH, 20, 14)
        val incomes = listOf(
            IncomeRecord(
                id = "inc_prev",
                amount = 1000.0,
                periodType = CyclePeriod.MONTHLY.wireValue,
                cycleLabel = "فبراير",
                recordedAtMs = utcTime(2026, Calendar.FEBRUARY, 1, 9),
            ),
            IncomeRecord(
                id = "inc_cur",
                amount = 1000.0,
                periodType = CyclePeriod.MONTHLY.wireValue,
                cycleLabel = "مارس",
                recordedAtMs = utcTime(2026, Calendar.MARCH, 1, 9),
            ),
        )
        val invoices = listOf(
            Invoice(
                id = "inv_prev",
                title = "قهوة",
                amount = 100.0,
                amountMinor = 10_000L,
                categories = listOf(InvoiceCategory.GROCERIES.wireValue),
                invoiceDateMs = utcTime(2026, Calendar.FEBRUARY, 5, 10),
                lineItems = listOf(
                    InvoiceLineItem("قهوة", 100.0, InvoiceCategory.GROCERIES.wireValue, 1, 100.0, 0, 10_000L, 10_000L)
                ),
            ),
            Invoice(
                id = "inv_cur",
                title = "قهوة",
                amount = 123.45,
                amountMinor = 12_345L,
                categories = listOf(InvoiceCategory.GROCERIES.wireValue),
                invoiceDateMs = utcTime(2026, Calendar.MARCH, 5, 10),
                lineItems = listOf(
                    InvoiceLineItem("قهوة", 123.45, InvoiceCategory.GROCERIES.wireValue, 1, 123.45, 0, 12_345L, 12_345L)
                ),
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

        composeRule.setContent {
            FawateeriTheme {
                AnalyticsScreen(
                    data = projected,
                    onPeriodSelected = {},
                    onBackToInvoices = {},
                )
            }
        }
        composeRule.waitForIdle()

        // A06: Exact fractional value 123.45 preserved (not rounded to 123)
        composeRule.onAllNodesWithText("123.45", substring = true).onFirst().assertIsDisplayed()
        // A09: Active cycle wording refers faithfully to current/previous cycle rather than fake calendar month
        composeRule.onNodeWithTag("analytics_top_product_insight")
            .assertTextContains("الدورة", substring = true)
    }
}
