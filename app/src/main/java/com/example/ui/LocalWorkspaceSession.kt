package com.example.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import com.example.R
import com.example.auth.authStateFlow
import com.example.data.FawateeriRepository
import com.example.data.LedgerRepository
import com.example.data.local.FawateeriLocalDatabase
import com.example.data.local.LocalLedgerRepository
import com.example.data.local.LocalReceiptCustody
import com.example.data.local.LocalTransferBatchState
import com.example.data.local.LocalWorkspaceMode
import com.example.data.sync.GuestTransferCandidateSummary
import com.example.data.sync.GuestTransferCoordinator
import com.example.data.sync.GuestTransferProgress
import com.example.data.sync.GuestTransferResult
import com.example.data.sync.LedgerSyncCoordinator
import com.google.firebase.Firebase
import com.google.firebase.auth.auth
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class WorkspaceAccountIdentity(
    val uid: String,
    val email: String?,
)

sealed interface WorkspaceRouteState {
    data object Loading : WorkspaceRouteState
    data object WelcomeChoice : WorkspaceRouteState
    data class Active(
        val sessionKey: String,
        val workspaceId: String,
        val isGuest: Boolean,
        val accountUid: String?,
        val userEmail: String?,
        val epoch: Long,
    ) : WorkspaceRouteState
}

sealed interface GuestTransferUiState {
    data object Hidden : GuestTransferUiState

    data class ConsentPrompt(
        val summary: GuestTransferCandidateSummary,
        val targetAccountUid: String,
        val targetAccountWorkspaceId: String,
        val targetEmail: String?,
    ) : GuestTransferUiState

    data class Transferring(
        val progress: GuestTransferProgress,
    ) : GuestTransferUiState

    data class ResultBanner(
        val result: GuestTransferResult,
        val message: String,
    ) : GuestTransferUiState
}

/**
 * Real [ViewModelStore] registry keyed by workspace session key (R4).
 *
 * Hosted inside [WorkspaceSessionHostViewModel] so the active workspace's [FawateeriViewModel]
 * genuinely survives Activity configuration changes (rotation) while immediately calling
 * [ViewModelStore.clear] on workspace switch, sign-out, or account change so no stale
 * ViewModel or coroutine lingers in memory.
 */
class WorkspaceViewModelStoreRegistry {
    private val lock = Any()
    private val stores = LinkedHashMap<String, ViewModelStore>()

    fun getOrCreate(sessionKey: String): ViewModelStore = synchronized(lock) {
        stores.getOrPut(sessionKey) { ViewModelStore() }
    }

    fun disposeAllExcept(activeSessionKey: String?) {
        val toClear = synchronized(lock) {
            val victims = stores.entries
                .filter { it.key != activeSessionKey }
                .map { it.key to it.value }
            victims.forEach { (k, _) -> stores.remove(k) }
            victims.map { it.second }
        }
        toClear.forEach { it.clear() }
    }

    fun disposeSession(sessionKey: String) {
        val store = synchronized(lock) { stores.remove(sessionKey) }
        store?.clear()
    }

    fun clearAll() {
        val all = synchronized(lock) {
            val copy = stores.values.toList()
            stores.clear()
            copy
        }
        all.forEach { it.clear() }
    }

    internal fun activeSessionKeysSnapshot(): Set<String> = synchronized(lock) {
        stores.keys.toSet()
    }
}

/**
 * Process-scoped workspace host owning:
 * - Canonical local Room database + [LocalLedgerRepository] (ZERO Firebase calls in Guest mode).
 * - Persisted workspace choice (`UNDECIDED`, `GUEST`, `ACCOUNT`).
 * - Lazy Account [LedgerSyncCoordinator] created ONLY when an authenticated Account session runs.
 * - Real [WorkspaceViewModelStoreRegistry] for deterministic session ViewModel lifecycle (R4).
 * - Explicitly consented Guest-to-Account transfer state machine.
 */
