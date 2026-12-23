package com.omnilive.app.phone

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max

/**
 * Pure JVM-testable Tap Precision 3.0 Engine:
 * 1. Symbol & UI control alias expansion (e.g., Calculator "+" <-> "加", "=" <-> "等于", "÷" <-> "除")
 * 2. Clickability-aware target ranking (native clickable A11y controls outrank passive headers & OCR)
 * 3. Magnetic Snap-to-Clickable (pulls near-miss coordinates within ~45px dead-gaps onto exact button centers,
 *    while auto-disabling on 3D games / SurfaceViews and refusing ambiguous equidistant buttons)
 */
data class TapCandidate(
    val text: String,
    val rx: Float,
    val ry: Float,
    val left: Float = (rx - 0.03f).coerceIn(0f, 1f),
    val top: Float = (ry - 0.02f).coerceIn(0f, 1f),
    val right: Float = (rx + 0.03f).coerceIn(0f, 1f),
    val bottom: Float = (ry + 0.02f).coerceIn(0f, 1f),
    val clickable: Boolean = false,
    val source: String = "ocr" // "a11y" | "ocr" | "icon"
)

data class SnapResult(
    val rx: Float,
    val ry: Float,
    val snapped: Boolean,
    val targetLabel: String = "",
    val dx: Float = 0f,
    val dy: Float = 0f
)

object TapPrecisionEngine {

    private val aliasGroups: List<Set<String>> = listOf(
        setOf("+", "＋", "加", "加号", "相加", "plus", "add"),
        setOf("-", "−", "－", "减", "减号", "相减", "minus", "subtract"),
        setOf("*", "×", "✕", "✖", "乘", "乘号", "相乘", "multiply"),
        setOf("/", "÷", "除", "除号", "相除", "divide"),
        setOf("=", "＝", "等于", "等号", "equals", "equal"),
        setOf("c", "ac", "清除", "清空", "归零", "clear", "allclear"),
        setOf("del", "backspace", "退格", "删除", "清除一位", "delete"),
        setOf("%", "％", "百分号", "百分比", "percent"),
        setOf(".", "。", "小数点", "point", "dot"),
        setOf("搜索", "查找", "搜索框", "search"),
        setOf("关闭", "叉号", "close"),
        setOf("返回", "上一页", "back")
    )

    private val aliasLookup: Map<String, Set<String>> by lazy {
        val map = HashMap<String, Set<String>>()
        for (group in aliasGroups) {
            for (token in group) {
                map[token] = group
            }
        }
        map
    }

    fun normalizeToken(raw: String): String =
        raw.trim().lowercase().replace(Regex("\\s+"), "")

    fun expandAliases(query: String): Set<String> {
        val norm = normalizeToken(query)
        if (norm.isEmpty()) return emptySet()
        return aliasLookup[norm] ?: setOf(norm)
    }

