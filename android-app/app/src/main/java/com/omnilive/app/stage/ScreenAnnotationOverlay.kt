package com.omnilive.app.stage

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * Full-screen touch-transparent accessibility overlay (FLAG_NOT_TOUCHABLE) rendering:
 * 1. Bidirectional AI On-Screen Teaching Annotations (box / circle / arrow / label / spotlight)
 * 2. Futuristic Tap Pulse Ripple & Long-Press Charge Ring on AI clicks
 * 3. Glowing Drag / Swipe Light Trail with directional arrowhead
 */
class ScreenAnnotationOverlay(private val serviceContext: Context) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var canvasView: OverlayCanvasView? = null
    private var autoClearRunnable: Runnable? = null
    @Volatile private var hasActiveAnnotations = false

    fun hasAnnotations(): Boolean = hasActiveAnnotations

    fun setAnnotations(
        annotations: List<ScreenAnnotation>,
        clearPrevious: Boolean = true,
        autoFadeSec: Int = 18,
        onCountChanged: ((Int) -> Unit)? = null
    ) {
        mainHandler.post {
            val view = ensureAttached() ?: return@post
            autoClearRunnable?.let { mainHandler.removeCallbacks(it) }
            view.setAnnotations(annotations, clearPrevious)
            val count = view.annotationCount()
            hasActiveAnnotations = count > 0
            onCountChanged?.invoke(count)

            if (count > 0 && autoFadeSec > 0) {
                val r = Runnable {
                    clearAnnotations(onCountChanged)
                }
                autoClearRunnable = r
                mainHandler.postDelayed(r, autoFadeSec.coerceIn(3, 120) * 1000L)
            } else if (count == 0) {
                maybeDetachIfIdle()
            }
        }
    }

    fun clearAnnotations(onCountChanged: ((Int) -> Unit)? = null) {
        mainHandler.post {
            autoClearRunnable?.let { mainHandler.removeCallbacks(it) }
            autoClearRunnable = null
            canvasView?.clearAnnotations()
            hasActiveAnnotations = false
            onCountChanged?.invoke(0)
            maybeDetachIfIdle()
        }
    }

    fun showTapPulse(x: Float, y: Float, isLongPress: Boolean = false) {
        mainHandler.post {
            val view = ensureAttached() ?: return@post
            view.triggerTapPulse(x, y, isLongPress) {
                maybeDetachIfIdle()
            }
        }
    }

    fun showDragTrail(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long = 450L) {
        mainHandler.post {
            val view = ensureAttached() ?: return@post
            view.triggerDragTrail(x1, y1, x2, y2, durationMs) {
                maybeDetachIfIdle()
            }
        }
    }

    fun setTemporarilyHidden(hidden: Boolean) {
        mainHandler.post {
            canvasView?.visibility = if (hidden) View.INVISIBLE else View.VISIBLE
        }
    }

    fun destroy() {
        mainHandler.post {
            autoClearRunnable?.let { mainHandler.removeCallbacks(it) }
            autoClearRunnable = null
            hasActiveAnnotations = false
            val v = canvasView ?: return@post
            canvasView = null
            v.cancelAnimations()
            runCatching {
                val wm = serviceContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                wm.removeViewImmediate(v)
            }
        }
    }

    private fun ensureAttached(): OverlayCanvasView? {
        canvasView?.let { return it }
        return runCatching {
            val wm = serviceContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val view = OverlayCanvasView(serviceContext)
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
            }
            wm.addView(view, params)
            canvasView = view
            view
        }.onFailure {
            Log.w("OmniLive", "ScreenAnnotationOverlay attach failed: ${it.message}")
        }.getOrNull()
    }

    private fun maybeDetachIfIdle() {
        val v = canvasView ?: return
        if (v.isIdle()) {
            canvasView = null
            runCatching {
                val wm = serviceContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                wm.removeViewImmediate(v)
            }
        }
    }

    private class OverlayCanvasView(ctx: Context) : View(ctx) {
        private val density = ctx.resources.displayMetrics.density
        private val annotations = mutableListOf<ScreenAnnotation>()

        private var pulseX = 0f
        private var pulseY = 0f
        private var pulseProgress = -1f
        private var pulseLongPress = false
        private var pulseAnim: ValueAnimator? = null

        private var dragStartX = 0f
        private var dragStartY = 0f
        private var dragEndX = 0f
        private var dragEndY = 0f
        private var dragProgress = -1f
        private var dragAnim: ValueAnimator? = null

        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val clearPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
        }
        private val labelBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val labelTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 12.5f * density
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        private val dashEffect = DashPathEffect(floatArrayOf(12f * density, 6f * density), 0f)
        private val tmpRect = RectF()
        private val arrowPath = Path()

        init {
            setLayerType(LAYER_TYPE_SOFTWARE, null)
        }

        fun annotationCount(): Int = annotations.size

        fun isIdle(): Boolean = annotations.isEmpty() && pulseProgress < 0f && dragProgress < 0f

        fun setAnnotations(list: List<ScreenAnnotation>, clearPrevious: Boolean) {
            if (clearPrevious) annotations.clear()
            annotations.addAll(list)
            invalidate()
        }

        fun clearAnnotations() {
            annotations.clear()
            invalidate()
        }

        fun triggerTapPulse(x: Float, y: Float, longPress: Boolean, onDone: () -> Unit) {
            pulseAnim?.cancel()
            pulseX = x
            pulseY = y
            pulseLongPress = longPress
            pulseProgress = 0f
            pulseAnim = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = if (longPress) 760L else 540L
                interpolator = DecelerateInterpolator()
                addUpdateListener {
                    pulseProgress = it.animatedValue as Float
                    invalidate()
                }
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: android.animation.Animator) {
                        pulseProgress = -1f
                        invalidate()
                        onDone()
                    }
                })
                start()
            }
        }

        fun triggerDragTrail(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long, onDone: () -> Unit) {
            dragAnim?.cancel()
            dragStartX = x1
            dragStartY = y1
            dragEndX = x2
            dragEndY = y2
            dragProgress = 0f
            dragAnim = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = (durationMs + 280L).coerceIn(450L, 2100L)
                interpolator = DecelerateInterpolator()
                addUpdateListener {
                    dragProgress = it.animatedValue as Float
                    invalidate()
                }
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: android.animation.Animator) {
                        dragProgress = -1f
                        invalidate()
                        onDone()
                    }
                })
                start()
            }
        }

        fun cancelAnimations() {
            pulseAnim?.cancel(); pulseAnim = null
            dragAnim?.cancel(); dragAnim = null
            pulseProgress = -1f
            dragProgress = -1f
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return

            // 1. Spotlight dimmer first (if any spotlight annotation exists)
            val spotlights = annotations.filter { it.kind == "spotlight" }
            if (spotlights.isNotEmpty()) {
                val save = canvas.saveLayer(0f, 0f, w, h, null)
                fillPaint.color = Color.argb(145, 4, 8, 18)
                canvas.drawRect(0f, 0f, w, h, fillPaint)
                for (sp in spotlights) {
                    val cx = sp.rx * w
                    val cy = sp.ry * h
                    val bw = sp.width * w
                    val bh = sp.height * h
                    tmpRect.set(cx - bw / 2f, cy - bh / 2f, cx + bw / 2f, cy + bh / 2f)
                    canvas.drawRoundRect(tmpRect, 14f * density, 14f * density, clearPaint)
                }
                canvas.restoreToCount(save)
            }

            // 2. Render all AI teaching annotations
            for (ann in annotations) {
                val baseColor = runCatching { Color.parseColor(ann.colorHex) }.getOrDefault(Color.parseColor("#38BDF8"))
                val cx = ann.rx * w
                val cy = ann.ry * h
                val bw = ann.width * w
                val bh = ann.height * h

                when (ann.kind) {
                    "box", "spotlight" -> {
                        tmpRect.set(cx - bw / 2f, cy - bh / 2f, cx + bw / 2f, cy + bh / 2f)
                        fillPaint.color = Color.argb(36, Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor))
                        if (ann.kind == "box") canvas.drawRoundRect(tmpRect, 12f * density, 12f * density, fillPaint)
                        strokePaint.pathEffect = null
                        strokePaint.strokeWidth = 3.2f * density
                        strokePaint.color = baseColor
                        canvas.drawRoundRect(tmpRect, 12f * density, 12f * density, strokePaint)
                        if (ann.text.isNotEmpty()) drawCalloutLabel(canvas, ann.text, tmpRect.left, tmpRect.top - 8f * density, baseColor, w)
                    }
                    "circle" -> {
                        val radius = maxOf(bw, bh) / 2f
                        fillPaint.color = Color.argb(34, Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor))
                        canvas.drawCircle(cx, cy, radius, fillPaint)
                        strokePaint.pathEffect = null
                        strokePaint.strokeWidth = 3.2f * density
                        strokePaint.color = baseColor
                        canvas.drawCircle(cx, cy, radius, strokePaint)
                        if (ann.text.isNotEmpty()) drawCalloutLabel(canvas, ann.text, cx - radius, cy - radius - 8f * density, baseColor, w)
                    }
                    "arrow" -> {
                        val tx = ann.toRx * w
                        val ty = ann.toRy * h
                        strokePaint.pathEffect = null
                        strokePaint.strokeWidth = 3.5f * density
                        strokePaint.color = baseColor
                        canvas.drawLine(cx, cy, tx, ty, strokePaint)
                        drawArrowHead(canvas, cx, cy, tx, ty, baseColor, 13f * density)
                        if (ann.text.isNotEmpty()) drawCalloutLabel(canvas, ann.text, cx, cy - 10f * density, baseColor, w)
                    }
                    "label" -> {
                        if (ann.text.isNotEmpty()) drawCalloutLabel(canvas, ann.text, cx, cy, baseColor, w)
                    }
                }
            }

            // 3. Futuristic Tap Pulse Ripple + Crosshair
            if (pulseProgress in 0f..1f) {
                val p = pulseProgress
                val alpha = ((1f - p) * 255).toInt().coerceIn(0, 255)
                val baseColor = if (pulseLongPress) Color.parseColor("#FBBF24") else Color.parseColor("#38BDF8")
                val rOuter = (14f + 42f * p) * density
                val rInner = (8f + 16f * p) * density

                fillPaint.color = Color.argb((alpha * 0.25f).toInt(), Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor))
                canvas.drawCircle(pulseX, pulseY, rOuter, fillPaint)

                strokePaint.pathEffect = null
                strokePaint.strokeWidth = (3.4f * (1f - 0.5f * p)) * density
                strokePaint.color = Color.argb(alpha, Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor))
                canvas.drawCircle(pulseX, pulseY, rOuter, strokePaint)
                canvas.drawCircle(pulseX, pulseY, rInner, strokePaint)

                // Precision crosshair lines
                val arm = 8f * density
                strokePaint.strokeWidth = 1.8f * density
                canvas.drawLine(pulseX - arm, pulseY, pulseX + arm, pulseY, strokePaint)
                canvas.drawLine(pulseX, pulseY - arm, pulseX, pulseY + arm, strokePaint)
            }

            // 4. Glowing Drag / Swipe Light Trail
            if (dragProgress in 0f..1f) {
                val p = dragProgress
                val drawT = (p / 0.72f).coerceIn(0f, 1f)
                val fadeAlpha = if (p > 0.72f) ((1f - (p - 0.72f) / 0.28f) * 240).toInt().coerceIn(0, 240) else 240
                val curX = dragStartX + (dragEndX - dragStartX) * drawT
                val curY = dragStartY + (dragEndY - dragStartY) * drawT
                val trailColor = Color.argb(fadeAlpha, 52, 211, 153)

                strokePaint.pathEffect = dashEffect
                strokePaint.strokeWidth = 4f * density
                strokePaint.color = trailColor
                canvas.drawLine(dragStartX, dragStartY, curX, curY, strokePaint)
                strokePaint.pathEffect = null

                fillPaint.color = trailColor
                canvas.drawCircle(dragStartX, dragStartY, 6f * density, fillPaint)
                drawArrowHead(canvas, dragStartX, dragStartY, curX, curY, trailColor, 12f * density)
            }
        }

        private fun drawArrowHead(canvas: Canvas, x1: Float, y1: Float, x2: Float, y2: Float, color: Int, headLen: Float) {
            val angle = atan2((y2 - y1).toDouble(), (x2 - x1).toDouble())
            val a1 = angle - Math.PI / 6.0
            val a2 = angle + Math.PI / 6.0
            arrowPath.reset()
            arrowPath.moveTo(x2, y2)
            arrowPath.lineTo((x2 - headLen * cos(a1)).toFloat(), (y2 - headLen * sin(a1)).toFloat())
            arrowPath.lineTo((x2 - headLen * cos(a2)).toFloat(), (y2 - headLen * sin(a2)).toFloat())
            arrowPath.close()
            fillPaint.color = color
            canvas.drawPath(arrowPath, fillPaint)
        }

        private fun drawCalloutLabel(canvas: Canvas, text: String, rawLeft: Float, rawBottom: Float, accentColor: Int, screenW: Float) {
            val padH = 9f * density
            val padV = 5f * density
            val textW = labelTextPaint.measureText(text)
            val fm = labelTextPaint.fontMetrics
            val textH = fm.descent - fm.ascent
            val boxW = textW + padH * 2
            val boxH = textH + padV * 2

            val left = rawLeft.coerceIn(10f * density, (screenW - boxW - 10f * density).coerceAtLeast(10f * density))
            val top = (rawBottom - boxH).coerceAtLeast(36f * density)
            tmpRect.set(left, top, left + boxW, top + boxH)

            labelBgPaint.color = Color.argb(232, 11, 18, 34)
            canvas.drawRoundRect(tmpRect, 9f * density, 9f * density, labelBgPaint)
            strokePaint.pathEffect = null
            strokePaint.strokeWidth = 1.6f * density
            strokePaint.color = accentColor
            canvas.drawRoundRect(tmpRect, 9f * density, 9f * density, strokePaint)
            canvas.drawText(text, left + padH, top + padV - fm.ascent, labelTextPaint)
        }
    }
}
