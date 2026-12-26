package com.example.data

import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.MetadataChanges
import com.google.firebase.firestore.Source
import com.google.firebase.firestore.snapshots
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.tasks.await

/**
 * Raw Firestore document snapshot payload decoupled from Kotlin POJO reflection
 * so InvoiceV2Codec can enforce exact key allowlists and integer/type constraints.
 */
data class RawDocument(
    val id: String,
    val data: Map<String, Any?>,
    val isFromCache: Boolean = false,
    val hasPendingWrites: Boolean = false,
)

data class RawCollectionSnapshot(
    val documents: List<RawDocument>,
    val isFromCache: Boolean,
    val hasPendingWrites: Boolean,
)

/**
 * Authoritative single-document lookup result preserving Firestore snapshot metadata
 * even when the document does not exist (non-existence with local cache/pending overlay
 * must never be treated as server-confirmed absence).
 */
data class RawDocumentLookupResult(
    val document: RawDocument?,
    val isFromCache: Boolean = false,
    val hasPendingWrites: Boolean = false,
)

sealed interface InvoiceBatchOp {
    data class SetParent(
        val invoiceId: String,
        val payload: Map<String, Any>,
    ) : InvoiceBatchOp

    data class SetLineItem(
        val invoiceId: String,
        val slot: Int,
        val payload: Map<String, Any>,
    ) : InvoiceBatchOp

    data class DeleteLineItem(
        val invoiceId: String,
        val slot: Int,
    ) : InvoiceBatchOp
}

/**
 * Narrow production data-access seam for invoice parent/subcollection operations.
 * Production FawateeriRepository uses FirestoreInvoiceDataSource directly;
 * deterministic JVM tests may inject an in-memory contract double.
 */
interface InvoiceDataSource {
    fun generateInvoiceId(uid: String): String

    fun observeInvoiceParents(uid: String): Flow<RawCollectionSnapshot>

    suspend fun getInvoiceParent(
        uid: String,
        invoiceId: String,
        fromServer: Boolean = true,
    ): RawDocument?

    suspend fun getInvoiceParentResult(
        uid: String,
        invoiceId: String,
        fromServer: Boolean = true,
    ): RawDocumentLookupResult {
        val doc = getInvoiceParent(uid, invoiceId, fromServer)
        return RawDocumentLookupResult(
            document = doc,
            isFromCache = doc?.isFromCache ?: false,
            hasPendingWrites = doc?.hasPendingWrites ?: false,
        )
    }

    suspend fun getInvoiceLineItems(
        uid: String,
        invoiceId: String,
        fromServer: Boolean = true,
    ): RawCollectionSnapshot

    suspend fun commitBatch(
        uid: String,
        operations: List<InvoiceBatchOp>,
    )

    suspend fun deleteLegacyParent(
        uid: String,
        invoiceId: String,
    )

    /**
     * Compare-and-set atomic physical deletion for Legacy V1 (no schemaVersion) documents.
     * Reads the server document inside a transaction, runs [verifyBeforeDelete] to assert owner,
     * absence of schemaVersion, and expected legacy fingerprint, and only then deletes atomically.
     */
    suspend fun deleteLegacyParentCas(
        uid: String,
        invoiceId: String,
        verifyBeforeDelete: (currentServerParent: RawDocument?) -> Unit,
    ) {
        val current = getInvoiceParentResult(uid, invoiceId, fromServer = true)
        if (current.isFromCache || current.hasPendingWrites) {
            throw InvoiceAuthoritativeReadException("تعذر التحقق من حالة الفاتورة السابقة على الخادم قبل الحذف؛ حاول مرة أخرى.")
        }
        verifyBeforeDelete(current.document)
        deleteLegacyParent(uid, invoiceId)
    }

    /**
     * Compare-and-set atomic upgrade from Legacy V1 (no schemaVersion) to V2 rev 1 + N rows.
     * Verifies the server parent document is still unchanged before writing full V2 replacement
     * and all lineItems in a single atomic transaction commit.
     */
    suspend fun upgradeLegacyV1ToV2Cas(
        uid: String,
        invoiceId: String,
        buildV2Upgrade: (currentServerParent: RawDocument?) -> Pair<Map<String, Any>, List<Pair<Int, Map<String, Any>>>>,
    )
}

/**
 * Production Android Firestore SDK adapter for InvoiceDataSource.
 * Uses a single UID-scoped parent query (without orderBy so tombstones and legacy docs are all observed)
 * and fresh Source.SERVER child reads for fail-closed assembly.
 */
