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
        File(dir, name).apply { writeText(content) }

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
        val tmp = File(root, ".tmp-11111111-2222-4333-8444-555555555555").apply { mkdirs() }
        File(tmp, "chunk-0.bin").writeText("staged chunk")
        val aside = File(root, ".aside-22222222-3333-4444-8555-666666666666").apply { mkdirs() }
        File(aside, "chunk-0.bin").writeText("the previous good episode")
        val published = File(root, "33333333-4444-5555-8666-777777777777").apply { mkdirs() }
        File(published, "chunk-0.bin").writeText("published")
        val staleAside = File(root, ".aside-33333333-4444-5555-8666-777777777777").apply { mkdirs() }
        File(staleAside, "chunk-0.bin").writeText("superseded")

        OfflineStoreOrphanSweeper.sweepChunkStoreRoot(root)

        assertFalse(tmp.exists())
        assertTrue(File(root, "22222222-3333-4444-8555-666666666666/chunk-0.bin").readText() == "the previous good episode")
        assertFalse(aside.exists())
        assertTrue(File(published, "chunk-0.bin").readText() == "published")
        assertFalse(staleAside.exists())
    }

    @Test
    fun `an absent directory is a no-op, never a crash`() {
        OfflineStoreOrphanSweeper.sweepAtomicPublishDirectory(File(folder.root, "does-not-exist"))
        OfflineStoreOrphanSweeper.sweepChunkStoreRoot(File(folder.root, "does-not-exist"))
    }
}
