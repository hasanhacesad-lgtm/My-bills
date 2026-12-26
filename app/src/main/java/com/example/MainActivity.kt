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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.example.auth.onGoogleSignInClicked
import com.example.auth.signOutUser
import com.example.data.CyclePeriod
import com.example.data.DashboardData
import com.example.data.IncomeDeleteTarget
import com.example.data.Invoice
import com.example.data.InvoiceEditBase
import com.example.data.InvoiceSortOrder
import com.example.data.ValidatedInvoiceSnapshot
import com.example.data.local.LocalDraftKind
import com.example.data.sync.AccountSyncBadgeState
import com.example.ui.AuthenticatedRoute
import com.example.ui.DraftRecoveryPromptState
import com.example.ui.FawateeriUiState
import com.example.ui.FawateeriViewModel
import com.example.ui.GuestTransferUiState
import com.example.ui.IncomeEntryDraftState
import com.example.ui.InvoiceEditorDraftState
import com.example.ui.PendingCreateConflictUiState
import com.example.ui.PendingIncomeStatusUiState
import com.example.ui.WorkspaceRouteState
import com.example.ui.WorkspaceSessionHostViewModel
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.runningFold
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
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
    val hostViewModel: WorkspaceSessionHostViewModel = viewModel()
    LaunchedEffect(hostViewModel) {
        hostViewModel.ensureStarted()
    }

    val routeState by hostViewModel.routeState.collectAsStateWithLifecycle()
    val transferUiState by hostViewModel.transferUiState.collectAsStateWithLifecycle()
    val hasTransferableGuestData by hostViewModel.hasTransferableGuestData.collectAsStateWithLifecycle()

    when (val state = routeState) {
        WorkspaceRouteState.Loading -> {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.background),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator(
                    color = MaterialTheme.colorScheme.primary,
                    strokeWidth = 3.dp,
                    modifier = Modifier.testTag("workspace_loading_indicator"),
                )
            }
        }

        WorkspaceRouteState.WelcomeChoice -> {
            AuthScreen(
                onAuthSuccess = {},
                onContinueAsGuest = hostViewModel::continueAsGuest,
                onBeginGoogleSignInAction = hostViewModel::beginExplicitSignInAction,
                isGoogleSignInActionStillCurrent = hostViewModel::isSignInActionStillCurrent,
                onExplicitGoogleAuthSuccess = hostViewModel::onExplicitGoogleSignInSuccess,
            )
        }

        is WorkspaceRouteState.Active -> {
            key(state.sessionKey) {
                FawateeriWorkspaceShell(
                    hostViewModel = hostViewModel,
                    activeWorkspace = state,
                    hasTransferableGuestData = hasTransferableGuestData,
                )
            }
        }
    }

    GuestTransferDialogs(
        transferUiState = transferUiState,
        onConfirm = hostViewModel::confirmGuestTransfer,
        onDecline = hostViewModel::declineGuestTransfer,
        onCancel = hostViewModel::cancelGuestTransfer,
        onDismissResult = hostViewModel::dismissTransferResult,
    )
}

