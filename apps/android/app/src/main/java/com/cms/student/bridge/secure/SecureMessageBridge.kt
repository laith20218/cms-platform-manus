package com.cms.student.bridge.secure

import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewCompat
import com.cms.student.bridge.CmsJsBridge
import com.google.gson.JsonObject

/**
 * The SECURE native message channel of the shell WebView (Owner decision,
 * 2026-12): one `WebViewCompat.addWebMessageListener` registered under the
 * JS object name [JS_OBJECT_NAME] ("cmsNativeSecure") for EXACTLY the
 * allowlisted HTTPS origin of [BuildConfig.STUDENT_WEB_BASE_URL].
 *
 * Why this replaces `addJavascriptInterface` (both shell and exam bridges):
 * the JS-injected-interface API exposes EVERY public method of the injected
 * object to JavaScript with no origin/main-frame guarantee and no message
 * schema; the WebMessageListener contract flips that around — the injected
 * object only carries `postMessage(message)` / `onmessage`, every message is
 * validated by [SecureBridgeProtocol] (typed envelope, capability
 * allowlist, size caps), and the callback itself carries the SOURCE ORIGIN
 * and MAIN-FRAME flag which this listener re-checks against the configured
 * base origin (defense in depth on top of the allowedOriginRules the WebView
 * provider enforces).
 *
 * Registration is feature-detected: `WebViewFeature.WEB_MESSAGE_LISTENER`
 * requires a WebView PROVIDER that supports it (runtime check — never assume
 * from the OS API level). When unsupported, [attach] answers false, the shell
 * keeps ordinary online browsing, and the WEB side's offline controls show
 * the honest Arabic "secure channel unavailable" message — NO automatic
 * fallback to any weaker JavaScript interface, ever (owner decision).
 *
 * Threading: [onPostMessage] arrives on the UI thread; capability execution
 * is synchronous and short (the underlying [CmsJsBridge] service marshals
 * heavy work to its own executors internally), and every reply is posted
 * through the UI-thread [Handler] so the proxy is never touched off-thread.
 *
 * Replies are always sent (success OR failure) so the web client's promise
 * resolves instead of hanging; the only "no reply" path is a message from a
 * NON-matching origin/frame, which the WebView provider itself already
 * refuses to deliver here (allowedOriginRules) — belt and braces.
 */
