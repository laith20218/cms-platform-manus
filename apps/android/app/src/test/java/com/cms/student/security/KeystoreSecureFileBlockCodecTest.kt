package com.cms.student.security

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.spec.SecretKeySpec

/**
 * F10 (recon fix, 2026-12) — JVM coverage of the KeystoreSecureFile v2/v3 block
 * codec: the on-disk framing (12-byte IV | 4-byte big-endian ciphertext length |
 * AES-256-GCM ciphertext+tag), per-block AAD binding, tamper detection, IV
 * uniqueness, and multi-block decode walks.
 *
 * The AndroidKeyStore key path itself cannot run on the JVM — that stays
 * device-evidence (OfflineRuntimeDiagnosticsInstrumentationTest +
 * OfflineRuntimeInstrumentationTest on the API 29/35 matrix). These tests pin
 * the FORMAT so the device tests only have to pin the KEY SOURCE: the v3 fix
 * (keystore-generated IV) changed where the IV comes from, never how it is
 * framed, and these tests keep it that way.
 */
class KeystoreSecureFileBlockCodecTest {

    private val key = SecretKeySpec(ByteArray(32) { (it + 17).toByte() }, "AES")
    private val random = SecureRandom()

    private fun iv(): ByteArray = ByteArray(12).also { random.nextBytes(it) }

    private fun framedLength(block: ByteArray): Int {
        // The on-disk framing contract: bytes [12..16) are the big-endian length.
        return ((block[12].toInt() and 0xFF) shl 24) or
            ((block[13].toInt() and 0xFF) shl 16) or
            ((block[14].toInt() and 0xFF) shl 8) or
            (block[15].toInt() and 0xFF)
    }

    @Test
    fun `single block round trips through the framed codec`() {
        val plaintext = "block-codec-payload".toByteArray(Charsets.UTF_8)
        val aad = "cms-offline-envelope-v1:11111111-1111-1111-1111-111111111111"
        val framed = KeystoreSecureFile.encodeBlockForTest(key, iv(), plaintext, aad)

        // Framing contract: IV | BE length | ciphertext+tag, nothing else.
        assertEquals(12, framed.copyOfRange(0, 12).size)
        assertEquals(framed.size - 16, framedLength(framed))
        assertTrue("ciphertext must include a 16-byte GCM tag", framedLength(framed) >= 16)

        val decoded = KeystoreSecureFile.decodeBlockForTest(key, framed, aad)
        assertArrayEquals(plaintext, decoded)
    }

    @Test
    fun `decode rejects blocks framed with a length that does not match the tail`() {
        val framed = KeystoreSecureFile.encodeBlockForTest(
            key, iv(), "payload".toByteArray(), "aad-1"
        )
        // Corrupt the length prefix without touching the tail.
        val corrupt = framed.copyOf().also { it[12] = (it[12] + 1).toByte() }
        assertThrows(IllegalArgumentException::class.java) {
            KeystoreSecureFile.decodeBlockForTest(key, corrupt, "aad-1")
        }
    }

    @Test
    fun `tampered ciphertext fails closed instead of decrypting`() {
        val framed = KeystoreSecureFile.encodeBlockForTest(
            key, iv(), "secret payload".toByteArray(), "aad-tamper"
        )
        for (index in intArrayOf(16, framed.size / 2, framed.size - 1)) {
            val tampered = framed.copyOf().also { it[index] = (it[index].toInt() xor 0x01).toByte() }
            assertThrows(
                "tampering byte $index must fail GCM authentication",
                AEADBadTagException::class.java
            ) { KeystoreSecureFile.decodeBlockForTest(key, tampered, "aad-tamper") }
        }
    }

    @Test
    fun `tampered IV fails closed`() {
        val framed = KeystoreSecureFile.encodeBlockForTest(
            key, iv(), "secret payload".toByteArray(), "aad-iv"
        )
        val tampered = framed.copyOf().also { it[3] = (it[3].toInt() xor 0x01).toByte() }
        assertThrows(AEADBadTagException::class.java) {
            KeystoreSecureFile.decodeBlockForTest(key, tampered, "aad-iv")
        }
    }

