package com.cms.student.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import javax.crypto.Cipher
import javax.crypto.CipherInputStream
import javax.crypto.SecretKey

/**
 * F10 (recon fix, 2026-12) — the shared AES-256-GCM secure-file engine for every
 * on-device store (offline envelopes, media cache objects + index, course-episode
 * chunks + meta).
 *
 * WHY this exists (root cause of the red instrumentation matrix, diagnosed via
 * OfflineRuntimeDiagnosticsInstrumentationTest on the CI emulators): the previous
 * stores used androidx security-crypto's `EncryptedFile`, which binds the file's
 * ABSOLUTE PATH into the AEAD associated data. Every store wrote through a
 * `<name>.tmp` and renamed it to its final name — after the rename the AAD no
 * longer matched, so every read failed GCM verification: the encrypted stores had
 * never round-tripped on ANY device (the connected tests were red since they were
 * introduced; production swallowed the failures behind runCatching).
 *
 * WHY BLOCK-WISE (second iteration, matrix runs 47438359571 / 47439528610): the
 * first engine version streamed through CipherOutputStream/CipherInputStream with
 * ONE AndroidKeyStore AES-GCM cipher instance — but AndroidKeyStore AEAD ciphers
 * are not reliably streamable across devices/keystore implementations (the write
 * path failed on the API 29 + 35 emulators with the store's honest persistence
 * failure). v2 encrypts in INDEPENDENT single-part blocks: every block gets its
 * own random 12-byte IV and its own doFinal — the only operation mode every
 * AndroidKeyStore implementation guarantees. Blocks are ≤ 1 MiB plaintext, so
 * memory stays bounded for any file size.
 *
 * WHY THE KEYSTORE GENERATES THE IV (third iteration, matrix runs 47442279217 /
 * 47442333380 on the v2 tree): v2 still passed a CALLER-PROVIDED GCMParameterSpec
 * IV into Cipher.init(ENCRYPT_MODE, keystoreKey, ...) — but the key is generated
 * with randomized encryption REQUIRED (the KeyGenParameterSpec default), and
 * AndroidKeyStore rejects caller-provided IVs in encrypt mode with
 * InvalidAlgorithmParameterException ("Caller-provided IVs are not permitted").
 * Every staged write therefore failed before a single byte could be published,
 * and both store round-trip tests stayed red on both emulators with the real
 * cause swallowed behind the fail-closed false/throw contract. v3 initializes
 * encryption WITHOUT parameters: the keystore itself generates a fresh random
 * 12-byte GCM IV per block (read back via Cipher.getIV()) — no key-spec
 * relaxation, and the IV source is the keystore's own RNG rather than the
 * caller's. (Caller IVs in DECRYPT mode remain required and untouched.)
 *
 * On-disk format (v3):
 * ```
 * "CMSSECF3"                     8-byte magic
 * per block:  12-byte random IV | 4-byte big-endian ciphertext length |
 *             AES-256-GCM ciphertext+tag (block plaintext ≤ 1 MiB)
 * trailer:    12-byte random IV | 8-byte big-endian TOTAL plaintext length
 *             | GCM tag (sealed with the object AAD + "|trailer")
 * ```
 * The per-object AAD is path-independent (e.g.
 * "cms-offline-envelope-v1:<packageId>"); the engine composes it with the
 * block index ("<aad>|<index>") — binding order — and with the trailer marker
 * ("<aad>|trailer") — binding the total length. The Android Keystore AES-256
 * key (alias cms.secure.files.aes256, never exported) encrypts every record
 * with a keystore-generated random IV.
 *
 * Threat model the v3 framing answers (the v2 gap the 7e89c8d matrix exposed):
 * block swap/reorder → index AAD mismatch; truncation (dropped trailing blocks
 * or a missing trailer) → plaintext-count vs trailer-length mismatch, and the
 * reader THROWS instead of returning a silently-short prefix; tail extension /
 * spliced trailers → trailer AEAD fails or the block region overruns; header
 * edits → magic check. No unauthenticated plaintext is ever accepted.
 *
 * Durability (F10): writes stage `file.tmp`, fsync the file + parent directory,
 * then atomically rename — a crash mid-write leaves only a leftover tmp; the
 * previous good object survives until the rename lands. commit()/abort() are
 * EXPLICIT (never publish on failure closes).
 */