    /**
     * Clickability-aware target selector for `phone_tap_text` & `phone_tap_sequence`.
     * Strongly favors native clickable Accessibility controls over static page headers and OCR spans.
     */
    fun selectBestTarget(
        query: String,
        candidates: List<TapCandidate>,
        near: String = "",
        position: String = "",
        index: Int = 1
    ): Pair<TextMatchCandidate?, Int> {
        val normQ = normalizeToken(query)
        if (normQ.isEmpty()) return null to 0
        val expanded = expandAliases(normQ)
        val isSingleSymbolOrDigit = normQ.length == 1

        val scored = mutableListOf<Pair<TapCandidate, Int>>()

        for (c in candidates) {
            val norm = normalizeToken(c.text)
            if (norm.isEmpty()) continue

            val baseScore = when {
                norm == normQ -> 100
                norm in expanded -> 96
                // For single digits/symbols ("7", "+", "="), NEVER substring-match inside long strings like "78" or "17:30"!
                isSingleSymbolOrDigit -> {
                    if (expanded.any { it.length >= 2 && (norm == it || norm.startsWith(it)) }) 90 else -1
                }
                norm.contains(normQ) -> {
                    val lenPenalty = (norm.length - normQ.length).coerceAtMost(24)
                    84 - lenPenalty
                }
                normQ.contains(norm) && norm.length >= 2 -> 74
                expanded.any { it.length >= 2 && norm.contains(it) } -> 78
                normQ.length >= 2 && norm.length >= 2 -> {
                    val common = normQ.count { it in norm }
                    val ratio = common.toFloat() / maxOf(normQ.length, norm.length).toFloat()
                    if (ratio >= 0.66f) (ratio * 58).toInt() else -1
                }
                else -> -1
            }

            if (baseScore > 0) {
                val clickBonus = when {
                    c.source == "a11y" && c.clickable -> 30
                    c.source == "a11y" -> 8
                    c.source == "ocr" -> 4
                    else -> 0
                }
                scored.add(c to (baseScore + clickBonus))
            }
        }

        if (scored.isEmpty()) return null to 0

        // Deduplicate spatially close points keeping the highest-scored (clickable!) candidate
        val deduped = mutableListOf<TextMatchCandidate>()
        for ((cand, score) in scored.sortedByDescending { it.second }) {
            if (deduped.none { hypot((it.rx - cand.rx).toDouble(), (it.ry - cand.ry).toDouble()) < 0.03 }) {
                deduped.add(TextMatchCandidate(cand.text, cand.rx, cand.ry, score))
            }
        }
        if (deduped.isEmpty()) return null to 0

        // Keep top score tier (within 22 points of best) so an exact clickable button isn't tied with weak fuzzy text
        val topScore = deduped.maxOf { it.score }
        val finalists = deduped.filter { it.score >= topScore - 22 }
        if (finalists.size == 1) return finalists[0] to finalists.size

        // 1. Anchor disambiguation via `near`
        if (near.isNotBlank()) {
            val nq = normalizeToken(near)
            val anchor = candidates.firstOrNull { normalizeToken(it.text) == nq }
                ?: candidates.firstOrNull {
                    val ln = normalizeToken(it.text)
                    ln.contains(nq) || (ln.length >= 2 && nq.contains(ln))
                }
            if (anchor != null) {
                val bestNear = finalists.minByOrNull { c ->
                    val dx = abs(c.rx - anchor.rx)
                    val dy = abs(c.ry - anchor.ry)
                    dy * 2.5f + dx
                }
                if (bestNear != null) return bestNear to finalists.size
            }
        }

        // 2. Positional disambiguation
        val posPicked = when (position.trim().lowercase()) {
            "top", "up" -> finalists.minByOrNull { it.ry }
            "bottom", "down" -> finalists.maxByOrNull { it.ry }
            "left" -> finalists.minByOrNull { it.rx }
            "right" -> finalists.maxByOrNull { it.rx }
            "top_left", "tl" -> finalists.minByOrNull { it.rx + it.ry }
            "top_right", "tr" -> finalists.minByOrNull { (1f - it.rx) + it.ry }
            "bottom_left", "bl" -> finalists.minByOrNull { it.rx + (1f - it.ry) }
            "bottom_right", "br" -> finalists.minByOrNull { (1f - it.rx) + (1f - it.ry) }
            else -> null
        }
        if (posPicked != null) return posPicked to finalists.size

        // 3. If single top candidate has clear score lead (e.g., clickable button +30 vs passive title!), pick it immediately
        if (index == 1) {
            val byScore = finalists.sortedByDescending { it.score }
            if (byScore.size >= 2 && byScore[0].score - byScore[1].score >= 15) {
                return byScore[0] to finalists.size
            }
        }

        // 4. Deterministic reading order (top-to-bottom, left-to-right) + 1-based index
        val ordered = finalists.sortedWith(compareBy<TextMatchCandidate> { (it.ry * 16).toInt() }.thenBy { it.rx })
        val pickIdx = (index - 1).coerceIn(0, ordered.lastIndex)
        return ordered[pickIdx] to ordered.size
    }

    /**
     * Magnetic Snap-to-Clickable Calibration:
     * Pulls slight VLM coordinate drift onto the exact geometric center of the containing or
     * unambiguously nearest clickable native control. Disabled automatically on 3D games (<= 3 UI nodes).
     */
    fun magneticSnap(
        rx: Float,
        ry: Float,
        marks: List<ScreenMark>,
        maxEdgeRadius: Float = 0.042f
    ): SnapResult {
        val clickableUi = marks.filter { it.kind == "ui" && it.clickable }
        if (clickableUi.size <= 3) {
            return SnapResult(rx, ry, snapped = false)
        }

        // 1. Inside-box hit: prefer smallest-area clickable control containing (rx, ry)
        val containing = clickableUi
            .filter { rx in it.left..it.right && ry in it.top..it.bottom }
            .filter { (it.right - it.left) < 0.92f || (it.bottom - it.top) < 0.25f }
            .minByOrNull { (it.right - it.left) * (it.bottom - it.top) }
        if (containing != null) {
            return SnapResult(
                rx = containing.rx,
                ry = containing.ry,
                snapped = true,
                targetLabel = containing.label,
                dx = containing.rx - rx,
                dy = containing.ry - ry
            )
        }

        // 2. Near-miss dead-gap pull: compute shortest distance from (rx, ry) to each button's bounding box
        val ranked = clickableUi.map { m ->
            val dx = max(0f, max(m.left - rx, rx - m.right))
            val dy = max(0f, max(m.top - ry, ry - m.bottom))
            val edgeDist = hypot(dx.toDouble(), dy.toDouble()).toFloat()
            m to edgeDist
        }.sortedBy { it.second }

        val nearest = ranked.firstOrNull() ?: return SnapResult(rx, ry, snapped = false)
        if (nearest.second > maxEdgeRadius) {
            return SnapResult(rx, ry, snapped = false)
        }

        // Ambiguity guard: if two buttons are nearly equidistant in a gap, do NOT guess wildly
        val second = ranked.getOrNull(1)
        if (second != null && nearest.second > 0.014f && second.second < nearest.second * 1.35f) {
            return SnapResult(rx, ry, snapped = false)
        }

        val m = nearest.first
        return SnapResult(
            rx = m.rx,
            ry = m.ry,
            snapped = true,
            targetLabel = m.label,
            dx = m.rx - rx,
            dy = m.ry - ry
        )
    }
}
