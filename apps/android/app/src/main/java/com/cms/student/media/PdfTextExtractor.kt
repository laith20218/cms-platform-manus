package com.cms.student.media

import java.io.File

/**
 * Offline PDF text extraction (Owner decision 2026-12 — the offline viewer's
 * permitted internal search tool). Apache PDFBox (Android port) extracts one
 * text block per page IN THE BACKGROUND — the viewer keeps rendering pages as
 * bitmaps (no text layer on screen: protected text cannot be selected into
 * the clipboard), and search works fully offline against the extracted map.
 *
 * Honest limits (disclosed, never faked):
 *  - a page without a text layer (scanned images) extracts an empty string —
 *    it simply never matches;
 *  - the extraction is best-effort per page: a page that fails to parse
 *    contributes no text, never crashes the viewer;
 *  - word-rectangle highlighting is NOT implemented offline (the online pdf.js
 *    player owns the study-tools surface) — search jumps to the matching page.
 */
object PdfTextExtractor {

    @Volatile
    private var pdfBoxInitialized = false

    /** PDFBox needs the application context once; the caller supplies it. */
    fun ensureInitialized(context: android.content.Context) {
        if (pdfBoxInitialized) return
        synchronized(this) {
            if (pdfBoxInitialized) return
            com.tom_roush.pdfbox.android.PDFBoxResourceLoader.init(context.applicationContext)
            pdfBoxInitialized = true
        }
    }

    /** Extracts the page→text map (0-based page indexes — the ListView rows are 0-based). */
    fun extractAll(context: android.content.Context, file: File): Map<Int, String> {
        ensureInitialized(context)
        return runCatching {
            // PDFBox 2.x Android port: the static load(File) API.
            com.tom_roush.pdfbox.pdmodel.PDDocument.load(file).use { document ->
                val result = mutableMapOf<Int, String>()
                for (pageIndex in 0 until document.numberOfPages) {
                    val text: String = runCatching {
                        val stripper = com.tom_roush.pdfbox.text.PDFTextStripper()
                        stripper.startPage = pageIndex + 1
                        stripper.endPage = pageIndex + 1
                        stripper.getText(document) ?: ""
                    }.getOrDefault("")
                    result[pageIndex] = text
                }
                result
            }
        }.getOrDefault(emptyMap())
    }
}
