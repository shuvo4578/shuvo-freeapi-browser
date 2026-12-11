package com.freeapi.browser

import android.app.Activity
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.content.ContextCompat

/** Small transient message shown in the top-end corner of the current screen. */
object UiToast {

    private const val DURATION_MS = 2_200L

    fun show(activity: Activity, message: String) {
        if (activity.isFinishing) return
        val container = activity.findViewById<View>(android.R.id.content) as? ViewGroup ?: return
        container.findViewWithTag<View>(TAG)?.let { container.removeView(it) }

        val density = activity.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()

        val toast = TextView(activity).apply {
            tag = TAG
            text = message
            setTextColor(ContextCompat.getColor(activity, android.R.color.white))
            textSize = 13f
            maxLines = 3
            setPadding(dp(16), dp(10), dp(16), dp(10))
            background = GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(ContextCompat.getColor(context, R.color.toast_background))
            }
            elevation = dp(6).toFloat()
            alpha = 0f
        }
        val params = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            setMargins(dp(16), dp(64), dp(16), 0)
        }
        container.addView(toast, params)
        toast.animate().alpha(1f).setDuration(150).withEndAction {
            toast.animate()
                .alpha(0f)
                .setStartDelay(DURATION_MS)
                .setDuration(250)
                .withEndAction { container.removeView(toast) }
                .start()
        }.start()
    }

    private const val TAG = "ui-toast"
}
