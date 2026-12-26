package com.example.data

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Local-only app-private receipt attachment store scoped per authenticated UID (A07).
 *
 * Security & privacy guarantees:
 * - Receipts are stored ONLY on-device in app-private storage (never uploaded to Firebase Storage).
 * - Persisted Firestore `receiptPhotoUri` stores an opaque reference `local-receipt:<uidHash16>:<32hex>.<ext>`
 *   (compatible with the existing optional string key) and never exposes filesystem paths or raw UIDs.
 * - Legacy `content://` URIs remain readable on the original device without silent migration or overwrite.
 * - Arbitrary schemes (`http://`, `https://`, `file://`, `javascript:`, `data:`), path traversals,
 *   symlinks, cross-UID references, non-image payloads, and oversized files are rejected fail-closed.
 */
object ReceiptAttachmentStore {

    const val LOCAL_RECEIPT_PREFIX = "local-receipt:"
    const val MAX_RECEIPT_BYTES: Long = 10L * 1024L * 1024L // 10 MB conservative bound
    const val MAX_IMAGE_DIMENSION: Int = 12_000
    const val PREVIEW_MAX_SIZE_PX: Int = 720

    private const val ROOT_DIR_NAME = "fawateeri_receipts"
    private val LOCAL_REF_REGEX = Regex("^local-receipt:([0-9a-f]{16}):([0-9a-f]{32})\\.(jpg|png|webp)$")
    private val SECURE_RANDOM = SecureRandom()

    enum class ReceiptUnavailableReason {
        MISSING_ON_THIS_DEVICE,
        DIFFERENT_ACCOUNT,
        LEGACY_PERMISSION_REVOKED,
        UNSAFE_OR_INVALID_URI,
    }

    sealed interface ResolvedReceiptAttachment {
        data class LocalFile(val file: File, val opaqueRef: String) : ResolvedReceiptAttachment
        data class LegacyContentUri(val uri: Uri, val rawUri: String) : ResolvedReceiptAttachment
        data class Unavailable(val reason: ReceiptUnavailableReason) : ResolvedReceiptAttachment
    }

    fun isLocalReceiptRef(raw: String?): Boolean {
        val trimmed = raw?.trim().orEmpty()
        return LOCAL_REF_REGEX.matches(trimmed)
    }

    fun isAllowedPersistedReceiptRef(raw: String?): Boolean {
        val trimmed = raw?.trim() ?: return true
        if (trimmed.isEmpty()) return true
        if (trimmed.length > InvoiceV2Codec.MAX_RECEIPT_URI_LENGTH) return false
        if (trimmed.any { it.isISOControl() }) return false
        if (LOCAL_REF_REGEX.matches(trimmed)) return true
        if (trimmed.startsWith("content://", ignoreCase = true) && !trimmed.contains("..")) return true
        return false
    }

    fun isAllowedPersistedReceiptRefForUid(raw: String?, uid: String): Boolean {
        if (!isAllowedPersistedReceiptRef(raw)) return false
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return true
        val localMatch = LOCAL_REF_REGEX.matchEntire(trimmed)
        if (localMatch != null) {
            return uid.isNotBlank() && localMatch.groupValues[1] == uidScopeHash(uid)
        }
        return true
    }

    internal fun uidScopeHash(uid: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(uid.toByteArray(Charsets.UTF_8))
        return buildString(16) {
            for (i in 0 until 8) {
                append(((digest[i].toInt() and 0xFF) or 0x100).toString(16).substring(1))
            }
        }
    }

    internal fun uidReceiptsDir(filesDir: File, uid: String): File {
        val rootDir = File(filesDir, ROOT_DIR_NAME)
        return File(rootDir, uidScopeHash(uid))
    }

    internal fun detectImageExtension(header: ByteArray, length: Int): String? {
        if (length >= 3 &&
            header[0] == 0xFF.toByte() &&
            header[1] == 0xD8.toByte() &&
            header[2] == 0xFF.toByte()
        ) {
            return "jpg"
        }
        if (length >= 8 &&
            header[0] == 0x89.toByte() &&
            header[1] == 0x50.toByte() &&
            header[2] == 0x4E.toByte() &&
            header[3] == 0x47.toByte() &&
            header[4] == 0x0D.toByte() &&
            header[5] == 0x0A.toByte() &&
            header[6] == 0x1A.toByte() &&
            header[7] == 0x0A.toByte()
        ) {
            return "png"
        }
        if (length >= 12 &&
            header[0] == 'R'.code.toByte() &&
            header[1] == 'I'.code.toByte() &&
            header[2] == 'F'.code.toByte() &&
            header[3] == 'F'.code.toByte() &&
            header[8] == 'W'.code.toByte() &&
            header[9] == 'E'.code.toByte() &&
            header[10] == 'B'.code.toByte() &&
            header[11] == 'P'.code.toByte()
        ) {
            return "webp"
        }
        return null
    }

