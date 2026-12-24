package com.cms.student.media

/**
 * Isolated offline HTML preparation (Owner decision 2026-12 — offline
 * question-bank scope): PURE string surgery on a cached HTML lesson before it
 * enters the ISOLATED WebView. No Android types — fully JVM-testable.
 *
 * The isolation contract (the isolated viewer enforces the transport side):
 *  - a strict CONTENT SECURITY POLICY meta rides the document head:
 *    `default-src 'none'` — no external anything; data: URIs stay usable
 *    (inlined images/styles the package carried); `connect-src 'none'`
 *    makes network XHR/fetch fail closed even before the transport block;
 *  - an EARLY SHIM wraps `fetch`, `XMLHttpRequest`, `WebSocket` and
 *    `EventSource`: components that call them get the plain Arabic message
 *    «يتطلب هذا الجزء اتصالًا بالإنترنت» inserted next to the caller while
 *    the rest of the lesson keeps working;
 *  - the rest of the document rides VERBATIM — never re-written, never
 *    "sanitized" into something the author did not ship.
 *
 * The CSP is inserted after `<head>` and the shim immediately after the CSP,
 * before authored scripts can make requests or retain API references.
 */
object IsolatedHtml {

    /** The plain Arabic message the shim inserts next to a server-needing component. */
    const val OFFLINE_REQUIRED_MESSAGE = "يتطلب هذا الجزء اتصالًا بالإنترنت"

    const val CSP_POLICY =
        "default-src 'none'; " +
            "img-src data:; " +
            "style-src data: 'unsafe-inline'; " +
            "script-src data: 'unsafe-inline'; " +
            "media-src data:; " +
            "font-src data:; " +
            "connect-src 'none'; " +
            "frame-src 'none'; " +
            "object-src 'none'; " +
            "base-uri 'none'; " +
            "form-action 'none'"

    private const val CSP_META =
        "<meta http-equiv=\"Content-Security-Policy\" content=\"$CSP_POLICY\">"

    /** Test-visible alias of the injected CSP meta block (the verbatim-ride test strips it). */
    const val CSP_META_FOR_TEST = "<meta http-equiv=\"Content-Security-Policy\" content=\"$CSP_POLICY\">"

    /** The shim source — shared by the private injection const and the test alias. */
    private const val SHIM_SOURCE = """
<script>
(function() {
  'use strict';
  var selectionStyle = document.createElement('style');
  selectionStyle.textContent = 'html,body,body *{-webkit-user-select:none!important;user-select:none!important}input,textarea,select,[contenteditable="true"],[contenteditable=""],[contenteditable="true"] *,[contenteditable=""] *{-webkit-user-select:text!important;user-select:text!important}';
  (document.head || document.documentElement).appendChild(selectionStyle);
  function noticeNear(el) {
    try {
      var host = el && el.parentElement ? el.parentElement : (document.body || document.documentElement);
      if (host && host.getAttribute('data-cms-offline-notice') === '1') return;
      var box = document.createElement('div');
      box.setAttribute('dir', 'rtl');
      box.setAttribute('data-cms-offline-notice', '1');
      box.textContent = decodeURIComponent('%D9%8A%D8%AA%D8%B7%D9%84%D8%A8%20%D9%87%D8%B0%D8%A7%20%D8%A7%D9%84%D8%AC%D8%B2%D8%A1%20%D8%A7%D8%AA%D8%B5%D8%A7%D9%84%D9%8B%D8%A7%20%D8%A8%D8%A7%D9%84%D8%A5%D9%86%D8%AA%D8%B1%D9%86%D8%AA');
      box.style.cssText = 'position:relative;display:block;margin:6px 0;padding:6px 10px;background:#FEF3C7;border:1px solid #D97706;border-radius:6px;color:#92400E;font-family:sans-serif;font-size:14px;';
      host.appendChild(box);
      if (host) host.setAttribute('data-cms-offline-notice', '1');
    } catch (e) { /* the lesson keeps working no matter what */ }
  }
  var callerOf = function() {
    try { return document.activeElement || document.body || document.documentElement; } catch (e) { return document.body || document.documentElement; }
  };
  // CSP remains the fail-closed backstop when a component invokes a reference
  // captured before the wrappers (or otherwise bypasses the replaced globals).
  document.addEventListener('securitypolicyviolation', function(event) {
    if (event.effectiveDirective && event.effectiveDirective.indexOf('connect-src') === 0) {
      noticeNear(callerOf());
    }
  }, true);
  // Do not copy or cut lesson text into the system clipboard. Paste is
  // intentionally untouched so login/search/answer fields remain usable.
  function blockClipboardWrite(event) {
    try { event.preventDefault(); } catch (e) { /* no-op */ }
  }
  document.addEventListener('copy', blockClipboardWrite, true);
  document.addEventListener('cut', blockClipboardWrite, true);
  if (typeof window.fetch === 'function') {
    window.fetch = function() {
      noticeNear(callerOf());
      return Promise.reject(new TypeError('blocked: offline isolated content'));
    };
  }
  if (typeof window.XMLHttpRequest === 'function') {
    window.XMLHttpRequest = function() {
      noticeNear(callerOf());
      throw new TypeError('blocked: offline isolated content');
    };
  }
  if (typeof window.WebSocket === 'function') {
    window.WebSocket = function() {
      noticeNear(callerOf());
      throw new TypeError('blocked: offline isolated content');
    };
  }
  if (typeof window.EventSource === 'function') {
    window.EventSource = function() {
      noticeNear(callerOf());
      throw new TypeError('blocked: offline isolated content');
    };
  }
})();
</script>
"""

    private val SHIM: String = SHIM_SOURCE.trimIndent() + "\n"

    /** Test-visible alias: exactly what the injector appends. */
    val SHIM_FOR_TEST: String = SHIM

    /** True when the document already carries its own CSP meta. */
    fun hasCsp(document: String): Boolean =
        document.contains("http-equiv=\"Content-Security-Policy\"", ignoreCase = true) ||
            document.contains("http-equiv='Content-Security-Policy'", ignoreCase = true)

    /** Builds the isolated document: CSP and shim before all authored scripts. */
    fun prepare(document: String): String {
        if (document.isBlank()) return document
        val headIndex = document.indexOf("<head", ignoreCase = true)
        val headEnd = if (headIndex >= 0) {
            val close = document.indexOf('>', headIndex)
            if (close >= 0) close + 1 else headIndex
        } else -1

        val withCsp = if (headEnd > 0) {
            document.substring(0, headEnd) + CSP_META + document.substring(headEnd)
        } else {
            CSP_META + document
        }

        // Place interception after the injected CSP and before any page script.
        val cspEnd = withCsp.indexOf(CSP_META) + CSP_META.length
        return if (cspEnd >= CSP_META.length) {
            withCsp.substring(0, cspEnd) + SHIM + withCsp.substring(cspEnd)
        } else {
            withCsp + SHIM
        }
    }
}
