package com.example.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

class InvoiceDraftTest {

    @Test
    fun `three rows quantity multiplication and exact minor-unit decimal math`() {
        val rows = listOf(
            DraftLineItem(1L, name = "خبز", quantityText = "3", unitPriceText = "19.99", category = InvoiceCategory.GROCERIES),
            DraftLineItem(2L, name = "صابون", quantityText = "2", unitPriceText = "0.10", category = InvoiceCategory.CLEANING),
            DraftLineItem(3L, name = "قميص قطني", quantityText = "1", unitPriceText = "0.20", category = InvoiceCategory.CLOTHING_SHOES),
        )

        val result = InvoiceDraftLogic.validateAndBuildSnapshot(
            rows = rows,
            currencyCode = InvoiceCurrencyCode.TRY,
            customCurrencyLabel = "",
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = null,
            invoiceDateMs = 1_735_000_000_000L,
        )

        assertTrue(result is DraftValidationResult.Valid)
        val snapshot = (result as DraftValidationResult.Valid).snapshot
        // 59.97 + 0.20 + 0.20 = 60.37 exact (6037 minor units)
        assertEquals(6037L, snapshot.amountMinor)
        assertEquals(60.37, snapshot.amount, 0.0001)
        assertEquals(3, snapshot.lineItems.size)
        assertEquals(3, snapshot.lineItems[0].quantity)
        assertEquals(19.99, snapshot.lineItems[0].unitPrice!!, 0.0001)
        assertEquals(59.97, snapshot.lineItems[0].price, 0.0001)
        assertEquals(
            listOf(InvoiceCategory.GROCERIES, InvoiceCategory.CLEANING, InvoiceCategory.CLOTHING_SHOES),
            snapshot.categories,
        )

        // Repository validation accepts canonical snapshot
        val repoValidated = InvoiceDraftLogic.validateSnapshotForPersistence(
            title = snapshot.title,
            amount = snapshot.amount,
            categories = snapshot.categories,
            lineItems = snapshot.lineItems,
            currencyCode = snapshot.currencyCode,
            customCurrencyLabel = snapshot.customCurrencyLabel,
            invoiceDateMs = snapshot.invoiceDateMs,
        )
        assertEquals(6037L, repoValidated.amountMinor)
    }

    @Test
    fun `arabic indic and persian digits and decimal separator accepted while ambiguous and malformed rejected`() {
        val arabicResult = InvoiceDraftLogic.parsePositiveMoneyMinor("١٢٫٥٠")
        assertTrue(arabicResult is MoneyParseResult.Valid)
        assertEquals(1250L, (arabicResult as MoneyParseResult.Valid).minorUnits)

        val persianResult = InvoiceDraftLogic.parsePositiveMoneyMinor("۱۲,۲۵")
        assertTrue(persianResult is MoneyParseResult.Valid)
        assertEquals(1225L, (persianResult as MoneyParseResult.Valid).minorUnits)

        val qtyArabic = InvoiceDraftLogic.parsePositiveQuantity("٣")
        assertTrue(qtyArabic is QuantityParseResult.Valid)
        assertEquals(3, (qtyArabic as QuantityParseResult.Valid).quantity)

        val qtyPersian = InvoiceDraftLogic.parsePositiveQuantity("۴")
        assertTrue(qtyPersian is QuantityParseResult.Valid)
        assertEquals(4, (qtyPersian as QuantityParseResult.Valid).quantity)

        val rejectedInputs = listOf(
            "",
            "0",
            "0.00",
            "-5",
            "+5",
            "1,234.56",
            "1.234,56",
            "1,234",
            "12.345",
            "12.",
            ".50",
            "12..5",
            "100000001",
            "abc",
        )
        rejectedInputs.forEach { bad ->
            val parsed = InvoiceDraftLogic.parsePositiveMoneyMinor(bad)
            assertTrue("Expected '$bad' to be rejected", parsed is MoneyParseResult.Invalid)
        }
    }

