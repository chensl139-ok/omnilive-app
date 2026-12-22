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

/**
 * Next-gen 60fps reactive multimodal Voice & Vision Orb:
 * - Smooth spring-interpolated color & energy morphing across idle / listening / thinking / speaking
 * - Concentric acoustic pulse ripples + orbiting luminous particles
 * - Distinct Emerald/Cyan Vision Halo ring when live Camera or Screen visual stream is active
 */
class VoiceOrbView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val auraPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ripplePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }
    private val visionHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4.5f
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val particlePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
        letterSpacing = 0.14f
    }
    private val subTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xCCBAE6FD.toInt()
        textAlign = Paint.Align.CENTER
        letterSpacing = 0.08f
    }
    private val path = Path()

    private var state: String = "idle"
    private var centerText: String = "LIVE"
    private var subText: String = "轻点开始"
    private var accentColor: Int = 0xFF38BDF8.toInt()
    private var currentColor: Int = 0xFF38BDF8.toInt()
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
            "idle" -> "轻点开始"
            "speaking" -> "轻点打断"
            "ready", "listening" -> if (visionActive) "实时视觉中" else "直接说话"
            "thinking" -> "AI 处理中"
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
            "speaking" -> maxOf(0.30f, outputLevel * 1.25f)
            "listening" -> maxOf(0.22f, inputLevel * 1.25f)
            "connecting", "thinking" -> 0.24f
            "ready" -> if (visionActive) 0.16f else 0.10f
            else -> 0.06f
        }.coerceAtMost(0.95f)
        smoothEnergy += (targetEnergy - smoothEnergy) * 0.14f
        phase += 0.028 + smoothEnergy * 0.085

        val targetPrimary = when (state) {
            "speaking" -> 0xFF38BDF8.toInt()
            "listening" -> 0xFF34D399.toInt()
            "thinking" -> 0xFFA78BFA.toInt()
            "connecting" -> 0xFFF59E0B.toInt()
            else -> if (visionActive) 0xFF10B981.toInt() else accentColor
        }
        currentColor = lerpColor(currentColor, targetPrimary, 0.10f)
        val baseR = maxDim * (0.275f + smoothEnergy * 0.065f)

        // 1. Deep outer ambient nebula aura
        auraPaint.shader = RadialGradient(
            cx, cy, baseR * 1.65f,
            intArrayOf(withAlpha(currentColor, 110), 0x26818CF8, Color.TRANSPARENT),
            floatArrayOf(0.12f, 0.56f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, baseR * 1.65f, auraPaint)

        // 2. Expanding acoustic pulse ripples when listening / speaking / thinking
        if (state == "speaking" || state == "listening" || state == "thinking" || visionActive) {
            for (k in 0..1) {
                val p = ((phase * 0.32 + k * 0.5) % 1.0).toFloat()
                val rippleR = baseR * (1.02f + p * 0.52f)
                val alpha = ((1f - p) * (70 + smoothEnergy * 110)).toInt().coerceIn(0, 180)
                ripplePaint.color = withAlpha(currentColor, alpha)
                ripplePaint.strokeWidth = (3.5f - p * 2.2f).coerceAtLeast(1f)
                canvas.drawCircle(cx, cy, rippleR, ripplePaint)
            }
        }

        // 3. Dedicated Vision Shimmer Halo when Camera / Screen live video stream is active
        if (visionActive) {
            val haloR = baseR * 1.18f
            val angleDeg = ((phase * 28.0) % 360.0).toFloat()
            visionHaloPaint.shader = LinearGradient(
                cx - haloR, cy - haloR, cx + haloR, cy + haloR,
                intArrayOf(0xDD10B981.toInt(), 0xDD38BDF8.toInt(), 0x55818CF8),
                floatArrayOf(0f, 0.5f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.save()
            canvas.rotate(angleDeg, cx, cy)
            canvas.drawCircle(cx, cy, haloR, visionHaloPaint)
            canvas.restore()
        }

        // 4. Three organic fluid wave layers
        val pts = 72
        for (layer in 0..2) {
            path.reset()
            for (i in 0..pts) {
                val angle = (i.toDouble() / pts) * Math.PI * 2.0
                val wobble = sin(angle * (3 + layer) + phase * (1.25 + layer * 0.32)) * (3.5f + smoothEnergy * 14f) +
                    cos(angle * 2.0 - phase * 0.85) * (2.2f + smoothEnergy * 8f)
                val r = baseR - layer * (maxDim * 0.028f) + wobble.toFloat()
                val x = cx + (cos(angle) * r).toFloat()
                val y = cy + (sin(angle) * r).toFloat()
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            path.close()
            val c1 = when (layer) {
                0 -> withAlpha(currentColor, 215)
                1 -> withAlpha(if (visionActive) 0xFF10B981.toInt() else 0xFF34D399.toInt(), 115)
                else -> 0x4CE0F2FE
            }
            val c2 = when (layer) {
                0 -> 0xB8818CF8.toInt()
                1 -> withAlpha(currentColor, 120)
                else -> 0x4C818CF8
            }
            ringPaint.shader = LinearGradient(cx - baseR, cy - baseR, cx + baseR, cy + baseR, c1, c2, Shader.TileMode.CLAMP)
            canvas.drawPath(path, ringPaint)
        }

        // 5. Glassmorphic specular core
        corePaint.shader = RadialGradient(
            cx - baseR * 0.24f, cy - baseR * 0.26f, baseR * 0.82f,
            intArrayOf(0x78FFFFFF, withAlpha(currentColor, 48), 0x22070911),
            floatArrayOf(0f, 0.52f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, baseR * 0.74f, corePaint)

        // 6. Subtle orbiting particles when compact or active
        if (maxDim >= 260f) {
            for (i in 0..4) {
                val a = phase * (0.45 + i * 0.08) + i * 1.256
                val dist = baseR * (1.22f + 0.14f * sin(phase + i).toFloat())
                val px = cx + (cos(a) * dist).toFloat()
                val py = cy + (sin(a) * dist).toFloat()
                val pr = (2.5f + (i % 3) * 1.1f) * (0.7f + smoothEnergy * 0.6f)
                particlePaint.color = withAlpha(currentColor, (120 + smoothEnergy * 110).toInt().coerceIn(80, 230))
                canvas.drawCircle(px, py, pr, particlePaint)
            }
        }

        // 7. Crisp center state text + subtle hint
        textPaint.textSize = (maxDim * 0.082f).coerceIn(22f, 42f)
        val fm = textPaint.fontMetrics
        val showSub = subText.isNotEmpty() && maxDim >= 300f
        val yOffset = if (showSub) -maxDim * 0.025f else 0f
        canvas.drawText(centerText, cx, cy - (fm.ascent + fm.descent) / 2f + yOffset, textPaint)

        if (showSub) {
            subTextPaint.textSize = (maxDim * 0.044f).coerceIn(18f, 26f)
            canvas.drawText(subText, cx, cy + maxDim * 0.095f, subTextPaint)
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
