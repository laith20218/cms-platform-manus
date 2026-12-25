package com.cms.student.bridge.secure

import android.net.Uri
import android.view.ViewGroup
import android.widget.FrameLayout
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import java.io.ByteArrayInputStream
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.webkit.WebViewAssetLoader
import com.cms.student.MainActivity
import com.cms.student.bridge.CmsJsBridge
import com.cms.student.bridge.CmsNativeCacheApi
import com.cms.student.bridge.OfflinePackageBridgeSurface
import com.cms.student.bridge.OfflineCourseBridgeSurface
import com.cms.student.session.TokenSeal
import com.cms.student.shell.BridgeCurrentUrlHolder
import com.cms.student.shell.ShellUrlPolicy
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Connected evidence for the SECURE MESSAGE BRIDGE (Owner decision 2026-12:
 * replace the privileged addJavascriptInterface surface with a narrowly
 * scoped androidx.webkit WebMessageListener channel).
 *
 * What this proves ON A DEVICE/EMULATOR:
 *
 * FEATURE-SUPPORTED providers:
 *  1. a REAL page on the exact allowlisted https origin receives the injected
 *     `cmsNativeSecure` object, sends a typed request, and gets the native
 *     reply through the reply proxy — end to end;
 *  2. `window.CmsNative` (the OLD injected interface) is GONE — the page's own
 *     probe must see `undefined` (no weaker interface exists to fall back to);
 *  3. a MALFORMED request is answered with the fail-closed error envelope
 *     (never a crash, never silence);
 *  4. an OVERSIZED request is rejected with the `oversized` code;
 *  5. a CROSS-ORIGIN IFRAME (a data: sub-frame) does NOT receive the injected
 *     object — sub-frames can never invoke a privileged capability;
 *  6. a page on a NON-ALLOWLISTED origin gets NO injected object either.
 *
 * FEATURE-UNSUPPORTED providers (an older WebView on an API 29 image):
 *  7. `cmsNativeSecure` is simply absent, `window.CmsNative` is also absent
 *     (NO automatic fallback to the weaker interface — the owner decision),
 *     and the page still executes scripts — ordinary browsing continues.
 *
 * Robustness by construction (CI emulators taught us this the hard way): the
 * page HTML carries NO inline script — the probe is INSTALLED through
 * evaluateJavascript only after the page title confirms the document is
 * loaded, so no HTML/JS escaping or load-order race can fake a result.
 */
@RunWith(AndroidJUnit4::class)
class SecureMessageBridgeInstrumentationTest {

    private val baseOrigin = "https://app.cms.example.com"

    /** A bare page with NO inline script — the probe installs after load. */
    private val barePage = "<html><head><title>secure-probe</title></head><body>probe</body></html>"

    /** The probe installer JS (installed via evaluateJavascript after load). */
    private val probeInstaller = """
        (function() {
          var results = { secure: typeof window.cmsNativeSecure,
                          legacy: typeof window.CmsNative,
                          reply: 'unreported', malformed: 'unreported',
                          oversized: 'unreported', practice: 'unreported', iframe: 'unreported' };
          window.__probe = results;
          window.addEventListener('message', function(event) {
            if (event.origin === 'https://evil.example.com' &&
                event.data && event.data.type === 'secure-iframe-probe') {
              results.iframe = event.data.bridgeType;
            }
          });

          // Cross-origin IFRAME: a local HTTPS page on a foreign origin must
          // not receive the privileged object.
          var frame = document.createElement('iframe');
          frame.src = 'https://evil.example.com/assets/iframe-probe.html';
          document.body.appendChild(frame);

          if (typeof window.cmsNativeSecure === 'object' && window.cmsNativeSecure !== null) {
            window.cmsNativeSecure.onmessage = function(e) {
              try {
                var env = JSON.parse(e.data);
                if (env.id === 'probe-ok-1') {
                  results.reply = (env.ok === true && env.result && env.result.indexOf('android') >= 0) ? 'ok' : 'bad';
                } else if (env.id === 'probe-bad-1') {
                  results.malformed = (env.ok === false && env.code) ? env.code : 'bad';
                } else if (env.id === 'probe-big-1') {
                  results.oversized = (env.ok === false && env.code === 'oversized') ? 'ok' : 'bad';
                } else if (env.id === 'probe-practice-1') {
                  results.practice = (env.ok === true && env.result === 'practice-routed') ? 'ok' : 'bad';
                }
              } catch (err) { results.reply = 'parse-error'; }
            };
            window.cmsNativeSecure.postMessage('{"v":1,"id":"probe-ok-1","cap":"shell.info","args":{}}');
            window.cmsNativeSecure.postMessage('not json at all');
            window.cmsNativeSecure.postMessage('{"v":99,"id":"probe-bad-1","cap":"shell.info","args":{}}');
            window.cmsNativeSecure.postMessage('{"v":1,"id":"probe-big-1","cap":"persistence.seal","args":{"plaintext":"' + 'a'.repeat(17000) + '"}}');
            var practiceRequest = JSON.stringify({ subjectId: '11111111-2222-4333-8444-555555555555', practice: true });
            window.cmsNativeSecure.postMessage(JSON.stringify({ v: 1, id: 'probe-practice-1', cap: 'packages.downloadPractice', args: { requestJson: practiceRequest } }));
          }
        })();
    """.trimIndent()

