package com.example.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTextInput
import com.example.data.CyclePeriod
import com.example.data.DashboardProjection
import com.example.data.IncomeDeleteTarget
import com.example.data.IncomeRecord
import com.example.data.Invoice
import com.example.data.InvoiceCategory
import com.example.data.InvoiceSortOrder
import com.example.ui.components.FloatingCapsuleBottomBar
import com.example.ui.components.MainTab
import com.example.ui.screens.HomeScreen
import com.example.ui.screens.IncomeEntryScreen
import com.example.ui.theme.FawateeriTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Calendar
import java.util.TimeZone

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w412dp-h915dp-xxhdpi")
class FawateeriHomeScreenTest {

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
    fun emptyAccount_showsExplicitNoActiveCycleAndHonestEmptyInvoicesState() {
        val now = utcTime(2026, Calendar.MARCH, 15, 14)
        val emptyData = DashboardProjection.project(
            invoices = emptyList(),
            incomes = emptyList(),
            period = CyclePeriod.MONTHLY,
            query = "",
            sortOrder = InvoiceSortOrder.NEWEST,
            nowMs = now,
            timeZone = TimeZone.getTimeZone("UTC"),
        )

        composeRule.setContent {
            FawateeriTheme {
                HomeScreen(
                    data = emptyData,
                    userEmail = "owner@example.com",
                    onSearchQueryChanged = {},
                    onPeriodSelected = {},
                    onSortOrderChanged = {},
                    onInvoiceClick = {},
                    onAddIncomeClick = {},
                    onSignOutClick = {},
                )
            }
        }

        composeRule.onNodeWithTag("cycle_status_label").assertTextContains("لم تبدأ دورة نشطة بعد")
        composeRule.onNodeWithTag("hero_remaining_balance").assertTextContains("—")
        composeRule.onNodeWithTag("home_invoice_list").performScrollToKey("empty_state")
        composeRule.onNodeWithTag("home_empty_state").assertIsDisplayed()
        composeRule.onNodeWithText("لا توجد فواتير بعد").assertIsDisplayed()
    }

