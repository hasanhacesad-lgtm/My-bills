package com.example.data.local

import com.example.data.CyclePeriod
import com.example.data.DraftLineItem
import com.example.data.IncomeDeleteTarget
import com.example.data.InvoiceCategory
import com.example.data.InvoiceCurrencyCode
import com.example.data.InvoiceDraftLogic
import com.example.data.InvoiceEditBase
import com.example.data.InvoiceLineItem
import com.example.data.InvoiceStorageFormat
import com.example.data.NormalizedIncomeCreateIntent
import com.example.data.NormalizedInvoiceCreateIntent
import com.example.data.NormalizedLineIntent
import com.google.firebase.Timestamp

/**
 * Pure Kotlin deterministic JSON encoder/decoder for local Room payloads, outbox intents,
 * durable drafts, and frozen guest-transfer snapshots.
 *
 * Uses zero `org.json` / Android framework classes so every codec path runs identically
 * under Android runtime, Robolectric, and pure JVM unit tests.
 */
object LocalOperationCodec {

    data class InvoiceOperationPayload(
        val invoiceId: String,
        val title: String,
        val amountMinor: Long,
        val categories: List<String>,
        val currencyCode: InvoiceCurrencyCode,
        val customCurrencyLabel: String?,
        val invoiceDateMs: Long,
        val notes: String?,
        val hasReceiptPhoto: Boolean,
        val receiptRef: String?,
        val storageFormat: InvoiceStorageFormat,
        val baseRevision: Int?,
        val baseItemCount: Int?,
        val originalCreatedAtSeconds: Long?,
        val originalCreatedAtNanos: Int?,
        val legacyFingerprint: String?,
        val lineItems: List<NormalizedLineIntent>,
    ) {
        fun toNormalizedCreateIntent(): NormalizedInvoiceCreateIntent = NormalizedInvoiceCreateIntent(
            invoiceDateMs = invoiceDateMs,
            currencyCode = currencyCode,
            customCurrencyLabel = customCurrencyLabel,
            hasReceiptPhoto = hasReceiptPhoto,
            receiptPhotoUri = receiptRef,
            notes = notes,
            amountMinor = amountMinor,
            lineItems = lineItems.sortedBy { it.slot },
        )

        fun toInvoiceLineItems(): List<InvoiceLineItem> = lineItems.sortedBy { it.slot }.map { item ->
            InvoiceLineItem(
                name = item.name,
                price = InvoiceDraftLogic.minorUnitsToDouble(item.lineTotalMinor),
                category = item.category.wireValue,
                quantity = item.quantity,
                unitPrice = InvoiceDraftLogic.minorUnitsToDouble(item.unitPriceMinor),
                slot = item.slot,
                unitPriceMinor = item.unitPriceMinor,
                lineTotalMinor = item.lineTotalMinor,
            )
        }

        fun toEditBase(): InvoiceEditBase = InvoiceEditBase(
            invoiceId = invoiceId,
            storageFormat = storageFormat,
            baseRevision = baseRevision,
            baseItemCount = baseItemCount,
            originalCreatedAt = if (originalCreatedAtSeconds != null && originalCreatedAtNanos != null) {
                Timestamp(originalCreatedAtSeconds, originalCreatedAtNanos)
            } else {
                null
            },
            originalInvoiceDateMs = invoiceDateMs,
            legacyFingerprint = legacyFingerprint,
        )
    }

    data class IncomeOperationPayload(
        val incomeId: String,
        val amountMinor: Long,
        val periodType: CyclePeriod,
        val cycleLabel: String,
        val cycleStartLabel: String,
        val source: String?,
        val recordedAtMs: Long,
        val updatesSelectedPeriod: Boolean,
    ) {
        fun toNormalizedCreateIntent(): NormalizedIncomeCreateIntent = NormalizedIncomeCreateIntent(
            amountMinor = amountMinor,
            periodType = periodType,
            cycleLabel = cycleLabel,
            cycleStartLabel = cycleStartLabel,
            source = source,
            recordedAtMs = recordedAtMs,
        )
    }

