package com.omnilive.app.stage

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Pure JVM models and geometry/intent helpers for OmniLive v3.0.0 Stage capabilities:
 * - Interactive offline Stage Board (Markdown + KaTeX + Mermaid)
 * - Structured User Decision Prompts (tap + spoken selection)
 * - Cross-app AI Screen Teaching Annotations (box / circle / arrow / label / spotlight)
 * - Cross-app Screen Lasso (Circle-to-Ask) normalized bounding box + prompt generator
 * - Voice Intent Parser (verbal confirm/deny, voice "停" emergency stop, spoken option pick)
 */
data class StageBoardState(
    val title: String = "",
    val markdown: String = "",
    val mode: String = "rich",
    val updatedAtMs: Long = 0L,
    val isVisible: Boolean = false,
    val isMinimized: Boolean = false
) {
    fun withShow(title: String, markdown: String, mode: String = "rich", nowMs: Long = System.currentTimeMillis()): StageBoardState =
        copy(
            title = title.trim().ifEmpty { "AI 实时交互白板" },
            markdown = markdown,
            mode = mode.ifBlank { "rich" },
            updatedAtMs = nowMs,
            isVisible = true,
            isMinimized = false
        )

    fun withUpdate(title: String?, markdown: String, append: Boolean, nowMs: Long = System.currentTimeMillis()): StageBoardState {
        val nextTitle = title?.trim()?.takeIf { it.isNotEmpty() } ?: this.title.ifEmpty { "AI 实时交互白板" }
        val nextMd = if (append && this.markdown.isNotBlank()) "${this.markdown}\n\n$markdown" else markdown
        return copy(
            title = nextTitle,
            markdown = nextMd,
            updatedAtMs = nowMs,
            isVisible = true,
            isMinimized = false
        )
    }

    fun withClosed(): StageBoardState = copy(isVisible = false, isMinimized = false)

    fun withMinimized(minimized: Boolean): StageBoardState = copy(isMinimized = minimized)

    fun hasContent(): Boolean = title.isNotBlank() || markdown.isNotBlank()
}

data class StagePromptRequest(
    val promptId: String = UUID.randomUUID().toString().take(8),
    val title: String,
    val message: String = "",
    val options: List<String>,
    val allowVoice: Boolean = true
)

data class ScreenAnnotation(
    val kind: String, // "box" | "circle" | "arrow" | "label" | "spotlight"
    val rx: Float,
    val ry: Float,
    val width: Float = 0.16f,
    val height: Float = 0.08f,
    val toRx: Float = rx,
    val toRy: Float = ry,
    val text: String = "",
    val colorHex: String = "#38BDF8"
) {
    companion object {
        fun parseList(array: JSONArray?, gridCols: Int = 8, gridRows: Int = 16): List<ScreenAnnotation> {
            if (array == null) return emptyList()
            val out = mutableListOf<ScreenAnnotation>()
            for (i in 0 until min(array.length(), 12)) {
                val obj = array.optJSONObject(i) ?: continue
                val kind = obj.optString("kind", "box").trim().lowercase().let {
                    if (it in setOf("box", "circle", "arrow", "label", "spotlight")) it else "box"
                }
                val cellPt = resolveGridCellCenter(obj.optString("grid_cell"), gridCols, gridRows)
                val rx = if (obj.has("rx")) obj.optDouble("rx", 0.5).toFloat() else (cellPt?.first ?: 0.5f)
                val ry = if (obj.has("ry")) obj.optDouble("ry", 0.5).toFloat() else (cellPt?.second ?: 0.5f)
                val toCellPt = resolveGridCellCenter(obj.optString("to_grid_cell"), gridCols, gridRows)
                val toRx = if (obj.has("to_rx")) obj.optDouble("to_rx", rx.toDouble()).toFloat() else (toCellPt?.first ?: rx)
                val toRy = if (obj.has("to_ry")) obj.optDouble("to_ry", ry.toDouble()).toFloat() else (toCellPt?.second ?: ry)
                val w = obj.optDouble("width", if (kind == "circle") 0.14 else 0.22).toFloat().coerceIn(0.04f, 0.96f)
                val h = obj.optDouble("height", if (kind == "circle") 0.10 else 0.08).toFloat().coerceIn(0.03f, 0.96f)
                val color = sanitizeColorHex(obj.optString("color", "#38BDF8"))
                out.add(
                    ScreenAnnotation(
                        kind = kind,
                        rx = rx.coerceIn(0.02f, 0.98f),
                        ry = ry.coerceIn(0.02f, 0.98f),
                        width = w,
                        height = h,
                        toRx = toRx.coerceIn(0.02f, 0.98f),
                        toRy = toRy.coerceIn(0.02f, 0.98f),
                        text = obj.optString("text", "").trim().take(40),
                        colorHex = color
                    )
                )
            }
            return out
        }

        fun resolveGridCellCenter(cell: String?, cols: Int, rows: Int): Pair<Float, Float>? {
            val clean = cell?.trim()?.uppercase()?.replace("#", "") ?: return null
            if (clean.length < 2) return null
            val colChar = clean[0]
            if (colChar !in 'A'..'Z') return null
            val colIdx = colChar - 'A'
            val rowNum = clean.substring(1).toIntOrNull() ?: return null
            if (colIdx !in 0 until cols || rowNum !in 1..rows) return null
            val rx = (colIdx + 0.5f) / cols.toFloat()
            val ry = (rowNum - 0.5f) / rows.toFloat()
            return rx.coerceIn(0.02f, 0.98f) to ry.coerceIn(0.02f, 0.98f)
        }

        private fun sanitizeColorHex(raw: String): String {
            val s = raw.trim()
            return when (s.lowercase()) {
                "red", "danger" -> "#FB7185"
                "green", "emerald" -> "#34D399"
                "amber", "yellow", "orange" -> "#FBBF24"
                "purple", "violet" -> "#A78BFA"
                "cyan", "blue", "" -> "#38BDF8"
                else -> if (Regex("^#[0-9a-fA-F]{6}([0-9a-fA-F]{2})?$").matches(s)) s else "#38BDF8"
            }
        }
    }
}

