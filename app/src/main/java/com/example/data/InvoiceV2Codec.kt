package com.example.data

import com.google.firebase.Timestamp
import com.google.firebase.firestore.FieldValue
import java.security.MessageDigest

/**
 * Pure fail-closed V2 invoice wire codec, validator, exact integer arithmetic engine,
 * and legacy V1 coexistence decoder/fingerprint generator.
 *
 * Wire contract matches root firestore.rules verbatim:
 * - Parent: /users/{uid}/invoices/{invoiceId}
 *   - ACTIVE: schemaVersion=2, state="ACTIVE", revision>=1, itemCount=1..30, exact allowlist (10 required + <=3 optional)
 *   - DELETED: schemaVersion=2, state="DELETED", revision>=2, itemCount=0, exact 8 keys
 *   - Legacy V1: omits schemaVersion (read-only + owner delete + explicit CAS upgrade on edit)
 * - Children: /users/{uid}/invoices/{invoiceId}/lineItems/{slotId} ("0".."29")
 *   - Exact 9 keys: userId, invoiceId, slot, revision, name, category, quantity, unitPriceMinor, updatedAt
 */
object InvoiceV2Codec {

    const val SCHEMA_VERSION_V2 = 2
    const val STATE_ACTIVE = "ACTIVE"
    const val STATE_DELETED = "DELETED"

    const val MAX_LINE_ITEMS = 30
    const val MAX_CATEGORIES = 6
    const val MAX_QUANTITY = 999_999
    const val MAX_AMOUNT_MINOR = 10_000_000_000L // 100,000,000.00
    const val MAX_INVOICE_DATE_MS = 4_102_444_800_000L
    const val MAX_ITEM_NAME_LENGTH = 80
    const val MAX_TITLE_LENGTH = 150
    const val MAX_NOTES_LENGTH = 500
    const val MAX_RECEIPT_URI_LENGTH = 1000
    const val MAX_CUSTOM_CURRENCY_LENGTH = 10

    val VALID_ID_REGEX = Regex("^[a-zA-Z0-9_\\-]{1,128}$")
    val VALID_SLOT_ID_REGEX = Regex("^([0-9]|[12][0-9])$")
    private val CONTROL_CHAR_REGEX = Regex("[\\x00-\\x1F\\x7F]")

    val V2_ACTIVE_REQUIRED_KEYS = setOf(
        "userId",
        "schemaVersion",
        "state",
        "revision",
        "itemCount",
        "invoiceDateMs",
        "currencyCode",
        "hasReceiptPhoto",
        "createdAt",
        "updatedAt",
    )

    val V2_ACTIVE_ALLOWED_KEYS = V2_ACTIVE_REQUIRED_KEYS + setOf(
        "customCurrencyLabel",
        "receiptPhotoUri",
        "notes",
    )

    val V2_DELETED_EXACT_KEYS = setOf(
        "userId",
        "schemaVersion",
        "state",
        "revision",
        "itemCount",
        "createdAt",
        "updatedAt",
        "deletedAt",
    )

    val V2_LINE_ITEM_EXACT_KEYS = setOf(
        "userId",
        "invoiceId",
        "slot",
        "revision",
        "name",
        "category",
        "quantity",
        "unitPriceMinor",
        "updatedAt",
    )

    private val V2_ONLY_PARENT_KEYS = setOf("schemaVersion", "state", "revision", "itemCount", "deletedAt")

    private val LEGACY_V1_ALLOWED_KEYS = setOf(
        "userId",
        "title",
        "amount",
        "categories",
        "hasReceiptPhoto",
        "invoiceDateMs",
        "notes",
        "receiptPhotoUri",
        "lineItems",
        "currencyCode",
        "customCurrencyLabel",
        "createdAt",
        "updatedAt",
    )

    private val LEGACY_LINE_ITEM_ALLOWED_KEYS = setOf("name", "price", "category", "quantity", "unitPrice")

    data class ValidatedV2LineInput(
        val name: String,
        val category: InvoiceCategory,
        val quantity: Int,
        val unitPriceMinor: Long,
        val lineTotalMinor: Long,
    )

    sealed interface DecodedParent {
        data class V2Active(
            val invoiceId: String,
            val userId: String,
            val revision: Int,
            val itemCount: Int,
            val invoiceDateMs: Long,
            val currencyCode: InvoiceCurrencyCode,
            val customCurrencyLabel: String?,
            val hasReceiptPhoto: Boolean,
            val receiptPhotoUri: String?,
            val notes: String?,
            val createdAt: Timestamp,
            val updatedAt: Timestamp,
        ) : DecodedParent

        data class V2DeletedTombstone(
            val invoiceId: String,
            val userId: String,
            val revision: Int,
            val createdAt: Timestamp,
            val updatedAt: Timestamp,
            val deletedAt: Timestamp,
        ) : DecodedParent

        data class LegacyV1(
            val invoice: Invoice,
        ) : DecodedParent

        data class Invalid(
            val invoiceId: String,
            val reason: String,
        ) : DecodedParent
    }

    sealed interface DecodedLineItem {
        data class Valid(
            val slot: Int,
            val revision: Int,
            val name: String,
            val category: InvoiceCategory,
            val quantity: Int,
            val unitPriceMinor: Long,
            val lineTotalMinor: Long,
            val updatedAt: Timestamp,
        ) : DecodedLineItem