    data class PeriodOperationPayload(
        val period: CyclePeriod,
        val clientSeq: Long,
    )

    data class DurableInvoiceDraftPayload(
        val rows: List<DraftLineItem>,
        val nextRowId: Long,
        val currencyCode: InvoiceCurrencyCode,
        val customCurrencyLabel: String,
        val analysisExpanded: Boolean,
        val notes: String,
        val hasReceiptPhoto: Boolean,
        val receiptPhotoUri: String?,
        val invoiceDateMs: Long,
        val legacyReconciliationRequired: Boolean,
        val legacyReasonMessage: String?,
        val legacyReconciliationAcknowledged: Boolean,
    )

    data class DurableIncomeDraftPayload(
        val amountText: String,
        val period: CyclePeriod,
        val periodTouchedByUser: Boolean,
        val intendedRecordedAtMs: Long?,
    )

    // ---- String List (Categories) ----

    fun encodeStringList(values: List<String>): String =
        encodeJsonValue(values)

    fun decodeStringList(json: String): List<String> {
        val parsed = parseJson(json) as? List<*> ?: return emptyList()
        return parsed.mapNotNull { it as? String }
    }

    // ---- Invoice Operation Payload ----

    fun encodeInvoicePayload(payload: InvoiceOperationPayload): String {
        val map = linkedMapOf<String, Any?>(
            "invoiceId" to payload.invoiceId,
            "title" to payload.title,
            "amountMinor" to payload.amountMinor,
            "categories" to payload.categories,
            "currencyCode" to payload.currencyCode.wireValue,
            "customCurrencyLabel" to payload.customCurrencyLabel,
            "invoiceDateMs" to payload.invoiceDateMs,
            "notes" to payload.notes,
            "hasReceiptPhoto" to payload.hasReceiptPhoto,
            "receiptRef" to payload.receiptRef,
            "storageFormat" to payload.storageFormat.name,
            "baseRevision" to payload.baseRevision,
            "baseItemCount" to payload.baseItemCount,
            "originalCreatedAtSeconds" to payload.originalCreatedAtSeconds,
            "originalCreatedAtNanos" to payload.originalCreatedAtNanos,
            "legacyFingerprint" to payload.legacyFingerprint,
            "lineItems" to payload.lineItems.sortedBy { it.slot }.map { line ->
                linkedMapOf<String, Any?>(
                    "slot" to line.slot,
                    "name" to line.name,
                    "category" to line.category.wireValue,
                    "quantity" to line.quantity,
                    "unitPriceMinor" to line.unitPriceMinor,
                    "lineTotalMinor" to line.lineTotalMinor,
                )
            },
        )
        return encodeJsonValue(map)
    }