    @Test
    fun `a different AAD cannot unwrap another object's block`() {
        val framed = KeystoreSecureFile.encodeBlockForTest(
            key, iv(), "identity-bound payload".toByteArray(), "cms-chunk-v1:episode-1:0"
        )
        assertThrows(AEADBadTagException::class.java) {
            KeystoreSecureFile.decodeBlockForTest(key, framed, "cms-chunk-v1:episode-2:0")
        }
    }

    @Test
    fun `a different key cannot decrypt the block`() {
        val framed = KeystoreSecureFile.encodeBlockForTest(
            key, iv(), "key-bound payload".toByteArray(), "aad-key"
        )
        val otherKey = SecretKeySpec(ByteArray(32) { (it + 99).toByte() }, "AES")
        assertThrows(AEADBadTagException::class.java) {
            KeystoreSecureFile.decodeBlockForTest(otherKey, framed, "aad-key")
        }
    }

    @Test
    fun `every encode uses a fresh IV and never repeats ciphertext`() {
        val plaintext = "same plaintext".toByteArray(Charsets.UTF_8)
        val aad = "aad-iv-uniqueness"
        val first = KeystoreSecureFile.encodeBlockForTest(key, iv(), plaintext, aad)
        val second = KeystoreSecureFile.encodeBlockForTest(key, iv(), plaintext, aad)
        assertNotEquals("IV bytes must differ per block", first.copyOfRange(0, 12).contentHashCode(), second.copyOfRange(0, 12).contentHashCode())
        assertNotEquals("ciphertext must differ per block", first.copyOfRange(16, first.size).contentHashCode(), second.copyOfRange(16, second.size).contentHashCode())
        // Both still decode to the same plaintext.
        assertArrayEquals(plaintext, KeystoreSecureFile.decodeBlockForTest(key, first, aad))
        assertArrayEquals(plaintext, KeystoreSecureFile.decodeBlockForTest(key, second, aad))
    }

    @Test
    fun `multi-block streams decode in order with the walking reader contract`() {
        // Simulates the BlockDecryptingInputStream walk over concatenated framed
        // blocks (the production reader parses IV + BE length + ciphertext per
        // block, in order, each with its INDEX-composed AAD). Blocks deliberately
        // have different sizes.
        val objectAad = "cms-media-object-v1:opaque-id"
        val blocks = listOf(
            ByteArray(1) { 0x01 },
            ByteArray(64) { (it % 7).toByte() },
            ByteArray(KeystoreSecureFile.MAX_BLOCK_PLAINTEXT_FOR_TEST - 1) { (it % 11).toByte() },
            ByteArray(1) { 0x7F }
        )
        var stream = ByteArray(8) // the on-disk magic prefix; the walk starts after it
        var totalPlaintext = 0L
        blocks.forEachIndexed { index, block ->
            stream += KeystoreSecureFile.encodeBlockForTest(key, iv(), block, KeystoreSecureFile.blockAad(objectAad, index))
            totalPlaintext += block.size
        }
        stream += KeystoreSecureFile.encodeTrailerForTest(key, iv(), totalPlaintext, objectAad)

        // The reader contract: read the trailer first (it binds the total
        // plaintext length), then walk block records until the trailer position.
        assertEquals(totalPlaintext, KeystoreSecureFile.decodeTrailerForTest(key, stream.copyOfRange(stream.size - KeystoreSecureFile.TRAILER_BYTES, stream.size), objectAad))

        val decoded = mutableListOf<ByteArray>()
        var offset = 8
        val blockRegionEnd = stream.size - KeystoreSecureFile.TRAILER_BYTES
        while (offset < blockRegionEnd) {
            val length = ((stream[offset + 12].toInt() and 0xFF) shl 24) or
                ((stream[offset + 13].toInt() and 0xFF) shl 16) or
                ((stream[offset + 14].toInt() and 0xFF) shl 8) or
                (stream[offset + 15].toInt() and 0xFF)
            val end = offset + 12 + 4 + length
            assertTrue("block must end within the stream", end <= blockRegionEnd)
            val framed = stream.copyOfRange(offset, end)
            decoded += KeystoreSecureFile.decodeBlockForTest(key, framed, KeystoreSecureFile.blockAad(objectAad, decoded.size))
            offset = end
        }
        assertEquals("the walk must land exactly on the trailer", blockRegionEnd, offset)
        assertEquals(blocks.size, decoded.size)
        blocks.forEachIndexed { index, expected -> assertArrayEquals(expected, decoded[index]) }
    }