    private fun buildBackend(holder: BridgeCurrentUrlHolder): CmsJsBridge {
        val urlPolicy = ShellUrlPolicy.fromBaseUrl(baseOrigin) ?: ShellUrlPolicy.allowNothing()
        return CmsJsBridge(
            urlPolicy = urlPolicy,
            currentUrl = { holder.current() },
            installationId = { "0f8ddc46-6c56-4c85-bf8d-1a2b3c4d5e6f" },
            appVersion = { "0.2.0-secure-bridge-probe" },
            cacheApi = object : CmsNativeCacheApi {
                override fun listCached(): String = "[]"
                override fun ensureLocal(contentId: String, type: String?, hintsJson: String?): String = "invalid_args"
                override fun openLocal(contentId: String): String = "absent"
                override fun cacheStatus(contentId: String): String = "absent"
                override fun cancelDownload(contentId: String): String = "absent"
                override fun removeCached(contentId: String): String = "absent"
                override fun clearCache(): String = "error"
            },
            packageApi = object : OfflinePackageBridgeSurface {
                override fun listOfflinePackages(): String = "[]"
                override fun listOfflineAdminRevocations(): String = "[]"
                override fun downloadOfflinePackage(requestJson: String?): String = "invalid_args"
                override fun downloadOfflinePracticePackage(requestJson: String?): String =
                    if (requestJson?.contains("11111111-2222-4333-8444-555555555555") == true) "practice-routed" else "invalid_args"
                override fun offlinePackageStatus(packageId: String?): String = "absent"
                override fun removeOfflinePackage(packageId: String?): String = "absent"
                override fun removeOfflinePackageConfirmed(packageId: String?): String = "absent"
                override fun openOfflineExam(packageId: String?): String = "invalid_args"
                override fun offlinePackageRequestStatus(requestJson: String?): String = "absent"
            },
            courseApi = object : OfflineCourseBridgeSurface {
                override fun listOfflineCourseEpisodes(): String = "[]"
                override fun ensureCourseEpisodeLocal(episodeJson: String?): String = "invalid_args"
                override fun courseEpisodeStatus(episodeId: String?): String = "absent"
                override fun removeOfflineCourseEpisode(episodeId: String?): String = "absent"
                override fun openOfflineCourseEpisode(episodeId: String?): String = "invalid_args"
            },
            tokenSeal = object : TokenSeal {
                override fun seal(plaintext: String): String? = null
                override fun unseal(sealed: String): String? = null
            },
            webSessionEnd = { "wiped" }
        )
    }

    /**
     * Loads the bare page at the given https URL as a REAL navigation whose
     * response body is served OFFLINE by the test client's request interceptor —
     * loadDataWithBaseURL never commits a load on the headless CI WebView builds
     * (scripts never run) and its document origin is opaque on some providers,
     * so the origin-matched WebMessageListener injection would never happen.
     * A loadUrl + shouldInterceptRequest navigation keeps the true https
     * document origin AND needs no network.
     */
    private fun awaitPageLoaded(
        webView: WebView,
        baseUrl: String,
        expectedTitle: String = "secure-probe",
        timeoutSeconds: Long = 25
    ): Boolean {
        webView.post { webView.loadUrl(baseUrl) }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
        while (System.nanoTime() < deadline) {
            val latch = CountDownLatch(1)
            val title = AtomicReference<String?>()
            webView.post {
                webView.evaluateJavascript("document.title") { value ->
                    title.set(value)
                    latch.countDown()
                }
            }
            latch.await(3, TimeUnit.SECONDS)
            if (title.get()?.replace("\"", "") == expectedTitle) return true
            Thread.sleep(250)
        }
        return false
    }