        data class Invalid(
            val docId: String,
            val reason: String,
        ) : DecodedLineItem
    }

    sealed interface AssembleV2Result {
        data class Success(val invoice: Invoice) : AssembleV2Result
        data class RevisionMismatch(val invoiceId: String, val reason: String) : AssembleV2Result
        data class Corrupt(val invoiceId: String, val reason: String) : AssembleV2Result
    }

    // ---- Checked Integer Arithmetic ----

    fun checkedMultiplyMinor(quantity: Int, unitPriceMinor: Long): Long {
        if (quantity !in 1..MAX_QUANTITY) {
            throw InvoiceArithmeticOverflowException("Quantity out of bounds: $quantity")
        }
        if (unitPriceMinor !in 1L..MAX_AMOUNT_MINOR) {
            throw InvoiceArithmeticOverflowException("Unit price minor out of bounds: $unitPriceMinor")
        }
        val product = try {
            Math.multiplyExact(quantity.toLong(), unitPriceMinor)
        } catch (e: ArithmeticException) {
            throw InvoiceArithmeticOverflowException("Line total multiplication overflow", e)
        }
        if (product !in 1L..MAX_AMOUNT_MINOR) {
            throw InvoiceArithmeticOverflowException("Line total exceeds max invoice minor bound")
        }
        return product
    }

    fun checkedAddMinor(a: Long, b: Long): Long {
        return try {
            Math.addExact(a, b)
        } catch (e: ArithmeticException) {
            throw InvoiceArithmeticOverflowException("Minor-unit addition overflow", e)
        }
    }

    fun checkedSubtractMinor(a: Long, b: Long): Long {
        return try {
            Math.subtractExact(a, b)
        } catch (e: ArithmeticException) {
            throw InvoiceArithmeticOverflowException("Minor-unit subtraction overflow", e)
        }
    }

    fun checkedAddBoundedInvoiceMinor(currentTotal: Long, lineMinor: Long): Long {
        val sum = checkedAddMinor(currentTotal, lineMinor)
        if (sum !in 1L..MAX_AMOUNT_MINOR) {
            throw InvoiceArithmeticOverflowException("Aggregate invoice total exceeds max bound")
        }
        return sum
    }

    // ---- Strict Primitive Extractors ----

    fun isValidId(id: String): Boolean = VALID_ID_REGEX.matches(id)

    fun isValidSlotId(slotId: String): Boolean = VALID_SLOT_ID_REGEX.matches(slotId)

    fun isValidCustomCurrencyString(raw: String): Boolean {
        if (raw.isEmpty() || raw.length > MAX_CUSTOM_CURRENCY_LENGTH) return false
        if (raw.trim().isEmpty()) return false
        if (CONTROL_CHAR_REGEX.containsMatchIn(raw)) return false
        val hasUnsafeUnicode = raw.any { ch ->
            ch.isISOControl() ||
                Character.getType(ch) == Character.FORMAT.toInt() ||
                Character.getType(ch) == Character.SURROGATE.toInt()
        }
        return !hasUnsafeUnicode
    }

    fun extractExactLong(raw: Any?): Long? = when (raw) {
        is Long -> raw
        is Int -> raw.toLong()
        is Short -> raw.toLong()
        is Byte -> raw.toLong()
        else -> null
    }

    fun extractExactInt(raw: Any?): Int? {
        val asLong = extractExactLong(raw) ?: return null
        if (asLong < Int.MIN_VALUE.toLong() || asLong > Int.MAX_VALUE.toLong()) return null
        return asLong.toInt()
    }

    private fun extractFiniteDouble(raw: Any?): Double? = when (raw) {
        is Double -> raw.takeIf { it.isFinite() }
        is Float -> raw.toDouble().takeIf { it.isFinite() }
        is Long -> raw.toDouble()
        is Int -> raw.toDouble()
        is Short -> raw.toDouble()
        is Byte -> raw.toDouble()
        else -> null
    }

    // ---- Encoding (Strict Wire Shapes) ----

    fun validateLineItemsForV2Write(items: List<InvoiceLineItem>): List<ValidatedV2LineInput> {
        require(items.size in 1..MAX_LINE_ITEMS) {
            "V2 invoice requires 1..$MAX_LINE_ITEMS line items, got ${items.size}"
        }
        var runningTotal = 0L
        return items.mapIndexed { idx, item ->
            val cleanName = item.name.trim()
            require(cleanName.isNotEmpty() && cleanName.length <= MAX_ITEM_NAME_LENGTH) {
                "Invalid item name at slot $idx"
            }
            val strictCat = InvoiceCategory.fromWireStrict(item.category)
                ?: throw IllegalArgumentException("Invalid category at slot $idx")
            val qty = item.quantity
            require(qty in 1..MAX_QUANTITY) { "Invalid quantity at slot $idx" }
            val unitMinor = item.resolvedUnitPriceMinor()
                ?: throw IllegalArgumentException("Invalid unitPriceMinor at slot $idx")
            val lineMinor = checkedMultiplyMinor(qty, unitMinor)
            item.lineTotalMinor?.let { explicitTotal ->
                require(explicitTotal == lineMinor) {
                    "Line total mismatch at slot $idx: $explicitTotal != $lineMinor"
                }
            }
            runningTotal = checkedAddBoundedInvoiceMinor(runningTotal, lineMinor)
            ValidatedV2LineInput(
                name = cleanName,
                category = strictCat,
                quantity = qty,
                unitPriceMinor = unitMinor,
                lineTotalMinor = lineMinor,
            )
        }
    }

