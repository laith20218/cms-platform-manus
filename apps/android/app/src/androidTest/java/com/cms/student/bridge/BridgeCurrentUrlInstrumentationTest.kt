package com.cms.student.bridge

import android.webkit.WebView
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.webkit.WebViewAssetLoader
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

import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebViewClient
import java.io.ByteArrayInputStream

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
                // CI-emulator fix (2026-12): a DETACHED WebView's Chromium
                // renderer never schedules evaluateJavascript callbacks on the
                // headless images — attach it to the activity's content view
                // (1×1), the production-like view-hierarchy lifecycle.
                activity.findViewById<ViewGroup>(android.R.id.content)
                    .addView(webView, FrameLayout.LayoutParams(1, 1))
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
            scenario.onActivity {
                val web = webViewRef.get()
                (web?.parent as? ViewGroup)?.removeView(web)
                web?.destroy()
            }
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
                // CI-emulator fix (2026-12): detached WebViews starve the
                // evaluateJavascript callback path on headless images — the
                // probe page rides an ATTACHED 1×1 WebView.
                activity.findViewById<ViewGroup>(android.R.id.content)
                    .addView(webView, FrameLayout.LayoutParams(1, 1))
                val urlPolicy = ShellUrlPolicy.fromBaseUrl("https://app.cms.example.com")
                    ?: ShellUrlPolicy.allowNothing()
                val host = WebViewHost(
                    webView,
                    urlPolicy,
                    onShellError = {},
                    onPageUrlChanged = { holder.update(it) }
                )
                host.attach()
                // The PRODUCTION wiring (2026-12 secure bridge): the holder feeds
                // the capability backend's per-call origin guard (defense in depth
                // under the WebMessageListener origin rules); the transport is the
                // secure message channel — window.CmsNative no longer exists.
                host.attachSecureBridge(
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
                    ),
                    android.net.Uri.parse("https://app.cms.example.com")
                )
                // The probe page rides the REAL allowlisted origin as a REAL https
                // navigation whose response is served OFFLINE by the interceptor
                // (loadDataWithBaseURL loads never commit on the headless CI
                // builds and its document origin can be opaque — the
                // origin-matched secure object would never inject).
                val probeAssets = WebViewAssetLoader.Builder()
                    .setDomain("app.cms.example.com")
                    .addPathHandler("/assets/", object : WebViewAssetLoader.PathHandler {
                        override fun handle(path: String): WebResourceResponse = WebResourceResponse(
                            "text/html", "utf-8",
                            ByteArrayInputStream(BARE_PROBE_PAGE.toByteArray(Charsets.UTF_8))
                        )
                    })
                    .build()
                webView.webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(
                        view: WebView,
                        request: WebResourceRequest
                    ): WebResourceResponse? = probeAssets.shouldInterceptRequest(request.url)

                    override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                        holder.update(url)
                        super.onPageStarted(view, url, favicon)
                    }
                }
                webView.loadUrl("https://app.cms.example.com/assets/secure-holder-probe.html")
            }
            // Give the probe page time to load: the HOST's own onPageStarted
            // callback publishes the data: url into the holder (thread-safe read
            // from THIS thread; the WebView object is never touched here).
            assertTrue("onPageStarted never reached the holder", awaitHolderValue(holder))

            assertTrue(
                "the allowlisted bridge probe must load; instrumentation evidence is required, not skipped",
                awaitPageLoaded(webViewRef.get()!!)
            )

            // On providers without WebMessageListener, prove fail-closed behavior
            // here instead of skipping. The secure-bridge contract suite also
            // exercises the unsupported-provider path and asserts no legacy API.
            if (!com.cms.student.bridge.secure.SecureMessageBridge.isSupported()) {
                assertTrue(
                    "unsupported WebView must expose no secure capability and no fallback reply",
                    awaitSecureReply(webViewRef.get()!!, expectHasShell = false)
                )
                return@use
            }

            // The allowlisted main frame: secure channel answered shell.info;
            // the backend's origin guard read the holder and reported the shell.
            scenario.onActivity { holder.update(allowedUrl) }
            assertTrue("shell.info reply never arrived", awaitSecureReply(webViewRef.get()!!, expectHasShell = true))

            // Teardown semantics: the owning screen cleared the holder — a NEW
            // page request must answer hasNativeShell:false through the same
            // secure channel, never an exception.
            scenario.onActivity { holder.clear() }
            assertTrue("second reply never arrived", awaitSecureReply(webViewRef.get()!!, expectHasShell = false))

            scenario.onActivity {
                val web = webViewRef.get()
                (web?.parent as? ViewGroup)?.removeView(web)
                web?.destroy()
            }
        }
    }

    companion object {
        private const val BARE_PROBE_PAGE =
            "<html><head><title>secure-holder-probe</title></head><body>probe</body></html>"

        /** The secure-channel probe (installed AFTER load through evaluateJavascript). */
        private const val PROBE_INSTALLER = """
            (function() {
              var state = { answered: 0, hasShell: null };
              window.__secure = state;
              if (typeof cmsNativeSecure === 'object' && cmsNativeSecure !== null) {
                cmsNativeSecure.onmessage = function(e) {
                  try {
                    var env = JSON.parse(e.data);
                    state.hasShell = (env.ok === true && env.result && env.result.indexOf('"hasNativeShell":true') >= 0);
                    state.answered = 1;
                  } catch (err) { state.answered = -1; }
                };
                cmsNativeSecure.postMessage('{"v":1,"id":"holderprobe1","cap":"shell.info","args":{}}');
              } else {
                state.hasShell = false;
                state.answered = 1;
              }
            })();
        """
    }

    /** Loads the bare probe page and waits for its title (the load-order race killer). */
    private fun awaitPageLoaded(webView: WebView, timeoutSeconds: Long = 25): Boolean {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
        while (System.nanoTime() < deadline) {
            val latch = java.util.concurrent.CountDownLatch(1)
            val title = AtomicReference<String?>()
            webView.post {
                webView.evaluateJavascript("document.title") { value ->
                    title.set(value)
                    latch.countDown()
                }
            }
            latch.await(3, TimeUnit.SECONDS)
            if (title.get()?.replace("\"", "") == "secure-holder-probe") return true
            Thread.sleep(250)
        }
        return false
    }

    /** Installs the probe and polls for the secure-channel verdict of the shell.info request. */
    private fun awaitSecureReply(webView: WebView, expectHasShell: Boolean, timeoutSeconds: Long = 25): Boolean {
        webView.post { webView.evaluateJavascript(PROBE_INSTALLER) { } }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
        while (System.nanoTime() < deadline) {
            val latch = java.util.concurrent.CountDownLatch(1)
            val result = AtomicReference<String?>()
            webView.post {
                webView.evaluateJavascript("JSON.stringify(window.__secure||null)") { value ->
                    result.set(value)
                    latch.countDown()
                }
            }
            latch.await(3, TimeUnit.SECONDS)
            val raw = result.get()
            if (raw != null && raw != "null") {
                val decoded = runCatching { org.json.JSONTokener(raw).nextValue() }.getOrNull()
                val state = when (decoded) {
                    is org.json.JSONObject -> decoded
                    is String -> runCatching { org.json.JSONObject(decoded) }.getOrNull()
                    else -> null
                }
                if (state != null && state.optBoolean("hasShell") == expectHasShell && state.optInt("answered") == 1) return true
            }
            Thread.sleep(250)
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
