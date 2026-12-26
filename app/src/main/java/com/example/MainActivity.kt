package com.example

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.credentials.CredentialManager
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.example.auth.authStateFlow
import com.example.auth.signOutUser
import com.example.data.CyclePeriod
import com.example.data.DashboardData
import com.example.data.FawateeriRepository
import com.example.data.IncomeDeleteTarget
import com.example.data.Invoice
import com.example.data.InvoiceEditBase
import com.example.data.InvoiceSortOrder
import com.example.data.ReceiptAttachmentStore
import com.example.data.ValidatedInvoiceSnapshot
import com.example.ui.AuthenticatedRoute
import com.example.ui.FawateeriUiState
import com.example.ui.FawateeriViewModel
import com.example.ui.IncomeEntryDraftState
import com.example.ui.InvoiceEditorDraftState
import com.example.ui.PendingCreateConflictUiState
import com.example.ui.PendingIncomeStatusUiState
import com.example.ui.components.FloatingCapsuleBottomBar
import com.example.ui.components.MainTab
import com.example.ui.components.StitchIcons
import com.example.ui.screens.AnalyticsScreen
import com.example.ui.screens.AuthScreen
import com.example.ui.screens.HomeScreen
import com.example.ui.screens.IncomeEntryScreen
import com.example.ui.screens.InvoiceEditorScreen
import com.example.ui.theme.FawateeriTheme
import com.example.ui.theme.FawateeriThemeExtras
import com.google.firebase.Firebase
import com.google.firebase.auth.auth
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.runningFold
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(
                AndroidColor.TRANSPARENT,
                AndroidColor.TRANSPARENT,
            ),
            navigationBarStyle = SystemBarStyle.light(
                AndroidColor.TRANSPARENT,
                AndroidColor.TRANSPARENT,
            ),
        )
        setContent {
            FawateeriTheme {
                FawateeriRoot()
            }
        }
    }
}

internal data class AuthIdentity(
    val uid: String,
    val email: String?,
)

internal data class AuthSessionSnapshot(
    val identity: AuthIdentity?,
    val epoch: Long,
) {
    val sessionKey: String?
        get() = identity?.let { "${it.uid}_$epoch" }
}

/**
 * Pure Flow-based auth session epoch operator (A12).
 * Increments [AuthSessionSnapshot.epoch] atomically on EVERY UID transition — including
 * rapid same-frame `A -> null -> A` or `A -> B` transitions — without relying on Compose SideEffect.
 */
internal fun authSessionEpochFlow(
    authIdentityFlow: Flow<AuthIdentity?>,
    initialIdentity: AuthIdentity?,
    initialEpoch: Long = 1L,
): Flow<AuthSessionSnapshot> {
    val seed = AuthSessionSnapshot(identity = initialIdentity, epoch = initialEpoch)
    return authIdentityFlow.runningFold(seed) { prev, next ->
        val nextEpoch = if (next?.uid != prev.identity?.uid) prev.epoch + 1L else prev.epoch
        AuthSessionSnapshot(identity = next, epoch = nextEpoch)
    }
}

