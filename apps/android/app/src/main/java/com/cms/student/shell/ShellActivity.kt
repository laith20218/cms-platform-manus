package com.cms.student.shell

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.webkit.WebView
import android.widget.Button
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import com.cms.student.BuildConfig
import com.cms.student.CmsApplication
import com.cms.student.R
import com.cms.student.bridge.CmsJsBridge
import com.cms.student.media.OfflineCatalogActivity

/**
 * Hybrid shell launcher: hosts the student-web experience inside a hardened
 * WebView (see [WebViewHost]). Cold start lands here. The phone/password
 * offline entry (MainActivity) is no longer the LAUNCHER and stays reachable
 * only via explicit intent (e.g. `adb shell am start -n com.cms.student/.MainActivity`).
 */
class ShellActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var errorOverlay: View
    private lateinit var errorTitle: TextView
    private lateinit var errorMessage: TextView
    private lateinit var offlineCatalogButton: Button
    private lateinit var host: WebViewHost

    /**
     * The main-frame URL snapshot the `CmsNative` bridge consults INSTEAD of
     * `webView.url`: `@JavascriptInterface` methods run on the JavaBridge
     * background thread, where `WebView.getUrl()` (a UI-thread API) used to
     * end the first `hasNativeShell()` call in a Java exception. The holder is
     * fed on the UI thread from [WebViewHost]'s onPageStarted callback and
     * CLEARED on destroy so a stale URL never becomes an access grant.
     */
    private val bridgeCurrentUrl = BridgeCurrentUrlHolder()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Block screenshots and recents thumbnails for the whole student experience.
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        setContentView(R.layout.activity_shell)
        webView = findViewById(R.id.shell_web_view)
        errorOverlay = findViewById(R.id.shell_error_overlay)
        errorTitle = findViewById(R.id.shell_error_title)
        errorMessage = findViewById(R.id.shell_error_message)
        offlineCatalogButton = findViewById(R.id.shell_offline_catalog_button)

        // An unusable base URL yields a block-everything policy; loadHome() then
        // shows the honest configuration error instead of loading anything.
        val urlPolicy = ShellUrlPolicy.fromBaseUrl(BuildConfig.STUDENT_WEB_BASE_URL)
            ?: ShellUrlPolicy.allowNothing()
        host = WebViewHost(webView, urlPolicy, ::showError, onPageUrlChanged = { bridgeCurrentUrl.update(it) })
        host.attach()

        // SECURE MESSAGE BRIDGE (Owner decision 2026-12): the privileged
        // addJavascriptInterface surface (window.CmsNative) is REPLACED by the
        // narrowly scoped androidx.webkit WebMessageListener channel
        // (window.cmsNativeSecure): typed envelope, explicit capability
        // allowlist, size caps, exact-origin + main-frame validation on every
        // message, and NO method surface exposed to JavaScript. The capability
        // backend is the SAME audited service as before (CmsJsBridge's
        // methods — its per-call origin guard stays as defense in depth).
        //
        // The backend is constructed exactly as the old injected bridge was;
        // only the TRANSPORT changed. Registration is feature-detected at RUNTIME
        // (WebView PROVIDER support — never assumed from the OS API level):
        // when the provider lacks WebMessageListener the channel is simply
        // absent — ordinary browsing continues, the web offline controls show
        // the honest Arabic unsupported message, and there is NO automatic
        // fallback to any weaker JavaScript interface (owner decision).
        val secureBridgeBackend = CmsJsBridge(
            urlPolicy = urlPolicy,
            currentUrl = { bridgeCurrentUrl.current() },
            installationId = {
                (application as CmsApplication).installationIdProvider().installationId()
            },
            appVersion = { resolveAppVersion() },
            cacheApi = (application as CmsApplication).mediaCache(),
            packageApi = (application as CmsApplication).offlinePackageBridge(),
            courseApi = (application as CmsApplication).offlineCourseBridge(),
            tokenSeal = (application as CmsApplication).webTokenSeal(),
            // Phase P (containment): the web session ended inside THIS shell —
            // the offline stores wipe per the Phase P policy.
            webSessionEnd = (application as CmsApplication).webSessionEndApi(),
            // Offline follow-up (Owner decision, req. 25): truthful per-type
            // storage totals (media / episodes / packages) + the shared 10 GiB
            // cap for the offline panel's storage summary.
            storageSummary = { (application as CmsApplication).offlineStorageSummaryJson() },
            // Offline follow-up (reqs. 13 + 22): a web access token in the
            // ensureLocal hints is exchanged (once, with backoff) for the
            // access-only 24-hour native session before the media download.
            ensureNativeSession = { webToken ->
                (application as CmsApplication).exchangeNativeSession(webToken)
            },
            // Offline completion follow-up (Owner decision 10): the page's
            // name/student-number publish for the native watermark overlay.
            studentIdentityPublisher = { identityJson ->
                (application as CmsApplication).publishStudentIdentity(identityJson)
            }
        )
        val secureOrigin = secureBridgeOrigin()
        if (secureOrigin != null) {
            host.attachSecureBridge(secureBridgeBackend, secureOrigin)
        }
        // secureOrigin == null → the base URL is not a usable HTTPS origin:
        // the shell already shows its honest configuration error (loadHome
        // failed), and no bridge of any kind is attached.

        findViewById<Button>(R.id.shell_retry_button).setOnClickListener {
            hideError()
            host.loadHome()
        }

        // Batch 4 — owner lock 6: when the shell cannot reach the student service, the
        // error screen carries an entry to the native offline catalog «وضع بدون إنترنت»
        // listing every cached object that can still open under the durable offline policy.
        findViewById<Button>(R.id.shell_offline_catalog_button).setOnClickListener {
            runCatching { startActivity(Intent(this, OfflineCatalogActivity::class.java)) }
        }

        // Offline learning entry point (2026-12): the ALWAYS-available bridge-free
        // native entry — usable on every device, including WebView providers without
        // WebMessageListener support (where the web CTAs show the honest Arabic
        // unsupported message instead of silently hiding the feature).
        findViewById<Button>(R.id.shell_offline_entry_button).setOnClickListener {
            runCatching { startActivity(Intent(this, OfflineCatalogActivity::class.java)) }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!host.goBack()) finish()
            }
        })

        host.loadHome()
    }

    override fun onPause() {
        host.pause()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        host.resume()
    }

    /**
     * The EXACT https origin (scheme+host+port) allowed to talk to the secure
     * message channel — derived from the build-config base URL the same way
     * [ShellUrlPolicy.fromBaseUrl] derives the navigation allowlist. Null when
     * the base URL is unusable (the configuration error path already covers it).
     */
    private fun secureBridgeOrigin(): android.net.Uri? {
        val base = BuildConfig.STUDENT_WEB_BASE_URL.trim()
        val uri = runCatching { java.net.URI(base) }.getOrNull() ?: return null
        if (!uri.scheme.equals(ShellUrlPolicy.SCHEME_HTTPS, ignoreCase = true)) return null
        val host = uri.host?.lowercase() ?: return null
        val port = if (uri.port == -1) ShellUrlPolicy.DEFAULT_HTTPS_PORT else uri.port
        val authority = if (port == ShellUrlPolicy.DEFAULT_HTTPS_PORT) host else "$host:$port"
        return android.net.Uri.parse("https://$authority")
    }

    override fun onDestroy() {
        // Teardown order matters: clear the bridge URL snapshot BEFORE the
        // WebView dies, so a late bridge call can never be authorized by a
        // stale allowed-origin URL.
        bridgeCurrentUrl.clear()
        host.destroy()
        super.onDestroy()
    }

    private fun showError(error: ShellError) {
        when (error) {
            ShellError.InvalidConfiguration -> {
                errorTitle.setText(R.string.shell_error_config_title)
                errorMessage.setText(R.string.shell_error_config_message)
                offlineCatalogButton.visibility = View.GONE
            }
            ShellError.Network -> {
                errorTitle.setText(R.string.shell_error_network_title)
                errorMessage.setText(R.string.shell_error_network_message)
                offlineCatalogButton.visibility = View.VISIBLE
            }
        }
        errorOverlay.visibility = View.VISIBLE
    }

    /** versionName from PackageManager (BuildConfig fallback) — shown to JS via the bridge. */
    @Suppress("DEPRECATION") // PackageInfo via the flags overload is deprecated on API 33+; targetSdk 35 keeps the classic call valid.
    private fun resolveAppVersion(): String {
        val versionName = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull()
        return versionName?.takeIf { it.isNotBlank() } ?: BuildConfig.VERSION_NAME
    }

    private fun hideError() {
        errorOverlay.visibility = View.GONE
    }
}