    fun decodeInvoicePayload(json: String): InvoiceOperationPayload {
        val obj = parseJson(json) as? Map<*, *>
            ?: throw IllegalArgumentException("Invalid invoice payload JSON")
        val rawLines = obj["lineItems"] as? List<*> ?: emptyList<Any?>()
        val lines = rawLines.map { entry ->
            val m = entry as? Map<*, *> ?: throw IllegalArgumentException("Invalid line item entry")
            NormalizedLineIntent(
                slot = requireLong(m["slot"]).toInt(),
                name = requireString(m["name"]),
                category = InvoiceCategory.fromWireStrict(requireString(m["category"]))
                    ?: throw IllegalArgumentException("Invalid line category"),
                quantity = requireLong(m["quantity"]).toInt(),
                unitPriceMinor = requireLong(m["unitPriceMinor"]),
                lineTotalMinor = requireLong(m["lineTotalMinor"]),
            )
        }.sortedBy { it.slot }

        val rawCats = obj["categories"] as? List<*> ?: emptyList<Any?>()
        val storageFormatStr = optionalString(obj["storageFormat"]) ?: InvoiceStorageFormat.V2_SUBCOLLECTION.name
        val storageFormat = runCatching { InvoiceStorageFormat.valueOf(storageFormatStr) }
            .getOrDefault(InvoiceStorageFormat.V2_SUBCOLLECTION)

        return InvoiceOperationPayload(
            invoiceId = requireString(obj["invoiceId"]),
            title = requireString(obj["title"]),
            amountMinor = requireLong(obj["amountMinor"]),
            categories = rawCats.mapNotNull { it as? String },
            currencyCode = InvoiceCurrencyCode.fromWireStrict(requireString(obj["currencyCode"]))
                ?: InvoiceCurrencyCode.TRY,
            customCurrencyLabel = optionalString(obj["customCurrencyLabel"]),
            invoiceDateMs = requireLong(obj["invoiceDateMs"]),
            notes = optionalString(obj["notes"]),
            hasReceiptPhoto = requireBoolean(obj["hasReceiptPhoto"]),
            receiptRef = optionalString(obj["receiptRef"]),
            storageFormat = storageFormat,
            baseRevision = optionalLong(obj["baseRevision"])?.toInt(),
            baseItemCount = optionalLong(obj["baseItemCount"])?.toInt(),
            originalCreatedAtSeconds = optionalLong(obj["originalCreatedAtSeconds"]),
            originalCreatedAtNanos = optionalLong(obj["originalCreatedAtNanos"])?.toInt(),
            legacyFingerprint = optionalString(obj["legacyFingerprint"]),
            lineItems = lines,
        )
    }

    // ---- Income Operation Payload ----

    fun encodeIncomePayload(payload: IncomeOperationPayload): String {
        val map = linkedMapOf<String, Any?>(
            "incomeId" to payload.incomeId,
            "amountMinor" to payload.amountMinor,
            "periodType" to payload.periodType.wireValue,
            "cycleLabel" to payload.cycleLabel,
            "cycleStartLabel" to payload.cycleStartLabel,
            "source" to payload.source,
            "recordedAtMs" to payload.recordedAtMs,
            "updatesSelectedPeriod" to payload.updatesSelectedPeriod,
        )
        return encodeJsonValue(map)
    }

    fun decodeIncomePayload(json: String): IncomeOperationPayload {
        val obj = parseJson(json) as? Map<*, *>
            ?: throw IllegalArgumentException("Invalid income payload JSON")
        return IncomeOperationPayload(
            incomeId = requireString(obj["incomeId"]),
            amountMinor = requireLong(obj["amountMinor"]),
            periodType = CyclePeriod.fromWireStrict(requireString(obj["periodType"]))
                ?: throw IllegalArgumentException("Invalid income periodType"),
            cycleLabel = requireString(obj["cycleLabel"]),
            cycleStartLabel = optionalString(obj["cycleStartLabel"]).orEmpty(),
            source = optionalString(obj["source"]),
            recordedAtMs = requireLong(obj["recordedAtMs"]),
            updatesSelectedPeriod = optionalBoolean(obj["updatesSelectedPeriod"]) ?: true,
        )
    }

    // ---- Income Delete Target ----

    fun encodeIncomeDeleteTarget(target: IncomeDeleteTarget): String {
        val map = linkedMapOf<String, Any?>(
            "incomeId" to target.incomeId,
            "amountMinor" to target.amountMinor,
            "periodType" to target.periodType.wireValue,
            "recordedAtMs" to target.recordedAtMs,
            "cycleLabel" to target.cycleLabel,
        )
        return encodeJsonValue(map)
    }

    fun decodeIncomeDeleteTarget(json: String): IncomeDeleteTarget {
        val obj = parseJson(json) as? Map<*, *>
            ?: throw IllegalArgumentException("Invalid income delete target JSON")
        return IncomeDeleteTarget(
            incomeId = requireString(obj["incomeId"]),
            amountMinor = requireLong(obj["amountMinor"]),
            periodType = CyclePeriod.fromWireStrict(requireString(obj["periodType"]))
                ?: throw IllegalArgumentException("Invalid periodType"),
            recordedAtMs = requireLong(obj["recordedAtMs"]),
            cycleLabel = requireString(obj["cycleLabel"]),
        )
    }