    /** Installs the probe once per document and polls a field until it leaves the unreported state. */
    private fun awaitProbe(
        webView: WebView,
        field: String,
        timeoutSeconds: Long = 25,
        installProbe: Boolean = true
    ): String? {
        if (installProbe) webView.post { webView.evaluateJavascript(probeInstaller) { } }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
        while (System.nanoTime() < deadline) {
            val latch = CountDownLatch(1)
            val value = AtomicReference<String?>()
            webView.post {
                webView.evaluateJavascript("JSON.stringify(window.__probe||null)") { result ->
                    value.set(result)
                    latch.countDown()
                }
            }
            latch.await(3, TimeUnit.SECONDS)
            val raw = value.get()
            if (raw != null && raw != "null" && raw.length > 4) {
                try {
                    // evaluateJavascript JSON-encodes a returned JS string;
                    // JSON.stringify(...) therefore arrives as a quoted JSON
                    // string, not as a JSONObject directly.
                    val decoded = org.json.JSONTokener(raw).nextValue()
                    val obj = when (decoded) {
                        is org.json.JSONObject -> decoded
                        is String -> org.json.JSONObject(decoded)
                        else -> null
                    }
                    if (obj != null) {
                        val current = obj.optString(field)
                        if (current.isNotEmpty() && current != "unreported") return current
                    }
                } catch (_: Exception) {
                }
            }
            Thread.sleep(250)
        }
        return null
    }

    @Test
    fun secureBridgeContract_onSupportedAndUnsupportedProviders() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val webViewRef = AtomicReference<WebView?>()
            val holder = BridgeCurrentUrlHolder()
            val supported = AtomicReference<Boolean>()
            val attached = AtomicReference<Boolean>()