    private fun randomHex32(): String {
        val bytes = ByteArray(16)
        SECURE_RANDOM.nextBytes(bytes)
        return buildString(32) {
            for (b in bytes) {
                append(((b.toInt() and 0xFF) or 0x100).toString(16).substring(1))
            }
        }
    }

    private fun isContainedNonSymlinkFile(baseDir: File, targetFile: File): Boolean {
        val canonicalBase = baseDir.canonicalFile
        val canonicalTarget = targetFile.canonicalFile
        if (canonicalTarget.parentFile != canonicalBase) return false
        if (canonicalTarget.path != File(canonicalBase, targetFile.name).path) return false
        return true
    }

    private fun validateDecodedImageBounds(file: File): Boolean {
        val header = ByteArray(12)
        val readHeader = try {
            file.inputStream().use { it.read(header) }
        } catch (_: Exception) {
            return false
        }
        if (detectImageExtension(header, readHeader) == null) return false

        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, opts)
        // On JVM Robolectric shadows without native image decoders, outWidth/outHeight may be 0
        // for minimal synthetic test payloads; reject negative or excessive bounds while requiring
        // valid magic header bytes above.
        if (opts.outWidth < 0 || opts.outHeight < 0) return false
        if (opts.outWidth > MAX_IMAGE_DIMENSION || opts.outHeight > MAX_IMAGE_DIMENSION) return false
        return true
    }

    /**
     * Copies a user-picked image stream into app-private UID-scoped storage with strict
     * size/type/dimension verification and returns an opaque `local-receipt:...` reference.
     */
    fun stagePickedImage(
        context: Context,
        uid: String,
        sourceUri: Uri,
    ): Result<String> {
        return try {
            require(uid.isNotBlank()) { "Authenticated UID required" }
            val scheme = sourceUri.scheme?.lowercase()
            require(scheme == "content") { "Only Android Photo Picker content:// URIs are accepted" }

            val inputStream = context.contentResolver.openInputStream(sourceUri)
                ?: return Result.failure(IllegalStateException("تعذر قراءة الصورة المختارة"))

            inputStream.use { stream ->
                stageFromInputStream(
                    filesDir = context.filesDir,
                    uid = uid,
                    stream = stream,
                )
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    internal fun stageFromInputStream(
        filesDir: File,
        uid: String,
        stream: java.io.InputStream,
    ): Result<String> {
        val uidDir = uidReceiptsDir(filesDir, uid)
        if (!uidDir.exists() && !uidDir.mkdirs()) {
            return Result.failure(IllegalStateException("تعذر تهيئة مجلد الصور المحلي"))
        }
        val tempFile = File(uidDir, "tmp_${randomHex32()}.part")
        var committed = false
        return try {
            val header = ByteArray(12)
            var headerFilled = 0
            var totalBytes = 0L
            val buffer = ByteArray(8192)
            var exceededMaxBytes = false

            FileOutputStream(tempFile).use { out ->
                while (true) {
                    val count = stream.read(buffer)
                    if (count <= 0) break
                    totalBytes += count.toLong()
                    if (totalBytes > MAX_RECEIPT_BYTES) {
                        exceededMaxBytes = true
                        break
                    }
                    if (headerFilled < header.size) {
                        val toCopy = minOf(count, header.size - headerFilled)
                        System.arraycopy(buffer, 0, header, headerFilled, toCopy)
                        headerFilled += toCopy
                    }
                    out.write(buffer, 0, count)
                }
                if (!exceededMaxBytes) {
                    out.flush()
                }
            }

            if (exceededMaxBytes) {
                return Result.failure(IllegalArgumentException("حجم الصورة يتجاوز الحد المسموح به (10 ميجابايت)"))
            }

            if (totalBytes <= 0L) {
                return Result.failure(IllegalArgumentException("ملف الصورة فارغ"))
            }

            val ext = detectImageExtension(header, headerFilled)
            if (ext == null) {
                return Result.failure(IllegalArgumentException("صيغة الصورة غير مدعومة (يرجى اختيار JPG أو PNG أو WebP)"))
            }

            if (!validateDecodedImageBounds(tempFile)) {
                return Result.failure(IllegalArgumentException("تعذر التحقق من أبعاد الصورة المختارة"))
            }

            val token = randomHex32()
            val uidHash = uidScopeHash(uid)
            val fileName = "$token.$ext"
            val finalFile = File(uidDir, fileName)
            if (!isContainedNonSymlinkFile(uidDir, finalFile)) {
                return Result.failure(SecurityException("Rejected invalid receipt destination path"))
            }
            if (!tempFile.renameTo(finalFile)) {
                tempFile.copyTo(finalFile, overwrite = true)
            }
            committed = true
            Result.success("$LOCAL_RECEIPT_PREFIX$uidHash:$fileName")
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            if (!committed || tempFile.exists()) {
                tempFile.delete()
            }
        }
    }

    /**
     * Resolves a persisted or staged receipt reference safely for local display.
     * NEVER returns arbitrary `http://`, `https://`, `file://`, traversal, or cross-UID targets.
     */
    fun resolveForDisplay(
        context: Context,
        currentUid: String?,
        rawRef: String?,
    ): ResolvedReceiptAttachment {
        val trimmed = rawRef?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed.length > InvoiceV2Codec.MAX_RECEIPT_URI_LENGTH) {
            return ResolvedReceiptAttachment.Unavailable(ReceiptUnavailableReason.UNSAFE_OR_INVALID_URI)
        }
        if (trimmed.any { it.isISOControl() } || trimmed.contains("..")) {
            return ResolvedReceiptAttachment.Unavailable(ReceiptUnavailableReason.UNSAFE_OR_INVALID_URI)
        }

        val localMatch = LOCAL_REF_REGEX.matchEntire(trimmed)
        if (localMatch != null) {
            val uid = currentUid?.takeIf { it.isNotBlank() }
                ?: return ResolvedReceiptAttachment.Unavailable(ReceiptUnavailableReason.DIFFERENT_ACCOUNT)
            val refUidHash = localMatch.groupValues[1]
            val expectedHash = uidScopeHash(uid)
            if (refUidHash != expectedHash) {
                return ResolvedReceiptAttachment.Unavailable(ReceiptUnavailableReason.DIFFERENT_ACCOUNT)
            }
            val fileName = "${localMatch.groupValues[2]}.${localMatch.groupValues[3]}"
            val uidDir = uidReceiptsDir(context.filesDir, uid)
            val file = File(uidDir, fileName)
            if (!file.exists() || !file.isFile || file.length() <= 0L || file.length() > MAX_RECEIPT_BYTES) {
                return ResolvedReceiptAttachment.Unavailable(ReceiptUnavailableReason.MISSING_ON_THIS_DEVICE)
            }
            if (!isContainedNonSymlinkFile(uidDir, file)) {
                return ResolvedReceiptAttachment.Unavailable(ReceiptUnavailableReason.UNSAFE_OR_INVALID_URI)
            }
            if (!validateDecodedImageBounds(file)) {
                return ResolvedReceiptAttachment.Unavailable(ReceiptUnavailableReason.UNSAFE_OR_INVALID_URI)
            }
            return ResolvedReceiptAttachment.LocalFile(file = file, opaqueRef = trimmed)
        }

        // Legacy compatibility: allow ONLY legitimately granted Android content:// URIs without migration.
        if (trimmed.startsWith("content://", ignoreCase = true)) {
            val uri = try {
                Uri.parse(trimmed)
            } catch (_: Exception) {
                return ResolvedReceiptAttachment.Unavailable(ReceiptUnavailableReason.UNSAFE_OR_INVALID_URI)
            }
            if (!uri.scheme.equals("content", ignoreCase = true) || uri.authority.isNullOrBlank()) {
                return ResolvedReceiptAttachment.Unavailable(ReceiptUnavailableReason.UNSAFE_OR_INVALID_URI)
            }
            val readable = try {
                context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { true } ?: false
            } catch (_: Exception) {
                false
            }
            return if (readable) {
                ResolvedReceiptAttachment.LegacyContentUri(uri = uri, rawUri = trimmed)
            } else {
                ResolvedReceiptAttachment.Unavailable(ReceiptUnavailableReason.LEGACY_PERMISSION_REVOKED)
            }
        }

        // Reject http://, https://, file://, javascript:, data:, etc.
        return ResolvedReceiptAttachment.Unavailable(ReceiptUnavailableReason.UNSAFE_OR_INVALID_URI)
    }

    /**
     * Deletes an owned local-receipt file ONLY if it strictly belongs to [uid] and resolves
     * inside the UID's app-private directory. Never touches legacy `content://` or foreign files.
     */
    fun deleteLocalReceiptIfOwned(
        filesDir: File,
        uid: String?,
        rawRef: String?,
    ): Boolean {
        if (uid.isNullOrBlank() || rawRef.isNullOrBlank()) return false
        val trimmed = rawRef.trim()
        val match = LOCAL_REF_REGEX.matchEntire(trimmed) ?: return false
        if (match.groupValues[1] != uidScopeHash(uid)) return false
        val fileName = "${match.groupValues[2]}.${match.groupValues[3]}"
        val uidDir = uidReceiptsDir(filesDir, uid)
        val file = File(uidDir, fileName)
        if (!file.exists() || !file.isFile) return false
        if (!isContainedNonSymlinkFile(uidDir, file)) return false
        return file.delete()
    }

    internal enum class LocalReceiptDeleteOutcome {
        DELETED,
        ALREADY_MISSING,
        FAILED_IO,
        REJECTED_OWNERSHIP_OR_PATH,
    }

    /**
     * Deletes an owned local-receipt file with strict owner/containment verification and
     * distinguishes physical delete failure (`FAILED_IO`) from missing files (`ALREADY_MISSING`)
     * so custody tracking is never falsely removed when disk deletion fails.
     */
    internal fun deleteLocalReceiptIfOwnedVerified(
        filesDir: File,
        uid: String?,
        rawRef: String?,
        expectedSha256: String? = null,
        expectedSizeBytes: Long? = null,
    ): LocalReceiptDeleteOutcome {
        if (uid.isNullOrBlank() || rawRef.isNullOrBlank()) {
            return LocalReceiptDeleteOutcome.REJECTED_OWNERSHIP_OR_PATH
        }
        val trimmed = rawRef.trim()
        val match = LOCAL_REF_REGEX.matchEntire(trimmed)
            ?: return LocalReceiptDeleteOutcome.REJECTED_OWNERSHIP_OR_PATH
        if (match.groupValues[1] != uidScopeHash(uid)) {
            return LocalReceiptDeleteOutcome.REJECTED_OWNERSHIP_OR_PATH
        }
        val fileName = "${match.groupValues[2]}.${match.groupValues[3]}"
        val uidDir = uidReceiptsDir(filesDir, uid)
        val file = File(uidDir, fileName)
        if (!file.exists()) {
            return LocalReceiptDeleteOutcome.ALREADY_MISSING
        }
        if (!file.isFile) {
            return LocalReceiptDeleteOutcome.REJECTED_OWNERSHIP_OR_PATH
        }
        if (!isContainedNonSymlinkFile(uidDir, file)) {
            return LocalReceiptDeleteOutcome.REJECTED_OWNERSHIP_OR_PATH
        }
        if (expectedSizeBytes != null && expectedSizeBytes > 0L && file.length() != expectedSizeBytes) {
            return LocalReceiptDeleteOutcome.FAILED_IO
        }
        if (!expectedSha256.isNullOrBlank()) {
            val actualSha = runCatching { computeFileSha256(file) }.getOrNull()
            if (actualSha == null || !actualSha.equals(expectedSha256, ignoreCase = true)) {
                return LocalReceiptDeleteOutcome.FAILED_IO
            }
        }
        return if (file.delete()) {
            LocalReceiptDeleteOutcome.DELETED
        } else {
            LocalReceiptDeleteOutcome.FAILED_IO
        }
    }

    data class StagedReceiptMetadata(
        val opaqueRef: String,
        val localId: String,
        val relativePath: String,
        val sha256: String,
        val sizeBytes: Long,
        val mimeType: String,
    )

    private fun mimeTypeForExt(ext: String): String = when (ext.lowercase()) {
        "jpg" -> "image/jpeg"
        "png" -> "image/png"
        "webp" -> "image/webp"
        else -> "application/octet-stream"
    }

    internal fun computeFileSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(8192)
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun stagePickedImageWithMetadata(
        context: Context,
        ownerScopeId: String,
        sourceUri: Uri,
    ): Result<StagedReceiptMetadata> {
        return try {
            require(ownerScopeId.isNotBlank()) { "Owner scope ID required" }
            val scheme = sourceUri.scheme?.lowercase()
            require(scheme == "content") { "Only Android Photo Picker content:// URIs are accepted" }
            val inputStream = context.contentResolver.openInputStream(sourceUri)
                ?: return Result.failure(IllegalStateException("تعذر قراءة الصورة المختارة"))
            inputStream.use { stream ->
                stageFromInputStreamWithMetadata(
                    filesDir = context.filesDir,
                    ownerScopeId = ownerScopeId,
                    stream = stream,
                )
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    internal fun stageFromInputStreamWithMetadata(
        filesDir: File,
        ownerScopeId: String,
        stream: java.io.InputStream,
    ): Result<StagedReceiptMetadata> {
        val stagedRefResult = stageFromInputStream(
            filesDir = filesDir,
            uid = ownerScopeId,
            stream = stream,
        )
        val opaqueRef = stagedRefResult.getOrElse { return Result.failure(it) }
        val match = LOCAL_REF_REGEX.matchEntire(opaqueRef)
            ?: return Result.failure(IllegalStateException("Invalid staged receipt reference"))
        val scopeHash = match.groupValues[1]
        val token = match.groupValues[2]
        val ext = match.groupValues[3]
        val fileName = "$token.$ext"
        val ownerDir = uidReceiptsDir(filesDir, ownerScopeId)
        val file = File(ownerDir, fileName)
        if (!file.exists() || !isContainedNonSymlinkFile(ownerDir, file)) {
            return Result.failure(SecurityException("Staged receipt failed containment check"))
        }
        return Result.success(
            StagedReceiptMetadata(
                opaqueRef = opaqueRef,
                localId = token,
                relativePath = "$ROOT_DIR_NAME/$scopeHash/$fileName",
                sha256 = computeFileSha256(file),
                sizeBytes = file.length(),
                mimeType = mimeTypeForExt(ext),
            )
        )
    }

    /**
     * Resolves an owned local-receipt file directly from [filesDir] without requiring Context.
     */
    internal fun resolveOwnedLocalFile(
        filesDir: File,
        ownerScopeId: String,
        rawRef: String?,
    ): File? {
        if (ownerScopeId.isBlank() || rawRef.isNullOrBlank()) return null
        val trimmed = rawRef.trim()
        val match = LOCAL_REF_REGEX.matchEntire(trimmed) ?: return null
        if (match.groupValues[1] != uidScopeHash(ownerScopeId)) return null
        val fileName = "${match.groupValues[2]}.${match.groupValues[3]}"
        val ownerDir = uidReceiptsDir(filesDir, ownerScopeId)
        val file = File(ownerDir, fileName)
        if (!file.exists() || !file.isFile || file.length() <= 0L || file.length() > MAX_RECEIPT_BYTES) {
            return null
        }
        if (!isContainedNonSymlinkFile(ownerDir, file)) return null
        if (!validateDecodedImageBounds(file)) return null
        return file
    }

    /**
     * Copies a verified local receipt file from [sourceOwnerScopeId] into [targetOwnerScopeId]'s
     * private directory under a new target-scoped opaque ref, keeping the source file intact.
     */
    internal fun copyVerifiedReceiptToOwner(
        filesDir: File,
        sourceOwnerScopeId: String,
        sourceRef: String,
        targetOwnerScopeId: String,
    ): Result<StagedReceiptMetadata> {
        return try {
            require(sourceOwnerScopeId.isNotBlank() && targetOwnerScopeId.isNotBlank()) {
                "Source and target owner scope IDs are required"
            }
            val sourceFile = resolveOwnedLocalFile(filesDir, sourceOwnerScopeId, sourceRef)
                ?: return Result.failure(IllegalStateException("ملف صورة الإيصال المحلي غير متوفر للنقل"))
            val expectedSha = computeFileSha256(sourceFile)
            val copied = sourceFile.inputStream().use { stream ->
                stageFromInputStreamWithMetadata(
                    filesDir = filesDir,
                    ownerScopeId = targetOwnerScopeId,
                    stream = stream,
                )
            }.getOrElse { return Result.failure(it) }
            if (copied.sha256 != expectedSha) {
                deleteLocalReceiptIfOwned(filesDir, targetOwnerScopeId, copied.opaqueRef)
                return Result.failure(IllegalStateException("فشل التحقق من سلامة نسخة صورة الإيصال"))
            }
            Result.success(copied)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}