    @Test
    fun homeScreen_supportsPeriodToggleCarouselHistorySearchSortAndAddInvoiceFab() {
        val tz = TimeZone.getTimeZone("UTC")
        val now = utcTime(2026, Calendar.MARCH, 15, 14)
        val incomes = listOf(
            IncomeRecord(
                id = "inc_1",
                amount = 10_000.0,
                periodType = CyclePeriod.MONTHLY.wireValue,
                cycleLabel = "فبراير",
                cycleStartLabel = "1 فبراير",
                recordedAtMs = utcTime(2026, Calendar.FEBRUARY, 1, 9),
            ),
            IncomeRecord(
                id = "inc_2",
                amount = 12_000.0,
                periodType = CyclePeriod.MONTHLY.wireValue,
                cycleLabel = "مارس",
                cycleStartLabel = "1 مارس",
                recordedAtMs = utcTime(2026, Calendar.MARCH, 1, 9),
            ),
        )
        val invoices = listOf(
            Invoice(
                id = "inv_1",
                title = "ماركت الشام",
                amount = 13_500.0, // Exceeds 12,000 income -> negative remaining (-1,500)
                categories = listOf(
                    InvoiceCategory.GROCERIES.wireValue,
                    InvoiceCategory.CLOTHING_SHOES.wireValue,
                ),
                hasReceiptPhoto = true,
                invoiceDateMs = utcTime(2026, Calendar.MARCH, 15, 10),
                currencyCode = "TRY",
            ),
            Invoice(
                id = "inv_2",
                title = "متجر إلكتروني",
                amount = 45.0,
                categories = listOf(InvoiceCategory.SERVICES.wireValue),
                invoiceDateMs = utcTime(2026, Calendar.MARCH, 14, 10),
                currencyCode = "USD",
            ),
        )

        var selectedPeriod by mutableStateOf(CyclePeriod.MONTHLY)
        var searchQuery by mutableStateOf("")
        var sortOrder by mutableStateOf(InvoiceSortOrder.NEWEST)
        var addInvoiceClicked = false
        var addIncomeClicked = false

        composeRule.setContent {
            val projected = DashboardProjection.project(
                invoices = invoices,
                incomes = incomes,
                period = selectedPeriod,
                query = searchQuery,
                sortOrder = sortOrder,
                nowMs = now,
                timeZone = tz,
            )
            FawateeriTheme {
                Box(modifier = Modifier.fillMaxSize()) {
                    HomeScreen(
                        data = projected,
                        userEmail = "owner@example.com",
                        onSearchQueryChanged = { searchQuery = it },
                        onPeriodSelected = { selectedPeriod = it },
                        onSortOrderChanged = { sortOrder = it },
                        onInvoiceClick = {},
                        onAddIncomeClick = { addIncomeClicked = true },
                        onSignOutClick = {},
                    )
                    FloatingCapsuleBottomBar(
                        selectedTab = MainTab.INVOICES,
                        onSelectTab = {},
                        onAddInvoiceClick = { addInvoiceClicked = true },
                        modifier = Modifier.align(Alignment.BottomCenter),
                    )
                }
            }
        }

        // Negative remaining displayed without clamping to 0, non-TRY disclosed separately
        composeRule.onNodeWithTag("hero_remaining_balance").assertIsDisplayed()
        composeRule.onNodeWithText("-1,500", substring = true).assertIsDisplayed()
        composeRule.onNodeWithTag("other_currencies_disclosure").assertIsDisplayed()

        // Switch carousel slide to Income History via dot 1
        composeRule.onNodeWithTag("carousel_dot_1").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("income_history_card").assertIsDisplayed()
        composeRule.onNodeWithTag("income_history_delta_pill").assertTextContains("+20%")

        // Return to Balance slide and test Weekly/Monthly toggle + Add Income CTA
        composeRule.onNodeWithTag("carousel_dot_0").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("balance_period_weekly").performClick()
        assertEquals(CyclePeriod.WEEKLY, selectedPeriod)
        composeRule.onNodeWithTag("add_new_income_button").performClick()
        assertTrue(addIncomeClicked)

        // Search filters invoices
        composeRule.onNodeWithTag("search_toggle_button").performClick()
        composeRule.onNodeWithTag("home_search_input").performTextInput("ماركت")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("home_invoice_list").performScrollToKey("inv_1")
        composeRule.onNodeWithTag("invoice_card_inv_1").assertIsDisplayed()

        // Sort menu updates sortOrder
        composeRule.onNodeWithTag("home_invoice_list").performScrollToKey("recent_header")
        composeRule.onNodeWithTag("sort_invoices_button").performClick()
        composeRule.onNodeWithTag("sort_option_highest").performClick()
        assertEquals(InvoiceSortOrder.HIGHEST_AMOUNT, sortOrder)

        // Floating capsule + FAB launches native editor callback
        composeRule.onNodeWithTag("nav_add_invoice_fab").performClick()
        assertTrue(addInvoiceClicked)
    }

    @Test
    fun incomeEntryScreen_livePreviewUpdatesAndSavesValidatedCycle() {
        var savedAmount: Double? = null
        var savedPeriod: CyclePeriod? = null
        var savedLabel: String? = null

        composeRule.setContent {
            FawateeriTheme {
                IncomeEntryScreen(
                    initialPeriod = CyclePeriod.MONTHLY,
                    todayExpensesMinor = 15_000L,
                    weekExpensesMinor = 45_000L,
                    monthExpensesMinor = 120_000L,
                    recentIncomes = emptyList(),
                    isSaving = false,
                    onBack = {},
                    onSaveIncome = { amount, periodType, cycleLabel, _, _ ->
                        savedAmount = amount
                        savedPeriod = periodType
                        savedLabel = cycleLabel
                    },
                    onDeleteIncome = {},
                )
            }
        }

        // Enter Arabic-Indic digits for 15000 and switch to Weekly
        composeRule.onNodeWithTag("income_amount_input").performScrollTo().performTextInput("١٥٠٠٠")
        composeRule.onNodeWithTag("income_entry_period_weekly").performScrollTo().performClick()
        composeRule.waitForIdle()

        // Live preview card reflects 15,000 in both hero balance and income row
        composeRule.onNodeWithTag("income_preview_card").performScrollTo()
        composeRule.onNodeWithTag("income_preview_amount").assertIsDisplayed()
        composeRule.onAllNodesWithText("15,000", substring = true).assertCountEquals(2)

        // Confirm and start cycle
        composeRule.onNodeWithTag("save_income_button").performScrollTo().performClick()
        assertEquals(15_000.0, savedAmount ?: -1.0, 0.0001)
        assertEquals(CyclePeriod.WEEKLY, savedPeriod)
        assertTrue(!savedLabel.isNullOrBlank())
    }