    // ---- Period Preference Payload ----

    fun encodePeriodPayload(payload: PeriodOperationPayload): String {
        val map = linkedMapOf<String, Any?>(
            "period" to payload.period.wireValue,
            "clientSeq" to payload.clientSeq,
        )
        return encodeJsonValue(map)
    }

    fun decodePeriodPayload(json: String): PeriodOperationPayload {
        val obj = parseJson(json) as? Map<*, *>
            ?: throw IllegalArgumentException("Invalid period payload JSON")
        return PeriodOperationPayload(
            period = CyclePeriod.fromWireStrict(requireString(obj["period"]))
                ?: CyclePeriod.MONTHLY,
            clientSeq = optionalLong(obj["clientSeq"]) ?: 0L,
        )
    }

    // ---- Durable Draft Payloads ----

    fun encodeInvoiceDraft(draft: DurableInvoiceDraftPayload): String {
        val map = linkedMapOf<String, Any?>(
            "rows" to draft.rows.map { row ->
                linkedMapOf<String, Any?>(
                    "id" to row.id,
                    "name" to row.name,
                    "quantityText" to row.quantityText,
                    "unitPriceText" to row.unitPriceText,
                    "category" to row.category?.wireValue,
                )
            },
            "nextRowId" to draft.nextRowId,
            "currencyCode" to draft.currencyCode.wireValue,
            "customCurrencyLabel" to draft.customCurrencyLabel,
            "analysisExpanded" to draft.analysisExpanded,
            "notes" to draft.notes,
            "hasReceiptPhoto" to draft.hasReceiptPhoto,
            "receiptPhotoUri" to draft.receiptPhotoUri,
            "invoiceDateMs" to draft.invoiceDateMs,
            "legacyReconciliationRequired" to draft.legacyReconciliationRequired,
            "legacyReasonMessage" to draft.legacyReasonMessage,
            "legacyReconciliationAcknowledged" to draft.legacyReconciliationAcknowledged,
        )
        return encodeJsonValue(map)
    }

    fun decodeInvoiceDraft(json: String): DurableInvoiceDraftPayload? {
        return runCatching {
            val obj = parseJson(json) as? Map<*, *> ?: return null
            val rawRows = obj["rows"] as? List<*> ?: return null
            val rows = rawRows.map { entry ->
                val m = entry as? Map<*, *> ?: return null
                DraftLineItem(
                    id = requireLong(m["id"]),
                    name = optionalString(m["name"]).orEmpty(),
                    quantityText = optionalString(m["quantityText"]) ?: "1",
                    unitPriceText = optionalString(m["unitPriceText"]).orEmpty(),
                    category = optionalString(m["category"])?.let { InvoiceCategory.fromWireStrict(it) },
                )
            }
            DurableInvoiceDraftPayload(
                rows = rows.ifEmpty { listOf(DraftLineItem(id = 1L)) },
                nextRowId = optionalLong(obj["nextRowId"]) ?: (rows.maxOfOrNull { it.id }?.plus(1L) ?: 2L),
                currencyCode = InvoiceCurrencyCode.fromWire(optionalString(obj["currencyCode"])),
                customCurrencyLabel = optionalString(obj["customCurrencyLabel"]).orEmpty(),
                analysisExpanded = optionalBoolean(obj["analysisExpanded"]) ?: false,
                notes = optionalString(obj["notes"]).orEmpty(),
                hasReceiptPhoto = optionalBoolean(obj["hasReceiptPhoto"]) ?: false,
                receiptPhotoUri = optionalString(obj["receiptPhotoUri"]),
                invoiceDateMs = optionalLong(obj["invoiceDateMs"]) ?: 0L,
                legacyReconciliationRequired = optionalBoolean(obj["legacyReconciliationRequired"]) ?: false,
                legacyReasonMessage = optionalString(obj["legacyReasonMessage"]),
                legacyReconciliationAcknowledged = optionalBoolean(obj["legacyReconciliationAcknowledged"]) ?: true,
            )
        }.getOrNull()
    }