    @Test
    fun `incomplete second row blocks save while untouched placeholder row is ignored`() {
        val incompleteRows = listOf(
            DraftLineItem(1L, name = "خبز", quantityText = "1", unitPriceText = "20", category = InvoiceCategory.GROCERIES),
            DraftLineItem(2L, name = "حليب", quantityText = "1", unitPriceText = "", category = null),
        )
        val blocked = InvoiceDraftLogic.validateAndBuildSnapshot(
            rows = incompleteRows,
            currencyCode = InvoiceCurrencyCode.TRY,
            customCurrencyLabel = "",
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = null,
            invoiceDateMs = 1_735_000_000_000L,
        )
        assertTrue(blocked is DraftValidationResult.Invalid)
        assertEquals(2L, (blocked as DraftValidationResult.Invalid).rowId)

        val withUntouchedPlaceholder = listOf(
            DraftLineItem(1L, name = "خبز", quantityText = "1", unitPriceText = "20", category = InvoiceCategory.GROCERIES),
            DraftLineItem(2L, name = "", quantityText = "1", unitPriceText = "", category = null),
        )
        val allowed = InvoiceDraftLogic.validateAndBuildSnapshot(
            rows = withUntouchedPlaceholder,
            currencyCode = InvoiceCurrencyCode.TRY,
            customCurrencyLabel = "",
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = null,
            invoiceDateMs = 1_735_000_000_000L,
        )
        assertTrue(allowed is DraftValidationResult.Valid)
        assertEquals(1, (allowed as DraftValidationResult.Valid).snapshot.lineItems.size)
    }

    @Test
    fun `all six categories preserved without truncation and 30 row allowed 31 row rejected`() {
        val sixCategoryRows = InvoiceCategory.entries.mapIndexed { idx, cat ->
            DraftLineItem(
                id = idx + 1L,
                name = "بند ${idx + 1}",
                quantityText = "1",
                unitPriceText = "10",
                category = cat,
            )
        }
        assertEquals(6, sixCategoryRows.size)
        val sixResult = InvoiceDraftLogic.validateAndBuildSnapshot(
            rows = sixCategoryRows,
            currencyCode = InvoiceCurrencyCode.TRY,
            customCurrencyLabel = "",
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = null,
            invoiceDateMs = 1_735_000_000_000L,
        )
        assertTrue(sixResult is DraftValidationResult.Valid)
        val snap = (sixResult as DraftValidationResult.Valid).snapshot
        assertEquals(6, snap.categories.size)
        assertTrue(snap.categories.contains(InvoiceCategory.CLOTHING_SHOES))

        val thirtyRows = (1..30).map { i ->
            DraftLineItem(i.toLong(), "منتج $i", "1", "5", InvoiceCategory.GROCERIES)
        }
        val thirtyResult = InvoiceDraftLogic.validateAndBuildSnapshot(
            rows = thirtyRows,
            currencyCode = InvoiceCurrencyCode.TRY,
            customCurrencyLabel = "",
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = null,
            invoiceDateMs = 1_735_000_000_000L,
        )
        assertTrue(thirtyResult is DraftValidationResult.Valid)

        val thirtyOneRows = thirtyRows + DraftLineItem(31L, "منتج 31", "1", "5", InvoiceCategory.GROCERIES)
        val thirtyOneResult = InvoiceDraftLogic.validateAndBuildSnapshot(
            rows = thirtyOneRows,
            currencyCode = InvoiceCurrencyCode.TRY,
            customCurrencyLabel = "",
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = null,
            invoiceDateMs = 1_735_000_000_000L,
        )
        assertTrue(thirtyOneResult is DraftValidationResult.Invalid)
        assertEquals(DraftFieldError.ROW_LIMIT, (thirtyOneResult as DraftValidationResult.Invalid).field)
    }

