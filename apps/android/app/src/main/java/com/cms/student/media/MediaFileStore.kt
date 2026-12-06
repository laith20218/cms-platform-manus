package com.cms.student.media

import android.content.Context
import com.cms.student.security.KeystoreSecureFile
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream

/**
 * F10 (recon fix, 2026-12) — EXPLICIT download-output contract: a transfer owns
 * its target and must [MediaDownloadOutput.commit] ONLY after the full transfer
 * succeeded, or [MediaDownloadOutput.abort] to discard the partial object. The
 * pre-fix interface handed out a bare OutputStream whose close() published —
 * so a transfer that failed mid-stream (network error, cancel) still renamed its
 * PARTIAL object over the previous good one.
 */
interface MediaDownloadOutput {
    /** The staging stream the transfer writes into (nothing is published yet). */
    val stream: OutputStream

    /** Publishes the staged object atomically; true only when it landed durably. */
    fun commit(): Boolean

    /** Discards the staged partial object; the previous object (if any) survives. */
    fun abort()
}

/**
 * Seam for the encrypted object store. Production uses [EncryptedMediaFileStore]
 * (Android Keystore AES-256-GCM via KeystoreSecureFile — path-independent AAD,
 * staged tmp + atomic publish); JVM tests use [PlainMediaFileStore] over a temp
 * directory (same commit/abort contract). The service only ever sees streams.
 */
interface MediaFileStore {
    /** Opens a staged download target; the transfer commits or aborts it. */
    fun openOutput(contentId: String): MediaDownloadOutput

    /** Opens the object's decrypted input stream, or null when the object is absent. */
    fun openInput(contentId: String): InputStream?

    /** Reads the whole decrypted object into memory (small kinds: images, text/HTML lessons). */
    fun readBytes(contentId: String): ByteArray? =
        openInput(contentId)?.use { it.readBytes() }?.takeIf { it.isNotEmpty() }

    /** Decrypts into a private temp file (PDF/audio/video openers). */
    fun openDecryptedTemp(contentId: String): File? =
        openInput(contentId)?.use { input ->
            File.createTempFile("cms-media-$contentId", ".bin").let { temp ->
                FileOutputStream(temp).use { output -> input.copyTo(output) }
                temp
            }
        }

    fun delete(contentId: String): Boolean

    fun deleteAll(): Int

    fun exists(contentId: String): Boolean
}

/**
 * Plain (unencrypted) file store for JVM tests and local fakes — NEVER wired in
 * production Android builds ([EncryptedMediaFileStore] is the production impl; G6
 * forbids plaintext media caches on the device). It implements the SAME
 * commit/abort contract so service-level tests pin the real semantics.
 */
class PlainMediaFileStore(private val directory: File) : MediaFileStore {
    init { directory.mkdirs() }

    private fun target(contentId: String): File = File(directory, "$contentId.bin")

    override fun openOutput(contentId: String): MediaDownloadOutput {
        val temporary = File(directory, "$contentId.bin.tmp")
        return object : MediaDownloadOutput {
            override val stream: OutputStream = FileOutputStream(temporary)
            private var finished = false

            override fun commit(): Boolean {
                return try {
                    stream.flush()
                    stream.close()
                    val final = target(contentId)
                    if (final.exists() && !final.delete()) {
                        temporary.delete()
                        false
                    } else if (!temporary.renameTo(final)) {
                        temporary.delete()
                        false
                    } else {
                        finished = true
                        true
                    }
                } catch (_: Exception) {
                    runCatching { stream.close() }
                    temporary.delete()
                    false
                }
            }

            override fun abort() {
                if (finished) return
                runCatching { stream.close() }
                runCatching { temporary.delete() }
                finished = true
            }
        }
    }

    override fun openInput(contentId: String): InputStream? {
        val file = target(contentId)
        return if (file.exists()) FileInputStream(file) else null
    }

    override fun delete(contentId: String): Boolean {
        var removed = false
        File(directory, "$contentId.bin.tmp").let { if (it.exists() && it.delete()) removed = true }
        if (target(contentId).delete()) removed = true
        return removed
    }