data class LassoBounds(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val cx: Float,
    val cy: Float,
    val strokePointCount: Int
) {
    val width: Float get() = (right - left).coerceAtLeast(0.01f)
    val height: Float get() = (bottom - top).coerceAtLeast(0.01f)
    val areaRatio: Float get() = width * height

    fun buildPromptInstruction(userNote: String = ""): String {
        val cxPct = (cx * 100f).toInt()
        val cyPct = (cy * 100f).toInt()
        val lPct = (left * 100f).toInt()
        val tPct = (top * 100f).toInt()
        val rPct = (right * 100f).toInt()
        val bPct = (bottom * 100f).toInt()
        val base = "用户在当前屏幕上用青色荧光线圈出了一块重点区域：中心约 (${cxPct}%, ${cyPct}%)，" +
            "归一化坐标 rx=${"%.3f".format(cx)}, ry=${"%.3f".format(cy)}，" +
            "范围 [${lPct}%..${rPct}%, ${tPct}%..${bPct}%]。" +
            "请重点观察青色圈选框及局部放大图里的内容；若用户未补充问题，请简明描述你看到的关键内容并询问需要怎么处理；若用户要求点击这里，可直接按该位置精准操作。"
        return if (userNote.isNotBlank()) "$base\n用户补充说明：$userNote" else base
    }

    companion object {
        /**
         * Computes a clamped normalized bounding box from raw pixel stroke points.
         * Automatically expands tiny taps/circles to a minimum 8% screen dimension so AI can clearly see context.
         */
        fun fromPixelPoints(points: List<Pair<Float, Float>>, screenW: Int, screenH: Int): LassoBounds? {
            if (points.isEmpty() || screenW <= 0 || screenH <= 0) return null
            var minX = Float.MAX_VALUE
            var minY = Float.MAX_VALUE
            var maxX = -Float.MAX_VALUE
            var maxY = -Float.MAX_VALUE
            for ((x, y) in points) {
                minX = min(minX, x)
                minY = min(minY, y)
                maxX = max(maxX, x)
                maxY = max(maxY, y)
            }
            var l = (minX / screenW).coerceIn(0f, 1f)
            var t = (minY / screenH).coerceIn(0f, 1f)
            var r = (maxX / screenW).coerceIn(0f, 1f)
            var b = (maxY / screenH).coerceIn(0f, 1f)

            val minW = 0.08f
            val minH = 0.06f
            if (r - l < minW) {
                val mid = (l + r) / 2f
                l = (mid - minW / 2f).coerceIn(0f, 1f - minW)
                r = (l + minW).coerceIn(minW, 1f)
            }
            if (b - t < minH) {
                val mid = (t + b) / 2f
                t = (mid - minH / 2f).coerceIn(0f, 1f - minH)
                b = (t + minH).coerceIn(minH, 1f)
            }
            val cx = ((l + r) / 2f).coerceIn(0.01f, 0.99f)
            val cy = ((t + b) / 2f).coerceIn(0.01f, 0.99f)
            return LassoBounds(l, t, r, b, cx, cy, points.size)
        }
    }
}