    @Test
    fun `currency round trip and custom label validation and persistence guard`() {
        val customOk = InvoiceDraftLogic.validateCustomCurrencyLabel("د.أ")
        assertTrue(customOk is CustomCurrencyResult.Valid)

        val customTooLong = InvoiceDraftLogic.validateCustomCurrencyLabel("12345678901")
        assertTrue(customTooLong is CustomCurrencyResult.Invalid)

        val customControl = InvoiceDraftLogic.validateCustomCurrencyLabel("USD\n")
        assertTrue(customControl is CustomCurrencyResult.Invalid)

        val snapRes = InvoiceDraftLogic.validateAndBuildSnapshot(
            rows = listOf(DraftLineItem(1L, "معطف", "1", "120", InvoiceCategory.CLOTHING_SHOES)),
            currencyCode = InvoiceCurrencyCode.USD,
            customCurrencyLabel = "ignored",
            hasReceiptPhoto = true,
            receiptPhotoUri = "content://media/picker/1",
            notes = "ملاحظة",
            invoiceDateMs = 1_735_000_000_000L,
        )
        assertTrue(snapRes is DraftValidationResult.Valid)
        val snap = (snapRes as DraftValidationResult.Valid).snapshot
        assertEquals(InvoiceCurrencyCode.USD, snap.currencyCode)
        assertNull(snap.customCurrencyLabel)

        val reconstructed = Invoice(
            id = "inv_usd",
            title = snap.title,
            amount = snap.amount,
            categories = snap.categories.map { it.wireValue },
            hasReceiptPhoto = snap.hasReceiptPhoto,
            receiptPhotoUri = snap.receiptPhotoUri,
            notes = snap.notes,
            lineItems = snap.lineItems,
            invoiceDateMs = snap.invoiceDateMs,
            currencyCode = snap.currencyCode.wireValue,
            customCurrencyLabel = snap.customCurrencyLabel,
        )
        assertFalse(reconstructed.isTryCurrency())
        assertEquals("$", reconstructed.displayCurrencySymbol())

        val reopened = InvoiceDraftLogic.draftFromInvoice(reconstructed)
        assertEquals(InvoiceCurrencyCode.USD, reopened.currencyCode)
        assertEquals(1, reopened.rows.size)
        assertEquals("120", reopened.rows[0].unitPriceText)
        assertFalse(reopened.legacyReconciliationRequired)
    }

    @Test
    fun `legacy single category invoice opens editable while legacy mixed without items requires reconciliation`() {
        val legacySingle = Invoice(
            id = "legacy_1",
            title = "فاتورة كهرباء",
            amount = 320.0,
            categories = listOf(InvoiceCategory.SERVICES.wireValue),
            invoiceDateMs = 1_735_000_000_000L,
            lineItems = emptyList(),
        )
        val singleDraft = InvoiceDraftLogic.draftFromInvoice(legacySingle)
        assertFalse(singleDraft.legacyReconciliationRequired)
        assertEquals(1, singleDraft.rows.size)
        assertEquals("فاتورة كهرباء", singleDraft.rows[0].name)
        assertEquals("320", singleDraft.rows[0].unitPriceText)
        assertEquals(InvoiceCategory.SERVICES, singleDraft.rows[0].category)

        val legacyMixed = Invoice(
            id = "legacy_2",
            title = "مشتريات متنوعة",
            amount = 200.0,
            categories = listOf(InvoiceCategory.GROCERIES.wireValue, InvoiceCategory.CLEANING.wireValue),
            invoiceDateMs = 1_735_000_000_000L,
            lineItems = emptyList(),
        )
        val mixedDraft = InvoiceDraftLogic.draftFromInvoice(legacyMixed)
        assertTrue(mixedDraft.legacyReconciliationRequired)
        assertNotNull(mixedDraft.legacyReasonMessage)

        val blockedWithoutAck = InvoiceDraftLogic.validateAndBuildSnapshot(
            rows = listOf(DraftLineItem(1L, "خبز", "1", "200", InvoiceCategory.GROCERIES)),
            currencyCode = InvoiceCurrencyCode.TRY,
            customCurrencyLabel = "",
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = null,
            invoiceDateMs = legacyMixed.invoiceDateMs,
            legacyReconciliationRequired = true,
            legacyReconciliationAcknowledged = false,
        )
        assertTrue(blockedWithoutAck is DraftValidationResult.Invalid)
        assertEquals(DraftFieldError.LEGACY_RECONCILIATION, (blockedWithoutAck as DraftValidationResult.Invalid).field)
    }

