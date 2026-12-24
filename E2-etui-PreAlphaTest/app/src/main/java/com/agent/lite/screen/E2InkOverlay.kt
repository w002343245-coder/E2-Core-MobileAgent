package com.agent.lite.screen

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import com.agent.lite.E2AccessibilityService
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * Click-through visual feedback overlay inspired by Freefall's `InkOverlay`.
 * Uses `FLAG_NOT_FOCUSABLE or FLAG_NOT_TOUCHABLE` so touches pass straight through to underlying apps,
 * and detaches automatically when animations finish so zero idle window remains on screen.
 */
object E2InkOverlay {

    private sealed interface InkMark {
        val createdAtMs: Long
        val durationMs: Long
    }

    private data class TapRippleMark(
        val cx: Float,
        val cy: Float,
        val bounds: RectF?,
        val label: String,
        override val createdAtMs: Long,
        override val durationMs: Long = 720L
    ) : InkMark

    private data class GestureTrailMark(
        val startX: Float,
        val startY: Float,
        val endX: Float,
        val endY: Float,
        val secondStartX: Float? = null,
        val secondStartY: Float? = null,
        val secondEndX: Float? = null,
        val secondEndY: Float? = null,
        val label: String,
        override val createdAtMs: Long,
        override val durationMs: Long = 780L
    ) : InkMark

    private val mainHandler = Handler(Looper.getMainLooper())
    private val activeMarks = ArrayList<InkMark>(8)
    private var canvasView: InkCanvasView? = null
    private var windowManager: WindowManager? = null
    private var animator: ValueAnimator? = null

    private val detachRunnable = Runnable { clearAndDismissOnMain() }

    fun showTapRipple(
        context: Context,
        x: Int,
        y: Int,
        bounds: Rect? = null,
        label: String = "",
        enabled: Boolean = true
    ) {
        if (!enabled || x < 0 || y < 0) return
        val rectF = bounds?.takeIf { it.width() > 4 && it.height() > 4 }?.let {
            RectF(it.left.toFloat(), it.top.toFloat(), it.right.toFloat(), it.bottom.toFloat())
        }
        enqueueMark(
            context,
            TapRippleMark(
                cx = x.toFloat(),
                cy = y.toFloat(),
                bounds = rectF,
                label = label.take(26),
                createdAtMs = System.currentTimeMillis()
            )
        )
    }

    fun showGestureTrail(
        context: Context,
        startX: Int,
        startY: Int,
        endX: Int,
        endY: Int,
        secondStartX: Int? = null,
        secondStartY: Int? = null,
        secondEndX: Int? = null,
        secondEndY: Int? = null,
        label: String = "",
        enabled: Boolean = true
    ) {
        if (!enabled) return
        enqueueMark(
            context,
            GestureTrailMark(
                startX = startX.toFloat(),
                startY = startY.toFloat(),
                endX = endX.toFloat(),
                endY = endY.toFloat(),
                secondStartX = secondStartX?.toFloat(),
                secondStartY = secondStartY?.toFloat(),
                secondEndX = secondEndX?.toFloat(),
                secondEndY = secondEndY?.toFloat(),
                label = label.take(26),
                createdAtMs = System.currentTimeMillis()
            )
        )
    }

    fun clearAndDismiss() {
        mainHandler.post { clearAndDismissOnMain() }
    }

    private fun enqueueMark(context: Context, mark: InkMark) {
        mainHandler.post {
            if (!ensureAttachedOnMain(context)) return@post
            if (activeMarks.size >= 6) activeMarks.removeAt(0)
            activeMarks.add(mark)
            startLoopOnMain()
            mainHandler.removeCallbacks(detachRunnable)
            mainHandler.postDelayed(detachRunnable, mark.durationMs + 180L)
        }
    }

    private fun ensureAttachedOnMain(appContext: Context): Boolean {
        if (canvasView != null && windowManager != null) return true

        val hasOverlay = runCatching { Settings.canDrawOverlays(appContext) }.getOrDefault(false)
        val a11y = E2AccessibilityService.instance

        val hostCtx: Context
        val winType: Int
        if (hasOverlay) {
            hostCtx = appContext.applicationContext
            winType = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else if (a11y != null) {
            hostCtx = a11y
            winType = WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        } else {
            return false
        }

        val wm = hostCtx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return false
        val view = InkCanvasView(hostCtx)
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            winType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }

        return runCatching {
            wm.addView(view, lp)
            canvasView = view
            windowManager = wm
            true
        }.getOrDefault(false)
    }