    fun encodeV2ActiveParent(
        userId: String,
        revision: Int,
        itemCount: Int,
        invoiceDateMs: Long,
        currencyCode: InvoiceCurrencyCode,
        customCurrencyLabel: String?,
        hasReceiptPhoto: Boolean,
        receiptPhotoUri: String?,
        notes: String?,
        createdAtValue: Any = FieldValue.serverTimestamp(),
        updatedAtValue: Any = FieldValue.serverTimestamp(),
    ): Map<String, Any> {
        require(isValidId(userId)) { "Invalid userId" }
        require(revision >= 1) { "ACTIVE revision must be >= 1" }
        require(itemCount in 1..MAX_LINE_ITEMS) { "ACTIVE itemCount must be in 1..$MAX_LINE_ITEMS" }
        require(invoiceDateMs in 1L..MAX_INVOICE_DATE_MS) { "invoiceDateMs out of bounds" }
        require(createdAtValue is Timestamp || createdAtValue is FieldValue) { "Invalid createdAtValue" }
        require(updatedAtValue is Timestamp || updatedAtValue is FieldValue) { "Invalid updatedAtValue" }

        val payload = linkedMapOf<String, Any>(
            "userId" to userId,
            "schemaVersion" to SCHEMA_VERSION_V2,
            "state" to STATE_ACTIVE,
            "revision" to revision,
            "itemCount" to itemCount,
            "invoiceDateMs" to invoiceDateMs,
            "currencyCode" to currencyCode.wireValue,
            "hasReceiptPhoto" to hasReceiptPhoto,
            "createdAt" to createdAtValue,
            "updatedAt" to updatedAtValue,
        )

        if (currencyCode == InvoiceCurrencyCode.CUSTOM) {
            val cleanCustom = customCurrencyLabel?.trim().orEmpty()
            require(isValidCustomCurrencyString(cleanCustom)) { "Invalid customCurrencyLabel for CUSTOM currency" }
            payload["customCurrencyLabel"] = cleanCustom
        } else {
            require(customCurrencyLabel.isNullOrBlank()) {
                "customCurrencyLabel forbidden when currencyCode != CUSTOM"
            }
        }

        val cleanUri = receiptPhotoUri?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanUri != null) {
            require(hasReceiptPhoto) { "receiptPhotoUri forbidden when hasReceiptPhoto is false" }
            require(cleanUri.length <= MAX_RECEIPT_URI_LENGTH) { "receiptPhotoUri exceeds max length" }
            require(ReceiptAttachmentStore.isAllowedPersistedReceiptRefForUid(cleanUri, userId)) {
                "receiptPhotoUri must be an owned local-receipt reference or preserved legacy content:// URI"
            }
            payload["receiptPhotoUri"] = cleanUri
        }

