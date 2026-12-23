package com.omnilive.app.stage

import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.max

/**
 * Obsidian Titanium Dynamic Island Floating HUD Capsule (v3.1.0):
 * - Pure obsidian frosted capsule with 1px champagne-aurora hairline border
 * - Live 4-bar equalizer reacting to real-time mic & AI speech energy
 * - Strictly single-line compact action chips (zero 2-line wrap even when all 6 chips are visible!)
 * - Vertically draggable + collapsible into an edge pill
 */
class FloatingHudController(private val serviceContext: Context) {

    interface Callbacks {
        fun onToggleMic(): Boolean
        fun onInterrupt()
        fun onStartLasso()
        fun onClearAnnotations()
        fun onEmergencyStop()
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var rootView: View? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var levelBarsView: HudLevelBarsView? = null
    private var statusDotView: View? = null
    private var statusLabelView: TextView? = null
    private var actionsRow: LinearLayout? = null
    private var micBtn: TextView? = null
    private var clearAnnoBtn: TextView? = null
    private var callbacks: Callbacks? = null
    private var collapsed = false
    private var hiddenForCapture = false

    val isShowing: Boolean get() = rootView != null

    fun show(
        message: String,
        micMuted: Boolean,
        statusDotColor: Int = Color.parseColor("#34D399"),
        hasAnnotations: Boolean = false,
        callbacks: Callbacks
    ) {
        this.callbacks = callbacks
        mainHandler.post {
            if (rootView != null) {
                updateState(message = message, micMuted = micMuted, statusDotColor = statusDotColor, hasAnnotations = hasAnnotations)
                return@post
            }
            runCatching {
                val wm = serviceContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                val density = serviceContext.resources.displayMetrics.density
                fun dp(v: Int): Int = (v * density).toInt()

                val capsule = LinearLayout(serviceContext).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(9), dp(5), dp(7), dp(5))
                    background = GradientDrawable(
                        GradientDrawable.Orientation.TOP_BOTTOM,
                        intArrayOf(Color.argb(246, 14, 20, 36), Color.argb(248, 6, 9, 18))
                    ).apply {
                        cornerRadius = dp(24).toFloat()
                        setStroke(dp(1), Color.argb(145, 229, 201, 139))
                    }
                    elevation = dp(12).toFloat()
                }

                // Left handle: Status gem + 4-bar equalizer + concise label (tap to collapse, drag vertically)
                val leadBox = LinearLayout(serviceContext).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(2), dp(4), dp(2))
                }

