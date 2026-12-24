package com.agent.lite

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.math.abs

/**
 * Floating Window Capsule (`SYSTEM_ALERT_WINDOW` with `TYPE_ACCESSIBILITY_OVERLAY` fallback):
 * - Displays real-time cross-app UI automation step status on top of any foreground app
 * - Draggable along the screen so it never blocks target UI controls
 * - Provides an instant red "停止" (Emergency Stop) button to abort Agent automation immediately
 * - Temporarily hides during 100~350ms `dispatchGesture` strokes so Android 12+ untrusted-touch rules never block gestures
 */
object E2FloatingOverlay {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var rootView: LinearLayout? = null
    private var statusTextView: TextView? = null
    private var stopButtonView: TextView? = null
    private var activeWindowManager: WindowManager? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    @Volatile
    var onEmergencyStop: (() -> Unit)? = null

    private val delayedDismissRunnable = Runnable { dismiss() }

    fun canDrawSystemOverlay(context: Context): Boolean =
        Settings.canDrawOverlays(context)

    fun openOverlayPermissionSettings(context: Context) {
        runCatching {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:${context.packageName}")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }.onFailure {
            runCatching {
                val fallback = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(fallback)
            }
        }
    }

    fun showOrUpdate(appContext: Context, statusText: String, isZh: Boolean = true) {
        mainHandler.removeCallbacks(delayedDismissRunnable)
        mainHandler.post {
            mainHandler.removeCallbacks(delayedDismissRunnable)
            ensureAttachedOnMain(appContext, isZh)
            statusTextView?.text = statusText
            stopButtonView?.text = if (isZh) "停止" else "STOP"
            rootView?.visibility = View.VISIBLE
        }
    }

    fun setHiddenDuringGesture(hidden: Boolean) {
        mainHandler.post {
            rootView?.visibility = if (hidden) View.INVISIBLE else View.VISIBLE
        }
    }

    fun dismiss() {
        mainHandler.removeCallbacks(delayedDismissRunnable)
        com.agent.lite.screen.E2InkOverlay.clearAndDismiss()
        mainHandler.post {
            mainHandler.removeCallbacks(delayedDismissRunnable)
            val v = rootView
            val wm = activeWindowManager
            if (v != null && wm != null) {
                runCatching { wm.removeViewImmediate(v) }
            }
            rootView = null
            statusTextView = null
            stopButtonView = null
            activeWindowManager = null
            layoutParams = null
        }
    }

    fun dismissDelayed(delayMs: Long = 1400L) {
        mainHandler.removeCallbacks(delayedDismissRunnable)
        mainHandler.postDelayed(delayedDismissRunnable, delayMs)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun ensureAttachedOnMain(appContext: Context, isZh: Boolean) {
        if (rootView != null && activeWindowManager != null) return

        val hasSystemOverlay = Settings.canDrawOverlays(appContext)
        val a11yService = E2AccessibilityService.instance

        val targetContext: Context
        val windowType: Int
        if (hasSystemOverlay) {
            targetContext = appContext
            windowType = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else if (a11yService != null) {
            targetContext = a11yService
            windowType = WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        } else {
            return
        }

        val wm = targetContext.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        val density = targetContext.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        val pillBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(22).toFloat()
            setColor(Color.parseColor("#E8161820"))
            setStroke(dp(1), Color.parseColor("#556B85FF"))
        }

        val dotView = View(targetContext).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#6B85FF"))
            }
            layoutParams = LinearLayout.LayoutParams(dp(8), dp(8)).apply {
                marginEnd = dp(8)
            }
        }

        val labelView = TextView(targetContext).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = dp(190)
            text = if (isZh) "E2 正在执行屏幕操作..." else "E2 Automating..."
        }

        val stopBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(14).toFloat()
            setColor(Color.parseColor("#E53935"))
        }

        val stopBtn = TextView(targetContext).apply {
            background = stopBg
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            paint.isFakeBoldText = true
            setPadding(dp(10), dp(4), dp(10), dp(4))
            text = if (isZh) "停止" else "STOP"
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dp(10)
            }
            setOnClickListener {
                onEmergencyStop?.invoke()
                dismiss()
                Toast.makeText(
                    appContext,
                    if (isZh) "已停止 E2 Core 屏幕自动化" else "E2 Core UI automation stopped",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        val container = LinearLayout(targetContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = pillBg
            setPadding(dp(14), dp(8), dp(8), dp(8))
            elevation = dp(6).toFloat()
            addView(dotView)
            addView(labelView)
            addView(stopBtn)
        }

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            windowType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = 0
            y = dp(46)
        }

        // Support smooth dragging so user can reposition capsule anywhere
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        container.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = lp.x
                    startY = lp.y
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downRawX).toInt()
                    val dy = (event.rawY - downRawY).toInt()
                    if (abs(dx) > 4 || abs(dy) > 4) {
                        lp.x = startX + dx
                        lp.y = (startY + dy).coerceAtLeast(dp(24))
                        runCatching { wm.updateViewLayout(container, lp) }
                    }
                    true
                }
                else -> false
            }
        }

        runCatching {
            wm.addView(container, lp)
            rootView = container
            statusTextView = labelView
            stopButtonView = stopBtn
            activeWindowManager = wm
            layoutParams = lp
        }
    }
}
