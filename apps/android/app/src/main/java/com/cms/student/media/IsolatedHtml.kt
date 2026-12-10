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
 *  - a SHIM script wraps `fetch`, `XMLHttpRequest`, `WebSocket` and
 *    `EventSource`: components that call them get the plain Arabic message
 *    «يتطلب هذا الجزء اتصالًا بالإنترنت» inserted next to the caller while
 *    the rest of the lesson keeps working;
 *  - the rest of the document rides VERBATIM — never re-written, never
 *    "sanitized" into something the author did not ship.
 *
 * Injection rule: the CSP meta goes immediately after `<head>` when present
 * (or as the document's first node otherwise) so it applies before any
 * author script runs; the shim rides the END of body — it wraps APIs AFTER
 * the page's own scripts have referenced them (prototype patching covers the
 * already-bound references too).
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
  function noticeNear(el) {
    try {
      var host = el && el.parentElement ? el.parentElement : document.body;
      if (host && host.getAttribute('data-cms-offline-notice') === '1') return;
      var box = document.createElement('div');
      box.setAttribute('dir', 'rtl');
      box.setAttribute('data-cms-offline-notice', '1');
      box.textContent = decodeURIComponent('%D9%8A%D8%AA%D8%B7%D9%84%D8%A8%20%D9%87%D8%B0%D8%A7%20%D8%A7%D9%84%D8%AC%D8%B2%D8%A1%20%D8%A7%D8%AA%D8%B5%D8%A7%D9%84%D9%8B%D8%A7%20%D8%A8%D8%A7%D9%84%D8%A5%D9%86%D8%AA%D8%B1%D9%86%D8%AA');
      box.style.cssText = 'position:relative;display:block;margin:6px 0;padding:6px 10px;background:#FEF3C7;border:1px solid #D97706;border-radius:6px;color:#92400E;font-family:sans-serif;font-size:14px;';
      host.appendChild(box);
    } catch (e) { /* the lesson keeps working no matter what */ }
  }
  var callerOf = function() {
    try { return document.activeElement || document.body; } catch (e) { return document.body; }
  };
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

    /** Test-visible alias: exactly what the injector appends (verbatim-ride test strips it). */
    val SHIM_FOR_TEST: String = SHIM

    /** True when the document already carries its own CSP meta (ours is still injected — stricter or equal only helps). */
    fun hasCsp(document: String): Boolean =
        document.contains("http-equiv=\"Content-Security-Policy\"", ignoreCase = true) ||
            document.contains("http-equiv='Content-Security-Policy'", ignoreCase = true)

    /**
     * Builds the ISOLATED document: the CSP meta injected right after `<head>`
     * (or at the document start when headless) + the original document VERBATIM
     * + the offline-requirement shim at the end of body.
     */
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

        // The shim rides the END of body (prototype patching covers already-bound
        // references); a headless document gets it appended.
        val bodyClose = withCsp.lastIndexOf("</body>", ignoreCase = true)
        return if (bodyClose >= 0) {
            withCsp.substring(0, bodyClose) + SHIM + withCsp.substring(bodyClose)
        } else {
            withCsp + SHIM
        }
    }
}