internal sealed interface AppScreen {
    data class Main(val tab: MainTab) : AppScreen
    data class InvoiceEditor(
        val initialInvoice: Invoice?,
        val editBase: InvoiceEditBase? = initialInvoice?.toEditBase(),
        val sessionNonce: Long = System.nanoTime(),
    ) : AppScreen
    data object IncomeEntry : AppScreen
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

@Composable
private fun FawateeriRoot() {
    val auth = Firebase.auth
    val initialIdentity = remember(auth) {
        auth.currentUser?.let { AuthIdentity(uid = it.uid, email = it.email) }
    }
    val authIdentityFlow = remember(auth) {
        auth.authStateFlow().map { user ->
            user?.let { AuthIdentity(uid = it.uid, email = it.email) }
        }
    }
    FawateeriSessionRoot(
        authIdentityFlow = authIdentityFlow,
        initialIdentity = initialIdentity,
        unauthenticatedContent = { AuthScreen(onAuthSuccess = {}) },
        authenticatedContent = { sessionKey, identity ->
            FawateeriAuthenticatedShell(
                sessionKey = sessionKey,
                currentUserId = identity.uid,
                userEmail = identity.email,
            )
        },
    )
}

@Composable
internal fun FawateeriSessionRoot(
    authIdentityFlow: Flow<AuthIdentity?>,
    initialIdentity: AuthIdentity?,
    unauthenticatedContent: @Composable () -> Unit,
    authenticatedContent: @Composable (sessionKey: String, identity: AuthIdentity) -> Unit,
) {
    // Save epoch + last UID across Activity recreation (rotation) so the SAME auth session
    // keeps its exact sessionKey and ViewModel, while any live UID transition increments epoch immediately.
    var savedEpoch by rememberSaveable { mutableLongStateOf(1L) }
    var savedUid by rememberSaveable { mutableStateOf(initialIdentity?.uid) }

    val seedEpoch = remember {
        if (initialIdentity?.uid != savedUid) {
            savedEpoch + 1L
        } else {
            savedEpoch
        }
    }
    val epochFlow = remember(authIdentityFlow, seedEpoch) {
        authSessionEpochFlow(
            authIdentityFlow = authIdentityFlow,
            initialIdentity = initialIdentity,
            initialEpoch = seedEpoch,
        )
    }
    val snapshot by epochFlow.collectAsStateWithLifecycle(
        initialValue = AuthSessionSnapshot(identity = initialIdentity, epoch = seedEpoch),
    )

    LaunchedEffect(snapshot.epoch, snapshot.identity?.uid) {
        savedEpoch = snapshot.epoch
        savedUid = snapshot.identity?.uid
    }

    val identity = snapshot.identity
    val sessionKey = snapshot.sessionKey
    if (identity == null || sessionKey == null) {
        unauthenticatedContent()
    } else {
        key(sessionKey) {
            authenticatedContent(sessionKey, identity)
        }
    }
}

@Composable
private fun FawateeriAuthenticatedShell(
    sessionKey: String,
    currentUserId: String,
    userEmail: String?,
) {
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    val scope = rememberCoroutineScope()
    val credentialManager = remember(context) { CredentialManager.create(context) }

    val viewModel: FawateeriViewModel = viewModel(
        key = sessionKey,
        factory = viewModelFactory {
            initializer {
                val app = checkNotNull(this[APPLICATION_KEY]) {
                    "APPLICATION_KEY missing from CreationExtras"
                }
                val databaseId = app.getString(R.string.firestore_database_id)
                val db = FirebaseFirestore.getInstance(databaseId)
                FawateeriViewModel(FawateeriRepository(db), currentUserId)
            }
        },
    )

    // Invalidate & cancel session resources immediately on sign-out or account switch,
    // while keeping ViewModel alive across Activity configuration changes.
    DisposableEffect(sessionKey, viewModel) {
        onDispose {
            if (activity?.isChangingConfigurations != true) {
                viewModel.invalidateSession()
            }
        }
    }

    // Re-evaluate local day/week/month boundaries on foreground resume and local midnight rollover (A09).
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        viewModel.refreshTimeBoundary()
    }
    LaunchedEffect(sessionKey, viewModel) {
        while (true) {
            val waitMs = viewModel.millisUntilNextLocalMidnight()
            delay(waitMs)
            viewModel.refreshTimeBoundary()
        }
    }

    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val isSaving by viewModel.isSaving.collectAsStateWithLifecycle()
    val activeRoute by viewModel.activeRoute.collectAsStateWithLifecycle()
    val invoiceEditorDraft by viewModel.invoiceEditorDraft.collectAsStateWithLifecycle()
    val incomeEntryDraft by viewModel.incomeEntryDraft.collectAsStateWithLifecycle()
    val pendingCreateConflict by viewModel.pendingCreateConflict.collectAsStateWithLifecycle()
    val pendingCreateConflictState by viewModel.pendingCreateConflictState.collectAsStateWithLifecycle()
    val pendingIncomeStatusState by viewModel.pendingIncomeStatusState.collectAsStateWithLifecycle()
    val snackbarHostState = remember(sessionKey) { SnackbarHostState() }

    LaunchedEffect(sessionKey, viewModel) {
        viewModel.events.collect { message ->
            snackbarHostState.showSnackbar(message)
        }
    }

    val onSignOut: () -> Unit = {
        viewModel.invalidateSession()
        signOutUser(credentialManager = credentialManager, scope = scope)
    }

