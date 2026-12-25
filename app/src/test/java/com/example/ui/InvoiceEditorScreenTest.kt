package com.example.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import com.example.data.FawateeriFormatters
import com.example.data.Invoice
import com.example.data.InvoiceCategory
import com.example.data.InvoiceCurrencyCode
import com.example.data.InvoiceDraftLogic
import com.example.data.InvoiceLineItem
import com.example.data.ValidatedInvoiceSnapshot
import com.example.ui.screens.InvoiceEditorScreen
import com.example.ui.theme.FawateeriTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class InvoiceEditorScreenTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `three rows edited with quantity and clothing category save directly without duplicate form`() {
        var savedSnapshot: ValidatedInvoiceSnapshot? = null
        var savedId: String? = "unset"

        composeRule.setContent {
            FawateeriTheme {
                InvoiceEditorScreen(
                    editingInvoice = null,
                    isSaving = false,
                    onBack = {},
                    onSave = { id, snapshot ->
                        // Also pass through repository persistence validator
                        InvoiceDraftLogic.validateSnapshotForPersistence(
                            title = snapshot.title,
                            amount = snapshot.amount,
                            categories = snapshot.categories,
                            lineItems = snapshot.lineItems,
                            currencyCode = snapshot.currencyCode,
                            customCurrencyLabel = snapshot.customCurrencyLabel,
                            invoiceDateMs = snapshot.invoiceDateMs,
                        )
                        savedId = id
                        savedSnapshot = snapshot
                    },
                    onDelete = {},
                )
            }
        }
        composeRule.waitForIdle()

        // No duplicate legacy manual title/amount/line-items toggle fields
        composeRule.onNodeWithTag("invoice_title_input").assertDoesNotExist()
        composeRule.onNodeWithTag("invoice_amount_input").assertDoesNotExist()
        composeRule.onNodeWithTag("toggle_line_items_button").assertDoesNotExist()

        // Row 0: Groceries, qty 2 x 15.50 = 31.00
        composeRule.onNodeWithTag("row_name_0").performTextInput("خبز")
        composeRule.onNodeWithTag("row_qty_0").performTextClearance()
        composeRule.onNodeWithTag("row_qty_0").performTextInput("٢")
        composeRule.onNodeWithTag("row_price_0").performTextInput("١٥٫٥٠")
        composeRule.onNodeWithTag("row_category_0").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("category_option_0_GROCERIES").performClick()
        composeRule.waitForIdle()

        // Add Row 1: Clothing & Shoes, qty 1 x 250 = 250.00
        composeRule.onNodeWithTag("add_product_row_button").performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("row_name_1").performScrollTo().performTextInput("حذاء رياضي")
        composeRule.onNodeWithTag("row_price_1").performScrollTo().performTextInput("250")
        composeRule.onNodeWithTag("row_category_1").performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("category_option_1_CLOTHING_SHOES").performClick()
        composeRule.waitForIdle()

        // Add Row 2: Cleaning, qty 3 x 10.25 = 30.75 (Persian digits)
        composeRule.onNodeWithTag("add_product_row_button").performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("row_name_2").performScrollTo().performTextInput("صابون")
        composeRule.onNodeWithTag("row_qty_2").performScrollTo().performTextClearance()
        composeRule.onNodeWithTag("row_qty_2").performTextInput("۳")
        composeRule.onNodeWithTag("row_price_2").performScrollTo().performTextInput("۱۰.۲۵")
        composeRule.onNodeWithTag("row_category_2").performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("category_option_2_CLEANING").performClick()
        composeRule.waitForIdle()

        // Total should be 31.00 + 250.00 + 30.75 = 311.75
        composeRule.onNodeWithTag("editor_total_amount").performScrollTo()
        composeRule.onNodeWithText("311.75").assertIsDisplayed()

        // Toggle "المزيد" -> reveals inline analysis ONLY; "إخفاء" hides it again
        composeRule.onNodeWithTag("editor_inline_analysis").assertDoesNotExist()
        composeRule.onNodeWithTag("toggle_analysis_button").performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("editor_inline_analysis").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("toggle_analysis_button").performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("editor_inline_analysis").assertDoesNotExist()

        // Direct Save includes all 3 rows without any separate row-commit action
        composeRule.onNodeWithTag("save_invoice_button").performClick()
        composeRule.waitForIdle()

        assertNull(savedId)
        assertNotNull(savedSnapshot)
        val snap = savedSnapshot!!
        assertEquals(3, snap.lineItems.size)
        assertEquals(31175L, snap.amountMinor)
        assertEquals(311.75, snap.amount, 0.0001)
        assertTrue(snap.categories.contains(InvoiceCategory.CLOTHING_SHOES))
        assertEquals(InvoiceCurrencyCode.TRY, snap.currencyCode)
    }

    @Test
    fun `incomplete second row blocks save and removing last row updates total`() {
        var saveCount = 0

        composeRule.setContent {
            FawateeriTheme {
                InvoiceEditorScreen(
                    editingInvoice = null,
                    isSaving = false,
                    onBack = {},
                    onSave = { _, _ -> saveCount++ },
                    onDelete = {},
                )
            }
        }
        composeRule.waitForIdle()

        // Row 0 valid: 50.00
        composeRule.onNodeWithTag("row_name_0").performTextInput("قهوة")
        composeRule.onNodeWithTag("row_price_0").performTextInput("50")
        composeRule.onNodeWithTag("row_category_0").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("category_option_0_GROCERIES").performClick()
        composeRule.waitForIdle()

        // Row 1 incomplete: typed name and price 25, missing category
        composeRule.onNodeWithTag("add_product_row_button").performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("row_name_1").performScrollTo().performTextInput("شاي")
        composeRule.onNodeWithTag("row_price_1").performScrollTo().performTextInput("25")
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("editor_total_amount").performScrollTo()
        composeRule.onNodeWithText("75.00").assertIsDisplayed()

        // Attempt save -> blocked, callback not invoked, values preserved
        composeRule.onNodeWithTag("save_invoice_button").performClick()
        composeRule.waitForIdle()
        assertEquals(0, saveCount)
        composeRule.onNodeWithTag("editor_validation_error").assertIsDisplayed()
        composeRule.onNodeWithTag("row_name_1").performScrollTo().assertTextContains("شاي")

        // Remove second row -> total drops back to 50.00 and Save now succeeds
        composeRule.onNodeWithTag("row_remove_1").performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("editor_total_amount").performScrollTo()
        composeRule.onNodeWithText("50.00").assertIsDisplayed()

        composeRule.onNodeWithTag("save_invoice_button").performClick()
        composeRule.waitForIdle()
        assertEquals(1, saveCount)
    }

    @Test
    fun `thirty row limit blocks 31st row clearly`() {
        val thirtyItems = (1..30).map { idx ->
            InvoiceLineItem("بند $idx", 10.0, InvoiceCategory.GROCERIES.wireValue, quantity = 1, unitPrice = 10.0)
        }
        val existing30 = Invoice(
            id = "inv_30",
            title = "ثلاثون منتجاً",
            amount = 300.0,
            categories = listOf(InvoiceCategory.GROCERIES.wireValue),
            invoiceDateMs = 1_735_000_000_000L,
            lineItems = thirtyItems,
        )

        composeRule.setContent {
            FawateeriTheme {
                InvoiceEditorScreen(
                    editingInvoice = existing30,
                    isSaving = false,
                    onBack = {},
                    onSave = { _, _ -> },
                    onDelete = {},
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("add_product_row_button").performScrollTo().performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("editor_validation_error").assertIsDisplayed()
        composeRule.onNodeWithTag("product_row_30").assertDoesNotExist()
    }

    @Test
    fun `currency switcher custom cancel preserves previous and reopened invoice retains date and receipt`() {
        var savedSnapshot: ValidatedInvoiceSnapshot? = null
        val fixedDateMs = 1_735_128_000_000L
        val existing = Invoice(
            id = "inv_edit",
            title = "معطف",
            amount = 120.0,
            categories = listOf(InvoiceCategory.CLOTHING_SHOES.wireValue),
            hasReceiptPhoto = true,
            receiptPhotoUri = "content://media/picker/99",
            invoiceDateMs = fixedDateMs,
            currencyCode = InvoiceCurrencyCode.EUR.wireValue,
            lineItems = listOf(
                InvoiceLineItem("معطف", 120.0, InvoiceCategory.CLOTHING_SHOES.wireValue, quantity = 1, unitPrice = 120.0)
            ),
        )

        composeRule.setContent {
            FawateeriTheme {
                InvoiceEditorScreen(
                    editingInvoice = existing,
                    isSaving = false,
                    onBack = {},
                    onSave = { _, snap -> savedSnapshot = snap },
                    onDelete = {},
                )
            }
        }
        composeRule.waitForIdle()

        // Purchase date matches original saved invoice date
        composeRule.onNodeWithTag("editor_purchase_date")
            .performScrollTo()
            .assertTextContains(FawateeriFormatters.formatArabicFullDate(fixedDateMs))

        // Open currency switcher -> EUR is active so USD is available, EUR is NOT duplicated in menu
        composeRule.onNodeWithTag("currency_toggle_button").performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("currency_option_EUR").assertDoesNotExist()
        composeRule.onNodeWithTag("currency_option_USD").performClick()
        composeRule.waitForIdle()

        // Open custom currency input and cancel -> USD remains selected
        composeRule.onNodeWithTag("currency_toggle_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("currency_option_CUSTOM").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("custom_currency_input").performTextInput("SAR")
        composeRule.onNodeWithTag("custom_currency_cancel").performClick()
        composeRule.waitForIdle()

        // Save -> retains USD, original fixedDateMs, and receipt photo metadata
        composeRule.onNodeWithTag("save_invoice_button").performClick()
        composeRule.waitForIdle()

        val saved = requireNotNull(savedSnapshot)
        assertEquals(InvoiceCurrencyCode.USD, saved.currencyCode)
        assertNull(saved.customCurrencyLabel)
        assertEquals(fixedDateMs, saved.invoiceDateMs)
        assertTrue(saved.hasReceiptPhoto)
        assertEquals("content://media/picker/99", saved.receiptPhotoUri)
    }
}