    fun encodeIncomeDraft(draft: DurableIncomeDraftPayload): String {
        val map = linkedMapOf<String, Any?>(
            "amountText" to draft.amountText,
            "period" to draft.period.wireValue,
            "periodTouchedByUser" to draft.periodTouchedByUser,
            "intendedRecordedAtMs" to draft.intendedRecordedAtMs,
        )
        return encodeJsonValue(map)
    }

    fun decodeIncomeDraft(json: String): DurableIncomeDraftPayload? {
        return runCatching {
            val obj = parseJson(json) as? Map<*, *> ?: return null
            DurableIncomeDraftPayload(
                amountText = optionalString(obj["amountText"]).orEmpty(),
                period = CyclePeriod.fromWire(optionalString(obj["period"])),
                periodTouchedByUser = optionalBoolean(obj["periodTouchedByUser"]) ?: false,
                intendedRecordedAtMs = optionalLong(obj["intendedRecordedAtMs"]),
            )
        }.getOrNull()
    }

    // ---- Pure Kotlin JSON Serializer ----

    internal fun encodeJsonValue(value: Any?): String {
        val sb = StringBuilder()
        writeJsonValue(sb, value)
        return sb.toString()
    }

    private fun writeJsonValue(sb: StringBuilder, value: Any?) {
        when (value) {
            null -> sb.append("null")
            is Boolean -> sb.append(if (value) "true" else "false")
            is Long -> sb.append(value)
            is Int -> sb.append(value)
            is Double -> sb.append(value)
            is String -> writeEscapedString(sb, value)
            is List<*> -> {
                sb.append('[')
                value.forEachIndexed { idx, item ->
                    if (idx > 0) sb.append(',')
                    writeJsonValue(sb, item)
                }
                sb.append(']')
            }
            is Map<*, *> -> {
                sb.append('{')
                var first = true
                for ((k, v) in value) {
                    if (!first) sb.append(',')
                    first = false
                    writeEscapedString(sb, k.toString())
                    sb.append(':')
                    writeJsonValue(sb, v)
                }
                sb.append('}')
            }
            else -> writeEscapedString(sb, value.toString())
        }
    }

