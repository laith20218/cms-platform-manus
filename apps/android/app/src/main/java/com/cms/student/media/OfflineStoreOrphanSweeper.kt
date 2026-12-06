package com.cms.student.media

import com.cms.student.security.KeystoreSecureFile
import java.io.File

/**
 * F5 remediation (audit H5) — the startup orphan sweeper for every offline store.
 *
 * The encrypted stores publish atomically (staged `.tmp` → rename, with the
 * previous object set aside as `.aside`); the chunk store stages under
 * `.tmp-<episodeId>/` and moves the previous episode to `.aside-<episodeId>/`.
 * A process death inside those windows leaves exactly three kinds of orphan:
 *
 *  1. a stale staged `X.tmp` / `.tmp-<episodeId>/` — garbage, deleted;
 *  2. an aside copy `X.aside` / `.aside-<episodeId>/` whose FINAL is missing —
 *     the crash landed between "old set aside" and "new published": the aside
 *     IS the previous good object, so it is RESTORED to the final name;
 *  3. an aside copy whose final EXISTS — the publish completed and only the
 *     cleanup died: the aside is deleted.
 *
 * Pre-fix, window (2) was unrecoverable for the media/package stores (their
 * delete-then-rename had already destroyed the old object) and no store had a
 * sweep at all — leftovers accumulated forever. Pure JVM (java.io only), so the
 * semantics are unit-testable; CmsApplication runs it once at startup on a
 * background thread.
 */
object OfflineStoreOrphanSweeper {

    /**
     * Review finding 10: a .tmp created AFTER the sweep's listFiles() snapshot
     * belongs to a LIVE transfer (the sweep races the first downloads of a fresh
     * process) — deleting it would fail an innocent download. Staging artifacts
     * younger than the grace window are left for the NEXT startup; anything the
     * PREVIOUS process left behind is necessarily older than the window.
     */
    internal val stagingGraceMillis: Long = 60_000

    private fun isOldEnoughToDelete(entry: File): Boolean =
        System.currentTimeMillis() - entry.lastModified() >= stagingGraceMillis

    /** Sweeps one atomic-publish directory (offline envelopes, media cache objects + index). */
    fun sweepAtomicPublishDirectory(directory: File) {
        val entries = runCatching { directory.listFiles() }.getOrNull() ?: return
        for (entry in entries) {
            when {
                entry.name.endsWith(KeystoreSecureFile.TMP_SUFFIX) ->
                    if (isOldEnoughToDelete(entry)) {
                        runCatching { entry.delete() } // staged garbage — never published
                    }

                entry.name.endsWith(KeystoreSecureFile.ASIDE_SUFFIX) -> {
                    val finalFile = File(directory, entry.name.removeSuffix(KeystoreSecureFile.ASIDE_SUFFIX))
                    if (finalFile.exists()) {
                        runCatching { entry.delete() } // publish completed; only the cleanup died
                    } else {
                        runCatching { entry.renameTo(finalFile) } // crash inside the window — restore the previous good object
                    }
                }
            }
        }
    }

    /** Sweeps the chunk store root (`.tmp-<id>` staging dirs and `.aside-<id>` dirs). */
    fun sweepChunkStoreRoot(root: File) {
        val entries = runCatching { root.listFiles() }.getOrNull() ?: return
        for (entry in entries) {
            when {
                entry.name.startsWith(".tmp-") ->
                    if (isOldEnoughToDelete(entry)) {
                        runCatching { entry.deleteRecursively() } // staged chunks of a dead transfer
                    }

                entry.name.startsWith(".aside-") -> {
                    val episodeId = entry.name.removePrefix(".aside-")
                    val finalDir = File(root, episodeId)
                    if (finalDir.exists()) {
                        runCatching { entry.deleteRecursively() }
                    } else {
                        runCatching { entry.renameTo(finalDir) } // restore the previous good episode
                    }
                }
            }
        }
    }
}
