package com.omnilive.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Lumina Optical Silk-Glass Engine 3.1 (v4.1.0):
 * 1:1 visual sibling to OmniLive's 3D optical crystal-ribbon app icon:
 * - ZERO hard stroked stripes, ZERO lumpy polygons, ZERO cartoon borders, ZERO cramped live text
 * - Stretched elliptical Gaussian volumetric silk waves blended with PorterDuff.Mode.SCREEN
 *   (luminous optical photon mixing that never blows out to harsh clipped white!)
 * - Inward-feathered dual-hemisphere optical Fresnel glass shell (no 2D vector outline!)
 * - Frame-rate-independent dt physics (silky at 60Hz / 90Hz / 120Hz OLED) + critically-damped springs
 * - Tactile press-scale spring & smooth idle wordmark fade-out on call connect
 */
class VoiceOrbView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val outerAuraPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val sphereBasePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val silkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.SCREEN)
    }
    private val innerShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fresnelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.SCREEN)
    }
    private val cometArcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val idleWordPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xE8F8FAFC.toInt()
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
        letterSpacing = 0.34f
    }

    private val clipPath = Path()
    private val arcRect = RectF()
    private val layerRect = RectF()

    private var state: String = "idle"
    private var accentColor: Int = 0xFF14D8CC.toInt()
    private var visionActive: Boolean = false

    // Smoothly interpolated 4-voice optical jewel palette
    private var colA: Int = 0xFF14D8CC.toInt() // Hero aurora cyan-teal
    private var colB: Int = 0xFF8848E8.toInt() // Counter-braided royal violet
    private var colC: Int = 0xFF1D48B8.toInt() // Deep sapphire depth volume
    private var colAccent: Int = 0xFFD8E8FF.toInt() // Luminous filament highlight

    // Critically-damped spring dynamics
    private var inputLevel: Float = 0f
    private var outputLevel: Float = 0f
    private var smoothEnergy: Float = 0.08f
    private var energyVel: Float = 0f
    private var idleLabelAlpha: Float = 1f
    private var pressScale: Float = 1f
    private var targetPressScale: Float = 1f
    private var timeSec: Double = 0.0
    private var lastFrameMs: Long = 0L

    fun setOrbState(newState: String, accent: Int = accentColor) {
        state = newState
        accentColor = accent
    }

    fun setVisionActive(active: Boolean) {
        visionActive = active
    }

    fun setLevels(inLvl: Float, outLvl: Float) {
        inputLevel = inputLevel * 0.62f + inLvl * 0.38f
        outputLevel = outputLevel * 0.56f + outLvl * 0.44f
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> targetPressScale = 0.93f
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> targetPressScale = 1f
        }
        return super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val now = SystemClock.uptimeMillis()
        val dt = if (lastFrameMs == 0L) 0.016f else ((now - lastFrameMs).coerceIn(4L, 48L) / 1000f)
        lastFrameMs = now

        val targetEnergy = when (state) {
            "speaking" -> maxOf(0.42f, outputLevel * 1.45f)
            "listening" -> maxOf(0.32f, inputLevel * 1.45f)
            "thinking" -> 0.46f
            "connecting" -> 0.34f
            "ready" -> if (visionActive) 0.24f else 0.14f
            else -> 0.08f
        }.coerceAtMost(1.0f)

        // Critically-damped spring for velvety voice energy response
        val accel = (targetEnergy - smoothEnergy) * 40f - energyVel * 12.0f
        energyVel += accel * dt
        smoothEnergy = (smoothEnergy + energyVel * dt).coerceIn(0.04f, 1.05f)

        pressScale += (targetPressScale - pressScale) * min(1f, dt * 18f)
        val targetIdleAlpha = if (state == "idle") 1f else 0f
        idleLabelAlpha += (targetIdleAlpha - idleLabelAlpha) * min(1f, dt * 7f)

        val speedMult = when (state) {
            "speaking" -> 1.50 + smoothEnergy * 1.65
            "listening" -> 1.22 + smoothEnergy * 1.45
            "thinking" -> 1.80
            "connecting" -> 1.40
            else -> 0.62
        }
        timeSec += dt * speedMult

        val (tA, tB, tC, tAcc) = when {
            visionActive && (state == "idle" || state == "ready") ->
                Quad(0xFF1CE6CE.toInt(), 0xFF3B82F6.toInt(), 0xFF0E4D64.toInt(), 0xFFF5D88B.toInt())
            state == "listening" ->
                Quad(0xFF0EECC4.toInt(), 0xFF2898FF.toInt(), 0xFF0A5C6B.toInt(), 0xFFA7F3D0.toInt())
            state == "thinking" ->
                Quad(0xFF9E5BFF.toInt(), 0xFFE858B8.toInt(), 0xFF3B2296.toInt(), 0xFFF5D284.toInt())
            state == "speaking" ->
                Quad(0xFF18E2D8.toInt(), 0xFF4688FF.toInt(), 0xFF7B46F5.toInt(), 0xFFF5DFA0.toInt())
            state == "connecting" ->
                Quad(0xFFF5D284.toInt(), 0xFF38BDF8.toInt(), 0xFF3B2296.toInt(), 0xFFFFFFFF.toInt())
            else ->
                Quad(0xFF14D8CC.toInt(), 0xFF8848E8.toInt(), 0xFF1D48B8.toInt(), 0xFFD8E8FF.toInt())
        }
        val colorLerp = min(1f, dt * 4.2f)
        colA = lerpColor(colA, tA, colorLerp)
        colB = lerpColor(colB, tB, colorLerp)
        colC = lerpColor(colC, tC, colorLerp)
        colAccent = lerpColor(colAccent, tAcc, colorLerp)

        val cx = w * 0.5f
        val cy = h * 0.5f
        val maxDim = min(w, h)
        val breath = 1f + sin(timeSec * 1.40).toFloat() * (0.015f + smoothEnergy * 0.022f) + smoothEnergy * 0.048f
        val sphereR = maxDim * 0.355f * breath * pressScale

        // 1. Soft atmospheric ambient bloom behind the crystal sphere
        val offX = cos(timeSec * 0.52).toFloat() * sphereR * 0.16f
        val offY = sin(timeSec * 0.44).toFloat() * sphereR * 0.16f
        val haloR = sphereR * (1.48f + smoothEnergy * 0.16f)
        outerAuraPaint.shader = RadialGradient(
            cx - offX, cy - offY, haloR,
            intArrayOf(
                withAlpha(colA, (60 + smoothEnergy * 42).toInt().coerceAtMost(115)),
                withAlpha(colC, 22),
                Color.TRANSPARENT
            ),
            floatArrayOf(0.35f, 0.72f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx - offX, cy - offY, haloR, outerAuraPaint)

        outerAuraPaint.shader = RadialGradient(
            cx + offX, cy + offY, haloR * 0.92f,
            intArrayOf(
                withAlpha(colB, (54 + smoothEnergy * 38).toInt().coerceAtMost(105)),
                Color.TRANSPARENT
            ),
            floatArrayOf(0.30f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx + offX, cy + offY, haloR * 0.92f, outerAuraPaint)

        // 2. Clipped 3D Optical Crystal Sphere Layer (true PorterDuff.Mode.SCREEN silk blending)
        layerRect.set(cx - sphereR - 2f, cy - sphereR - 2f, cx + sphereR + 2f, cy + sphereR + 2f)
        val saveId = canvas.saveLayer(layerRect, null)
        clipPath.reset()
        clipPath.addCircle(cx, cy, sphereR, Path.Direction.CW)
        canvas.clipPath(clipPath)

        // 2a. Deep Obsidian Jewel Interior Base
        sphereBasePaint.shader = RadialGradient(
            cx - sphereR * 0.15f, cy - sphereR * 0.18f, sphereR * 1.25f,
            intArrayOf(0xFF0D142B.toInt(), 0xFF060916.toInt(), 0xFF02040A.toInt()),
            floatArrayOf(0f, 0.62f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, sphereR, sphereBasePaint)

        // 2b. 5 Stretched Elliptical Gaussian Volumetric Silk Plasma Waves (ZERO hard edges!)
        // Deep depth volume
        drawSilkWave(
            canvas, cx, cy, sphereR,
            ox = sin(timeSec * 0.42 - 1.1).toFloat() * 0.34f,
            oy = cos(timeSec * 0.50 + 0.6).toFloat() * 0.32f + 0.14f,
            rx = 1.08f, ry = 0.74f,
            angleDeg = -18f + sin(timeSec * 0.30).toFloat() * 18f,
            color = colC,
            alpha = (145 + smoothEnergy * 65).toInt().coerceAtMost(215)
        )
        // Hero Ribbon 1: Sweeping Diagonal Aurora Silk Wave
        drawSilkWave(
            canvas, cx, cy, sphereR,
            ox = cos(timeSec * 0.68 + 0.2).toFloat() * 0.24f,
            oy = sin(timeSec * 0.58 + 1.0).toFloat() * 0.24f + 0.08f,
            rx = 1.32f, ry = 0.34f + smoothEnergy * 0.09f,
            angleDeg = -24f + sin(timeSec * 0.45).toFloat() * 16f,
            color = colA,
            alpha = (165 + smoothEnergy * 62).toInt().coerceAtMost(230)
        )
        // Hero Ribbon 2: Counter-Braided Iridescent Silk Wave
        drawSilkWave(
            canvas, cx, cy, sphereR,
            ox = cos(-timeSec * 0.56 + 2.3).toFloat() * 0.22f,
            oy = sin(timeSec * 0.72 - 0.4).toFloat() * 0.26f - 0.06f,
            rx = 1.24f, ry = 0.38f + smoothEnergy * 0.08f,
            angleDeg = 64f + cos(timeSec * 0.38).toFloat() * 18f,
            color = colB,
            alpha = (155 + smoothEnergy * 62).toInt().coerceAtMost(225)
        )
        // Luminous Intersection Caustic Heart
        drawSilkWave(
            canvas, cx, cy, sphereR,
            ox = cos(timeSec * 0.92 + 0.5).toFloat() * 0.16f,
            oy = sin(timeSec * 0.84 + 1.3).toFloat() * 0.18f,
            rx = 0.92f, ry = 0.20f + smoothEnergy * 0.06f,
            angleDeg = -22f + sin(timeSec * 0.55).toFloat() * 20f,
            color = colAccent,
            alpha = (84 + smoothEnergy * 88).toInt().coerceAtMost(180)
        )
        // Secondary Inner Shimmer Cloud
        drawSilkWave(
            canvas, cx, cy, sphereR,
            ox = -cos(timeSec * 0.78).toFloat() * 0.32f,
            oy = sin(timeSec * 0.64 + 2.2).toFloat() * 0.28f,
            rx = 0.78f, ry = 0.42f,
            angleDeg = 118f + sin(timeSec * 0.32).toFloat() * 14f,
            color = colA,
            alpha = (68 + smoothEnergy * 62).toInt().coerceAtMost(145)
        )

        // 2c. Thick-crystal interior edge absorption (sculptural 3D sphere mass)
        innerShadowPaint.shader = RadialGradient(
            cx, cy, sphereR,
            intArrayOf(Color.TRANSPARENT, 0x1A03050C, 0x9402040B.toInt()),
            floatArrayOf(0.56f, 0.80f, 0.965f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, sphereR, innerShadowPaint)

        // 2d. Inward-Feathered Dual-Hemisphere Optical Fresnel Glass Shell (zero hard stroke!)
        val fPeakUL = if (visionActive) 185 else 150
        fresnelPaint.shader = RadialGradient(
            cx + sphereR * 0.065f, cy + sphereR * 0.065f, sphereR,
            intArrayOf(
                Color.TRANSPARENT,
                Color.TRANSPARENT,
                withAlpha(colA, 48),
                withAlpha(0xFFD8F8FF.toInt(), fPeakUL),
                withAlpha(colA, 42)
            ),
            floatArrayOf(0f, 0.76f, 0.89f, 0.978f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, sphereR, fresnelPaint)

        val fPeakLR = if (visionActive) 165 else 142
        fresnelPaint.shader = RadialGradient(
            cx - sphereR * 0.07f, cy - sphereR * 0.07f, sphereR,
            intArrayOf(
                Color.TRANSPARENT,
                Color.TRANSPARENT,
                withAlpha(colB, 52),
                withAlpha(colB, fPeakLR),
                withAlpha(colB, 36)
            ),
            floatArrayOf(0f, 0.77f, 0.90f, 0.98f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, sphereR, fresnelPaint)

        // 2e. Soft feathered upper-left optical glass reflection sheen
        drawSilkWave(
            canvas, cx, cy, sphereR,
            ox = -0.32f, oy = -0.44f,
            rx = 0.42f, ry = 0.14f,
            angleDeg = -36f,
            color = 0xFFFFFFFF.toInt(),
            alpha = 110
        )

        canvas.restoreToCount(saveId)

        // 3. Connecting state: sleek sweeping champagne-cyan comet gliding gently around rim
        if (state == "connecting") {
            val cometR = sphereR * 1.035f
            arcRect.set(cx - cometR, cy - cometR, cx + cometR, cy + cometR)
            cometArcPaint.strokeWidth = (sphereR * 0.026f).coerceIn(2.0f, 4.5f)
            val startDeg = ((timeSec * 185.0) % 360.0).toFloat()
            cometArcPaint.shader = LinearGradient(
                cx - cometR, cy - cometR, cx + cometR, cy + cometR,
                intArrayOf(0xFFF5D88B.toInt(), 0xCC38BDF8.toInt(), Color.TRANSPARENT),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawArc(arcRect, startDeg, 96f, false, cometArcPaint)
        }

        // 4. Delicate whisper wordmark ONLY when idle at full flagship size (smoothly dissolves when live!)
        if (idleLabelAlpha > 0.02f && maxDim >= 320f) {
            idleWordPaint.textSize = (maxDim * 0.066f).coerceIn(24f, 36f)
            idleWordPaint.alpha = (idleLabelAlpha * 228).toInt().coerceIn(0, 228)
            idleWordPaint.setShadowLayer(18f, 0f, 2f, 0xAA02040A.toInt())
            val fm = idleWordPaint.fontMetrics
            canvas.drawText("LIVE", cx, cy - (fm.ascent + fm.descent) * 0.5f, idleWordPaint)
        }

        postInvalidateOnAnimation()
    }

    private fun drawSilkWave(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        sphereR: Float,
        ox: Float,
        oy: Float,
        rx: Float,
        ry: Float,
        angleDeg: Float,
        color: Int,
        alpha: Int
    ) {
        canvas.save()
        canvas.translate(cx + ox * sphereR, cy + oy * sphereR)
        canvas.rotate(angleDeg)
        canvas.scale(rx, ry)
        silkPaint.shader = RadialGradient(
            0f, 0f, sphereR,
            intArrayOf(
                withAlpha(color, alpha),
                withAlpha(color, (alpha * 0.45f).toInt()),
                withAlpha(color, (alpha * 0.10f).toInt()),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.36f, 0.72f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(0f, 0f, sphereR, silkPaint)
        canvas.restore()
    }

    private data class Quad(val a: Int, val b: Int, val c: Int, val d: Int)

    private fun withAlpha(color: Int, alpha: Int): Int =
        (color and 0x00FFFFFF) or ((alpha.coerceIn(0, 255)) shl 24)

    private fun lerpColor(from: Int, to: Int, t: Float): Int {
        val r = (Color.red(from) + (Color.red(to) - Color.red(from)) * t).toInt()
        val g = (Color.green(from) + (Color.green(to) - Color.green(from)) * t).toInt()
        val b = (Color.blue(from) + (Color.blue(to) - Color.blue(from)) * t).toInt()
        return Color.rgb(r.coerceIn(0, 255), g.coerceIn(0, 255), b.coerceIn(0, 255))
    }
}