    private fun writeEscapedString(sb: StringBuilder, raw: String) {
        sb.append('"')
        for (ch in raw) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> {
                    if (ch.code < 0x20) {
                        sb.append("\\u")
                        sb.append(ch.code.toString(16).padStart(4, '0'))
                    } else {
                        sb.append(ch)
                    }
                }
            }
        }
        sb.append('"')
    }

    // ---- Pure Kotlin Recursive-Descent JSON Parser ----

    internal fun parseJson(text: String): Any? {
        val parser = JsonParser(text)
        val result = parser.parseValue()
        parser.skipWhitespace()
        if (!parser.isAtEnd()) {
            throw IllegalArgumentException("Trailing characters in JSON")
        }
        return result
    }

    private class JsonParser(private val src: String) {
        private var pos = 0

        fun isAtEnd(): Boolean = pos >= src.length

        fun skipWhitespace() {
            while (pos < src.length) {
                when (src[pos]) {
                    ' ', '\t', '\r', '\n' -> pos++
                    else -> return
                }
            }
        }

        fun parseValue(): Any? {
            skipWhitespace()
            if (isAtEnd()) throw IllegalArgumentException("Unexpected end of JSON")
            return when (src[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> parseLiteral("true", true)
                'f' -> parseLiteral("false", false)
                'n' -> parseLiteral("null", null)
                '-', in '0'..'9' -> parseNumber()
                else -> throw IllegalArgumentException("Unexpected char '${src[pos]}' at $pos")
            }
        }

        private fun parseObject(): Map<String, Any?> {
            pos++ // '{'
            val map = linkedMapOf<String, Any?>()
            skipWhitespace()
            if (!isAtEnd() && src[pos] == '}') {
                pos++
                return map
            }
            while (true) {
                skipWhitespace()
                if (isAtEnd() || src[pos] != '"') {
                    throw IllegalArgumentException("Expected string key at $pos")
                }
                val key = parseString()
                skipWhitespace()
                if (isAtEnd() || src[pos] != ':') {
                    throw IllegalArgumentException("Expected ':' at $pos")
                }
                pos++
                map[key] = parseValue()
                skipWhitespace()
                if (isAtEnd()) throw IllegalArgumentException("Unterminated JSON object")
                when (src[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> throw IllegalArgumentException("Expected ',' or '}' at $pos")
                }
            }
        }

        private fun parseArray(): List<Any?> {
            pos++ // '['
            val list = mutableListOf<Any?>()
            skipWhitespace()
            if (!isAtEnd() && src[pos] == ']') {
                pos++
                return list
            }
            while (true) {
                list.add(parseValue())
                skipWhitespace()
                if (isAtEnd()) throw IllegalArgumentException("Unterminated JSON array")
                when (src[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return list
                    }
                    else -> throw IllegalArgumentException("Expected ',' or ']' at $pos")
                }
            }
        }

        private fun parseString(): String {
            pos++ // opening '"'
            val sb = StringBuilder()
            while (pos < src.length) {
                val ch = src[pos++]
                when (ch) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= src.length) throw IllegalArgumentException("Unterminated escape")
                        when (val esc = src[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > src.length) throw IllegalArgumentException("Invalid unicode escape")
                                val hex = src.substring(pos, pos + 4)
                                pos += 4
                                sb.append(hex.toInt(16).toChar())
                            }
                            else -> throw IllegalArgumentException("Unknown escape '\\$esc'")
                        }
                    }
                    else -> sb.append(ch)
                }
            }
            throw IllegalArgumentException("Unterminated JSON string")
        }

        private fun parseLiteral(expected: String, result: Any?): Any? {
            if (!src.startsWith(expected, pos)) {
                throw IllegalArgumentException("Expected '$expected' at $pos")
            }
            pos += expected.length
            return result
        }

        private fun parseNumber(): Number {
            val start = pos
            if (src[pos] == '-') pos++
            while (pos < src.length && src[pos] in '0'..'9') pos++
            var isDecimal = false
            if (pos < src.length && src[pos] == '.') {
                isDecimal = true
                pos++
                while (pos < src.length && src[pos] in '0'..'9') pos++
            }
            if (pos < src.length && (src[pos] == 'e' || src[pos] == 'E')) {
                isDecimal = true
                pos++
                if (pos < src.length && (src[pos] == '+' || src[pos] == '-')) pos++
                while (pos < src.length && src[pos] in '0'..'9') pos++
            }
            val token = src.substring(start, pos)
            return if (isDecimal) token.toDouble() else token.toLong()
        }
    }

    private fun requireString(raw: Any?): String =
        raw as? String ?: throw IllegalArgumentException("Expected string value")

    private fun optionalString(raw: Any?): String? = raw as? String

    private fun requireLong(raw: Any?): Long = when (raw) {
        is Long -> raw
        is Int -> raw.toLong()
        else -> throw IllegalArgumentException("Expected integer value")
    }

    private fun optionalLong(raw: Any?): Long? = when (raw) {
        is Long -> raw
        is Int -> raw.toLong()
        else -> null
    }

    private fun requireBoolean(raw: Any?): Boolean =
        raw as? Boolean ?: throw IllegalArgumentException("Expected boolean value")

    private fun optionalBoolean(raw: Any?): Boolean? = raw as? Boolean
}
