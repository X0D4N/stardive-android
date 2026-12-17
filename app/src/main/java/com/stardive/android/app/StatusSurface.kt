package com.stardive.android.app

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import com.stardive.android.protocol.AgentPhase
import com.stardive.android.protocol.AgentStatus

/**
 * The floating chip that shows what Stardive is doing, in place of the iOS Dynamic Island.
 *
 * It is an overlay window, so it stays visible over other apps, which is where the agent works.
 * Android requires the user to allow overlays once (Settings, "Display over other apps"); without
 * that the chip is skipped and the ongoing notification carries the same status.
 */
class StatusSurface(private val context: Context) {
    private var root: LinearLayout? = null
    private var label: TextView? = null
    private var detail: TextView? = null
    private var params: WindowManager.LayoutParams? = null

    private val manager: WindowManager?
        get() = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager

    val isShowing: Boolean get() = root != null

    fun update(status: AgentStatus) {
        if (status.phase == AgentPhase.listening && status.detail.isEmpty()) {
            hide()
            return
        }
        if (!ensureView()) return
        val countdown = status.countdown
        label?.text = if (countdown != null) "${status.label} ${countdown.toInt()}" else status.label
        detail?.text = status.detail
        detail?.visibility = if (status.detail.isEmpty()) View.GONE else View.VISIBLE
        val accent = when (status.phase) {
            AgentPhase.error -> Color.parseColor("#FF6B6B")
            AgentPhase.done -> Color.parseColor("#7BE7A1")
            AgentPhase.confirming -> Color.parseColor("#FFC65C")
            else -> Color.parseColor("#7BE7F0")
        }
        label?.setTextColor(accent)
    }

    fun hide() {
        val view = root ?: return
        try {
            manager?.removeView(view)
        } catch (ignored: IllegalArgumentException) {
            // Already gone.
        }
        root = null
        params = null
    }

    private fun ensureView(): Boolean {
        if (root != null) return true
        if (!canDrawOverlays(context)) return false
        val windowManager = manager ?: return false
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(28, 14, 28, 16)
            setBackgroundColor(Color.parseColor("#E6101014"))
        }
        val title = TextView(context).apply {
            typeface = Typeface.DEFAULT_BOLD
            textSize = 13f
            setTextColor(Color.parseColor("#7BE7F0"))
        }
        val body = TextView(context).apply {
            textSize = 12f
            setTextColor(Color.parseColor("#DDDDDD"))
            maxLines = 3
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        container.addView(title)
        container.addView(body)
        val layout = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = 60
        }
        return try {
            windowManager.addView(container, layout)
            root = container
            label = title
            detail = body
            params = layout
            true
        } catch (error: Exception) {
            false
        }
    }

    companion object {
        fun canDrawOverlays(context: Context): Boolean = Settings.canDrawOverlays(context)
    }
}
