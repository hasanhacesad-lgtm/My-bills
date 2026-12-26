package com.example.data

import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.MetadataChanges
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.Source
import com.google.firebase.firestore.snapshots
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.tasks.await

/**
 * Narrow production data-access seam for user profile and income records (A04, A05, A10).
 * Keeps all wire keys/types unchanged while enabling transactional profile initialization,
 * stable-ID income create/reconciliation, atomic income + period preference commit,
 * compare-and-set income deletion, and deterministic JVM testing through real repository code.
 */
class IncomePreferenceUpdateException(
    val incomeId: String,
    val periodType: CyclePeriod,
    cause: Throwable? = null,
) : IllegalStateException("Income saved but selectedPeriod update failed", cause)

interface IncomeDataSource {
    fun generateIncomeId(uid: String): String

    fun observeUserProfile(uid: String): Flow<RawDocumentLookupResult>

    fun observeIncomes(uid: String): Flow<RawCollectionSnapshot>

    suspend fun getUserProfileResult(
        uid: String,
        fromServer: Boolean = true,
    ): RawDocumentLookupResult

    suspend fun getIncomeResult(
        uid: String,
        incomeId: String,
        fromServer: Boolean = true,
    ): RawDocumentLookupResult

    /**
     * Atomically initializes `/users/{uid}` ONLY when absent on the server so concurrent
     * sign-ins or sessions never overwrite an existing valid user profile.
     */
    suspend fun ensureProfileInitializedCas(
        uid: String,
        buildInitialProfile: () -> Map<String, Any>,
    )

    /**
     * Atomically updates `selectedPeriod` on `/users/{uid}` while preserving `createdAt`,
     * or creates the initial profile with the requested period if the document does not yet exist.
     */
    suspend fun updateSelectedPeriodCas(
        uid: String,
        period: CyclePeriod,
        buildInitialProfile: (CyclePeriod) -> Map<String, Any>,
    )

    /**
     * Atomically creates `/users/{uid}/incomes/{incomeId}` and updates/initializes `/users/{uid}`
     * with the selected period in a single Firestore transaction so income and period preference
     * stay coherent and `createdAt` is always preserved.
     *
     * [verifyBeforeCommit] runs inside the transaction with the current server income snapshot
     * (null if absent) so concurrent/replayed writes fail closed or reconcile safely.
     */
    suspend fun commitIncomeAndPeriodAtomic(
        uid: String,
        incomeId: String,
        incomePayload: Map<String, Any>,
        period: CyclePeriod,
        buildInitialProfile: (CyclePeriod) -> Map<String, Any>,
        verifyBeforeCommit: (existingIncome: RawDocument?) -> Boolean,
    ): Boolean

    /**
     * Atomically creates `/users/{uid}/incomes/{incomeId}` WITHOUT modifying `/users/{uid}.selectedPeriod`.
     * Used strictly for explicitly consented historical Guest-to-Account transfer so importing
     * older guest incomes never overwrites the target account's active cycle preference.
     */
    suspend fun commitHistoricalIncomeOnly(
        uid: String,
        incomeId: String,
        incomePayload: Map<String, Any>,
        verifyBeforeCommit: (existingIncome: RawDocument?) -> Boolean,
    ): Boolean {
        val current = getIncomeResult(uid, incomeId, fromServer = true)
        if (current.isFromCache || current.hasPendingWrites) {
            throw InvoiceAuthoritativeReadException("تعذر التحقق من سجل الدخل التاريخي على الخادم؛ حاول مرة أخرى.")
        }
        val shouldWrite = verifyBeforeCommit(current.document)
        if (shouldWrite) {
            val existingProfile = getUserProfileResult(uid, fromServer = true)
            val fallbackPeriod = CyclePeriod.fromWire(existingProfile.document?.data?.get("selectedPeriod") as? String)
            commitIncomeAndPeriodAtomic(
                uid = uid,
                incomeId = incomeId,
                incomePayload = incomePayload,
                period = fallbackPeriod,
                buildInitialProfile = { p -> FawateeriRepository.buildInitialProfilePayload(uid, p) },
                verifyBeforeCommit = verifyBeforeCommit,
            )
        }
        return shouldWrite
    }

    /**
     * Compare-and-set atomic delete for `/users/{uid}/incomes/{incomeId}`.
     * Reads the current server document inside a transaction and invokes [verifyBeforeDelete]
     * before executing the delete.
     */
    suspend fun deleteIncomeCas(
        uid: String,
        incomeId: String,
        verifyBeforeDelete: (currentServerIncome: RawDocument?) -> Unit,
    )
}

