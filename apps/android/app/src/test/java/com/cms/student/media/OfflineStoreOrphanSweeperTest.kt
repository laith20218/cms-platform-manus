package com.cms.student.media

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * F5 remediation (audit H5) — the startup orphan sweeper.
 *
 * Simulates every crash window of the atomic-publish protocol and asserts the
 * sweep restores/drops the right bytes: a stale `.tmp` is garbage; an `.aside`
 * whose final is MISSING is the previous good object and is restored; an
 * `.aside` whose final exists is leftover cleanup and is deleted. The chunk
 * root's `.tmp-<id>` / `.aside-<id>` directories follow the same contract.
 */
class OfflineStoreOrphanSweeperTest {

    @get:Rule
    val folder = TemporaryFolder()

    private fun file(dir: File, name: String, content: String = name): File =
        File(dir, name).apply {
            writeText(content)
            // The sweeper's grace window skips artifacts younger than 60 s (live
            // in-flight staging): age every fixture past it.
            setLastModified(System.currentTimeMillis() - 120_000)
        }

    @Test
    fun `a stale staged tmp file is deleted`() {
        val dir = folder.newFolder()
        file(dir, "pkg.bin", "published")
        file(dir, "pkg.bin.tmp", "staged garbage")
        OfflineStoreOrphanSweeper.sweepAtomicPublishDirectory(dir)
        assertTrue(File(dir, "pkg.bin").exists())
        assertFalse(File(dir, "pkg.bin.tmp").exists())
    }

    @Test
    fun `an aside copy whose final is missing is restored - the crash landed inside the publish window`() {
        // The pre-fix delete-then-rename destroyed the old object here. With
        // aside-then-rename + this sweep the PREVIOUS GOOD OBJECT survives.
        val dir = folder.newFolder()
        file(dir, "pkg.bin.aside", "the previous good object")
        file(dir, "pkg.bin.tmp", "the staged new object that never published")
        OfflineStoreOrphanSweeper.sweepAtomicPublishDirectory(dir)
        assertTrue(File(dir, "pkg.bin").exists())
        assertTrue("the aside copy was restored to the final name", File(dir, "pkg.bin").readText() == "the previous good object")
        assertFalse(File(dir, "pkg.bin.aside").exists())
        assertFalse(File(dir, "pkg.bin.tmp").exists())
    }

    @Test
    fun `an aside copy whose final exists is leftover cleanup - deleted`() {
        val dir = folder.newFolder()
        file(dir, "pkg.bin", "the newly published object")
        file(dir, "pkg.bin.aside", "the superseded object")
        OfflineStoreOrphanSweeper.sweepAtomicPublishDirectory(dir)
        assertTrue(File(dir, "pkg.bin").readText() == "the newly published object")
        assertFalse(File(dir, "pkg.bin.aside").exists())
    }

    @Test
    fun `the media index files follow the same contract`() {
        val dir = folder.newFolder()
        file(dir, "index.json", "{}")
        file(dir, "index.json.tmp", "staged")
        OfflineStoreOrphanSweeper.sweepAtomicPublishDirectory(dir)
        assertTrue(File(dir, "index.json").exists())
        assertFalse(File(dir, "index.json.tmp").exists())
    }

    @Test
    fun `the chunk root - a stale tmp staging dir is deleted and a missing final is restored from its aside`() {
        val root = folder.newFolder()
        val tmp = agedDir(root, ".tmp-11111111-2222-4333-8444-555555555555") { File(it, "chunk-0.bin").writeText("staged chunk") }
        val aside = agedDir(root, ".aside-22222222-3333-4444-8555-666666666666") { File(it, "chunk-0.bin").writeText("the previous good episode") }
        val published = agedDir(root, "33333333-4444-5555-8666-777777777777") { File(it, "chunk-0.bin").writeText("published") }
        val staleAside = agedDir(root, ".aside-33333333-4444-5555-8666-777777777777") { File(it, "chunk-0.bin").writeText("superseded") }

        OfflineStoreOrphanSweeper.sweepChunkStoreRoot(root)

        assertFalse(tmp.exists())
        assertTrue(File(root, "22222222-3333-4444-8555-666666666666/chunk-0.bin").readText() == "the previous good episode")
        assertFalse(aside.exists())
        assertTrue(File(published, "chunk-0.bin").readText() == "published")
        assertFalse(staleAside.exists())
    }

    private fun agedDir(root: File, name: String, fill: (File) -> Unit = {}): File =
        File(root, name).apply {
            mkdirs()
            fill(this)
            // Age AFTER filling: writing into the directory refreshes its mtime.
            setLastModified(System.currentTimeMillis() - 120_000)
        }

    @Test
    fun `a young staging artifact is left alone - it may belong to a live transfer`() {
        val dir = folder.newFolder()
        val young = file(dir, "pkg.bin.tmp").apply { setLastModified(System.currentTimeMillis()) }
        OfflineStoreOrphanSweeper.sweepAtomicPublishDirectory(dir)
        assertTrue("inside the grace window the staged file is NOT deleted", young.exists())
    }

    @Test
    fun `an absent directory is a no-op, never a crash`() {
        OfflineStoreOrphanSweeper.sweepAtomicPublishDirectory(File(folder.root, "does-not-exist"))
        OfflineStoreOrphanSweeper.sweepChunkStoreRoot(File(folder.root, "does-not-exist"))
    }
}
