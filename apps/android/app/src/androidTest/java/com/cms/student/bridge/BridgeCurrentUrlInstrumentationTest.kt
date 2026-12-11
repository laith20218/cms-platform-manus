package com.cms.student.bridge

import android.webkit.WebView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.cms.student.MainActivity
import com.cms.student.session.TokenSeal
import com.cms.student.shell.BridgeCurrentUrlHolder
import com.cms.student.shell.ShellUrlPolicy
import com.cms.student.shell.WebViewHost
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Connected evidence for the JavaBridge-thread URL fix (the observed crash:
 * `window.CmsNative.hasNativeShell()` ended in a Java exception because the
 * bridge read `webView.url` — a UI-thread-only API — from the WebView's
 * JavaBridge dispatch thread).
 *
 * What this proves ON A DEVICE/EMULATOR (the JVM suite cannot):
 *  1. the [WebViewHost] `onPageStarted` callback really fires on a live
 *     WebView and publishes the main-frame URL into the
 *     [BridgeCurrentUrlHolder] (exercised with a data: URL — the callback
 *     carries whatever the main frame started loading, the policy decides);
 *  2. a REAL page-script `window.CmsNative.hasNativeShell()` call — dispatched
 *     by WebView on its JavaBridge background thread — completes WITHOUT an
 *     exception and answers `true` while the holder carries the allowlisted
 *     student-web origin (pre-fix wiring read `webView.url` on that same
 *     thread);
 *  3. after the owning screen clears the holder (its onDestroy), the same
 *     call answers `false` — a stale URL never becomes an access grant.
 *
 * MainActivity serves only as a quiet harness activity (no network). Waits
 * happen on the TEST thread — blocking the UI thread inside onActivity would
 * deadlock the WebView's own event pump.
 */
@RunWith(AndroidJUnit4::class)
class BridgeCurrentUrlInstrumentationTest {

    private val allowedUrl = "https://app.cms.example.com/study?tab=bank"