                val dot = View(serviceContext).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(6), dp(6)).apply { marginEnd = dp(5) }
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(statusDotColor)
                    }
                }
                statusDotView = dot
                leadBox.addView(dot)

                val bars = HudLevelBarsView(serviceContext).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(20), dp(14)).apply { marginEnd = dp(6) }
                }
                levelBarsView = bars
                leadBox.addView(bars)

                val tvStatus = TextView(serviceContext).apply {
                    text = message
                    textSize = 10.5f
                    isSingleLine = true
                    maxLines = 1
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Color.parseColor("#F8FAFC"))
                }
                statusLabelView = tvStatus
                leadBox.addView(tvStatus)
                capsule.addView(leadBox)

                // Strictly single-line collapsible action chips
                val row = LinearLayout(serviceContext).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                actionsRow = row

                fun makeChip(label: String, bgHex: String, fgHex: String, strokeHex: String? = null, onClick: () -> Unit): TextView {
                    return TextView(serviceContext).apply {
                        text = label
                        textSize = 10f
                        isSingleLine = true
                        maxLines = 1
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(Color.parseColor(fgHex))
                        setPadding(dp(6), dp(4), dp(6), dp(4))
                        background = GradientDrawable().apply {
                            setColor(Color.parseColor(bgHex))
                            cornerRadius = dp(12).toFloat()
                            if (strokeHex != null) setStroke(1, Color.parseColor(strokeHex))
                        }
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { marginStart = dp(3) }
                        setOnClickListener { onClick() }
                    }
                }

                row.addView(makeChip("圈画", "#11253D", "#7DD3FC", "#3860A5FA") {
                    this.callbacks?.onStartLasso()
                })

                val clearBtn = makeChip("清标", "#2A2210", "#E5C98B", "#4DE5C98B") {
                    this.callbacks?.onClearAnnotations()
                }.apply {
                    visibility = if (hasAnnotations) View.VISIBLE else View.GONE
                }
                clearAnnoBtn = clearBtn
                row.addView(clearBtn)

                val mic = makeChip(
                    if (micMuted) "已静" else "静音",
                    if (micMuted) "#351524" else "#131C30",
                    if (micMuted) "#FDA4AF" else "#CBD5E1",
                    if (micMuted) "#55FB7185" else "#26FFFFFF"
                ) {
                    val nowMuted = this.callbacks?.onToggleMic() ?: false
                    updateState(micMuted = nowMuted)
                }
                micBtn = mic
                row.addView(mic)

                row.addView(makeChip("打断", "#1F1D44", "#C7D2FE", "#44818CF8") {
                    this.callbacks?.onInterrupt()
                })

                row.addView(makeChip("回App", "#131C30", "#E2E8F0", "#26FFFFFF") {
                    val launch = serviceContext.packageManager.getLaunchIntentForPackage(serviceContext.packageName)?.apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    }
                    if (launch != null) serviceContext.startActivity(launch)
                })

                row.addView(makeChip("急停", "#BE123C", "#FFFFFF", "#55FDA4AF") {
                    this.callbacks?.onEmergencyStop()
                    hide()
                })

                capsule.addView(row)

                val params = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                    y = dp(40)
                }
                layoutParams = params

                var startRawY = 0f
                var startParamY = 0
                var dragging = false
                leadBox.setOnTouchListener { _, ev ->
                    when (ev.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            startRawY = ev.rawY
                            startParamY = params.y
                            dragging = false
                            true
                        }
                        MotionEvent.ACTION_MOVE -> {
                            val dy = ev.rawY - startRawY
                            if (abs(dy) > dp(6)) dragging = true
                            if (dragging) {
                                val maxY = (serviceContext.resources.displayMetrics.heightPixels - dp(120)).coerceAtLeast(dp(80))
                                params.y = (startParamY + dy.toInt()).coerceIn(dp(24), maxY)
                                runCatching { wm.updateViewLayout(capsule, params) }
                            }
                            true
                        }
                        MotionEvent.ACTION_UP -> {
                            if (!dragging) toggleCollapsed(wm, capsule, params, dp(10))
                            true
                        }
                        else -> false
                    }
                }

                wm.addView(capsule, params)
                rootView = capsule
                collapsed = false
                hiddenForCapture = false
            }.onFailure { Log.w(TAG, "FloatingHud show error: ${it.message}") }
        }
    }

    private fun toggleCollapsed(wm: WindowManager, capsule: View, params: WindowManager.LayoutParams, edgeMargin: Int) {
        collapsed = !collapsed
        actionsRow?.visibility = if (collapsed) View.GONE else View.VISIBLE
        statusLabelView?.visibility = if (collapsed) View.GONE else View.VISIBLE
        params.gravity = if (collapsed) (Gravity.TOP or Gravity.END) else (Gravity.TOP or Gravity.CENTER_HORIZONTAL)
        params.x = if (collapsed) edgeMargin else 0
        runCatching { wm.updateViewLayout(capsule, params) }
    }

    fun updateState(
        message: String? = null,
        micMuted: Boolean? = null,
        statusDotColor: Int? = null,
        hasAnnotations: Boolean? = null
    ) {
        mainHandler.post {
            if (message != null) statusLabelView?.text = message
            if (statusDotColor != null) {
                (statusDotView?.background as? GradientDrawable)?.setColor(statusDotColor)
            }
            if (hasAnnotations != null) {
                clearAnnoBtn?.visibility = if (hasAnnotations) View.VISIBLE else View.GONE
            }
            if (micMuted != null) {
                micBtn?.apply {
                    text = if (micMuted) "已静" else "静音"
                    setTextColor(Color.parseColor(if (micMuted) "#FDA4AF" else "#CBD5E1"))
                    (background as? GradientDrawable)?.setColor(
                        Color.parseColor(if (micMuted) "#351524" else "#131C30")
                    )
                }
            }
        }
    }

    fun updateAudioLevels(inputLevel: Float, outputLevel: Float) {
        val bars = levelBarsView ?: return
        if (hiddenForCapture) return
        mainHandler.post {
            bars.setLevel(max(inputLevel, outputLevel), isAiSpeaking = outputLevel > inputLevel + 0.05f)
        }
    }

    fun setTemporarilyHidden(hidden: Boolean) {
        hiddenForCapture = hidden
        mainHandler.post {
            rootView?.visibility = if (hidden) View.INVISIBLE else View.VISIBLE
        }
    }

    fun hide() {
        mainHandler.post {
            val v = rootView ?: return@post
            rootView = null
            layoutParams = null
            levelBarsView = null
            statusDotView = null
            statusLabelView = null
            actionsRow = null
            micBtn = null
            clearAnnoBtn = null
            runCatching {
                val wm = serviceContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                wm.removeViewImmediate(v)
            }
        }
    }

    private class HudLevelBarsView(ctx: Context) : View(ctx) {
        private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val rect = RectF()
        private var targetLevel = 0.12f
        private var smoothLevel = 0.12f
        private var aiSpeaking = false
        private var phase = 0f

        fun setLevel(rawLevel: Float, isAiSpeaking: Boolean) {
            targetLevel = rawLevel.coerceIn(0.08f, 1f)
            aiSpeaking = isAiSpeaking
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            smoothLevel += (targetLevel - smoothLevel) * 0.22f
            phase += 0.14f + smoothLevel * 0.24f

            barPaint.shader = android.graphics.LinearGradient(
                0f, 0f, 0f, h,
                if (aiSpeaking) Color.parseColor("#22E6D6") else Color.parseColor("#34D399"),
                if (aiSpeaking) Color.parseColor("#60A5FA") else Color.parseColor("#E5C98B"),
                android.graphics.Shader.TileMode.CLAMP
            )

            val count = 5
            val gap = w * 0.10f
            val barW = (w - gap * (count - 1)) / count
            val multipliers = floatArrayOf(0.52f, 0.86f, 1.0f, 0.80f, 0.56f)
            for (i in 0 until count) {
                val wave = 0.65f + 0.35f * kotlin.math.sin(phase + i * 0.95f)
                val barH = (h * (0.24f + smoothLevel * 0.76f * multipliers[i] * wave)).coerceIn(h * 0.22f, h)
                val left = i * (barW + gap)
                val top = (h - barH) / 2f
                rect.set(left, top, left + barW, top + barH)
                canvas.drawRoundRect(rect, barW / 2f, barW / 2f, barPaint)
            }
            postInvalidateOnAnimation()
        }
    }

    companion object {
        private const val TAG = "OmniLive"
    }
}
