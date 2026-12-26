package com.example.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File

/**
 * Robolectric contract tests for A07 (local-only UID-scoped receipt attachment storage,
 * magic-byte and size verification, unsafe URI rejection, legacy content:// compatibility,
 * and owned-only cleanup).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ReceiptAttachmentStoreTest {

    // Minimal valid 1x1 PNG file bytes
    private val validPngBytes = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
        0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01,
        0x08, 0x06, 0x00, 0x00, 0x00, 0x1F, 0x15, 0xC4.toByte(),
        0x89.toByte(), 0x00, 0x00, 0x00, 0x0A, 0x49, 0x44, 0x41,
        0x54, 0x78, 0x9C.toByte(), 0x63, 0x00, 0x01, 0x00, 0x00,
        0x05, 0x00, 0x01, 0x0D, 0x0A, 0x2D, 0xB4.toByte(), 0x00,
        0x00, 0x00, 0x00, 0x49, 0x45, 0x4E, 0x44, 0xAE.toByte(),
        0x42, 0x60, 0x82.toByte(),
    )

    @Test
    fun hAuditReceiptLocalOwnership() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val aliceUid = "uid_alice_receipt_1"
        val bobUid = "uid_bob_receipt_2"

        // 1. Stage valid PNG for Alice -> returns opaque UID-scoped ref (no raw path, no raw UID)
        val stageRes = ReceiptAttachmentStore.stageFromInputStream(
            filesDir = context.filesDir,
            uid = aliceUid,
            stream = ByteArrayInputStream(validPngBytes),
        )
        assertTrue("Valid PNG must stage cleanly: ${stageRes.exceptionOrNull()}", stageRes.isSuccess)
        val aliceRef = stageRes.getOrThrow()
        assertTrue(ReceiptAttachmentStore.isLocalReceiptRef(aliceRef))
        assertFalse("Opaque ref must not leak raw UID", aliceRef.contains(aliceUid))
        assertFalse("Opaque ref must not leak absolute path", aliceRef.contains(context.filesDir.absolutePath))
        assertTrue(ReceiptAttachmentStore.isAllowedPersistedReceiptRefForUid(aliceRef, aliceUid))
        assertFalse(ReceiptAttachmentStore.isAllowedPersistedReceiptRefForUid(aliceRef, bobUid))

        // 2. Resolve for Alice -> LocalFile exists & readable (survives same-device relaunch)
        val resolvedAlice = ReceiptAttachmentStore.resolveForDisplay(context, aliceUid, aliceRef)
        assertTrue(resolvedAlice is ReceiptAttachmentStore.ResolvedReceiptAttachment.LocalFile)
        val localFile = (resolvedAlice as ReceiptAttachmentStore.ResolvedReceiptAttachment.LocalFile).file
        assertTrue(localFile.exists() && localFile.length() == validPngBytes.size.toLong())

        // 3. Cross-account isolation: Bob MUST NOT resolve or delete Alice's receipt
        val resolvedBob = ReceiptAttachmentStore.resolveForDisplay(context, bobUid, aliceRef)
        assertEquals(
            ReceiptAttachmentStore.ResolvedReceiptAttachment.Unavailable(
                ReceiptAttachmentStore.ReceiptUnavailableReason.DIFFERENT_ACCOUNT
            ),
            resolvedBob,
        )
        assertFalse("Bob must not delete Alice's local receipt", ReceiptAttachmentStore.deleteLocalReceiptIfOwned(context.filesDir, bobUid, aliceRef))
        assertTrue("Alice's file remains intact after Bob delete attempt", localFile.exists())

        // 4. Missing file on second device fixture -> MISSING_ON_THIS_DEVICE
        val missingRef = "local-receipt:${ReceiptAttachmentStore.uidScopeHash(aliceUid)}:0123456789abcdef0123456789abcdef.png"
        val resolvedMissing = ReceiptAttachmentStore.resolveForDisplay(context, aliceUid, missingRef)
        assertEquals(
            ReceiptAttachmentStore.ResolvedReceiptAttachment.Unavailable(
                ReceiptAttachmentStore.ReceiptUnavailableReason.MISSING_ON_THIS_DEVICE
            ),
            resolvedMissing,
        )

        // 5. Reject unsafe schemes, traversal, and non-image / oversize inputs
        val unsafeUris = listOf(
            "http://evil.example/receipt.jpg",
            "https://evil.example/receipt.png",
            "file:///etc/passwd",
            "javascript:alert(1)",
            "data:image/png;base64,AAAA",
            "local-receipt:../escape.png",
            "content://media/picker/../../secret",
        )
        for (bad in unsafeUris) {
            val res = ReceiptAttachmentStore.resolveForDisplay(context, aliceUid, bad)
            assertEquals(
                "Unsafe URI '$bad' must be rejected fail-closed",
                ReceiptAttachmentStore.ResolvedReceiptAttachment.Unavailable(
                    ReceiptAttachmentStore.ReceiptUnavailableReason.UNSAFE_OR_INVALID_URI
                ),
                res,
            )
            assertFalse(
                "Unsafe URI '$bad' must be rejected on V2 write",
                ReceiptAttachmentStore.isAllowedPersistedReceiptRefForUid(bad, aliceUid),
            )
        }

        val textPayloadRes = ReceiptAttachmentStore.stageFromInputStream(
            filesDir = context.filesDir,
            uid = aliceUid,
            stream = ByteArrayInputStream("<html>not an image</html>".toByteArray()),
        )
        assertTrue("Non-image bytes must be rejected", textPayloadRes.isFailure)

        val emptyPayloadRes = ReceiptAttachmentStore.stageFromInputStream(
            filesDir = context.filesDir,
            uid = aliceUid,
            stream = ByteArrayInputStream(ByteArray(0)),
        )
        assertTrue("Empty image stream must be rejected", emptyPayloadRes.isFailure)

        // Verify oversized (>10 MB) stream is rejected without retaining temp files
        val oversizedStream = object : java.io.InputStream() {
            private var remaining = ReceiptAttachmentStore.MAX_RECEIPT_BYTES + 1024L
            override fun read(): Int = if (remaining-- > 0) 0 else -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (remaining <= 0) return -1
                val chunk = minOf(len.toLong(), remaining).toInt()
                b.fill(0xFF.toByte(), off, off + chunk)
                remaining -= chunk
                return chunk
            }
        }
        val oversizedRes = ReceiptAttachmentStore.stageFromInputStream(context.filesDir, aliceUid, oversizedStream)
        assertTrue("Oversized image (>10 MB) must be rejected", oversizedRes.isFailure)
        val uidDir = ReceiptAttachmentStore.uidReceiptsDir(context.filesDir, aliceUid)
        val leftoverParts = uidDir.listFiles { f: File -> f.name.endsWith(".part") }.orEmpty()
        assertEquals("Failed staging must leave 0 temp .part files", 0, leftoverParts.size)

        // 6. Legacy content:// URI without read permission -> LEGACY_PERMISSION_REVOKED (still allowed in V2 write for preservation)
        val legacyUri = "content://media/picker/99"
        assertTrue(ReceiptAttachmentStore.isAllowedPersistedReceiptRefForUid(legacyUri, aliceUid))
        val legacyResolved = ReceiptAttachmentStore.resolveForDisplay(context, aliceUid, legacyUri)
        assertEquals(
            ReceiptAttachmentStore.ResolvedReceiptAttachment.Unavailable(
                ReceiptAttachmentStore.ReceiptUnavailableReason.LEGACY_PERMISSION_REVOKED
            ),
            legacyResolved,
        )

        // 7. Owned deletion removes Alice's file cleanly and never touches legacy URIs
        assertFalse(ReceiptAttachmentStore.deleteLocalReceiptIfOwned(context.filesDir, aliceUid, legacyUri))
        assertTrue(ReceiptAttachmentStore.deleteLocalReceiptIfOwned(context.filesDir, aliceUid, aliceRef))
        assertFalse(localFile.exists())
    }
}
