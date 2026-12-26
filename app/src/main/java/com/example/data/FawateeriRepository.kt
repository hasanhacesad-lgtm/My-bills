package com.example.data

import android.content.Context
import com.example.R
import com.google.firebase.Firebase
import com.google.firebase.Timestamp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.auth
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

data class RepositoryMetricsSnapshot(
    val parentDocsRead: Long,
    val childDocsRead: Long,
    val childQueriesIssued: Long,
    val cacheHits: Long,
    val peakConcurrentChildQueries: Int,
    val batchCommits: Long,
    val batchWrites: Long,
    val batchDeletes: Long,
)

class FawateeriRepository internal constructor(
    private val db: FirebaseFirestore?,
    private val auth: FirebaseAuth?,
    private val invoiceDataSource: InvoiceDataSource,
    private val currentUidProvider: () -> String?,
    private val maxConcurrentChildHydrations: Int = DEFAULT_MAX_CONCURRENT_CHILD_HYDRATIONS,
    private val retryDelayMs: Long = DEFAULT_RETRY_DELAY_MS,
    private val profileFlowProvider: ((String) -> Flow<UserProfile?>)? = null,
    private val incomesFlowProvider: ((String) -> Flow<List<IncomeRecord>>)? = null,
    private val workspaceInitProvider: (suspend (String) -> Result<Unit>)? = null,
    private val periodUpdateProvider: (suspend (String, CyclePeriod) -> Result<Unit>)? = null,
    private val profileObservationProvider: ((String) -> Flow<ProfileObservation>)? = null,
    private val incomesObservationProvider: ((String) -> Flow<IncomeObservation>)? = null,
    private val incomeDataSource: IncomeDataSource? = db?.let { FirestoreIncomeDataSource(it) },
) {
    constructor(
        db: FirebaseFirestore,
        auth: FirebaseAuth = Firebase.auth,
    ) : this(
        db = db,
        auth = auth,
        invoiceDataSource = FirestoreInvoiceDataSource(db),
        currentUidProvider = { auth.currentUser?.uid },
        incomeDataSource = FirestoreIncomeDataSource(db),
    )

    constructor(context: Context) : this(
        FirebaseFirestore.getInstance(
            context.applicationContext.getString(R.string.firestore_database_id)
        ),
        Firebase.auth,
    )

    private data class RevisionCacheKey(
        val uid: String,
        val invoiceId: String,
        val revision: Int,
    )

    private val verifiedCache = ConcurrentHashMap<RevisionCacheKey, Invoice>()
    @Volatile
    private var activeCacheUid: String? = null
    private val sessionGeneration = AtomicLong(0L)

    private val parentDocsReadCount = AtomicLong(0L)
    private val childDocsReadCount = AtomicLong(0L)
    private val childQueriesIssuedCount = AtomicLong(0L)
    private val cacheHitsCount = AtomicLong(0L)
    private val activeChildQueries = AtomicInteger(0)
    private val peakConcurrentChildQueries = AtomicInteger(0)
    private val batchCommitsCount = AtomicLong(0L)
    private val batchWritesCount = AtomicLong(0L)
    private val batchDeletesCount = AtomicLong(0L)

    fun metricsSnapshot(): RepositoryMetricsSnapshot = RepositoryMetricsSnapshot(
        parentDocsRead = parentDocsReadCount.get(),
        childDocsRead = childDocsReadCount.get(),
        childQueriesIssued = childQueriesIssuedCount.get(),
        cacheHits = cacheHitsCount.get(),
        peakConcurrentChildQueries = peakConcurrentChildQueries.get(),
        batchCommits = batchCommitsCount.get(),
        batchWrites = batchWritesCount.get(),
        batchDeletes = batchDeletesCount.get(),
    )

    fun resetMetrics() {
        parentDocsReadCount.set(0L)
        childDocsReadCount.set(0L)
        childQueriesIssuedCount.set(0L)
        cacheHitsCount.set(0L)
        activeChildQueries.set(0)
        peakConcurrentChildQueries.set(0)
        batchCommitsCount.set(0L)
        batchWritesCount.set(0L)
        batchDeletesCount.set(0L)
    }

    fun clearSessionCache() {
        sessionGeneration.incrementAndGet()
        verifiedCache.clear()
        activeCacheUid = null
    }

    private fun ensureCacheScopedTo(uid: String) {
        val current = activeCacheUid
        if (current != null && current != uid) {
            sessionGeneration.incrementAndGet()
            verifiedCache.clear()
        }
        activeCacheUid = uid
    }

    private fun evictOtherRevisions(uid: String, invoiceId: String, keepRevision: Int? = null) {
        val iterator = verifiedCache.keys.iterator()
        while (iterator.hasNext()) {
            val key = iterator.next()
            if (key.uid != uid || (key.invoiceId == invoiceId && key.revision != keepRevision)) {
                iterator.remove()
            }
        }
    }

    fun isCurrentUser(expectedUserId: String): Boolean =
        currentUidProvider() == expectedUserId

    private fun requireUserId(expectedUserId: String? = null): String {
        val uid = currentUidProvider()
            ?: run {
                clearSessionCache()
                throw IllegalStateException("User must be signed in with Google before accessing Firestore.")
            }
        if (expectedUserId != null && uid != expectedUserId) {
            clearSessionCache()
            throw IllegalStateException("Signed-in user changed; refusing cross-user access.")
        }
        ensureCacheScopedTo(uid)
        return uid
    }

    private fun requireIncomeDataSource(): IncomeDataSource =
        requireNotNull(incomeDataSource) { "IncomeDataSource unavailable" }

    fun generatePendingInvoiceId(userId: String): String {
        val uid = requireUserId(userId)
        val generated = invoiceDataSource.generateInvoiceId(uid)
        require(InvoiceV2Codec.isValidId(generated)) { "Generated invoice ID invalid" }
        return generated
    }

    fun generatePendingIncomeId(userId: String): String {
        val uid = requireUserId(userId)
        val generated = requireIncomeDataSource().generateIncomeId(uid)
        require(InvoiceV2Codec.isValidId(generated)) { "Generated income ID invalid" }
        return generated
    }

    internal fun decodeUserProfileStrict(raw: RawDocument, expectedUid: String): UserProfile {
        val data = raw.data
        val owner = data["userId"] as? String
        if (owner != expectedUid) {
            throw IncomeDataIntegrityException(raw.id, "profile_owner_mismatch")
        }
        val rawPeriod = data["selectedPeriod"] as? String
        val parsedPeriod = CyclePeriod.fromWireStrict(rawPeriod)
            ?: throw IncomeDataIntegrityException(raw.id, "profile_invalid_selected_period")
        val seededRaw = data["seededDefaults"]
        val seeded = when (seededRaw) {
            null -> false
            is Boolean -> seededRaw
            else -> throw IncomeDataIntegrityException(raw.id, "profile_invalid_seeded_defaults")
        }
        val createdAt = when (val v = data["createdAt"]) {
            null -> null
            is Timestamp -> v
            else -> throw IncomeDataIntegrityException(raw.id, "profile_invalid_created_at")
        }
        val updatedAt = when (val v = data["updatedAt"]) {
            null -> null
            is Timestamp -> v
            else -> throw IncomeDataIntegrityException(raw.id, "profile_invalid_updated_at")
        }
        return UserProfile(
            id = raw.id,
            userId = owner,
            selectedPeriod = parsedPeriod.wireValue,
            seededDefaults = seeded,
            createdAt = createdAt,
            updatedAt = updatedAt,
        )
    }

    internal fun decodeIncomeRecordStrict(raw: RawDocument, expectedUid: String): IncomeRecord {
        val data = raw.data
        val owner = data["userId"] as? String
        if (owner != expectedUid) {
            throw IncomeDataIntegrityException(raw.id, "income_owner_mismatch")
        }
        val amountNum = data["amount"] as? Number
            ?: throw IncomeDataIntegrityException(raw.id, "income_missing_amount")
        val amountDouble = amountNum.toDouble()
        val amountMinor = InvoiceDraftLogic.doubleToExactMinorUnitsStrict(amountDouble)
            ?: throw IncomeDataIntegrityException(raw.id, "income_amount_precision_invalid")
        if (amountMinor !in 1L..InvoiceV2Codec.MAX_AMOUNT_MINOR) {
            throw IncomeDataIntegrityException(raw.id, "income_amount_out_of_bounds")
        }
        val rawPeriod = data["periodType"] as? String
        val period = CyclePeriod.fromWireStrict(rawPeriod)
            ?: throw IncomeDataIntegrityException(raw.id, "income_invalid_period_type")
        val cycleLabel = (data["cycleLabel"] as? String)?.trim()
            ?: throw IncomeDataIntegrityException(raw.id, "income_missing_cycle_label")
        if (cycleLabel.isEmpty() || cycleLabel.length > MAX_CYCLE_LABEL_LENGTH) {
            throw IncomeDataIntegrityException(raw.id, "income_invalid_cycle_label")
        }
        val cycleStartLabel = (data["cycleStartLabel"] as? String)?.trim()
            ?: throw IncomeDataIntegrityException(raw.id, "income_missing_cycle_start_label")
        if (cycleStartLabel.length > MAX_CYCLE_START_LABEL_LENGTH) {
            throw IncomeDataIntegrityException(raw.id, "income_invalid_cycle_start_label")
        }
        val source = when (val s = data["source"]) {
            null -> null
            is String -> {
                val trimmed = s.trim()
                if (trimmed.length > MAX_INCOME_SOURCE_LENGTH) {
                    throw IncomeDataIntegrityException(raw.id, "income_invalid_source")
                }
                trimmed.takeIf { it.isNotEmpty() }
            }
            else -> throw IncomeDataIntegrityException(raw.id, "income_invalid_source_type")
        }
        val recordedNum = data["recordedAtMs"] as? Number
            ?: throw IncomeDataIntegrityException(raw.id, "income_missing_recorded_at")
        val recordedLong = when (recordedNum) {
            is Long -> recordedNum
            is Int -> recordedNum.toLong()
            else -> throw IncomeDataIntegrityException(raw.id, "income_invalid_recorded_at_type")
        }
        if (recordedLong !in 1L..InvoiceV2Codec.MAX_INVOICE_DATE_MS) {
            throw IncomeDataIntegrityException(raw.id, "income_recorded_at_out_of_bounds")
        }
        val createdAt = when (val v = data["createdAt"]) {
            null -> null
            is Timestamp -> v
            else -> throw IncomeDataIntegrityException(raw.id, "income_invalid_created_at")
        }
        val updatedAt = when (val v = data["updatedAt"]) {
            null -> null
            is Timestamp -> v
            else -> throw IncomeDataIntegrityException(raw.id, "income_invalid_updated_at")
        }
        return IncomeRecord(
            id = raw.id,
            userId = owner,
            amount = InvoiceDraftLogic.minorUnitsToDouble(amountMinor),
            periodType = period.wireValue,
            cycleLabel = cycleLabel,
            cycleStartLabel = cycleStartLabel,
            source = source,
            recordedAtMs = recordedLong,
            createdAt = createdAt,
            updatedAt = updatedAt,
        )
    }

    fun observeUserProfile(userId: String): Flow<UserProfile?> =
        observeUserProfileWithCoverage(userId)
            .filter { it.coverageState == StreamCoverageState.CONFIRMED }
            .map { it.profile }

    fun observeUserProfileWithCoverage(userId: String): Flow<ProfileObservation> = flow {
        val uid = requireUserId(userId)
        val customObs = profileObservationProvider
        if (customObs != null) {
            emitAll(customObs(uid))
            return@flow
        }
        val custom = profileFlowProvider
        if (custom != null) {
            emitAll(custom(uid).map { ProfileObservation(it, StreamCoverageState.CONFIRMED) })
            return@flow
        }
        val path = "users/$uid"
        var lastConfirmedProfile: UserProfile? = null
        var hasConfirmedOnce = false
        emitAll(
            requireIncomeDataSource().observeUserProfile(uid)
                .map { lookup ->
                    requireUserId(uid)
                    val doc = lookup.document
                    val unconfirmed = lookup.isFromCache ||
                        lookup.hasPendingWrites ||
                        (doc != null && (doc.isFromCache || doc.hasPendingWrites))
                    if (unconfirmed) {
                        if (hasConfirmedOnce) {
                            ProfileObservation(
                                profile = lastConfirmedProfile,
                                coverageState = StreamCoverageState.REFRESHING_STALE,
                            )
                        } else {
                            ProfileObservation(
                                profile = null,
                                coverageState = StreamCoverageState.PENDING_INITIAL,
                            )
                        }
                    } else {
                        val parsed = doc?.let { decodeUserProfileStrict(it, uid) }
                        lastConfirmedProfile = parsed
                        hasConfirmedOnce = true
                        ProfileObservation(
                            profile = parsed,
                            coverageState = StreamCoverageState.CONFIRMED,
                        )
                    }
                }
                .catch { error ->
                    handleStreamError(error, OperationType.GET, path, uid)
                    throw error
                }
        )
    }

    fun observeInvoices(userId: String): Flow<List<Invoice>> =
        observeInvoicesWithCoverage(userId)
            .filter { it.coverageState == StreamCoverageState.CONFIRMED }
            .map { it.invoices }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeInvoicesWithCoverage(userId: String): Flow<InvoiceObservation> = flow {
        val uid = requireUserId(userId)
        val path = "users/$uid/invoices"
        val semaphore = Semaphore(maxConcurrentChildHydrations.coerceIn(1, MAX_ALLOWED_CONCURRENCY))
        val snapshotGeneration = AtomicLong(0L)
        var lastServerVerified: List<Invoice>? = null

        emitAll(
            invoiceDataSource.observeInvoiceParents(uid)
                .transformLatest { parentSnap ->
                    val currentGen = snapshotGeneration.incrementAndGet()
                    val sessionEpoch = sessionGeneration.get()
                    requireUserId(uid)
                    parentDocsReadCount.addAndGet(parentSnap.documents.size.toLong())

                    val parentUnconfirmed = parentSnap.isFromCache ||
                        parentSnap.hasPendingWrites ||
                        parentSnap.documents.any { it.isFromCache || it.hasPendingWrites }

                    // Never treat cold cache or local pending writes as authoritative.
                    if (parentUnconfirmed) {
                        val previousVerified = lastServerVerified
                        if (previousVerified != null) {
                            emit(
                                InvoiceObservation(
                                    invoices = previousVerified,
                                    isServerConfirmed = false,
                                    isStaleUpdating = true,
                                    coverageComplete = false,
                                    coverageState = StreamCoverageState.REFRESHING_STALE,
                                )
                            )
                        } else {
                            emit(
                                InvoiceObservation(
                                    invoices = emptyList(),
                                    isServerConfirmed = false,
                                    isStaleUpdating = false,
                                    coverageComplete = false,
                                    coverageState = StreamCoverageState.PENDING_INITIAL,
                                )
                            )
                        }
                        return@transformLatest
                    }

                    val prepared = prepareAuthoritativeParents(uid, parentSnap.documents)
                    val needsChildHydration = prepared.activeV2Parents.any { parent ->
                        verifiedCache[RevisionCacheKey(uid, parent.invoiceId, parent.revision)] == null
                    }
                    val previousVerified = lastServerVerified
                    if (previousVerified != null && needsChildHydration) {
                        // Publish explicit refreshing/stale state BEFORE starting async child hydration
                        // so previously verified data is never mistaken for current during bounded hydration.
                        emit(
                            InvoiceObservation(
                                invoices = previousVerified,
                                isServerConfirmed = false,
                                isStaleUpdating = true,
                                coverageComplete = false,
                                coverageState = StreamCoverageState.REFRESHING_STALE,
                            )
                        )
                    }

                    val isGenerationCurrent: () -> Boolean = {
                        snapshotGeneration.get() == currentGen &&
                            sessionGeneration.get() == sessionEpoch &&
                            isCurrentUser(uid)
                    }

                    val assembled = try {
                        hydratePreparedParents(
                            uid = uid,
                            prepared = prepared,
                            semaphore = semaphore,
                            isGenerationCurrent = isGenerationCurrent,
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        if (isTransientSyncError(e) && lastServerVerified != null && isGenerationCurrent()) {
                            handleStreamError(e, OperationType.LIST, path, uid)
                            emit(
                                InvoiceObservation(
                                    invoices = lastServerVerified!!,
                                    isServerConfirmed = false,
                                    isStaleUpdating = true,
                                    coverageComplete = false,
                                    coverageState = StreamCoverageState.REFRESHING_STALE,
                                    transientSyncWarning = TRANSIENT_SYNC_WARNING_MESSAGE,
                                )
                            )
                            return@transformLatest
                        }
                        throw e
                    }

                    // Re-verify session & generation identity before accepting or publishing result
                    requireUserId(uid)
                    if (!isGenerationCurrent()) return@transformLatest
                    lastServerVerified = assembled
                    emit(
                        InvoiceObservation(
                            invoices = assembled,
                            isServerConfirmed = true,
                            isStaleUpdating = false,
                            coverageComplete = true,
                            coverageState = StreamCoverageState.CONFIRMED,
                        )
                    )
                }
                .catch { error ->
                    handleStreamError(error, OperationType.LIST, path, uid)
                    throw error
                }
        )
    }

    private fun isTransientSyncError(error: Throwable): Boolean {
        if (error is InvoiceAuthoritativeReadException) return true
        if (error is TransientSyncException) {
            return !error.message.orEmpty().startsWith("hydration_revision_mismatch:")
        }
        val fsErr = generateSequence(error) { it.cause }
            .filterIsInstance<FirebaseFirestoreException>()
            .firstOrNull()
        if (fsErr != null) {
            val codeName = runCatching { fsErr.code.name }.getOrNull()
            return codeName == "UNAVAILABLE" ||
                codeName == "DEADLINE_EXCEEDED" ||
                codeName == "ABORTED" ||
                codeName == "RESOURCE_EXHAUSTED" ||
                codeName == "INTERNAL"
        }
        return false
    }

    private data class PreparedParentBatch(
        val activeV2Parents: List<InvoiceV2Codec.DecodedParent.V2Active>,
        val legacyInvoices: List<Invoice>,
        val seenIds: Set<String>,
    )

    private fun prepareAuthoritativeParents(
        uid: String,
        rawParents: List<RawDocument>,
    ): PreparedParentBatch {
        val activeV2Parents = mutableListOf<InvoiceV2Codec.DecodedParent.V2Active>()
        val legacyInvoices = mutableListOf<Invoice>()
        val seenIds = HashSet<String>(rawParents.size)

        for (rawParent in rawParents) {
            if (rawParent.isFromCache || rawParent.hasPendingWrites) {
                throw InvoiceDataIntegrityException(rawParent.id, "unconfirmed_parent_metadata")
            }
            if (!seenIds.add(rawParent.id)) {
                throw InvoiceDataIntegrityException(rawParent.id, "duplicate_parent_doc_id")
            }

            when (val decoded = InvoiceV2Codec.decodeParentDocument(rawParent.id, rawParent.data, uid)) {
                is InvoiceV2Codec.DecodedParent.V2Active -> {
                    evictOtherRevisions(uid, decoded.invoiceId, keepRevision = decoded.revision)
                    activeV2Parents.add(decoded)
                }
                is InvoiceV2Codec.DecodedParent.V2DeletedTombstone -> {
                    // Recognized terminal tombstone: never visible, never exposes financial data.
                    evictOtherRevisions(uid, decoded.invoiceId, keepRevision = null)
                }
                is InvoiceV2Codec.DecodedParent.LegacyV1 -> {
                    // Legacy V1 preserved read-only without automatic background writes.
                    evictOtherRevisions(uid, decoded.invoice.id, keepRevision = null)
                    legacyInvoices.add(decoded.invoice)
                }
                is InvoiceV2Codec.DecodedParent.Invalid -> {
                    throw InvoiceDataIntegrityException(decoded.invoiceId, decoded.reason)
                }
            }
        }

        // Clean cache entries for invoices no longer present in the parent snapshot
        val cacheIter = verifiedCache.keys.iterator()
        while (cacheIter.hasNext()) {
            val key = cacheIter.next()
            if (key.uid != uid || key.invoiceId !in seenIds) {
                cacheIter.remove()
            }
        }

        return PreparedParentBatch(
            activeV2Parents = activeV2Parents,
            legacyInvoices = legacyInvoices,
            seenIds = seenIds,
        )
    }

    private suspend fun hydratePreparedParents(
        uid: String,
        prepared: PreparedParentBatch,
        semaphore: Semaphore,
        isGenerationCurrent: () -> Boolean,
    ): List<Invoice> = coroutineScope {
        val activeParents = prepared.activeV2Parents
        val hydratedV2: List<Invoice> = if (activeParents.isEmpty()) {
            emptyList()
        } else {
            val results = arrayOfNulls<Invoice>(activeParents.size)
            val nextIndex = AtomicInteger(0)
            val workerCount = minOf(
                maxConcurrentChildHydrations.coerceIn(1, MAX_ALLOWED_CONCURRENCY),
                activeParents.size,
            )
            // Bounded worker pool (<= 4 coroutines) avoids allocating N eager coroutines on large histories (A15)
            // while preserving exact fail-closed error and cancellation semantics.
            val workers = List(workerCount) {
                launch {
                    while (true) {
                        val idx = nextIndex.getAndIncrement()
                        if (idx >= activeParents.size) break
                        results[idx] = hydrateSingleV2Invoice(
                            uid = uid,
                            initialParent = activeParents[idx],
                            semaphore = semaphore,
                            isGenerationCurrent = isGenerationCurrent,
                        )
                    }
                }
            }
            workers.forEach { it.join() }
            results.map { it ?: throw TransientSyncException("incomplete_hydration_slot") }
        }

        (hydratedV2 + prepared.legacyInvoices).sortedWith(
            compareByDescending<Invoice> { it.invoiceDateMs }.thenByDescending { it.id }
        )
    }

    private suspend fun hydrateSingleV2Invoice(
        uid: String,
        initialParent: InvoiceV2Codec.DecodedParent.V2Active,
        semaphore: Semaphore,
        isGenerationCurrent: () -> Boolean,
    ): Invoice {
        requireUserId(uid)
        val cacheKey = RevisionCacheKey(uid, initialParent.invoiceId, initialParent.revision)
        verifiedCache[cacheKey]?.let { cached ->
            cacheHitsCount.incrementAndGet()
            return cached
        }

        var currentParent = initialParent
        var lastMismatchReason = ""

        for (attempt in 0..MAX_HYDRATION_RETRIES) {
            requireUserId(uid)
            if (!isGenerationCurrent()) throw CancellationException("Superseded hydration generation")
            val childSnap = semaphore.withPermit {
                val nowActive = activeChildQueries.incrementAndGet()
                updatePeakConcurrency(nowActive)
                try {
                    childQueriesIssuedCount.incrementAndGet()
                    val fetched = invoiceDataSource.getInvoiceLineItems(
                        uid = uid,
                        invoiceId = currentParent.invoiceId,
                        fromServer = true,
                    )
                    childDocsReadCount.addAndGet(fetched.documents.size.toLong())
                    fetched
                } finally {
                    activeChildQueries.decrementAndGet()
                }
            }

            requireUserId(uid)
            if (!isGenerationCurrent()) throw CancellationException("Superseded hydration generation")

            if (childSnap.isFromCache ||
                childSnap.hasPendingWrites ||
                childSnap.documents.any { it.isFromCache || it.hasPendingWrites }
            ) {
                throw TransientSyncException("child_snapshot_not_server_authoritative:${currentParent.invoiceId}")
            }

            when (val assembled = InvoiceV2Codec.assembleV2Invoice(currentParent, childSnap.documents, uid)) {
                is InvoiceV2Codec.AssembleV2Result.Success -> {
                    requireUserId(uid)
                    if (!isGenerationCurrent()) throw CancellationException("Superseded hydration generation")
                    evictOtherRevisions(uid, currentParent.invoiceId, keepRevision = currentParent.revision)
                    verifiedCache[RevisionCacheKey(uid, currentParent.invoiceId, currentParent.revision)] =
                        assembled.invoice
                    return assembled.invoice
                }
                is InvoiceV2Codec.AssembleV2Result.Corrupt -> {
                    throw InvoiceDataIntegrityException(assembled.invoiceId, assembled.reason)
                }
                is InvoiceV2Codec.AssembleV2Result.RevisionMismatch -> {
                    lastMismatchReason = assembled.reason
                    if (attempt < MAX_HYDRATION_RETRIES) {
                        if (retryDelayMs > 0L) delay(retryDelayMs)
                        requireUserId(uid)
                        if (!isGenerationCurrent()) throw CancellationException("Superseded hydration generation")
                        // Re-fetch authoritative parent in case rows advanced ahead of the initial parent snapshot
                        val refreshedLookup = invoiceDataSource.getInvoiceParentResult(
                            uid = uid,
                            invoiceId = currentParent.invoiceId,
                            fromServer = true,
                        )
                        requireUserId(uid)
                        if (!isGenerationCurrent()) throw CancellationException("Superseded hydration generation")
                        if (refreshedLookup.isFromCache || refreshedLookup.hasPendingWrites) {
                            throw TransientSyncException("retry_parent_not_server_authoritative:${currentParent.invoiceId}")
                        }
                        val refreshedParentRaw = refreshedLookup.document
                            ?: throw TransientSyncException("invoice_deleted_during_hydration:${currentParent.invoiceId}")
                        if (refreshedParentRaw.isFromCache || refreshedParentRaw.hasPendingWrites) {
                            throw TransientSyncException("retry_parent_not_server_authoritative:${currentParent.invoiceId}")
                        }
                        parentDocsReadCount.incrementAndGet()
                        when (val reDecoded = InvoiceV2Codec.decodeParentDocument(
                            refreshedParentRaw.id,
                            refreshedParentRaw.data,
                            uid,
                        )) {
                            is InvoiceV2Codec.DecodedParent.V2Active -> {
                                currentParent = reDecoded
                                val refreshedKey = RevisionCacheKey(uid, reDecoded.invoiceId, reDecoded.revision)
                                verifiedCache[refreshedKey]?.let { cached ->
                                    cacheHitsCount.incrementAndGet()
                                    return cached
                                }
                            }
                            is InvoiceV2Codec.DecodedParent.V2DeletedTombstone -> {
                                throw TransientSyncException("invoice_deleted_during_hydration:${currentParent.invoiceId}")
                            }
                            is InvoiceV2Codec.DecodedParent.Invalid -> {
                                throw InvoiceDataIntegrityException(reDecoded.invoiceId, reDecoded.reason)
                            }
                            is InvoiceV2Codec.DecodedParent.LegacyV1 -> {
                                throw InvoiceDataIntegrityException(
                                    currentParent.invoiceId,
                                    "unexpected_legacy_during_v2_hydration",
                                )
                            }
                        }
                    }
                }
            }
        }

        throw TransientSyncException("hydration_revision_mismatch:${currentParent.invoiceId}:$lastMismatchReason")
    }

    private fun updatePeakConcurrency(current: Int) {
        while (true) {
            val prev = peakConcurrentChildQueries.get()
            if (current <= prev) return
            if (peakConcurrentChildQueries.compareAndSet(prev, current)) return
        }
    }

    fun observeIncomes(userId: String): Flow<List<IncomeRecord>> =
        observeIncomesWithCoverage(userId)
            .filter { it.coverageState == StreamCoverageState.CONFIRMED }
            .map { it.incomes }

    fun observeIncomesWithCoverage(userId: String): Flow<IncomeObservation> = flow {
        val uid = requireUserId(userId)
        val customObs = incomesObservationProvider
        if (customObs != null) {
            emitAll(customObs(uid))
            return@flow
        }
        val custom = incomesFlowProvider
        if (custom != null) {
            emitAll(custom(uid).map { IncomeObservation(it, StreamCoverageState.CONFIRMED) })
            return@flow
        }
        val path = "users/$uid/incomes"
        var lastConfirmedIncomes: List<IncomeRecord>? = null
        emitAll(
            requireIncomeDataSource().observeIncomes(uid)
                .map { snapshot ->
                    requireUserId(uid)
                    val unconfirmed = snapshot.isFromCache ||
                        snapshot.hasPendingWrites ||
                        snapshot.documents.any { it.isFromCache || it.hasPendingWrites }
                    if (unconfirmed) {
                        val prev = lastConfirmedIncomes
                        if (prev != null) {
                            IncomeObservation(
                                incomes = prev,
                                coverageState = StreamCoverageState.REFRESHING_STALE,
                            )
                        } else {
                            IncomeObservation(
                                incomes = emptyList(),
                                coverageState = StreamCoverageState.PENDING_INITIAL,
                            )
                        }
                    } else {
                        val seenIds = HashSet<String>(snapshot.documents.size)
                        val list = snapshot.documents.map { doc ->
                            if (!seenIds.add(doc.id)) {
                                throw IncomeDataIntegrityException(doc.id, "duplicate_income_doc_id")
                            }
                            decodeIncomeRecordStrict(doc, uid)
                        }.sortedWith(compareBy<IncomeRecord> { it.recordedAtMs }.thenBy { it.id })
                        lastConfirmedIncomes = list
                        IncomeObservation(
                            incomes = list,
                            coverageState = StreamCoverageState.CONFIRMED,
                        )
                    }
                }
                .catch { error ->
                    handleStreamError(error, OperationType.LIST, path, uid)
                    throw error
                }
        )
    }

    private fun handleStreamError(
        error: Throwable,
        operationType: OperationType,
        path: String,
        expectedUid: String,
    ) {
        val firestoreError = generateSequence(error) { it.cause }
            .filterIsInstance<FirebaseFirestoreException>()
            .firstOrNull()
        if (firestoreError == null && error is CancellationException) throw error
        val exceptionToLog = firestoreError ?: (error as? Exception)
        if (exceptionToLog != null && db != null && currentUidProvider() == expectedUid) {
            handleFirestoreError(exceptionToLog, operationType, path)
        }
    }

    suspend fun ensureWorkspaceInitialized(userId: String): Result<Unit> {
        val custom = workspaceInitProvider
        if (custom != null) return custom(userId)
        val profilePath = "users/$userId"
        return try {
            val uid = requireUserId(userId)
            // Atomic compare-and-set profile initialization: never overwrites a concurrent valid profile (A10).
            requireIncomeDataSource().ensureProfileInitializedCas(uid) {
                buildInitialProfilePayload(uid, CyclePeriod.MONTHLY)
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (db != null) handleFirestoreError(e, OperationType.WRITE, profilePath)
            Result.failure(e)
        }
    }

    companion object {
        const val DEFAULT_MAX_CONCURRENT_CHILD_HYDRATIONS = 4
        const val MAX_ALLOWED_CONCURRENCY = 4
        const val MAX_HYDRATION_RETRIES = 2
        const val DEFAULT_RETRY_DELAY_MS = 120L
        const val MAX_CYCLE_LABEL_LENGTH = 40
        const val MAX_CYCLE_START_LABEL_LENGTH = 60
        const val MAX_INCOME_SOURCE_LENGTH = 120
        const val TRANSIENT_SYNC_WARNING_MESSAGE = "تعذر إكمال المزامنة مؤقتاً • آخر بيانات مؤكدة"

        fun buildInitialProfilePayload(
            uid: String,
            period: CyclePeriod = CyclePeriod.MONTHLY,
        ): Map<String, Any> = mapOf(
            "userId" to uid,
            "selectedPeriod" to period.wireValue,
            "seededDefaults" to false,
            "createdAt" to FieldValue.serverTimestamp(),
            "updatedAt" to FieldValue.serverTimestamp(),
        )
    }

    suspend fun updateSelectedPeriod(userId: String, period: CyclePeriod): Result<Unit> {
        val custom = periodUpdateProvider
        if (custom != null) return custom(userId, period)
        val path = "users/$userId"
        return try {
            val uid = requireUserId(userId)
            requireIncomeDataSource().updateSelectedPeriodCas(
                uid = uid,
                period = period,
                buildInitialProfile = { selected -> buildInitialProfilePayload(uid, selected) },
            )
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (db != null) handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    internal fun normalizeCreateIntent(
        validated: ValidatedInvoiceSnapshot,
        validatedLines: List<InvoiceV2Codec.ValidatedV2LineInput>,
    ): NormalizedInvoiceCreateIntent {
        val cleanCustomLabel = if (validated.currencyCode == InvoiceCurrencyCode.CUSTOM) {
            validated.customCurrencyLabel?.trim()?.takeIf { it.isNotEmpty() }
        } else {
            null
        }
        val cleanReceiptUri = if (validated.hasReceiptPhoto) {
            validated.receiptPhotoUri?.trim()?.takeIf { it.isNotEmpty() }
        } else {
            null
        }
        val cleanNotes = validated.notes?.trim()?.takeIf { it.isNotEmpty() }
        return NormalizedInvoiceCreateIntent(
            invoiceDateMs = validated.invoiceDateMs,
            currencyCode = validated.currencyCode,
            customCurrencyLabel = cleanCustomLabel,
            hasReceiptPhoto = validated.hasReceiptPhoto,
            receiptPhotoUri = cleanReceiptUri,
            notes = cleanNotes,
            amountMinor = validated.amountMinor,
            lineItems = validatedLines.mapIndexed { slot, line ->
                NormalizedLineIntent(
                    slot = slot,
                    name = line.name,
                    category = line.category,
                    quantity = line.quantity,
                    unitPriceMinor = line.unitPriceMinor,
                    lineTotalMinor = line.lineTotalMinor,
                )
            },
        )
    }

    private fun buildPersistedCreateIntent(
        decoded: InvoiceV2Codec.DecodedParent.V2Active,
        assembled: Invoice,
    ): NormalizedInvoiceCreateIntent? {
        val totalMinor = assembled.amountMinor ?: return null
        if (assembled.lineItems.size != decoded.itemCount) return null
        val orderedLines = ArrayList<NormalizedLineIntent>(decoded.itemCount)
        for (slot in 0 until decoded.itemCount) {
            val item = assembled.lineItems[slot]
            if (item.slot != slot) return null
            val category = InvoiceCategory.fromWireStrict(item.category) ?: return null
            val unitPriceMinor = item.unitPriceMinor ?: return null
            val lineTotalMinor = item.lineTotalMinor ?: return null
            orderedLines.add(
                NormalizedLineIntent(
                    slot = slot,
                    name = item.name,
                    category = category,
                    quantity = item.quantity,
                    unitPriceMinor = unitPriceMinor,
                    lineTotalMinor = lineTotalMinor,
                )
            )
        }
        val persistedCustomLabel = if (decoded.currencyCode == InvoiceCurrencyCode.CUSTOM) {
            decoded.customCurrencyLabel?.trim()?.takeIf { it.isNotEmpty() }
        } else {
            null
        }
        val persistedReceiptUri = if (decoded.hasReceiptPhoto) {
            decoded.receiptPhotoUri?.trim()?.takeIf { it.isNotEmpty() }
        } else {
            null
        }
        val persistedNotes = decoded.notes?.trim()?.takeIf { it.isNotEmpty() }
        return NormalizedInvoiceCreateIntent(
            invoiceDateMs = decoded.invoiceDateMs,
            currencyCode = decoded.currencyCode,
            customCurrencyLabel = persistedCustomLabel,
            hasReceiptPhoto = decoded.hasReceiptPhoto,
            receiptPhotoUri = persistedReceiptUri,
            notes = persistedNotes,
            amountMinor = totalMinor,
            lineItems = orderedLines,
        )
    }

    suspend fun addInvoice(
        userId: String,
        title: String,
        amount: Double,
        categories: List<InvoiceCategory>,
        hasReceiptPhoto: Boolean,
        receiptPhotoUri: String?,
        notes: String?,
        lineItems: List<InvoiceLineItem>,
        invoiceDateMs: Long = System.currentTimeMillis(),
        currencyCode: InvoiceCurrencyCode = InvoiceCurrencyCode.TRY,
        customCurrencyLabel: String? = null,
        pendingInvoiceId: String? = null,
        expectedSubmittedIntent: NormalizedInvoiceCreateIntent? = null,
    ): Result<String> {
        var docPath = "users/$userId/invoices"
        return try {
            val uid = requireUserId(userId)
            val validated = InvoiceDraftLogic.validateSnapshotForPersistence(
                title = title,
                amount = amount,
                categories = categories,
                lineItems = lineItems,
                currencyCode = currencyCode,
                customCurrencyLabel = customCurrencyLabel,
                invoiceDateMs = invoiceDateMs,
                hasReceiptPhoto = hasReceiptPhoto,
                receiptPhotoUri = receiptPhotoUri,
                notes = notes,
            )
            val validatedLines = InvoiceV2Codec.validateLineItemsForV2Write(validated.lineItems)
            val currentDraftIntent = normalizeCreateIntent(validated, validatedLines)
            val originalSubmittedIntent = expectedSubmittedIntent ?: currentDraftIntent

            val invoiceId = if (pendingInvoiceId != null) {
                require(InvoiceV2Codec.isValidId(pendingInvoiceId)) { "Invalid pendingInvoiceId" }
                pendingInvoiceId
            } else {
                invoiceDataSource.generateInvoiceId(uid)
            }
            require(InvoiceV2Codec.isValidId(invoiceId)) { "Generated invoice ID invalid" }
            docPath = "users/$uid/invoices/$invoiceId"

            // Reconcile pending create identity strictly against authoritative server state
            // and immutable originalSubmittedIntent BEFORE issuing any retry write (A03).
            if (pendingInvoiceId != null) {
                requireUserId(uid)
                val parentLookup = invoiceDataSource.getInvoiceParentResult(uid, invoiceId, fromServer = true)
                requireUserId(uid)
                if (parentLookup.isFromCache || parentLookup.hasPendingWrites) {
                    throw InvoiceAuthoritativeReadException(
                        "تعذر التحقق من حالة حفظ الفاتورة على الخادم؛ تحقق من الاتصال وحاول مرة أخرى."
                    )
                }
                val existingParent = parentLookup.document
                if (existingParent != null) {
                    if (existingParent.isFromCache || existingParent.hasPendingWrites) {
                        throw InvoiceAuthoritativeReadException(
                            "تعذر التحقق من حالة حفظ الفاتورة على الخادم؛ تحقق من الاتصال وحاول مرة أخرى."
                        )
                    }
                    parentDocsReadCount.incrementAndGet()
                    when (val decoded = InvoiceV2Codec.decodeParentDocument(existingParent.id, existingParent.data, uid)) {
                        is InvoiceV2Codec.DecodedParent.Invalid -> {
                            throw InvoiceDataIntegrityException(decoded.invoiceId, decoded.reason)
                        }
                        is InvoiceV2Codec.DecodedParent.V2DeletedTombstone,
                        is InvoiceV2Codec.DecodedParent.LegacyV1 -> {
                            throw InvoiceConflictException(
                                message = "تم حفظ فاتورة مسبقاً بنفس العملية وتغيّرت حالتها؛ افتح السجل المحفوظ أو ابدأ فاتورة جديدة.",
                                existingInvoiceId = null,
                            )
                        }
                        is InvoiceV2Codec.DecodedParent.V2Active -> {
                            if (decoded.userId != uid || decoded.invoiceId != invoiceId || decoded.revision != 1) {
                                throw InvoiceConflictException(
                                    message = "تم حفظ فاتورة مسبقاً بنفس العملية وتغيّر إصدارها؛ افتح الفاتورة المحفوظة لتعديلها أو ابدأ فاتورة جديدة.",
                                    existingInvoiceId = if (decoded.userId == uid) invoiceId else null,
                                )
                            }
                            val existingRows = invoiceDataSource.getInvoiceLineItems(uid, invoiceId, fromServer = true)
                            requireUserId(uid)
                            if (existingRows.isFromCache ||
                                existingRows.hasPendingWrites ||
                                existingRows.documents.any { it.isFromCache || it.hasPendingWrites }
                            ) {
                                throw InvoiceAuthoritativeReadException(
                                    "تعذر التحقق من بنود الفاتورة المحفوظة على الخادم؛ حاول مرة أخرى."
                                )
                            }
                            childDocsReadCount.addAndGet(existingRows.documents.size.toLong())
                            when (val asm = InvoiceV2Codec.assembleV2Invoice(decoded, existingRows.documents, uid)) {
                                is InvoiceV2Codec.AssembleV2Result.Corrupt -> {
                                    throw InvoiceDataIntegrityException(asm.invoiceId, asm.reason)
                                }
                                is InvoiceV2Codec.AssembleV2Result.RevisionMismatch -> {
                                    throw InvoiceAuthoritativeReadException(
                                        "بنود الفاتورة قيد المزامنة على الخادم؛ حاول مرة أخرى."
                                    )
                                }
                                is InvoiceV2Codec.AssembleV2Result.Success -> {
                                    val persistedIntent = buildPersistedCreateIntent(decoded, asm.invoice)
                                        ?: throw InvoiceDataIntegrityException(invoiceId, "incomplete_persisted_intent")
                                    if (decoded.itemCount == originalSubmittedIntent.lineItems.size &&
                                        persistedIntent == originalSubmittedIntent &&
                                        persistedIntent == currentDraftIntent
                                    ) {
                                        requireUserId(uid)
                                        return Result.success(invoiceId)
                                    }
                                    throw InvoiceConflictException(
                                        message = "تم حفظ الفاتورة مسبقاً ببيانات مختلفة عن المسودة الحالية؛ افتح الفاتورة المحفوظة لتعديلها أو ابدأ فاتورة جديدة.",
                                        existingInvoiceId = invoiceId,
                                    )
                                }
                            }
                        }
                    }
                } else if (expectedSubmittedIntent != null && currentDraftIntent != expectedSubmittedIntent) {
                    // Authoritatively absent on server, but user modified the draft relative to the
                    // original immutable pending intent: refuse to silently overwrite old operation identity.
                    throw InvoiceConflictException(
                        message = "تغيّرت المسودة عن العملية المعلّقة السابقة ولم تُحفظ بعد؛ استعد البيانات الأصلية أو ابدأ فاتورة جديدة.",
                        existingInvoiceId = null,
                    )
                }
            }

            val parentPayload = InvoiceV2Codec.encodeV2ActiveParent(
                userId = uid,
                revision = 1,
                itemCount = validatedLines.size,
                invoiceDateMs = validated.invoiceDateMs,
                currencyCode = validated.currencyCode,
                customCurrencyLabel = validated.customCurrencyLabel,
                hasReceiptPhoto = validated.hasReceiptPhoto,
                receiptPhotoUri = validated.receiptPhotoUri,
                notes = validated.notes,
                createdAtValue = FieldValue.serverTimestamp(),
                updatedAtValue = FieldValue.serverTimestamp(),
            )

            val operations = ArrayList<InvoiceBatchOp>(validatedLines.size + 1)
            operations.add(InvoiceBatchOp.SetParent(invoiceId, parentPayload))
            validatedLines.forEachIndexed { slot, line ->
                operations.add(
                    InvoiceBatchOp.SetLineItem(
                        invoiceId = invoiceId,
                        slot = slot,
                        payload = InvoiceV2Codec.encodeV2LineItem(
                            userId = uid,
                            invoiceId = invoiceId,
                            slot = slot,
                            revision = 1,
                            line = line,
                            updatedAtValue = FieldValue.serverTimestamp(),
                        ),
                    )
                )
            }

            // Re-validate session UID before commit and after commit
            requireUserId(uid)
            invoiceDataSource.commitBatch(uid, operations)
            recordBatchMetrics(writes = operations.size.toLong(), deletes = 0L)
            requireUserId(uid)

            Result.success(invoiceId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (db != null) handleFirestoreError(e, OperationType.CREATE, docPath)
            Result.failure(e)
        }
    }

    suspend fun updateInvoice(
        userId: String,
        invoiceId: String,
        title: String,
        amount: Double,
        categories: List<InvoiceCategory>,
        hasReceiptPhoto: Boolean,
        receiptPhotoUri: String?,
        notes: String?,
        lineItems: List<InvoiceLineItem>,
        invoiceDateMs: Long,
        currencyCode: InvoiceCurrencyCode = InvoiceCurrencyCode.TRY,
        customCurrencyLabel: String? = null,
        editBase: InvoiceEditBase? = null,
        reconcileAmbiguous: Boolean = false,
    ): Result<Unit> {
        val docPath = "users/$userId/invoices/$invoiceId"
        return try {
            val uid = requireUserId(userId)
            require(InvoiceV2Codec.isValidId(invoiceId)) { "Invalid invoice ID" }
            if (editBase != null) {
                require(editBase.invoiceId == invoiceId) { "editBase invoiceId mismatch" }
            }

            val validated = InvoiceDraftLogic.validateSnapshotForPersistence(
                title = title,
                amount = amount,
                categories = categories,
                lineItems = lineItems,
                currencyCode = currencyCode,
                customCurrencyLabel = customCurrencyLabel,
                invoiceDateMs = invoiceDateMs,
                hasReceiptPhoto = hasReceiptPhoto,
                receiptPhotoUri = receiptPhotoUri,
                notes = notes,
            )
            val validatedLines = InvoiceV2Codec.validateLineItemsForV2Write(validated.lineItems)

            val resolvedBase = editBase ?: run {
                val parentLookup = invoiceDataSource.getInvoiceParentResult(uid, invoiceId, fromServer = true)
                requireUserId(uid)
                if (parentLookup.isFromCache || parentLookup.hasPendingWrites) {
                    throw InvoiceAuthoritativeReadException("تعذر التحقق من أحدث إصدار للفاتورة على الخادم؛ حاول مرة أخرى.")
                }
                val rawParent = parentLookup.document
                    ?: throw InvoiceConflictException("الفاتورة غير موجودة أو تم حذفها")
                if (rawParent.isFromCache || rawParent.hasPendingWrites) {
                    throw InvoiceAuthoritativeReadException("تعذر التحقق من أحدث إصدار للفاتورة على الخادم؛ حاول مرة أخرى.")
                }
                parentDocsReadCount.incrementAndGet()
                when (val decoded = InvoiceV2Codec.decodeParentDocument(rawParent.id, rawParent.data, uid)) {
                    is InvoiceV2Codec.DecodedParent.V2Active -> InvoiceEditBase(
                        invoiceId = decoded.invoiceId,
                        storageFormat = InvoiceStorageFormat.V2_SUBCOLLECTION,
                        baseRevision = decoded.revision,
                        baseItemCount = decoded.itemCount,
                        originalCreatedAt = decoded.createdAt,
                        originalInvoiceDateMs = decoded.invoiceDateMs,
                    )
                    is InvoiceV2Codec.DecodedParent.LegacyV1 -> decoded.invoice.toEditBase()
                    is InvoiceV2Codec.DecodedParent.V2DeletedTombstone ->
                        throw InvoiceConflictException("تم حذف هذه الفاتورة مسبقاً ولا يمكن تعديلها")
                    is InvoiceV2Codec.DecodedParent.Invalid ->
                        throw InvoiceDataIntegrityException(decoded.invoiceId, decoded.reason)
                }
            }

            when (resolvedBase.storageFormat) {
                InvoiceStorageFormat.V2_SUBCOLLECTION -> {
                    val expectedBaseRev = resolvedBase.baseRevision
                        ?: throw InvoiceConflictException("بيانات إصدار الفاتورة غير متوفرة")
                    val currentLookup = invoiceDataSource.getInvoiceParentResult(uid, invoiceId, fromServer = true)
                    requireUserId(uid)
                    if (currentLookup.isFromCache || currentLookup.hasPendingWrites) {
                        throw InvoiceAuthoritativeReadException("تعذر التحقق من أحدث إصدار للفاتورة على الخادم؛ حاول مرة أخرى.")
                    }
                    val currentRaw = currentLookup.document
                        ?: throw InvoiceConflictException("تم حذف الفاتورة من جلسة أخرى")
                    if (currentRaw.isFromCache || currentRaw.hasPendingWrites) {
                        throw InvoiceAuthoritativeReadException("تعذر التحقق من أحدث إصدار للفاتورة على الخادم؛ حاول مرة أخرى.")
                    }
                    parentDocsReadCount.incrementAndGet()
                    val currentDecoded = InvoiceV2Codec.decodeParentDocument(currentRaw.id, currentRaw.data, uid)
                    if (currentDecoded !is InvoiceV2Codec.DecodedParent.V2Active) {
                        throw InvoiceConflictException("تغيّرت حالة الفاتورة أو تم حذفها قبل الحفظ")
                    }
                    val nextRevision = try {
                        Math.addExact(expectedBaseRev, 1)
                    } catch (e: ArithmeticException) {
                        throw InvoiceArithmeticOverflowException("Revision overflow", e)
                    }
                    if (currentDecoded.revision == nextRevision && reconcileAmbiguous) {
                        // Authoritative verification for ambiguous UPDATE retries: confirm ONLY if
                        // server is at exact nextRevision with identical owner, itemCount, and
                        // ordered line-item/header intent (zero unnecessary remote mutation).
                        val existingChildrenSnap = invoiceDataSource.getInvoiceLineItems(uid, invoiceId, fromServer = true)
                        requireUserId(uid)
                        if (existingChildrenSnap.isFromCache ||
                            existingChildrenSnap.hasPendingWrites ||
                            existingChildrenSnap.documents.any { it.isFromCache || it.hasPendingWrites }
                        ) {
                            throw InvoiceAuthoritativeReadException("تعذر التحقق من بنود الفاتورة على الخادم؛ حاول مرة أخرى.")
                        }
                        childDocsReadCount.addAndGet(existingChildrenSnap.documents.size.toLong())
                        when (val asm = InvoiceV2Codec.assembleV2Invoice(currentDecoded, existingChildrenSnap.documents, uid)) {
                            is InvoiceV2Codec.AssembleV2Result.Corrupt -> {
                                throw InvoiceDataIntegrityException(asm.invoiceId, asm.reason)
                            }
                            is InvoiceV2Codec.AssembleV2Result.RevisionMismatch -> {
                                throw InvoiceAuthoritativeReadException("بنود الفاتورة قيد المزامنة على الخادم؛ حاول مرة أخرى.")
                            }
                            is InvoiceV2Codec.AssembleV2Result.Success -> {
                                val expectedIntent = normalizeCreateIntent(validated, validatedLines)
                                val persistedIntent = buildPersistedCreateIntent(currentDecoded, asm.invoice)
                                    ?: throw InvoiceDataIntegrityException(invoiceId, "incomplete_persisted_intent")
                                if (currentDecoded.userId == uid &&
                                    currentDecoded.invoiceId == invoiceId &&
                                    currentDecoded.itemCount == expectedIntent.lineItems.size &&
                                    persistedIntent == expectedIntent
                                ) {
                                    requireUserId(uid)
                                    evictOtherRevisions(uid, invoiceId, keepRevision = null)
                                    return Result.success(Unit)
                                }
                                throw InvoiceConflictException("تم تعديل هذه الفاتورة من مكان آخر ببيانات مختلفة. أعد فتحها قبل الحفظ.")
                            }
                        }
                    }
                    if (currentDecoded.revision != expectedBaseRev) {
                        throw InvoiceConflictException("تم تعديل هذه الفاتورة من مكان آخر. أعد فتحها قبل الحفظ.")
                    }

                    val existingChildrenSnap = invoiceDataSource.getInvoiceLineItems(uid, invoiceId, fromServer = true)
                    requireUserId(uid)
                    if (existingChildrenSnap.isFromCache ||
                        existingChildrenSnap.hasPendingWrites ||
                        existingChildrenSnap.documents.any { it.isFromCache || it.hasPendingWrites }
                    ) {
                        throw InvoiceAuthoritativeReadException("تعذر التحقق من بنود الفاتورة على الخادم؛ حاول مرة أخرى.")
                    }
                    childDocsReadCount.addAndGet(existingChildrenSnap.documents.size.toLong())

                    val preservedCreatedAt = resolvedBase.originalCreatedAt ?: currentDecoded.createdAt
                    val parentPayload = InvoiceV2Codec.encodeV2ActiveParent(
                        userId = uid,
                        revision = nextRevision,
                        itemCount = validatedLines.size,
                        invoiceDateMs = validated.invoiceDateMs,
                        currencyCode = validated.currencyCode,
                        customCurrencyLabel = validated.customCurrencyLabel,
                        hasReceiptPhoto = validated.hasReceiptPhoto,
                        receiptPhotoUri = validated.receiptPhotoUri,
                        notes = validated.notes,
                        createdAtValue = preservedCreatedAt,
                        updatedAtValue = FieldValue.serverTimestamp(),
                    )

                    val operations = ArrayList<InvoiceBatchOp>(validatedLines.size + currentDecoded.itemCount + 1)
                    operations.add(InvoiceBatchOp.SetParent(invoiceId, parentPayload))
                    validatedLines.forEachIndexed { slot, line ->
                        operations.add(
                            InvoiceBatchOp.SetLineItem(
                                invoiceId = invoiceId,
                                slot = slot,
                                payload = InvoiceV2Codec.encodeV2LineItem(
                                    userId = uid,
                                    invoiceId = invoiceId,
                                    slot = slot,
                                    revision = nextRevision,
                                    line = line,
                                    updatedAtValue = FieldValue.serverTimestamp(),
                                ),
                            )
                        )
                    }

                    // Collect every obsolete slot >= new itemCount (both canonical & any unexpected live slots)
                    val obsoleteSlots = linkedSetOf<Int>()
                    for (slot in validatedLines.size until currentDecoded.itemCount) {
                        obsoleteSlots.add(slot)
                    }
                    for (doc in existingChildrenSnap.documents) {
                        val parsedSlot = doc.id.toIntOrNull()
                        if (parsedSlot != null && parsedSlot >= validatedLines.size && parsedSlot < InvoiceV2Codec.MAX_LINE_ITEMS) {
                            obsoleteSlots.add(parsedSlot)
                        }
                    }
                    for (obsoleteSlot in obsoleteSlots.sorted()) {
                        operations.add(InvoiceBatchOp.DeleteLineItem(invoiceId, obsoleteSlot))
                    }

                    requireUserId(uid)
                    invoiceDataSource.commitBatch(uid, operations)
                    recordBatchMetrics(
                        writes = (1 + validatedLines.size).toLong(),
                        deletes = obsoleteSlots.size.toLong(),
                    )
                    requireUserId(uid)
                    evictOtherRevisions(uid, invoiceId, keepRevision = null)
                    Result.success(Unit)
                }

                InvoiceStorageFormat.LEGACY_V1 -> {
                    // Authoritative reconciliation for ambiguous LEGACY_V1 -> V2 rev=1 upgrade retries.
                    if (reconcileAmbiguous) {
                        val lookup = invoiceDataSource.getInvoiceParentResult(uid, invoiceId, fromServer = true)
                        requireUserId(uid)
                        if (lookup.isFromCache || lookup.hasPendingWrites) {
                            throw InvoiceAuthoritativeReadException("تعذر التحقق من حالة ترقية الفاتورة على الخادم؛ حاول مرة أخرى.")
                        }
                        val raw = lookup.document
                            ?: throw InvoiceConflictException("تم حذف الفاتورة السابقة قبل التحديث")
                        if (raw.isFromCache || raw.hasPendingWrites) {
                            throw InvoiceAuthoritativeReadException("تعذر التحقق من حالة ترقية الفاتورة على الخادم؛ حاول مرة أخرى.")
                        }
                        parentDocsReadCount.incrementAndGet()
                        when (val preDecoded = InvoiceV2Codec.decodeParentDocument(raw.id, raw.data, uid)) {
                            is InvoiceV2Codec.DecodedParent.V2Active -> {
                                if (preDecoded.userId != uid || preDecoded.invoiceId != invoiceId || preDecoded.revision != 1) {
                                    throw InvoiceConflictException("تم تحديث الفاتورة السابقة مسبقاً من جلسة أخرى")
                                }
                                val existingChildrenSnap = invoiceDataSource.getInvoiceLineItems(uid, invoiceId, fromServer = true)
                                requireUserId(uid)
                                if (existingChildrenSnap.isFromCache ||
                                    existingChildrenSnap.hasPendingWrites ||
                                    existingChildrenSnap.documents.any { it.isFromCache || it.hasPendingWrites }
                                ) {
                                    throw InvoiceAuthoritativeReadException("تعذر التحقق من بنود الفاتورة على الخادم؛ حاول مرة أخرى.")
                                }
                                childDocsReadCount.addAndGet(existingChildrenSnap.documents.size.toLong())
                                when (val asm = InvoiceV2Codec.assembleV2Invoice(preDecoded, existingChildrenSnap.documents, uid)) {
                                    is InvoiceV2Codec.AssembleV2Result.Corrupt -> {
                                        throw InvoiceDataIntegrityException(asm.invoiceId, asm.reason)
                                    }
                                    is InvoiceV2Codec.AssembleV2Result.RevisionMismatch -> {
                                        throw InvoiceAuthoritativeReadException("بنود الفاتورة قيد المزامنة على الخادم؛ حاول مرة أخرى.")
                                    }
                                    is InvoiceV2Codec.AssembleV2Result.Success -> {
                                        val expectedIntent = normalizeCreateIntent(validated, validatedLines)
                                        val persistedIntent = buildPersistedCreateIntent(preDecoded, asm.invoice)
                                            ?: throw InvoiceDataIntegrityException(invoiceId, "incomplete_persisted_intent")
                                        if (preDecoded.itemCount == expectedIntent.lineItems.size &&
                                            persistedIntent == expectedIntent
                                        ) {
                                            requireUserId(uid)
                                            evictOtherRevisions(uid, invoiceId, keepRevision = null)
                                            return Result.success(Unit)
                                        }
                                        throw InvoiceConflictException("تم تحديث الفاتورة السابقة مسبقاً ببيانات مختلفة")
                                    }
                                }
                            }
                            is InvoiceV2Codec.DecodedParent.V2DeletedTombstone -> {
                                throw InvoiceConflictException("تم حذف الفاتورة السابقة قبل التحديث")
                            }
                            is InvoiceV2Codec.DecodedParent.Invalid -> {
                                throw InvoiceDataIntegrityException(preDecoded.invoiceId, preDecoded.reason)
                            }
                            is InvoiceV2Codec.DecodedParent.LegacyV1 -> {
                                // Still Legacy V1 on server -> fall through to atomic CAS upgrade.
                            }
                        }
                    }

                    // Explicit compare-and-set atomic upgrade from Legacy V1 -> V2 revision 1
                    val expectedFingerprint = resolvedBase.legacyFingerprint
                    requireUserId(uid)
                    invoiceDataSource.upgradeLegacyV1ToV2Cas(uid, invoiceId) { currentServerParent ->
                        val raw = currentServerParent
                            ?: throw InvoiceConflictException("تم حذف الفاتورة السابقة قبل التحديث")
                        val decoded = InvoiceV2Codec.decodeParentDocument(raw.id, raw.data, uid)
                        if (decoded !is InvoiceV2Codec.DecodedParent.LegacyV1) {
                            throw InvoiceConflictException("تم تحديث الفاتورة السابقة مسبقاً من جلسة أخرى")
                        }
                        if (expectedFingerprint != null && decoded.invoice.legacyFingerprint != expectedFingerprint) {
                            throw InvoiceConflictException("تغيّرت بيانات الفاتورة السابقة قبل الحفظ. أعد فتحها.")
                        }
                        val preservedCreatedAt = decoded.invoice.createdAt
                            ?: throw InvoiceDataIntegrityException(invoiceId, "legacy_missing_createdAt")
                        val v2ParentPayload = InvoiceV2Codec.encodeV2ActiveParent(
                            userId = uid,
                            revision = 1,
                            itemCount = validatedLines.size,
                            invoiceDateMs = validated.invoiceDateMs,
                            currencyCode = validated.currencyCode,
                            customCurrencyLabel = validated.customCurrencyLabel,
                            hasReceiptPhoto = validated.hasReceiptPhoto,
                            receiptPhotoUri = validated.receiptPhotoUri,
                            notes = validated.notes,
                            createdAtValue = preservedCreatedAt,
                            updatedAtValue = FieldValue.serverTimestamp(),
                        )
                        val v2LinePayloads = validatedLines.mapIndexed { slot, line ->
                            slot to InvoiceV2Codec.encodeV2LineItem(
                                userId = uid,
                                invoiceId = invoiceId,
                                slot = slot,
                                revision = 1,
                                line = line,
                                updatedAtValue = FieldValue.serverTimestamp(),
                            )
                        }
                        v2ParentPayload to v2LinePayloads
                    }
                    recordBatchMetrics(writes = (1 + validatedLines.size).toLong(), deletes = 0L)
                    requireUserId(uid)
                    evictOtherRevisions(uid, invoiceId, keepRevision = null)
                    Result.success(Unit)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (db != null) handleFirestoreError(e, OperationType.UPDATE, docPath)
            Result.failure(e)
        }
    }

    suspend fun deleteInvoice(
        userId: String,
        invoiceId: String,
        editBase: InvoiceEditBase? = null,
        reconcileAmbiguous: Boolean = false,
    ): Result<Unit> {
        val docPath = "users/$userId/invoices/$invoiceId"
        return try {
            val uid = requireUserId(userId)
            require(InvoiceV2Codec.isValidId(invoiceId)) { "Invalid invoice ID" }
            if (editBase != null) {
                require(editBase.invoiceId == invoiceId) { "editBase invoiceId mismatch" }
            }

            val currentLookup = invoiceDataSource.getInvoiceParentResult(uid, invoiceId, fromServer = true)
            requireUserId(uid)
            if (currentLookup.isFromCache || currentLookup.hasPendingWrites) {
                throw InvoiceAuthoritativeReadException("تعذر التحقق من حالة الفاتورة على الخادم قبل الحذف؛ حاول مرة أخرى.")
            }
            val currentRaw = currentLookup.document
            if (currentRaw == null) {
                if (reconcileAmbiguous && editBase?.storageFormat == InvoiceStorageFormat.LEGACY_V1) {
                    requireUserId(uid)
                    evictOtherRevisions(uid, invoiceId, keepRevision = null)
                    return Result.success(Unit)
                }
                throw InvoiceConflictException("الفاتورة غير موجودة أو تم حذفها مسبقاً")
            }
            if (currentRaw.isFromCache || currentRaw.hasPendingWrites) {
                throw InvoiceAuthoritativeReadException("تعذر التحقق من حالة الفاتورة على الخادم قبل الحذف؛ حاول مرة أخرى.")
            }
            parentDocsReadCount.incrementAndGet()

            when (val decoded = InvoiceV2Codec.decodeParentDocument(currentRaw.id, currentRaw.data, uid)) {
                is InvoiceV2Codec.DecodedParent.V2Active -> {
                    if (editBase != null) {
                        if (editBase.storageFormat != InvoiceStorageFormat.V2_SUBCOLLECTION ||
                            editBase.baseRevision != decoded.revision
                        ) {
                            throw InvoiceConflictException("تم تعديل الفاتورة من جلسة أخرى قبل الحذف")
                        }
                    }
                    val existingChildrenSnap = invoiceDataSource.getInvoiceLineItems(uid, invoiceId, fromServer = true)
                    requireUserId(uid)
                    if (existingChildrenSnap.isFromCache ||
                        existingChildrenSnap.hasPendingWrites ||
                        existingChildrenSnap.documents.any { it.isFromCache || it.hasPendingWrites }
                    ) {
                        throw InvoiceAuthoritativeReadException("تعذر التحقق من بنود الفاتورة على الخادم قبل الحذف؛ حاول مرة أخرى.")
                    }
                    childDocsReadCount.addAndGet(existingChildrenSnap.documents.size.toLong())

                    val nextRevision = try {
                        Math.addExact(decoded.revision, 1)
                    } catch (e: ArithmeticException) {
                        throw InvoiceArithmeticOverflowException("Revision overflow", e)
                    }
                    val tombstonePayload = InvoiceV2Codec.encodeV2DeletedTombstone(
                        userId = uid,
                        revision = nextRevision,
                        createdAtValue = decoded.createdAt,
                        updatedAtValue = FieldValue.serverTimestamp(),
                        deletedAtValue = FieldValue.serverTimestamp(),
                    )

                    val slotsToDelete = linkedSetOf<Int>()
                    for (slot in 0 until decoded.itemCount) {
                        slotsToDelete.add(slot)
                    }
                    for (doc in existingChildrenSnap.documents) {
                        val parsed = doc.id.toIntOrNull()
                        if (parsed != null && parsed in 0 until InvoiceV2Codec.MAX_LINE_ITEMS) {
                            slotsToDelete.add(parsed)
                        }
                    }

                    val operations = ArrayList<InvoiceBatchOp>(1 + slotsToDelete.size)
                    operations.add(InvoiceBatchOp.SetParent(invoiceId, tombstonePayload))
                    for (slot in slotsToDelete.sorted()) {
                        operations.add(InvoiceBatchOp.DeleteLineItem(invoiceId, slot))
                    }

                    requireUserId(uid)
                    invoiceDataSource.commitBatch(uid, operations)
                    recordBatchMetrics(writes = 1L, deletes = slotsToDelete.size.toLong())
                    requireUserId(uid)
                    evictOtherRevisions(uid, invoiceId, keepRevision = null)
                    Result.success(Unit)
                }

                is InvoiceV2Codec.DecodedParent.LegacyV1 -> {
                    if (editBase != null) {
                        if (editBase.storageFormat != InvoiceStorageFormat.LEGACY_V1) {
                            throw InvoiceConflictException("تغيّر تنسيق الفاتورة قبل الحذف")
                        }
                        if (editBase.legacyFingerprint != null &&
                            editBase.legacyFingerprint != decoded.invoice.legacyFingerprint
                        ) {
                            throw InvoiceConflictException("تغيّرت الفاتورة السابقة قبل الحذف")
                        }
                    }
                    val expectedFingerprint = editBase?.legacyFingerprint
                        ?: decoded.invoice.legacyFingerprint
                        ?: throw InvoiceConflictException("تعذر التحقق من بصمة الفاتورة السابقة قبل الحذف")
                    requireUserId(uid)
                    // Atomic CAS transaction verifying owner, Legacy V1 format, and exact fingerprint before physical delete (A08).
                    invoiceDataSource.deleteLegacyParentCas(uid, invoiceId) { currentServerParent ->
                        val raw = currentServerParent
                            ?: throw InvoiceConflictException("الفاتورة غير موجودة أو تم حذفها مسبقاً")
                        if (raw.isFromCache || raw.hasPendingWrites) {
                            throw InvoiceAuthoritativeReadException("تعذر التحقق من حالة الفاتورة على الخادم قبل الحذف")
                        }
                        when (val txDecoded = InvoiceV2Codec.decodeParentDocument(raw.id, raw.data, uid)) {
                            is InvoiceV2Codec.DecodedParent.LegacyV1 -> {
                                if (txDecoded.invoice.legacyFingerprint != expectedFingerprint) {
                                    throw InvoiceConflictException("تغيّرت الفاتورة السابقة قبل الحذف")
                                }
                            }
                            is InvoiceV2Codec.DecodedParent.V2Active,
                            is InvoiceV2Codec.DecodedParent.V2DeletedTombstone -> {
                                throw InvoiceConflictException("تغيّر تنسيق الفاتورة أو تم تحديثها قبل الحذف")
                            }
                            is InvoiceV2Codec.DecodedParent.Invalid -> {
                                throw InvoiceDataIntegrityException(txDecoded.invoiceId, txDecoded.reason)
                            }
                        }
                    }
                    recordBatchMetrics(writes = 0L, deletes = 1L)
                    requireUserId(uid)
                    evictOtherRevisions(uid, invoiceId, keepRevision = null)
                    Result.success(Unit)
                }

                is InvoiceV2Codec.DecodedParent.V2DeletedTombstone -> {
                    if (reconcileAmbiguous &&
                        editBase?.storageFormat == InvoiceStorageFormat.V2_SUBCOLLECTION &&
                        editBase.baseRevision != null
                    ) {
                        val expectedTombstoneRev = try {
                            Math.addExact(editBase.baseRevision, 1)
                        } catch (e: ArithmeticException) {
                            throw InvoiceArithmeticOverflowException("Revision overflow", e)
                        }
                        if (decoded.userId == uid &&
                            decoded.invoiceId == invoiceId &&
                            decoded.revision == expectedTombstoneRev
                        ) {
                            val childrenSnap = invoiceDataSource.getInvoiceLineItems(uid, invoiceId, fromServer = true)
                            requireUserId(uid)
                            if (childrenSnap.isFromCache ||
                                childrenSnap.hasPendingWrites ||
                                childrenSnap.documents.any { it.isFromCache || it.hasPendingWrites }
                            ) {
                                throw InvoiceAuthoritativeReadException("تعذر التحقق من حذف بنود الفاتورة على الخادم؛ حاول مرة أخرى.")
                            }
                            if (childrenSnap.documents.isEmpty()) {
                                evictOtherRevisions(uid, invoiceId, keepRevision = null)
                                return Result.success(Unit)
                            }
                            throw InvoiceAuthoritativeReadException("لا تزال بعض بنود الفاتورة المحذوفة قيد التنظيف على الخادم؛ حاول مرة أخرى.")
                        }
                    }
                    throw InvoiceConflictException("تم حذف هذه الفاتورة مسبقاً")
                }

                is InvoiceV2Codec.DecodedParent.Invalid -> {
                    throw InvoiceDataIntegrityException(decoded.invoiceId, decoded.reason)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (db != null) handleFirestoreError(e, OperationType.DELETE, docPath)
            Result.failure(e)
        }
    }

    private fun recordBatchMetrics(writes: Long, deletes: Long) {
        batchCommitsCount.incrementAndGet()
        batchWritesCount.addAndGet(writes)
        batchDeletesCount.addAndGet(deletes)
    }

    internal fun normalizeIncomeCreateIntent(
        amount: Double,
        periodType: CyclePeriod,
        cycleLabel: String,
        cycleStartLabel: String,
        source: String?,
        recordedAtMs: Long,
    ): NormalizedIncomeCreateIntent {
        val amountMinor = InvoiceDraftLogic.doubleToExactMinorUnitsStrict(amount)
            ?: throw IllegalArgumentException("Income amount must be finite with at most 2 decimal places")
        require(amountMinor in 1L..InvoiceV2Codec.MAX_AMOUNT_MINOR) { "Income amount out of bounds" }
        val cleanLabel = cycleLabel.trim()
        require(cleanLabel.isNotEmpty() && cleanLabel.length <= MAX_CYCLE_LABEL_LENGTH) {
            "Cycle label invalid"
        }
        val cleanStartLabel = cycleStartLabel.trim()
        require(cleanStartLabel.length <= MAX_CYCLE_START_LABEL_LENGTH) {
            "Cycle start label invalid"
        }
        val cleanSource = source?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanSource != null) {
            require(cleanSource.length <= MAX_INCOME_SOURCE_LENGTH) { "Income source invalid" }
        }
        require(recordedAtMs in 1L..InvoiceV2Codec.MAX_INVOICE_DATE_MS) {
            "Income recordedAtMs out of bounds"
        }
        return NormalizedIncomeCreateIntent(
            amountMinor = amountMinor,
            periodType = periodType,
            cycleLabel = cleanLabel,
            cycleStartLabel = cleanStartLabel,
            source = cleanSource,
            recordedAtMs = recordedAtMs,
        )
    }

    private fun buildPersistedIncomeIntent(record: IncomeRecord): NormalizedIncomeCreateIntent? {
        val amountMinor = InvoiceDraftLogic.doubleToExactMinorUnitsStrict(record.amount) ?: return null
        val period = CyclePeriod.fromWireStrict(record.periodType) ?: return null
        return NormalizedIncomeCreateIntent(
            amountMinor = amountMinor,
            periodType = period,
            cycleLabel = record.cycleLabel.trim(),
            cycleStartLabel = record.cycleStartLabel.trim(),
            source = record.source?.trim()?.takeIf { it.isNotEmpty() },
            recordedAtMs = record.recordedAtMs,
        )
    }

    private fun encodeIncomePayload(
        uid: String,
        intent: NormalizedIncomeCreateIntent,
    ): Map<String, Any> {
        val rawPayload = mutableMapOf<String, Any?>(
            "userId" to uid,
            "amount" to InvoiceDraftLogic.minorUnitsToDouble(intent.amountMinor),
            "periodType" to intent.periodType.wireValue,
            "cycleLabel" to intent.cycleLabel,
            "cycleStartLabel" to intent.cycleStartLabel,
            "source" to intent.source,
            "recordedAtMs" to intent.recordedAtMs,
            "createdAt" to FieldValue.serverTimestamp(),
            "updatedAt" to FieldValue.serverTimestamp(),
        )
        @Suppress("UNCHECKED_CAST")
        return rawPayload.filterValues { it != null } as Map<String, Any>
    }

    suspend fun addIncomeWithPeriod(
        userId: String,
        amount: Double,
        periodType: CyclePeriod,
        cycleLabel: String,
        cycleStartLabel: String,
        source: String?,
        recordedAtMs: Long = System.currentTimeMillis(),
        pendingIncomeId: String? = null,
        expectedSubmittedIntent: NormalizedIncomeCreateIntent? = null,
        skipPeriodReplayIfIncomeAlreadyCommitted: Boolean = false,
    ): Result<IncomeSaveOutcome> {
        var docPath = "users/$userId/incomes"
        return try {
            val uid = requireUserId(userId)
            val currentIntent = normalizeIncomeCreateIntent(
                amount = amount,
                periodType = periodType,
                cycleLabel = cycleLabel,
                cycleStartLabel = cycleStartLabel,
                source = source,
                recordedAtMs = recordedAtMs,
            )
            val originalIntent = expectedSubmittedIntent ?: currentIntent
            val dataSource = requireIncomeDataSource()

            val incomeId = if (pendingIncomeId != null) {
                require(InvoiceV2Codec.isValidId(pendingIncomeId)) { "Invalid pendingIncomeId" }
                pendingIncomeId
            } else {
                dataSource.generateIncomeId(uid)
            }
            require(InvoiceV2Codec.isValidId(incomeId)) { "Generated income ID invalid" }
            docPath = "users/$uid/incomes/$incomeId"

            if (pendingIncomeId != null) {
                requireUserId(uid)
                val lookup = dataSource.getIncomeResult(uid, incomeId, fromServer = true)
                requireUserId(uid)
                if (lookup.isFromCache || lookup.hasPendingWrites) {
                    throw InvoiceAuthoritativeReadException(
                        "تعذر التحقق من حالة حفظ سجل الدخل على الخادم؛ تحقق من الاتصال وحاول مرة أخرى."
                    )
                }
                val existingDoc = lookup.document
                if (existingDoc != null) {
                    if (existingDoc.isFromCache || existingDoc.hasPendingWrites) {
                        throw InvoiceAuthoritativeReadException(
                            "تعذر التحقق من حالة حفظ سجل الدخل على الخادم؛ تحقق من الاتصال وحاول مرة أخرى."
                        )
                    }
                    val decodedExisting = decodeIncomeRecordStrict(existingDoc, uid)
                    val persistedIntent = buildPersistedIncomeIntent(decodedExisting)
                        ?: throw IncomeDataIntegrityException(incomeId, "incomplete_persisted_income")
                    if (persistedIntent == originalIntent && persistedIntent == currentIntent) {
                        if (skipPeriodReplayIfIncomeAlreadyCommitted) {
                            requireUserId(uid)
                            return Result.success(IncomeSaveOutcome.FullSuccess(incomeId))
                        }
                        // Income already committed on server; only reconcile selectedPeriod preference
                        // without writing a duplicate income record (A04).
                        val prefRes = updateSelectedPeriod(uid, originalIntent.periodType)
                        requireUserId(uid)
                        return if (prefRes.isSuccess) {
                            Result.success(IncomeSaveOutcome.FullSuccess(incomeId))
                        } else {
                            Result.success(
                                IncomeSaveOutcome.IncomeSavedPeriodUpdateFailed(
                                    incomeId = incomeId,
                                    periodType = originalIntent.periodType,
                                    cause = prefRes.exceptionOrNull(),
                                )
                            )
                        }
                    }
                    throw InvoiceConflictException(
                        "تم حفظ سجل دخل مسبقاً بنفس العملية ببيانات مختلفة؛ ابدأ عملية جديدة."
                    )
                } else if (expectedSubmittedIntent != null && currentIntent != expectedSubmittedIntent) {
                    throw InvoiceConflictException(
                        "تغيّرت بيانات الدخل عن العملية المعلّقة السابقة؛ استعد البيانات الأصلية أو ابدأ عملية جديدة."
                    )
                }
            }

            val payload = encodeIncomePayload(uid, originalIntent)
            requireUserId(uid)
            try {
                dataSource.commitIncomeAndPeriodAtomic(
                    uid = uid,
                    incomeId = incomeId,
                    incomePayload = payload,
                    period = originalIntent.periodType,
                    buildInitialProfile = { p -> buildInitialProfilePayload(uid, p) },
                    verifyBeforeCommit = { existingInTx ->
                        if (existingInTx == null) {
                            true
                        } else {
                            val decoded = decodeIncomeRecordStrict(existingInTx, uid)
                            val persisted = buildPersistedIncomeIntent(decoded)
                                ?: throw IncomeDataIntegrityException(incomeId, "incomplete_persisted_income")
                            if (persisted == originalIntent && persisted == currentIntent) {
                                false
                            } else {
                                throw InvoiceConflictException(
                                    "تم حفظ سجل دخل مسبقاً بنفس العملية ببيانات مختلفة؛ ابدأ عملية جديدة."
                                )
                            }
                        }
                    },
                )
            } catch (prefErr: IncomePreferenceUpdateException) {
                requireUserId(uid)
                return Result.success(
                    IncomeSaveOutcome.IncomeSavedPeriodUpdateFailed(
                        incomeId = prefErr.incomeId,
                        periodType = prefErr.periodType,
                        cause = prefErr.cause,
                    )
                )
            }
            requireUserId(uid)
            Result.success(IncomeSaveOutcome.FullSuccess(incomeId))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (db != null) handleFirestoreError(e, OperationType.CREATE, docPath)
            Result.failure(e)
        }
    }

    suspend fun addIncome(
        userId: String,
        amount: Double,
        periodType: CyclePeriod,
        cycleLabel: String,
        cycleStartLabel: String,
        source: String?,
        recordedAtMs: Long = System.currentTimeMillis(),
        pendingIncomeId: String? = null,
        expectedSubmittedIntent: NormalizedIncomeCreateIntent? = null,
    ): Result<Unit> = addIncomeWithPeriod(
        userId = userId,
        amount = amount,
        periodType = periodType,
        cycleLabel = cycleLabel,
        cycleStartLabel = cycleStartLabel,
        source = source,
        recordedAtMs = recordedAtMs,
        pendingIncomeId = pendingIncomeId,
        expectedSubmittedIntent = expectedSubmittedIntent,
    ).map { }

    /**
     * Narrow historical income commit used strictly for consented Guest-to-Account transfer:
     * writes `/users/{uid}/incomes/{incomeId}` with exact cents and idempotent CAS replay protection
     * WITHOUT modifying `/users/{uid}.selectedPeriod`.
     */
    suspend fun addHistoricalIncomeOnly(
        userId: String,
        amount: Double,
        periodType: CyclePeriod,
        cycleLabel: String,
        cycleStartLabel: String,
        source: String?,
        recordedAtMs: Long,
        pendingIncomeId: String,
        expectedSubmittedIntent: NormalizedIncomeCreateIntent? = null,
    ): Result<String> {
        val docPath = "users/$userId/incomes/$pendingIncomeId"
        return try {
            val uid = requireUserId(userId)
            require(InvoiceV2Codec.isValidId(pendingIncomeId)) { "Invalid pendingIncomeId" }
            val currentIntent = normalizeIncomeCreateIntent(
                amount = amount,
                periodType = periodType,
                cycleLabel = cycleLabel,
                cycleStartLabel = cycleStartLabel,
                source = source,
                recordedAtMs = recordedAtMs,
            )
            val originalIntent = expectedSubmittedIntent ?: currentIntent
            val dataSource = requireIncomeDataSource()

            requireUserId(uid)
            val lookup = dataSource.getIncomeResult(uid, pendingIncomeId, fromServer = true)
            requireUserId(uid)
            if (lookup.isFromCache || lookup.hasPendingWrites) {
                throw InvoiceAuthoritativeReadException(
                    "تعذر التحقق من سجل الدخل التاريخي على الخادم؛ تحقق من الاتصال وحاول مرة أخرى."
                )
            }
            val existingDoc = lookup.document
            if (existingDoc != null) {
                if (existingDoc.isFromCache || existingDoc.hasPendingWrites) {
                    throw InvoiceAuthoritativeReadException(
                        "تعذر التحقق من سجل الدخل التاريخي على الخادم؛ تحقق من الاتصال وحاول مرة أخرى."
                    )
                }
                val decodedExisting = decodeIncomeRecordStrict(existingDoc, uid)
                val persistedIntent = buildPersistedIncomeIntent(decodedExisting)
                    ?: throw IncomeDataIntegrityException(pendingIncomeId, "incomplete_persisted_income")
                if (persistedIntent == originalIntent && persistedIntent == currentIntent) {
                    return Result.success(pendingIncomeId)
                }
                throw InvoiceConflictException(
                    "تم حفظ سجل دخل مسبقاً بنفس المعرف ببيانات مختلفة؛ تم إيقاف الكتابة."
                )
            } else if (expectedSubmittedIntent != null && currentIntent != expectedSubmittedIntent) {
                throw InvoiceConflictException(
                    "تغيّرت بيانات سجل الدخل المنقول عن النسخة الأصلية؛ تم إيقاف الكتابة."
                )
            }

            val payload = encodeIncomePayload(uid, originalIntent)
            requireUserId(uid)
            dataSource.commitHistoricalIncomeOnly(
                uid = uid,
                incomeId = pendingIncomeId,
                incomePayload = payload,
                verifyBeforeCommit = { existingInTx ->
                    if (existingInTx == null) {
                        true
                    } else {
                        val decoded = decodeIncomeRecordStrict(existingInTx, uid)
                        val persisted = buildPersistedIncomeIntent(decoded)
                            ?: throw IncomeDataIntegrityException(pendingIncomeId, "incomplete_persisted_income")
                        if (persisted == originalIntent && persisted == currentIntent) {
                            false
                        } else {
                            throw InvoiceConflictException(
                                "تم حفظ سجل دخل مسبقاً بنفس المعرف ببيانات مختلفة؛ تم إيقاف الكتابة."
                            )
                        }
                    }
                },
            )
            requireUserId(uid)
            Result.success(pendingIncomeId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (db != null) handleFirestoreError(e, OperationType.CREATE, docPath)
            Result.failure(e)
        }
    }

    suspend fun deleteIncome(
        userId: String,
        incomeId: String,
        expectedTarget: IncomeDeleteTarget? = null,
        reconcileAmbiguous: Boolean = false,
    ): Result<Unit> {
        val docPath = "users/$userId/incomes/$incomeId"
        return try {
            val uid = requireUserId(userId)
            require(incomeId.isNotBlank() && InvoiceV2Codec.isValidId(incomeId)) {
                "Income ID invalid"
            }
            if (expectedTarget != null) {
                require(expectedTarget.incomeId == incomeId) { "expectedTarget incomeId mismatch" }
            }
            val dataSource = requireIncomeDataSource()
            if (reconcileAmbiguous) {
                val lookup = dataSource.getIncomeResult(uid, incomeId, fromServer = true)
                requireUserId(uid)
                if (lookup.isFromCache || lookup.hasPendingWrites) {
                    throw InvoiceAuthoritativeReadException("تعذر التحقق من حذف سجل الدخل على الخادم؛ حاول مرة أخرى.")
                }
                if (lookup.document == null) {
                    return Result.success(Unit)
                }
            }
            dataSource.deleteIncomeCas(uid, incomeId) { currentRaw ->
                val raw = currentRaw
                    ?: throw InvoiceConflictException("سجل الدخل غير موجود أو تم حذفه مسبقاً")
                if (raw.isFromCache || raw.hasPendingWrites) {
                    throw InvoiceAuthoritativeReadException("تعذر التحقق من سجل الدخل على الخادم قبل الحذف")
                }
                val decoded = decodeIncomeRecordStrict(raw, uid)
                if (expectedTarget != null) {
                    val currentMinor = InvoiceDraftLogic.doubleToExactMinorUnitsStrict(decoded.amount)
                    if (currentMinor != expectedTarget.amountMinor ||
                        decoded.parsedPeriod() != expectedTarget.periodType ||
                        decoded.recordedAtMs != expectedTarget.recordedAtMs ||
                        decoded.cycleLabel.trim() != expectedTarget.cycleLabel.trim()
                    ) {
                        throw InvoiceConflictException("تغيّر سجل الدخل من جلسة أخرى قبل الحذف")
                    }
                }
            }
            requireUserId(uid)
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (db != null) handleFirestoreError(e, OperationType.DELETE, docPath)
            Result.failure(e)
        }
    }
}
