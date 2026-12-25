package com.example.data

import android.content.Context
import com.example.R
import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.auth
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.snapshots
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.tasks.await

class FawateeriRepository(
    private val db: FirebaseFirestore,
    private val auth: FirebaseAuth = Firebase.auth,
) {
    constructor(context: Context) : this(
        FirebaseFirestore.getInstance(
            context.applicationContext.getString(R.string.firestore_database_id)
        )
    )

    private fun requireUserId(expectedUserId: String? = null): String {
        val uid = auth.currentUser?.uid
            ?: throw IllegalStateException("User must be signed in with Google before accessing Firestore.")
        if (expectedUserId != null && uid != expectedUserId) {
            throw IllegalStateException("Signed-in user changed; refusing cross-user access.")
        }
        return uid
    }

    fun observeUserProfile(userId: String): Flow<UserProfile?> = flow {
        val uid = requireUserId(userId)
        val path = "users/$uid"
        emitAll(
            db.collection("users").document(uid)
                .snapshots()
                .map { snapshot ->
                    if (snapshot.exists()) {
                        snapshot.toObject(
                            UserProfile::class.java,
                            DocumentSnapshot.ServerTimestampBehavior.ESTIMATE,
                        )
                    } else {
                        null
                    }
                }
                .catch { error ->
                    handleStreamError(error, OperationType.GET, path, uid)
                    throw error
                }
        )
    }

    fun observeInvoices(userId: String): Flow<List<Invoice>> = flow {
        val uid = requireUserId(userId)
        val path = "users/$uid/invoices"
        emitAll(
            db.collection("users").document(uid).collection("invoices")
                .orderBy("invoiceDateMs", Query.Direction.DESCENDING)
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(
                        Invoice::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE,
                    )
                }
                .catch { error ->
                    handleStreamError(error, OperationType.LIST, path, uid)
                    throw error
                }
        )
    }

    fun observeIncomes(userId: String): Flow<List<IncomeRecord>> = flow {
        val uid = requireUserId(userId)
        val path = "users/$uid/incomes"
        emitAll(
            db.collection("users").document(uid).collection("incomes")
                .orderBy("recordedAtMs", Query.Direction.ASCENDING)
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(
                        IncomeRecord::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE,
                    )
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
        if (exceptionToLog != null && auth.currentUser?.uid == expectedUid) {
            handleFirestoreError(exceptionToLog, operationType, path)
        }
    }

    suspend fun ensureWorkspaceInitialized(userId: String): Result<Unit> {
        val profilePath = "users/$userId"
        return try {
            val uid = requireUserId(userId)
            val profileRef = db.collection("users").document(uid)
            val existingProfile = profileRef.get().await()
            if (existingProfile.exists()) {
                return Result.success(Unit)
            }

            // Initialize first-time user workspace with profile document ONLY (zero starter invoices/incomes).
            // Existing user records for already-initialized profiles are left untouched.
            profileRef.set(buildInitialProfilePayload(uid)).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, profilePath)
            Result.failure(e)
        }
    }

    companion object {
        fun buildInitialProfilePayload(uid: String): Map<String, Any> = mapOf(
            "userId" to uid,
            "selectedPeriod" to CyclePeriod.MONTHLY.wireValue,
            "seededDefaults" to false,
            "createdAt" to FieldValue.serverTimestamp(),
            "updatedAt" to FieldValue.serverTimestamp(),
        )
    }

    suspend fun updateSelectedPeriod(userId: String, period: CyclePeriod): Result<Unit> {
        val path = "users/$userId"
        return try {
            val uid = requireUserId(userId)
            val ref = db.collection("users").document(uid)
            ref.update(
                mapOf(
                    "selectedPeriod" to period.wireValue,
                    "updatedAt" to FieldValue.serverTimestamp(),
                )
            ).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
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
    ): Result<Unit> {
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
            )

            val docRef = db.collection("users").document(uid).collection("invoices").document()
            docPath = docRef.path

            val rawPayload = mutableMapOf<String, Any?>(
                "userId" to uid,
                "title" to validated.title,
                "amount" to validated.amount,
                "categories" to validated.categories.map { it.wireValue },
                "hasReceiptPhoto" to hasReceiptPhoto,
                "invoiceDateMs" to validated.invoiceDateMs,
                "notes" to notes?.trim()?.take(500)?.takeIf { it.isNotEmpty() },
                "receiptPhotoUri" to if (hasReceiptPhoto) receiptPhotoUri?.trim()?.take(1000)?.takeIf { it.isNotEmpty() } else null,
                "lineItems" to validated.lineItems.map { it.toMap() }.takeIf { it.isNotEmpty() },
                "currencyCode" to validated.currencyCode.wireValue,
                "customCurrencyLabel" to validated.customCurrencyLabel,
                "createdAt" to FieldValue.serverTimestamp(),
                "updatedAt" to FieldValue.serverTimestamp(),
            )
            @Suppress("UNCHECKED_CAST")
            val filteredPayload = rawPayload.filterValues { it != null } as Map<String, Any>
            docRef.set(filteredPayload).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, docPath)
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
    ): Result<Unit> {
        var docPath = "users/$userId/invoices/$invoiceId"
        return try {
            val uid = requireUserId(userId)
            require(invoiceId.isNotBlank()) { "Invoice ID cannot be blank" }
            val validated = InvoiceDraftLogic.validateSnapshotForPersistence(
                title = title,
                amount = amount,
                categories = categories,
                lineItems = lineItems,
                currencyCode = currencyCode,
                customCurrencyLabel = customCurrencyLabel,
                invoiceDateMs = invoiceDateMs,
            )

            val docRef = db.collection("users").document(uid)
                .collection("invoices").document(invoiceId)
            docPath = docRef.path

            val updateMap = mutableMapOf<String, Any?>(
                "title" to validated.title,
                "amount" to validated.amount,
                "categories" to validated.categories.map { it.wireValue },
                "hasReceiptPhoto" to hasReceiptPhoto,
                "invoiceDateMs" to validated.invoiceDateMs,
                "notes" to notes?.trim()?.take(500)?.takeIf { it.isNotEmpty() },
                "receiptPhotoUri" to if (hasReceiptPhoto) receiptPhotoUri?.trim()?.take(1000)?.takeIf { it.isNotEmpty() } else null,
                "lineItems" to validated.lineItems.map { it.toMap() },
                "currencyCode" to validated.currencyCode.wireValue,
                "customCurrencyLabel" to validated.customCurrencyLabel,
                "updatedAt" to FieldValue.serverTimestamp(),
            )
            docRef.update(updateMap).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, docPath)
            Result.failure(e)
        }
    }

    suspend fun deleteInvoice(userId: String, invoiceId: String): Result<Unit> {
        var docPath = "users/$userId/invoices/$invoiceId"
        return try {
            val uid = requireUserId(userId)
            require(invoiceId.isNotBlank()) { "Invoice ID cannot be blank" }
            val docRef = db.collection("users").document(uid)
                .collection("invoices").document(invoiceId)
            docPath = docRef.path
            docRef.delete().await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, docPath)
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
    ): Result<Unit> {
        var docPath = "users/$userId/incomes"
        return try {
            val uid = requireUserId(userId)
            require(amount > 0.0 && amount <= 100_000_000.0) { "Income amount out of bounds" }
            val cleanLabel = cycleLabel.trim().take(40)
            require(cleanLabel.isNotEmpty()) { "Cycle label cannot be empty" }

            val docRef = db.collection("users").document(uid).collection("incomes").document()
            docPath = docRef.path

            val rawPayload = mutableMapOf<String, Any?>(
                "userId" to uid,
                "amount" to amount,
                "periodType" to periodType.wireValue,
                "cycleLabel" to cleanLabel,
                "cycleStartLabel" to cycleStartLabel.trim().take(60),
                "source" to source?.trim()?.take(120)?.takeIf { it.isNotEmpty() },
                "recordedAtMs" to recordedAtMs,
                "createdAt" to FieldValue.serverTimestamp(),
                "updatedAt" to FieldValue.serverTimestamp(),
            )
            @Suppress("UNCHECKED_CAST")
            val filteredPayload = rawPayload.filterValues { it != null } as Map<String, Any>
            docRef.set(filteredPayload).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, docPath)
            Result.failure(e)
        }
    }

    suspend fun deleteIncome(userId: String, incomeId: String): Result<Unit> {
        var docPath = "users/$userId/incomes/$incomeId"
        return try {
            val uid = requireUserId(userId)
            require(incomeId.isNotBlank()) { "Income ID cannot be blank" }
            val docRef = db.collection("users").document(uid)
                .collection("incomes").document(incomeId)
            docPath = docRef.path
            docRef.delete().await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, docPath)
            Result.failure(e)
        }
    }
}