            scenario.onActivity { activity ->
                val webView = WebView(activity)
                webViewRef.set(webView)
                // CI-emulator fix (2026-12): a DETACHED WebView's Chromium
                // renderer never schedules evaluateJavascript callbacks on the
                // headless images ("probe page never loaded") — attach it to the
                // activity's content view (1×1), the production-like lifecycle.
                activity.findViewById<ViewGroup>(android.R.id.content)
                    .addView(webView, FrameLayout.LayoutParams(1, 1))
                val host = com.cms.student.shell.WebViewHost(
                    webView,
                    ShellUrlPolicy.fromBaseUrl(baseOrigin) ?: ShellUrlPolicy.allowNothing(),
                    onShellError = {},
                    onPageUrlChanged = { holder.update(it) }
                )
                host.attach()
                supported.set(SecureMessageBridge.isSupported())
                if (SecureMessageBridge.isSupported()) {
                    // Production used to spell the default HTTPS port explicitly
                    // while WebMessageListener reports the canonical no-port origin.
                    // Keep that exact regression case in the end-to-end test.
                    attached.set(SecureMessageBridge.attach(webView, Uri.parse("$baseOrigin:443"), buildBackend(holder)))
                } else {
                    attached.set(false)
                }
                // Serve probe HTML through WebViewAssetLoader. It commits a local
                // HTTPS-origin document without DNS/TLS/network dependence, while
                // preserving the exact origin semantics required by the listener.
                val page = WebViewAssetLoader.PathHandler {
                    WebResourceResponse("text/html", "utf-8", ByteArrayInputStream(barePage.toByteArray(Charsets.UTF_8)))
                }
                val trustedAssets = WebViewAssetLoader.Builder()
                    .setDomain("app.cms.example.com")
                    .addPathHandler("/assets/", page)
                    .build()
                val foreignAssets = WebViewAssetLoader.Builder()
                    .setDomain("evil.example.com")
                    .addPathHandler("/assets/", WebViewAssetLoader.PathHandler { path ->
                        val document = when (path) {
                            "iframe-probe.html" -> "<html><body><script>parent.postMessage({type:'secure-iframe-probe',bridgeType:typeof window.cmsNativeSecure},'https://app.cms.example.com');</script></body></html>"
                            "foreign-probe.html" -> "<html><head><title>foreign-probe</title></head><body>foreign probe</body></html>"
                            else -> barePage
                        }
                        WebResourceResponse("text/html", "utf-8", ByteArrayInputStream(document.toByteArray(Charsets.UTF_8)))
                    })
                    .build()
                webView.webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                        trustedAssets.shouldInterceptRequest(request.url)
                            ?: foreignAssets.shouldInterceptRequest(request.url)

                    override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                        holder.update(url)
                        super.onPageStarted(view, url, favicon)
                    }
                }
            }

            val probe = webViewRef.get()!!
            assertTrue(
                "the secure bridge probe page must load; instrumentation evidence is required, not skipped",
                awaitPageLoaded(probe, "$baseOrigin/assets/secure-probe.html")
            )

            if (supported.get() == true) {
                assertTrue(
                    "provider advertises WebMessageListener but secure registration failed",
                    attached.get() == true
                )
                // (1) the object exists on the exact allowlisted origin.
                val secureType = awaitProbe(probe, "secure")
                assertTrue("secure object expected on a supported provider: $secureType", secureType == "object" || secureType == "function")
                // The native reply arrived end to end (shell.info answers platform "android").
                assertEquals_or("reply", awaitProbe(probe, "reply", installProbe = false), "ok")
                // (2) the OLD injected interface is GONE.
                assertEquals_or("legacy", awaitProbe(probe, "legacy", installProbe = false), "undefined")
                // (3) malformed payload → fail-closed error envelope (a code came back).
                val malformed = awaitProbe(probe, "malformed", installProbe = false)
                assertTrue("malformed must be a rejection code: $malformed",
                    malformed == "not_json" || malformed == "bad_version" || malformed == "not_object" || malformed == "bad_args")
                // (4) oversized payload → the oversized code.
                assertEquals_or("oversized", awaitProbe(probe, "oversized", installProbe = false), "ok")
                // The new training download is reachable through this channel, not a legacy JS interface.
                assertEquals_or("practice", awaitProbe(probe, "practice", installProbe = false), "ok")
                // (5) the cross-origin iframe never received the object.
                assertEquals_or("iframe", awaitProbe(probe, "iframe", timeoutSeconds = 20, installProbe = false), "undefined")

                // (6) a page on a FOREIGN origin gets no object either.
                scenario.onActivity { _ ->
                    holder.update("https://evil.example.com/attack")
                    probe.post {
                        probe.loadUrl("https://evil.example.com/assets/foreign-probe.html")
                    }
                }
                assertTrue(
                    "the foreign-origin probe must load; origin-guard evidence is required, not skipped",
                    awaitPageLoaded(
                        probe,
                        "https://evil.example.com/assets/foreign-probe.html",
                        expectedTitle = "foreign-probe"
                    )
                )
                val foreignSecure = awaitProbe(probe, "secure", timeoutSeconds = 20)
                assertTrue("no secure object may exist on a foreign origin: $foreignSecure",
                    foreignSecure == null || foreignSecure == "undefined")
                val foreignLegacy = awaitProbe(probe, "legacy", timeoutSeconds = 15, installProbe = false)
                assertTrue("no legacy interface may exist anywhere: $foreignLegacy",
                    foreignLegacy == null || foreignLegacy == "undefined")
            } else {
                // (7) UNSUPPORTED provider: no secure object, NO fallback to the
                // weaker interface — and the page still runs scripts (the probe
                // JSON itself proves ordinary browsing continues).
                val secureType = awaitProbe(probe, "secure")
                assertTrue("secure object must be absent: $secureType", secureType == null || secureType == "undefined")
                val legacyType = awaitProbe(probe, "legacy", installProbe = false)
                assertTrue("no legacy interface may exist on any device: $legacyType", legacyType == null || legacyType == "undefined")
            }

            scenario.onActivity {
                val web = webViewRef.get()
                (web?.parent as? ViewGroup)?.removeView(web)
                web?.destroy()
            }
        }
    }

    private fun assertEquals_or(field: String, actual: String?, expected: String) {
        assertTrue("$field expected $expected but was $actual", actual == expected)
    }
}
