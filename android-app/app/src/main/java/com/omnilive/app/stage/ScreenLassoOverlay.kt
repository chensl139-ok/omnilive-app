package com.omnilive.app.stage

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.min

/**
 * Obsidian Titanium Cross-App "Circle-to-Ask" (Screen Lasso) Overlay (v3.1.0).
 */
class ScreenLassoOverlay(private val serviceContext: Context) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var rootView: View? = null

    val isShowing: Boolean get() = rootView != null

    fun show(
        baseScreenshot: Bitmap,
        onComplete: (annotatedDataUrl: String, bounds: LassoBounds) -> Unit,
        onCancel: () -> Unit
    ) {
        mainHandler.post {
            dismissInternal()
            runCatching {
                val wm = serviceContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                val density = serviceContext.resources.displayMetrics.density
                fun dp(v: Int): Int = (v * density).toInt()

                val root = FrameLayout(serviceContext).apply {
                    setBackgroundColor(Color.argb(74, 4, 6, 12))
                }

                val inkCanvas = InkDrawCanvasView(serviceContext)
                root.addView(
                    inkCanvas,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    )
                )

                val topHint = TextView(serviceContext).apply {
                    text = "圈画屏幕任意区域 · 松手后点击下方发给 AI"
                    textSize = 12.5f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Color.parseColor("#F8FAFC"))
                    setPadding(dp(18), dp(9), dp(18), dp(9))
                    background = GradientDrawable().apply {
                        setColor(Color.argb(242, 10, 15, 28))
                        cornerRadius = dp(22).toFloat()
                        setStroke(dp(1), Color.parseColor("#E5C98B"))
                    }
                    elevation = dp(10).toFloat()
                }
                root.addView(
                    topHint,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                        Gravity.TOP or Gravity.CENTER_HORIZONTAL
                    ).apply { topMargin = dp(44) }
                )

                val dock = LinearLayout(serviceContext).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(10), dp(9), dp(10), dp(9))
                    background = GradientDrawable(
                        GradientDrawable.Orientation.TOP_BOTTOM,
                        intArrayOf(Color.argb(246, 15, 22, 38), Color.argb(248, 7, 10, 20))
                    ).apply {
                        cornerRadius = dp(28).toFloat()
                        setStroke(dp(1), Color.argb(56, 255, 255, 255))
                    }
                    elevation = dp(12).toFloat()
                }

                fun makeBtn(label: String, bg: GradientDrawable, fgHex: String, onClick: () -> Unit): TextView {
                    return TextView(serviceContext).apply {
                        text = label
                        textSize = 13f
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(Color.parseColor(fgHex))
                        setPadding(dp(16), dp(10), dp(16), dp(10))
                        background = bg
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { marginStart = dp(5); marginEnd = dp(5) }
                        setOnClickListener { onClick() }
                    }
                }

                val sendBg = GradientDrawable(
                    GradientDrawable.Orientation.TL_BR,
                    intArrayOf(Color.parseColor("#F1DAB0"), Color.parseColor("#CDA964"))
                ).apply { cornerRadius = dp(18).toFloat() }

                val btnSend = makeBtn("发给 AI 提问", sendBg, "#04060C") {
                    val pts = inkCanvas.getPoints()
                    val bounds = LassoBounds.fromPixelPoints(pts, inkCanvas.width.coerceAtLeast(1), inkCanvas.height.coerceAtLeast(1))
                    if (bounds == null) {
                        topHint.text = "请先用手指在屏幕上圈出目标区域"
                        return@makeBtn
                    }
                    val dataUrl = compositeAnnotatedScreenshot(baseScreenshot, pts, inkCanvas.width, inkCanvas.height, bounds)
                    dismissInternal()
                    runCatching { if (!baseScreenshot.isRecycled) baseScreenshot.recycle() }
                    onComplete(dataUrl, bounds)
                }.apply { alpha = 0.42f }

                inkCanvas.onStrokeUpdated = { hasPoints ->
                    btnSend.alpha = if (hasPoints) 1.0f else 0.42f
                    if (hasPoints) topHint.text = "已锁定圈选区域 · 点击「发给 AI 提问」"
                }

                dock.addView(makeBtn(
                    "取消",
                    GradientDrawable().apply {
                        setColor(Color.parseColor("#2E1320"))
                        cornerRadius = dp(18).toFloat()
                    },
                    "#FB7185"
                ) {
                    dismissInternal()
                    runCatching { if (!baseScreenshot.isRecycled) baseScreenshot.recycle() }
                    onCancel()
                })
                dock.addView(makeBtn(
                    "重画",
                    GradientDrawable().apply {
                        setColor(Color.parseColor("#162036"))
                        cornerRadius = dp(18).toFloat()
                    },
                    "#E2E8F0"
                ) {
                    inkCanvas.clearStrokes()
                    btnSend.alpha = 0.42f
                    topHint.text = "圈画屏幕任意区域 · 松手后点击下方发给 AI"
                })
                dock.addView(btnSend)

                root.addView(
                    dock,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                        Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                    ).apply { bottomMargin = dp(42) }
                )

                val params = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                }
                wm.addView(root, params)
                rootView = root
            }.onFailure {
                Log.w("OmniLive", "ScreenLassoOverlay show failed: ${it.message}")
                runCatching { if (!baseScreenshot.isRecycled) baseScreenshot.recycle() }
                onCancel()
            }
        }
    }

    fun dismiss() {
        mainHandler.post { dismissInternal() }
    }

    private fun dismissInternal() {
        val v = rootView ?: return
        rootView = null
        runCatching {
            val wm = serviceContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            wm.removeViewImmediate(v)
        }
    }

    private class InkDrawCanvasView(ctx: Context) : View(ctx) {
        private val density = ctx.resources.displayMetrics.density
        private val strokePath = Path()
        private val allPoints = mutableListOf<Pair<Float, Float>>()
        private var lastX = 0f
        private var lastY = 0f
        var onStrokeUpdated: ((Boolean) -> Unit)? = null

        private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(115, 229, 201, 139)
            style = Paint.Style.STROKE
            strokeWidth = 11f * density
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val inkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#F5DFB0")
            style = Paint.Style.STROKE
            strokeWidth = 3.8f * density
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#2DD4BF")
            style = Paint.Style.STROKE
            strokeWidth = 2.2f * density
        }
        private val boxFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(32, 45, 212, 191)
            style = Paint.Style.FILL
        }
        private val tmpRect = RectF()

        fun getPoints(): List<Pair<Float, Float>> = allPoints.toList()

        fun clearStrokes() {
            strokePath.reset()
            allPoints.clear()
            invalidate()
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            val x = event.x
            val y = event.y
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    strokePath.moveTo(x, y)
                    lastX = x
                    lastY = y
                    allPoints.add(x to y)
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    strokePath.quadTo(lastX, lastY, (x + lastX) / 2f, (y + lastY) / 2f)
                    lastX = x
                    lastY = y
                    allPoints.add(x to y)
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    strokePath.lineTo(x, y)
                    allPoints.add(x to y)
                    onStrokeUpdated?.invoke(allPoints.isNotEmpty())
                    invalidate()
                    return true
                }
            }
            return super.onTouchEvent(event)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (allPoints.isEmpty()) return
            canvas.drawPath(strokePath, glowPaint)
            canvas.drawPath(strokePath, inkPaint)

            val bounds = LassoBounds.fromPixelPoints(allPoints, width.coerceAtLeast(1), height.coerceAtLeast(1)) ?: return
            tmpRect.set(bounds.left * width, bounds.top * height, bounds.right * width, bounds.bottom * height)
            canvas.drawRoundRect(tmpRect, 12f * density, 12f * density, boxFillPaint)
            canvas.drawRoundRect(tmpRect, 12f * density, 12f * density, boxPaint)
        }
    }

    companion object {
        fun compositeAnnotatedScreenshot(
            source: Bitmap,
            strokePoints: List<Pair<Float, Float>>,
            canvasW: Int,
            canvasH: Int,
            bounds: LassoBounds
        ): String {
            val srcW = source.width.coerceAtLeast(1)
            val srcH = source.height.coerceAtLeast(1)
            val maxLong = 1080f
            val scale = min(1f, maxLong / max(srcW, srcH).toFloat())
            val outW = (srcW * scale).toInt().coerceAtLeast(1)
            val outH = (srcH * scale).toInt().coerceAtLeast(1)

            val outBmp = Bitmap.createScaledBitmap(source, outW, outH, true).copy(Bitmap.Config.ARGB_8888, true)
            val canvas = Canvas(outBmp)

            val rxScale = outW.toFloat() / canvasW.coerceAtLeast(1).toFloat()
            val ryScale = outH.toFloat() / canvasH.coerceAtLeast(1).toFloat()
            if (strokePoints.size >= 2) {
                val p = Path()
                p.moveTo(strokePoints[0].first * rxScale, strokePoints[0].second * ryScale)
                for (i in 1 until strokePoints.size) {
                    p.lineTo(strokePoints[i].first * rxScale, strokePoints[i].second * ryScale)
                }
                val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.argb(120, 229, 201, 139)
                    style = Paint.Style.STROKE
                    strokeWidth = max(6f, outW * 0.012f)
                    strokeCap = Paint.Cap.ROUND
                    strokeJoin = Paint.Join.ROUND
                }
                val core = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.parseColor("#E5C98B")
                    style = Paint.Style.STROKE
                    strokeWidth = max(3f, outW * 0.005f)
                    strokeCap = Paint.Cap.ROUND
                    strokeJoin = Paint.Join.ROUND
                }
                canvas.drawPath(p, glow)
                canvas.drawPath(p, core)
            }

            val boxRect = RectF(
                bounds.left * outW,
                bounds.top * outH,
                bounds.right * outW,
                bounds.bottom * outH
            )
            val boxStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#2DD4BF")
                style = Paint.Style.STROKE
                strokeWidth = max(3f, outW * 0.0045f)
            }
            canvas.drawRoundRect(boxRect, 10f, 10f, boxStroke)

            if (bounds.areaRatio < 0.24f) {
                val pad = 0.02f
                val cropL = ((bounds.left - pad).coerceIn(0f, 0.96f) * srcW).toInt()
                val cropT = ((bounds.top - pad).coerceIn(0f, 0.96f) * srcH).toInt()
                val cropR = ((bounds.right + pad).coerceIn(0.04f, 1f) * srcW).toInt().coerceAtLeast(cropL + 16)
                val cropB = ((bounds.bottom + pad).coerceIn(0.04f, 1f) * srcH).toInt().coerceAtLeast(cropT + 16)
                val cw = (cropR - cropL).coerceAtMost(srcW - cropL)
                val ch = (cropB - cropT).coerceAtMost(srcH - cropT)
                if (cw >= 24 && ch >= 24) {
                    val maxInsetW = (outW * 0.42f).toInt()
                    val maxInsetH = (outH * 0.34f).toInt()
                    val insetScale = min(maxInsetW.toFloat() / cw, maxInsetH.toFloat() / ch)
                    val iw = (cw * insetScale).toInt().coerceAtLeast(80)
                    val ih = (ch * insetScale).toInt().coerceAtLeast(60)
                    val margin = (outW * 0.03f).toInt()
                    val dstTop = if (bounds.cy < 0.5f) outH - ih - margin else margin
                    val dstLeft = outW - iw - margin
                    val dstRect = Rect(dstLeft, dstTop, dstLeft + iw, dstTop + ih)
                    canvas.drawBitmap(source, Rect(cropL, cropT, cropL + cw, cropT + ch), dstRect, null)
                    canvas.drawRect(dstRect, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = Color.parseColor("#E5C98B")
                        style = Paint.Style.STROKE
                        strokeWidth = 4f
                    })
                }
            }

            val baos = ByteArrayOutputStream()
            outBmp.compress(Bitmap.CompressFormat.JPEG, 86, baos)
            outBmp.recycle()
            return "data:image/jpeg;base64," + Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
        }
    }
}
