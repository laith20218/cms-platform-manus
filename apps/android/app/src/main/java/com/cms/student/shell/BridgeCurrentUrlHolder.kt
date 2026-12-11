package com.cms.student.shell

import java.util.concurrent.atomic.AtomicReference

/**
 * Thread-safe main-frame URL holder for the two audited JS bridges
 * ([com.cms.student.bridge.CmsJsBridge], [com.cms.student.bridge.OfflineExamBridge]).
 *
 * Problem being fixed (observed on device): every `@JavascriptInterface` method
 * executes on the WebView's dedicated **JavaBridge** background thread, and the
 * bridges consulted the current page URL through `currentUrl = { webView.url }`.
 * `WebView.getUrl()` is a UI-thread API — reading it from the JavaBridge thread
 * ended the very first `window.CmsNative.hasNativeShell()` call in a Java
 * exception instead of a clean `true`/`false`.
 *
 * The fix: [WebViewHost] reports the main-frame URL on the UI thread (from
 * `onPageStarted`) into this holder, and the activities wire the bridges with
 * `currentUrl = { holder.current() }`. A bridge call on the JavaBridge thread
 * now reads only the [AtomicReference] — it never touches the WebView, so no
 * thread check can fire and no UI object is reached from a background thread.
 *
 * SECURITY — what this holder is and is NOT:
 *  - It is a *navigation-policy guard*: "is the main frame on the allowlisted
 *    HTTPS origin?" It gates every bridge method with the SAME
 *    [ShellUrlPolicy] that governs navigation, exactly as before.
 *  - It is NOT proof of the calling frame's identity. `addJavascriptInterface`
 *    exposes the object to EVERY frame of the page (iframes included), and
 *    Android's WebView documentation explicitly warns that the page URL is not
 *    a reliable way to identify the calling frame. A malicious iframe inside an
 *    allowlisted page could still call these methods while the holder shows the
 *    main frame's allowed URL. That residual risk predates this change (the
 *    previous `webView.url` read had exactly the same semantics) and is
 *    accepted deliberately: the bridge's readable surface is installation
 *    metadata, cache/package/episode metadata and the student's OWN entitled
 *    content — no tokens, no paths, no cross-student data — and every action
 *    re-validates server-side (native session + signed entitlement). Any
 *    stronger origin binding (e.g. `WebViewCompat.addWebMessageListener` /
 * `WebMessagePort` with explicit origin rules) is a separate, audited change:
 *    it constrains the injected surface itself and must not be smuggled in
 *    through a threading fix.
 *  - Stale values never become an access grant: the owning Activity calls
 *    [clear] on destroy, so after the WebView dies the bridges answer their
 *    fail-closed defaults (`denied_origin`) instead of trusting an old URL.
 */
class BridgeCurrentUrlHolder {

    private val url = AtomicReference<String?>(null)

    /** UI-thread write — the [WebViewHost] `onPageStarted` callback. */
    fun update(value: String?) {
        url.set(value)
    }

    /** Any-thread read (the JavaBridge thread) — never touches the WebView. */
    fun current(): String? = url.get()

    /**
     * Lifecycle teardown — the owning Activity clears the holder before its
     * WebView is destroyed, so a stored URL can never authorize a bridge call
     * once the screen (and its navigation state) is gone.
     */
    fun clear() {
        url.set(null)
    }
}
