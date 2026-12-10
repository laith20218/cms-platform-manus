package com.cms.student.bridge.secure

import android.net.Uri
import android.os.Bundle
import android.webkit.WebView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.cms.student.MainActivity
import com.cms.student.bridge.CmsJsBridge
import com.cms.student.bridge.CmsNativeCacheApi
import com.cms.student.bridge.OfflinePackageBridgeSurface
import com.cms.student.bridge.OfflineCourseBridgeSurface
import com.cms.student.session.TokenSeal
import com.cms.student.shell.BridgeCurrentUrlHolder
import com.cms.student.shell.ShellUrlPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
 * FEATURE-SUPPORTED providers (the API 35 CI image):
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
 * FEATURE-UNSUPPORTED providers (the API 29 AOSP image's older WebView):
 *  7. `cmsNativeSecure` is simply absent, `window.CmsNative` is also absent
 *     (NO automatic fallback to the weaker interface — the owner decision),
 *     and the page still renders normally — ordinary browsing continues.
 *
 * MainActivity serves as the quiet harness activity (no network): pages load
 * through loadDataWithBaseURL which assigns the page the real base origin.
 * Waits happen on the TEST thread — blocking the UI thread would deadlock the
 * WebView's own event pump.
 */
@RunWith(AndroidJUnit4::class)
class SecureMessageBridgeInstrumentationTest {

    private val baseOrigin = "https://app.cms.example.com"

    /** The page-side probe script: records results into window.__probe and finishes. */
    private val probePage: String = """
        <html><head><title>secure-bridge-probe</title></head><body>probe</body>
        <script>
        (function() {
          var results = { secure: typeof window.cmsNativeSecure,
                          legacy: typeof window.CmsNative,
                          reply: null, malformed: null, oversized: null,
                          iframe: 'unreported', mainFrame: 'unreported' };
          window.__probe = results;

          function report(name, value) {
            results[name] = value;
            var text = JSON.stringify(results);
            var div = document.getElementById('done');
            if (!div) {
              div = document.createElement('div'); div.id = 'done';
              document.body.appendChild(div);
            }
            div.setAttribute('data-probe', text);
          }

          // IFRAME (cross-origin data: sub-frame) — the injected object must NOT
          // exist there. The sub-frame reports through window.name (no same-origin
          // DOM access across data:/https boundaries).
          var frame = document.createElement('iframe');
          frame.src = 'data:text/html,<script>parent.__probe.iframe = (typeof cmsNativeSecure);<\\/script>';
          frame.onload = function() { report('mainFrame', 'loaded'); };
          document.body.appendChild(frame);

          if (typeof window.cmsNativeSecure === 'object' && window.cmsNativeSecure !== null) {
            window.cmsNativeSecure.onmessage = function(e) {
              try {
                var env = JSON.parse(e.data);
                if (env.id === 'probe-ok-1') report('reply', env.ok === true && env.result && env.result.indexOf('android') >= 0 ? 'ok' : ('bad:' + e.data));
                else if (env.id === 'probe-bad-1') report('malformed', env.ok === false && env.code ? env.code : ('bad:' + e.data));
                else if (env.id === 'probe-big-1') report('oversized', env.ok === false && env.code === 'oversized' ? 'ok' : ('bad:' + e.data));
              } catch (err) { report('reply', 'parse-error'); }
            };
            window.cmsNativeSecure.postMessage('{"v":1,"id":"probe-ok-1","cap":"shell.info","args":{}}');
            window.cmsNativeSecure.postMessage('not json at all');
            window.cmsNativeSecure.postMessage('{"v":1,"id":"probe-big-1","cap":"persistence.seal","args":{"plaintext":"' + 'a'.repeat(17000) + '"}}');
          }
        })();
        </script></html>
    """.trimIndent()

    /** A page on a FOREIGN origin — the injected object must not exist for it either. */
    private val foreignOriginPage: String = """
        <html><body><script>
          window.__probe = { secure: typeof window.cmsNativeSecure, legacy: typeof window.CmsNative };
        </script></body></html>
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

    private fun awaitProbe(webView: WebView, field: String, timeoutSeconds: Long = 20): String? {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
        while (System.nanoTime() < deadline) {
            var value: String? = null
            val latch = CountDownLatch(1)
            webView.post {
                webView.evaluateJavascript("JSON.stringify(window.__probe||null)") { result ->
                    if (result != null && result != "null" && result.length > 4) {
                        try {
                            val obj = org.json.JSONObject(result)
                            value = obj.optString(field)
                        } catch (_: Exception) {
                        }
                    }
                    latch.countDown()
                }
            }
            latch.await(2, TimeUnit.SECONDS)
            val current = value
            if (current != null && current != "unreported" && current != "null" && current != "") return current
            Thread.sleep(200)
        }
        return null
    }

    @Test
    fun secureBridgeContract_onSupportedAndUnsupportedProviders() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val webViewRef = AtomicReference<WebView?>()
            val holder = BridgeCurrentUrlHolder()
            val supported = AtomicReference<Boolean>()

            scenario.onActivity { activity ->
                val webView = WebView(activity)
                webViewRef.set(webView)
                val host = com.cms.student.shell.WebViewHost(
                    webView,
                    ShellUrlPolicy.fromBaseUrl(baseOrigin) ?: ShellUrlPolicy.allowNothing(),
                    onShellError = {},
                    onPageUrlChanged = { holder.update(it) }
                )
                host.attach()
                supported.set(SecureMessageBridge.isSupported())
                if (SecureMessageBridge.isSupported()) {
                    SecureMessageBridge.attach(webView, Uri.parse(baseOrigin), buildBackend(holder))
                }
                webView.loadDataWithBaseURL("$baseOrigin/probe", probePage, "text/html", "utf-8", null)
            }

            val probe = webViewRef.get()!!
            if (supported.get() == true) {
                // (1) the object exists on the exact allowlisted origin and the
                // native reply arrives end to end.
                assertEquals("object", awaitProbe(probe, "secure"))
                assertEquals("ok", awaitProbe(probe, "reply"))
                // (2) the OLD injected interface is GONE.
                assertEquals("undefined", awaitProbe(probe, "legacy"))
                // (3) malformed payload → fail-closed error envelope.
                assertTrue("malformed verdict: ${awaitProbe(probe, "malformed")}", awaitProbe(probe, "malformed") == "not_json" || awaitProbe(probe, "malformed") == "bad_version" || awaitProbe(probe, "malformed") == "not_object")
                // (4) oversized payload → the oversized code.
                assertEquals("ok", awaitProbe(probe, "oversized"))
                // (5) the cross-origin iframe never received the object.
                assertEquals("undefined", awaitProbe(probe, "iframe"))
                // (6) a page on a FOREIGN origin gets no object either.
                scenario.onActivity { _ ->
                    holder.update("https://evil.example.com/attack")
                    probe.loadDataWithBaseURL("https://evil.example.com/attack", foreignOriginPage, "text/html", "utf-8", null)
                }
                assertEquals("undefined", awaitProbe(probe, "secure", timeoutSeconds = 15))
                assertEquals("undefined", awaitProbe(probe, "legacy", timeoutSeconds = 10))
            } else {
                // (7) UNSUPPORTED provider: browsing continues, no secure object,
                // and — the owner decision — NO fallback to the weaker interface.
                val secureType = awaitProbe(probe, "secure", timeoutSeconds = 15)
                assertTrue("secure object must be absent: $secureType", secureType == "missing" || secureType == "undefined")
                val legacyType = awaitProbe(probe, "legacy", timeoutSeconds = 10)
                assertTrue("no legacy interface may exist on any device: $legacyType", legacyType == "missing" || legacyType == "undefined")
                // The page still ran its scripts (the probe JSON itself proves
                // ordinary browsing continues without any bridge).
                assertTrue(awaitProbe(probe, "secure", timeoutSeconds = 5) != null)
            }

            scenario.onActivity { webViewRef.get()?.destroy() }
        }
    }
}