    override fun deleteAll(): Int {
        var removed = 0
        directory.listFiles()?.forEach { if (it.isFile && it.delete()) removed++ }
        return removed
    }

    override fun exists(contentId: String): Boolean = target(contentId).exists()
}

/**
 * Batch 4 production object store — Android Keystore AES-256-GCM
 * (KeystoreSecureFile) with a path-independent AAD
 * ("cms-media-v1:<contentId>"). Objects land in the app-private
 * `filesDir/media-cache` directory ENCRYPTED at rest (G6: no plaintext media
 * cache in app-accessible paths); writes are staged (tmp) and published
 * ATOMICALLY only on an explicit commit — a failed or canceled transfer can
 * never destroy the previous good object (F10).
 *
 * F10 root-cause note: this store previously used androidx security-crypto's
 * EncryptedFile, which binds the ABSOLUTE FILE PATH into the AEAD associated
 * data — its tmp-then-rename publish discipline meant every read failed GCM
 * verification after the rename (diagnosed on the CI emulator matrix; the
 * connected tests had been red since the store was introduced).
 */
class EncryptedMediaFileStore(context: Context) : MediaFileStore {

    private val appContext = context.applicationContext
    private val directory = File(appContext.filesDir, "media-cache").apply { mkdirs() }

    private fun target(contentId: String): File = File(directory, "$contentId.bin")
    private fun aad(contentId: String): String = "cms-media-v1:$contentId"

    override fun openOutput(contentId: String): MediaDownloadOutput {
        val writer = KeystoreSecureFile.openWriter(target(contentId), aad(contentId))
            ?: throw IllegalStateException("Unable to stage the encrypted media object")
        return object : MediaDownloadOutput {
            override val stream: OutputStream = writer.stream
            override fun commit(): Boolean = writer.commit()
            override fun abort() = writer.abort()
        }
    }

    override fun openInput(contentId: String): InputStream? =
        KeystoreSecureFile.openRead(target(contentId), aad(contentId))

    override fun openDecryptedTemp(contentId: String): File? =
        KeystoreSecureFile.decryptToTemp(target(contentId), aad(contentId), "cms-media-$contentId", ".bin")

    override fun delete(contentId: String): Boolean {
        var removed = false
        File(directory, "$contentId.bin.tmp").let { if (it.exists() && it.delete()) removed = true }
        if (target(contentId).exists() && target(contentId).delete()) removed = true
        return removed
    }

    override fun deleteAll(): Int {
        var removed = 0
        directory.listFiles()?.forEach { file ->
            if (file.isFile && file.delete()) removed++
        }
        return removed
    }

    override fun exists(contentId: String): Boolean = target(contentId).exists()
}

/**
 * Index document at rest — the same Keystore AES-256-GCM engine, one object
 * (`index.json`) holding the serialized [CacheIndex]. Encrypting the index (not
 * just SharedPreferences) matters: `lastConfirmedAt` drives the offline-open
 * entitlement window, and an attacker-editable index would extend offline
 * access; AES-GCM gives confidentiality + integrity. The index is written with
 * the staged-commit discipline (F10): a crash mid-write leaves the previous
 * good index in place.
 */
class EncryptedMediaCachePersistence(context: Context) : MediaCachePersistence {

    private val appContext = context.applicationContext
    private val directory = File(appContext.filesDir, "media-cache").apply { mkdirs() }

    private fun target(): File = File(directory, "index.json")

    override fun load(): String? =
        KeystoreSecureFile.readAll(target(), AAD)?.toString(Charsets.UTF_8)

    override fun save(document: String) {
        val published = KeystoreSecureFile.atomicWrite(target(), AAD) { output ->
            output.write(document.toByteArray(Charsets.UTF_8))
        }
        if (!published) throw IllegalStateException("Encrypted media index persistence failed")
    }

    private companion object {
        const val AAD = "cms-media-index-v1"
    }
}
