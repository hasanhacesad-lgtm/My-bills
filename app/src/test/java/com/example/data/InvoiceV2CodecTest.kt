package com.example.data

import com.google.firebase.Timestamp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class InvoiceV2CodecTest {

    private val uid = "alice_uid_001"
    private val otherUid = "bob_uid_002"
    private val invId = "inv_v2_001"
    private val tsCreated = Timestamp(1_735_000_000L, 0)
    private val tsUpdated = Timestamp(1_735_000_100L, 0)
    private val tsDeleted = Timestamp(1_735_000_200L, 0)

    private fun validV2ParentMap(
        revision: Any = 1L,
        itemCount: Any = 1L,
        currencyCode: Any = "TRY",
        customCurrencyLabel: Any? = null,
        includeCustomKey: Boolean = false,
        hasReceiptPhoto: Any = false,
        receiptPhotoUri: Any? = null,
        includeReceiptKey: Boolean = false,
        notes: Any? = null,
        includeNotesKey: Boolean = false,
        invoiceDateMs: Any = 1_735_000_000_000L,
        userId: Any = uid,
        schemaVersion: Any = 2L,
        state: Any = "ACTIVE",
        createdAt: Any? = tsCreated,
        updatedAt: Any? = tsUpdated,
    ): MutableMap<String, Any?> {
        val m = linkedMapOf<String, Any?>(
            "userId" to userId,
            "schemaVersion" to schemaVersion,
            "state" to state,
            "revision" to revision,
            "itemCount" to itemCount,
            "invoiceDateMs" to invoiceDateMs,
            "currencyCode" to currencyCode,
            "hasReceiptPhoto" to hasReceiptPhoto,
            "createdAt" to createdAt,
            "updatedAt" to updatedAt,
        )
        if (includeCustomKey) m["customCurrencyLabel"] = customCurrencyLabel
        if (includeReceiptKey) m["receiptPhotoUri"] = receiptPhotoUri
        if (includeNotesKey) m["notes"] = notes
        return m
    }

    private fun validV2RowMap(
        slot: Any = 0L,
        revision: Any = 1L,
        name: Any = "قهوة عربية",
        category: Any = "GROCERIES",
        quantity: Any = 2L,
        unitPriceMinor: Any = 1550L,
        userId: Any = uid,
        invoiceId: Any = invId,
        updatedAt: Any? = tsUpdated,
    ): MutableMap<String, Any?> = linkedMapOf(
        "userId" to userId,
        "invoiceId" to invoiceId,
        "slot" to slot,
        "revision" to revision,
        "name" to name,
        "category" to category,
        "quantity" to quantity,
        "unitPriceMinor" to unitPriceMinor,
        "updatedAt" to updatedAt,
    )

    @Test
    fun `encode V2 active parent, tombstone, and line item emit exact wire keys and integer types`() {
        val lineInputs = InvoiceV2Codec.validateLineItemsForV2Write(
            listOf(
                InvoiceLineItem(
                    name = "قهوة",
                    price = 31.0,
                    category = InvoiceCategory.GROCERIES.wireValue,
                    quantity = 2,
                    unitPrice = 15.5,
                    unitPriceMinor = 1550L,
                    lineTotalMinor = 3100L,
                )
            )
        )

        val parentMap = InvoiceV2Codec.encodeV2ActiveParent(
            userId = uid,
            revision = 1,
            itemCount = 1,
            invoiceDateMs = 1_735_000_000_000L,
            currencyCode = InvoiceCurrencyCode.CUSTOM,
            customCurrencyLabel = "د.أ",
            hasReceiptPhoto = true,
            receiptPhotoUri = "content://media/picker/1",
            notes = "ملاحظة اختبار",
            createdAtValue = tsCreated,
            updatedAtValue = tsUpdated,
        )
        assertEquals(InvoiceV2Codec.V2_ACTIVE_ALLOWED_KEYS, parentMap.keys)
        assertFalse(parentMap.containsKey("title"))
        assertFalse(parentMap.containsKey("amount"))
        assertFalse(parentMap.containsKey("categories"))
        assertFalse(parentMap.containsKey("lineItems"))
        assertFalse(parentMap.containsKey("deletedAt"))
        assertTrue(parentMap["schemaVersion"] is Int)
        assertTrue(parentMap["revision"] is Int)
        assertTrue(parentMap["itemCount"] is Int)
        assertTrue(parentMap["invoiceDateMs"] is Long)

        val lineMap = InvoiceV2Codec.encodeV2LineItem(
            userId = uid,
            invoiceId = invId,
            slot = 0,
            revision = 1,
            line = lineInputs[0],
            updatedAtValue = tsUpdated,
        )
        assertEquals(InvoiceV2Codec.V2_LINE_ITEM_EXACT_KEYS, lineMap.keys)
        assertTrue(lineMap["slot"] is Int)
        assertTrue(lineMap["revision"] is Int)
        assertTrue(lineMap["quantity"] is Int)
        assertTrue(lineMap["unitPriceMinor"] is Long)

        val tombstoneMap = InvoiceV2Codec.encodeV2DeletedTombstone(
            userId = uid,
            revision = 2,
            createdAtValue = tsCreated,
            updatedAtValue = tsUpdated,
            deletedAtValue = tsDeleted,
        )
        assertEquals(InvoiceV2Codec.V2_DELETED_EXACT_KEYS, tombstoneMap.keys)
        assertEquals("DELETED", tombstoneMap["state"])
        assertEquals(0, tombstoneMap["itemCount"])
        assertFalse(tombstoneMap.containsKey("invoiceDateMs"))
        assertFalse(tombstoneMap.containsKey("currencyCode"))
        assertFalse(tombstoneMap.containsKey("notes"))
    }

    @Test
    fun `valid 1, 6, and 30 rows assemble cleanly while 0 and 31 are rejected`() {
        // 0 rows rejected
        try {
            InvoiceV2Codec.validateLineItemsForV2Write(emptyList())
            fail("Expected 0 rows to be rejected")
        } catch (_: IllegalArgumentException) {
            // expected
        }

        // 31 rows rejected
        val thirtyOne = (1..31).map { i ->
            InvoiceLineItem("منتج $i", 10.0, InvoiceCategory.GROCERIES.wireValue, 1, 10.0, unitPriceMinor = 1000L, lineTotalMinor = 1000L)
        }
        try {
            InvoiceV2Codec.validateLineItemsForV2Write(thirtyOne)
            fail("Expected 31 rows to be rejected")
        } catch (_: IllegalArgumentException) {
            // expected
        }

        // 1, 6, 30 assemble with exact totals & derived categories/titles
        for (count in listOf(1, 6, 30)) {
            val parentDecoded = InvoiceV2Codec.decodeParentDocument(
                invId,
                validV2ParentMap(revision = 1L, itemCount = count.toLong()),
                uid,
            )
            assertTrue(parentDecoded is InvoiceV2Codec.DecodedParent.V2Active)
            val rows = (0 until count).map { slot ->
                val cat = InvoiceCategory.entries[slot % InvoiceCategory.entries.size].wireValue
                RawDocument(
                    id = slot.toString(),
                    data = validV2RowMap(
                        slot = slot.toLong(),
                        revision = 1L,
                        name = "بند ${slot + 1}",
                        category = cat,
                        quantity = 2L,
                        unitPriceMinor = 125L, // 2 * 1.25 = 2.50 (250 minor)
                    ),
                )
            }
            val result = InvoiceV2Codec.assembleV2Invoice(
                parent = parentDecoded as InvoiceV2Codec.DecodedParent.V2Active,
                rawRows = rows,
                expectedUid = uid,
            )
            assertTrue("Expected success for $count rows", result is InvoiceV2Codec.AssembleV2Result.Success)
            val inv = (result as InvoiceV2Codec.AssembleV2Result.Success).invoice
            assertEquals(count * 250L, inv.amountMinor)
            assertEquals(count, inv.lineItems.size)
            assertEquals(InvoiceStorageFormat.V2_SUBCOLLECTION, inv.storageFormat)
            assertEquals(2, inv.schemaVersion)
            assertEquals(1, inv.revision)
        }
    }

    @Test
    fun `parent decoder fails closed on malformed schema, ownership, types, currency, receipt, timestamps, and tombstones`() {
        val badParents: List<Pair<String, Map<String, Any?>>> = listOf(
            "unknown_version" to validV2ParentMap(schemaVersion = 3L),
            "float_version" to validV2ParentMap(schemaVersion = 2.0),
            "float_revision" to validV2ParentMap(revision = 1.0),
            "zero_revision" to validV2ParentMap(revision = 0L),
            "itemCount_0" to validV2ParentMap(itemCount = 0L),
            "itemCount_31" to validV2ParentMap(itemCount = 31L),
            "float_itemCount" to validV2ParentMap(itemCount = 1.0),
            "owner_mismatch" to validV2ParentMap(userId = otherUid),
            "date_zero" to validV2ParentMap(invoiceDateMs = 0L),
            "date_over_max" to validV2ParentMap(invoiceDateMs = InvoiceV2Codec.MAX_INVOICE_DATE_MS + 1L),
            "unknown_currency" to validV2ParentMap(currencyCode = "GBP"),
            "custom_missing_label" to validV2ParentMap(currencyCode = "CUSTOM"),
            "custom_control_char" to validV2ParentMap(currencyCode = "CUSTOM", includeCustomKey = true, customCurrencyLabel = "SAR\n"),
            "custom_over_10" to validV2ParentMap(currencyCode = "CUSTOM", includeCustomKey = true, customCurrencyLabel = "12345678901"),
            "try_with_custom_label" to validV2ParentMap(currencyCode = "TRY", includeCustomKey = true, customCurrencyLabel = "TL"),
            "uri_without_flag" to validV2ParentMap(hasReceiptPhoto = false, includeReceiptKey = true, receiptPhotoUri = "content://x"),
            "notes_over_500" to validV2ParentMap(includeNotesKey = true, notes = "أ".repeat(501)),
            "missing_createdAt" to validV2ParentMap(createdAt = null),
            "missing_updatedAt" to validV2ParentMap(updatedAt = null),
            "derived_amount_present" to validV2ParentMap().apply { put("amount", 10.0) },
            "derived_title_present" to validV2ParentMap().apply { put("title", "خبز") },
            "derived_lineItems_present" to validV2ParentMap().apply { put("lineItems", emptyList<Any>()) },
            "deletedAt_on_active" to validV2ParentMap().apply { put("deletedAt", tsDeleted) },
            "tombstone_rev_1" to mapOf(
                "userId" to uid, "schemaVersion" to 2L, "state" to "DELETED", "revision" to 1L,
                "itemCount" to 0L, "createdAt" to tsCreated, "updatedAt" to tsUpdated, "deletedAt" to tsDeleted,
            ),
            "tombstone_extra_financial" to mapOf(
                "userId" to uid, "schemaVersion" to 2L, "state" to "DELETED", "revision" to 2L,
                "itemCount" to 0L, "invoiceDateMs" to 1_735_000_000_000L,
                "createdAt" to tsCreated, "updatedAt" to tsUpdated, "deletedAt" to tsDeleted,
            ),
            "contradictory_legacy_v2_field" to mapOf(
                "userId" to uid, "title" to "قديمة", "amount" to 10.0, "categories" to listOf("GROCERIES"),
                "hasReceiptPhoto" to false, "invoiceDateMs" to 1_735_000_000_000L,
                "state" to "ACTIVE", "createdAt" to tsCreated, "updatedAt" to tsUpdated,
            ),
            "legacy_unknown_category" to mapOf(
                "userId" to uid, "title" to "قديمة", "amount" to 10.0, "categories" to listOf("HEALTHCARE"),
                "hasReceiptPhoto" to false, "invoiceDateMs" to 1_735_000_000_000L,
                "createdAt" to tsCreated, "updatedAt" to tsUpdated,
            ),
        )

        for ((label, map) in badParents) {
            val decoded = InvoiceV2Codec.decodeParentDocument(invId, map, uid)
            assertTrue("Expected Invalid for $label, got $decoded", decoded is InvoiceV2Codec.DecodedParent.Invalid)
        }

        // Invalid document ID
        assertTrue(InvoiceV2Codec.decodeParentDocument("bad/id", validV2ParentMap(), uid) is InvoiceV2Codec.DecodedParent.Invalid)

        // Valid tombstone decodes as V2DeletedTombstone
        val validTombstone = InvoiceV2Codec.decodeParentDocument(
            invId,
            mapOf(
                "userId" to uid, "schemaVersion" to 2L, "state" to "DELETED", "revision" to 2L,
                "itemCount" to 0L, "createdAt" to tsCreated, "updatedAt" to tsUpdated, "deletedAt" to tsDeleted,
            ),
            uid,
        )
        assertTrue(validTombstone is InvoiceV2Codec.DecodedParent.V2DeletedTombstone)
    }

    @Test
    fun `child decoder and assembler reject malformed fields, strict categories, slot mismatch, gaps, duplicates, and mixed revisions`() {
        val parent = InvoiceV2Codec.decodeParentDocument(invId, validV2ParentMap(revision = 2L, itemCount = 2L), uid)
            as InvoiceV2Codec.DecodedParent.V2Active

        // Non-canonical slot doc id "00"
        assertTrue(
            InvoiceV2Codec.decodeV2LineItem("00", validV2RowMap(slot = 0L, revision = 2L), uid, invId)
                is InvoiceV2Codec.DecodedLineItem.Invalid
        )
        // Unknown category (no fallback to OTHER)
        assertTrue(
            InvoiceV2Codec.decodeV2LineItem("0", validV2RowMap(slot = 0L, revision = 2L, category = "BAD_CAT"), uid, invId)
                is InvoiceV2Codec.DecodedLineItem.Invalid
        )
        // Floating unitPriceMinor rejected
        assertTrue(
            InvoiceV2Codec.decodeV2LineItem("0", validV2RowMap(slot = 0L, revision = 2L, unitPriceMinor = 1550.0), uid, invId)
                is InvoiceV2Codec.DecodedLineItem.Invalid
        )
        // Foreign invoiceId rejected
        assertTrue(
            InvoiceV2Codec.decodeV2LineItem("0", validV2RowMap(slot = 0L, revision = 2L, invoiceId = "other_inv"), uid, invId)
                is InvoiceV2Codec.DecodedLineItem.Invalid
        )
        // Missing updatedAt rejected
        assertTrue(
            InvoiceV2Codec.decodeV2LineItem("0", validV2RowMap(slot = 0L, revision = 2L, updatedAt = null), uid, invId)
                is InvoiceV2Codec.DecodedLineItem.Invalid
        )

        // Mixed revision -> RevisionMismatch
        val mixedRes = InvoiceV2Codec.assembleV2Invoice(
            parent,
            listOf(
                RawDocument("0", validV2RowMap(slot = 0L, revision = 2L)),
                RawDocument("1", validV2RowMap(slot = 1L, revision = 1L)),
            ),
            uid,
        )
        assertTrue(mixedRes is InvoiceV2Codec.AssembleV2Result.RevisionMismatch)

        // Missing slot 1 (only slot 0 and slot 2) -> Corrupt (slot out of range)
        val gapRes = InvoiceV2Codec.assembleV2Invoice(
            parent,
            listOf(
                RawDocument("0", validV2RowMap(slot = 0L, revision = 2L)),
                RawDocument("2", validV2RowMap(slot = 2L, revision = 2L)),
            ),
            uid,
        )
        assertTrue(gapRes is InvoiceV2Codec.AssembleV2Result.Corrupt)

        // Extra stale slot 2 on itemCount=2 -> RevisionMismatch (count mismatch)
        val extraRes = InvoiceV2Codec.assembleV2Invoice(
            parent,
            listOf(
                RawDocument("0", validV2RowMap(slot = 0L, revision = 2L)),
                RawDocument("1", validV2RowMap(slot = 1L, revision = 2L)),
                RawDocument("2", validV2RowMap(slot = 2L, revision = 2L)),
            ),
            uid,
        )
        assertTrue(extraRes is InvoiceV2Codec.AssembleV2Result.RevisionMismatch)
    }

    @Test
    fun `exact checked arithmetic enforces max product beyond JS safe integer, aggregate cap, and Long overflow`() {
        // Exact boundary: 2 * 5_000_000_000 = 10_000_000_000 succeeds
        assertEquals(10_000_000_000L, InvoiceV2Codec.checkedMultiplyMinor(2, 5_000_000_000L))

        // Extreme product 999_999 * 10_000_000_000L = 9_999_990_000_000_000L > JS MAX_SAFE_INTEGER (9_007_199_254_740_991L)
        val rawExtreme = Math.multiplyExact(999_999L, 10_000_000_000L)
        assertTrue(rawExtreme > 9_007_199_254_740_991L)
        try {
            InvoiceV2Codec.checkedMultiplyMinor(999_999, 10_000_000_000L)
            fail("Expected checkedMultiplyMinor to reject extreme product > 10B")
        } catch (_: InvoiceArithmeticOverflowException) {
            // expected
        }

        // Aggregate across 2 valid rows (6B + 5B = 11B > 10B) rejected fail-closed by assembler
        val parent = InvoiceV2Codec.decodeParentDocument(invId, validV2ParentMap(revision = 1L, itemCount = 2L), uid)
            as InvoiceV2Codec.DecodedParent.V2Active
        val aggOver = InvoiceV2Codec.assembleV2Invoice(
            parent,
            listOf(
                RawDocument("0", validV2RowMap(slot = 0L, revision = 1L, quantity = 1L, unitPriceMinor = 6_000_000_000L)),
                RawDocument("1", validV2RowMap(slot = 1L, revision = 1L, quantity = 1L, unitPriceMinor = 5_000_000_000L)),
            ),
            uid,
        )
        assertTrue(aggOver is InvoiceV2Codec.AssembleV2Result.Corrupt)
        assertEquals("aggregate_total_exceeds_max", (aggOver as InvoiceV2Codec.AssembleV2Result.Corrupt).reason)

        // Checked cumulative Long overflow throws (never wraps)
        try {
            InvoiceV2Codec.checkedAddMinor(Long.MAX_VALUE, 1L)
            fail("Expected checkedAddMinor overflow")
        } catch (_: InvoiceArithmeticOverflowException) {
            // expected
        }
    }

    @Test
    fun `legacy V1 decodes read-only with deterministic fingerprint sensitive to mutations`() {
        val legacyMap = linkedMapOf<String, Any?>(
            "userId" to uid,
            "title" to "سوبرماركت قديم",
            "amount" to 120.5,
            "categories" to listOf("GROCERIES", "CLEANING"),
            "hasReceiptPhoto" to false,
            "invoiceDateMs" to 1_730_000_000_000L,
            "currencyCode" to "TRY",
            "lineItems" to listOf(
                mapOf("name" to "خبز", "price" to 20.5, "category" to "GROCERIES"),
                mapOf("name" to "صابون", "price" to 100.0, "category" to "CLEANING", "quantity" to 1L, "unitPrice" to null),
            ),
            "createdAt" to tsCreated,
            "updatedAt" to tsUpdated,
        )
        val decoded1 = InvoiceV2Codec.decodeParentDocument("legacy_1", legacyMap, uid)
        assertTrue(decoded1 is InvoiceV2Codec.DecodedParent.LegacyV1)
        val inv1 = (decoded1 as InvoiceV2Codec.DecodedParent.LegacyV1).invoice
        assertEquals(InvoiceStorageFormat.LEGACY_V1, inv1.storageFormat)
        assertNull(inv1.schemaVersion)
        assertEquals(12_050L, inv1.amountMinor)
        assertEquals(2, inv1.lineItems.size)

        val mutatedMap = legacyMap.toMutableMap().apply { put("amount", 125.0) }
        val decoded2 = InvoiceV2Codec.decodeParentDocument("legacy_1", mutatedMap, uid) as InvoiceV2Codec.DecodedParent.LegacyV1
        assertNotEquals(inv1.legacyFingerprint, decoded2.invoice.legacyFingerprint)
    }
}