    FawateeriAuthenticatedShellContent(
        sessionKey = sessionKey,
        userEmail = userEmail,
        uiState = uiState,
        isSaving = isSaving,
        pendingCreateConflict = pendingCreateConflict,
        snackbarHostState = snackbarHostState,
        onRetry = viewModel::retry,
        onSignOut = onSignOut,
        onSearchQueryChanged = viewModel::onSearchQueryChanged,
        onPeriodSelected = viewModel::onPeriodSelected,
        onSortOrderChanged = viewModel::onSortOrderChanged,
        onBeginNewInvoiceSession = viewModel::beginNewInvoiceSession,
        onClearPendingCreateSession = viewModel::clearPendingCreateSession,
        onResolvePendingCreateConflict = {
            viewModel.resolvePendingCreateConflictAsNewInvoice()
        },
        onSaveInvoice = { editingId, snapshot, editBase, onComplete ->
            val activeDraft = viewModel.invoiceEditorDraft.value
            viewModel.saveInvoice(
                editingInvoiceId = editingId,
                title = snapshot.title,
                amount = snapshot.amount,
                categories = snapshot.categories,
                hasReceiptPhoto = snapshot.hasReceiptPhoto,
                receiptPhotoUri = snapshot.receiptPhotoUri,
                notes = snapshot.notes,
                lineItems = snapshot.lineItems,
                invoiceDateMs = snapshot.invoiceDateMs,
                currencyCode = snapshot.currencyCode,
                customCurrencyLabel = snapshot.customCurrencyLabel,
                editBase = editBase,
                routeOwnerId = activeDraft?.editorRouteId,
                submittedDraftVersion = activeDraft?.draftVersion ?: 0L,
                onCommittedReceiptCleanup = { oldCommittedRef, newCommittedRef ->
                    if (!oldCommittedRef.isNullOrBlank() && oldCommittedRef != newCommittedRef) {
                        ReceiptAttachmentStore.deleteLocalReceiptIfOwned(
                            filesDir = context.filesDir,
                            uid = currentUserId,
                            rawRef = oldCommittedRef,
                        )
                    }
                },
                onComplete = onComplete,
            )
        },
        onDeleteInvoice = { invoiceId, editBase, onComplete ->
            val activeDraft = viewModel.invoiceEditorDraft.value
            viewModel.deleteInvoice(
                invoiceId = invoiceId,
                editBase = editBase,
                routeOwnerId = activeDraft?.editorRouteId,
                submittedDraftVersion = activeDraft?.draftVersion ?: 0L,
                onDeletedReceiptCleanup = { committedRef ->
                    if (!committedRef.isNullOrBlank()) {
                        ReceiptAttachmentStore.deleteLocalReceiptIfOwned(
                            filesDir = context.filesDir,
                            uid = currentUserId,
                            rawRef = committedRef,
                        )
                    }
                },
                onComplete = onComplete,
            )
        },
        onSaveIncome = { amount, periodType, cycleLabel, cycleStartLabel, source, onComplete ->
            val activeIncomeDraft = viewModel.incomeEntryDraft.value
            viewModel.saveIncome(
                amount = amount,
                periodType = periodType,
                cycleLabel = cycleLabel,
                cycleStartLabel = cycleStartLabel,
                source = source,
                recordedAtMs = activeIncomeDraft.intendedRecordedAtMs,
                routeOwnerId = activeIncomeDraft.incomeRouteId,
                submittedDraftVersion = activeIncomeDraft.draftVersion,
                onComplete = onComplete,
            )
        },
        onDeleteIncome = { incomeId ->
            viewModel.deleteIncome(incomeId = incomeId)
        },
        currentUserId = currentUserId,
        externalRoute = activeRoute,
        externalInvoiceDraft = invoiceEditorDraft,
        externalIncomeDraft = incomeEntryDraft,
        pendingCreateConflictState = pendingCreateConflictState,
        pendingIncomeStatusState = pendingIncomeStatusState,
        onSelectMainTab = viewModel::selectMainTab,
        onOpenNewInvoice = viewModel::openNewInvoiceEditor,
        onOpenExistingInvoice = viewModel::openExistingInvoiceEditor,
        onUpdateInvoiceDraft = { routeId, transform ->
            viewModel.updateInvoiceEditorDraft(expectedRouteId = routeId, transform = transform)
        },
        onBackFromInvoiceEditor = {
            val draft = viewModel.invoiceEditorDraft.value
            val hasPendingCreate = viewModel.currentPendingCreateOperation() != null
            if (draft != null && !hasPendingCreate) {
                val staged = draft.stagedReceiptRef
                if (!staged.isNullOrBlank() && staged != draft.committedReceiptRef) {
                    ReceiptAttachmentStore.deleteLocalReceiptIfOwned(
                        filesDir = context.filesDir,
                        uid = currentUserId,
                        rawRef = staged,
                    )
                }
            }
            viewModel.navigateBackFromInvoiceEditor()
        },
        onOpenConflictedSavedInvoice = { invoiceId ->
            viewModel.openConflictedSavedInvoice(invoiceId)
        },
        onOpenIncomeEntry = viewModel::openIncomeEntry,
        onUpdateIncomeAmount = viewModel::updateIncomeDraftAmount,
        onUpdateIncomePeriod = viewModel::updateIncomeDraftPeriod,
        onBackFromIncomeEntry = viewModel::navigateBackFromIncomeEntry,
        onRetryPendingIncomePeriodOnly = {
            viewModel.retryPendingIncomePreferenceOnly()
        },
        onResolvePendingIncomeConflict = {
            viewModel.resolvePendingIncomeConflictAsNew()
        },
        onDeleteIncomeTarget = { target ->
            viewModel.deleteIncome(
                incomeId = target.incomeId,
                expectedTarget = target,
            )
        },
        onStageReceiptPhoto = { uri ->
            ReceiptAttachmentStore.stagePickedImage(context, currentUserId, uri)
        },
        onDiscardStagedReceipt = { ref ->
            ReceiptAttachmentStore.deleteLocalReceiptIfOwned(context.filesDir, currentUserId, ref)
        },
        currentTimeMsProvider = viewModel::currentTimeMs,
    )
}