object KeystoreSecureFile {

    private const val KEYSTORE = "AndroidKeyStore"
    private const val KEY_ALIAS = "cms.secure.files.aes256"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private val MAGIC = byteArrayOf(0x43, 0x4D, 0x53, 0x53, 0x45, 0x43, 0x46, 0x33) // "CMSSECF3"
    private const val IV_BYTES = 12
    private const val LENGTH_BYTES = 4

    /**
     * F5 remediation (H5) / F10-1: the staged-write and aside suffixes. The
     * startup orphan sweeper (OfflineStoreOrphanSweeper) uses them to restore
     * the previous good object after a crash inside the publish window.
     */
    internal const val TMP_SUFFIX = ".tmp"
    internal const val ASIDE_SUFFIX = ".aside"
    /** The authenticated trailer: IV(12) + BE64 total-plaintext-length(8) + GCM tag(16) = 36 bytes. */
    internal const val TRAILER_BYTES = IV_BYTES + 8 + 16
    private const val TAG_BITS = 128
    private const val MAX_BLOCK_PLAINTEXT = 1024 * 1024

    /** v3: the caller's object AAD composed with the block INDEX — binds ordering. */
    internal fun blockAad(aad: String, index: Int): String = "$aad|$index"

    /** v3: the caller's object AAD composed with the trailer marker — binds the total length. */
    internal fun trailerAad(aad: String): String = "$aad|trailer"

    @Volatile private var cachedKey: SecretKey? = null

    /**
     * The most recent WRITE failure cause — DIAGNOSTICS ONLY (class name,
     * message, stack: never key material). Production contracts stay fail-closed
     * booleans, but the store-level errors and the connected diagnostics tests
     * surface this instead of a bare "persistence failed": on the 76053ad
     * matrix the caller-IV rejection hid behind two swallowed exceptions and
     * cost two extra CI iterations to find.
     */
    @Volatile var lastWriteFailure: Throwable? = null
        private set

    /** The most recent READ failure cause — diagnostics only, same policy. */
    @Volatile var lastReadFailure: Throwable? = null
        private set

    /** The Keystore AES-256 key handle — Keystore keys are NOT exportable; the cipher takes the handle. */
    private fun key(): SecretKey = cachedKey ?: synchronized(this) {
        cachedKey ?: run {
            val store = java.security.KeyStore.getInstance(KEYSTORE).apply { load(null) }
            (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { existing ->
                return existing.also { cachedKey = it }
            }
            val generator = javax.crypto.KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
            generator.init(
                KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
            )
            generator.generateKey().also { generated -> cachedKey = generated }
        }
    }

    private fun encryptBlock(plaintext: ByteArray, aad: String): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        // NO caller-provided IV: the keystore key mandates randomized encryption
        // (KeyGenParameterSpec default) and rejects caller IVs in ENCRYPT mode.
        // The keystore generates a fresh random GCM IV per block; read it back.
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val iv = cipher.iv ?: error("AndroidKeyStore GCM encryption produced no IV")
        check(iv.size == IV_BYTES) { "AndroidKeyStore GCM IV length ${iv.size} != $IV_BYTES" }
        cipher.updateAAD(aad.toByteArray(Charsets.UTF_8))
        val ciphertext = cipher.doFinal(plaintext) // single-part — keystore-safe
        return iv + intToBigEndianLength(ciphertext.size) + ciphertext
    }

