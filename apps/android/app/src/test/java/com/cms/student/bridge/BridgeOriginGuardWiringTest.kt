package com.cms.student.bridge

import com.cms.student.session.TokenSeal
import com.cms.student.shell.BridgeCurrentUrlHolder
import com.cms.student.shell.ShellUrlPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * JVM wiring tests for the JavaBridge-thread URL fix (ShellActivity +
 * OfflineExamWebActivity now feed a [BridgeCurrentUrlHolder] from
 * WebViewHost.onPageStarted and the bridges read the holder instead of
 * `webView.url`).
 *
 * What these tests pin, WITHOUT any Android type (the project does not use
 * Robolectric):
 *  1. the PRODUCTION wiring shape — `currentUrl = { holder.current() }` — is
 *     safe to call from a BACKGROUND thread (the JavaBridge dispatch thread):
 *     it reads only the AtomicReference holder, never a UI-thread-only
 *     WebView property, so `hasNativeShell()` can no longer end in a Java
 *     exception on that thread;
 *  2. the honest origin-guard answers across the holder lifecycle: empty
 *     (fresh screen, before the first onPageStarted) → denied; allowed main
 *     frame → allowed; foreign/blank holder value → denied; cleared (post
 *     destroy) → denied — a stale URL never becomes an access grant;
 *  3. navigation semantics: a URL the [ShellUrlPolicy] rejects never starts a
 *     page load, so it never reaches the holder via onPageStarted — the
 *     holder keeps the last ALLOWED url and the guard behaves exactly like the
 *     pre-fix `webView.url` snapshot did (same policy, different thread).
 *
 * The connected BridgeCurrentUrlInstrumentationTest adds the real-WebView
 * evidence (onPageStarted → holder, and a page-script hasNativeShell() call
 * dispatched on the actual JavaBridge thread).
 */
class BridgeOriginGuardWiringTest {

    private val policy = ShellUrlPolicy.fromBaseUrl("https://app.cms.example.com")
        ?: error("fixture base URL must be usable")
    private val allowedUrl = "https://app.cms.example.com/study?tab=bank"
    private val foreignUrl = "https://evil.example.com/dashboard"

    /** The production fakes mirror CmsJsBridgeTest's minimal surfaces. */
    private val bridge: CmsJsBridge
    private val examBridge: OfflineExamBridge
    private val holder = BridgeCurrentUrlHolder()

    init {
        bridge = CmsJsBridge(
            urlPolicy = policy,
            currentUrl = { holder.current() },
            installationId = { "11111111-1111-1111-1111-111111111111" },
            appVersion = { "0.2.0" },
            cacheApi = object : CmsNativeCacheApi {
                override fun listCached(): String = "[]"
                override fun ensureLocal(contentId: String, type: String?, hintsJson: String?): String = "[]"
                override fun openLocal(contentId: String): String = "opened"
                override fun cacheStatus(contentId: String): String = "ready"
                override fun cancelDownload(contentId: String): String = "canceled"
                override fun removeCached(contentId: String): String = "removed"
                override fun clearCache(): String = "cleared"
            },
            packageApi = object : OfflinePackageBridgeSurface {
                override fun listOfflinePackages(): String = "[]"
                override fun downloadOfflinePackage(requestJson: String?): String = "queued"
                override fun offlinePackageRequestStatus(requestJson: String?): String = "absent"
                override fun offlinePackageStatus(packageId: String?): String = "ready"
                override fun removeOfflinePackage(packageId: String?): String = "removed"
                override fun removeOfflinePackageConfirmed(packageId: String?): String = "removed"
                override fun openOfflineExam(packageId: String?): String = "opening"
                override fun listOfflineAdminRevocations(): String = "[]"
            },
            courseApi = object : OfflineCourseBridgeSurface {
                override fun listOfflineCourseEpisodes(): String = "[]"
                override fun ensureCourseEpisodeLocal(episodeJson: String?): String = "queued"
                override fun courseEpisodeStatus(episodeId: String?): String = "ready"
                override fun removeOfflineCourseEpisode(episodeId: String?): String = "removed"
                override fun openOfflineCourseEpisode(episodeId: String?): String = "opening"
            },
            tokenSeal = object : TokenSeal {
                override fun seal(plaintext: String): String? = "v1:$plaintext"
                override fun unseal(sealed: String): String? = sealed.removePrefix("v1:").takeIf { sealed.startsWith("v1:") }
            },
            webSessionEnd = object : WebSessionEndApi {
                override fun onWebSessionEnded(): String = "wiped"
            }
        )
        examBridge = OfflineExamBridge(
            currentUrl = { holder.current() },
            urlPolicy = policy,
            payloadProvider = { ExamPayloadState.Loading },
            answerCapture = { _, _, _ -> true },
            submitRequest = {},
            syncStatus = { "idle" },
            structuredAnswerCapture = { _, _, _ -> true },
            syncAck = { "[]" }
        )
    }

