package com.cms.student.media

import android.view.ActionMode
import android.widget.TextView

/**
 * Clipboard protection for PROTECTED study text (Owner decision 2026-12,
 * offline learning scope): every TextView that renders protected content —
 * reader text, question text, explanations, labels — is hardened against the
 * OS clipboard through every Android path:
 *
 *  1. `setTextIsSelectable(false)` — kills the text-selection handle path
 *     (no selection → no copy toolbar, no Ctrl+C keyboard path via selection);
 *  2. `isLongClickable = false` — kills the long-press context-menu path
 *     (the WebView-free text path has no context menu to suppress once this is
 *     off);
 *  3. a selection-ActionMode interceptor — if ANY selection somehow starts
 *     (accessibility service, exotic OEM path), the floating copy/share
 *     toolbar is never allowed to build (onCreateActionMode = false).
 *
 * What this deliberately does NOT touch: INPUT fields. Login, search, and
 * answer fields are EditTexts — paste stays fully functional there (the
 * owner decision: "Do not block paste into login, search, or answer fields").
 *
 * Honest scope (separate controls, separate tests — per the owner decision):
 * this protects the CLIPBOARD path only. FLAG_SECURE covers screenshots of
 * protected activities (with its documented limits — external cameras are out
 * of reach of any app control); server authorization, encryption-at-rest, and
 * origin isolation are their own layers and remain unchanged.
 */
object ProtectedText {

    /** Hardens one TextView that renders protected output text. */
    fun harden(view: TextView) {
        view.setTextIsSelectable(false)
        view.isLongClickable = false
        // Belt and braces: if a selection is somehow forced (accessibility,
        // OEM variants), the floating copy/share ActionMode never builds.
        view.customSelectionActionModeCallback = object : ActionMode.Callback {
            override fun onCreateActionMode(mode: ActionMode?, menu: android.view.Menu?): Boolean = false
            override fun onPrepareActionMode(mode: ActionMode?, menu: android.view.Menu?): Boolean = false
            override fun onActionItemClicked(mode: ActionMode?, item: android.view.MenuItem?): Boolean = false
            override fun onDestroyActionMode(mode: ActionMode?) = Unit
        }
    }

    /** Convenience for the app's programmatic-UI convention: `textView.protectedOutput()`. */
    fun TextView.protectedOutput(): TextView {
        harden(this)
        return this
    }
}