    @Test
    fun hAuditIncomeDeleteDialogAndExactDecimalHomeCards() {
        val tz = TimeZone.getTimeZone("UTC")
        val now = utcTime(2026, Calendar.MARCH, 15, 14)
        val income = IncomeRecord(
            id = "inc_exact",
            amount = 100.00,
            periodType = CyclePeriod.MONTHLY.wireValue,
            cycleLabel = "مارس",
            cycleStartLabel = "1 مارس",
            recordedAtMs = utcTime(2026, Calendar.MARCH, 1, 9),
        )
        // Spending 100.40 against 100.00 income -> exact negative balance -0.40 with ALL 6 categories!
        val invoice = Invoice(
            id = "inv_six_cats",
            title = "فاتورة شاملة طويلة جداً للتحقق من العرض الضيق",
            amount = 100.40,
            amountMinor = 10_040L,
            categories = InvoiceCategory.entries.map { it.wireValue },
            hasReceiptPhoto = true,
            invoiceDateMs = utcTime(2026, Calendar.MARCH, 15, 10),
            currencyCode = "TRY",
        )
        val projected = DashboardProjection.project(
            invoices = listOf(invoice),
            incomes = listOf(income),
            period = CyclePeriod.MONTHLY,
            query = "",
            sortOrder = InvoiceSortOrder.NEWEST,
            nowMs = now,
            timeZone = tz,
        )

        var showIncomeEntry by mutableStateOf(false)
        var confirmedTarget: IncomeDeleteTarget? = null

        composeRule.setContent {
            FawateeriTheme {
                if (!showIncomeEntry) {
                    HomeScreen(
                        data = projected,
                        userEmail = "owner@example.com",
                        onSearchQueryChanged = {},
                        onPeriodSelected = {},
                        onSortOrderChanged = {},
                        onInvoiceClick = {},
                        onAddIncomeClick = {},
                        onSignOutClick = {},
                    )
                } else {
                    IncomeEntryScreen(
                        initialPeriod = CyclePeriod.MONTHLY,
                        todayExpensesMinor = 10_040L,
                        weekExpensesMinor = 10_040L,
                        monthExpensesMinor = 10_040L,
                        recentIncomes = listOf(income),
                        isSaving = false,
                        onBack = {},
                        onSaveIncome = { _, _, _, _, _ -> },
                        onDeleteIncome = {},
                        onDeleteIncomeTarget = { confirmedTarget = it },
                    )
                }
            }
        }
        composeRule.waitForIdle()

        // A06: Exact signed fractional balance -0.40 and invoice amount 100.40 displayed without rounding
        composeRule.onNodeWithTag("hero_remaining_balance").assertIsDisplayed()
        composeRule.onNodeWithText("-0.40", substring = true).assertIsDisplayed()
        composeRule.onNodeWithTag("home_invoice_list").performScrollToKey("inv_six_cats")
        composeRule.onNodeWithTag("invoice_card_inv_six_cats").assertIsDisplayed()
        composeRule.onAllNodesWithText("100.40", substring = true).onFirst().assertIsDisplayed()

        // A05: Arabic delete confirmation dialog on IncomeEntryScreen: Cancel -> no delete, Confirm -> exact target
        composeRule.runOnIdle { showIncomeEntry = true }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("delete_income_inc_exact").performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("income_delete_confirm_dialog").assertIsDisplayed()
        composeRule.onNodeWithTag("income_cancel_delete_button").performClick()
        composeRule.waitForIdle()
        assertEquals(null, confirmedTarget)

        composeRule.onNodeWithTag("delete_income_inc_exact").performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("income_confirm_delete_button").performClick()
        composeRule.waitForIdle()
        assertEquals("inc_exact", confirmedTarget?.incomeId)
        assertEquals(10_000L, confirmedTarget?.amountMinor)
    }
}