    @Test
    fun onPageStartedPublishesMainFrameUrlToHolder() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val webViewRef = AtomicReference<WebView?>()
            val holder = BridgeCurrentUrlHolder()
            scenario.onActivity { activity ->
                val webView = WebView(activity)
                webViewRef.set(webView)
                WebViewHost(
                    webView,
                    ShellUrlPolicy.fromBaseUrl("https://app.cms.example.com")
                        ?: ShellUrlPolicy.allowNothing(),
                    onShellError = {},
                    onPageUrlChanged = { holder.update(it) }
                ).attach()
                // App-initiated loadUrl() is not routed through
                // shouldOverrideUrlLoading, so a data: probe loads offline and
                // MUST reach the holder through the host's own client.
                webView.loadUrl("data:text/html,<html><body>probe</body></html>")
            }
            // The UI thread stays free; onPageStarted publishes the URL.
            assertTrue("onPageStarted never reached the holder", awaitHolderValue(holder))
            assertTrue(
                "holder must carry the data: url the main frame started loading",
                holder.current()?.startsWith("data:") == true
            )
            scenario.onActivity { webViewRef.get()?.destroy() }
        }
    }

    @Test
    fun hasNativeShellCallFromRealJavaBridgeThreadAnswersFromHolderWithoutException() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val webViewRef = AtomicReference<WebView?>()
            val holder = BridgeCurrentUrlHolder()

            scenario.onActivity { activity ->
                val webView = WebView(activity)
                webViewRef.set(webView)
                val urlPolicy = ShellUrlPolicy.fromBaseUrl("https://app.cms.example.com")
                    ?: ShellUrlPolicy.allowNothing()
                val host = WebViewHost(
                    webView,
                    urlPolicy,
                    onShellError = {},
                    onPageUrlChanged = { holder.update(it) }
                )
                host.attach()
                // The PRODUCTION bridge wiring: currentUrl reads the holder
                // (never webView.url). Fake seams mirror CmsJsBridgeTest.
                host.attachJsBridge(
                    CmsJsBridge(
                        urlPolicy = urlPolicy,
                        currentUrl = { holder.current() },
                        installationId = { "11111111-1111-1111-1111-111111111111" },
                        appVersion = { "instrumented" },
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
                            override fun unseal(sealed: String): String? =
                                sealed.removePrefix("v1:").takeIf { sealed.startsWith("v1:") }
                        },
                        webSessionEnd = object : WebSessionEndApi {
                            override fun onWebSessionEnded(): String = "wiped"
                        }
                    )
                )
                webView.loadUrl("data:text/html,<html><body>probe</body></html>")
            }
            // Give the probe page time to load: the HOST's own onPageStarted
            // callback publishes the data: url into the holder (thread-safe read
            // from THIS thread; the WebView object is never touched here).
            assertTrue("onPageStarted never reached the holder", awaitHolderValue(holder))

            // Simulate the allowlisted main frame: onPageStarted carried the
            // data: probe URL; a real allowed navigation would have published
            // the student-web origin into the holder.
            scenario.onActivity { holder.update(allowedUrl) }
            assertTrue(evaluateJavascriptWithRetry(webViewRef, scenario) { value ->
                // The interface dispatch happened on the JavaBridge thread.
                javaScriptAnswers[0].set(value)
            })
            assertTrue("hasNativeShell() never returned", awaitValue(javaScriptAnswers[0]))
            assertEquals("true", javaScriptAnswers[0].get())

            // Teardown semantics: the owning screen cleared the holder — the
            // SAME page call must now answer false, never an exception.
            scenario.onActivity { holder.clear() }
            assertTrue(evaluateJavascriptWithRetry(webViewRef, scenario) { value -> javaScriptAnswers[1].set(value) })
            assertTrue("second hasNativeShell() never returned", awaitValue(javaScriptAnswers[1]))
            assertEquals("false", javaScriptAnswers[1].get())

            scenario.onActivity { webViewRef.get()?.destroy() }
        }
    }

    private val javaScriptAnswers = arrayOf(
        AtomicReference<String?>(),
        AtomicReference<String?>()
    )

    /** Sentinel: the evaluateJavascript callback has not answered yet. */
    private val ANSWER_PENDING = "__pending__"

    /**
     * Schedules `window.CmsNative.hasNativeShell()` on the UI thread and retries
     * briefly while the probe page is still loading (evaluateJavascript answers
     * only once a page exists). The holder update for the ALLOWED-origin
     * simulation happens on the same UI-thread hop, exactly where a real
     * onPageStarted would have written it.
     */
    private fun evaluateJavascriptWithRetry(
        webViewRef: AtomicReference<WebView?>,
        scenario: ActivityScenario<MainActivity>,
        onAnswer: (String?) -> Unit
    ): Boolean {
        var attempts = 0
        val answered = AtomicReference<String?>(ANSWER_PENDING)
        while (attempts < 20) {
            attempts++
            scenario.onActivity {
                webViewRef.get()?.evaluateJavascript("window.CmsNative.hasNativeShell()") { value ->
                    answered.compareAndSet(ANSWER_PENDING, value)
                    onAnswer(value)
                }
            }
            // Wait on the TEST thread only; the UI thread stays pumpable.
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (System.nanoTime() < deadline && answered.get() == ANSWER_PENDING) {
                Thread.sleep(50)
            }
            if (answered.get() != ANSWER_PENDING) return true
        }
        return false
    }

    private fun awaitHolderValue(holder: BridgeCurrentUrlHolder): Boolean {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        while (System.nanoTime() < deadline) {
            if (holder.current() != null) return true
            Thread.sleep(50)
        }
        return holder.current() != null
    }

    private fun awaitValue(reference: AtomicReference<String?>): Boolean {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        while (System.nanoTime() < deadline) {
            if (reference.get() != null) return true
            Thread.sleep(50)
        }
        return reference.get() != null
    }
}