@Composable
private fun GuestTransferDialogs(
    transferUiState: GuestTransferUiState,
    onConfirm: () -> Unit,
    onDecline: () -> Unit,
    onCancel: () -> Unit,
    onDismissResult: () -> Unit,
) {
    when (transferUiState) {
        GuestTransferUiState.Hidden -> Unit

        is GuestTransferUiState.ConsentPrompt -> {
            AlertDialog(
                onDismissRequest = onDecline,
                title = {
                    Text(
                        text = stringResource(R.string.guest_transfer_dialog_title),
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.testTag("guest_transfer_dialog_title"),
                    )
                },
                text = {
                    Text(
                        text = stringResource(
                            R.string.guest_transfer_dialog_body,
                            transferUiState.summary.invoiceCount,
                            transferUiState.summary.incomeCount,
                            transferUiState.summary.receiptCount,
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.testTag("guest_transfer_dialog_body"),
                    )
                },
                confirmButton = {
                    Button(
                        onClick = onConfirm,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("confirm_guest_transfer_button"),
                    ) {
                        Text(text = stringResource(R.string.guest_transfer_confirm))
                    }
                },
                dismissButton = {
                    TextButton(
                        onClick = onDecline,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("decline_guest_transfer_button"),
                    ) {
                        Text(text = stringResource(R.string.guest_transfer_later))
                    }
                },
                modifier = Modifier.testTag("guest_transfer_consent_dialog"),
            )
        }

        is GuestTransferUiState.Transferring -> {
            val total = transferUiState.progress.totalItems.coerceAtLeast(1)
            val completed = transferUiState.progress.completedItems.coerceIn(0, total)
            AlertDialog(
                onDismissRequest = {},
                title = {
                    Text(
                        text = stringResource(R.string.guest_transfer_progress_title),
                        style = MaterialTheme.typography.titleMedium,
                    )
                },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        LinearProgressIndicator(
                            progress = { completed.toFloat() / total.toFloat() },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Text(
                            text = stringResource(
                                R.string.guest_transfer_progress_counts,
                                completed,
                                total,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                },
                confirmButton = {},
                dismissButton = {
                    TextButton(
                        onClick = onCancel,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("cancel_guest_transfer_button"),
                    ) {
                        Text(text = stringResource(R.string.guest_transfer_cancel))
                    }
                },
                modifier = Modifier.testTag("guest_transfer_progress_dialog"),
            )
        }

        is GuestTransferUiState.ResultBanner -> {
            AlertDialog(
                onDismissRequest = onDismissResult,
                title = {
                    Text(
                        text = stringResource(R.string.guest_transfer_result_title),
                        style = MaterialTheme.typography.titleMedium,
                    )
                },
                text = {
                    Text(
                        text = transferUiState.message,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.testTag("guest_transfer_result_message"),
                    )
                },
                confirmButton = {
                    Button(
                        onClick = onDismissResult,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("dismiss_guest_transfer_result_button"),
                    ) {
                        Text(text = stringResource(R.string.guest_transfer_ok))
                    }
                },
                modifier = Modifier.testTag("guest_transfer_result_dialog"),
            )
        }
    }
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
private fun FawateeriWorkspaceShell(
    hostViewModel: WorkspaceSessionHostViewModel,
    activeWorkspace: WorkspaceRouteState.Active,
    hasTransferableGuestData: Boolean,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val credentialManager = remember(context) { CredentialManager.create(context) }

    val sessionKey = activeWorkspace.sessionKey
    val receiptOwnerScopeId = activeWorkspace.accountUid ?: activeWorkspace.workspaceId

    // R4: Obtain a real ViewModelStore managed by hostViewModel.storeRegistry so this workspace's
    // FawateeriViewModel survives Activity rotation while immediately calling store.clear() on switch/sign-out.
    val viewModel = remember(sessionKey, hostViewModel) {
        val store: ViewModelStore = hostViewModel.storeRegistry.getOrCreate(sessionKey)
        val owner = object : ViewModelStoreOwner {
            override val viewModelStore: ViewModelStore = store
        }
        val factory = viewModelFactory {
            initializer {
                val ledgerRepository = hostViewModel.getOrCreateLedgerRepository(
                    isGuest = activeWorkspace.isGuest,
                )
                FawateeriViewModel(
                    ledgerRepository = ledgerRepository,
                    workspaceId = activeWorkspace.workspaceId,
                    accountUid = activeWorkspace.accountUid,
                    isGuest = activeWorkspace.isGuest,
                )
            }
        }
        ViewModelProvider(owner, factory)[sessionKey, FawateeriViewModel::class.java]
    }

    // Re-evaluate local day/week/month boundaries on foreground resume and local midnight rollover (A09).
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        viewModel.refreshTimeBoundary()
        if (!activeWorkspace.isGuest) {
            viewModel.retrySyncNow()
        }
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
    val syncStatus by viewModel.syncStatus.collectAsStateWithLifecycle()
    val activeRoute by viewModel.activeRoute.collectAsStateWithLifecycle()
    val invoiceEditorDraft by viewModel.invoiceEditorDraft.collectAsStateWithLifecycle()
    val incomeEntryDraft by viewModel.incomeEntryDraft.collectAsStateWithLifecycle()
    val pendingCreateConflict by viewModel.pendingCreateConflict.collectAsStateWithLifecycle()
    val pendingCreateConflictState by viewModel.pendingCreateConflictState.collectAsStateWithLifecycle()
    val pendingIncomeStatusState by viewModel.pendingIncomeStatusState.collectAsStateWithLifecycle()
    val draftRecoveryPrompt by viewModel.draftRecoveryPrompt.collectAsStateWithLifecycle()
    val hostEvent by hostViewModel.hostEvents.collectAsStateWithLifecycle()
    val snackbarHostState = remember(sessionKey) { SnackbarHostState() }

    LaunchedEffect(sessionKey, viewModel) {
        viewModel.events.collect { message ->
            snackbarHostState.showSnackbar(message)
        }
    }

    LaunchedEffect(hostEvent) {
        val msg = hostEvent ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(msg)
        hostViewModel.consumeHostEvent()
    }

    val syncStatusLabel: String? = if (activeWorkspace.isGuest) {
        null
    } else {
        when (syncStatus.badge) {
            AccountSyncBadgeState.SYNCED -> stringResource(R.string.sync_status_synced)
            AccountSyncBadgeState.SYNCING -> stringResource(R.string.sync_status_syncing)
            AccountSyncBadgeState.PENDING_OFFLINE -> syncStatus.message ?: stringResource(R.string.sync_status_pending)
            AccountSyncBadgeState.CONFLICT -> syncStatus.message ?: stringResource(R.string.sync_status_conflict)
            AccountSyncBadgeState.ERROR_RETRYABLE -> syncStatus.message ?: stringResource(R.string.sync_status_pending)
            AccountSyncBadgeState.LOCAL_ONLY_GUEST,
            AccountSyncBadgeState.PAUSED_SIGNED_OUT,
            -> null
        }
    }

    val canRetrySync = !activeWorkspace.isGuest && (
        syncStatus.pendingCount > 0 ||
            syncStatus.badge == AccountSyncBadgeState.PENDING_OFFLINE ||
            syncStatus.badge == AccountSyncBadgeState.ERROR_RETRYABLE ||
            syncStatus.badge == AccountSyncBadgeState.CONFLICT
        )

    val onSignOut: () -> Unit = {
        viewModel.invalidateSession()
        hostViewModel.prepareSignOut {
            signOutUser(credentialManager = credentialManager, scope = scope)
        }
    }

    val onSignInForSyncFromGuest: () -> Unit = {
        val actionToken = hostViewModel.beginExplicitSignInAction()
        onGoogleSignInClicked(
            context = context,
            credentialManager = credentialManager,
            onAuthSuccess = {
                hostViewModel.onExplicitGoogleSignInSuccess(actionToken)
            },
            onAuthError = { msg ->
                scope.launch { snackbarHostState.showSnackbar(msg) }
            },
            scope = scope,
            onAuthCancelled = {
                // Keep Guest mode active with zero transfer on cancellation.
            },
            isActionStillActive = {
                hostViewModel.isSignInActionStillCurrent(actionToken)
            },
        )
    }

    FawateeriAuthenticatedShellContent(
        sessionKey = sessionKey,
        userEmail = activeWorkspace.userEmail,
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
                        scope.launch {
                            // R1: Custody-checked deletion only when unreferenced in Room & outbox & transfer.
                            hostViewModel.receiptCustody.deleteIfUnreferenced(
                                workspaceId = activeWorkspace.workspaceId,
                                ownerScopeId = receiptOwnerScopeId,
                                receiptRef = oldCommittedRef,
                            )
                        }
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
                        scope.launch {
                            hostViewModel.receiptCustody.deleteIfUnreferenced(
                                workspaceId = activeWorkspace.workspaceId,
                                ownerScopeId = receiptOwnerScopeId,
                                receiptRef = committedRef,
                            )
                        }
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
        currentUserId = receiptOwnerScopeId,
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
            // R-C / R-D: ViewModel serializes draft clear + unreferenced staged receipt cleanup
            // under invoiceDraftIoMutex and never touches committedReceiptRef.
            viewModel.navigateBackFromInvoiceEditor()
        },
        onOpenConflictedSavedInvoice = { invoiceId ->
            viewModel.openConflictedSavedInvoice(invoiceId)
        },
        onRestoreOriginalPendingCreate = {
            viewModel.restoreOriginalPendingCreateDraft()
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
        onRestoreOriginalPendingIncome = {
            viewModel.restoreOriginalPendingIncomeDraft()
        },
        onDeleteIncomeTarget = { target ->
            viewModel.deleteIncome(
                incomeId = target.incomeId,
                expectedTarget = target,
            )
        },
        onStageReceiptPhoto = { uri ->
            // Invoked strictly inside Dispatchers.IO by InvoiceEditorScreen (R1).
            runBlocking {
                hostViewModel.receiptCustody.stagePickedImage(
                    context = context,
                    workspaceId = activeWorkspace.workspaceId,
                    ownerScopeId = receiptOwnerScopeId,
                    sourceUri = uri,
                    ownerRecordId = viewModel.invoiceEditorDraft.value?.editingInvoiceId,
                )
            }
        },
        onDiscardStagedReceipt = { ref ->
            scope.launch {
                hostViewModel.receiptCustody.deleteIfUnreferenced(
                    workspaceId = activeWorkspace.workspaceId,
                    ownerScopeId = receiptOwnerScopeId,
                    receiptRef = ref,
                )
            }
        },
        currentTimeMsProvider = viewModel::currentTimeMs,
        isGuestMode = activeWorkspace.isGuest,
        syncStatusLabel = syncStatusLabel,
        canRetrySync = canRetrySync,
        hasPendingGuestTransfer = !activeWorkspace.isGuest && hasTransferableGuestData,
        onSignInForSyncClick = if (activeWorkspace.isGuest) onSignInForSyncFromGuest else null,
        onRetrySyncClick = if (!activeWorkspace.isGuest) viewModel::retrySyncNow else null,
        onOpenGuestTransferClick = if (!activeWorkspace.isGuest) hostViewModel::openGuestTransferPromptIfAvailable else null,
        draftRecoveryPrompt = draftRecoveryPrompt,
        onDismissDraftRecoveryPrompt = viewModel::dismissDraftRecoveryPrompt,
        onDiscardCorruptDraft = viewModel::discardCorruptDraft,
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
    onRestoreOriginalPendingCreate: (() -> Unit)? = null,
    onOpenIncomeEntry: ((CyclePeriod) -> Unit)? = null,
    onUpdateIncomeAmount: ((String) -> Unit)? = null,
    onUpdateIncomePeriod: ((CyclePeriod) -> Unit)? = null,
    onBackFromIncomeEntry: (() -> Unit)? = null,
    onRetryPendingIncomePeriodOnly: (() -> Unit)? = null,
    onResolvePendingIncomeConflict: (() -> Unit)? = null,
    onRestoreOriginalPendingIncome: (() -> Unit)? = null,
    onDeleteIncomeTarget: ((IncomeDeleteTarget) -> Unit)? = null,
    onStageReceiptPhoto: ((Uri) -> Result<String>)? = null,
    onDiscardStagedReceipt: ((String) -> Unit)? = null,
    currentTimeMsProvider: () -> Long = { System.currentTimeMillis() },
    isGuestMode: Boolean = false,
    syncStatusLabel: String? = null,
    canRetrySync: Boolean = false,
    hasPendingGuestTransfer: Boolean = false,
    onSignInForSyncClick: (() -> Unit)? = null,
    onRetrySyncClick: (() -> Unit)? = null,
    onOpenGuestTransferClick: (() -> Unit)? = null,
    draftRecoveryPrompt: DraftRecoveryPromptState? = null,
    onDismissDraftRecoveryPrompt: (() -> Unit)? = null,
    onDiscardCorruptDraft: ((String) -> Unit)? = null,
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
                                    onRestoreOriginalDraft = if (
                                        effectiveConflictUiState.canRetryOriginalImmutable &&
                                        onRestoreOriginalPendingCreate != null
                                    ) {
                                        onRestoreOriginalPendingCreate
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
                            if (draftRecoveryPrompt != null &&
                                (draftRecoveryPrompt.draftKind == LocalDraftKind.NEW_INVOICE ||
                                    draftRecoveryPrompt.draftKind == LocalDraftKind.EDIT_INVOICE) &&
                                onDismissDraftRecoveryPrompt != null &&
                                onDiscardCorruptDraft != null
                            ) {
                                DraftRecoveryBanner(
                                    prompt = draftRecoveryPrompt,
                                    onDismiss = onDismissDraftRecoveryPrompt,
                                    onDiscard = { onDiscardCorruptDraft(draftRecoveryPrompt.draftKind) },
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
                                if (draftRecoveryPrompt != null &&
                                    draftRecoveryPrompt.draftKind == LocalDraftKind.INCOME_ENTRY &&
                                    onDismissDraftRecoveryPrompt != null &&
                                    onDiscardCorruptDraft != null
                                ) {
                                    DraftRecoveryBanner(
                                        prompt = draftRecoveryPrompt,
                                        onDismiss = onDismissDraftRecoveryPrompt,
                                        onDiscard = { onDiscardCorruptDraft(draftRecoveryPrompt.draftKind) },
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
                                    onRestoreOriginalIncome = onRestoreOriginalPendingIncome,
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
                                                    isGuestMode = isGuestMode,
                                                    syncStatusLabel = syncStatusLabel,
                                                    canRetrySync = canRetrySync,
                                                    hasPendingGuestTransfer = hasPendingGuestTransfer,
                                                    onSignInForSyncClick = onSignInForSyncClick,
                                                    onRetrySyncClick = onRetrySyncClick,
                                                    onOpenGuestTransferClick = onOpenGuestTransferClick,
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
    onRestoreOriginalDraft: (() -> Unit)? = null,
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
                if (onRestoreOriginalDraft != null) {
                    TextButton(
                        onClick = onRestoreOriginalDraft,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("restore_original_invoice_draft_button"),
                    ) {
                        Text(
                            text = stringResource(R.string.conflict_restore_original_invoice),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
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

@Composable
private fun DraftRecoveryBanner(
    prompt: DraftRecoveryPromptState,
    onDismiss: () -> Unit,
    onDiscard: () -> Unit,
) {
    val extras = FawateeriThemeExtras.colors
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = extras.surfaceElevated,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 6.dp)
            .testTag("draft_recovery_banner"),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = prompt.message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.testTag("draft_recovery_banner_text"),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(
                    onClick = onDismiss,
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("draft_recovery_dismiss_button"),
                ) {
                    Text(
                        text = "تجاهل",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
                TextButton(
                    onClick = onDiscard,
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("draft_recovery_discard_button"),
                ) {
                    Text(
                        text = "حذف المسودة",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        }
    }
}
