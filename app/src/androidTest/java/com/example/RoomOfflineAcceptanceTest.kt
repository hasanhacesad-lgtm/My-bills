package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.data.CyclePeriod
import com.example.data.DashboardProjection
import com.example.data.InvoiceCategory
import com.example.data.InvoiceCurrencyCode
import com.example.data.InvoiceLineItem
import com.example.data.InvoiceSortOrder
import com.example.data.local.FawateeriLocalDatabase
import com.example.data.local.LocalLedgerRepository
import com.example.data.local.LocalReceiptCustody
import com.example.data.local.LocalWorkspaceMode
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.TimeZone
import java.util.UUID

/**
 * On-device / AVD acceptance test verifying file-backed Room offline Guest CRUD,
 * database close/reopen durability, and zero-network local workspace isolation.
 */
@RunWith(AndroidJUnit4::class)
class RoomOfflineAcceptanceTest {

    private lateinit var context: Context
    private lateinit var dbName: String
    private lateinit var filesDir: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        dbName = "fawateeri_offline_acceptance_${UUID.randomUUID()}.db"
        filesDir = File(context.cacheDir, "offline_acceptance_files_${UUID.randomUUID()}").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        context.deleteDatabase(dbName)
        filesDir.deleteRecursively()
    }

    @Test
    fun guestModeOfflineCrud_survivesDatabaseCloseAndReopen_withExactTotalsAndZeroOutbox() = runBlocking {
        val nowMs = 1_750_000_000_000L

        val db1 = Room.databaseBuilder(context, FawateeriLocalDatabase::class.java, dbName).build()
        val guestWorkspaceId: String
        val createdInvoiceId: String
        try {
            val custody1 = LocalReceiptCustody(db1.localLedgerDao(), filesDir) { nowMs }
            val repo1 = LocalLedgerRepository(db1, custody1) { nowMs }

            val guestWs = repo1.selectGuestMode()
            guestWorkspaceId = guestWs.workspaceId

            repo1.addIncomeLocal(
                workspaceId = guestWorkspaceId,
                accountUid = null,
                amount = 1500.0,
                periodType = CyclePeriod.MONTHLY,
                cycleLabel = "دورة محلية",
                cycleStartLabel = "15 حزيران",
                source = "راتب",
                recordedAtMs = nowMs,
            ).getOrThrow()

            createdInvoiceId = repo1.createInvoiceLocal(
                workspaceId = guestWorkspaceId,
                accountUid = null,
                title = "بقالة محلية",
                amount = 185.75,
                categories = listOf(InvoiceCategory.GROCERIES),
                hasReceiptPhoto = false,
                receiptPhotoUri = null,
                notes = "عمل دون إنترنت",
                lineItems = listOf(
                    InvoiceLineItem(name = "خبز", price = 35.75, category = InvoiceCategory.GROCERIES.wireValue, quantity = 1, unitPrice = 35.75),
                    InvoiceLineItem(name = "جبن", price = 150.0, category = InvoiceCategory.GROCERIES.wireValue, quantity = 1, unitPrice = 150.0),
                ),
                invoiceDateMs = nowMs + 60_000L,
                currencyCode = InvoiceCurrencyCode.TRY,
            ).getOrThrow()

            assertEquals(0, db1.localLedgerDao().getUnconfirmedOutbox(guestWorkspaceId).size)
        } finally {
            db1.close()
        }

        // Reopen database from SQLite storage to simulate cold restart durability
        val db2 = Room.databaseBuilder(context, FawateeriLocalDatabase::class.java, dbName).build()
        try {
            val custody2 = LocalReceiptCustody(db2.localLedgerDao(), filesDir) { nowMs + 120_000L }
            val repo2 = LocalLedgerRepository(db2, custody2) { nowMs + 120_000L }

            val choice = repo2.getOrInitWorkspaceChoice()
            assertEquals(LocalWorkspaceMode.GUEST, choice.activeMode)
            assertEquals(guestWorkspaceId, choice.guestWorkspaceId)

            val snap = repo2.observeWorkspaceSnapshot(guestWorkspaceId).first()
            assertEquals(1, snap.invoices.size)
            assertEquals(createdInvoiceId, snap.invoices.single().id)
            assertEquals(18_575L, snap.invoices.single().amountMinor)
            assertEquals(1, snap.incomes.size)
            assertEquals(0, snap.unconfirmedOutbox.size)

            val projected = DashboardProjection.project(
                invoices = snap.invoices,
                incomes = snap.incomes,
                period = CyclePeriod.MONTHLY,
                query = "",
                sortOrder = InvoiceSortOrder.NEWEST,
                nowMs = nowMs + 120_000L,
                timeZone = TimeZone.getTimeZone("Europe/Istanbul"),
            )
            assertEquals(150_000L, projected.cycleIncomeMinor)
            assertEquals(18_575L, projected.cycleExpensesMinor)
            assertEquals(131_425L, projected.remainingBalanceMinor)
            assertTrue(projected.filteredInvoices.single().notes == "عمل دون إنترنت")
        } finally {
            db2.close()
        }
    }
}
