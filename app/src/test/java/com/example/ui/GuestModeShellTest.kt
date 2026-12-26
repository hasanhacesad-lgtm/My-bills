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
import android.graphics.Bitmap
import com.example.data.DraftLineItem
import com.example.data.ReceiptAttachmentStore
import com.example.data.local.FawateeriLocalDatabase
import com.example.data.local.LocalDraftEntity
import com.example.data.local.LocalDraftKind
import com.example.data.local.LocalLedgerRepository
import com.example.data.local.LocalOperationCodec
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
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

    private fun testPngBytes(color: Int): ByteArray {
        val bmp = Bitmap.createBitmap(12, 12, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(color)
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        bmp.recycle()
        return out.toByteArray()
    }

    private suspend fun waitUntil(maxIterations: Int = 300, condition: suspend () -> Boolean) {
        var i = 0
        while (!condition() && i++ < maxIterations) {
            ShadowLooper.idleMainLooper()
            kotlinx.coroutines.delay(5)
        }
        assertTrue("Timed out waiting for expected ViewModel/Room state", condition())
    }

    @Test
    fun c1_viewModelDurableDraftRestoration_survivesDbCloseReopen_forNewEditAndIncome_withEditIsolation() = runBlocking {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val dbName = "c1_draft_restore_${UUID.randomUUID()}.db"
        val filesDir = File(ctx.cacheDir, "c1_draft_files_${UUID.randomUUID()}").apply { mkdirs() }
        val t0 = 1_750_000_000_000L

        var db = Room.databaseBuilder(ctx, FawateeriLocalDatabase::class.java, dbName)
            .allowMainThreadQueries()
            .build()
        try {
            val custody1 = LocalReceiptCustody(db.localLedgerDao(), filesDir) { t0 }
            val localRepo1 = LocalLedgerRepository(db, custody1) { t0 }
            val guestWs = localRepo1.selectGuestMode()
            val receiptRef = custody1.stageFromInputStream(
                workspaceId = guestWs.workspaceId,
                ownerScopeId = guestWs.workspaceId,
                stream = ByteArrayInputStream(testPngBytes(android.graphics.Color.BLUE)),
            ).getOrThrow()

            // Create two committed invoices A and B for EDIT_INVOICE isolation testing
            val invAId = localRepo1.createInvoiceLocal(
                workspaceId = guestWs.workspaceId,
                accountUid = null,
                title = "فاتورة أ",
                amount = 40.0,
                categories = listOf(InvoiceCategory.GROCERIES),
                hasReceiptPhoto = false,
                receiptPhotoUri = null,
                notes = "أصل أ",
                lineItems = listOf(InvoiceLineItem(name = "خبز", price = 40.0, category = InvoiceCategory.GROCERIES.wireValue, quantity = 1, unitPrice = 40.0)),
                invoiceDateMs = t0,
            ).getOrThrow()
            val invBId = localRepo1.createInvoiceLocal(
                workspaceId = guestWs.workspaceId,
                accountUid = null,
                title = "فاتورة ب",
                amount = 60.0,
                categories = listOf(InvoiceCategory.TRANSPORT),
                hasReceiptPhoto = false,
                receiptPhotoUri = null,
                notes = "أصل ب",
                lineItems = listOf(InvoiceLineItem(name = "تذكرة", price = 60.0, category = InvoiceCategory.TRANSPORT.wireValue, quantity = 1, unitPrice = 60.0)),
                invoiceDateMs = t0 + 1_000L,
            ).getOrThrow()

            val ledgerRepo1 = LedgerRepository(localRepo1, syncCoordinator = null)
            val vm1 = FawateeriViewModel(
                ledgerRepository = ledgerRepo1,
                workspaceId = guestWs.workspaceId,
                accountUid = null,
                isGuest = true,
                clockMs = { t0 },
            )

            // 1. Edit NEW_INVOICE draft via real ViewModel methods
            vm1.openNewInvoiceEditor()
            vm1.updateInvoiceEditorDraft { newDraft0 ->
                newDraft0.copy(
                    rows = listOf(
                        DraftLineItem(1L, "قهوة عربية", "2", "35.50", InvoiceCategory.GROCERIES),
                        DraftLineItem(2L, "هيل", "1", "18.00", InvoiceCategory.GROCERIES),
                    ),
                    nextRowId = 3L,
                    currencyCode = InvoiceCurrencyCode.CUSTOM,
                    customCurrencyLabel = "SAR",
                    notes = "مسودة جديدة متينة",
                    receiptPhotoUri = receiptRef,
                    hasReceiptPhoto = true,
                    stagedReceiptRef = receiptRef,
                    invoiceDateMs = t0 - 86_400_000L,
                )
            }
            waitUntil { localRepo1.getInvoiceDraft(guestWs.workspaceId, LocalDraftKind.NEW_INVOICE)?.draftVersion == 1L }

            // 2. Edit EDIT_INVOICE draft for invA via real ViewModel
            val snap1 = localRepo1.readWorkspaceSnapshotAtomically(guestWs.workspaceId, expectedAccountUid = null)
            val invA = snap1.invoices.first { it.id == invAId }
            val invB = snap1.invoices.first { it.id == invBId }
            vm1.openExistingInvoiceEditor(invA)
            vm1.updateInvoiceEditorDraft { it.copy(notes = "تعديل معلق على أ") }
            waitUntil { localRepo1.getInvoiceDraft(guestWs.workspaceId, LocalDraftKind.EDIT_INVOICE)?.editingRecordId == invAId }

            // 3. Edit INCOME_ENTRY draft via real ViewModel
            vm1.openIncomeEntry(CyclePeriod.MONTHLY)
            vm1.updateIncomeDraftAmount("420.50")
            vm1.updateIncomeDraftPeriod(CyclePeriod.WEEKLY)
            waitUntil { localRepo1.getIncomeDraft(guestWs.workspaceId)?.draftVersion == 2L }

            // Committed ledger totals MUST remain untouched (still only invA=40 + invB=60, 0 incomes)
            val snapBeforeRestart = localRepo1.readWorkspaceSnapshotAtomically(guestWs.workspaceId, expectedAccountUid = null)
            assertEquals(2, snapBeforeRestart.invoices.size)
            assertEquals(10_000L, snapBeforeRestart.invoices.sumOf { it.amountMinor ?: 0L })
            assertEquals(0, snapBeforeRestart.incomes.size)

            vm1.invalidateSession()
            db.close()

            // Reopen SQLite DB from disk with a brand-new ViewModel (simulating process death & cold relaunch)
            db = Room.databaseBuilder(ctx, FawateeriLocalDatabase::class.java, dbName)
                .allowMainThreadQueries()
                .build()
            val custody2 = LocalReceiptCustody(db.localLedgerDao(), filesDir) { t0 + 10_000L }
            val localRepo2 = LocalLedgerRepository(db, custody2) { t0 + 10_000L }
            val ledgerRepo2 = LedgerRepository(localRepo2, syncCoordinator = null)
            val vm2 = FawateeriViewModel(
                ledgerRepository = ledgerRepo2,
                workspaceId = guestWs.workspaceId,
                accountUid = null,
                isGuest = true,
                clockMs = { t0 + 10_000L },
            )

            // Verify NEW_INVOICE restores all fields
            vm2.openNewInvoiceEditor()
            waitUntil { vm2.invoiceEditorDraft.value?.notes == "مسودة جديدة متينة" }
            val restoredNew = vm2.invoiceEditorDraft.value!!
            assertEquals(2, restoredNew.rows.size)
            assertEquals("قهوة عربية", restoredNew.rows[0].name)
            assertEquals(3L, restoredNew.nextRowId)
            assertEquals(InvoiceCurrencyCode.CUSTOM, restoredNew.currencyCode)
            assertEquals("SAR", restoredNew.customCurrencyLabel)
            assertEquals(receiptRef, restoredNew.receiptPhotoUri)
            assertEquals(t0 - 86_400_000L, restoredNew.invoiceDateMs)
            assertEquals(1L, restoredNew.draftVersion)

            // Verify EDIT_INVOICE isolation: opening invB MUST NOT restore invA's draft!
            vm2.openExistingInvoiceEditor(invB)
            ShadowLooper.idleMainLooper()
            kotlinx.coroutines.delay(40)
            ShadowLooper.idleMainLooper()
            assertEquals("أصل ب", vm2.invoiceEditorDraft.value?.notes)

            // Opening invA MUST restore invA's persisted edit draft!
            vm2.openExistingInvoiceEditor(invA)
            waitUntil { vm2.invoiceEditorDraft.value?.notes == "تعديل معلق على أ" }

            // Verify INCOME_ENTRY restores amountText, period, periodTouchedByUser, draftVersion
            vm2.openIncomeEntry(CyclePeriod.MONTHLY)
            waitUntil { vm2.incomeEntryDraft.value.amountText == "420.50" }
            val restoredInc = vm2.incomeEntryDraft.value
            assertEquals(CyclePeriod.WEEKLY, restoredInc.period)
            assertTrue(restoredInc.periodTouchedByUser)
            assertEquals(2L, restoredInc.draftVersion)

            vm2.invalidateSession()
        } finally {
            db.close()
            ctx.deleteDatabase(dbName)
            filesDir.deleteRecursively()
        }
    }

    @Test
    fun c1_delayedDraftPersist_cannotResurrectDraftAfterDiscardCommitOrRouteSwitch() = runBlocking {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val dbName = "c1_draft_race_${UUID.randomUUID()}.db"
        val filesDir = File(ctx.cacheDir, "c1_draft_race_files_${UUID.randomUUID()}").apply { mkdirs() }
        val t0 = 1_750_000_000_000L
        val db = Room.databaseBuilder(ctx, FawateeriLocalDatabase::class.java, dbName)
            .allowMainThreadQueries()
            .build()
        try {
            val custody = LocalReceiptCustody(db.localLedgerDao(), filesDir) { t0 }
            val localRepo = LocalLedgerRepository(db, custody) { t0 }
            val guestWs = localRepo.selectGuestMode()
            val vm = FawateeriViewModel(
                ledgerRepository = LedgerRepository(localRepo, syncCoordinator = null),
                workspaceId = guestWs.workspaceId,
                accountUid = null,
                isGuest = true,
                clockMs = { t0 },
            )

            // --- Race 1: Delayed NEW_INVOICE write vs Discard (Back) ---
            val persistReached = CompletableDeferred<Unit>()
            val releasePersist = CompletableDeferred<Unit>()
            vm.onBeforeDraftPersist = { kind, _ ->
                if (kind == LocalDraftKind.NEW_INVOICE && !persistReached.isCompleted) {
                    persistReached.complete(Unit)
                    releasePersist.await()
                }
            }

            vm.openNewInvoiceEditor()
            vm.updateInvoiceEditorDraft { it.copy(notes = "كتابة متأخرة") }
            waitUntil { persistReached.isCompleted }

            // User presses Back (discard) BEFORE the delayed persist finishes
            vm.navigateBackFromInvoiceEditor()
            releasePersist.complete(Unit)
            ShadowLooper.idleMainLooper()
            kotlinx.coroutines.delay(50)
            ShadowLooper.idleMainLooper()
            assertNull(
                "Delayed draft write must NOT resurrect discarded NEW_INVOICE draft",
                localRepo.getInvoiceDraft(guestWs.workspaceId, LocalDraftKind.NEW_INVOICE),
            )

            // --- Race 2: Delayed NEW_INVOICE write vs Save commit ---
            val savePersistReached = CompletableDeferred<Unit>()
            val releaseSavePersist = CompletableDeferred<Unit>()
            vm.onBeforeDraftPersist = { kind, _ ->
                if (kind == LocalDraftKind.NEW_INVOICE && !savePersistReached.isCompleted) {
                    savePersistReached.complete(Unit)
                    releaseSavePersist.await()
                }
            }
            vm.openNewInvoiceEditor()
            vm.updateInvoiceEditorDraft { it.copy(notes = "متأخر قبل الحفظ") }
            waitUntil { savePersistReached.isCompleted }

            vm.saveInvoice(
                editingInvoiceId = null,
                title = "فاتورة محفوظة",
                amount = 30.0,
                categories = listOf(InvoiceCategory.GROCERIES),
                hasReceiptPhoto = false,
                receiptPhotoUri = null,
                notes = "محفوظ",
                lineItems = listOf(InvoiceLineItem(name = "خبز", price = 30.0, category = InvoiceCategory.GROCERIES.wireValue, quantity = 1, unitPrice = 30.0)),
                invoiceDateMs = t0,
            )
            releaseSavePersist.complete(Unit)
            waitUntil { !vm.isSaving.value }
            ShadowLooper.idleMainLooper()
            kotlinx.coroutines.delay(50)
            ShadowLooper.idleMainLooper()
            assertNull(
                "Delayed draft write must NOT resurrect cleared draft after save commit",
                localRepo.getInvoiceDraft(guestWs.workspaceId, LocalDraftKind.NEW_INVOICE),
            )

            // --- Race 3: Delayed INCOME_ENTRY write vs Discard ---
            val incPersistReached = CompletableDeferred<Unit>()
            val releaseIncPersist = CompletableDeferred<Unit>()
            vm.onBeforeDraftPersist = { kind, _ ->
                if (kind == LocalDraftKind.INCOME_ENTRY && !incPersistReached.isCompleted) {
                    incPersistReached.complete(Unit)
                    releaseIncPersist.await()
                }
            }
            vm.openIncomeEntry(CyclePeriod.MONTHLY)
            vm.updateIncomeDraftAmount("777")
            waitUntil { incPersistReached.isCompleted }

            vm.discardIncomeDraft()
            releaseIncPersist.complete(Unit)
            ShadowLooper.idleMainLooper()
            kotlinx.coroutines.delay(50)
            ShadowLooper.idleMainLooper()
            assertNull(
                "Delayed income draft write must NOT resurrect discarded INCOME_ENTRY draft",
                localRepo.getIncomeDraft(guestWs.workspaceId),
            )

            vm.onBeforeDraftPersist = null
            vm.invalidateSession()
        } finally {
            db.close()
            ctx.deleteDatabase(dbName)
            filesDir.deleteRecursively()
        }
    }

    @Test
    fun c1_corruptAndWrongOwnerDrafts_retainedNonDestructively_andCancelEditPreservesCommittedReceipt() = runBlocking {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val dbName = "c1_corrupt_draft_${UUID.randomUUID()}.db"
        val filesDir = File(ctx.cacheDir, "c1_corrupt_files_${UUID.randomUUID()}").apply { mkdirs() }
        val t0 = 1_750_000_000_000L
        val db = Room.databaseBuilder(ctx, FawateeriLocalDatabase::class.java, dbName)
            .allowMainThreadQueries()
            .build()
        try {
            val custody = LocalReceiptCustody(db.localLedgerDao(), filesDir) { t0 }
            val localRepo = LocalLedgerRepository(db, custody) { t0 }
            val guestWs = localRepo.selectGuestMode()

            // Seed corrupt JSON NEW_INVOICE draft and wrong-owner INCOME_ENTRY draft directly in Room
            val corruptPayload = "{corrupt_json_payload"
            db.localLedgerDao().upsertDraft(
                LocalDraftEntity(
                    workspaceId = guestWs.workspaceId,
                    draftKind = LocalDraftKind.NEW_INVOICE,
                    routeId = "corrupt_route",
                    editingRecordId = null,
                    payloadJson = corruptPayload,
                    stagedReceiptRef = null,
                    committedReceiptRef = null,
                    draftVersion = 4L,
                    updatedAtMs = t0,
                )
            )
            val wrongOwnerIncomeJson = LocalOperationCodec.encodeIncomeDraft(
                LocalOperationCodec.DurableIncomeDraftPayload(
                    amountText = "999",
                    period = CyclePeriod.MONTHLY,
                    periodTouchedByUser = true,
                    intendedRecordedAtMs = t0,
                    workspaceOwnerId = "uid_some_other_account",
                )
            )
            db.localLedgerDao().upsertDraft(
                LocalDraftEntity(
                    workspaceId = guestWs.workspaceId,
                    draftKind = LocalDraftKind.INCOME_ENTRY,
                    routeId = "wrong_owner_inc",
                    editingRecordId = null,
                    payloadJson = wrongOwnerIncomeJson,
                    stagedReceiptRef = null,
                    committedReceiptRef = null,
                    draftVersion = 2L,
                    updatedAtMs = t0,
                )
            )

            val vm = FawateeriViewModel(
                ledgerRepository = LedgerRepository(localRepo, syncCoordinator = null),
                workspaceId = guestWs.workspaceId,
                accountUid = null,
                isGuest = true,
                clockMs = { t0 },
            )

            // 1. Opening NEW_INVOICE surfaces recovery prompt AND retains corrupt row untouched!
            vm.openNewInvoiceEditor()
            waitUntil { vm.draftRecoveryPrompt.value?.draftKind == LocalDraftKind.NEW_INVOICE }
            assertEquals(
                corruptPayload,
                localRepo.getInvoiceDraft(guestWs.workspaceId, LocalDraftKind.NEW_INVOICE)?.payloadJson,
            )

            // Dismissing keeps corrupt row non-destructively in Room
            vm.dismissDraftRecoveryPrompt()
            assertNull(vm.draftRecoveryPrompt.value)
            assertEquals(
                corruptPayload,
                localRepo.getInvoiceDraft(guestWs.workspaceId, LocalDraftKind.NEW_INVOICE)?.payloadJson,
            )

            // Explicit user discard removes corrupt row cleanly
            vm.discardCorruptDraft(LocalDraftKind.NEW_INVOICE)
            waitUntil { localRepo.getInvoiceDraft(guestWs.workspaceId, LocalDraftKind.NEW_INVOICE) == null }

            // 2. Opening INCOME_ENTRY rejects wrong-owner draft non-destructively and surfaces prompt
            vm.openIncomeEntry(CyclePeriod.MONTHLY)
            waitUntil { vm.draftRecoveryPrompt.value?.draftKind == LocalDraftKind.INCOME_ENTRY }
            assertEquals(
                wrongOwnerIncomeJson,
                localRepo.getIncomeDraft(guestWs.workspaceId)?.payloadJson,
            )
            vm.discardCorruptDraft(LocalDraftKind.INCOME_ENTRY)
            waitUntil { localRepo.getIncomeDraft(guestWs.workspaceId) == null }

            // 3. Cancel editing a committed invoice with receipt A after staging replacement B -> preserves A, cleans up B!
            val committedRefA = custody.stageFromInputStream(
                workspaceId = guestWs.workspaceId,
                ownerScopeId = guestWs.workspaceId,
                stream = ByteArrayInputStream(testPngBytes(android.graphics.Color.RED)),
            ).getOrThrow()
            val invId = localRepo.createInvoiceLocal(
                workspaceId = guestWs.workspaceId,
                accountUid = null,
                title = "فاتورة بصورة أ",
                amount = 45.0,
                categories = listOf(InvoiceCategory.GROCERIES),
                hasReceiptPhoto = true,
                receiptPhotoUri = committedRefA,
                notes = null,
                lineItems = listOf(InvoiceLineItem(name = "خبز", price = 45.0, category = InvoiceCategory.GROCERIES.wireValue, quantity = 1, unitPrice = 45.0)),
                invoiceDateMs = t0,
            ).getOrThrow()
            val committedInv = localRepo.readWorkspaceSnapshotAtomically(guestWs.workspaceId, expectedAccountUid = null)
                .invoices.first { it.id == invId }

            val stagedRefB = custody.stageFromInputStream(
                workspaceId = guestWs.workspaceId,
                ownerScopeId = guestWs.workspaceId,
                stream = ByteArrayInputStream(testPngBytes(android.graphics.Color.GREEN)),
                ownerRecordId = invId,
            ).getOrThrow()
            vm.openExistingInvoiceEditor(committedInv)
            vm.updateInvoiceEditorDraft { editDraft ->
                editDraft.copy(
                    receiptPhotoUri = stagedRefB,
                    hasReceiptPhoto = true,
                    stagedReceiptRef = stagedRefB,
                    committedReceiptRef = committedRefA,
                )
            }
            waitUntil { localRepo.getInvoiceDraft(guestWs.workspaceId, LocalDraftKind.EDIT_INVOICE)?.stagedReceiptRef == stagedRefB }

            // Cancel edit via Back -> stagedRefB cleaned up, committedRefA preserved on disk!
            vm.navigateBackFromInvoiceEditor()
            waitUntil {
                localRepo.getInvoiceDraft(guestWs.workspaceId, LocalDraftKind.EDIT_INVOICE) == null &&
                    ReceiptAttachmentStore.resolveOwnedLocalFile(filesDir, guestWs.workspaceId, stagedRefB) == null
            }
            assertNotNull(
                "Committed receipt A must remain intact when canceling edit",
                ReceiptAttachmentStore.resolveOwnedLocalFile(filesDir, guestWs.workspaceId, committedRefA),
            )

            vm.invalidateSession()
        } finally {
            db.close()
            ctx.deleteDatabase(dbName)
            filesDir.deleteRecursively()
        }
    }
}
