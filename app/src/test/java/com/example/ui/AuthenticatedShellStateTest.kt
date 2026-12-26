package com.example.ui

import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.LayoutDirection
import com.example.AuthIdentity
import com.example.FawateeriAuthenticatedShellContent
import com.example.FawateeriSessionRoot
import kotlinx.coroutines.flow.MutableSharedFlow
import com.example.data.CyclePeriod
import com.example.data.DashboardProjection
import com.example.data.FawateeriFormatters
import com.example.data.IncomeRecord
import com.example.data.Invoice
import com.example.data.InvoiceCategory
import com.example.data.InvoiceCurrencyCode
import com.example.data.InvoiceEditBase
import com.example.data.InvoiceLineItem
import com.example.data.InvoiceSortOrder
import com.example.data.InvoiceStorageFormat
import com.example.data.ValidatedInvoiceSnapshot
import com.example.ui.theme.FawateeriTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * B02: Exercises the real production MainActivity authenticated shell composable seam
 * (FawateeriAuthenticatedShellContent) + real HomeScreen + real AnalyticsScreen + real InvoiceEditorScreen
 * under synthetic state transitions (no Firebase SDK network calls).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AuthenticatedShellStateTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun buildSampleInvoice(
        id: String = "inv_shell_1",
        revision: Int = 2,
        fixedDateMs: Long = 1_735_500_000_000L,
    ): Invoice = Invoice(
        id = id,
        userId = "alice",
        title = "خبز",
        amount = 40.0,
        amountMinor = 4_000L,
        categories = listOf(InvoiceCategory.GROCERIES.wireValue),
        hasReceiptPhoto = true,
        receiptPhotoUri = "content://receipt/shell_1",
        notes = "ملاحظة أصلية",
        invoiceDateMs = fixedDateMs,
        currencyCode = InvoiceCurrencyCode.TRY.wireValue,
        lineItems = listOf(
            InvoiceLineItem(
                name = "خبز",
                price = 40.0,
                category = InvoiceCategory.GROCERIES.wireValue,
                quantity = 1,
                unitPrice = 40.0,
                slot = 0,
                unitPriceMinor = 4_000L,
                lineTotalMinor = 4_000L,
            )
        ),
        storageFormat = InvoiceStorageFormat.V2_SUBCOLLECTION,
        schemaVersion = 2,
        revision = revision,
        itemCount = 1,
    )

    private fun buildDashboard(
        invoices: List<Invoice>,
        incomeAmount: Double = 200.0,
    ) = DashboardProjection.project(
        invoices = invoices,
        incomes = listOf(
            IncomeRecord(
                id = "inc_1",
                userId = "alice",
                amount = incomeAmount,
                periodType = CyclePeriod.MONTHLY.wireValue,
                cycleLabel = "الدورة الحالية",
                cycleStartLabel = "اليوم",
                recordedAtMs = System.currentTimeMillis(),
            )
        ),
        period = CyclePeriod.MONTHLY,
        query = "",
        sortOrder = InvoiceSortOrder.NEWEST,
    )

    @Test
    fun existingInvoiceEditorPreservesAllDirtyStateAcrossSyncTransitionsAndRemoteDisappearance() {
        val fixedDateMs = 1_735_500_000_000L
        val originalInvoice = buildSampleInvoice(id = "inv_shell_1", revision = 2, fixedDateMs = fixedDateMs)
        var uiState by mutableStateOf<FawateeriUiState>(
            FawateeriUiState.Success(data = buildDashboard(listOf(originalInvoice)), isStaleUpdating = false)
        )
        var isSaving by mutableStateOf(false)
        var retryClicks = 0
        var savedEditId: String? = null
        var savedEditBase: InvoiceEditBase? = null
        var savedSnapshot: ValidatedInvoiceSnapshot? = null
        var pendingComplete: (() -> Unit)? = null

        composeRule.setContent {
            FawateeriTheme {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                    val snackbar = remember { SnackbarHostState() }
                    FawateeriAuthenticatedShellContent(
                        sessionKey = "alice_1",
                        userEmail = "alice@example.com",
                        uiState = uiState,
                        isSaving = isSaving,
                        pendingCreateConflict = null,
                        snackbarHostState = snackbar,
                        onRetry = { retryClicks++ },
                        onSignOut = {},
                        onSearchQueryChanged = {},
                        onPeriodSelected = {},
                        onSortOrderChanged = {},
                        onBeginNewInvoiceSession = {},
                        onClearPendingCreateSession = {},
                        onResolvePendingCreateConflict = {},
                        onSaveInvoice = { id, snap, base, onComplete ->
                            savedEditId = id
                            savedSnapshot = snap
                            savedEditBase = base
                            pendingComplete = onComplete
                        },
                        onDeleteInvoice = { _, _, _ -> },
                        onSaveIncome = { _, _, _, _, _, _ -> },
                        onDeleteIncome = {},
                    )
                }
            }
        }
        composeRule.waitForIdle()

        // Fresh Home has NO stale sync banner
        composeRule.onNodeWithTag("sync_status_banner").assertDoesNotExist()

        // Open existing invoice in real editor
        composeRule.onNodeWithTag("home_invoice_list")
            .performScrollToNode(hasTestTag("invoice_card_inv_shell_1"))
        composeRule.onNodeWithTag("invoice_card_inv_shell_1").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("save_invoice_button").assertIsDisplayed()

        // Mutate every dirty editor field: row name, qty, unit price, category, currency (USD), notes
        composeRule.onNodeWithTag("row_name_0").performTextClearance()
        composeRule.onNodeWithTag("row_name_0").performTextInput("قهوة مختصة")
        composeRule.onNodeWithTag("row_qty_0").performTextClearance()
        composeRule.onNodeWithTag("row_qty_0").performTextInput("3")
        composeRule.onNodeWithTag("row_price_0").performTextClearance()
        composeRule.onNodeWithTag("row_price_0").performTextInput("25.50")
        composeRule.onNodeWithTag("row_category_0").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("category_option_0_CLOTHING_SHOES").performClick()
        composeRule.waitForIdle()

        // Switch currency to USD
        composeRule.onNodeWithTag("currency_toggle_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("currency_option_USD").performClick()
        composeRule.waitForIdle()

        // Edit notes
        composeRule.onNodeWithTag("invoice_notes_input").performScrollTo().performTextClearance()
        composeRule.onNodeWithTag("invoice_notes_input").performTextInput("ملاحظة معدلة")
        composeRule.waitForIdle()

        // Transition shell uiState: Fresh -> Stale -> Loading -> Error -> Retry -> Fresh (invoice disappeared remotely!)
        composeRule.runOnIdle {
            uiState = FawateeriUiState.Success(
                data = buildDashboard(listOf(originalInvoice)),
                isStaleUpdating = true,
            )
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("sync_status_banner").assertIsDisplayed()
        composeRule.onNodeWithText(FawateeriUiState.DEFAULT_STALE_SYNC_MESSAGE).assertIsDisplayed()

        composeRule.runOnIdle { uiState = FawateeriUiState.Loading }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("sync_status_banner").assertIsDisplayed()

        composeRule.runOnIdle { uiState = FawateeriUiState.Error("تعذر تحميل البيانات") }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("sync_status_banner").assertIsDisplayed()
        composeRule.onNodeWithText("تعذر التحديث").assertIsDisplayed()
        // Retry inside banner works and does NOT obscure editor controls
        composeRule.onNodeWithTag("sync_banner_retry_button").performClick()
        composeRule.waitForIdle()
        assertEquals(1, retryClicks)
        composeRule.onNodeWithTag("editor_back_button").performScrollTo().assertIsDisplayed()
        val bannerBounds = composeRule.onNodeWithTag("sync_status_banner").fetchSemanticsNode().boundsInRoot
        val backBounds = composeRule.onNodeWithTag("editor_back_button").fetchSemanticsNode().boundsInRoot
        assertTrue(
            "Sync banner (bottom=${bannerBounds.bottom}) must NOT obscure editor back button (top=${backBounds.top})",
            bannerBounds.bottom <= backBounds.top + 1f,
        )
        composeRule.onNodeWithTag("save_invoice_button").assertIsDisplayed()

        // Fresh state returns WITHOUT the original invoice (remote deletion/disappearance)
        composeRule.runOnIdle {
            uiState = FawateeriUiState.Success(
                data = buildDashboard(emptyList()),
                isStaleUpdating = false,
            )
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("sync_status_banner").assertDoesNotExist()

        // Verify ALL dirty editor fields + auto-date survived intact
        composeRule.onNodeWithTag("row_name_0").performScrollTo().assertTextContains("قهوة مختصة")
        composeRule.onNodeWithTag("row_qty_0").performScrollTo().assertTextContains("3")
        composeRule.onNodeWithTag("row_price_0").performScrollTo().assertTextContains("25.50")
        composeRule.onNodeWithTag("invoice_notes_input").performScrollTo().assertTextContains("ملاحظة معدلة")
        composeRule.onNodeWithTag("editor_purchase_date")
            .performScrollTo()
            .assertTextContains(FawateeriFormatters.formatArabicFullDate(fixedDateMs))

        // First Save fails (isSaving true -> false, onComplete NOT called): editor stays open & retains dirty draft
        composeRule.onNodeWithTag("save_invoice_button").performClick()
        composeRule.waitForIdle()
        assertEquals("Disappeared invoice must NEVER flip into Create", "inv_shell_1", savedEditId)
        assertNotNull(savedEditBase)
        assertEquals("Original captured base revision must remain 2", 2, savedEditBase!!.baseRevision)
        val snap = requireNotNull(savedSnapshot)
        assertEquals(7_650L, snap.amountMinor)
        assertEquals(InvoiceCurrencyCode.USD, snap.currencyCode)
        assertEquals("ملاحظة معدلة", snap.notes)
        assertTrue(snap.hasReceiptPhoto)
        assertEquals("content://receipt/shell_1", snap.receiptPhotoUri)
        assertEquals(fixedDateMs, snap.invoiceDateMs)
        assertEquals(InvoiceCategory.CLOTHING_SHOES.wireValue, snap.lineItems.single().category)

        composeRule.runOnIdle { isSaving = true }
        composeRule.waitForIdle()
        composeRule.runOnIdle { isSaving = false }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("row_name_0").performScrollTo().assertTextContains("قهوة مختصة")

        // Only confirmed onComplete closes the editor and returns to Home
        composeRule.runOnIdle { pendingComplete?.invoke() }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("home_invoice_list").assertIsDisplayed()
    }

    @Test
    fun newInvoiceEditorPreservesDraftAcrossErrorsAndConflictAndStaleDashboardShowsExplicitBanner() {
        val inv = buildSampleInvoice(id = "inv_home_1")
        var uiState by mutableStateOf<FawateeriUiState>(
            FawateeriUiState.Success(data = buildDashboard(listOf(inv)), isStaleUpdating = false)
        )
        var pendingConflict by mutableStateOf<String?>(null)
        var resolveConflictCalls = 0
        var retryCalls = 0

        composeRule.setContent {
            FawateeriTheme {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                    val snackbar = remember { SnackbarHostState() }
                    FawateeriAuthenticatedShellContent(
                        sessionKey = "alice_2",
                        userEmail = "alice@example.com",
                        uiState = uiState,
                        isSaving = false,
                        pendingCreateConflict = pendingConflict,
                        snackbarHostState = snackbar,
                        onRetry = { retryCalls++ },
                        onSignOut = {},
                        onSearchQueryChanged = {},
                        onPeriodSelected = {},
                        onSortOrderChanged = {},
                        onBeginNewInvoiceSession = {},
                        onClearPendingCreateSession = {},
                        onResolvePendingCreateConflict = {
                            resolveConflictCalls++
                            pendingConflict = null
                        },
                        onSaveInvoice = { _, _, _, _ -> },
                        onDeleteInvoice = { _, _, _ -> },
                        onSaveIncome = { _, _, _, _, _, _ -> },
                        onDeleteIncome = {},
                    )
                }
            }
        }
        composeRule.waitForIdle()

        // 1. Fresh Home & Analytics have NO sync banner
        composeRule.onNodeWithTag("sync_status_banner").assertDoesNotExist()
        composeRule.onNodeWithTag("nav_tab_analytics").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("analytics_screen").assertIsDisplayed()
        composeRule.onNodeWithTag("sync_status_banner").assertDoesNotExist()

        // 2. Stale dashboard MUST display explicit Arabic stale banner on Analytics and Home
        composeRule.runOnIdle {
            uiState = FawateeriUiState.Success(
                data = buildDashboard(listOf(inv)),
                isStaleUpdating = true,
            )
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("sync_status_banner").assertIsDisplayed()
        composeRule.onNodeWithText(FawateeriUiState.DEFAULT_STALE_SYNC_MESSAGE).assertIsDisplayed()
        composeRule.onNodeWithTag("sync_banner_retry_button").performClick()
        composeRule.waitForIdle()
        assertEquals(1, retryCalls)

        composeRule.onNodeWithTag("nav_tab_invoices").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("sync_status_banner").assertIsDisplayed()

        // 3. Open New Invoice editor, enter dirty fields, survive Loading -> Error -> Fresh & conflict banner
        composeRule.onNodeWithTag("nav_add_invoice_fab").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("row_name_0").performTextInput("فاتورة جديدة")
        composeRule.onNodeWithTag("row_price_0").performTextInput("88.50")
        composeRule.waitForIdle()

        composeRule.runOnIdle { uiState = FawateeriUiState.Loading }
        composeRule.waitForIdle()
        composeRule.runOnIdle { uiState = FawateeriUiState.Error("انقطع الاتصال") }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("sync_status_banner").assertIsDisplayed()
        composeRule.onNodeWithTag("row_name_0").assertTextContains("فاتورة جديدة")
        composeRule.onNodeWithTag("row_price_0").assertTextContains("88.50")

        // Confirmed create conflict displays conflict banner with explicit safe action & preserves dirty draft
        composeRule.runOnIdle {
            uiState = FawateeriUiState.Success(data = buildDashboard(listOf(inv)), isStaleUpdating = false)
            pendingConflict = "تم حفظ الفاتورة مسبقاً ببيانات مختلفة؛ افتح الفاتورة المحفوظة أو ابدأ فاتورة جديدة."
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("pending_create_conflict_banner").assertIsDisplayed()
        composeRule.onNodeWithTag("row_name_0").assertTextContains("فاتورة جديدة")
        composeRule.onNodeWithTag("save_invoice_button").assertIsDisplayed()
        composeRule.onNodeWithTag("resolve_create_conflict_button").performClick()
        composeRule.waitForIdle()
        assertEquals(1, resolveConflictCalls)
        composeRule.onNodeWithTag("pending_create_conflict_banner").assertDoesNotExist()
        composeRule.onNodeWithTag("row_name_0").assertTextContains("فاتورة جديدة")
    }

    @Test
    fun coldLoadingAndErrorExposeRetryAndSignOutAndSessionSwitchClearsDraftAndBlocksStaleCallback() {
        var sessionKey by mutableStateOf("alice_1")
        var uiState by mutableStateOf<FawateeriUiState>(FawateeriUiState.Loading)
        var retryClicks = 0
        var signOutClicks = 0
        var capturedOldSessionComplete: (() -> Unit)? = null

        composeRule.setContent {
            FawateeriTheme {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                    key(sessionKey) {
                        val snackbar = remember(sessionKey) { SnackbarHostState() }
                        FawateeriAuthenticatedShellContent(
                            sessionKey = sessionKey,
                            userEmail = "$sessionKey@example.com",
                            uiState = uiState,
                            isSaving = false,
                            pendingCreateConflict = null,
                            snackbarHostState = snackbar,
                            onRetry = { retryClicks++ },
                            onSignOut = { signOutClicks++ },
                            onSearchQueryChanged = {},
                            onPeriodSelected = {},
                            onSortOrderChanged = {},
                            onBeginNewInvoiceSession = {},
                            onClearPendingCreateSession = {},
                            onResolvePendingCreateConflict = {},
                            onSaveInvoice = { _, _, _, onComplete ->
                                capturedOldSessionComplete = onComplete
                            },
                            onDeleteInvoice = { _, _, _ -> },
                            onSaveIncome = { _, _, _, _, _, _ -> },
                            onDeleteIncome = {},
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()

        // 1. Cold Loading MUST expose Retry and Sign Out (NEVER zero balance or perpetual escape-less spinner)
        composeRule.onNodeWithTag("loading_status_message").assertIsDisplayed()
        composeRule.onNodeWithTag("error_retry_button").assertIsDisplayed().performClick()
        composeRule.onNodeWithTag("error_sign_out_button").assertIsDisplayed().performClick()
        composeRule.onNodeWithTag("home_invoice_list").assertDoesNotExist()
        assertEquals(1, retryClicks)
        assertEquals(1, signOutClicks)

        // 2. Cold Error exposes error message + Retry + Sign Out
        composeRule.runOnIdle { uiState = FawateeriUiState.Error("تعذر تحميل بياناتك") }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("error_state_message").assertIsDisplayed()
        composeRule.onNodeWithTag("error_retry_button").performClick()
        composeRule.onNodeWithTag("error_sign_out_button").performClick()
        assertEquals(2, retryClicks)
        assertEquals(2, signOutClicks)

        // 3. Alice enters a private draft and starts Save, then signs out and Bob (or same-UID alice_3) signs in
        composeRule.runOnIdle {
            uiState = FawateeriUiState.Success(data = buildDashboard(emptyList()), isStaleUpdating = false)
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("nav_add_invoice_fab").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("row_name_0").performTextInput("مسودة أليس السرية")
        composeRule.onNodeWithTag("row_price_0").performTextInput("75")
        composeRule.onNodeWithTag("row_category_0").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("category_option_0_GROCERIES").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("save_invoice_button").performClick()
        composeRule.waitForIdle()
        assertNotNull(capturedOldSessionComplete)

        // Switch auth session (different sessionKey -> resets shell cleanly)
        composeRule.runOnIdle { sessionKey = "bob_2" }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("home_invoice_list").assertIsDisplayed()
        composeRule.onNodeWithText("مسودة أليس السرية").assertDoesNotExist()

        // Bob opens New Invoice; firing Alice's stale onComplete callback MUST NOT close Bob's editor!
        composeRule.onNodeWithTag("nav_add_invoice_fab").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("row_name_0").performTextInput("مسودة بوب")
        composeRule.runOnIdle { capturedOldSessionComplete?.invoke() }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("row_name_0").assertIsDisplayed().assertTextContains("مسودة بوب")
    }

    @Test
    fun hAuditRealSessionRootRapidReloginAndConflictActions() {
        val authFlow = MutableSharedFlow<AuthIdentity?>(extraBufferCapacity = 8)
        val alice = AuthIdentity(uid = "alice_real", email = "alice@example.com")
        val observedSessionKeys = mutableListOf<String>()
        var openSavedClicks = 0
        var startNewClicks = 0
        var conflictState by mutableStateOf<PendingCreateConflictUiState?>(
            PendingCreateConflictUiState(
                message = "تم حفظ فاتورة مسبقاً ببيانات مختلفة.",
                confirmedExistingInvoiceId = "inv_shell_1",
            )
        )
        val sampleInv = buildSampleInvoice(id = "inv_shell_1")

        composeRule.setContent {
            FawateeriTheme {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                    FawateeriSessionRoot(
                        authIdentityFlow = authFlow,
                        initialIdentity = alice,
                        unauthenticatedContent = {},
                        authenticatedContent = { sessionKey, identity ->
                            if (observedSessionKeys.lastOrNull() != sessionKey) {
                                observedSessionKeys.add(sessionKey)
                            }
                            val snackbar = remember(sessionKey) { SnackbarHostState() }
                            FawateeriAuthenticatedShellContent(
                                sessionKey = sessionKey,
                                userEmail = identity.email,
                                uiState = FawateeriUiState.Success(
                                    data = buildDashboard(listOf(sampleInv)),
                                    isStaleUpdating = false,
                                ),
                                isSaving = false,
                                pendingCreateConflict = conflictState?.message,
                                pendingCreateConflictState = conflictState,
                                snackbarHostState = snackbar,
                                onRetry = {},
                                onSignOut = {},
                                onSearchQueryChanged = {},
                                onPeriodSelected = {},
                                onSortOrderChanged = {},
                                onBeginNewInvoiceSession = {},
                                onClearPendingCreateSession = {},
                                onResolvePendingCreateConflict = {
                                    startNewClicks++
                                    conflictState = null
                                },
                                onOpenConflictedSavedInvoice = {
                                    openSavedClicks++
                                    conflictState = null
                                },
                                onSaveInvoice = { _, _, _, _ -> },
                                onDeleteInvoice = { _, _, _ -> },
                                onSaveIncome = { _, _, _, _, _, _ -> },
                                onDeleteIncome = {},
                            )
                        },
                    )
                }
            }
        }
        composeRule.waitForIdle()
        val firstKey = observedSessionKeys.first()
        assertTrue(firstKey.startsWith("alice_real_"))

        // Open New Invoice -> verify dual-action A03 conflict banner exposes Open Saved + Start New
        composeRule.onNodeWithTag("nav_add_invoice_fab").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("pending_create_conflict_banner").assertIsDisplayed()
        composeRule.onNodeWithTag("open_saved_conflict_invoice_button").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        assertEquals(1, openSavedClicks)

        // Enter private Alice draft, then emit rapid same-UID A -> null -> A transition!
        composeRule.onNodeWithTag("row_name_0").performTextInput("بيانات خاصة")
        composeRule.waitForIdle()
        composeRule.runOnIdle {
            authFlow.tryEmit(null)
            authFlow.tryEmit(alice)
        }
        composeRule.waitForIdle()

        assertTrue(
            "Same-UID rapid relogin must allocate a strictly new sessionKey (observed=$observedSessionKeys)",
            observedSessionKeys.size >= 2 && observedSessionKeys.last() != firstKey,
        )
        composeRule.onNodeWithText("بيانات خاصة").assertDoesNotExist()
        composeRule.onNodeWithTag("home_invoice_list").assertIsDisplayed()
        assertEquals(0, startNewClicks)
    }
}
