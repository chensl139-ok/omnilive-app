package com.omnilive.app.stage

import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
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
 * Mossdive-inspired Dynamic Island floating HUD capsule (TYPE_ACCESSIBILITY_OVERLAY):
 * - Live 4-bar audio level visualizer reacting to real-time mic & AI voice levels
 * - Contextual live status ("聆听中 / 回复中 / 盯屏中 / 白板就绪 / 等待确认")
 * - One-tap actions: ✏️ 圈画 (Cross-App Circle-to-Ask), 清标注 (auto-visible), 静音, 打断, 回App, 急停
 * - Draggable vertically + collapsible into a compact edge pill so it never blocks games/chat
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
        statusDotColor: Int = Color.parseColor("#10B981"),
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
                    setPadding(dp(11), dp(6), dp(9), dp(6))
                    background = GradientDrawable().apply {
                        setColor(Color.argb(238, 9, 14, 28))
                        cornerRadius = dp(24).toFloat()
                        setStroke(dp(1), Color.argb(200, 56, 189, 248))
                    }
                    elevation = dp(10).toFloat()
                }

                // Left handle: Status dot + 4-bar live audio equalizer (tap to collapse/expand, drag vertically)
                val leadBox = LinearLayout(serviceContext).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(2), dp(6), dp(2))
                }

                val dot = View(serviceContext).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(7), dp(7)).apply { marginEnd = dp(6) }
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(statusDotColor)
                    }
                }
                statusDotView = dot
                leadBox.addView(dot)

                val bars = HudLevelBarsView(serviceContext).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(18), dp(15)).apply { marginEnd = dp(6) }
                }
                levelBarsView = bars
                leadBox.addView(bars)

                val tvStatus = TextView(serviceContext).apply {
                    text = message
                    textSize = 11.5f
                    maxLines = 1
                    setTextColor(Color.parseColor("#F1F5F9"))
                }
                statusLabelView = tvStatus
                leadBox.addView(tvStatus)
                capsule.addView(leadBox)

                // Collapsible action pills row
                val row = LinearLayout(serviceContext).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                actionsRow = row

                fun makeChip(label: String, bgHex: String, fgHex: String, onClick: () -> Unit): TextView {
                    return TextView(serviceContext).apply {
                        text = label
                        textSize = 10.5f
                        setTextColor(Color.parseColor(fgHex))
                        setPadding(dp(7), dp(4), dp(7), dp(4))
                        background = GradientDrawable().apply {
                            setColor(Color.parseColor(bgHex))
                            cornerRadius = dp(12).toFloat()
                        }
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { marginStart = dp(4) }
                        setOnClickListener { onClick() }
                    }
                }

                // Circle-to-Ask Lasso button (Mossdive signature!)
                row.addView(makeChip("✏️圈画", "#0C4A6E", "#7DD3FC") {
                    this.callbacks?.onStartLasso()
                })

                // Clear AI screen annotations chip (shown automatically when annotations exist)
                val clearBtn = makeChip("清标注", "#3B2809", "#FDE68A") {
                    this.callbacks?.onClearAnnotations()
                }.apply {
                    visibility = if (hasAnnotations) View.VISIBLE else View.GONE
                }
                clearAnnoBtn = clearBtn
                row.addView(clearBtn)

                // Mic mute toggle
                val mic = makeChip(
                    if (micMuted) "已静音" else "静音",
                    if (micMuted) "#3F1D2E" else "#1E293B",
                    if (micMuted) "#FDA4AF" else "#CBD5E1"
                ) {
                    val nowMuted = this.callbacks?.onToggleMic() ?: false
                    updateState(micMuted = nowMuted)
                }
                micBtn = mic
                row.addView(mic)

                // Instant interrupt
                row.addView(makeChip("打断", "#312E81", "#C7D2FE") {
                    this.callbacks?.onInterrupt()
                })

                // Return to OmniLive
                row.addView(makeChip("回App", "#1E293B", "#E2E8F0") {
                    val launch = serviceContext.packageManager.getLaunchIntentForPackage(serviceContext.packageName)?.apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    }
                    if (launch != null) serviceContext.startActivity(launch)
                })

                // Hard emergency stop
                row.addView(makeChip("急停", "#E11D48", "#FFFFFF") {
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

                // Drag vertically + tap leadBox to collapse/expand cleanly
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
                    text = if (micMuted) "已静音" else "静音"
                    setTextColor(Color.parseColor(if (micMuted) "#FDA4AF" else "#CBD5E1"))
                    (background as? GradientDrawable)?.setColor(
                        Color.parseColor(if (micMuted) "#3F1D2E" else "#1E293B")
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

    /**
     * Ultra-lightweight 4-bar live audio level indicator for the Dynamic Island capsule.
     */
    private class HudLevelBarsView(ctx: Context) : View(ctx) {
        private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#38BDF8")
            style = Paint.Style.FILL
        }
        private val rect = RectF()
        private var level = 0.08f
        private var phase = 0f

        fun setLevel(rawLevel: Float, isAiSpeaking: Boolean) {
            val clamped = rawLevel.coerceIn(0.05f, 1f)
            level = level * 0.55f + clamped * 0.45f
            phase += 0.55f
            barPaint.color = if (isAiSpeaking) Color.parseColor("#34D399") else Color.parseColor("#38BDF8")
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val count = 4
            val gap = w * 0.12f
            val barW = (w - gap * (count - 1)) / count
            val multipliers = floatArrayOf(0.55f, 1.0f, 0.82f, 0.62f)
            for (i in 0 until count) {
                val wave = 0.72f + 0.28f * kotlin.math.sin(phase + i * 1.15f)
                val barH = (h * (0.22f + level * 0.78f * multipliers[i] * wave)).coerceIn(h * 0.2f, h)
                val left = i * (barW + gap)
                val top = (h - barH) / 2f
                rect.set(left, top, left + barW, top + barH)
                canvas.drawRoundRect(rect, barW / 2f, barW / 2f, barPaint)
            }
        }
    }

    companion object {
        private const val TAG = "OmniLive"
    }
}