    @Test
    fun `validateSnapshotForPersistence rejects three decimals and empty rows while V2 draft preserves exact minor units`() {
        // 3-decimal amount must be rejected (no rounding)
        var rejectedThreeDecimals = false
        try {
            InvoiceDraftLogic.validateSnapshotForPersistence(
                title = "قهوة",
                amount = 10.125,
                categories = listOf(InvoiceCategory.GROCERIES),
                lineItems = listOf(
                    InvoiceLineItem("قهوة", 10.125, InvoiceCategory.GROCERIES.wireValue, 1, 10.125)
                ),
                currencyCode = InvoiceCurrencyCode.TRY,
                customCurrencyLabel = null,
                invoiceDateMs = 1_735_000_000_000L,
            )
        } catch (_: IllegalArgumentException) {
            rejectedThreeDecimals = true
        }
        assertTrue(rejectedThreeDecimals)

        // Empty line items rejected
        var rejectedEmpty = false
        try {
            InvoiceDraftLogic.validateSnapshotForPersistence(
                title = "فارغة",
                amount = 10.0,
                categories = listOf(InvoiceCategory.GROCERIES),
                lineItems = emptyList(),
                currencyCode = InvoiceCurrencyCode.TRY,
                customCurrencyLabel = null,
                invoiceDateMs = 1_735_000_000_000L,
            )
        } catch (_: IllegalArgumentException) {
            rejectedEmpty = true
        }
        assertTrue(rejectedEmpty)

        // Exact V2 minor units preserved without Double drift
        val v2Invoice = Invoice(
            id = "inv_v2_exact",
            title = "قهوة",
            amount = 59.97,
            amountMinor = 5_997L,
            storageFormat = InvoiceStorageFormat.V2_SUBCOLLECTION,
            schemaVersion = 2,
            revision = 2,
            categories = listOf(InvoiceCategory.GROCERIES.wireValue),
            invoiceDateMs = 1_735_000_000_000L,
            currencyCode = InvoiceCurrencyCode.TRY.wireValue,
            lineItems = listOf(
                InvoiceLineItem(
                    name = "قهوة",
                    price = 59.97,
                    category = InvoiceCategory.GROCERIES.wireValue,
                    quantity = 3,
                    unitPrice = 19.99,
                    unitPriceMinor = 1_999L,
                    lineTotalMinor = 5_997L,
                    slot = 0,
                )
            ),
        )
        val draft = InvoiceDraftLogic.draftFromInvoice(v2Invoice)
        assertFalse(draft.legacyReconciliationRequired)
        assertEquals(1, draft.rows.size)
        assertEquals("3", draft.rows[0].quantityText)
        assertEquals("19.99", draft.rows[0].unitPriceText)
        assertEquals(InvoiceCategory.GROCERIES, draft.rows[0].category)

        // Malformed V2 invoice (unknown category) must fail closed, never coerce to legacy default
        val malformedV2 = v2Invoice.copy(
            lineItems = listOf(
                InvoiceLineItem(
                    name = "قهوة",
                    price = 10.0,
                    category = "NOT_A_CATEGORY",
                    quantity = 1,
                    unitPrice = 10.0,
                    unitPriceMinor = 1_000L,
                    lineTotalMinor = 1_000L,
                    slot = 0,
                )
            )
        )
        var threwIntegrity = false
        try {
            InvoiceDraftLogic.draftFromInvoice(malformedV2)
        } catch (_: InvoiceDataIntegrityException) {
            threwIntegrity = true
        }
        assertTrue(threwIntegrity)
    }