/**
 * Production Android Firestore SDK adapter for [IncomeDataSource].
 */
class FirestoreIncomeDataSource(
    private val db: FirebaseFirestore,
) : IncomeDataSource {

    private fun profileDocument(uid: String) =
        db.collection("users").document(uid)

    private fun incomesCollection(uid: String) =
        profileDocument(uid).collection("incomes")

    private fun incomeDocument(uid: String, incomeId: String) =
        incomesCollection(uid).document(incomeId)

    override fun generateIncomeId(uid: String): String =
        incomesCollection(uid).document().id

    override fun observeUserProfile(uid: String): Flow<RawDocumentLookupResult> {
        return profileDocument(uid)
            .snapshots(MetadataChanges.INCLUDE)
            .map { snapshot ->
                val fromCache = snapshot.metadata.isFromCache
                val pendingWrites = snapshot.metadata.hasPendingWrites()
                if (!snapshot.exists()) {
                    RawDocumentLookupResult(
                        document = null,
                        isFromCache = fromCache,
                        hasPendingWrites = pendingWrites,
                    )
                } else {
                    RawDocumentLookupResult(
                        document = RawDocument(
                            id = snapshot.id,
                            data = snapshot.getData(DocumentSnapshot.ServerTimestampBehavior.NONE).orEmpty(),
                            isFromCache = fromCache,
                            hasPendingWrites = pendingWrites,
                        ),
                        isFromCache = fromCache,
                        hasPendingWrites = pendingWrites,
                    )
                }
            }
    }

    override fun observeIncomes(uid: String): Flow<RawCollectionSnapshot> {
        return incomesCollection(uid)
            .orderBy("recordedAtMs", Query.Direction.ASCENDING)
            .snapshots(MetadataChanges.INCLUDE)
            .map { querySnapshot ->
                val docs = querySnapshot.documents.map { doc ->
                    RawDocument(
                        id = doc.id,
                        data = doc.getData(DocumentSnapshot.ServerTimestampBehavior.NONE).orEmpty(),
                        isFromCache = doc.metadata.isFromCache,
                        hasPendingWrites = doc.metadata.hasPendingWrites(),
                    )
                }
                RawCollectionSnapshot(
                    documents = docs,
                    isFromCache = querySnapshot.metadata.isFromCache,
                    hasPendingWrites = querySnapshot.metadata.hasPendingWrites(),
                )
            }
    }

    override suspend fun getUserProfileResult(
        uid: String,
        fromServer: Boolean,
    ): RawDocumentLookupResult {
        val source = if (fromServer) Source.SERVER else Source.DEFAULT
        val doc = profileDocument(uid).get(source).await()
        val fromCache = doc.metadata.isFromCache
        val pendingWrites = doc.metadata.hasPendingWrites()
        if (!doc.exists()) {
            return RawDocumentLookupResult(
                document = null,
                isFromCache = fromCache,
                hasPendingWrites = pendingWrites,
            )
        }
        return RawDocumentLookupResult(
            document = RawDocument(
                id = doc.id,
                data = doc.getData(DocumentSnapshot.ServerTimestampBehavior.NONE).orEmpty(),
                isFromCache = fromCache,
                hasPendingWrites = pendingWrites,
            ),
            isFromCache = fromCache,
            hasPendingWrites = pendingWrites,
        )
    }

    override suspend fun getIncomeResult(
        uid: String,
        incomeId: String,
        fromServer: Boolean,
    ): RawDocumentLookupResult {
        val source = if (fromServer) Source.SERVER else Source.DEFAULT
        val doc = incomeDocument(uid, incomeId).get(source).await()
        val fromCache = doc.metadata.isFromCache
        val pendingWrites = doc.metadata.hasPendingWrites()
        if (!doc.exists()) {
            return RawDocumentLookupResult(
                document = null,
                isFromCache = fromCache,
                hasPendingWrites = pendingWrites,
            )
        }
        return RawDocumentLookupResult(
            document = RawDocument(
                id = doc.id,
                data = doc.getData(DocumentSnapshot.ServerTimestampBehavior.NONE).orEmpty(),
                isFromCache = fromCache,
                hasPendingWrites = pendingWrites,
            ),
            isFromCache = fromCache,
            hasPendingWrites = pendingWrites,
        )
    }

    override suspend fun ensureProfileInitializedCas(
        uid: String,
        buildInitialProfile: () -> Map<String, Any>,
    ) {
        val ref = profileDocument(uid)
        db.runTransaction { transaction ->
            val snap = transaction.get(ref)
            if (!snap.exists()) {
                transaction.set(ref, buildInitialProfile())
            }
            null
        }.await()
    }

    override suspend fun updateSelectedPeriodCas(
        uid: String,
        period: CyclePeriod,
        buildInitialProfile: (CyclePeriod) -> Map<String, Any>,
    ) {
        val ref = profileDocument(uid)
        db.runTransaction { transaction ->
            val snap = transaction.get(ref)
            if (snap.exists()) {
                transaction.update(
                    ref,
                    mapOf(
                        "selectedPeriod" to period.wireValue,
                        "updatedAt" to FieldValue.serverTimestamp(),
                    ),
                )
            } else {
                transaction.set(ref, buildInitialProfile(period))
            }
            null
        }.await()
    }

    override suspend fun commitIncomeAndPeriodAtomic(
        uid: String,
        incomeId: String,
        incomePayload: Map<String, Any>,
        period: CyclePeriod,
        buildInitialProfile: (CyclePeriod) -> Map<String, Any>,
        verifyBeforeCommit: (existingIncome: RawDocument?) -> Boolean,
    ): Boolean {
        val profRef = profileDocument(uid)
        val incRef = incomeDocument(uid, incomeId)
        return db.runTransaction { transaction ->
            val existingIncSnap = transaction.get(incRef)
            val existingProfSnap = transaction.get(profRef)
            val existingIncDoc = if (existingIncSnap.exists()) {
                RawDocument(
                    id = existingIncSnap.id,
                    data = existingIncSnap.getData(DocumentSnapshot.ServerTimestampBehavior.NONE).orEmpty(),
                    isFromCache = existingIncSnap.metadata.isFromCache,
                    hasPendingWrites = existingIncSnap.metadata.hasPendingWrites(),
                )
            } else {
                null
            }
            val shouldWriteIncome = verifyBeforeCommit(existingIncDoc)
            if (shouldWriteIncome) {
                transaction.set(incRef, incomePayload)
            }
            if (existingProfSnap.exists()) {
                transaction.update(
                    profRef,
                    mapOf(
                        "selectedPeriod" to period.wireValue,
                        "updatedAt" to FieldValue.serverTimestamp(),
                    ),
                )
            } else {
                transaction.set(profRef, buildInitialProfile(period))
            }
            shouldWriteIncome
        }.await()
    }

    override suspend fun commitHistoricalIncomeOnly(
        uid: String,
        incomeId: String,
        incomePayload: Map<String, Any>,
        verifyBeforeCommit: (existingIncome: RawDocument?) -> Boolean,
    ): Boolean {
        val incRef = incomeDocument(uid, incomeId)
        return db.runTransaction { transaction ->
            val existingIncSnap = transaction.get(incRef)
            val existingIncDoc = if (existingIncSnap.exists()) {
                RawDocument(
                    id = existingIncSnap.id,
                    data = existingIncSnap.getData(DocumentSnapshot.ServerTimestampBehavior.NONE).orEmpty(),
                    isFromCache = existingIncSnap.metadata.isFromCache,
                    hasPendingWrites = existingIncSnap.metadata.hasPendingWrites(),
                )
            } else {
                null
            }
            val shouldWriteIncome = verifyBeforeCommit(existingIncDoc)
            if (shouldWriteIncome) {
                transaction.set(incRef, incomePayload)
            }
            shouldWriteIncome
        }.await()
    }

    override suspend fun deleteIncomeCas(
        uid: String,
        incomeId: String,
        verifyBeforeDelete: (currentServerIncome: RawDocument?) -> Unit,
    ) {
        val incRef = incomeDocument(uid, incomeId)
        db.runTransaction { transaction ->
            val snap = transaction.get(incRef)
            val currentDoc = if (snap.exists()) {
                RawDocument(
                    id = snap.id,
                    data = snap.getData(DocumentSnapshot.ServerTimestampBehavior.NONE).orEmpty(),
                    isFromCache = snap.metadata.isFromCache,
                    hasPendingWrites = snap.metadata.hasPendingWrites(),
                )
            } else {
                null
            }
            verifyBeforeDelete(currentDoc)
            transaction.delete(incRef)
            null
        }.await()
    }
}
