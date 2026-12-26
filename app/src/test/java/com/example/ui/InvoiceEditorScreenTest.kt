package com.example.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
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
import com.example.data.InvoiceStorageFormat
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

    @Test
    fun `legacy mixed invoice shows reconciliation banner blocks save until confirmed then saves`() {
        var savedId: String? = null
        var savedSnapshot: ValidatedInvoiceSnapshot? = null
        val legacyMixed = Invoice(
            id = "legacy_mixed_1",
            title = "مشتريات قديمة",
            amount = 200.0,
            categories = listOf(InvoiceCategory.GROCERIES.wireValue, InvoiceCategory.CLEANING.wireValue),
            invoiceDateMs = 1_735_000_000_000L,
            lineItems = emptyList(),
            storageFormat = InvoiceStorageFormat.LEGACY_V1,
        )

        composeRule.setContent {
            FawateeriTheme {
                InvoiceEditorScreen(
                    editingInvoice = legacyMixed,
                    isSaving = false,
                    onBack = {},
                    onSave = { id, snap ->
                        savedId = id
                        savedSnapshot = snap
                    },
                    onDelete = {},
                    capturedEditBase = legacyMixed.toEditBase(),
                    editorSessionKey = "edit:legacy_mixed_1:1",
                )
            }
        }
        composeRule.waitForIdle()

        // Reconciliation banner visible; enter valid row values first
        composeRule.onNodeWithTag("legacy_reconciliation_banner").assertIsDisplayed()
        composeRule.onNodeWithTag("row_name_0").performScrollTo().performTextClearance()
        composeRule.onNodeWithTag("row_name_0").performTextInput("مواد غذائية")
        composeRule.onNodeWithTag("row_price_0").performScrollTo().performTextInput("200")
        composeRule.onNodeWithTag("row_category_0").performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("category_option_0_GROCERIES").performClick()
        composeRule.waitForIdle()

        // Saving BEFORE clicking reconciliation confirm must be blocked
        composeRule.onNodeWithTag("save_invoice_button").performClick()
        composeRule.waitForIdle()
        assertNull(savedSnapshot)
        composeRule.onNodeWithTag("editor_validation_error").assertIsDisplayed()

        // Confirm legacy reconciliation -> banner disappears and Save succeeds with original legacy ID
        composeRule.onNodeWithTag("legacy_reconcile_confirm_button").performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("save_invoice_button").performClick()
        composeRule.waitForIdle()

        assertEquals("legacy_mixed_1", savedId)
        assertNotNull(savedSnapshot)
        assertEquals(20_000L, savedSnapshot!!.amountMinor)
    }

    @Test
    fun `dirty draft survives background update and save failure and disappeared id never becomes create`() {
        val originalInvoice = Invoice(
            id = "inv_v2_latched",
            title = "خبز",
            amount = 20.0,
            amountMinor = 2_000L,
            storageFormat = InvoiceStorageFormat.V2_SUBCOLLECTION,
            schemaVersion = 2,
            revision = 2,
            categories = listOf(InvoiceCategory.GROCERIES.wireValue),
            invoiceDateMs = 1_735_000_000_000L,
            currencyCode = InvoiceCurrencyCode.TRY.wireValue,
            lineItems = listOf(
                InvoiceLineItem("خبز", 20.0, InvoiceCategory.GROCERIES.wireValue, 1, 20.0, slot = 0, unitPriceMinor = 2_000L, lineTotalMinor = 2_000L)
            ),
        )
        var currentInvoiceState by mutableStateOf<Invoice?>(originalInvoice)
        var isSavingState by mutableStateOf(false)
        var savedId: String? = "unset"
        var savedSnapshot: ValidatedInvoiceSnapshot? = null

        composeRule.setContent {
            FawateeriTheme {
                InvoiceEditorScreen(
                    editingInvoice = currentInvoiceState,
                    isSaving = isSavingState,
                    onBack = {},
                    onSave = { id, snap ->
                        savedId = id
                        savedSnapshot = snap
                    },
                    onDelete = {},
                    capturedEditBase = originalInvoice.toEditBase(),
                    editorSessionKey = "edit:inv_v2_latched:1",
                )
            }
        }
        composeRule.waitForIdle()

        // Make draft dirty
        composeRule.onNodeWithTag("row_name_0").performTextClearance()
        composeRule.onNodeWithTag("row_name_0").performTextInput("قهوة محمصة")
        composeRule.onNodeWithTag("row_price_0").performTextClearance()
        composeRule.onNodeWithTag("row_price_0").performTextInput("45.50")
        composeRule.waitForIdle()

        // 1. Background stream update arrives with a newer revision and different content
        composeRule.runOnIdle {
            currentInvoiceState = originalInvoice.copy(
                title = "تحديث خلفي",
                revision = 3,
                amount = 99.0,
                amountMinor = 9_900L,
                lineItems = listOf(
                    InvoiceLineItem("تحديث خلفي", 99.0, InvoiceCategory.GROCERIES.wireValue, 1, 99.0, slot = 0, unitPriceMinor = 9_900L, lineTotalMinor = 9_900L)
                ),
            )
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("row_name_0").assertTextContains("قهوة محمصة")

        // 2. Save attempt starts and fails (isSaving toggles true -> false)
        composeRule.runOnIdle { isSavingState = true }
        composeRule.waitForIdle()
        composeRule.runOnIdle { isSavingState = false }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("row_name_0").assertTextContains("قهوة محمصة")

        // 3. Invoice disappears remotely (editingInvoice becomes null while editor stays open)
        composeRule.runOnIdle { currentInvoiceState = null }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("row_name_0").assertTextContains("قهوة محمصة")

        // Clicking Save MUST pass the original latched invoice ID (NEVER null / NEVER a new Create)
        composeRule.onNodeWithTag("save_invoice_button").performClick()
        composeRule.waitForIdle()
        assertEquals("inv_v2_latched", savedId)
        assertNotNull(savedSnapshot)
        assertEquals(4_550L, savedSnapshot!!.amountMinor)
    }

    @Test
    fun `in flight save blocks duplicate taps allows back and failed save preserves dirty input`() {
        var isSavingState by mutableStateOf(false)
        var saveCount = 0
        var backCount = 0

        composeRule.setContent {
            FawateeriTheme {
                InvoiceEditorScreen(
                    editingInvoice = null,
                    isSaving = isSavingState,
                    onBack = { backCount++ },
                    onSave = { _, _ ->
                        saveCount++
                        isSavingState = true
                    },
                    onDelete = {},
                    editorSessionKey = "new_h1_test",
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("row_name_0").performTextInput("عصير طازج")
        composeRule.onNodeWithTag("row_qty_0").performTextClearance()
        composeRule.onNodeWithTag("row_qty_0").performTextInput("2")
        composeRule.onNodeWithTag("row_price_0").performTextInput("18.50")
        composeRule.onNodeWithTag("row_category_0").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("category_option_0_GROCERIES").performClick()
        composeRule.waitForIdle()

        // First tap triggers save and sets isSaving=true; second tap while saving must NOT invoke onSave again
        composeRule.onNodeWithTag("save_invoice_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("save_invoice_button").performClick()
        composeRule.waitForIdle()
        assertEquals("In-flight save must block duplicate taps", 1, saveCount)

        // Back button remains responsive while saving
        composeRule.onNodeWithTag("editor_back_button").performClick()
        composeRule.waitForIdle()
        assertEquals(1, backCount)

        // Save fails/conflicts (isSaving returns false): all dirty row fields remain intact for retry
        composeRule.runOnIdle { isSavingState = false }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("row_name_0").assertTextContains("عصير طازج")
        composeRule.onNodeWithTag("row_qty_0").assertTextContains("2")
        composeRule.onNodeWithTag("row_price_0").assertTextContains("18.50")

        // Retry tap now works cleanly
        composeRule.onNodeWithTag("save_invoice_button").performClick()
        composeRule.waitForIdle()
        assertEquals(2, saveCount)
    }

    @Test
    fun hAuditInflightInputLockAndReceiptUnavailableNotice() {
        var isSavingState by mutableStateOf(false)
        var backClicks = 0
        val legacyInvoice = Invoice(
            id = "inv_receipt_unavail",
            title = "فاتورة بإيصال مفقود",
            amount = 10.50,
            amountMinor = 1_050L,
            categories = listOf(InvoiceCategory.GROCERIES.wireValue),
            hasReceiptPhoto = true,
            receiptPhotoUri = "content://media/picker/revoked_999",
            invoiceDateMs = 1_736_000_000_000L,
            currencyCode = InvoiceCurrencyCode.TRY.wireValue,
            lineItems = listOf(
                InvoiceLineItem(
                    name = "منتج",
                    price = 10.50,
                    category = InvoiceCategory.GROCERIES.wireValue,
                    quantity = 1,
                    unitPrice = 10.50,
                    slot = 0,
                    unitPriceMinor = 1_050L,
                    lineTotalMinor = 1_050L,
                )
            ),
            storageFormat = InvoiceStorageFormat.V2_SUBCOLLECTION,
            schemaVersion = 2,
            revision = 1,
            itemCount = 1,
        )

        composeRule.setContent {
            FawateeriTheme {
                InvoiceEditorScreen(
                    editingInvoice = legacyInvoice,
                    isSaving = isSavingState,
                    onBack = { backClicks++ },
                    onSave = { _, _ -> },
                    onDelete = {},
                    currentUid = "alice_ui",
                    editorSessionKey = "edit_receipt_unavail",
                )
            }
        }
        composeRule.waitForIdle()

        // A07: Local-only disclosure + truthful unavailable notice for unreadable legacy content:// URI
        composeRule.onNodeWithTag("attach_receipt_button").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("receipt_local_only_subtitle", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithTag("receipt_unavailable_notice").performScrollTo().assertIsDisplayed()

        // A02: While saving, Back stays enabled and mutable add-row button is locked (does not add rows)
        composeRule.runOnIdle { isSavingState = true }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("add_product_row_button").performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("product_row_1").assertDoesNotExist()
        composeRule.onNodeWithTag("editor_back_button").performScrollTo().performClick()
        composeRule.waitForIdle()
        assertEquals(1, backClicks)
    }
}
