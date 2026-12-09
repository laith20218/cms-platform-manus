package com.cms.student.shell

import android.app.Activity
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import com.cms.student.bridge.OfflineOpenDecisions

/**
 * Offline completion follow-up (Owner decision 10) — the tiled student
 * NAME + STUDENT NUMBER watermark over the NATIVE surfaces that render
 * protected content (the offline exam players and the media viewers), the
 * native twin of student-web's useWatermark overlay:
 *
 *  - rendered ONLY when the page published an identity (an older web bundle or
 *    a pre-login surface shows nothing — FLAG_SECURE stays the protection);
 *  - non-interactive: no view consumes touches, so the content below keeps
 *    working identically;
 *  - low opacity by design (a deterrent trace, not an obstacle).
 */
object WatermarkOverlay {

    private const val TILE_COUNT = 24
    /** ~4.5% opacity — a deterrent trace, not an obstacle. */
    private const val ALPHA = 11

    /** Attaches the tiled watermark over the activity's content (idempotent per tag). */
    fun attach(activity: Activity, identity: OfflineOpenDecisions.StudentIdentity?) {
        if (identity == null) return
        val content = activity.findViewById<ViewGroup>(android.R.id.content) ?: return
        if (content.findViewWithTag<View>(TAG) != null) return
        val line = OfflineOpenDecisions.watermarkLine(identity)
        val overlay = FrameLayout(activity).apply {
            tag = TAG
            // Never interactive — touches pass through to the content below.
            isClickable = false
            isFocusable = false
        }
        val tint = Color.argb(ALPHA, 0, 77, 91)
        repeat(TILE_COUNT) {
            overlay.addView(TextView(activity).apply {
                text = line
                textSize = 13f
                setTextColor(tint)
                rotation = -15f
                isClickable = false
                isFocusable = false
                val params = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
                params.gravity = when (it % 4) {
                    0 -> Gravity.TOP or Gravity.START
                    1 -> Gravity.TOP or Gravity.END
                    2 -> Gravity.BOTTOM or Gravity.START
                    else -> Gravity.BOTTOM or Gravity.END
                }
                params.setMargins(48, 64 + (it % 6) * 96, 48, 64 + (it % 6) * 96)
                layoutParams = params
            })
        }
        content.addView(
            overlay,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
    }

    private const val TAG = "cms-native-watermark"
}