class WorkspaceSessionHostViewModel(
    application: Application,
) : AndroidViewModel(application) {

    val database: FawateeriLocalDatabase = FawateeriLocalDatabase.getInstance(application)
    val receiptCustody: LocalReceiptCustody = LocalReceiptCustody(
        dao = database.localLedgerDao(),
        filesDir = application.filesDir,
    )
    val localRepository: LocalLedgerRepository = LocalLedgerRepository(
        database = database,
        receiptCustody = receiptCustody,
    )

    val storeRegistry: WorkspaceViewModelStoreRegistry = WorkspaceViewModelStoreRegistry()

    private val epochCounter = AtomicLong(1L)
    private val authSignInActionSeq = AtomicLong(0L)
    private val transferContinueFlag = AtomicBoolean(true)

    @Volatile
    private var accountSyncCoordinator: LedgerSyncCoordinator? = null
    @Volatile
    private var accountRemoteRepository: FawateeriRepository? = null
    private var transferJob: Job? = null

    private val _routeState = MutableStateFlow<WorkspaceRouteState>(WorkspaceRouteState.Loading)
    val routeState: StateFlow<WorkspaceRouteState> = _routeState.asStateFlow()

    private val _transferUiState = MutableStateFlow<GuestTransferUiState>(GuestTransferUiState.Hidden)
    val transferUiState: StateFlow<GuestTransferUiState> = _transferUiState.asStateFlow()

    private val _hasTransferableGuestData = MutableStateFlow(false)
    val hasTransferableGuestData: StateFlow<Boolean> = _hasTransferableGuestData.asStateFlow()

    private val _guestWorkspaceId = MutableStateFlow<String?>(null)
    val guestWorkspaceId: StateFlow<String?> = _guestWorkspaceId.asStateFlow()

    private val _hostEvents = MutableStateFlow<String?>(null)
    val hostEvents: StateFlow<String?> = _hostEvents.asStateFlow()

    @Volatile
    private var startedObservation = false

    @Volatile
    private var promptedGuestTransferForUid: String? = null

    fun ensureStarted() {
        if (startedObservation) return
        startedObservation = true
        viewModelScope.launch {
            val choice = localRepository.getOrInitWorkspaceChoice()
            _guestWorkspaceId.value = choice.guestWorkspaceId

            // Read existing Firebase currentUser passively without triggering Credential Manager or network.
            val currentAuthUser = try {
                Firebase.auth.currentUser?.let { WorkspaceAccountIdentity(uid = it.uid, email = it.email) }
            } catch (_: Exception) {
                null
            }

            when {
                // Existing signed-in user upgrading or relaunching continues seamlessly in Account mode
                // unless they explicitly switched to local Guest mode.
                currentAuthUser != null && choice.activeMode != LocalWorkspaceMode.GUEST -> {
                    activateAccountWorkspace(currentAuthUser, checkGuestTransferPrompt = true)
                }
                choice.activeMode == LocalWorkspaceMode.GUEST -> {
                    activateGuestWorkspace(choice.guestWorkspaceId)
                }
                else -> {
                    _routeState.value = WorkspaceRouteState.WelcomeChoice
                    storeRegistry.disposeAllExcept(null)
                }
            }

            // Observe passive auth state changes for explicit sign-in or external revocation.
            val authFlow: Flow<WorkspaceAccountIdentity?>? = try {
                Firebase.auth.authStateFlow().map { user ->
                    user?.let { WorkspaceAccountIdentity(uid = it.uid, email = it.email) }
                }
            } catch (_: Exception) {
                null
            }

            authFlow?.collect { nextIdentity ->
                handleAuthIdentityEmission(nextIdentity)
            }
        }
    }

    private suspend fun handleAuthIdentityEmission(nextIdentity: WorkspaceAccountIdentity?) {
        val currentRoute = _routeState.value
        val persistedChoice = localRepository.getOrInitWorkspaceChoice()
        _guestWorkspaceId.value = persistedChoice.guestWorkspaceId

        if (nextIdentity != null) {
            // Only enter Account workspace if user isn't explicitly staying in Guest mode
            // (explicit Google Sign-In calls onExplicitGoogleSignInSuccess first).
            if (currentRoute is WorkspaceRouteState.Active &&
                !currentRoute.isGuest &&
                currentRoute.accountUid == nextIdentity.uid
            ) {
                return
            }
            if (persistedChoice.activeMode == LocalWorkspaceMode.ACCOUNT ||
                currentRoute is WorkspaceRouteState.WelcomeChoice
            ) {
                activateAccountWorkspace(nextIdentity, checkGuestTransferPrompt = true)
            }
        } else {
            // Signed out or revoked while in Account workspace
            if (currentRoute is WorkspaceRouteState.Active && !currentRoute.isGuest) {
                pauseActiveAccountSync(currentRoute.workspaceId)
                val targetMode = persistedChoice.activeMode
                if (targetMode == LocalWorkspaceMode.GUEST) {
                    activateGuestWorkspace(persistedChoice.guestWorkspaceId)
                } else {
                    _transferUiState.value = GuestTransferUiState.Hidden
                    _hasTransferableGuestData.value = false
                    _routeState.value = WorkspaceRouteState.WelcomeChoice
                    storeRegistry.disposeAllExcept(null)
                }
            }
        }
    }

    fun beginExplicitSignInAction(): Long = authSignInActionSeq.incrementAndGet()

    fun isSignInActionStillCurrent(token: Long): Boolean = authSignInActionSeq.get() == token

    fun cancelPendingSignInActions() {
        authSignInActionSeq.incrementAndGet()
    }

    fun continueAsGuest() {
        cancelPendingSignInActions()
        viewModelScope.launch {
            val guestWs = localRepository.selectGuestMode()
            _guestWorkspaceId.value = guestWs.workspaceId
            _transferUiState.value = GuestTransferUiState.Hidden
            _hasTransferableGuestData.value = false
            activateGuestWorkspace(guestWs.workspaceId)
        }
    }

    fun onExplicitGoogleSignInSuccess(actionToken: Long) {
        if (!isSignInActionStillCurrent(actionToken)) return
        val user = try {
            Firebase.auth.currentUser?.let { WorkspaceAccountIdentity(uid = it.uid, email = it.email) }
        } catch (_: Exception) {
            null
        } ?: return

        viewModelScope.launch {
            if (!isSignInActionStillCurrent(actionToken)) return@launch
            activateAccountWorkspace(user, checkGuestTransferPrompt = true)
        }
    }

    private suspend fun activateGuestWorkspace(guestWsId: String) {
        val current = _routeState.value
        if (current is WorkspaceRouteState.Active && current.isGuest && current.workspaceId == guestWsId) {
            return
        }
        if (current is WorkspaceRouteState.Active && !current.isGuest) {
            pauseActiveAccountSync(current.workspaceId)
        }
        val nextEpoch = epochCounter.incrementAndGet()
        val sessionKey = "${guestWsId}_$nextEpoch"
        _transferUiState.value = GuestTransferUiState.Hidden
        _hasTransferableGuestData.value = false
        _routeState.value = WorkspaceRouteState.Active(
            sessionKey = sessionKey,
            workspaceId = guestWsId,
            isGuest = true,
            accountUid = null,
            userEmail = null,
            epoch = nextEpoch,
        )
        storeRegistry.disposeAllExcept(sessionKey)
    }

    private suspend fun activateAccountWorkspace(
        identity: WorkspaceAccountIdentity,
        checkGuestTransferPrompt: Boolean,
    ) {
        val current = _routeState.value
        if (current is WorkspaceRouteState.Active &&
            !current.isGuest &&
            current.accountUid == identity.uid
        ) {
            return
        }
        if (current is WorkspaceRouteState.Active && !current.isGuest) {
            pauseActiveAccountSync(current.workspaceId)
        }
        val accountWs = localRepository.selectAccountMode(identity.uid)
        val choice = localRepository.getOrInitWorkspaceChoice()
        _guestWorkspaceId.value = choice.guestWorkspaceId

        val nextEpoch = epochCounter.incrementAndGet()
        val sessionKey = "${accountWs.workspaceId}_${identity.uid}_$nextEpoch"
        _routeState.value = WorkspaceRouteState.Active(
            sessionKey = sessionKey,
            workspaceId = accountWs.workspaceId,
            isGuest = false,
            accountUid = identity.uid,
            userEmail = identity.email,
            epoch = nextEpoch,
        )
        storeRegistry.disposeAllExcept(sessionKey)

        // Check if transferable local Guest data exists; prompt ONLY with explicit user consent.
        val summary = inspectGuestTransferCandidate(choice.guestWorkspaceId, identity.uid)
        _hasTransferableGuestData.value = summary.hasTransferableData
        if (checkGuestTransferPrompt &&
            summary.hasTransferableData &&
            promptedGuestTransferForUid != identity.uid
        ) {
            promptedGuestTransferForUid = identity.uid
            _transferUiState.value = GuestTransferUiState.ConsentPrompt(
                summary = summary,
                targetAccountUid = identity.uid,
                targetAccountWorkspaceId = accountWs.workspaceId,
                targetEmail = identity.email,
            )
        }
    }

    fun getOrCreateLedgerRepository(isGuest: Boolean): LedgerRepository {
        if (isGuest) {
            return LedgerRepository(
                localRepository = localRepository,
                syncCoordinator = null,
            )
        }
        val coordinator = getOrCreateAccountSyncCoordinator()
        return LedgerRepository(
            localRepository = localRepository,
            syncCoordinator = coordinator,
            transferCoordinator = GuestTransferCoordinator(
                localRepository = localRepository,
                syncCoordinator = coordinator,
            ),
        )
    }

    private fun getOrCreateAccountSyncCoordinator(): LedgerSyncCoordinator {
        accountSyncCoordinator?.let { return it }
        synchronized(this) {
            accountSyncCoordinator?.let { return it }
            val app = getApplication<Application>()
            val databaseId = app.getString(R.string.firestore_database_id)
            val firestore = FirebaseFirestore.getInstance(databaseId)
            val remoteRepo = FawateeriRepository(firestore)
            accountRemoteRepository = remoteRepo
            val coordinator = LedgerSyncCoordinator(
                localRepository = localRepository,
                remoteRepository = remoteRepo,
            )
            accountSyncCoordinator = coordinator
            return coordinator
        }
    }

    private suspend fun inspectGuestTransferCandidate(
        guestWsId: String,
        targetUid: String,
    ): GuestTransferCandidateSummary {
        val coordinator = GuestTransferCoordinator(
            localRepository = localRepository,
            syncCoordinator = accountSyncCoordinator,
        )
        return coordinator.inspectTransferCandidate(guestWsId, targetUid)
    }

    fun openGuestTransferPromptIfAvailable() {
        val active = _routeState.value as? WorkspaceRouteState.Active ?: return
        if (active.isGuest || active.accountUid.isNullOrBlank()) return
        val guestWsId = _guestWorkspaceId.value ?: return
        viewModelScope.launch {
            val summary = inspectGuestTransferCandidate(guestWsId, active.accountUid)
            _hasTransferableGuestData.value = summary.hasTransferableData
            if (summary.hasTransferableData) {
                _transferUiState.value = GuestTransferUiState.ConsentPrompt(
                    summary = summary,
                    targetAccountUid = active.accountUid,
                    targetAccountWorkspaceId = active.workspaceId,
                    targetEmail = active.userEmail,
                )
            }
        }
    }

    fun declineGuestTransfer() {
        _transferUiState.value = GuestTransferUiState.Hidden
    }

    fun confirmGuestTransfer() {
        val prompt = _transferUiState.value as? GuestTransferUiState.ConsentPrompt ?: return
        val active = _routeState.value as? WorkspaceRouteState.Active ?: return
        if (active.isGuest || active.accountUid != prompt.targetAccountUid) {
            _transferUiState.value = GuestTransferUiState.Hidden
            return
        }
        transferJob?.cancel()
        transferContinueFlag.set(true)
        val expectedUid = prompt.targetAccountUid
        val expectedSessionKey = active.sessionKey

        transferJob = viewModelScope.launch {
            val ledgerRepo = getOrCreateLedgerRepository(isGuest = false)
            try {
                val result = ledgerRepo.executeConsentedGuestTransfer(
                    guestWorkspaceId = prompt.summary.sourceGuestWorkspaceId,
                    targetAccountUid = expectedUid,
                    targetAccountWorkspaceId = prompt.targetAccountWorkspaceId,
                    shouldContinue = {
                        val cur = _routeState.value as? WorkspaceRouteState.Active
                        transferContinueFlag.get() &&
                            cur != null &&
                            !cur.isGuest &&
                            cur.accountUid == expectedUid &&
                            cur.sessionKey == expectedSessionKey
                    },
                    onProgress = { progress ->
                        _transferUiState.value = GuestTransferUiState.Transferring(progress)
                    },
                )
                val updatedSummary = inspectGuestTransferCandidate(
                    prompt.summary.sourceGuestWorkspaceId,
                    expectedUid,
                )
                _hasTransferableGuestData.value = updatedSummary.hasTransferableData

                val message = when (result.finalState) {
                    LocalTransferBatchState.COMPLETED ->
                        "تم نقل ${result.completedItems} سجل بنجاح إلى حسابك."
                    LocalTransferBatchState.PARTIAL_PAUSED ->
                        if (result.queuedPendingSyncItems > 0) {
                            "تم نسخ البيانات محلياً إلى حسابك (${result.queuedPendingSyncItems} بانتظار المزامنة عند توفر الاتصال)."
                        } else {
                            "اكتمل نقل جزء من البيانات (${result.completedItems}/${result.totalItems})؛ يمكنك الاستكمال لاحقاً بأمان."
                        }
                    else ->
                        "تم إيقاف نقل البيانات مؤقتاً (${result.completedItems}/${result.totalItems})؛ يمكنك المتابعة لاحقاً دون تكرار."
                }
                _transferUiState.value = GuestTransferUiState.ResultBanner(result, message)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _transferUiState.value = GuestTransferUiState.Hidden
                _hostEvents.value = "تعذر إكمال نقل البيانات حالياً، حاول مرة أخرى لاحقاً."
            }
        }
    }

    fun cancelGuestTransfer() {
        transferContinueFlag.set(false)
    }

    fun dismissTransferResult() {
        _transferUiState.value = GuestTransferUiState.Hidden
    }

    fun consumeHostEvent() {
        _hostEvents.value = null
    }

    fun prepareSignOut(
        onReadyForFirebaseSignOut: () -> Unit,
    ) {
        transferContinueFlag.set(false)
        transferJob?.cancel()
        transferJob = null
        promptedGuestTransferForUid = null
        val current = _routeState.value
        val activeAccountWsId = if (current is WorkspaceRouteState.Active && !current.isGuest) {
            current.workspaceId
        } else {
            null
        }
        viewModelScope.launch {
            pauseActiveAccountSync(activeAccountWsId)
            val guestWsId = _guestWorkspaceId.value ?: localRepository.getOrInitWorkspaceChoice().guestWorkspaceId
            val guestInvoices = localRepository.dao.countActiveInvoices(guestWsId)
            val guestIncomes = localRepository.dao.countActiveIncomes(guestWsId)
            if (guestInvoices > 0 || guestIncomes > 0) {
                // Return cleanly to the user's private local Guest workspace (zero cloud data leaked).
                localRepository.setActiveModeAfterSignOut(returnToGuest = true)
                activateGuestWorkspace(guestWsId)
            } else {
                localRepository.setActiveModeAfterSignOut(returnToGuest = false)
                _transferUiState.value = GuestTransferUiState.Hidden
                _hasTransferableGuestData.value = false
                _routeState.value = WorkspaceRouteState.WelcomeChoice
                storeRegistry.disposeAllExcept(null)
            }
            onReadyForFirebaseSignOut()
        }
    }

    private suspend fun pauseActiveAccountSync(workspaceId: String?) {
        accountSyncCoordinator?.pauseForSignOut(workspaceId)
        accountRemoteRepository?.clearSessionCache()
    }

    override fun onCleared() {
        transferContinueFlag.set(false)
        transferJob?.cancel()
        storeRegistry.clearAll()
        super.onCleared()
    }
}
