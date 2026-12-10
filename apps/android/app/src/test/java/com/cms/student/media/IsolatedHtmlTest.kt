package com.cms.student.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The ISOLATED offline HTML preparation — the pure string surgery the isolated
 * viewer feeds its WebView (Owner decision 2026-12). The contract:
 *  - the strict CSP meta rides immediately after `<head>` (or the document
 *    start when headless) — BEFORE any author script can run;
 *  - `default-src 'none'` + `connect-src 'none'` + `frame-src 'none'` +
 *    `base-uri 'none'` + `form-action 'none'` — data: URIs stay usable;
 *  - the offline-requirement shim rides the END of body — fetch/XHR/
 *    WebSocket/EventSource get wrapped so server-needing components show the
 *    plain Arabic message while the rest of the lesson keeps working;
 *  - the original document rides VERBATIM (never rewritten);
 *  - a blank document is returned untouched (nothing to isolate).
 */
class IsolatedHtmlTest {

    @Test
    fun `csp meta injects right after head - before author scripts`() {
        val document = "<html><head><script>window.a = 1;</script></head><body>د</body></html>"
        val prepared = IsolatedHtml.prepare(document)
        val headClose = prepared.indexOf("</head>")
        val cspPosition = prepared.indexOf(IsolatedHtml.CSP_META_FOR_TEST)
        val authorScript = prepared.indexOf("window.a = 1;")
        assertTrue("the CSP must exist", cspPosition >= 0)
        assertTrue("the CSP must precede every author script", cspPosition < authorScript)
        assertTrue("the CSP rides inside the head", cspPosition < headClose)
    }

    @Test
    fun `csp policy blocks network frames objects and forms - allows data uris`() {
        val policy = IsolatedHtml.CSP_POLICY
        assertTrue(policy.contains("default-src 'none'"))
        assertTrue(policy.contains("connect-src 'none'"))
        assertTrue(policy.contains("frame-src 'none'"))
        assertTrue(policy.contains("object-src 'none'"))
        assertTrue(policy.contains("base-uri 'none'"))
        assertTrue(policy.contains("form-action 'none'"))
        assertTrue(policy.contains("img-src data:"))
        assertTrue(policy.contains("script-src data: 'unsafe-inline'"))
    }

    @Test
    fun `headless document gets the csp first`() {
        val document = "<div>درس بدون رأس</div>"
        val prepared = IsolatedHtml.prepare(document)
        assertTrue(prepared.startsWith("<meta http-equiv"))
        assertTrue(prepared.contains("درس بدون رأس"))
    }

    @Test
    fun `the shim wraps fetch xhr websocket and eventsource with the Arabic notice`() {
        val document = "<html><head></head><body><div id=\"lesson\">محتوى</div></body></html>"
        val prepared = IsolatedHtml.prepare(document)
        val bodyClose = prepared.lastIndexOf("</body>")
        val shimStart = prepared.indexOf("window.fetch")
        assertTrue("the shim rides inside the body", shimStart in 0 until bodyClose)
        // every wrapped API
        listOf("window.fetch", "window.XMLHttpRequest", "window.WebSocket", "window.EventSource").forEach { api ->
            assertTrue("the shim must wrap $api", prepared.contains(api))
        }
        // the notice insertion decodes to the exact Arabic message
        val encoded = prepared.substringAfter("decodeURIComponent('").substringBefore("')")
        val decodedMarker = java.net.URLDecoder.decode(encoded, "UTF-8")
        assertEquals(IsolatedHtml.OFFLINE_REQUIRED_MESSAGE, decodedMarker)
    }

    @Test
    fun `the original document rides verbatim`() {
        val original = "<html><head><title>درس</title></head><body><p>فقرة أصلية</p><script>var x = 1;</script></body></html>"
        val prepared = IsolatedHtml.prepare(original)
        // stripping the two injected blocks must yield the original document
        val stripped = prepared
            .replace(IsolatedHtml.CSP_META_FOR_TEST, "")
            .replace(IsolatedHtml.SHIM_FOR_TEST, "")
        assertEquals(original, stripped)
    }

    @Test
    fun `blank documents are untouched`() {
        assertEquals("", IsolatedHtml.prepare(""))
        assertEquals("   ", IsolatedHtml.prepare("   "))
    }

    @Test
    fun `hasCsp detects an author-shipped policy`() {
        assertTrue(IsolatedHtml.hasCsp("""<html><head><meta http-equiv="Content-Security-Policy" content="default-src 'self'"></head></html>"""))
        assertFalse(IsolatedHtml.hasCsp("<html><head></head></html>"))
    }
}
