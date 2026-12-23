package com.omnilive.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Ultra-subtle OLED Ambient Atmosphere Layer (v4.1.0):
 * Renders two slow-drifting low-opacity volumetric light pools behind the dark obsidian canvas,
 * cross-fading smoothly with the live call state (Sapphire idle / Emerald listening /
 * Amethyst thinking / Cyan speaking / Teal vision) without distracting from typography.
 */
class AmbientAuroraView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val mistPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var state: String = "idle"
    private var visionActive: Boolean = false
    private var primaryColor: Int = 0xFF1D4ED8.toInt()
    private var secondaryColor: Int = 0xFF6D28D9.toInt()
    private var timeSec: Double = 0.0
    private var lastFrameMs: Long = 0L

    fun setAtmosphereState(newState: String, vision: Boolean) {
        state = newState
        visionActive = vision
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val now = SystemClock.uptimeMillis()
        val dt = if (lastFrameMs == 0L) 0.032f else ((now - lastFrameMs).coerceIn(8L, 64L) / 1000f)
        lastFrameMs = now
        timeSec += dt * (if (state == "idle") 0.28 else 0.55)

        val (t1, t2) = when {
            visionActive -> 0xFF0D9488.toInt() to 0xFF2563EB.toInt()
            state == "listening" -> 0xFF059669.toInt() to 0xFF0284C7.toInt()
            state == "thinking" -> 0xFF7C3AED.toInt() to 0xFFC026D3.toInt()
            state == "speaking" -> 0xFF0284C7.toInt() to 0xFF6366F1.toInt()
            state == "connecting" -> 0xFFB45309.toInt() to 0xFF0284C7.toInt()
            else -> 0xFF1E40AF.toInt() to 0xFF5B21B6.toInt()
        }
        val lerpT = min(1f, dt * 2.4f)
        primaryColor = lerpColor(primaryColor, t1, lerpT)
        secondaryColor = lerpColor(secondaryColor, t2, lerpT)

        val alphaPeak = if (state == "idle") 34 else 48
        val x1 = w * (0.48f + cos(timeSec * 0.7).toFloat() * 0.16f)
        val y1 = h * (0.24f + sin(timeSec * 0.5).toFloat() * 0.06f)
        val r1 = w * 0.85f
        mistPaint.shader = RadialGradient(
            x1, y1, r1,
            intArrayOf(withAlpha(primaryColor, alphaPeak), Color.TRANSPARENT),
            null,
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(x1, y1, r1, mistPaint)

        val x2 = w * (0.72f + sin(timeSec * 0.6 + 1.5).toFloat() * 0.18f)
        val y2 = h * (0.36f + cos(timeSec * 0.45).toFloat() * 0.08f)
        val r2 = w * 0.72f
        mistPaint.shader = RadialGradient(
            x2, y2, r2,
            intArrayOf(withAlpha(secondaryColor, (alphaPeak * 0.78f).toInt()), Color.TRANSPARENT),
            null,
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(x2, y2, r2, mistPaint)

        // ~30fps cadence is completely fluid for slow ambient atmospheric mist and super battery-friendly
        postInvalidateDelayed(33L)
    }

    private fun withAlpha(color: Int, alpha: Int): Int =
        (color and 0x00FFFFFF) or ((alpha.coerceIn(0, 255)) shl 24)

    private fun lerpColor(from: Int, to: Int, t: Float): Int {
        val r = (Color.red(from) + (Color.red(to) - Color.red(from)) * t).toInt()
        val g = (Color.green(from) + (Color.green(to) - Color.green(from)) * t).toInt()
        val b = (Color.blue(from) + (Color.blue(to) - Color.blue(from)) * t).toInt()
        return Color.rgb(r.coerceIn(0, 255), g.coerceIn(0, 255), b.coerceIn(0, 255))
    }
}