    @Test
    fun `bundled rubik font assets match official sha256 hashes, true OS2 weight classes, and Arabic glyph cmap`() {
        val rootDir = locateRepoRoot()
        val expectedFonts = listOf(
            Triple(
                "app/src/main/res/font/rubik.ttf",
                "2e5d19fe1795e58d28da0b26bb77ee7020d67ff48e99b21cb82dc6c39908a9d9",
                400,
            ),
            Triple(
                "app/src/main/res/font/rubik_medium.ttf",
                "5a640dd2d794bde9ac35773d9d5333f93e55a98d2ddf33452d64fd7f5addb196",
                500,
            ),
            Triple(
                "app/src/main/res/font/rubik_semibold.ttf",
                "5011ff17eba3fe36ca8c37ca9e52753bcb85a84644574f6858b7ad3bf0cb2cad",
                600,
            ),
            Triple(
                "app/src/main/res/font/rubik_bold.ttf",
                "eb70395288eb1fe4abab5af7f46b7d3d463fff6215f264488c7508bcb36cbb7c",
                700,
            ),
        )

        expectedFonts.forEach { (relPath, expectedHash, expectedWeight) ->
            val file = File(rootDir, relPath)
            assertTrue("Missing font file $relPath", file.exists())
            val bytes = file.readBytes()
            val actualHash = MessageDigest.getInstance("SHA-256")
                .digest(bytes)
                .joinToString("") { "%02x".format(it) }
            assertEquals("SHA-256 mismatch for $relPath", expectedHash, actualHash)
            assertEquals("OS/2 usWeightClass mismatch for $relPath", expectedWeight, readOs2WeightClass(bytes))
            assertTrue("Expected Arabic glyph U+0627 in $relPath", ttfHasUnicodeCodepoint(bytes, 0x0627))
            assertTrue("Expected Arabic glyph U+0641 in $relPath", ttfHasUnicodeCodepoint(bytes, 0x0641))
        }
    }

    private fun locateRepoRoot(): File {
        var dir = File(System.getProperty("user.dir") ?: ".").absoluteFile
        repeat(5) {
            if (File(dir, "app/src/main/res/font/rubik.ttf").exists()) return dir
            dir = dir.parentFile ?: return dir
        }
        return dir
    }

    private fun findTtfTable(bytes: ByteArray, tag: String): Pair<Int, Int> {
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        val numTables = buf.getShort(4).toInt() and 0xFFFF
        for (i in 0 until numTables) {
            val entryOffset = 12 + i * 16
            val t = String(bytes, entryOffset, 4, Charsets.US_ASCII)
            if (t == tag) {
                val offset = buf.getInt(entryOffset + 8)
                val length = buf.getInt(entryOffset + 12)
                return offset to length
            }
        }
        error("TTF table $tag not found")
    }

    private fun readOs2WeightClass(bytes: ByteArray): Int {
        val (offset, _) = findTtfTable(bytes, "OS/2")
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        // OS/2 usWeightClass is uint16 at byte offset 4 inside OS/2 table
        return buf.getShort(offset + 4).toInt() and 0xFFFF
    }

    private fun ttfHasUnicodeCodepoint(bytes: ByteArray, codepoint: Int): Boolean {
        val (cmapOffset, _) = findTtfTable(bytes, "cmap")
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        val numSubtables = buf.getShort(cmapOffset + 2).toInt() and 0xFFFF
        for (i in 0 until numSubtables) {
            val recOffset = cmapOffset + 4 + i * 8
            val subOffset = cmapOffset + buf.getInt(recOffset + 4)
            val format = buf.getShort(subOffset).toInt() and 0xFFFF
            if (format == 4) {
                val segCount = (buf.getShort(subOffset + 6).toInt() and 0xFFFF) / 2
                val endCodesStart = subOffset + 14
                val startCodesStart = endCodesStart + segCount * 2 + 2
                for (s in 0 until segCount) {
                    val endCode = buf.getShort(endCodesStart + s * 2).toInt() and 0xFFFF
                    val startCode = buf.getShort(startCodesStart + s * 2).toInt() and 0xFFFF
                    if (codepoint in startCode..endCode) return true
                }
            }
        }
        return false
    }
}
