package com.omnilive.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

class VoiceOrbView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val auraPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
        letterSpacing = 0.14f
    }
    private val path = Path()

    private var state: String = "idle"
    private var centerText: String = "LIVE"
    private var accentColor: Int = 0xFF38BDF8.toInt()
    private var inputLevel: Float = 0f
    private var outputLevel: Float = 0f
    private var phase: Double = 0.0

    fun setOrbState(newState: String, accent: Int = accentColor) {
        state = newState
        accentColor = accent
        centerText = when (newState) {
            "connecting" -> "连接中"
            "ready" -> "在线"
            "listening" -> "聆听中"
            "thinking" -> "思考中"
            "speaking" -> "回复中"
            "closing" -> "挂断中"
            else -> "LIVE"
        }
    }

    fun setLevels(inLvl: Float, outLvl: Float) {
        inputLevel = inputLevel * 0.7f + inLvl * 0.3f
        outputLevel = outputLevel * 0.65f + outLvl * 0.35f
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val cx = w / 2f
        val cy = h / 2f
        val maxDim = min(w, h)

        val energy = when (state) {
            "speaking" -> maxOf(0.28f, outputLevel * 1.15f)
            "listening" -> maxOf(0.20f, inputLevel * 1.15f)
            "connecting", "thinking" -> 0.22f
            else -> 0.06f
        }
        phase += 0.03 + energy * 0.08

        val primary = when (state) {
            "speaking" -> 0xFF38BDF8.toInt()
            "listening" -> 0xFF34D399.toInt()
            "connecting" -> 0xFFF59E0B.toInt()
            else -> accentColor
        }
        val baseR = maxDim * (0.28f + energy * 0.06f)

        // Outer ambient aura
        auraPaint.shader = RadialGradient(
            cx, cy, baseR * 1.55f,
            intArrayOf(withAlpha(primary, 95), 0x22818CF8, Color.TRANSPARENT),
            floatArrayOf(0.15f, 0.58f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, baseR * 1.55f, auraPaint)

        // Three organic wave layers
        val pts = 64
        for (layer in 0..2) {
            path.reset()
            for (i in 0..pts) {
                val angle = (i.toDouble() / pts) * Math.PI * 2.0
                val wobble = sin(angle * (3 + layer) + phase * (1.2 + layer * 0.35)) * (4f + energy * 14f) +
                    cos(angle * 2.0 - phase * 0.9) * (2.5f + energy * 8f)
                val r = baseR - layer * (maxDim * 0.028f) + wobble.toFloat()
                val x = cx + (cos(angle) * r).toFloat()
                val y = cy + (sin(angle) * r).toFloat()
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            path.close()
            val c1 = when (layer) {
                0 -> withAlpha(primary, 205)
                1 -> 0x6634D399
                else -> 0x44E0F2FE
            }
            val c2 = when (layer) {
                0 -> 0xAA818CF8.toInt()
                1 -> withAlpha(primary, 110)
                else -> 0x44818CF8
            }
            ringPaint.shader = LinearGradient(cx - baseR, cy - baseR, cx + baseR, cy + baseR, c1, c2, Shader.TileMode.CLAMP)
            canvas.drawPath(path, ringPaint)
        }

        // Specular core
        corePaint.shader = RadialGradient(
            cx - baseR * 0.22f, cy - baseR * 0.24f, baseR * 0.78f,
            intArrayOf(0x66FFFFFF, withAlpha(primary, 42), 0x18070911),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, baseR * 0.74f, corePaint)

        textPaint.textSize = (maxDim * 0.072f).coerceIn(24f, 44f)
        val fm = textPaint.fontMetrics
        canvas.drawText(centerText, cx, cy - (fm.ascent + fm.descent) / 2f, textPaint)

        postInvalidateOnAnimation()
    }

    private fun withAlpha(color: Int, alpha: Int): Int =
        (color and 0x00FFFFFF) or ((alpha.coerceIn(0, 255)) shl 24)
}