    // =====================================================================
    // 1 — JavaBridge-thread safety of the production wiring
    // =====================================================================

    @Test
    fun `hasNativeShell from the javaBridge thread reads the holder without touching a webview`() {
        holder.update(allowedUrl)
        val answers = java.util.concurrent.CopyOnWriteArraySet<Boolean>()
        callOnBackgroundThreads(8, 500) { answers.add(bridge.hasNativeShell()) }
        assertTrue("must answer true from background threads", answers.all { it })
    }

    @Test
    fun `every bridge method answers when called off the ui thread`() {
        holder.update(allowedUrl)
        callOnBackgroundThreads(4, 200) {
            assertTrue(bridge.hasNativeShell())
            assertEquals("android", bridge.getPlatform())
            assertEquals("0.2.0", bridge.getAppVersion())
            assertEquals("11111111-1111-1111-1111-111111111111", bridge.getInstallationId())
            assertTrue(bridge.listCached().isNotEmpty())
            assertTrue(examBridge.getOfflineExamPayload().contains("loading"))
            assertEquals("idle", examBridge.getOfflineExamSyncStatus())
        }
    }

    // =====================================================================
    // 2 — honest origin-guard answers across the holder lifecycle
    // =====================================================================

    @Test
    fun `fresh screen before first load answers denied`() {
        callOnBackgroundThreads(1, 1) {
            assertFalse(bridge.hasNativeShell())
            assertFalse(bridge.isOriginAllowed())
            assertTrue(examBridge.getOfflineExamPayload().contains("denied_origin"))
        }
    }

    @Test
    fun `foreign holder value answers denied`() {
        holder.update(foreignUrl)
        callOnBackgroundThreads(1, 1) { assertFalse(bridge.hasNativeShell()) }
    }

    @Test
    fun `cleared holder after destroy answers denied so a stale url is never an access grant`() {
        holder.update(allowedUrl)
        callOnBackgroundThreads(1, 1) { assertTrue(bridge.hasNativeShell()) }
        holder.clear()
        callOnBackgroundThreads(1, 1) {
            assertFalse(bridge.hasNativeShell())
            assertFalse(examBridge.isOriginAllowed())
        }
    }

    // =====================================================================
    // 3 — navigation semantics (allowed vs rejected urls)
    // =====================================================================

    @Test
    fun `rejected navigation never reaches the holder and keeps the last allowed snapshot`() {
        holder.update(allowedUrl)
        // The WebViewClient blocks any url the policy rejects BEFORE a load
        // starts, so onPageStarted (the only holder writer) never sees it.
        assertFalse("policy must reject the foreign url", policy.isAllowed(foreignUrl))
        assertTrue("policy must allow the student web origin", policy.isAllowed(allowedUrl))
        // The holder therefore still carries the last allowed url — same
        // snapshot semantics webView.url had, now thread-safe.
        assertEquals(allowedUrl, holder.current())
        callOnBackgroundThreads(1, 1) { assertTrue(bridge.hasNativeShell()) }
    }

    @Test
    fun `allowed navigation publishes the url to the holder and the guard follows it`() {
        val secondAllowed = "https://app.cms.example.com/library?subjectId=55555555-5555-5555-5555-555555555555"
        holder.update(allowedUrl)
        // onPageStarted for an ALLOWED navigation rewrites the snapshot.
        holder.update(secondAllowed)
        assertEquals(secondAllowed, holder.current())
        callOnBackgroundThreads(1, 1) { assertTrue(bridge.hasNativeShell()) }
    }

    // =====================================================================
    // helpers
    // =====================================================================

    /** Runs [block] on real background threads — the JavaBridge dispatch stand-in. */
    private fun callOnBackgroundThreads(threads: Int, iterations: Int, block: () -> Unit) {
        val pool: ExecutorService = Executors.newFixedThreadPool(threads)
        val failures = AtomicInteger(0)
        try {
            repeat(threads) {
                pool.execute {
                    runCatching {
                        repeat(iterations) { block() }
                    }.onFailure { failures.incrementAndGet() }
                }
            }
            pool.shutdown()
            assertTrue("background calls timed out", pool.awaitTermination(20, TimeUnit.SECONDS))
            assertEquals("a background bridge call threw", 0, failures.get())
        } finally {
            pool.shutdownNow()
        }
    }
}