/**
 * Natural-language voice intent parser for hands-free Mossdive safety & interactive loops:
 * - Verbal confirmation (approve / deny) for sensitive phone actions
 * - Voice emergency stop ("停", "别动", "急停") during active phone control
 * - Verbal selection on structured Stage Prompts ("选第二个", "第一个", or option keyword)
 */
object VoiceIntentParser {
    private val stripPunctRegex = Regex("[\\s\\p{P}，。！？、；：\"'（）()【】\\[\\]]+")

    private val approveTokens = setOf(
        "允许", "确认", "同意", "好的", "可以", "行", "确定", "继续", "执行", "允许本次", "确认执行",
        "yes", "ok", "okay", "approve", "confirm", "proceed", "goahead"
    )
    private val denyTokens = setOf(
        "拒绝", "取消", "不要", "不行", "算了", "别点", "不许", "停", "停止", "别执行", "关闭",
        "no", "cancel", "deny", "reject", "stop", "abort"
    )
    private val emergencyStopTokens = setOf(
        "停", "停一下", "停下", "停止", "别动", "别点了", "急停", "停止操作", "停止操控", "住手", "暂停操控",
        "stop", "halt", "freeze", "emergencystop"
    )

    private fun normalize(raw: String): String =
        raw.trim().lowercase().replace(stripPunctRegex, "")

    /**
     * Parses verbal approve/deny intent when a confirmation card is awaiting user decision.
     * Deliberately conservative on long conversational sentences to prevent accidental approvals.
     */
    fun parseConfirmIntent(transcript: String): Boolean? {
        val norm = normalize(transcript)
        if (norm.isEmpty() || norm.length > 14) return null
        if (norm in denyTokens) return false
        if (norm in approveTokens) return true
        if (denyTokens.any { it.length >= 2 && norm.contains(it) }) return false
        if (approveTokens.any { it.length >= 2 && norm.contains(it) }) return true
        return null
    }

    /**
     * Detects urgent short voice commands to halt active AI phone control immediately.
     */
    fun parseEmergencyStopIntent(transcript: String): Boolean {
        val norm = normalize(transcript)
        if (norm.isEmpty() || norm.length > 10) return false
        if (norm in emergencyStopTokens) return true
        return norm.length <= 6 && emergencyStopTokens.any { it.length >= 2 && norm.contains(it) }
    }

    /**
     * Matches spoken user reply against a Stage Prompt's options (supports ordinal numbers & option text).
     * Returns "__CANCEL__" if user explicitly dismisses the prompt, or matched option string, or null.
     */
    fun matchPromptOption(transcript: String, options: List<String>): String? {
        if (options.isEmpty()) return null
        val norm = normalize(transcript)
        if (norm.isEmpty() || norm.length > 36) return null
        val cancelWords = setOf("取消", "算了", "关闭", "不选", "都不选", "cancel", "close", "none")
        if (norm in cancelWords || (norm.length <= 8 && cancelWords.any { it.length >= 2 && norm.contains(it) })) {
            return "__CANCEL__"
        }

        // 1. Direct ordinal match: "第一个" / "选2" / "第3项" / "第二个方案" / "option 1"
        val ordinalMap = listOf(
            0 to listOf("第一", "选一", "选1", "第1", "一号", "1号", "first", "option1", "number1"),
            1 to listOf("第二", "选二", "选两", "选2", "第2", "二号", "2号", "second", "option2", "number2"),
            2 to listOf("第三", "选三", "选3", "第3", "三号", "3号", "third", "option3", "number3"),
            3 to listOf("第四", "选四", "选4", "第4", "四号", "4号", "fourth", "option4", "number4"),
            4 to listOf("第五", "选五", "选5", "第5", "五号", "5号", "fifth", "option5", "number5"),
            5 to listOf("第六", "选六", "选6", "第6", "六号", "6号", "sixth", "option6", "number6")
        )
        for ((idx, pats) in ordinalMap) {
            if (idx < options.size && pats.any { norm.contains(it) }) {
                return options[idx]
            }
        }
        // Single digit reply "1".."6"
        val exactDigit = norm.toIntOrNull()
        if (exactDigit != null && exactDigit in 1..options.size) {
            return options[exactDigit - 1]
        }

        // 2. Exact or substring match against option labels (prefer longest match)
        var best: String? = null
        var bestLen = 0
        for (opt in options) {
            val optNorm = normalize(opt)
            if (optNorm.isEmpty()) continue
            if (norm == optNorm) return opt
            if (optNorm.length >= 2 && (norm.contains(optNorm) || (norm.length >= 2 && optNorm.contains(norm)))) {
                val score = min(norm.length, optNorm.length)
                if (score > bestLen && abs(norm.length - optNorm.length) <= 12) {
                    bestLen = score
                    best = opt
                }
            }
        }
        return best
    }
}