@Composable
internal fun FawateeriAuthenticatedShellContent(
    sessionKey: String,
    userEmail: String?,
    uiState: FawateeriUiState,
    isSaving: Boolean,
    pendingCreateConflict: String?,
    snackbarHostState: SnackbarHostState,
    onRetry: () -> Unit,
    onSignOut: () -> Unit,
    onSearchQueryChanged: (String) -> Unit,
    onPeriodSelected: (CyclePeriod) -> Unit,
    onSortOrderChanged: (InvoiceSortOrder) -> Unit,
    onBeginNewInvoiceSession: () -> Unit,
    onClearPendingCreateSession: () -> Unit,
    onResolvePendingCreateConflict: () -> Unit,
    onSaveInvoice: (
        editingInvoiceId: String?,
        snapshot: ValidatedInvoiceSnapshot,
        editBase: InvoiceEditBase?,
        onComplete: () -> Unit,
    ) -> Unit,
    onDeleteInvoice: (
        invoiceId: String,
        editBase: InvoiceEditBase?,
        onComplete: () -> Unit,
    ) -> Unit,
    onSaveIncome: (
        amount: Double,
        periodType: CyclePeriod,
        cycleLabel: String,
        cycleStartLabel: String,
        source: String?,
        onComplete: () -> Unit,
    ) -> Unit,
    onDeleteIncome: (String) -> Unit,
    currentUserId: String? = null,
    externalRoute: AuthenticatedRoute? = null,
    externalInvoiceDraft: InvoiceEditorDraftState? = null,
    externalIncomeDraft: IncomeEntryDraftState? = null,
    pendingCreateConflictState: PendingCreateConflictUiState? = null,
    pendingIncomeStatusState: PendingIncomeStatusUiState? = null,
    onSelectMainTab: ((MainTab) -> Unit)? = null,
    onOpenNewInvoice: (() -> Unit)? = null,
    onOpenExistingInvoice: ((Invoice) -> Unit)? = null,
    onUpdateInvoiceDraft: ((String, (InvoiceEditorDraftState) -> InvoiceEditorDraftState) -> Unit)? = null,
    onBackFromInvoiceEditor: (() -> Unit)? = null,
    onOpenConflictedSavedInvoice: ((String?) -> Unit)? = null,
    onOpenIncomeEntry: ((CyclePeriod) -> Unit)? = null,
    onUpdateIncomeAmount: ((String) -> Unit)? = null,
    onUpdateIncomePeriod: ((CyclePeriod) -> Unit)? = null,
    onBackFromIncomeEntry: (() -> Unit)? = null,
    onRetryPendingIncomePeriodOnly: (() -> Unit)? = null,
    onResolvePendingIncomeConflict: (() -> Unit)? = null,
    onDeleteIncomeTarget: ((IncomeDeleteTarget) -> Unit)? = null,
    onStageReceiptPhoto: ((Uri) -> Result<String>)? = null,
    onDiscardStagedReceipt: ((String) -> Unit)? = null,
    currentTimeMsProvider: () -> Long = { System.currentTimeMillis() },
) {
    val extras = FawateeriThemeExtras.colors
    val useExternalNavigation = externalRoute != null

    var localScreen by remember(sessionKey) {
        mutableStateOf<AppScreen>(AppScreen.Main(MainTab.INVOICES))
    }
    var lastVerifiedDashboardData by remember(sessionKey) {
        mutableStateOf<DashboardData?>(null)
    }
    if (uiState is FawateeriUiState.Success) {
        lastVerifiedDashboardData = uiState.data
    }

    // Prevent any stale completion callback from an older auth session navigating a new session.
    val sessionActiveRef = remember(sessionKey) { AtomicBoolean(true) }
    DisposableEffect(sessionKey) {
        onDispose { sessionActiveRef.set(false) }
    }

    val effectiveScreen: AppScreen = if (useExternalNavigation) {
        when (val route = externalRoute!!) {
            is AuthenticatedRoute.Main -> AppScreen.Main(route.tab)
            is AuthenticatedRoute.InvoiceEditor -> AppScreen.InvoiceEditor(
                initialInvoice = externalInvoiceDraft?.initialInvoice,
                editBase = externalInvoiceDraft?.editBase,
                sessionNonce = 0L,
            )
            is AuthenticatedRoute.IncomeEntry -> AppScreen.IncomeEntry
        }
    } else {
        localScreen
    }

    val effectiveConflictUiState: PendingCreateConflictUiState? = pendingCreateConflictState
        ?: pendingCreateConflict?.let { PendingCreateConflictUiState(message = it) }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        snackbarHost = {
            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier.padding(bottom = if (effectiveScreen is AppScreen.Main) 88.dp else 16.dp),
            )
        },
    ) { innerPadding ->
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .padding(innerPadding)
                .statusBarsPadding(),
        ) {
            val isExpanded = maxWidth >= 600.dp

            when (val screen = effectiveScreen) {
                is AppScreen.InvoiceEditor -> {
                    val capturedBase = externalInvoiceDraft?.editBase ?: screen.editBase
                    val editorRouteId = externalInvoiceDraft?.editorRouteId
                    val editorSessionKey = editorRouteId
                        ?: "${sessionKey}_${capturedBase?.invoiceId ?: "new"}_${screen.sessionNonce}"
                    val syncStatusText = when (uiState) {
                        is FawateeriUiState.Error -> "تعذر التحديث"
                        is FawateeriUiState.Loading -> "جارٍ المزامنة…"
                        is FawateeriUiState.Success -> if (uiState.isStaleUpdating) {
                            uiState.syncStatusMessage ?: FawateeriUiState.DEFAULT_STALE_SYNC_MESSAGE
                        } else {
                            null
                        }
                    }

                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.TopCenter,
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .widthIn(max = 600.dp)
                                .fillMaxHeight(),
                        ) {
                            if (effectiveConflictUiState != null && capturedBase == null) {
                                PendingCreateConflictBanner(
                                    conflict = effectiveConflictUiState,
                                    onOpenSavedInvoice = if (
                                        effectiveConflictUiState.confirmedExistingInvoiceId != null &&
                                        onOpenConflictedSavedInvoice != null
                                    ) {
                                        {
                                            onOpenConflictedSavedInvoice(
                                                effectiveConflictUiState.confirmedExistingInvoiceId
                                            )
                                        }
                                    } else {
                                        null
                                    },
                                    onStartNewInvoice = onResolvePendingCreateConflict,
                                )
                            } else if (syncStatusText != null) {
                                CompactSyncStatusBanner(
                                    message = syncStatusText,
                                    onRetry = onRetry,
                                )
                            }

                            key(editorSessionKey) {
                                InvoiceEditorScreen(
                                    editingInvoice = externalInvoiceDraft?.initialInvoice ?: screen.initialInvoice,
                                    capturedEditBase = capturedBase,
                                    editorSessionKey = editorSessionKey,
                                    isSaving = isSaving,
                                    onBack = {
                                        if (useExternalNavigation && onBackFromInvoiceEditor != null) {
                                            onBackFromInvoiceEditor()
                                        } else {
                                            if (capturedBase == null) {
                                                onClearPendingCreateSession()
                                            }
                                            localScreen = AppScreen.Main(MainTab.INVOICES)
                                        }
                                    },
                                    onSave = { id, snapshot ->
                                        onSaveInvoice(
                                            capturedBase?.invoiceId ?: id,
                                            snapshot,
                                            capturedBase,
                                        ) {
                                            if (!useExternalNavigation && sessionActiveRef.get()) {
                                                localScreen = AppScreen.Main(MainTab.INVOICES)
                                            }
                                        }
                                    },
                                    onDelete = { id ->
                                        onDeleteInvoice(
                                            capturedBase?.invoiceId ?: id,
                                            capturedBase,
                                        ) {
                                            if (!useExternalNavigation && sessionActiveRef.get()) {
                                                localScreen = AppScreen.Main(MainTab.INVOICES)
                                            }
                                        }
                                    },
                                    modifier = Modifier.weight(1f),
                                    externalDraft = externalInvoiceDraft,
                                    onDraftChanged = if (editorRouteId != null && onUpdateInvoiceDraft != null) {
                                        { transform -> onUpdateInvoiceDraft(editorRouteId, transform) }
                                    } else {
                                        null
                                    },
                                    currentUid = currentUserId,
                                    currentTimeMsProvider = currentTimeMsProvider,
                                    onStageReceiptPhoto = onStageReceiptPhoto,
                                    onDiscardStagedReceipt = onDiscardStagedReceipt,
                                )
                            }
                        }
                    }
                }

                AppScreen.IncomeEntry -> {
                    val activeData = (uiState as? FawateeriUiState.Success)?.data ?: lastVerifiedDashboardData
                    if (activeData == null) {
                        DashboardUnavailableState(
                            uiState = uiState,
                            onRetry = onRetry,
                            onSignOut = onSignOut,
                        )
                    } else {
                        val syncStatusText = when (uiState) {
                            is FawateeriUiState.Error -> "تعذر التحديث"
                            is FawateeriUiState.Loading -> "جارٍ المزامنة…"
                            is FawateeriUiState.Success -> if (uiState.isStaleUpdating) {
                                uiState.syncStatusMessage ?: FawateeriUiState.DEFAULT_STALE_SYNC_MESSAGE
                            } else {
                                null
                            }
                        }
                        Box(
                            modifier = Modifier.fillMaxSize(),
                            contentAlignment = Alignment.TopCenter,
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .widthIn(max = 600.dp)
                                    .fillMaxHeight(),
                            ) {
                                if (syncStatusText != null) {
                                    CompactSyncStatusBanner(
                                        message = syncStatusText,
                                        onRetry = onRetry,
                                    )
                                }
                                IncomeEntryScreen(
                                    initialPeriod = activeData.selectedPeriod,
                                    todayExpensesMinor = activeData.todayExpensesMinor,
                                    weekExpensesMinor = activeData.weekExpensesMinor,
                                    monthExpensesMinor = activeData.monthExpensesMinor,
                                    recentIncomes = activeData.allIncomes.reversed(),
                                    isSaving = isSaving,
                                    onBack = {
                                        if (useExternalNavigation && onBackFromIncomeEntry != null) {
                                            onBackFromIncomeEntry()
                                        } else {
                                            localScreen = AppScreen.Main(MainTab.INVOICES)
                                        }
                                    },
                                    onSaveIncome = { amount, periodType, cycleLabel, cycleStartLabel, source ->
                                        onSaveIncome(
                                            amount,
                                            periodType,
                                            cycleLabel,
                                            cycleStartLabel,
                                            source,
                                        ) {
                                            if (!useExternalNavigation && sessionActiveRef.get()) {
                                                localScreen = AppScreen.Main(MainTab.INVOICES)
                                            }
                                        }
                                    },
                                    onDeleteIncome = onDeleteIncome,
                                    modifier = Modifier.weight(1f),
                                    externalDraft = externalIncomeDraft,
                                    pendingIncomeStatus = pendingIncomeStatusState,
                                    onAmountChanged = onUpdateIncomeAmount,
                                    onPeriodChanged = onUpdateIncomePeriod,
                                    onRetryPeriodOnly = onRetryPendingIncomePeriodOnly,
                                    onResolveConflictAsNew = onResolvePendingIncomeConflict,
                                    onDeleteIncomeTarget = onDeleteIncomeTarget,
                                    currentTimeMsProvider = currentTimeMsProvider,
                                )
                            }
                        }
                    }
                }

                is AppScreen.Main -> {
                    when (val state = uiState) {
                        FawateeriUiState.Loading,
                        is FawateeriUiState.Error -> {
                            DashboardUnavailableState(
                                uiState = state,
                                onRetry = onRetry,
                                onSignOut = onSignOut,
                            )
                        }

                        is FawateeriUiState.Success -> {
                            val data = state.data

                            Row(modifier = Modifier.fillMaxSize()) {
                                // Adaptive NavigationRail for expanded tablet/foldable screens
                                if (isExpanded) {
                                    NavigationRail(
                                        containerColor = extras.navSurface,
                                        contentColor = extras.surfacePure,
                                        header = {
                                            Spacer(modifier = Modifier.height(12.dp))
                                            FloatingActionButton(
                                                onClick = {
                                                    if (useExternalNavigation && onOpenNewInvoice != null) {
                                                        onOpenNewInvoice()
                                                    } else {
                                                        onBeginNewInvoiceSession()
                                                        localScreen = AppScreen.InvoiceEditor(initialInvoice = null)
                                                    }
                                                },
                                                shape = CircleShape,
                                                containerColor = MaterialTheme.colorScheme.primary,
                                                contentColor = extras.surfacePure,
                                                modifier = Modifier.testTag("rail_add_invoice_fab"),
                                            ) {
                                                Icon(
                                                    imageVector = StitchIcons.Add,
                                                    contentDescription = stringResource(R.string.nav_add_invoice_cd),
                                                )
                                            }
                                            Spacer(modifier = Modifier.height(16.dp))
                                        },
                                        modifier = Modifier.fillMaxHeight(),
                                    ) {
                                        NavigationRailItem(
                                            selected = screen.tab == MainTab.INVOICES,
                                            onClick = {
                                                if (useExternalNavigation && onSelectMainTab != null) {
                                                    onSelectMainTab(MainTab.INVOICES)
                                                } else {
                                                    localScreen = AppScreen.Main(MainTab.INVOICES)
                                                }
                                            },
                                            icon = {
                                                Icon(
                                                    imageVector = StitchIcons.ReceiptLong,
                                                    contentDescription = stringResource(R.string.nav_invoices_cd),
                                                    modifier = Modifier.size(22.dp),
                                                )
                                            },
                                            label = { Text(stringResource(R.string.nav_invoices_cd)) },
                                            colors = NavigationRailItemDefaults.colors(
                                                selectedIconColor = extras.surfacePure,
                                                selectedTextColor = extras.surfacePure,
                                                indicatorColor = MaterialTheme.colorScheme.primary,
                                                unselectedIconColor = extras.muted,
                                                unselectedTextColor = extras.muted,
                                            ),
                                        )
                                        NavigationRailItem(
                                            selected = screen.tab == MainTab.ANALYTICS,
                                            onClick = {
                                                if (useExternalNavigation && onSelectMainTab != null) {
                                                    onSelectMainTab(MainTab.ANALYTICS)
                                                } else {
                                                    localScreen = AppScreen.Main(MainTab.ANALYTICS)
                                                }
                                            },
                                            icon = {
                                                Icon(
                                                    imageVector = StitchIcons.BarChart,
                                                    contentDescription = stringResource(R.string.nav_analytics_cd),
                                                    modifier = Modifier.size(22.dp),
                                                )
                                            },
                                            label = { Text(stringResource(R.string.nav_analytics_cd)) },
                                            colors = NavigationRailItemDefaults.colors(
                                                selectedIconColor = extras.surfacePure,
                                                selectedTextColor = extras.surfacePure,
                                                indicatorColor = MaterialTheme.colorScheme.primary,
                                                unselectedIconColor = extras.muted,
                                                unselectedTextColor = extras.muted,
                                            ),
                                        )
                                    }
                                }

                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .fillMaxHeight(),
                                    contentAlignment = Alignment.TopCenter,
                                ) {
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .widthIn(max = 600.dp)
                                            .fillMaxHeight(),
                                    ) {
                                        if (state.isStaleUpdating) {
                                            CompactSyncStatusBanner(
                                                message = state.syncStatusMessage
                                                    ?: FawateeriUiState.DEFAULT_STALE_SYNC_MESSAGE,
                                                onRetry = onRetry,
                                            )
                                        }

                                        Box(
                                            modifier = Modifier
                                                .weight(1f)
                                                .fillMaxWidth(),
                                        ) {
                                            when (screen.tab) {
                                                MainTab.INVOICES -> HomeScreen(
                                                    data = data,
                                                    userEmail = userEmail,
                                                    onSearchQueryChanged = onSearchQueryChanged,
                                                    onPeriodSelected = onPeriodSelected,
                                                    onSortOrderChanged = onSortOrderChanged,
                                                    onInvoiceClick = { invoice ->
                                                        if (useExternalNavigation && onOpenExistingInvoice != null) {
                                                            onOpenExistingInvoice(invoice)
                                                        } else {
                                                            localScreen = AppScreen.InvoiceEditor(
                                                                initialInvoice = invoice,
                                                                editBase = invoice.toEditBase(),
                                                            )
                                                        }
                                                    },
                                                    onAddIncomeClick = {
                                                        if (useExternalNavigation && onOpenIncomeEntry != null) {
                                                            onOpenIncomeEntry(data.selectedPeriod)
                                                        } else {
                                                            localScreen = AppScreen.IncomeEntry
                                                        }
                                                    },
                                                    onSignOutClick = onSignOut,
                                                )

                                                MainTab.ANALYTICS -> AnalyticsScreen(
                                                    data = data,
                                                    onPeriodSelected = onPeriodSelected,
                                                    onBackToInvoices = {
                                                        if (useExternalNavigation && onSelectMainTab != null) {
                                                            onSelectMainTab(MainTab.INVOICES)
                                                        } else {
                                                            localScreen = AppScreen.Main(MainTab.INVOICES)
                                                        }
                                                    },
                                                )
                                            }

                                            if (!isExpanded) {
                                                FloatingCapsuleBottomBar(
                                                    selectedTab = screen.tab,
                                                    onSelectTab = { nextTab ->
                                                        if (useExternalNavigation && onSelectMainTab != null) {
                                                            onSelectMainTab(nextTab)
                                                        } else {
                                                            localScreen = AppScreen.Main(nextTab)
                                                        }
                                                    },
                                                    onAddInvoiceClick = {
                                                        if (useExternalNavigation && onOpenNewInvoice != null) {
                                                            onOpenNewInvoice()
                                                        } else {
                                                            onBeginNewInvoiceSession()
                                                            localScreen = AppScreen.InvoiceEditor(initialInvoice = null)
                                                        }
                                                    },
                                                    modifier = Modifier.align(Alignment.BottomCenter),
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DashboardUnavailableState(
    uiState: FawateeriUiState,
    onRetry: () -> Unit,
    onSignOut: () -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            when (uiState) {
                FawateeriUiState.Loading -> {
                    CircularProgressIndicator(
                        color = MaterialTheme.colorScheme.primary,
                        strokeWidth = 3.dp,
                        modifier = Modifier.testTag("loading_progress_indicator"),
                    )
                    Text(
                        text = "جارٍ التحقق من أحدث البيانات…",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("loading_status_message"),
                    )
                }
                is FawateeriUiState.Error -> {
                    Text(
                        text = uiState.message,
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.testTag("error_state_message"),
                    )
                }
                is FawateeriUiState.Success -> Unit
            }
            Button(
                onClick = onRetry,
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .testTag("error_retry_button"),
            ) {
                Text(text = stringResource(R.string.error_retry))
            }
            TextButton(
                onClick = onSignOut,
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .testTag("error_sign_out_button"),
            ) {
                Text(text = stringResource(R.string.account_sign_out))
            }
        }
    }
}

@Composable
private fun CompactSyncStatusBanner(
    message: String,
    onRetry: () -> Unit,
) {
    val extras = FawateeriThemeExtras.colors
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = extras.surfaceElevated,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 6.dp)
            .testTag("sync_status_banner"),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f)
                    .testTag("sync_status_banner_text"),
            )
            TextButton(
                onClick = onRetry,
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .testTag("sync_banner_retry_button"),
            ) {
                Text(
                    text = stringResource(R.string.error_retry),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}

@Composable
private fun PendingCreateConflictBanner(
    conflict: PendingCreateConflictUiState,
    onOpenSavedInvoice: (() -> Unit)?,
    onStartNewInvoice: () -> Unit,
) {
    val extras = FawateeriThemeExtras.colors
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = extras.surfaceElevated,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 6.dp)
            .testTag("pending_create_conflict_banner"),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = conflict.message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.testTag("pending_create_conflict_text"),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (onOpenSavedInvoice != null) {
                    TextButton(
                        onClick = onOpenSavedInvoice,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("open_saved_conflict_invoice_button"),
                    ) {
                        Text(
                            text = stringResource(R.string.conflict_open_saved_invoice),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
                TextButton(
                    onClick = onStartNewInvoice,
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("resolve_create_conflict_button"),
                ) {
                    Text(
                        text = stringResource(R.string.conflict_start_new_invoice),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        }
    }
}