    private fun startLoopOnMain() {
        canvasView?.invalidate()
        if (animator?.isRunning == true) return
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 800L
            repeatCount = ValueAnimator.INFINITE
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                val now = System.currentTimeMillis()
                activeMarks.removeAll { now - it.createdAtMs > it.durationMs }
                canvasView?.invalidate()
                if (activeMarks.isEmpty()) {
                    cancel()
                }
            }
            start()
        }
    }

    private fun clearAndDismissOnMain() {
        mainHandler.removeCallbacks(detachRunnable)
        animator?.cancel()
        animator = null
        activeMarks.clear()
        val v = canvasView
        val wm = windowManager
        if (v != null && wm != null) {
            runCatching { wm.removeViewImmediate(v) }
        }
        canvasView = null
        windowManager = null
    }

    private class InkCanvasView(context: Context) : View(context) {
        private val density = context.resources.displayMetrics.density
        private fun dp(v: Float): Float = v * density

        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(2.5f)
            color = Color.parseColor("#6B85FF")
        }
        private val fillDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#00E5FF")
        }
        private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(2f)
            color = Color.parseColor("#00E5FF")
        }
        private val trailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            strokeWidth = dp(3.5f)
            color = Color.parseColor("#6B85FF")
        }
        private val pillBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#DD161822")
        }
        private val pillTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = dp(11.5f)
            isFakeBoldText = true
        }
        private val arrowPath = Path()

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val now = System.currentTimeMillis()
            for (mark in activeMarks) {
                val p = ((now - mark.createdAtMs).toFloat() / mark.durationMs.toFloat()).coerceIn(0f, 1f)
                val alpha = ((1f - p) * 235f).toInt().coerceIn(0, 255)
                when (mark) {
                    is TapRippleMark -> drawTapMark(canvas, mark, p, alpha)
                    is GestureTrailMark -> drawTrailMark(canvas, mark, p, alpha)
                }
            }
        }

        private fun drawTapMark(canvas: Canvas, m: TapRippleMark, p: Float, alpha: Int) {
            m.bounds?.let { b ->
                boxPaint.alpha = (alpha * 0.85f).toInt()
                canvas.drawRoundRect(b, dp(8f), dp(8f), boxPaint)
            }
            ringPaint.alpha = alpha
            val outerR = dp(12f) + dp(34f) * p
            canvas.drawCircle(m.cx, m.cy, outerR, ringPaint)

            val innerR = dp(6f) + dp(16f) * p
            ringPaint.alpha = (alpha * 0.65f).toInt()
            canvas.drawCircle(m.cx, m.cy, innerR, ringPaint)

            fillDotPaint.alpha = alpha
            canvas.drawCircle(m.cx, m.cy, dp(5f) * (1f - p * 0.4f), fillDotPaint)

            if (m.label.isNotBlank()) {
                drawCallout(canvas, m.cx, (m.bounds?.top ?: m.cy) - dp(16f), m.label, alpha)
            }
        }

        private fun drawTrailMark(canvas: Canvas, m: GestureTrailMark, p: Float, alpha: Int) {
            trailPaint.alpha = alpha
            drawSingleArrow(canvas, m.startX, m.startY, m.endX, m.endY, p)
            if (m.secondStartX != null && m.secondStartY != null && m.secondEndX != null && m.secondEndY != null) {
                drawSingleArrow(canvas, m.secondStartX, m.secondStartY, m.secondEndX, m.secondEndY, p)
            }
            if (m.label.isNotBlank()) {
                val midX = (m.startX + m.endX) * 0.5f
                val midY = (m.startY + m.endY) * 0.5f - dp(18f)
                drawCallout(canvas, midX, midY, m.label, alpha)
            }
        }

        private fun drawSingleArrow(canvas: Canvas, sx: Float, sy: Float, ex: Float, ey: Float, p: Float) {
            val tipP = (p * 1.6f).coerceIn(0.15f, 1f)
            val cx = sx + (ex - sx) * tipP
            val cy = sy + (ey - sy) * tipP
            canvas.drawLine(sx, sy, cx, cy, trailPaint)

            val angle = atan2((cy - sy).toDouble(), (cx - sx).toDouble())
            val headLen = dp(11f)
            val wing = Math.toRadians(28.0)
            arrowPath.reset()
            arrowPath.moveTo(cx, cy)
            arrowPath.lineTo(
                (cx - headLen * cos(angle - wing)).toFloat(),
                (cy - headLen * sin(angle - wing)).toFloat()
            )
            arrowPath.moveTo(cx, cy)
            arrowPath.lineTo(
                (cx - headLen * cos(angle + wing)).toFloat(),
                (cy - headLen * sin(angle + wing)).toFloat()
            )
            canvas.drawPath(arrowPath, trailPaint)
        }

        private fun drawCallout(canvas: Canvas, anchorX: Float, anchorY: Float, text: String, alpha: Int) {
            val textW = pillTextPaint.measureText(text)
            val padH = dp(8f)
            val padV = dp(5f)
            val boxW = textW + padH * 2
            val boxH = dp(22f)
            val left = (anchorX - boxW * 0.5f).coerceIn(dp(8f), (width - boxW - dp(8f)).coerceAtLeast(dp(8f)))
            val top = (anchorY - boxH).coerceAtLeast(dp(28f))
            val rect = RectF(left, top, left + boxW, top + boxH)

            pillBgPaint.alpha = (alpha * 0.9f).toInt()
            pillTextPaint.alpha = alpha
            canvas.drawRoundRect(rect, dp(11f), dp(11f), pillBgPaint)
            val fm = pillTextPaint.fontMetrics
            val baseline = rect.centerY() - (fm.ascent + fm.descent) * 0.5f
            canvas.drawText(text, left + padH, baseline, pillTextPaint)
        }
    }
}