        val cleanNotes = notes?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanNotes != null) {
            require(cleanNotes.length <= MAX_NOTES_LENGTH) { "notes exceeds max length" }
            payload["notes"] = cleanNotes
        }

        check(payload.keys.containsAll(V2_ACTIVE_REQUIRED_KEYS))
        check(V2_ACTIVE_ALLOWED_KEYS.containsAll(payload.keys))
        return payload
    }

    fun encodeV2DeletedTombstone(
        userId: String,
        revision: Int,
        createdAtValue: Timestamp,
        updatedAtValue: Any = FieldValue.serverTimestamp(),
        deletedAtValue: Any = FieldValue.serverTimestamp(),
    ): Map<String, Any> {
        require(isValidId(userId)) { "Invalid userId" }
        require(revision >= 2) { "DELETED tombstone revision must be >= 2" }
        require(updatedAtValue is Timestamp || updatedAtValue is FieldValue) { "Invalid updatedAtValue" }
        require(deletedAtValue is Timestamp || deletedAtValue is FieldValue) { "Invalid deletedAtValue" }

        val payload = linkedMapOf<String, Any>(
            "userId" to userId,
            "schemaVersion" to SCHEMA_VERSION_V2,
            "state" to STATE_DELETED,
            "revision" to revision,
            "itemCount" to 0,
            "createdAt" to createdAtValue,
            "updatedAt" to updatedAtValue,
            "deletedAt" to deletedAtValue,
        )
        check(payload.keys == V2_DELETED_EXACT_KEYS)
        return payload
    }

    fun encodeV2LineItem(
        userId: String,
        invoiceId: String,
        slot: Int,
        revision: Int,
        line: ValidatedV2LineInput,
        updatedAtValue: Any = FieldValue.serverTimestamp(),
    ): Map<String, Any> {
        require(isValidId(userId)) { "Invalid userId" }
        require(isValidId(invoiceId)) { "Invalid invoiceId" }
        require(slot in 0 until MAX_LINE_ITEMS) { "Slot out of bounds: $slot" }
        require(revision >= 1) { "Line revision must be >= 1" }
        require(updatedAtValue is Timestamp || updatedAtValue is FieldValue) { "Invalid updatedAtValue" }

        // Re-verify multiplication bound defensively
        checkedMultiplyMinor(line.quantity, line.unitPriceMinor)

        val payload = linkedMapOf<String, Any>(
            "userId" to userId,
            "invoiceId" to invoiceId,
            "slot" to slot,
            "revision" to revision,
            "name" to line.name,
            "category" to line.category.wireValue,
            "quantity" to line.quantity,
            "unitPriceMinor" to line.unitPriceMinor,
            "updatedAt" to updatedAtValue,
        )
        check(payload.keys == V2_LINE_ITEM_EXACT_KEYS)
        return payload
    }

    // ---- Fail-Closed Parent Decoding ----

    fun decodeParentDocument(
        docId: String,
        data: Map<String, Any?>,
        expectedUid: String,
    ): DecodedParent {
        if (!isValidId(docId)) {
            return DecodedParent.Invalid(docId, "invalid_invoice_id")
        }
        if (!isValidId(expectedUid)) {
            return DecodedParent.Invalid(docId, "invalid_expected_uid")
        }

        if (data.containsKey("schemaVersion")) {
            return decodeV2Parent(docId, data, expectedUid)
        }
        return decodeLegacyV1Parent(docId, data, expectedUid)
    }

    private fun decodeV2Parent(
        docId: String,
        data: Map<String, Any?>,
        expectedUid: String,
    ): DecodedParent {
        val version = extractExactInt(data["schemaVersion"])
            ?: return DecodedParent.Invalid(docId, "non_integer_schema_version")
        if (version != SCHEMA_VERSION_V2) {
            return DecodedParent.Invalid(docId, "unsupported_schema_version_$version")
        }

        val state = data["state"] as? String
            ?: return DecodedParent.Invalid(docId, "missing_or_invalid_state")

        val ownerUid = data["userId"] as? String
            ?: return DecodedParent.Invalid(docId, "missing_or_invalid_userId")
        if (ownerUid != expectedUid) {
            return DecodedParent.Invalid(docId, "owner_uid_mismatch")
        }

        return when (state) {
            STATE_DELETED -> decodeV2DeletedParent(docId, data, ownerUid)
            STATE_ACTIVE -> decodeV2ActiveParent(docId, data, ownerUid)
            else -> DecodedParent.Invalid(docId, "unknown_v2_state_$state")
        }
    }

    private fun decodeV2DeletedParent(
        docId: String,
        data: Map<String, Any?>,
        ownerUid: String,
    ): DecodedParent {
        if (data.keys != V2_DELETED_EXACT_KEYS) {
            return DecodedParent.Invalid(docId, "tombstone_key_set_mismatch")
        }
        val revision = extractExactInt(data["revision"])
            ?: return DecodedParent.Invalid(docId, "tombstone_non_integer_revision")
        if (revision < 2) {
            return DecodedParent.Invalid(docId, "tombstone_revision_below_2")
        }
        val itemCount = extractExactInt(data["itemCount"])
            ?: return DecodedParent.Invalid(docId, "tombstone_non_integer_itemCount")
        if (itemCount != 0) {
            return DecodedParent.Invalid(docId, "tombstone_nonzero_itemCount")
        }
        val createdAt = data["createdAt"] as? Timestamp
            ?: return DecodedParent.Invalid(docId, "tombstone_missing_createdAt")
        val updatedAt = data["updatedAt"] as? Timestamp
            ?: return DecodedParent.Invalid(docId, "tombstone_missing_updatedAt")
        val deletedAt = data["deletedAt"] as? Timestamp
            ?: return DecodedParent.Invalid(docId, "tombstone_missing_deletedAt")

        return DecodedParent.V2DeletedTombstone(
            invoiceId = docId,
            userId = ownerUid,
            revision = revision,
            createdAt = createdAt,
            updatedAt = updatedAt,
            deletedAt = deletedAt,
        )
    }

    private fun decodeV2ActiveParent(
        docId: String,
        data: Map<String, Any?>,
        ownerUid: String,
    ): DecodedParent {
        if (!data.keys.containsAll(V2_ACTIVE_REQUIRED_KEYS)) {
            return DecodedParent.Invalid(docId, "v2_active_missing_required_keys")
        }
        if (!V2_ACTIVE_ALLOWED_KEYS.containsAll(data.keys)) {
            return DecodedParent.Invalid(docId, "v2_active_unexpected_keys")
        }

        val revision = extractExactInt(data["revision"])
            ?: return DecodedParent.Invalid(docId, "v2_non_integer_revision")
        if (revision < 1) {
            return DecodedParent.Invalid(docId, "v2_revision_below_1")
        }

        val itemCount = extractExactInt(data["itemCount"])
            ?: return DecodedParent.Invalid(docId, "v2_non_integer_itemCount")
        if (itemCount !in 1..MAX_LINE_ITEMS) {
            return DecodedParent.Invalid(docId, "v2_itemCount_out_of_bounds")
        }

        val invoiceDateMs = extractExactLong(data["invoiceDateMs"])
            ?: return DecodedParent.Invalid(docId, "v2_non_integer_invoiceDateMs")
        if (invoiceDateMs !in 1L..MAX_INVOICE_DATE_MS) {
            return DecodedParent.Invalid(docId, "v2_invoiceDateMs_out_of_bounds")
        }

        val currencyWire = data["currencyCode"] as? String
            ?: return DecodedParent.Invalid(docId, "v2_missing_currencyCode")
        val currencyCode = InvoiceCurrencyCode.fromWireStrict(currencyWire)
            ?: return DecodedParent.Invalid(docId, "v2_invalid_currencyCode")

        val rawCustom = data["customCurrencyLabel"]
        val customCurrencyLabel: String? = if (currencyCode == InvoiceCurrencyCode.CUSTOM) {
            val str = rawCustom as? String
                ?: return DecodedParent.Invalid(docId, "v2_missing_customCurrencyLabel")
            if (!isValidCustomCurrencyString(str)) {
                return DecodedParent.Invalid(docId, "v2_invalid_customCurrencyLabel")
            }
            str.trim()
        } else {
            if (rawCustom != null) {
                return DecodedParent.Invalid(docId, "v2_forbidden_customCurrencyLabel")
            }
            null
        }

        val hasReceiptPhoto = data["hasReceiptPhoto"] as? Boolean
            ?: return DecodedParent.Invalid(docId, "v2_invalid_hasReceiptPhoto")

        val rawUri = data["receiptPhotoUri"]
        val receiptPhotoUri: String? = if (rawUri == null) {
            null
        } else {
            if (!hasReceiptPhoto) {
                return DecodedParent.Invalid(docId, "v2_receiptPhotoUri_without_flag")
            }
            val uriStr = rawUri as? String
                ?: return DecodedParent.Invalid(docId, "v2_non_string_receiptPhotoUri")
            if (uriStr.length > MAX_RECEIPT_URI_LENGTH) {
                return DecodedParent.Invalid(docId, "v2_receiptPhotoUri_too_long")
            }
            uriStr
        }

        val rawNotes = data["notes"]
        val notes: String? = if (rawNotes == null) {
            null
        } else {
            val notesStr = rawNotes as? String
                ?: return DecodedParent.Invalid(docId, "v2_non_string_notes")
            if (notesStr.length > MAX_NOTES_LENGTH) {
                return DecodedParent.Invalid(docId, "v2_notes_too_long")
            }
            notesStr
        }

        val createdAt = data["createdAt"] as? Timestamp
            ?: return DecodedParent.Invalid(docId, "v2_missing_createdAt")
        val updatedAt = data["updatedAt"] as? Timestamp
            ?: return DecodedParent.Invalid(docId, "v2_missing_updatedAt")

        return DecodedParent.V2Active(
            invoiceId = docId,
            userId = ownerUid,
            revision = revision,
            itemCount = itemCount,
            invoiceDateMs = invoiceDateMs,
            currencyCode = currencyCode,
            customCurrencyLabel = customCurrencyLabel,
            hasReceiptPhoto = hasReceiptPhoto,
            receiptPhotoUri = receiptPhotoUri,
            notes = notes,
            createdAt = createdAt,
            updatedAt = updatedAt,
        )
    }

    private fun decodeLegacyV1Parent(
        docId: String,
        data: Map<String, Any?>,
        expectedUid: String,
    ): DecodedParent {
        if (data.keys.any { it in V2_ONLY_PARENT_KEYS }) {
            return DecodedParent.Invalid(docId, "contradictory_legacy_v2_fields")
        }
        if (!LEGACY_V1_ALLOWED_KEYS.containsAll(data.keys)) {
            return DecodedParent.Invalid(docId, "legacy_unexpected_keys")
        }

        val ownerUid = data["userId"] as? String
            ?: return DecodedParent.Invalid(docId, "legacy_missing_userId")
        if (ownerUid != expectedUid) {
            return DecodedParent.Invalid(docId, "legacy_owner_mismatch")
        }

        val title = data["title"] as? String
            ?: return DecodedParent.Invalid(docId, "legacy_missing_title")
        if (title.trim().isEmpty() || title.length > MAX_TITLE_LENGTH) {
            return DecodedParent.Invalid(docId, "legacy_invalid_title")
        }

        val amount = extractFiniteDouble(data["amount"])
            ?: return DecodedParent.Invalid(docId, "legacy_invalid_amount")
        if (amount <= 0.0 || amount > 100_000_000.0) {
            return DecodedParent.Invalid(docId, "legacy_amount_out_of_bounds")
        }
        val amountMinor = InvoiceDraftLogic.doubleToMinorUnits(amount)
            ?.takeIf { it in 1L..MAX_AMOUNT_MINOR }
            ?: return DecodedParent.Invalid(docId, "legacy_amount_minor_invalid")

        val rawCats = data["categories"] as? List<*>
            ?: return DecodedParent.Invalid(docId, "legacy_missing_categories")
        if (rawCats.isEmpty() || rawCats.size > MAX_CATEGORIES) {
            return DecodedParent.Invalid(docId, "legacy_categories_size_invalid")
        }
        val parsedCats = mutableListOf<String>()
        for (c in rawCats) {
            val catStr = c as? String ?: return DecodedParent.Invalid(docId, "legacy_non_string_category")
            val strictCat = InvoiceCategory.fromWireStrict(catStr)
                ?: return DecodedParent.Invalid(docId, "legacy_unknown_category")
            parsedCats.add(strictCat.wireValue)
        }

        val hasReceiptPhoto = data["hasReceiptPhoto"] as? Boolean
            ?: return DecodedParent.Invalid(docId, "legacy_invalid_hasReceiptPhoto")

        val invoiceDateMs = extractExactLong(data["invoiceDateMs"])
            ?: return DecodedParent.Invalid(docId, "legacy_invalid_invoiceDateMs")
        if (invoiceDateMs !in 1L..MAX_INVOICE_DATE_MS) {
            return DecodedParent.Invalid(docId, "legacy_invoiceDateMs_out_of_bounds")
        }

        val rawCurrency = data["currencyCode"]
        val currencyCode: InvoiceCurrencyCode = if (rawCurrency == null) {
            InvoiceCurrencyCode.TRY
        } else {
            val wire = rawCurrency as? String
                ?: return DecodedParent.Invalid(docId, "legacy_non_string_currencyCode")
            InvoiceCurrencyCode.fromWireStrict(wire)
                ?: return DecodedParent.Invalid(docId, "legacy_unknown_currencyCode")
        }

        val rawCustom = data["customCurrencyLabel"]
        val customCurrencyLabel: String? = if (currencyCode == InvoiceCurrencyCode.CUSTOM) {
            val str = rawCustom as? String
                ?: return DecodedParent.Invalid(docId, "legacy_missing_customCurrencyLabel")
            if (!isValidCustomCurrencyString(str)) {
                return DecodedParent.Invalid(docId, "legacy_invalid_customCurrencyLabel")
            }
            str.trim()
        } else {
            if (rawCustom != null) {
                return DecodedParent.Invalid(docId, "legacy_forbidden_customCurrencyLabel")
            }
            null
        }

        val rawNotes = data["notes"]
        val notes: String? = if (rawNotes == null) null else {
            val str = rawNotes as? String ?: return DecodedParent.Invalid(docId, "legacy_non_string_notes")
            if (str.length > MAX_NOTES_LENGTH) return DecodedParent.Invalid(docId, "legacy_notes_too_long")
            str
        }

        val rawUri = data["receiptPhotoUri"]
        val receiptPhotoUri: String? = if (rawUri == null) null else {
            val str = rawUri as? String ?: return DecodedParent.Invalid(docId, "legacy_non_string_receiptPhotoUri")
            if (str.length > MAX_RECEIPT_URI_LENGTH) return DecodedParent.Invalid(docId, "legacy_receiptPhotoUri_too_long")
            str
        }

        val createdAt = data["createdAt"] as? Timestamp
            ?: return DecodedParent.Invalid(docId, "legacy_missing_createdAt")
        val updatedAt = data["updatedAt"] as? Timestamp
            ?: return DecodedParent.Invalid(docId, "legacy_missing_updatedAt")

        val lineItems = mutableListOf<InvoiceLineItem>()
        val rawLineItems = data["lineItems"]
        if (rawLineItems != null) {
            val list = rawLineItems as? List<*>
                ?: return DecodedParent.Invalid(docId, "legacy_lineItems_not_list")
            if (list.size > MAX_LINE_ITEMS) {
                return DecodedParent.Invalid(docId, "legacy_lineItems_exceeds_30")
            }
            for ((idx, entry) in list.withIndex()) {
                val map = entry as? Map<*, *>
                    ?: return DecodedParent.Invalid(docId, "legacy_lineItem_${idx}_not_map")
                val keys = map.keys.mapNotNull { it as? String }.toSet()
                if (keys.size != map.size || !LEGACY_LINE_ITEM_ALLOWED_KEYS.containsAll(keys)) {
                    return DecodedParent.Invalid(docId, "legacy_lineItem_${idx}_unexpected_keys")
                }
                val itemName = map["name"] as? String
                    ?: return DecodedParent.Invalid(docId, "legacy_lineItem_${idx}_missing_name")
                if (itemName.trim().isEmpty() || itemName.length > MAX_ITEM_NAME_LENGTH) {
                    return DecodedParent.Invalid(docId, "legacy_lineItem_${idx}_invalid_name")
                }
                val itemPrice = extractFiniteDouble(map["price"])
                    ?: return DecodedParent.Invalid(docId, "legacy_lineItem_${idx}_invalid_price")
                if (itemPrice <= 0.0 || itemPrice > 100_000_000.0) {
                    return DecodedParent.Invalid(docId, "legacy_lineItem_${idx}_price_out_of_bounds")
                }
                val itemCatStr = map["category"] as? String
                    ?: return DecodedParent.Invalid(docId, "legacy_lineItem_${idx}_missing_category")
                val itemCat = InvoiceCategory.fromWireStrict(itemCatStr)
                    ?: return DecodedParent.Invalid(docId, "legacy_lineItem_${idx}_unknown_category")
                val qty: Int = if (map.containsKey("quantity")) {
                    val q = extractExactInt(map["quantity"])
                        ?: return DecodedParent.Invalid(docId, "legacy_lineItem_${idx}_invalid_quantity")
                    if (q !in 1..MAX_QUANTITY) {
                        return DecodedParent.Invalid(docId, "legacy_lineItem_${idx}_quantity_out_of_bounds")
                    }
                    q
                } else {
                    1
                }
                val unitPrice: Double? = if (map.containsKey("unitPrice") && map["unitPrice"] != null) {
                    val u = extractFiniteDouble(map["unitPrice"])
                        ?: return DecodedParent.Invalid(docId, "legacy_lineItem_${idx}_invalid_unitPrice")
                    if (u <= 0.0 || u > 100_000_000.0) {
                        return DecodedParent.Invalid(docId, "legacy_lineItem_${idx}_unitPrice_out_of_bounds")
                    }
                    u
                } else {
                    null
                }
                lineItems.add(
                    InvoiceLineItem(
                        name = itemName,
                        price = itemPrice,
                        category = itemCat.wireValue,
                        quantity = qty,
                        unitPrice = unitPrice,
                    )
                )
            }
        }

        val fingerprint = computeLegacyFingerprint(docId, data)
        val invoice = Invoice(
            id = docId,
            userId = ownerUid,
            title = title,
            amount = amount,
            categories = parsedCats.distinct(),
            hasReceiptPhoto = hasReceiptPhoto,
            invoiceDateMs = invoiceDateMs,
            notes = notes,
            receiptPhotoUri = receiptPhotoUri,
            lineItems = lineItems,
            currencyCode = currencyCode.wireValue,
            customCurrencyLabel = customCurrencyLabel,
            createdAt = createdAt,
            updatedAt = updatedAt,
            amountMinor = amountMinor,
            storageFormat = InvoiceStorageFormat.LEGACY_V1,
            schemaVersion = null,
            revision = null,
            itemCount = null,
            legacyFingerprint = fingerprint,
        )
        return DecodedParent.LegacyV1(invoice)
    }

    // ---- Fail-Closed V2 Child Decoding & Full Invoice Assembly ----

    fun decodeV2LineItem(
        docId: String,
        data: Map<String, Any?>,
        expectedUid: String,
        expectedInvoiceId: String,
    ): DecodedLineItem {
        if (!isValidSlotId(docId)) {
            return DecodedLineItem.Invalid(docId, "invalid_slot_doc_id")
        }
        if (data.keys != V2_LINE_ITEM_EXACT_KEYS) {
            return DecodedLineItem.Invalid(docId, "line_item_key_set_mismatch")
        }
        val ownerUid = data["userId"] as? String
            ?: return DecodedLineItem.Invalid(docId, "line_missing_userId")
        if (ownerUid != expectedUid) {
            return DecodedLineItem.Invalid(docId, "line_owner_mismatch")
        }
        val invoiceId = data["invoiceId"] as? String
            ?: return DecodedLineItem.Invalid(docId, "line_missing_invoiceId")
        if (invoiceId != expectedInvoiceId) {
            return DecodedLineItem.Invalid(docId, "line_invoiceId_mismatch")
        }
        val slot = extractExactInt(data["slot"])
            ?: return DecodedLineItem.Invalid(docId, "line_non_integer_slot")
        if (slot !in 0 until MAX_LINE_ITEMS || docId != slot.toString()) {
            return DecodedLineItem.Invalid(docId, "line_slot_id_mismatch")
        }
        val revision = extractExactInt(data["revision"])
            ?: return DecodedLineItem.Invalid(docId, "line_non_integer_revision")
        if (revision < 1) {
            return DecodedLineItem.Invalid(docId, "line_revision_below_1")
        }
        val name = data["name"] as? String
            ?: return DecodedLineItem.Invalid(docId, "line_missing_name")
        if (name.isEmpty() || name.length > MAX_ITEM_NAME_LENGTH || name.trim().isEmpty()) {
            return DecodedLineItem.Invalid(docId, "line_invalid_name")
        }
        val catWire = data["category"] as? String
            ?: return DecodedLineItem.Invalid(docId, "line_missing_category")
        val category = InvoiceCategory.fromWireStrict(catWire)
            ?: return DecodedLineItem.Invalid(docId, "line_invalid_category")
        val quantity = extractExactInt(data["quantity"])
            ?: return DecodedLineItem.Invalid(docId, "line_non_integer_quantity")
        if (quantity !in 1..MAX_QUANTITY) {
            return DecodedLineItem.Invalid(docId, "line_quantity_out_of_bounds")
        }
        val unitPriceMinor = extractExactLong(data["unitPriceMinor"])
            ?: return DecodedLineItem.Invalid(docId, "line_non_integer_unitPriceMinor")
        if (unitPriceMinor !in 1L..MAX_AMOUNT_MINOR) {
            return DecodedLineItem.Invalid(docId, "line_unitPriceMinor_out_of_bounds")
        }
        val lineTotalMinor = try {
            checkedMultiplyMinor(quantity, unitPriceMinor)
        } catch (_: InvoiceArithmeticOverflowException) {
            return DecodedLineItem.Invalid(docId, "line_total_overflow")
        }
        val updatedAt = data["updatedAt"] as? Timestamp
            ?: return DecodedLineItem.Invalid(docId, "line_missing_updatedAt")

        return DecodedLineItem.Valid(
            slot = slot,
            revision = revision,
            name = name.trim(),
            category = category,
            quantity = quantity,
            unitPriceMinor = unitPriceMinor,
            lineTotalMinor = lineTotalMinor,
            updatedAt = updatedAt,
        )
    }

    fun assembleV2Invoice(
        parent: DecodedParent.V2Active,
        rawRows: List<RawDocument>,
        expectedUid: String,
    ): AssembleV2Result {
        if (parent.userId != expectedUid) {
            return AssembleV2Result.Corrupt(parent.invoiceId, "parent_owner_mismatch")
        }

        val decodedRows = ArrayList<DecodedLineItem.Valid>(rawRows.size)
        var sawRevisionMismatch = false

        for (raw in rawRows) {
            when (val decoded = decodeV2LineItem(raw.id, raw.data, expectedUid, parent.invoiceId)) {
                is DecodedLineItem.Invalid -> {
                    return AssembleV2Result.Corrupt(parent.invoiceId, "slot_${raw.id}:${decoded.reason}")
                }
                is DecodedLineItem.Valid -> {
                    if (decoded.revision != parent.revision) {
                        sawRevisionMismatch = true
                    }
                    decodedRows.add(decoded)
                }
            }
        }

        if (sawRevisionMismatch) {
            return AssembleV2Result.RevisionMismatch(
                parent.invoiceId,
                "row_revision_mismatch_for_parent_rev_${parent.revision}",
            )
        }

        if (decodedRows.size != parent.itemCount) {
            return AssembleV2Result.RevisionMismatch(
                parent.invoiceId,
                "row_count_mismatch(expected=${parent.itemCount},actual=${decodedRows.size})",
            )
        }

        val bySlot = HashMap<Int, DecodedLineItem.Valid>(decodedRows.size)
        for (row in decodedRows) {
            if (row.slot !in 0 until parent.itemCount) {
                return AssembleV2Result.Corrupt(parent.invoiceId, "slot_out_of_itemCount_range_${row.slot}")
            }
            if (bySlot.put(row.slot, row) != null) {
                return AssembleV2Result.Corrupt(parent.invoiceId, "duplicate_slot_${row.slot}")
            }
        }

        val orderedRows = ArrayList<InvoiceLineItem>(parent.itemCount)
        val orderedCategories = linkedSetOf<String>()
        var totalMinor = 0L

        for (slot in 0 until parent.itemCount) {
            val row = bySlot[slot]
                ?: return AssembleV2Result.Corrupt(parent.invoiceId, "missing_contiguous_slot_$slot")
            totalMinor = try {
                checkedAddBoundedInvoiceMinor(totalMinor, row.lineTotalMinor)
            } catch (_: InvoiceArithmeticOverflowException) {
                return AssembleV2Result.Corrupt(parent.invoiceId, "aggregate_total_exceeds_max")
            }
            orderedCategories.add(row.category.wireValue)
            orderedRows.add(
                InvoiceLineItem(
                    name = row.name,
                    price = InvoiceDraftLogic.minorUnitsToDouble(row.lineTotalMinor),
                    category = row.category.wireValue,
                    quantity = row.quantity,
                    unitPrice = InvoiceDraftLogic.minorUnitsToDouble(row.unitPriceMinor),
                    slot = row.slot,
                    unitPriceMinor = row.unitPriceMinor,
                    lineTotalMinor = row.lineTotalMinor,
                )
            )
        }

        val derivedTitle = InvoiceDraftLogic.deriveInvoiceTitle(orderedRows.map { it.name })
        if (derivedTitle.isEmpty()) {
            return AssembleV2Result.Corrupt(parent.invoiceId, "derived_title_empty")
        }

        val invoice = Invoice(
            id = parent.invoiceId,
            userId = parent.userId,
            title = derivedTitle,
            amount = InvoiceDraftLogic.minorUnitsToDouble(totalMinor),
            categories = orderedCategories.toList(),
            hasReceiptPhoto = parent.hasReceiptPhoto,
            invoiceDateMs = parent.invoiceDateMs,
            notes = parent.notes,
            receiptPhotoUri = parent.receiptPhotoUri,
            lineItems = orderedRows,
            currencyCode = parent.currencyCode.wireValue,
            customCurrencyLabel = parent.customCurrencyLabel,
            createdAt = parent.createdAt,
            updatedAt = parent.updatedAt,
            amountMinor = totalMinor,
            storageFormat = InvoiceStorageFormat.V2_SUBCOLLECTION,
            schemaVersion = SCHEMA_VERSION_V2,
            revision = parent.revision,
            itemCount = parent.itemCount,
            legacyFingerprint = null,
        )
        return AssembleV2Result.Success(invoice)
    }

    // ---- Deterministic Legacy V1 Fingerprint (for Compare-and-Set on Explicit Edit) ----

    fun computeLegacyFingerprint(docId: String, data: Map<String, Any?>): String {
        val sb = StringBuilder()
        sb.append("id=").append(docId).append(';')
        appendCanonical(sb, data)
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(sb.toString().toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun appendCanonical(sb: StringBuilder, value: Any?) {
        when (value) {
            null -> sb.append("null")
            is Timestamp -> sb.append("ts(").append(value.seconds).append('.').append(value.nanoseconds).append(')')
            is Boolean -> sb.append("b(").append(value).append(')')
            is Long, is Int, is Short, is Byte -> sb.append("i(").append(value).append(')')
            is Double -> sb.append("d(").append(java.lang.Double.doubleToLongBits(value)).append(')')
            is Float -> sb.append("d(").append(java.lang.Double.doubleToLongBits(value.toDouble())).append(')')
            is String -> sb.append("s(").append(value.length).append(':').append(value).append(')')
            is List<*> -> {
                sb.append('[')
                value.forEachIndexed { i, item ->
                    if (i > 0) sb.append(',')
                    appendCanonical(sb, item)
                }
                sb.append(']')
            }
            is Map<*, *> -> {
                sb.append('{')
                val sortedEntries = value.entries
                    .map { (k, v) -> k.toString() to v }
                    .sortedBy { it.first }
                sortedEntries.forEachIndexed { i, (k, v) ->
                    if (i > 0) sb.append(',')
                    sb.append(k).append('=')
                    appendCanonical(sb, v)
                }
                sb.append('}')
            }
            else -> sb.append("o(").append(value.toString()).append(')')
        }
    }
}
