package com.cms.student.media

import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.cms.student.CmsApplication
import com.cms.student.R
import com.cms.student.shell.WatermarkOverlay

/**
 * The ISOLATED offline HTML viewer (Owner decision 2026-12 — offline learning):
 * a cached HTML lesson renders in a WebView that is ISOLATED from every
 * privileged app surface and from every network, while INTERACTIVE components
 * that need no server keep working:
 *
 *  - JavaScript ON (that is the point — offline interactivity), DOM storage ON
 *    (lesson state), but file/content access OFF, universal/file-URL access
 *    off, mixed content never;
 *  - **no bridge of any kind**: no `addJavascriptInterface` and NO secure
 *    WebMessageListener registration on this view — packaged HTML can never
 *    reach CmsNative, CmsOfflineExam, or any privileged capability;
 *  - **the network is blocked at the transport**: every http(s) request from
 *    the document is intercepted and answered with an empty, zero-length
 *    response — only data: URIs and about:blank remain usable, so external
 *    network access is impossible regardless of what the page tries;
 *  - the document rides [IsolatedHtml.prepare]: strict CSP (`default-src
 *    'none'`, `connect-src 'none'`) + the Arabic offline-requirement shim that
 *    marks server-dependent components («يتطلب هذا الجزء اتصالًا بالإنترنت»)
 *    while the rest of the lesson stays usable;
 *  - long-press is consumed on the view so no text-selection/context-menu
 *    path can select protected lesson text into the clipboard (WebView
 *    clipboard protection — see [ProtectedText] for the TextView twin).
 */
class IsolatedHtmlActivity : MediaViewerActivity() {

    private var webView: WebView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = contentId
        val store = mediaFileStore()
        if (id == null || store == null) {
            finish()
            return
        }

        rootLayout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val title = TextView(this).apply {
            text = displayTitle
            textSize = 18f
            setSingleLine(true)
            setPadding(24, 16, 24, 16)
        }
        val close = Button(this).apply {
            setText(R.string.media_close)
            setOnClickListener { finish() }
        }
        header.addView(title, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(close)
        rootLayout.addView(header)

        // The honest offline banner: server-dependent parts of THIS lesson
        // will show their own inline Arabic notices when used.
        rootLayout.addView(TextView(this).apply {
            setText(R.string.isolated_html_offline_banner)
            textSize = 12f
            setPadding(24, 6, 24, 10)
        })

        onBackground {
            val bytes = store.readBytes(id) ?: run {
                runOnUiThread { showFailed() }
                return@onBackground
            }
            val prepared = IsolatedHtml.prepare(String(bytes, Charsets.UTF_8))
            runOnUiThread { render(prepared) }
        }
        setContentView(rootLayout)
        WatermarkOverlay.attach(this, (application as CmsApplication).nativeStudentIdentity())
    }

    private fun render(preparedDocument: String) {
        val view = WebView(this).apply {
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = false
                allowContentAccess = false
                @Suppress("DEPRECATION")
                allowFileAccessFromFileURLs = false
                @Suppress("DEPRECATION")
                allowUniversalAccessFromFileURLs = false
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            }
            // Clipboard protection (WebView side): consume long-press so the
            // selection/context-menu path never starts on protected lesson text.
            setOnLongClickListener { true }
            isLongClickable = false

            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                    // No navigation away from the isolated document — links inside
                    // a lesson cannot open arbitrary URLs.
                    request.url.toString() != "about:blank"

                override fun shouldInterceptRequest(
                    view: WebView,
                    request: WebResourceRequest
                ): WebResourceResponse? {
                    // THE transport network block: every http(s) resource request
                    // from the document is answered with an EMPTY response —
                    // data: URIs and about:blank never reach this path, everything
                    // else does. External network access is impossible.
                    val scheme = request.url.scheme?.lowercase()
                    if (scheme == "http" || scheme == "https") {
                        return WebResourceResponse("text/plain", "utf-8", 200, "Blocked", emptyMap(),
                            java.io.ByteArrayInputStream(ByteArray(0)))
                    }
                    return null
                }
            }
            // A synthetic opaque base: the document never gains a network origin
            // (no base URL means no same-origin tricks against any real host).
            loadDataWithBaseURL(null, preparedDocument, "text/html; charset=utf-8", "utf-8", null)
        }
        webView = view
        rootLayout.addView(
            view,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        )
    }

    private fun showFailed() {
        Toast.makeText(this, R.string.media_open_failed, Toast.LENGTH_LONG).show()
        finish()
    }

    override fun onDestroy() {
        webView?.destroy()
        webView = null
        super.onDestroy()
    }
}
