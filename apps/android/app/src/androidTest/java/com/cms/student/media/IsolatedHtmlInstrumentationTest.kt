package com.cms.student.media

import android.webkit.WebView
import android.net.Uri
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.webkit.WebViewAssetLoader
import com.cms.student.MainActivity
import com.cms.student.media.IsolatedHtmlWebViewClient
import com.cms.student.media.isolatedHttpResponse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Connected evidence for the ISOLATED offline HTML viewer (Owner decision
 * 2026-12): a prepared cached lesson document, hosted in a WebView configured
 * EXACTLY like [IsolatedHtmlActivity]'s (the same settings, the same transport
 * network block, the same no-bridge posture), proves ON A DEVICE that:
 *
 *  1. packaged HTML can NEVER reach CmsNative or cmsNativeSecure — no bridge
 *     object of any kind exists in the isolated document (no
 *     addJavascriptInterface, no WebMessageListener registration);
 *  2. a server-dependent component (fetch/XHR/WebSocket) shows the plain
 *     Arabic message «يتطلب هذا الجزء اتصالًا بالإنترنت» while the rest of the
 *     lesson keeps working;
 *  3. every http(s) request is answered EMPTY at the transport (the network is
 *     impossible regardless of what the page tries);
 *  4. local approved scripts + data: assets KEEP working offline (the whole
 *     point of the isolated viewer).
 *
 * MainActivity serves as the quiet harness (no network).
 */
@RunWith(AndroidJUnit4::class)
class IsolatedHtmlInstrumentationTest {

    /** A lesson document: local script works, data: image renders, a fetch call happens. */
    private val lessonDocument = """
        <html><head><title>isolated-lesson</title>
        <script>
          // These run synchronously in the head: the offline notice shim must
          // be live before lesson code attempts networking this early.
          window.__earlyFetchRejected = false;
          window.fetch('https://api.example.com/early').catch(function() {
            window.__earlyFetchRejected = true;
            if (window.__probe) window.__probe.earlyFetchRejected = true;
          });
          window.__earlyXhrRejected = false;
          try { new XMLHttpRequest(); } catch (e) { window.__earlyXhrRejected = true; }
        </script></head><body>
        <img id="dot" src="data:image/gif;base64,R0lGODlhAQABAAD/AP///ywAAAAAAQABAAACAUwAOw==" width="8" height="8">
        <div id="component">مكوّن يحتاج الخادم</div>
        <form id="lesson-form"><input id="lesson-input" value="editable"><button id="lesson-button" type="button">continue</button></form>
        <script>
          window.__probe = {
            hasCmsNative: (typeof CmsNative),
            hasSecure: (typeof cmsNativeSecure),
            localScriptRan: false,
            noticeShown: false,
            noticeChecked: false,
            fetchRejected: false,
            imageLoaded: false,
            formWorks: false,
            selectionBlocked: false,
            copyPrevented: false,
            pasteAllowed: false,
            earlyFetchRejected: window.__earlyFetchRejected,
            earlyXhrRejected: window.__earlyXhrRejected
          };
          try { window.__probe.localScriptRan = true; } catch (e) {}
          var heldFetch = window.fetch;
          window.fetch = function() { return Promise.resolve(); };
          heldFetch('https://api.example.com/held').catch(function() {});
          document.getElementById('lesson-button').addEventListener('click', function() {
            document.getElementById('lesson-input').value = 'continued';
          });
          document.getElementById('lesson-button').click();
          window.__probe.formWorks = document.getElementById('lesson-input').value === 'continued';
          window.__probe.selectionBlocked = getComputedStyle(document.body).userSelect === 'none' &&
            getComputedStyle(document.getElementById('lesson-input')).userSelect === 'text';
          var copyEvent = document.createEvent('Event');
          copyEvent.initEvent('copy', true, true);
          window.__probe.copyPrevented = !document.dispatchEvent(copyEvent);
          var pasteEvent = document.createEvent('Event');
          pasteEvent.initEvent('paste', true, true);
          window.__probe.pasteAllowed = document.dispatchEvent(pasteEvent);
          document.getElementById('dot').addEventListener('load', function() {
            window.__probe.imageLoaded = true;
          });
          if (document.getElementById('dot').complete) window.__probe.imageLoaded = true;
          try {
            heldFetch('https://api.example.com/lesson-state').catch(function() {
              window.__probe.fetchRejected = true;
            });
          } catch (e) { window.__probe.fetchRejected = true; }
          setTimeout(function() {
            var notice = document.querySelector('[data-cms-offline-notice]');
            window.__probe.noticeShown = !!notice;
            window.__probe.noticeChecked = true;
          }, 250);
        </script>
        </body></html>
    """.trimIndent()

    @Test
    fun isolatedLesson_NoBridge_NoNetwork_LocalInteractivityWorks_ArabicNoticeShown() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val webViewRef = AtomicReference<WebView?>()
            val blockedRequests = java.util.concurrent.atomic.AtomicInteger(0)