class FirestoreInvoiceDataSource(
    private val db: FirebaseFirestore,
) : InvoiceDataSource {

    private fun invoicesCollection(uid: String) =
        db.collection("users").document(uid).collection("invoices")

    private fun invoiceDocument(uid: String, invoiceId: String) =
        invoicesCollection(uid).document(invoiceId)

    private fun lineItemsCollection(uid: String, invoiceId: String) =
        invoiceDocument(uid, invoiceId).collection("lineItems")

    override fun generateInvoiceId(uid: String): String =
        invoicesCollection(uid).document().id

    override fun observeInvoiceParents(uid: String): Flow<RawCollectionSnapshot> {
        return invoicesCollection(uid)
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

    override suspend fun getInvoiceParent(
        uid: String,
        invoiceId: String,
        fromServer: Boolean,
    ): RawDocument? = getInvoiceParentResult(uid, invoiceId, fromServer).document

    override suspend fun getInvoiceParentResult(
        uid: String,
        invoiceId: String,
        fromServer: Boolean,
    ): RawDocumentLookupResult {
        val source = if (fromServer) Source.SERVER else Source.DEFAULT
        val doc = invoiceDocument(uid, invoiceId).get(source).await()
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

    override suspend fun getInvoiceLineItems(
        uid: String,
        invoiceId: String,
        fromServer: Boolean,
    ): RawCollectionSnapshot {
        val source = if (fromServer) Source.SERVER else Source.DEFAULT
        val querySnapshot = lineItemsCollection(uid, invoiceId).get(source).await()
        val docs = querySnapshot.documents.map { doc ->
            RawDocument(
                id = doc.id,
                data = doc.getData(DocumentSnapshot.ServerTimestampBehavior.NONE).orEmpty(),
                isFromCache = doc.metadata.isFromCache,
                hasPendingWrites = doc.metadata.hasPendingWrites(),
            )
        }
        return RawCollectionSnapshot(
            documents = docs,
            isFromCache = querySnapshot.metadata.isFromCache,
            hasPendingWrites = querySnapshot.metadata.hasPendingWrites(),
        )
    }

    override suspend fun commitBatch(
        uid: String,
        operations: List<InvoiceBatchOp>,
    ) {
        require(operations.isNotEmpty()) { "Batch operations cannot be empty" }
        val batch = db.batch()
        for (op in operations) {
            when (op) {
                is InvoiceBatchOp.SetParent -> {
                    // Full replacement (.set without merge) as required by V2 schema contract
                    batch.set(invoiceDocument(uid, op.invoiceId), op.payload)
                }
                is InvoiceBatchOp.SetLineItem -> {
                    batch.set(
                        lineItemsCollection(uid, op.invoiceId).document(op.slot.toString()),
                        op.payload,
                    )
                }
                is InvoiceBatchOp.DeleteLineItem -> {
                    batch.delete(
                        lineItemsCollection(uid, op.invoiceId).document(op.slot.toString())
                    )
                }
            }
        }
        batch.commit().await()
    }

    override suspend fun deleteLegacyParent(
        uid: String,
        invoiceId: String,
    ) {
        invoiceDocument(uid, invoiceId).delete().await()
    }

    override suspend fun deleteLegacyParentCas(
        uid: String,
        invoiceId: String,
        verifyBeforeDelete: (currentServerParent: RawDocument?) -> Unit,
    ) {
        val parentRef = invoiceDocument(uid, invoiceId)
        db.runTransaction { transaction ->
            val snap = transaction.get(parentRef)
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
            transaction.delete(parentRef)
            null
        }.await()
    }

    override suspend fun upgradeLegacyV1ToV2Cas(
        uid: String,
        invoiceId: String,
        buildV2Upgrade: (currentServerParent: RawDocument?) -> Pair<Map<String, Any>, List<Pair<Int, Map<String, Any>>>>,
    ) {
        val parentRef = invoiceDocument(uid, invoiceId)
        val childrenCol = lineItemsCollection(uid, invoiceId)
        db.runTransaction { transaction ->
            val snap = transaction.get(parentRef)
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
            val (v2ParentPayload, v2LinePayloads) = buildV2Upgrade(currentDoc)
            transaction.set(parentRef, v2ParentPayload)
            for ((slot, rowPayload) in v2LinePayloads) {
                transaction.set(childrenCol.document(slot.toString()), rowPayload)
            }
            null
        }.await()
    }
}
