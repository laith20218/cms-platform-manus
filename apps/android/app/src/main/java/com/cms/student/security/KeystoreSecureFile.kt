package com.cms.student.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import javax.crypto.Cipher
import javax.crypto.CipherInputStream
import javax.crypto.CipherOutputStream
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
 * never round-tripped on ANY device (the connected tests were red since they
 * were introduced; production swallowed the failures behind runCatching).
 *
 * This engine keeps Android Keystore at-rest encryption but binds an EXPLICIT,
 * path-independent AAD (chosen by each store, e.g.
 * "cms-offline-envelope-v1:<packageId>"), which makes the tmp-then-rename
 * publish discipline sound again:
 *
 *  - [openWriter] stages `file.tmp` (random IV, AES-256-GCM);
 *  - [SecureWriter.commit] fsyncs the file + parent directory, then atomically
 *    renames — a crash mid-write leaves only a leftover tmp; the previous good
 *    object survives until the rename lands;
 *  - [SecureWriter.abort] deletes the staged tmp and the previous object stays;
 *  - [openRead]/[readAll] decrypt with the same AAD; any tamper or mismatch
 *    fails closed (null), never a throw.
 *
 * On-disk format (v1): 16-byte magic `CMSSECF1` + 12-byte IV + AES-256-GCM
 * ciphertext+tag. The AES-256 key lives in the Android Keystore (never
 * exported); per-file independence comes from the random IV + the caller's AAD.
 *
 * Migration note: there is no legacy data to migrate — the previous
 * path-bound-AAD stores could never be read back at all (read-after-rename
 * always failed GCM verification), so no deployed device holds readable records
 * in that format.
 */
object KeystoreSecureFile {

    private const val KEYSTORE = "AndroidKeyStore"
    private const val KEY_ALIAS = "cms.secure.files.aes256"
    private val MAGIC = byteArrayOf(0x43, 0x4D, 0x53, 0x53, 0x45, 0x43, 0x46, 0x31) // "CMSSECF1"
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128

    @Volatile private var cachedKey: SecretKey? = null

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

    private fun cipher(mode: Int, iv: ByteArray): Cipher =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, key(), javax.crypto.spec.GCMParameterSpec(TAG_BITS, iv))
        }

    /**
     * A staged secure write into `file.tmp` — EXPLICIT commit/abort semantics:
     * the caller streams into [stream] and decides. [commit] is the only way the
     * object becomes visible at [file]; [abort] (or a crash) leaves the previous
     * object untouched.
     */
    class SecureWriter internal constructor(
        private val file: File,
        private val temporary: File,
        stream: OutputStream
    ) {
        val stream: OutputStream = stream
        private var finished = false

        /** fsync + atomic publish; true only when the new object landed durably. */
        fun commit(): Boolean = try {
            stream.flush()
            stream.close()
            fsync(temporary)
            syncDirectory(file.parentFile)
            if (file.exists() && !file.delete()) {
                temporary.delete()
                false
            } else if (!temporary.renameTo(file)) {
                temporary.delete()
                false
            } else {
                finished = true
                true
            }
        } catch (_: Exception) {
            runCatching { stream.close() }
            runCatching { temporary.delete() }
            false
        }

        /** Discard the staged partial object; the previous object (if any) survives. */
        fun abort() {
            if (finished) return
            runCatching { stream.close() }
            runCatching { temporary.delete() }
            finished = true
        }
    }

    /**
     * Opens a staged secure writer for [file] (AAD [aad]). Null when the staging
     * file cannot be prepared — never throws.
     */
    fun openWriter(file: File, aad: String): SecureWriter? = try {
        val temporary = File(file.parentFile, "${file.name}.tmp")
        temporary.delete()
        val iv = ByteArray(IV_BYTES).also { java.security.SecureRandom().nextBytes(it) }
        val encryptor = cipher(Cipher.ENCRYPT_MODE, iv).apply { updateAAD(aad.toByteArray(Charsets.UTF_8)) }
        val raw = FileOutputStream(temporary)
        raw.write(MAGIC)
        raw.write(iv)
        raw.flush()
        SecureWriter(file, temporary, CipherOutputStream(raw, encryptor))
    } catch (_: Exception) {
        runCatching { File(file.parentFile, "${file.name}.tmp").delete() }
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
        } catch (_: Exception) {
            writer.abort()
            false
        }
    }

    /** Opens a decrypting stream over [file] (AAD-bound), or null when absent/tampered/legacy-garbage. */
    fun openRead(file: File, aad: String): InputStream? {
        return try {
            if (!file.exists()) return null
            val raw = FileInputStream(file)
            val header = ByteArray(MAGIC.size + IV_BYTES)
            var read = 0
            while (read < header.size) {
                val got = raw.read(header, read, header.size - read)
                if (got < 0) {
                    raw.close()
                    return null
                }
                read += got
            }
            if (!MAGIC.contentEquals(header.copyOfRange(0, MAGIC.size))) {
                raw.close()
                return null
            }
            val iv = header.copyOfRange(MAGIC.size, header.size)
            val decryptor = cipher(Cipher.DECRYPT_MODE, iv).apply { updateAAD(aad.toByteArray(Charsets.UTF_8)) }
            CipherInputStream(raw, decryptor)
        } catch (_: Exception) {
            null
        }
    }

    /** Reads the whole decrypted content (small documents: indexes, records, metas). */
    fun readAll(file: File, aad: String): ByteArray? = try {
        openRead(file, aad)?.use { it.readBytes() }
    } catch (_: Exception) {
        null
    }

    /**
     * Copies [file] into a decrypted private temp file (large binary objects the
     * viewers stream), or null when absent/tampered.
     */
    fun decryptToTemp(file: File, aad: String, prefix: String, suffix: String): File? = try {
        openRead(file, aad)?.let { input ->
            File.createTempFile(prefix, suffix).let { temp ->
                temp.outputStream().use { output -> input.copyTo(output) }
                input.close()
                temp
            }
        }
    } catch (_: Exception) {
        null
    }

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