    @Test
    fun `blocks refuse to decrypt under another index`() {
        val framed = KeystoreSecureFile.encodeBlockForTest(
            key, iv(), "index-bound payload".toByteArray(), KeystoreSecureFile.blockAad("cms-chunk-v1:episode-1", 3)
        )
        assertThrows(AEADBadTagException::class.java) {
            KeystoreSecureFile.decodeBlockForTest(key, framed, KeystoreSecureFile.blockAad("cms-chunk-v1:episode-1", 4))
        }
    }

    @Test
    fun `trailer round trips and authenticates the total length`() {
        val objectAad = "cms-offline-envelope-v1:22222222-2222-2222-2222-222222222222"
        val trailer = KeystoreSecureFile.encodeTrailerForTest(key, iv(), 1234567L, objectAad)
        assertEquals(KeystoreSecureFile.TRAILER_BYTES, trailer.size)
        assertEquals(1234567L, KeystoreSecureFile.decodeTrailerForTest(key, trailer, objectAad))
    }

    @Test
    fun `tampered trailer fails closed`() {
        val objectAad = "cms-offline-envelope-v1:33333333-3333-3333-3333-333333333333"
        val trailer = KeystoreSecureFile.encodeTrailerForTest(key, iv(), 987654321L, objectAad)
        for (index in intArrayOf(0, 12, trailer.size - 1)) {
            val tampered = trailer.copyOf().also { it[index] = (it[index].toInt() xor 0x01).toByte() }
            assertTrue(
                "tampering trailer byte $index must fail closed",
                KeystoreSecureFile.decodeTrailerForTest(key, tampered, objectAad) == null
            )
        }
    }

    @Test
    fun `trailer refuses to decrypt under another object or marker`() {
        val objectAad = "cms-offline-envelope-v1:44444444-4444-4444-4444-444444444444"
        val trailer = KeystoreSecureFile.encodeTrailerForTest(key, iv(), 42L, objectAad)
        // Wrong object AAD:
        assertTrue(KeystoreSecureFile.decodeTrailerForTest(key, trailer, "cms-offline-envelope-v1:OTHER") == null)
        // The trailer must NOT decode as a BLOCK — whether rejected by the block
        // framing guard (IllegalArgumentException) or by AEAD authentication
        // (AEADBadTagException), it must never yield plaintext.
        try {
            KeystoreSecureFile.decodeBlockForTest(key, trailer, KeystoreSecureFile.blockAad(objectAad, 0))
            throw AssertionError("the trailer must not decode as a block")
        } catch (_: Exception) {
            // framing or AEAD rejection — both are fail-closed
        }
        // A block must NOT decrypt with the TRAILER AAD:
        val block = KeystoreSecureFile.encodeBlockForTest(key, iv(), "block bytes".toByteArray(), KeystoreSecureFile.blockAad(objectAad, 0))
        assertThrows(AEADBadTagException::class.java) {
            KeystoreSecureFile.decodeBlockForTest(key, block, KeystoreSecureFile.trailerAad(objectAad))
        }
    }
}