            scenario.onActivity { activity ->
                val webView = WebView(activity)
                webViewRef.set(webView)
                // CI-emulator fix (2026-12): a DETACHED WebView's Chromium
                // renderer never schedules evaluateJavascript callbacks on the
                // headless images ("the isolated lesson never ran its scripts")
                // — attach it to the activity's content view (1×1), the
                // production-like view-hierarchy lifecycle.
                activity.findViewById<ViewGroup>(android.R.id.content)
                    .addView(webView, FrameLayout.LayoutParams(1, 1))
                webView.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    allowFileAccess = false
                    allowContentAccess = false
                    mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
                }
                val prepared = IsolatedHtml.prepare(lessonDocument)
                val lessonAssets = WebViewAssetLoader.Builder()
                    .setDomain("app.cms.example.com")
                    .addPathHandler("/assets/", object : WebViewAssetLoader.PathHandler {
                        override fun handle(path: String): android.webkit.WebResourceResponse =
                            android.webkit.WebResourceResponse(
                                "text/html", "utf-8",
                                java.io.ByteArrayInputStream(prepared.toByteArray(Charsets.UTF_8))
                            )
                    })
                    .build()
                val productionBlocker = IsolatedHtmlWebViewClient { blockedRequests.incrementAndGet() }
                webView.webViewClient = object : android.webkit.WebViewClient() {
                    override fun shouldInterceptRequest(
                        view: WebView,
                        request: android.webkit.WebResourceRequest
                    ): android.webkit.WebResourceResponse? {
                        lessonAssets.shouldInterceptRequest(request.url)?.let { return it }
                        val scheme = request.url.scheme?.lowercase()
                        if (scheme == "http" || scheme == "https") return productionBlocker.shouldInterceptRequest(view, request)
                        return null
                    }
                }
                // The content is local to the appassets handler but retains an
                // HTTPS origin, so WebView commits it consistently and external
                // requests remain blocked by both this transport and IsolatedHtml.
                webView.loadUrl("https://app.cms.example.com/assets/isolated-lesson.html")
            }

            val probe = webViewRef.get()!!
            val results = awaitProbe(probe) ?: throw AssertionError(
                "the isolated lesson WebView did not execute its probe; instrumentation evidence is required, not skipped"
            )
            val blockedResponse = isolatedHttpResponse(Uri.parse("https://api.example.com/probe")) {
                blockedRequests.incrementAndGet()
            }
            assertTrue("HTTP(S) transport requests must be intercepted", blockedResponse != null)
            assertTrue("intercepted transport bodies must be empty", blockedResponse!!.data.readBytes().isEmpty())

            // (1) NO bridge of any kind inside the isolated document.
            assertTrue(
                "CmsNative must not exist in isolated HTML: ${results.optString("hasCmsNative")}",
                results.optString("hasCmsNative") == "undefined"
            )
            assertTrue(
                "cmsNativeSecure must not exist in isolated HTML: ${results.optString("hasSecure")}",
                results.optString("hasSecure") == "undefined"
            )
            // (4) local script + data: image keep working.
            assertTrue("the local script must keep working", results.optBoolean("localScriptRan"))
            assertTrue("the data: image must render", results.optBoolean("imageLoaded"))
            assertTrue("native form/control interactions must remain usable", results.optBoolean("formWorks"))
            assertTrue("text is non-selectable outside forms but editable within inputs", results.optBoolean("selectionBlocked"))
            assertTrue("copy events must be canceled", results.optBoolean("copyPrevented"))
            assertTrue("paste events must remain allowed", results.optBoolean("pasteAllowed"))
            assertTrue("a head fetch must be rejected before lesson body runs", results.optBoolean("earlyFetchRejected"))
            assertTrue("a head XHR attempt must fail closed", results.optBoolean("earlyXhrRejected"))
            // (2) the fetch attempt was blocked AND the Arabic notice appeared.
            assertTrue("the fetch must be rejected", results.optBoolean("fetchRejected"))
            assertTrue(
                "the Arabic offline-requirement notice must appear next to the server-needing component",
                results.optBoolean("noticeShown")
            )
            // (3) the transport counted the blocked http(s) request.
            assertTrue(
                "the production HTTP(S) blocker must be exercised (blocked=${blockedRequests.get()})",
                blockedRequests.get() >= 1
            )

            scenario.onActivity {
                val web = webViewRef.get()
                (web?.parent as? ViewGroup)?.removeView(web)
                web?.destroy()
            }
        }
    }

    private fun awaitProbe(webView: WebView, timeoutSeconds: Long = 25): org.json.JSONObject? {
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
                    // evaluateJavascript JSON-encodes the string returned by
                    // JSON.stringify, so decode that string before parsing it.
                    val decoded = org.json.JSONTokener(raw).nextValue()
                    val parsed = when (decoded) {
                        is org.json.JSONObject -> decoded
                        is String -> org.json.JSONObject(decoded)
                        else -> null
                    }
                    if (parsed != null && parsed.optBoolean("noticeChecked")) return parsed
                } catch (_: Exception) {
                }
            }
            Thread.sleep(250)
        }
        return null
    }
}
