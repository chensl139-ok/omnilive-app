package com.omnilive.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Obsidian Titanium · Liquid Aurora Plasma Glass Orb 2.0 (v3.1.0):
 * - Atmospheric obsidian nebula bloom
 * - Precision machined titanium orbital bezel (with micro-ticks; transforms into rotating emerald-cyan vision ring)
 * - Expanding acoustic shockwave ripples
 * - Triple counter-rotating organic harmonic aurora membranes (Sapphire / Aurora Teal / Violet / Champagne Gold)
 * - Deep refractive obsidian glass core with curved top-left optical specular crescent
 * - Crisp tracked platinum typography
 */
class VoiceOrbView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val auraPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bezelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.6f
    }
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.6f
        strokeCap = Paint.Cap.ROUND
    }
    private val ripplePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.6f
    }
    private val visionHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4.2f
        strokeCap = Paint.Cap.ROUND
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.0f
    }
    private val specularPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val particlePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFF8FAFC.toInt()
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        letterSpacing = 0.22f
    }
    private val subTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xDDE5C98B.toInt()
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        letterSpacing = 0.10f
    }
    private val path = Path()
    private val arcRect = RectF()

    private var state: String = "idle"
    private var centerText: String = "OMNI"
    private var subText: String = "轻点启程"
    private var accentColor: Int = 0xFF60A5FA.toInt()
    private var currentColor: Int = 0xFF60A5FA.toInt()
    private var visionActive: Boolean = false
    private var inputLevel: Float = 0f
    private var outputLevel: Float = 0f
    private var smoothEnergy: Float = 0.06f
    private var phase: Double = 0.0

    fun setOrbState(newState: String, accent: Int = accentColor) {
        state = newState
        accentColor = accent
        centerText = when (newState) {
            "connecting" -> "连接中"
            "ready" -> if (visionActive) "视觉在线" else "在线"
            "listening" -> "聆听中"
            "thinking" -> "思考中"
            "speaking" -> "回复中"
            "closing" -> "挂断中"
            else -> "LIVE"
        }
        subText = when (newState) {
            "idle" -> "轻点通话"
            "speaking" -> "轻点打断"
            "ready", "listening" -> if (visionActive) "实时视觉" else "直接开口"
            "thinking" -> "深度推理"
            else -> ""
        }
    }

    fun setVisionActive(active: Boolean) {
        visionActive = active
        setOrbState(state, accentColor)
    }

    fun setLevels(inLvl: Float, outLvl: Float) {
        inputLevel = inputLevel * 0.68f + inLvl * 0.32f
        outputLevel = outputLevel * 0.62f + outLvl * 0.38f
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val cx = w / 2f
        val cy = h / 2f
        val maxDim = min(w, h)

        val targetEnergy = when (state) {
            "speaking" -> maxOf(0.28f, outputLevel * 1.25f)
            "listening" -> maxOf(0.22f, inputLevel * 1.25f)
            "connecting", "thinking" -> 0.24f
            "ready" -> if (visionActive) 0.16f else 0.10f
            else -> 0.055f
        }.coerceAtMost(0.95f)
        smoothEnergy += (targetEnergy - smoothEnergy) * 0.14f
        phase += 0.024 + smoothEnergy * 0.082

        val targetPrimary = when (state) {
            "speaking" -> 0xFF60A5FA.toInt()
            "listening" -> 0xFF34D399.toInt()
            "thinking" -> 0xFFA78BFA.toInt()
            "connecting" -> 0xFFE5C98B.toInt()
            else -> if (visionActive) 0xFF2DD4BF.toInt() else accentColor
        }
        currentColor = lerpColor(currentColor, targetPrimary, 0.10f)
        val baseR = maxDim * (0.285f + smoothEnergy * 0.055f)

        // 1. Atmospheric obsidian nebula bloom
        auraPaint.shader = RadialGradient(
            cx, cy, baseR * 1.66f,
            intArrayOf(withAlpha(currentColor, 96), 0x22E5C98B, 0x16818CF8, Color.TRANSPARENT),
            floatArrayOf(0.10f, 0.42f, 0.70f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, baseR * 1.66f, auraPaint)

        // 2. Machined titanium hairline orbital bezel + precision ticks
        val bezelR = baseR * 1.24f
        bezelPaint.color = withAlpha(0xFFE5C98B.toInt(), if (state == "idle") 52 else 74)
        canvas.drawCircle(cx, cy, bezelR, bezelPaint)
        if (maxDim >= 260f) {
            val tickCount = 24
            val baseAngle = phase * 0.12
            for (i in 0 until tickCount) {
                val a = baseAngle + (i.toDouble() / tickCount) * Math.PI * 2.0
                val major = (i % 6 == 0)
                val r0 = bezelR - if (major) maxDim * 0.015f else maxDim * 0.007f
                val r1 = bezelR + if (major) maxDim * 0.015f else maxDim * 0.007f
                tickPaint.color = withAlpha(
                    if (major) 0xFFE5C98B.toInt() else 0xFFFFFFFF.toInt(),
                    if (major) 128 else 42
                )
                canvas.drawLine(
                    cx + (cos(a) * r0).toFloat(),
                    cy + (sin(a) * r0).toFloat(),
                    cx + (cos(a) * r1).toFloat(),
                    cy + (sin(a) * r1).toFloat(),
                    tickPaint
                )
            }
        }

        // 3. Expanding acoustic energy shockwave ripples
        if (state == "speaking" || state == "listening" || state == "thinking" || visionActive) {
            for (k in 0..1) {
                val p = ((phase * 0.30 + k * 0.5) % 1.0).toFloat()
                val rippleR = baseR * (1.03f + p * 0.48f)
                val alpha = ((1f - p) * (64 + smoothEnergy * 105)).toInt().coerceIn(0, 170)
                ripplePaint.color = withAlpha(currentColor, alpha)
                ripplePaint.strokeWidth = (3.0f - p * 1.9f).coerceAtLeast(1f)
                canvas.drawCircle(cx, cy, rippleR, ripplePaint)
            }
        }

        // 4. Dedicated Rotating Live Vision Bezel
        if (visionActive) {
            val haloR = baseR * 1.18f
            val angleDeg = ((phase * 30.0) % 360.0).toFloat()
            visionHaloPaint.shader = LinearGradient(
                cx - haloR, cy - haloR, cx + haloR, cy + haloR,
                intArrayOf(0xEE2DD4BF.toInt(), 0xEE60A5FA.toInt(), 0x88E5C98B.toInt()),
                floatArrayOf(0f, 0.52f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.save()
            canvas.rotate(angleDeg, cx, cy)
            canvas.drawCircle(cx, cy, haloR, visionHaloPaint)
            canvas.restore()
        }

        // 5. Triple counter-rotating harmonic Liquid Aurora plasma membranes
        val pts = 72
        for (layer in 0..2) {
            path.reset()
            val dir = if (layer % 2 == 0) 1.0 else -1.0
            for (i in 0..pts) {
                val angle = (i.toDouble() / pts) * Math.PI * 2.0
                val wobble = sin(angle * (3 + layer) + dir * phase * (1.18 + layer * 0.28)) * (2.6f + smoothEnergy * 12.5f) +
                    cos(angle * 2.0 - dir * phase * 0.78) * (1.8f + smoothEnergy * 7.2f)
                val r = baseR - layer * (maxDim * 0.024f) + wobble.toFloat()
                val x = cx + (cos(angle) * r).toFloat()
                val y = cy + (sin(angle) * r).toFloat()
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            path.close()
            val c1 = when (layer) {
                0 -> withAlpha(currentColor, 200)
                1 -> withAlpha(if (visionActive) 0xFF2DD4BF.toInt() else 0xFF38BDF8.toInt(), 112)
                else -> 0x4CE5C98B
            }
            val c2 = when (layer) {
                0 -> 0xB8818CF8.toInt()
                1 -> withAlpha(currentColor, 108)
                else -> 0x5260A5FA
            }
            ringPaint.shader = LinearGradient(cx - baseR, cy - baseR, cx + baseR, cy + baseR, c1, c2, Shader.TileMode.CLAMP)
            canvas.drawPath(path, ringPaint)
        }

        // 6. Deep refractive obsidian glass sphere + rim light + curved optical specular crescent
        val coreR = baseR * 0.78f
        corePaint.shader = RadialGradient(
            cx - coreR * 0.28f, cy - coreR * 0.30f, coreR * 1.15f,
            intArrayOf(0x40FFFFFF, withAlpha(currentColor, 54), 0xE6060A14.toInt()),
            floatArrayOf(0f, 0.44f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, coreR, corePaint)

        rimPaint.shader = LinearGradient(
            cx - coreR, cy - coreR, cx + coreR, cy + coreR,
            intArrayOf(0x66FFFFFF, 0x26E5C98B, 0x3360A5FA),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, coreR, rimPaint)

        // Optical top-left glass specular crescent
        val specR = coreR * 0.84f
        arcRect.set(cx - specR, cy - specR, cx + specR, cy + specR)
        specularPaint.strokeWidth = (maxDim * 0.012f).coerceIn(2f, 5.5f)
        specularPaint.shader = LinearGradient(
            cx - specR, cy - specR, cx + specR * 0.2f, cy,
            intArrayOf(0x80FFFFFF.toInt(), 0x00FFFFFF),
            null,
            Shader.TileMode.CLAMP
        )
        canvas.drawArc(arcRect, 204f, 68f, false, specularPaint)

        // 7. Orbiting micro-glint satellites (champagne gold + aurora)
        if (maxDim >= 260f) {
            for (i in 0..3) {
                val a = phase * (0.36 + i * 0.08) + i * 1.57
                val dist = bezelR + maxDim * 0.025f * sin(phase + i).toFloat()
                val px = cx + (cos(a) * dist).toFloat()
                val py = cy + (sin(a) * dist).toFloat()
                val pr = (2.1f + (i % 2) * 1.0f) * (0.75f + smoothEnergy * 0.5f)
                particlePaint.color = withAlpha(
                    if (i % 2 == 0) 0xFFE5C98B.toInt() else currentColor,
                    (130 + smoothEnergy * 100).toInt().coerceIn(90, 235)
                )
                canvas.drawCircle(px, py, pr, particlePaint)
            }
        }

        // 8. Crisp luxury center typography
        textPaint.textSize = (maxDim * 0.078f).coerceIn(22f, 40f)
        val fm = textPaint.fontMetrics
        val showSub = subText.isNotEmpty() && maxDim >= 280f
        val yOffset = if (showSub) -maxDim * 0.028f else 0f
        canvas.drawText(centerText, cx, cy - (fm.ascent + fm.descent) / 2f + yOffset, textPaint)

        if (showSub) {
            subTextPaint.textSize = (maxDim * 0.040f).coerceIn(17f, 24f)
            subTextPaint.color = if (state == "idle") 0xDDE5C98B.toInt() else 0xCCF1F5F9.toInt()
            canvas.drawText(subText, cx, cy + maxDim * 0.092f, subTextPaint)
        }

        postInvalidateOnAnimation()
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
