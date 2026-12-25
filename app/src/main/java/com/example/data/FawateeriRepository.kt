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
import java.util.Calendar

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

            // Initialize first-time user workspace with starter records faithfully matching the Stitch design
            val batch = db.batch()
            val profilePayload = mapOf(
                "userId" to uid,
                "selectedPeriod" to CyclePeriod.MONTHLY.wireValue,
                "seededDefaults" to true,
                "createdAt" to FieldValue.serverTimestamp(),
                "updatedAt" to FieldValue.serverTimestamp(),
            )
            batch.set(profileRef, profilePayload)

            val now = System.currentTimeMillis()
            val oneHour = 3_600_000L
            val oneDay = 86_400_000L

            val starterInvoices = listOf(
                mapOf(
                    "userId" to uid,
                    "title" to "خبز، صابون، قهوة",
                    "amount" to 100.0,
                    "categories" to listOf(
                        InvoiceCategory.GROCERIES.wireValue,
                        InvoiceCategory.CLEANING.wireValue,
                    ),
                    "hasReceiptPhoto" to false,
                    "invoiceDateMs" to (now - oneHour),
                    "lineItems" to listOf(
                        InvoiceLineItem("خبز", 20.0, InvoiceCategory.GROCERIES.wireValue).toMap(),
                        InvoiceLineItem("صابون", 35.0, InvoiceCategory.CLEANING.wireValue).toMap(),
                        InvoiceLineItem("قهوة", 45.0, InvoiceCategory.GROCERIES.wireValue).toMap(),
                    ),
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp(),
                ),
                mapOf(
                    "userId" to uid,
                    "title" to "بطاقة مترو، تاكسي",
                    "amount" to 85.0,
                    "categories" to listOf(InvoiceCategory.TRANSPORT.wireValue),
                    "hasReceiptPhoto" to true,
                    "invoiceDateMs" to (now - 3 * oneHour),
                    "notes" to "مواصلات العمل اليومية",
                    "lineItems" to listOf(
                        InvoiceLineItem("بطاقة مترو", 35.0, InvoiceCategory.TRANSPORT.wireValue).toMap(),
                        InvoiceLineItem("تاكسي", 50.0, InvoiceCategory.TRANSPORT.wireValue).toMap(),
                    ),
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp(),
                ),
                mapOf(
                    "userId" to uid,
                    "title" to "خضار، فواكه، حليب، جبن",
                    "amount" to 240.5,
                    "categories" to listOf(InvoiceCategory.GROCERIES.wireValue),
                    "hasReceiptPhoto" to false,
                    "invoiceDateMs" to (now - oneDay - oneHour),
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp(),
                ),
                mapOf(
                    "userId" to uid,
                    "title" to "اشتراك إنترنت، شحن رصيد",
                    "amount" to 320.0,
                    "categories" to listOf(InvoiceCategory.SERVICES.wireValue),
                    "hasReceiptPhoto" to false,
                    "invoiceDateMs" to (now - oneDay - 4 * oneHour),
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp(),
                ),
                mapOf(
                    "userId" to uid,
                    "title" to "سائل جلي، مناديل، معطر",
                    "amount" to 165.0,
                    "categories" to listOf(InvoiceCategory.CLEANING.wireValue),
                    "hasReceiptPhoto" to false,
                    "invoiceDateMs" to (now - 3 * oneDay),
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp(),
                ),
            )

            val invoicesCol = profileRef.collection("invoices")
            starterInvoices.forEach { payload ->
                batch.set(invoicesCol.document(), payload)
            }

            // Starter Monthly & Weekly Income Series matching Stitch income chart
            val cal = Calendar.getInstance()
            val monthlyRecords = listOf(
                Triple("سبتمبر", 8400.0, 90),
                Triple("أكتوبر", 8900.0, 60),
                Triple("نوفمبر", 9200.0, 30),
                Triple("ديسمبر", 10000.0, 0),
            )
            val incomesCol = profileRef.collection("incomes")
            monthlyRecords.forEachIndexed { idx, (label, amt, daysAgo) ->
                val ts = cal.timeInMillis - daysAgo * oneDay + idx * 1000L
                val payload = mapOf(
                    "userId" to uid,
                    "amount" to amt,
                    "periodType" to CyclePeriod.MONTHLY.wireValue,
                    "cycleLabel" to label,
                    "cycleStartLabel" to "١ $label",
                    "source" to "الدخل الشهري",
                    "recordedAtMs" to ts,
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp(),
                )
                batch.set(incomesCol.document(), payload)
            }

            val weeklyRecords = listOf(
                Triple("الأسبوع ١", 2100.0, 21),
                Triple("الأسبوع ٢", 2250.0, 14),
                Triple("الأسبوع ٣", 2350.0, 7),
                Triple("الحالي", 2500.0, 0),
            )
            weeklyRecords.forEachIndexed { idx, (label, amt, daysAgo) ->
                val ts = cal.timeInMillis - daysAgo * oneDay + idx * 1000L
                val startLabel = if (idx == 3) {
                    FawateeriFormatters.currentWeekStartArabic()
                } else {
                    FawateeriFormatters.formatArabicDayMonth(ts - 6 * oneDay)
                }
                val payload = mapOf(
                    "userId" to uid,
                    "amount" to amt,
                    "periodType" to CyclePeriod.WEEKLY.wireValue,
                    "cycleLabel" to label,
                    "cycleStartLabel" to startLabel,
                    "source" to "الدخل الأسبوعي",
                    "recordedAtMs" to ts,
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp(),
                )
                batch.set(incomesCol.document(), payload)
            }

            batch.commit().await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, profilePath)
            Result.failure(e)
        }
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
    ): Result<Unit> {
        var docPath = "users/$userId/invoices"
        return try {
            val uid = requireUserId(userId)
            val cleanTitle = title.trim().take(150)
            require(cleanTitle.isNotEmpty()) { "Title cannot be empty" }
            require(amount > 0.0 && amount <= 100_000_000.0) { "Amount out of bounds" }
            val cleanCategories = categories.distinct().take(5).map { it.wireValue }
            require(cleanCategories.isNotEmpty()) { "At least one category required" }

            val docRef = db.collection("users").document(uid).collection("invoices").document()
            docPath = docRef.path

            val rawPayload = mutableMapOf<String, Any?>(
                "userId" to uid,
                "title" to cleanTitle,
                "amount" to amount,
                "categories" to cleanCategories,
                "hasReceiptPhoto" to hasReceiptPhoto,
                "invoiceDateMs" to invoiceDateMs,
                "notes" to notes?.trim()?.take(500)?.takeIf { it.isNotEmpty() },
                "receiptPhotoUri" to receiptPhotoUri?.trim()?.take(1000)?.takeIf { it.isNotEmpty() },
                "lineItems" to lineItems.take(30).map { it.toMap() }.takeIf { it.isNotEmpty() },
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
    ): Result<Unit> {
        var docPath = "users/$userId/invoices/$invoiceId"
        return try {
            val uid = requireUserId(userId)
            require(invoiceId.isNotBlank()) { "Invoice ID cannot be blank" }
            val cleanTitle = title.trim().take(150)
            require(cleanTitle.isNotEmpty()) { "Title cannot be empty" }
            require(amount > 0.0 && amount <= 100_000_000.0) { "Amount out of bounds" }
            val cleanCategories = categories.distinct().take(5).map { it.wireValue }
            require(cleanCategories.isNotEmpty()) { "At least one category required" }

            val docRef = db.collection("users").document(uid)
                .collection("invoices").document(invoiceId)
            docPath = docRef.path

            val updateMap = mutableMapOf<String, Any?>(
                "title" to cleanTitle,
                "amount" to amount,
                "categories" to cleanCategories,
                "hasReceiptPhoto" to hasReceiptPhoto,
                "invoiceDateMs" to invoiceDateMs,
                "notes" to notes?.trim()?.take(500),
                "receiptPhotoUri" to receiptPhotoUri?.trim()?.take(1000),
                "lineItems" to lineItems.take(30).map { it.toMap() },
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
