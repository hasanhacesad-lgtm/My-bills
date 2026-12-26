package com.example.data

import android.util.Log
import com.google.firebase.firestore.FirebaseFirestoreException
import kotlinx.coroutines.CancellationException

enum class OperationType(val value: String) {
    CREATE("create"),
    UPDATE("update"),
    DELETE("delete"),
    LIST("list"),
    GET("get"),
    WRITE("write"),
}

/**
 * Redacts document IDs, user UIDs, emails, and raw Firestore paths down to a coarse
 * collection-level scope suitable for diagnostic logs (A13).
 */
internal fun sanitizeFirestoreCollectionScope(path: String?): String {
    if (path.isNullOrBlank()) return "unknown"
    val segments = path.trim().trim('/').split('/').filter { it.isNotBlank() }
    if (segments.isEmpty()) return "unknown"
    return buildString {
        segments.forEachIndexed { index, segment ->
            if (index > 0) append('/')
            // Odd indices in Firestore resource paths are document IDs (UID, invoiceId, incomeId, slot).
            if (index % 2 == 1) {
                append("<redacted>")
            } else {
                val safeSegment = segment.take(32).filter { it.isLetterOrDigit() || it == '_' || it == '-' }
                append(safeSegment.ifEmpty { "collection" })
            }
        }
    }
}

private fun escapeJsonValue(raw: String): String = buildString(raw.length + 8) {
    for (ch in raw) {
        when (ch) {
            '\\' -> append("\\\\")
            '"' -> append("\\\"")
            '\b' -> append("\\b")
            '\u000C' -> append("\\f")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (ch.code < 0x20) {
                append("\\u%04x".format(ch.code))
            } else {
                append(ch)
            }
        }
    }
}

/**
 * Builds a strictly redacted diagnostic JSON payload with zero PII (no UID, email,
 * provider data, raw document paths, or raw exception messages that may echo user values).
 */
fun buildRedactedFirestoreErrorPayload(
    exception: Throwable,
    operationType: OperationType,
    path: String?,
): String {
    val causes = generateSequence(exception) { it.cause }
    val rootError = causes.firstOrNull { it is FirebaseFirestoreException }
        ?: causes.firstOrNull { it !is CancellationException }
        ?: exception

    val firestoreCode = (rootError as? FirebaseFirestoreException)?.let {
        runCatching { it.code.name }.getOrNull()
    } ?: "NON_FIRESTORE"
    val errorType = rootError::class.java.simpleName.ifBlank { "Throwable" }
    val scope = sanitizeFirestoreCollectionScope(path)

    return buildString {
        append('{')
        append("\"errorType\":\"").append(escapeJsonValue(errorType)).append("\",")
        append("\"firestoreCode\":\"").append(escapeJsonValue(firestoreCode)).append("\",")
        append("\"operationType\":\"").append(escapeJsonValue(operationType.value)).append("\",")
        append("\"scope\":\"").append(escapeJsonValue(scope)).append('"')
        append('}')
    }
}

fun handleFirestoreError(
    exception: Throwable,
    operationType: OperationType,
    path: String?,
): String {
    val redactedJson = buildRedactedFirestoreErrorPayload(
        exception = exception,
        operationType = operationType,
        path = path,
    )
    Log.e("FirestoreError", "Firestore Error: $redactedJson")
    return redactedJson
}