class SecureMessageBridge(
    /** The exact HTTPS origin allowed to talk to the bridge (derived from the build config base URL). */
    private val allowedOrigin: Uri,
    /** The capability backend — the SAME audited service the old injected bridge called. */
    private val backend: CmsJsBridge
) : WebViewCompat.WebMessageListener {

    private val uiHandler = Handler(Looper.getMainLooper())

    override fun onPostMessage(
        view: WebView,
        message: WebMessageCompat,
        sourceOrigin: Uri,
        isMainFrame: Boolean,
        replyProxy: JavaScriptReplyProxy
    ) {
        // (1) ORIGIN — exact match against the configured base origin. The
        // allowedOriginRules already scope the injection; this re-check is
        // defense in depth (an origin mismatch is never processed).
        if (!sameHttpsOrigin(sourceOrigin, allowedOrigin)) {
            replyLater(replyProxy, SecureBridgeProtocol.failure(null, SecureBridgeProtocol.Codes.DENIED_ORIGIN))
            return
        }
        // (2) MAIN FRAME ONLY — an iframe on the same origin (or any
        // sub-frame) never reaches a privileged capability.
        if (!isMainFrame) {
            replyLater(replyProxy, SecureBridgeProtocol.failure(null, SecureBridgeProtocol.Codes.NOT_MAIN_FRAME))
            return
        }
        // (3) PAYLOAD — the typed envelope + capability allowlist + caps.
        val data = message.data ?: run {
            replyLater(replyProxy, SecureBridgeProtocol.failure(null, SecureBridgeProtocol.Codes.NOT_JSON))
            return
        }
        when (val verdict = SecureBridgeProtocol.validate(data)) {
            is SecureBridgeProtocol.Either.Rejected -> {
                val id = extractEchoId(data)
                replyLater(replyProxy, SecureBridgeProtocol.failure(id, verdict.rejection.code))
            }
            is SecureBridgeProtocol.Either.Validated -> {
                val request = verdict.request
                val result = runCatching { dispatch(request) }
                    .getOrElse { SecureBridgeProtocol.Codes.INTERNAL }
                replyLater(replyProxy, SecureBridgeProtocol.success(request.id, result))
            }
        }
    }

    /** Best-effort correlation-id echo for early rejections (so a client promise never hangs). */
    private fun extractEchoId(data: String): String? = try {
        val root = com.google.gson.JsonParser.parseString(data).takeIf { it.isJsonObject }?.asJsonObject ?: return null
        root.get("id")?.takeIf { it.isJsonPrimitive }?.asString
    } catch (_: Exception) {
        null
    }

    /** Replies on the UI thread (the documented threading contract of the reply proxy). */
    private fun replyLater(replyProxy: JavaScriptReplyProxy, envelope: String) {
        uiHandler.post {
            runCatching { replyProxy.postMessage(envelope) }
        }
    }

    /** Web origins omit the default HTTPS port; compare its effective value, not its spelling. */
    private fun sameHttpsOrigin(left: Uri, right: Uri): Boolean =
        left.scheme.equals("https", ignoreCase = true)
            && right.scheme.equals("https", ignoreCase = true)
            && left.host?.equals(right.host, ignoreCase = true) == true
            && effectiveHttpsPort(left) == effectiveHttpsPort(right)

    private fun effectiveHttpsPort(uri: Uri): Int? {
        if (!uri.scheme.equals("https", ignoreCase = true)) return null
        val port = uri.port
        val effective = if (port == -1) 443 else port
        return effective.takeIf { it in 1..65535 }
    }

    /**
     * Routes ONE validated request to the audited capability backend. Every
     * capability returns a STRING status (the same codes the old surface
     * returned — the web client's Arabic copy stays truthful); `shell.info`
     * is the only JSON-building capability (an aggregate of the four
     * read-only identity fields).
     */
    internal fun dispatch(request: SecureBridgeProtocol.Request): String = when (request.capability) {
        SecureBridgeProtocol.Capabilities.SHELL_INFO -> {
            // The backend re-checks the allowlisted origin per call (defense in
            // depth): outside it, hasNativeShell=false, platform/version/id
            // answer empty — the same safe defaults the old bridge returned.
            val info = JsonObject()
            info.addProperty("hasNativeShell", backend.hasNativeShell())
            info.addProperty("platform", backend.getPlatform())
            info.addProperty("appVersion", backend.getAppVersion())
            info.addProperty("installationId", backend.getInstallationId())
            info.toString()
        }
        SecureBridgeProtocol.Capabilities.CACHE_LIST -> backend.listCached()
        SecureBridgeProtocol.Capabilities.CACHE_ENSURE -> {
            // args: contentId (required), type + hintsJson (optional — mirrors ensureLocal(id, type, hints))
            val contentId = SecureBridgeProtocol.stringArg(request, "contentId") ?: return SecuredArgs.INVALID
            val type = SecureBridgeProtocol.optionalStringArg(request, "type")
            val hintsJson = SecureBridgeProtocol.optionalStringArg(request, "hintsJson")
            backend.ensureLocal(contentId, type, hintsJson)
        }
        SecureBridgeProtocol.Capabilities.CACHE_OPEN -> {
            val contentId = SecureBridgeProtocol.stringArg(request, "contentId") ?: return SecuredArgs.INVALID
            backend.openLocal(contentId)
        }
        SecureBridgeProtocol.Capabilities.CACHE_STATUS -> {
            val contentId = SecureBridgeProtocol.stringArg(request, "contentId") ?: return SecuredArgs.INVALID
            backend.cacheStatus(contentId)
        }
        SecureBridgeProtocol.Capabilities.CACHE_CANCEL -> {
            val contentId = SecureBridgeProtocol.stringArg(request, "contentId") ?: return SecuredArgs.INVALID
            backend.cancelDownload(contentId)
        }
        SecureBridgeProtocol.Capabilities.CACHE_REMOVE -> {
            val contentId = SecureBridgeProtocol.stringArg(request, "contentId") ?: return SecuredArgs.INVALID
            backend.removeCached(contentId)
        }
        SecureBridgeProtocol.Capabilities.CACHE_CLEAR -> backend.clearCache()
        SecureBridgeProtocol.Capabilities.PERSISTENCE_SEAL -> {
            val plaintext = SecureBridgeProtocol.stringArg(request, "plaintext") ?: return SecuredArgs.INVALID
            backend.sealForLocalPersistence(plaintext)
        }
        SecureBridgeProtocol.Capabilities.PERSISTENCE_UNSEAL -> {
            val sealed = SecureBridgeProtocol.stringArg(request, "sealed") ?: return SecuredArgs.INVALID
            backend.unsealForLocalPersistence(sealed)
        }
        SecureBridgeProtocol.Capabilities.PACKAGES_LIST -> backend.listOfflinePackages()
        SecureBridgeProtocol.Capabilities.PACKAGES_DOWNLOAD -> {
            val requestJson = SecureBridgeProtocol.stringArg(request, "requestJson") ?: return SecuredArgs.INVALID
            backend.downloadOfflinePackage(requestJson)
        }
        SecureBridgeProtocol.Capabilities.PACKAGES_DOWNLOAD_PRACTICE -> {
            val requestJson = SecureBridgeProtocol.stringArg(request, "requestJson") ?: return SecuredArgs.INVALID
            backend.downloadOfflinePracticePackage(requestJson)
        }
        SecureBridgeProtocol.Capabilities.PACKAGES_STATUS -> {
            val packageId = SecureBridgeProtocol.stringArg(request, "packageId") ?: return SecuredArgs.INVALID
            backend.offlinePackageStatus(packageId)
        }
        SecureBridgeProtocol.Capabilities.PACKAGES_REQUEST_STATUS -> {
            val requestJson = SecureBridgeProtocol.stringArg(request, "requestJson") ?: return SecuredArgs.INVALID
            backend.offlinePackageRequestStatus(requestJson)
        }
        SecureBridgeProtocol.Capabilities.PACKAGES_REMOVE -> {
            val packageId = SecureBridgeProtocol.stringArg(request, "packageId") ?: return SecuredArgs.INVALID
            backend.removeOfflinePackage(packageId)
        }
        SecureBridgeProtocol.Capabilities.PACKAGES_REMOVE_CONFIRMED -> {
            val packageId = SecureBridgeProtocol.stringArg(request, "packageId") ?: return SecuredArgs.INVALID
            backend.removeOfflinePackageConfirmed(packageId)
        }
        SecureBridgeProtocol.Capabilities.PACKAGES_OPEN -> {
            // Opens the NATIVE offline experience for the package (the offline
            // exam player in this build; the offline PRACTICE bank lands in the
            // follow-up branch and re-points this capability). No URL, no
            // navigation decision from JS — only a package id.
            val packageId = SecureBridgeProtocol.stringArg(request, "packageId") ?: return SecuredArgs.INVALID
            backend.openOfflineExam(packageId)
        }
        SecureBridgeProtocol.Capabilities.PACKAGES_REVOCATIONS -> backend.listOfflineAdminRevocations()
        SecureBridgeProtocol.Capabilities.PACKAGES_STORAGE_SUMMARY -> backend.getOfflineStorageSummary()
        SecureBridgeProtocol.Capabilities.COURSES_LIST -> backend.listOfflineCourseEpisodes()
        SecureBridgeProtocol.Capabilities.COURSES_ENSURE -> {
            val episodeJson = SecureBridgeProtocol.stringArg(request, "episodeJson") ?: return SecuredArgs.INVALID
            backend.ensureCourseEpisodeLocal(episodeJson)
        }
        SecureBridgeProtocol.Capabilities.COURSES_STATUS -> {
            val episodeId = SecureBridgeProtocol.stringArg(request, "episodeId") ?: return SecuredArgs.INVALID
            backend.courseEpisodeStatus(episodeId)
        }
        SecureBridgeProtocol.Capabilities.COURSES_REMOVE -> {
            val episodeId = SecureBridgeProtocol.stringArg(request, "episodeId") ?: return SecuredArgs.INVALID
            backend.removeOfflineCourseEpisode(episodeId)
        }
        SecureBridgeProtocol.Capabilities.COURSES_OPEN -> {
            val episodeId = SecureBridgeProtocol.stringArg(request, "episodeId") ?: return SecuredArgs.INVALID
            backend.openOfflineCourseEpisode(episodeId)
        }
        SecureBridgeProtocol.Capabilities.SESSION_WEB_ENDED -> backend.notifyWebSessionEnded()
        SecureBridgeProtocol.Capabilities.IDENTITY_PUBLISH -> {
            val identity = SecureBridgeProtocol.arg(request, "identityJson")?.toString()
                ?: return SecuredArgs.INVALID
            backend.publishStudentIdentity(identity)
        }
        else -> "unknown_capability" // unreachable: validate() gates the allowlist
    }

    /** The string the old bridge returned for malformed arguments — reused so web copy stays truthful. */
    private object SecuredArgs {
        const val INVALID = "invalid_args"
    }

    companion object {
        /** The JS object name injected into the allowlisted main frame (never a name the page defines). */
        const val JS_OBJECT_NAME = "cmsNativeSecure"

        /**
         * Registers the secure channel. Answers FALSE when the WebView
         * provider does not support `WebMessageListener` (runtime feature
         * detection — never assumed from the OS API level). The caller keeps
         * ordinary browsing either way; there is NO fallback to a weaker
         * JavaScript interface.
         *
         * @param allowedOrigin the EXACT https origin allowed (scheme+host+port) — derived from the build config.
         */
        fun attach(webView: WebView, allowedOrigin: Uri, backend: CmsJsBridge): Boolean {
            if (!androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.WEB_MESSAGE_LISTENER)) {
                return false
            }
            val canonicalOrigin = canonicalHttpsOrigin(allowedOrigin) ?: return false
            return try {
                WebViewCompat.addWebMessageListener(
                    webView,
                    JS_OBJECT_NAME,
                    setOf(canonicalOrigin.toString()),
                    SecureMessageBridge(canonicalOrigin, backend)
                )
                true
            } catch (error: Exception) {
                // A provider can advertise the feature and still fail the
                // registration (multi-process WebView, detached view …) —
                // fail closed: no bridge, honest unsupported state.
                android.util.Log.w(
                    "SecureMessageBridge",
                    "WebMessageListener registration failed; secure offline capabilities remain unavailable",
                    error
                )
                false
            }
        }

        /** True when this WebView provider can host the secure channel (the runtime feature probe). */
        fun isSupported(): Boolean =
            androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.WEB_MESSAGE_LISTENER)

        /** Canonicalizes an HTTPS URL/origin for WebView's origin-rule syntax. */
        internal fun canonicalHttpsOrigin(uri: Uri): Uri? {
            if (!uri.scheme.equals("https", ignoreCase = true)) return null
            val host = uri.host?.lowercase() ?: return null
            val port = if (uri.port == -1) 443 else uri.port
            if (port !in 1..65535) return null
            val authority = if (port == 443) host else "$host:$port"
            return Uri.parse("https://$authority")
        }
    }
}