    private fun decryptBlock(iv: ByteArray, ciphertext: ByteArray, aad: String): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        // Caller IVs are REQUIRED in decrypt mode — the stored per-block IV.
        cipher.init(Cipher.DECRYPT_MODE, key(), javax.crypto.spec.GCMParameterSpec(TAG_BITS, iv))
        cipher.updateAAD(aad.toByteArray(Charsets.UTF_8))
        return cipher.doFinal(ciphertext) // single-part — keystore-safe
    }

    /** INTERNAL TEST SEAM: the staging-boundary block size (1 MiB plaintext). */
    internal const val MAX_BLOCK_PLAINTEXT_FOR_TEST = MAX_BLOCK_PLAINTEXT

    /**
     * INTERNAL TEST SEAM (JVM coverage of the on-disk block format with a
     * software key; the AndroidKeyStore path itself is device-only). Encodes one
     * block exactly as [encryptBlock] frames it: IV | big-endian ciphertext
     * length | ciphertext+tag, with the AAD bound per block.
     */
    internal fun encodeBlockForTest(key: javax.crypto.SecretKey, iv: ByteArray, plaintext: ByteArray, aad: String): ByteArray {
        require(iv.size == IV_BYTES) { "test IV must be $IV_BYTES bytes" }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key, javax.crypto.spec.GCMParameterSpec(TAG_BITS, iv))
        cipher.updateAAD(aad.toByteArray(Charsets.UTF_8))
        val ciphertext = cipher.doFinal(plaintext)
        return iv + intToBigEndianLength(ciphertext.size) + ciphertext
    }

    /** INTERNAL TEST SEAM: decodes one framed block (see [encodeBlockForTest]). */
    internal fun decodeBlockForTest(key: javax.crypto.SecretKey, framed: ByteArray, aad: String): ByteArray {
        require(framed.size > IV_BYTES + LENGTH_BYTES + 16) { "block too short" }
        val iv = framed.copyOfRange(0, IV_BYTES)
        val length = bigEndianLength(framed.copyOfRange(IV_BYTES, IV_BYTES + LENGTH_BYTES))
        require(length >= 16) { "ciphertext shorter than a GCM tag" }
        require(IV_BYTES + LENGTH_BYTES + length == framed.size) { "length prefix must match the block tail" }
        val ciphertext = framed.copyOfRange(IV_BYTES + LENGTH_BYTES, framed.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, javax.crypto.spec.GCMParameterSpec(TAG_BITS, iv))
        cipher.updateAAD(aad.toByteArray(Charsets.UTF_8))
        return cipher.doFinal(ciphertext)
    }

    /**
     * Encodes the v3 authenticated trailer: the total plaintext length, sealed
     * as a single AEAD record with [trailerAad] (keystore-generated IV in
     * production; explicit IV in the JVM seam).
     */
    private fun encodeTrailer(totalPlaintextBytes: Long, aad: String): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key()) // keystore-generated IV — same rule as blocks
        val iv = cipher.iv ?: error("AndroidKeyStore GCM encryption produced no IV")
        check(iv.size == IV_BYTES) { "AndroidKeyStore GCM IV length ${iv.size} != $IV_BYTES" }
        cipher.updateAAD(trailerAad(aad).toByteArray(Charsets.UTF_8))
        val sealed = cipher.doFinal(longToBigEndian(totalPlaintextBytes))
        return iv + sealed
    }

    /** Decodes and verifies the v3 trailer; the authenticated total plaintext length, or null. */
    private fun decodeTrailer(trailer: ByteArray, aad: String): Long? {
        if (trailer.size != TRAILER_BYTES) return null
        return try {
            val iv = trailer.copyOfRange(0, IV_BYTES)
            val sealed = trailer.copyOfRange(IV_BYTES, TRAILER_BYTES)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key(), javax.crypto.spec.GCMParameterSpec(TAG_BITS, iv))
            cipher.updateAAD(trailerAad(aad).toByteArray(Charsets.UTF_8))
            bigEndianToLong(cipher.doFinal(sealed))
        } catch (_: Exception) {
            null
        }
    }

    /** INTERNAL TEST SEAM: the trailer codec with an explicit key (JVM coverage). */
    internal fun encodeTrailerForTest(key: javax.crypto.SecretKey, iv: ByteArray, totalPlaintextBytes: Long, aad: String): ByteArray {
        require(iv.size == IV_BYTES) { "test IV must be $IV_BYTES bytes" }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key, javax.crypto.spec.GCMParameterSpec(TAG_BITS, iv))
        cipher.updateAAD(trailerAad(aad).toByteArray(Charsets.UTF_8))
        return iv + cipher.doFinal(longToBigEndian(totalPlaintextBytes))
    }

    /** INTERNAL TEST SEAM: trailer decode with an explicit key; null on any tamper. */
    internal fun decodeTrailerForTest(key: javax.crypto.SecretKey, trailer: ByteArray, aad: String): Long? {
        if (trailer.size != TRAILER_BYTES) return null
        return try {
            val iv = trailer.copyOfRange(0, IV_BYTES)
            val sealed = trailer.copyOfRange(IV_BYTES, TRAILER_BYTES)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, javax.crypto.spec.GCMParameterSpec(TAG_BITS, iv))
            cipher.updateAAD(trailerAad(aad).toByteArray(Charsets.UTF_8))
            bigEndianToLong(cipher.doFinal(sealed))
        } catch (_: Exception) {
            null
        }
    }

    private fun longToBigEndian(value: Long): ByteArray = byteArrayOf(
        (value ushr 56).toByte(),
        (value ushr 48).toByte(),
        (value ushr 40).toByte(),
        (value ushr 32).toByte(),
        (value ushr 24).toByte(),
        (value ushr 16).toByte(),
        (value ushr 8).toByte(),
        value.toByte()
    )

    private fun bigEndianToLong(bytes: ByteArray): Long {
        var value = 0L
        bytes.forEach { byte -> value = (value shl 8) or (byte.toLong() and 0xFF) }
        return value
    }

    /** The staging stream: buffers up to one block, then writes an encrypted block. */
    class StagingStream(private val raw: FileOutputStream, private val aad: String) : OutputStream() {
        private val buffer = java.io.ByteArrayOutputStream()
        internal var blockIndex = 0
            private set
        internal var plaintextBytes = 0L
            private set

        override fun write(b: Int) {
            buffer.write(b)
            if (buffer.size() >= MAX_BLOCK_PLAINTEXT) flushBlock()
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            var offset = off
            var remaining = len
            while (remaining > 0) {
                val room = MAX_BLOCK_PLAINTEXT - buffer.size()
                val take = minOf(room, remaining)
                if (take > 0) {
                    buffer.write(b, offset, take)
                    offset += take
                    remaining -= take
                }
                if (buffer.size() >= MAX_BLOCK_PLAINTEXT) flushBlock()
            }
        }

        private fun flushBlock() {
            if (buffer.size() == 0) return
            val plaintext = buffer.toByteArray()
            // v3: the block INDEX is bound into the AAD — reordering or swapping
            // blocks (within one object or between objects) fails authentication.
            raw.write(encryptBlock(plaintext, blockAad(aad, blockIndex)))
            blockIndex += 1
            plaintextBytes += plaintext.size
            buffer.reset()
        }

        /** Flushes the final partial block (idempotent). */
        fun finish() {
            flushBlock()
        }
    }

    /**
     * A staged secure write into `file.tmp` — EXPLICIT commit/abort semantics:
     * the caller streams into [stream] and decides. [commit] is the only way the
     * object becomes visible at [file]; [abort] (or a crash) leaves the previous
     * object untouched. The staging stream encrypts block-by-block (each an
     * independent single-part AEAD operation) so arbitrarily large transfers stay
     * memory-bounded and keystore-compatible.
     */
    class SecureWriter internal constructor(
        private val file: File,
        private val temporary: File,
        private val raw: FileOutputStream,
        private val aad: String,
        val stream: StagingStream
    ) {
        /**
         * fsync + atomic publish; true only when the new object landed durably.
         *
         * F5 remediation (H5) / F10-1 — ASIDE-THEN-RENAME: the pre-fix
         * delete-then-rename destroyed the OLD object the instant the delete
         * landed; a rename failure (or a process death) inside that window left
         * BOTH copies gone. The old object now moves to `<name>.aside` first and
         * is restored if the publish fails; a crash between the two renames is
         * repaired by the startup orphan sweeper (OfflineStoreOrphanSweeper)
         * because the aside copy survives on disk.
         */
        fun commit(): Boolean {
            return try {
                stream.finish()
                // v3: append the AUTHENTICATED trailer — the total plaintext length,
                // MAC'd with the object AAD. This is what makes truncation detectable:
                // a stream that ends before the trailer (or with a spliced trailer from
                // another object) fails the length check or the trailer's own AEAD.
                raw.write(encodeTrailer(stream.plaintextBytes, aad))
                raw.flush()
                raw.fd.sync()
                runCatching { raw.close() }
                fsync(temporary)
                syncDirectory(file.parentFile)
                val aside = File(file.parentFile, "${file.name}$ASIDE_SUFFIX")
                // Review finding 3: pre-clean a stale aside ONLY when the final
                // exists (that aside is leftover cleanup garbage). When the final
                // is MISSING, a surviving aside may be the SOLE copy of the object
                // (a crashed publish) — deleting it here would destroy the last
                // good bytes; the sweeper restores it instead.
                if (file.exists()) runCatching { if (aside.exists()) aside.delete() }
                var oldMovedAside = false
                if (file.exists()) {
                    if (!file.renameTo(aside)) {
                        // The previous good object could not be set aside — publish
                        // NOTHING (the staged file is dropped, the old stays).
                        temporary.delete()
                        return false
                    }
                    oldMovedAside = true
                }
                if (!temporary.renameTo(file)) {
                    // Publish failed — RESTORE the previous good object (or leave it
                    // for the sweep when even the restore fails).
                    if (oldMovedAside) runCatching { aside.renameTo(file) }
                    temporary.delete()
                    return false
                }
                runCatching { if (oldMovedAside) aside.delete() }
                syncDirectory(file.parentFile)
                true
            } catch (failure: Exception) {
                runCatching { raw.close() }
                runCatching { temporary.delete() }
                recordWriteFailure(failure)
                false
            }
        }

        /** Discard the staged partial object; the previous object (if any) survives. */
        fun abort() {
            runCatching { raw.close() }
            runCatching { temporary.delete() }
        }
    }

    /**
     * Opens a staged secure writer for [file] (AAD [aad]). Null when the staging
     * file cannot be prepared — never throws.
     */
    fun openWriter(file: File, aad: String): SecureWriter? = try {
        val temporary = File(file.parentFile, "${file.name}.tmp")
        temporary.delete()
        val raw = FileOutputStream(temporary)
        raw.write(MAGIC)
        raw.flush()
        SecureWriter(file, temporary, raw, aad, StagingStream(raw, aad))
    } catch (failure: Exception) {
        runCatching { File(file.parentFile, "${file.name}.tmp").delete() }
        recordWriteFailure(failure)
        null
    }

    /**
     * One-shot atomic secure write of [writeBody]'s output (stages, commits on
     * success, aborts on any failure). True only when fully written + published.
     */
    fun atomicWrite(file: File, aad: String, writeBody: (OutputStream) -> Unit): Boolean {
        val writer = openWriter(file, aad) ?: return false
        return try {
            writeBody(writer.stream)
            writer.commit()
        } catch (failure: Exception) {
            writer.abort()
            recordWriteFailure(failure)
            false
        }
    }

    /** Records the write failure cause for diagnostics (never key material). */
    private fun recordWriteFailure(failure: Throwable) {
        lastWriteFailure = failure
    }

    /** Records the read failure cause for diagnostics (never key material). */
    private fun recordReadFailure(failure: Throwable) {
        lastReadFailure = failure
    }

    /**
     * Opens a decrypting stream over [file] (AAD-bound). The stream decodes
     * block-by-block (each an independent single-part AEAD operation with its
     * INDEX bound into the AAD) and verifies the authenticated trailer's total
     * plaintext length at end-of-stream: a truncated, extended, or reordered
     * file THROWS — never a silently-truncated "success" (the v2 reader bug the
     * 7e89c8d matrix exposed: `tampered object must not decrypt`). Null when
     * absent/garbage — never throws outward from THIS method.
     */
    fun openRead(file: File, aad: String): InputStream? {
        return try {
            if (!file.exists()) return null
            val size = file.length()
            if (size < MAGIC.size + TRAILER_BYTES + IV_BYTES + LENGTH_BYTES + 16) return null
            java.io.RandomAccessFile(file, "r").use { raf ->
                val header = ByteArray(MAGIC.size)
                raf.readFully(header)
                if (!MAGIC.contentEquals(header)) return null
                raf.seek(size - TRAILER_BYTES)
                val trailer = ByteArray(TRAILER_BYTES)
                raf.readFully(trailer)
                val expectedTotal = decodeTrailer(trailer, aad)
                    ?: return null // tampered/spliced trailer fails closed here
                BlockDecryptingInputStream(file, aad, expectedTotal, size - TRAILER_BYTES)
            }
        } catch (failure: Exception) {
            recordReadFailure(failure)
            null
        }
    }

    /** Reads the whole decrypted content (small documents: indexes, records, metas). */
    fun readAll(file: File, aad: String): ByteArray? = try {
        openRead(file, aad)?.use { it.readBytes() }
    } catch (failure: Exception) {
        recordReadFailure(failure)
        null
    }

    /**
     * Copies [file] into a decrypted private temp file (large binary objects the
     * viewers stream), or null when absent/tampered. A mid-stream integrity
     * failure deletes the partial temp file — a truncated "success" is never
     * handed to a media decoder.
     */
    fun decryptToTemp(file: File, aad: String, prefix: String, suffix: String): File? = try {
        val temp = File.createTempFile(prefix, suffix)
        try {
            openRead(file, aad)?.let { input ->
                try {
                    temp.outputStream().use { output -> input.copyTo(output) }
                } finally {
                    input.close()
                }
                temp
            } ?: temp.also { it.delete() }.let { null }
        } catch (failure: Exception) {
            temp.delete()
            recordReadFailure(failure)
            null
        }
    } catch (_: Exception) {
        null
    }

    /** Stream-level integrity failure — never swallowed into a truncated read. */
    internal class ObjectIntegrityException(message: String) : java.io.IOException(message)

    /** Streaming decoder over the v3 block format (index-bound blocks + trailer). */
    private class BlockDecryptingInputStream(
        private val file: File,
        private val aad: String,
        private val expectedTotal: Long,
        private val blockRegionEnd: Long
    ) : InputStream() {
        private val raw = FileInputStream(file)
        private var position = MAGIC.size.toLong()
        private var current: ByteArrayInputStream? = null
        private var exhausted = false
        private var blockIndex = 0
        private var plaintextBytes = 0L

        init {
            // The underlying stream starts at byte 0 — SKIP the magic so the first
            // block record (not the header) is what nextBlock parses. The f6e4053
            // matrix caught this exact class of bug: the magic bytes were read as
            // the first IV/length and every object failed with an implausible
            // block length right after a successful commit.
            var skipped = 0L
            while (skipped < MAGIC.size) {
                val n = raw.skip(MAGIC.size - skipped)
                if (n <= 0) throw ObjectIntegrityException("Could not position the reader past the header")
                skipped += n
            }
        }

        private fun nextBlock(): ByteArray? {
            if (position >= blockRegionEnd) return null // clean end of the block region
            val remaining = blockRegionEnd - position
            if (remaining < IV_BYTES + LENGTH_BYTES + 16) {
                throw ObjectIntegrityException("Block region truncated: $remaining bytes left before the trailer")
            }
            val iv = ByteArray(IV_BYTES)
            if (readFully(raw, iv) == null) throw ObjectIntegrityException("Block region ended mid-IV")
            position += IV_BYTES
            val lengthBytes = ByteArray(LENGTH_BYTES)
            if (readFully(raw, lengthBytes) == null) throw ObjectIntegrityException("Block region ended mid-length")
            position += LENGTH_BYTES
            val length = bigEndianLength(lengthBytes)
            if (length < 16 || length > MAX_BLOCK_PLAINTEXT + 16 + 1024) {
                throw ObjectIntegrityException("Implausible block ciphertext length $length")
            }
            if (blockRegionEnd - position < length) {
                throw ObjectIntegrityException("Block ciphertext overruns the block region (length $length)")
            }
            val ciphertext = ByteArray(length)
            if (readFully(raw, ciphertext) == null) throw ObjectIntegrityException("Block region ended mid-ciphertext")
            position += length
            val plaintext = try {
                decryptBlock(iv, ciphertext, blockAad(aad, blockIndex))
            } catch (failure: Exception) {
                throw ObjectIntegrityException("Block $blockIndex failed authentication: ${failure.javaClass.simpleName}: ${failure.message}")
            }
            blockIndex += 1
            plaintextBytes += plaintext.size
            if (plaintextBytes > expectedTotal) {
                throw ObjectIntegrityException("Decoded $plaintextBytes bytes but the trailer bound the object at $expectedTotal")
            }
            if (position == blockRegionEnd && plaintextBytes != expectedTotal) {
                throw ObjectIntegrityException("Truncated object: decoded $plaintextBytes bytes but the trailer bound the object at $expectedTotal")
            }
            return plaintext
        }

        override fun read(): Int {
            val block = ensureBlock() ?: return -1
            return block.read()
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len <= 0) return 0
            val block = ensureBlock() ?: return -1
            return block.read(b, off, len)
        }

        override fun close() {
            runCatching { raw.close() }
        }

        private fun ensureBlock(): ByteArrayInputStream? {
            current?.let { if (it.available() > 0) return it }
            if (exhausted) return null
            val block = nextBlock() ?: run {
                exhausted = true
                return null
            }
            val stream = ByteArrayInputStream(block)
            current = stream
            return stream
        }
    }

    private fun readFully(input: InputStream, target: ByteArray): ByteArray? {
        var read = 0
        while (read < target.size) {
            val got = input.read(target, read, target.size - read)
            if (got < 0) return null
            read += got
        }
        return target
    }

    private fun intToBigEndianLength(value: Int): ByteArray = byteArrayOf(
        (value ushr 24).toByte(),
        (value ushr 16).toByte(),
        (value ushr 8).toByte(),
        value.toByte()
    )

    private fun bigEndianLength(bytes: ByteArray): Int =
        ((bytes[0].toInt() and 0xFF) shl 24) or
            ((bytes[1].toInt() and 0xFF) shl 16) or
            ((bytes[2].toInt() and 0xFF) shl 8) or
            (bytes[3].toInt() and 0xFF)

    /** Best-effort durability sync of one staged file. */
    private fun fsync(file: File) {
        runCatching { java.io.RandomAccessFile(file, "rw").use { it.fd.sync() } }
    }

    /** Best-effort parent-directory fsync so the publish rename survives power loss. */
    private fun syncDirectory(directory: File?) {
        if (directory == null) return
        runCatching {
            val fd = android.system.Os.open(directory.absolutePath, android.system.OsConstants.O_RDONLY, 0)
            try {
                android.system.Os.fsync(fd)
            } finally {
                android.system.Os.close(fd)
            }
        }
    }
}
