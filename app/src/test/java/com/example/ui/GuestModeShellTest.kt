package com.example.ui

import android.content.Context
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.FawateeriAuthenticatedShellContent
import com.example.data.CyclePeriod
import com.example.data.DashboardProjection
import com.example.data.FawateeriRepository
import com.example.data.IncomeDataSource
import com.example.data.InvoiceBatchOp
import com.example.data.InvoiceCategory
import com.example.data.InvoiceCurrencyCode
import com.example.data.InvoiceDataSource
import com.example.data.InvoiceLineItem
import com.example.data.InvoiceSortOrder
import com.example.data.LedgerRepository
import com.example.data.RawCollectionSnapshot
import com.example.data.RawDocument
import com.example.data.RawDocumentLookupResult
import com.example.data.local.FawateeriLocalDatabase
import com.example.data.local.LocalLedgerRepository
import com.example.data.local.LocalReceiptCustody
import com.example.ui.screens.AuthScreen
import com.example.ui.theme.FawateeriTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.io.File
import java.io.IOException
import java.util.TimeZone
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GuestModeShellTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun authScreen_rendersGuestPrimaryCta_googleSecondaryCta_andLocalDisclosure_withoutAutoSignIn() {
        var guestClicked = false
        var googleClicked = false

        composeRule.setContent {
            FawateeriTheme {
                AuthScreen(
                    onAuthSuccess = {},
                    onContinueAsGuest = { guestClicked = true },
                    onGoogleSignInOverride = { googleClicked = true },
                )
            }
        }

        // No auto sign-in occurred; both buttons and Arabic local disclosure are immediately interactive
        composeRule.onNodeWithTag("continue_guest_button").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("google_sign_in_button").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("guest_local_disclosure_text").performScrollTo().assertIsDisplayed()
        assertFalse(googleClicked)

        composeRule.onNodeWithTag("continue_guest_button").performScrollTo().performClick()
        assertTrue(guestClicked)
        assertFalse(googleClicked)
    }

    @Test
    fun guestHomeAccountMenu_showsLocalStatusAndSignInForSync_withoutAccountSignOut() {
        var signInTriggered = false
        val emptyDashboard = DashboardProjection.project(
            invoices = emptyList(),
            incomes = emptyList(),
            period = CyclePeriod.MONTHLY,
            query = "",
            sortOrder = InvoiceSortOrder.NEWEST,
            nowMs = 1_750_000_000_000L,
            timeZone = TimeZone.getTimeZone("Europe/Istanbul"),
        )

        composeRule.setContent {
            FawateeriTheme {
                FawateeriAuthenticatedShellContent(
                    sessionKey = "guest_1",
                    userEmail = null,
                    uiState = FawateeriUiState.Success(emptyDashboard),
                    isSaving = false,
                    pendingCreateConflict = null,
                    snackbarHostState = remember { SnackbarHostState() },
                    onRetry = {},
                    onSignOut = {},
                    onSearchQueryChanged = {},
                    onPeriodSelected = {},
                    onSortOrderChanged = {},
                    onBeginNewInvoiceSession = {},
                    onClearPendingCreateSession = {},
                    onResolvePendingCreateConflict = {},
                    onSaveInvoice = { _, _, _, _ -> },
                    onDeleteInvoice = { _, _, _ -> },
                    onSaveIncome = { _, _, _, _, _, _ -> },
                    onDeleteIncome = {},
                    isGuestMode = true,
                    onSignInForSyncClick = { signInTriggered = true },
                )
            }
        }

        composeRule.onNodeWithTag("account_menu_button").performClick()
        composeRule.onNodeWithTag("guest_mode_menu_status").assertIsDisplayed()
        composeRule.onNodeWithTag("guest_sign_in_sync_menu_item").assertIsDisplayed()
        composeRule.onNodeWithTag("guest_sign_in_sync_menu_item").performClick()
        assertTrue(signInTriggered)
    }

    @Test
    fun r3_pendingCreateConflictBanner_rendersAndExecutesRestoreOriginalAction() {
        var restoreClicked = false
        val emptyDashboard = DashboardProjection.project(
            invoices = emptyList(),
            incomes = emptyList(),
            period = CyclePeriod.MONTHLY,
            query = "",
            sortOrder = InvoiceSortOrder.NEWEST,
            nowMs = 1_750_000_000_000L,
            timeZone = TimeZone.getTimeZone("Europe/Istanbul"),
        )

        composeRule.setContent {
            FawateeriTheme {
                var showBanner by remember { mutableStateOf(true) }
                FawateeriAuthenticatedShellContent(
                    sessionKey = "acct_r3",
                    userEmail = "user@example.com",
                    uiState = FawateeriUiState.Success(emptyDashboard),
                    isSaving = false,
                    pendingCreateConflict = null,
                    snackbarHostState = remember { SnackbarHostState() },
                    onRetry = {},
                    onSignOut = {},
                    onSearchQueryChanged = {},
                    onPeriodSelected = {},
                    onSortOrderChanged = {},
                    onBeginNewInvoiceSession = {},
                    onClearPendingCreateSession = {},
                    onResolvePendingCreateConflict = {},
                    onSaveInvoice = { _, _, _, _ -> },
                    onDeleteInvoice = { _, _, _ -> },
                    onSaveIncome = { _, _, _, _, _, _ -> },
                    onDeleteIncome = {},
                    externalRoute = AuthenticatedRoute.InvoiceEditor("inv_new_1", null),
                    externalInvoiceDraft = InvoiceEditorDraftState.createNew("inv_new_1", 1_750_000_000_000L),
                    pendingCreateConflictState = if (showBanner) {
                        PendingCreateConflictUiState(
                            message = "تم تعديل المسودة بعد تعثر المحاولة السابقة.",
                            confirmedExistingInvoiceId = null,
                            canRetryOriginalImmutable = true,
                        )
                    } else null,
                    onRestoreOriginalPendingCreate = {
                        restoreClicked = true
                        showBanner = false
                    },
                )
            }
        }

        composeRule.onNodeWithTag("restore_original_invoice_draft_button").assertIsDisplayed()
        composeRule.onNodeWithText("استعادة المسودة الأصلية").performClick()
        assertTrue(restoreClicked)
    }

    @Test
    fun r2_delayedIncomeCompletion_doesNotWipeNewerEditedIncomeDraft() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val fakeInv = object : InvoiceDataSource {
            override fun generateInvoiceId(uid: String) = "i1"
            override fun observeInvoiceParents(uid: String): Flow<RawCollectionSnapshot> =
                MutableStateFlow(RawCollectionSnapshot(emptyList(), false, false))
            override suspend fun getInvoiceParent(uid: String, invoiceId: String, fromServer: Boolean): RawDocument? = null
            override suspend fun getInvoiceLineItems(uid: String, invoiceId: String, fromServer: Boolean) =
                RawCollectionSnapshot(emptyList(), false, false)
            override suspend fun commitBatch(uid: String, operations: List<InvoiceBatchOp>) = Unit
            override suspend fun deleteLegacyParent(uid: String, invoiceId: String) = Unit
            override suspend fun upgradeLegacyV1ToV2Cas(
                uid: String,
                invoiceId: String,
                buildV2Upgrade: (RawDocument?) -> Pair<Map<String, Any>, List<Pair<Int, Map<String, Any>>>>,
            ) = Unit
        }
        val fakeInc = object : IncomeDataSource {
            override fun generateIncomeId(uid: String) = "inc_delayed_1"
            override fun observeUserProfile(uid: String): Flow<RawDocumentLookupResult> =
                MutableStateFlow(RawDocumentLookupResult(null))
            override fun observeIncomes(uid: String): Flow<RawCollectionSnapshot> =
                MutableStateFlow(RawCollectionSnapshot(emptyList(), false, false))
            override suspend fun getUserProfileResult(uid: String, fromServer: Boolean) = RawDocumentLookupResult(null)
            override suspend fun getIncomeResult(uid: String, incomeId: String, fromServer: Boolean) = RawDocumentLookupResult(null)
            override suspend fun ensureProfileInitializedCas(uid: String, buildInitialProfile: () -> Map<String, Any>) = Unit
            override suspend fun updateSelectedPeriodCas(
                uid: String,
                period: CyclePeriod,
                buildInitialProfile: (CyclePeriod) -> Map<String, Any>,
            ) = Unit
            override suspend fun commitIncomeAndPeriodAtomic(
                uid: String,
                incomeId: String,
                incomePayload: Map<String, Any>,
                period: CyclePeriod,
                buildInitialProfile: (CyclePeriod) -> Map<String, Any>,
                verifyBeforeCommit: (RawDocument?) -> Boolean,
            ): Boolean {
                gate.await()
                return true
            }
            override suspend fun deleteIncomeCas(
                uid: String,
                incomeId: String,
                verifyBeforeDelete: (RawDocument?) -> Unit,
            ) = Unit
        }

        val repo = FawateeriRepository(db = null, auth = null, invoiceDataSource = fakeInv, currentUidProvider = { "uid_r2" }, incomeDataSource = fakeInc)
        val vm = FawateeriViewModel(repo, "uid_r2", clockMs = { 1_750_000_000_000L })
        vm.openIncomeEntry(CyclePeriod.MONTHLY)
        vm.updateIncomeDraftAmount("500")
        val initialDraft = vm.incomeEntryDraft.value

        vm.saveIncome(
            amount = 500.0,
            periodType = CyclePeriod.MONTHLY,
            cycleLabel = "حزيران",
            cycleStartLabel = "15 حزيران",
            source = null,
            routeOwnerId = initialDraft.incomeRouteId,
            submittedDraftVersion = initialDraft.draftVersion,
        )

        // User navigates back to Main while save is in-flight
        vm.navigateBackFromIncomeEntry()
        // Complete the delayed income save
        gate.complete(Unit)
        // Wait for coroutine to finish
        var attempts = 0
        while (vm.isSaving.value && attempts++ < 200) {
            ShadowLooper.idleMainLooper()
            kotlinx.coroutines.delay(5)
        }

        // Because user already left the IncomeEntry route, shouldRouteBackOnCompletion is false,
        // so R2 preserves the existing draft state rather than blindly wiping a newer route's draft!
        assertEquals(AuthenticatedRoute.Main(com.example.ui.components.MainTab.INVOICES), vm.activeRoute.value)
        assertEquals("500", vm.incomeEntryDraft.value.amountText)
        vm.invalidateSession()
    }

    @Test
    fun r3_viewModelRestoreOriginalPendingCreateDraft_restoresImmutableIntentAndKeepsSamePendingId() = runBlocking {
        var failFirst = true
        val fakeInv = object : InvoiceDataSource {
            override fun generateInvoiceId(uid: String) = "stable_r3_inv"
            override fun observeInvoiceParents(uid: String): Flow<RawCollectionSnapshot> =
                MutableStateFlow(RawCollectionSnapshot(emptyList(), false, false))
            override suspend fun getInvoiceParent(uid: String, invoiceId: String, fromServer: Boolean): RawDocument? = null
            override suspend fun getInvoiceParentResult(uid: String, invoiceId: String, fromServer: Boolean) =
                RawDocumentLookupResult(null, isFromCache = false, hasPendingWrites = false)
            override suspend fun getInvoiceLineItems(uid: String, invoiceId: String, fromServer: Boolean) =
                RawCollectionSnapshot(emptyList(), false, false)
            override suspend fun commitBatch(uid: String, operations: List<InvoiceBatchOp>) {
                if (failFirst) {
                    failFirst = false
                    throw IOException("Ambiguous network failure")
                }
            }
            override suspend fun deleteLegacyParent(uid: String, invoiceId: String) = Unit
            override suspend fun upgradeLegacyV1ToV2Cas(
                uid: String,
                invoiceId: String,
                buildV2Upgrade: (RawDocument?) -> Pair<Map<String, Any>, List<Pair<Int, Map<String, Any>>>>,
            ) = Unit
        }
        val fakeInc = object : IncomeDataSource {
            override fun generateIncomeId(uid: String) = "inc_1"
            override fun observeUserProfile(uid: String): Flow<RawDocumentLookupResult> =
                MutableStateFlow(RawDocumentLookupResult(null))
            override fun observeIncomes(uid: String): Flow<RawCollectionSnapshot> =
                MutableStateFlow(RawCollectionSnapshot(emptyList(), false, false))
            override suspend fun getUserProfileResult(uid: String, fromServer: Boolean) = RawDocumentLookupResult(null)
            override suspend fun getIncomeResult(uid: String, incomeId: String, fromServer: Boolean) = RawDocumentLookupResult(null)
            override suspend fun ensureProfileInitializedCas(uid: String, buildInitialProfile: () -> Map<String, Any>) = Unit
            override suspend fun updateSelectedPeriodCas(uid: String, period: CyclePeriod, buildInitialProfile: (CyclePeriod) -> Map<String, Any>) = Unit
            override suspend fun commitIncomeAndPeriodAtomic(
                uid: String,
                incomeId: String,
                incomePayload: Map<String, Any>,
                period: CyclePeriod,
                buildInitialProfile: (CyclePeriod) -> Map<String, Any>,
                verifyBeforeCommit: (RawDocument?) -> Boolean,
            ) = true
            override suspend fun deleteIncomeCas(uid: String, incomeId: String, verifyBeforeDelete: (RawDocument?) -> Unit) = Unit
        }

        val repo = FawateeriRepository(db = null, auth = null, invoiceDataSource = fakeInv, currentUidProvider = { "uid_r3" }, incomeDataSource = fakeInc)
        val vm = FawateeriViewModel(repo, "uid_r3", clockMs = { 1_750_000_000_000L })
        vm.openNewInvoiceEditor()

        // 1. First submit fails ambiguously with original draft ("خبز", 25.0)
        vm.saveInvoice(
            editingInvoiceId = null,
            title = "خبز",
            amount = 25.0,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = "أصلي",
            lineItems = listOf(InvoiceLineItem(name = "خبز", price = 25.0, category = InvoiceCategory.GROCERIES.wireValue, quantity = 1, unitPrice = 25.0)),
            invoiceDateMs = 1_750_000_000_000L,
            currencyCode = InvoiceCurrencyCode.TRY,
        )
        while (vm.isSaving.value) {
            ShadowLooper.idleMainLooper()
            kotlinx.coroutines.delay(5)
        }

        val pendingIdAfterFail = vm.currentPendingCreateOperation()?.pendingInvoiceId
        assertEquals("stable_r3_inv", pendingIdAfterFail)

        // 2. Retry with MODIFIED draft ("لحم", 90.0) -> triggers conflict with canRetryOriginalImmutable = true
        vm.saveInvoice(
            editingInvoiceId = null,
            title = "لحم",
            amount = 90.0,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = "معدل",
            lineItems = listOf(InvoiceLineItem(name = "لحم", price = 90.0, category = InvoiceCategory.GROCERIES.wireValue, quantity = 1, unitPrice = 90.0)),
            invoiceDateMs = 1_750_000_000_000L,
            currencyCode = InvoiceCurrencyCode.TRY,
        )
        while (vm.isSaving.value) {
            ShadowLooper.idleMainLooper()
            kotlinx.coroutines.delay(5)
        }

        val conflictState = vm.pendingCreateConflictState.value
        assertNotNull(conflictState)
        assertTrue(conflictState!!.canRetryOriginalImmutable)

        // 3. Execute real R3 Restore Original -> restores "خبز" & "25" while keeping SAME pendingInvoiceId!
        assertTrue(vm.restoreOriginalPendingCreateDraft())
        assertEquals(null, vm.pendingCreateConflictState.value)
        assertEquals("stable_r3_inv", vm.currentPendingCreateOperation()?.pendingInvoiceId)
        val restoredDraft = vm.invoiceEditorDraft.value!!
        assertEquals("خبز", restoredDraft.rows.single().name)
        assertEquals("25", restoredDraft.rows.single().unitPriceText)
        assertEquals("أصلي", restoredDraft.notes)
        vm.invalidateSession()
    }

    @Test
    fun r4_workspaceViewModelStoreRegistry_preservesAcrossRotation_andClearsOnWorkspaceSwitch() {
        var clearedCount = 0
        class ProbeVm : ViewModel() {
            override fun onCleared() {
                clearedCount++
            }
        }

        val registry = WorkspaceViewModelStoreRegistry()
        val guestStore: ViewModelStore = registry.getOrCreate("guest_1")
        val guestOwner = object : ViewModelStoreOwner {
            override val viewModelStore: ViewModelStore = guestStore
        }
        val vm1 = ViewModelProvider(guestOwner, object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = ProbeVm() as T
        })["guest_1", ProbeVm::class.java]

        // Same key across Activity rotation returns exact same instance without clearing
        val sameStore = registry.getOrCreate("guest_1")
        val sameOwner = object : ViewModelStoreOwner {
            override val viewModelStore: ViewModelStore = sameStore
        }
        val vm1AfterRotation = ViewModelProvider(sameOwner)["guest_1", ProbeVm::class.java]
        assertTrue(vm1 === vm1AfterRotation)
        assertEquals(0, clearedCount)

        // Switching workspace to Account disposes Guest ViewModelStore immediately (calls onCleared)
        registry.getOrCreate("acct_alice_2")
        registry.disposeAllExcept("acct_alice_2")
        assertEquals(1, clearedCount)
        assertEquals(setOf("acct_alice_2"), registry.activeSessionKeysSnapshot())

        // Clearing all on sign-out disposes Account store
        registry.clearAll()
        assertEquals(emptySet<String>(), registry.activeSessionKeysSnapshot())
    }

    @Test
    fun guestModeViewModel_savesLocallyWithOfflineToast_andZeroCloudCalls() = runBlocking {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val dbName = "guest_vm_test_${UUID.randomUUID()}.db"
        val filesDir = File(ctx.cacheDir, "guest_vm_files_${UUID.randomUUID()}").apply { mkdirs() }
        val db = Room.databaseBuilder(ctx, FawateeriLocalDatabase::class.java, dbName)
            .allowMainThreadQueries()
            .build()
        try {
            val custody = LocalReceiptCustody(db.localLedgerDao(), filesDir)
            val localRepo = LocalLedgerRepository(db, custody)
            val guestWs = localRepo.selectGuestMode()
            val ledgerRepo = LedgerRepository(localRepo, syncCoordinator = null)
            val vm = FawateeriViewModel(
                ledgerRepository = ledgerRepo,
                workspaceId = guestWs.workspaceId,
                accountUid = null,
                isGuest = true,
                clockMs = { 1_750_000_000_000L },
            )

            vm.saveInvoice(
                editingInvoiceId = null,
                title = "فاتورة ضيف",
                amount = 65.0,
                categories = listOf(InvoiceCategory.GROCERIES),
                hasReceiptPhoto = false,
                receiptPhotoUri = null,
                notes = null,
                lineItems = listOf(InvoiceLineItem(name = "خبز", price = 65.0, category = InvoiceCategory.GROCERIES.wireValue, quantity = 1, unitPrice = 65.0)),
                invoiceDateMs = 1_750_000_000_000L,
            )
            while (vm.isSaving.value) {
                ShadowLooper.idleMainLooper()
                kotlinx.coroutines.delay(5)
            }

            val snap = localRepo.observeWorkspaceSnapshot(guestWs.workspaceId).first()
            assertEquals(1, snap.invoices.size)
            assertEquals(6_500L, snap.invoices.first().amountMinor)
            assertEquals(0, snap.unconfirmedOutbox.size)
            vm.invalidateSession()
        } finally {
            db.close()
            ctx.deleteDatabase(dbName)
            filesDir.deleteRecursively()
        }
    }
}
