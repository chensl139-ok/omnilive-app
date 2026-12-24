package com.omnilive.app.phone

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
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
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.omnilive.app.stage.FloatingHudController
import com.omnilive.app.stage.LassoBounds
import com.omnilive.app.stage.ScreenAnnotation
import com.omnilive.app.stage.ScreenAnnotationOverlay
import com.omnilive.app.stage.ScreenLassoOverlay
import com.omnilive.app.stage.StagePromptOverlay
import com.omnilive.app.stage.StagePromptRequest
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

data class InputTextResult(
    val ok: Boolean,
    val submitted: Boolean,
    val method: String // "set_text" | "paste_guard" | "no_editable"
)

data class OcrToken(
    val text: String,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val rx: Float,
    val ry: Float
)

data class ScreenMark(
    val id: Int,
    val kind: String,      // "ui" | "ocr" | "icon"
    val label: String,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val rx: Float,
    val ry: Float,
    val gridCell: String,
    val clickable: Boolean = true
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("kind", kind)
        put("label", label.take(36))
        put("rx", (rx * 1000).toInt() / 1000.0)
        put("ry", (ry * 1000).toInt() / 1000.0)
        put("grid_cell", gridCell)
    }
}

data class ZoomRegion(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val cols: Int = 6,
    val rows: Int = 6
) {
    fun resolveZoomCell(cell: String, sub: String = "center"): Pair<Float, Float>? {
        val clean = cell.trim().uppercase().replace("#", "")
        val idx1Based = when {
            clean.startsWith("Z") -> clean.substring(1).toIntOrNull()
            clean.length == 2 && clean[0] in 'A'..'F' && clean[1] in '1'..'6' -> {
                val c = clean[0] - 'A'
                val r = clean[1] - '1'
                r * cols + c + 1
            }
            else -> clean.toIntOrNull()
        } ?: return null
        if (idx1Based !in 1..(cols * rows)) return null
        val c = (idx1Based - 1) % cols
        val r = (idx1Based - 1) / cols
        val cellW = (right - left) / cols
        val cellH = (bottom - top) / rows
        val (dx, dy) = subCellOffset(sub, cellW, cellH)
        val rx = left + (c + 0.5f) * cellW + dx
        val ry = top + (r + 0.5f) * cellH + dy
        return rx.coerceIn(0.005f, 0.995f) to ry.coerceIn(0.005f, 0.995f)
    }

    companion object {
        fun subCellOffset(sub: String, cellW: Float, cellH: Float): Pair<Float, Float> {
            val ox = cellW * 0.28f
            val oy = cellH * 0.28f
            return when (sub.trim().lowercase()) {
                "top", "up" -> 0f to -oy
                "bottom", "down" -> 0f to oy
                "left" -> -ox to 0f
                "right" -> ox to 0f
                "tl", "top_left" -> -ox to -oy
                "tr", "top_right" -> ox to -oy
                "bl", "bottom_left" -> -ox to oy
                "br", "bottom_right" -> ox to oy
                else -> 0f to 0f
            }
        }
    }
}

data class ScreenChangeResult(
    val changed: Boolean,
    val pixelDiffPct: Float,
    val ocrOverlap: Float,
    val reason: String
)

data class CapturedScreen(
    val dataUrl: String,
    val width: Int,
    val height: Int,
    val orientation: String,
    val gridCols: Int,
    val gridRows: Int,
    val thumbHash: IntArray,
    val ocrTokens: List<OcrToken>,
    val ocrElements: JSONArray,
    val marks: List<ScreenMark>,
    val marksJson: JSONArray,
    val zoomDataUrl: String? = null,
    val zoomRegion: ZoomRegion? = null,
    val a11yDigest: String = ""
)

data class ZoomCaptureResult(
    val dataUrl: String,
    val region: ZoomRegion,
    val width: Int,
    val height: Int,
    val orientation: String,
    val ocrTokens: List<OcrToken>,
    val ocrElements: JSONArray
)

/**
 * Native on-device Android AccessibilityService enabling high-precision AI phone control:
 * - Set-of-Mark (#1..#N) unifying clickable Accessibility nodes (incl. icon-only buttons),
 *   element-split ML Kit Chinese OCR spans, and fast on-device visual game icon detectors
 * - Aspect-ratio-matched non-occluding full-screen grid (A1..P8 landscape / A1..H16 portrait)
 * - 3x Native-Resolution Sniper Zoom (Z1..Z36) for pinpoint small-icon / avatar / X clicking
 * - Smart OCR+Pixel screen-change verification immune to 3D animated game backgrounds
 * - Android 11+ takeScreenshot() rate-limit protection (prevents ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT)
 */
class OmniAccessibilityService : AccessibilityService() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ocrRecognizer by lazy {
        TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
    }
    private val hudController by lazy { FloatingHudController(this) }
    private val annotationOverlay by lazy { ScreenAnnotationOverlay(this) }
    private val lassoOverlay by lazy { ScreenLassoOverlay(this) }
    private val stagePromptOverlay by lazy { StagePromptOverlay() }
    private var confirmOverlayView: View? = null
    private var currentStopCallback: (() -> Unit)? = null
    private var currentMicCallback: (() -> Boolean)? = null
    private var currentInterruptCallback: (() -> Unit)? = null
    private var currentLassoCallback: (() -> Unit)? = null
    @Volatile private var lastScreenshotElapsedMs: Long = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "OmniAccessibilityService connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // On-demand traversal when AI invokes phone control tools
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        hideStatusPill()
        hideFloatingConfirm()
        annotationOverlay.destroy()
        lassoOverlay.dismiss()
        stagePromptOverlay.dismiss()
        if (instance === this) instance = null
        super.onDestroy()
    }

    fun getScreenMetrics(): Pair<Int, Int> {
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.maximumWindowMetrics.bounds
            return bounds.width().coerceAtLeast(360) to bounds.height().coerceAtLeast(360)
        }
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(dm)
        return dm.widthPixels.coerceAtLeast(360) to dm.heightPixels.coerceAtLeast(360)
    }

    fun getForegroundPackageName(): String {
        val topWinPkg = runCatching {
            windows
                ?.filter { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION && it.root != null }
                ?.maxByOrNull { it.layer }
                ?.root?.packageName?.toString()
        }.getOrNull()
        if (!topWinPkg.isNullOrBlank()) return topWinPkg
        return runCatching { rootInActiveWindow?.packageName?.toString().orEmpty() }.getOrDefault("")
    }

    /**
     * Returns true for thin top Status Bar or thin bottom Navigation/Gesture Bar windows
     * (`TYPE_SYSTEM` from `com.android.systemui`), so they NEVER steal top-window priority
     * from the foreground application (`com.miui.calculator`, `com.android.settings`, etc.),
     * while preserving real system modals (AlertDialogs, Notification Shade, Permission Popups).
     */
    private fun isSystemBarWindow(win: android.view.accessibility.AccessibilityWindowInfo, screenH: Int): Boolean {
        if (win.type != android.view.accessibility.AccessibilityWindowInfo.TYPE_SYSTEM) return false
        val rect = Rect()
        runCatching { win.getBoundsInScreen(rect) }
        if (rect.isEmpty) return false
        val pkg = win.root?.packageName?.toString().orEmpty()
        val isThinTopBar = rect.top <= 8 && rect.bottom <= (screenH * 0.095f).toInt()
        val isThinBottomBar = rect.top >= (screenH * 0.905f).toInt()
        val isTinySystemUi = pkg == "com.android.systemui" && rect.height() <= (screenH * 0.10f).toInt()
        return isThinTopBar || isThinBottomBar || isTinySystemUi
    }

    /**
     * Returns all interactive accessibility window roots ordered from topmost layer downward,
     * excluding thin Status/Navigation bars (and excluding IME unless requested), falling back
     * to `rootInActiveWindow` when `windows` is empty.
     * Crucial for detecting system AlertDialogs (e.g. HyperOS Force-Stop confirmation) and Recents!
     */
    private fun allInteractiveRoots(includeIme: Boolean = false): List<Pair<Int, AccessibilityNodeInfo>> {
        val list = mutableListOf<Pair<Int, AccessibilityNodeInfo>>()
        val (_, screenH) = getScreenMetrics()
        runCatching {
            val wins = windows?.sortedByDescending { it.layer }.orEmpty()
            for (win in wins) {
                val t = win.type
                val allowed = t == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION ||
                    (t == android.view.accessibility.AccessibilityWindowInfo.TYPE_SYSTEM && !isSystemBarWindow(win, screenH)) ||
                    (includeIme && t == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD)
                if (allowed) {
                    val r = win.root
                    if (r != null) list.add(win.layer to r)
                }
            }
        }
        if (list.isEmpty()) {
            rootInActiveWindow?.let { list.add(0 to it) }
        }
        return list
    }

    private fun isEffectivelyEnabled(node: AccessibilityNodeInfo): Boolean {
        if (!node.isEnabled) return false
        var cur: AccessibilityNodeInfo? = node.parent
        var hops = 0
        while (cur != null && hops < 4) {
            if (!cur.isEnabled) return false
            if (cur.isClickable) return cur.isEnabled
            cur = cur.parent
            hops++
        }
        return true
    }

    private fun findClickableAncestor(node: AccessibilityNodeInfo, maxHops: Int = 4): AccessibilityNodeInfo? {
        var cur: AccessibilityNodeInfo? = node
        var hops = 0
        while (cur != null && hops <= maxHops) {
            if (cur.isClickable || cur.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }) {
                return cur
            }
            cur = cur.parent
            hops++
        }
        return null
    }

    private fun nodeToHit(node: AccessibilityNodeInfo, w: Int, h: Int): UiNodeHit? {
        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (rect.isEmpty) return null
        if (rect.right <= 2 || rect.left >= w - 2 || rect.bottom <= 2 || rect.top >= h - 2) return null
        val wf = w.toFloat().coerceAtLeast(1f)
        val hf = h.toFloat().coerceAtLeast(1f)
        val l = (rect.left / wf).coerceIn(0f, 1f)
        val t = (rect.top / hf).coerceIn(0f, 1f)
        val r = (rect.right / wf).coerceIn(0f, 1f)
        val b = (rect.bottom / hf).coerceIn(0f, 1f)
        val cx = ((l + r) * 0.5f).coerceIn(0.005f, 0.995f)
        val cy = ((t + b) * 0.5f).coerceIn(0.005f, 0.995f)
        val txt = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        val label = txt.ifEmpty { desc }
        val resTail = node.viewIdResourceName?.substringAfterLast('/')?.trim().orEmpty()
        val effEnabled = isEffectivelyEnabled(node)
        val clickable = node.isClickable || findClickableAncestor(node) != null
        return UiNodeHit(
            label = label,
            viewIdTail = resTail,
            className = node.className?.toString().orEmpty(),
            left = l,
            top = t,
            right = r,
            bottom = b,
            rx = cx,
            ry = cy,
            isEnabled = node.isEnabled,
            isClickable = clickable,
            effectivelyEnabled = effEnabled,
            nodeRef = node
        )
    }

    /**
     * Multi-window Accessibility node finder used by AppLifecycleEngine (Force-Stop, Recents Clear-All).
     * Strictly filters out [excludeKeywords] so dangerous App Info actions (Uninstall / Clear Data)
     * can NEVER match.
     */
    fun findNodeByMatchers(
        textKeywords: List<String>,
        resourceIdHints: List<String> = emptyList(),
        excludeKeywords: List<String> = emptyList()
    ): UiNodeHit? {
        val roots = allInteractiveRoots()
        if (roots.isEmpty()) return null
        val (w, h) = getScreenMetrics()
        val kwLow = textKeywords.map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        val idLow = resourceIdHints.map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        val exLow = excludeKeywords.map { it.trim().lowercase() }.filter { it.isNotEmpty() }

        var bestHit: UiNodeHit? = null
        var bestScore = -1

        fun walk(node: AccessibilityNodeInfo) {
            if (node.isVisibleToUser) {
                val txt = node.text?.toString()?.trim().orEmpty()
                val desc = node.contentDescription?.toString()?.trim().orEmpty()
                val label = txt.ifEmpty { desc }
                val low = label.lowercase()
                val resTail = node.viewIdResourceName?.substringAfterLast('/')?.trim().orEmpty().lowercase()

                // Hard exclusion check on self label & immediate children labels if container
                val excluded = exLow.any { ex -> low.contains(ex) }
                if (!excluded) {
                    var score = -1
                    if (low.isNotEmpty() && kwLow.any { low == it }) {
                        score = 100
                    } else if (low.isNotEmpty() && kwLow.any { low.contains(it) }) {
                        score = 85
                    } else if (resTail.isNotEmpty() && idLow.any { resTail == it || resTail.contains(it) }) {
                        // Also check direct child text doesn't match excluded labels (e.g. right_button = Uninstall!)
                        val childExcluded = (0 until node.childCount).any { idx ->
                            val c = node.getChild(idx)
                            val ct = (c?.text?.toString().orEmpty() + " " + c?.contentDescription?.toString().orEmpty()).lowercase()
                            exLow.any { ct.contains(it) }
                        }
                        if (!childExcluded) score = 70
                    }
                    if (score > 0) {
                        val hit = nodeToHit(node, w, h)
                        if (hit != null) {
                            // Prefer clickable & enabled nodes on tie
                            val finalScore = score + (if (hit.isClickable) 5 else 0) + (if (hit.effectivelyEnabled) 3 else 0)
                            if (finalScore > bestScore) {
                                bestScore = finalScore
                                bestHit = hit
                            }
                        }
                    }
                }
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                walk(child)
            }
        }

        for ((_, root) in roots) {
            // Skip our own overlay window!
            if (root.packageName?.toString() == packageName) continue
            walk(root)
        }
        return bestHit
    }

    /**
     * Finds the positive confirmation button inside a system AlertDialog / bottom sheet
     * (e.g. HyperOS / AOSP Force-Stop confirm popup), prioritizing android:id/button1 and
     * topmost dialog windows so we NEVER accidentally re-click the underlying App Info bar.
     */
    fun findDialogConfirmButton(
        positiveLabels: List<String>,
        excludeLabels: List<String> = emptyList()
    ): UiNodeHit? {
        val roots = allInteractiveRoots().filter { it.second.packageName?.toString() != packageName }
        if (roots.isEmpty()) return null
        val (w, h) = getScreenMetrics()
        val posLow = positiveLabels.map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        val exLow = excludeLabels.map { it.trim().lowercase() }.filter { it.isNotEmpty() }

        val topLayer = roots.maxOfOrNull { it.first } ?: 0
        val hasMultiWindows = roots.map { it.first }.distinct().size >= 2

        var bestHit: UiNodeHit? = null
        var bestScore = -1

        fun scanRoot(root: AccessibilityNodeInfo, isTopLayer: Boolean) {
            fun walk(node: AccessibilityNodeInfo) {
                if (node.isVisibleToUser) {
                    val txt = node.text?.toString()?.trim().orEmpty()
                    val desc = node.contentDescription?.toString()?.trim().orEmpty()
                    val label = txt.ifEmpty { desc }
                    val low = label.lowercase()
                    val resTail = node.viewIdResourceName?.substringAfterLast('/')?.trim().orEmpty().lowercase()
                    val cls = node.className?.toString().orEmpty().lowercase()

                    val excluded = exLow.any { low.contains(it) }
                    if (!excluded && low.isNotEmpty()) {
                        val isPositiveId = resTail == "button1" || resTail.contains("positive") || resTail == "confirm" || resTail == "btn_ok"
                        val isExplicitConfirmWord = low == "确定" || low == "ok" || low == "确认"
                        val matchesPositiveLabel = posLow.any { low == it || low.contains(it) }
                        val looksLikeButton = cls.contains("button") || node.isClickable || findClickableAncestor(node, 2) != null

                        // Avoid re-tapping the underlying App Info bottom bar ("结束运行") when no dialog popped yet:
                        // If there's only 1 window, require either positive dialog button ID (button1) or explicit "确定/OK"!
                        val allowed = when {
                            isPositiveId && matchesPositiveLabel -> true
                            isExplicitConfirmWord && looksLikeButton -> true
                            hasMultiWindows && isTopLayer && matchesPositiveLabel && looksLikeButton -> true
                            else -> false
                        }

                        if (allowed) {
                            val hit = nodeToHit(node, w, h)
                            if (hit != null && hit.effectivelyEnabled) {
                                var score = 60
                                if (isPositiveId) score += 40
                                if (isExplicitConfirmWord) score += 25
                                if (isTopLayer) score += 20
                                if (cls.contains("button")) score += 10
                                if (score > bestScore) {
                                    bestScore = score
                                    bestHit = hit
                                }
                            }
                        }
                    }
                }
                for (i in 0 until node.childCount) {
                    val child = node.getChild(i) ?: continue
                    walk(child)
                }
            }
            walk(root)
        }

        for ((layer, root) in roots) {
            scanRoot(root, layer == topLayer)
        }
        return bestHit
    }

    /**
     * Hybrid Accessibility click: tries direct `ACTION_CLICK` on the node or its nearest clickable
     * ancestor first (zero coordinate drift!), then falls back to normalized touch gesture.
     */
    suspend fun clickNodeOrCenter(hit: UiNodeHit): Boolean {
        val ref = hit.nodeRef
        if (ref != null) {
            val clickable = findClickableAncestor(ref, 4)
            if (clickable != null && clickable.isEnabled) {
                val (w, h) = getScreenMetrics()
                annotationOverlay.showTapPulse(hit.rx * w, hit.ry * h, isLongPress = false)
                val ok = runCatching { clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)
                if (ok) {
                    Log.i(TAG, "clickNodeOrCenter ACTION_CLICK OK label='${hit.label}' id='${hit.viewIdTail}'")
                    return true
                }
            }
        }
        return tapNormalized(hit.rx, hit.ry)
    }

    /**
     * Finds a clickable native Accessibility node containing (rx, ry) for hybrid ACTION_CLICK
     * in standard Android apps (skipped on full-screen SurfaceView/game canvases).
     */
    fun findClickableNodeAt(rx: Float, ry: Float, expectedText: String? = null): UiNodeHit? {
        val roots = allInteractiveRoots().filter { it.second.packageName?.toString() != packageName }
        if (roots.isEmpty()) return null
        val (w, h) = getScreenMetrics()
        val px = (rx * w).toInt()
        val py = (ry * h).toInt()
        val rect = Rect()
        val expectedLow = expectedText?.trim()?.lowercase().orEmpty()

        var best: UiNodeHit? = null
        var bestArea = Float.MAX_VALUE
        var bestMatchedText = false

        fun walk(node: AccessibilityNodeInfo) {
            if (!node.isVisibleToUser) return
            node.getBoundsInScreen(rect)
            if (!rect.isEmpty && rect.contains(px, py)) {
                val wf = w.toFloat().coerceAtLeast(1f)
                val hf = h.toFloat().coerceAtLeast(1f)
                val wRatio = rect.width() / wf
                val hRatio = rect.height() / hf
                // Exclude full-screen container / game SurfaceView canvases
                if (wRatio < 0.90f || hRatio < 0.35f) {
                    val clickable = findClickableAncestor(node, 3)
                    if (clickable != null && clickable.isEnabled) {
                        val txt = node.text?.toString()?.trim().orEmpty().ifEmpty { node.contentDescription?.toString()?.trim().orEmpty() }
                        val textMatch = expectedLow.isNotEmpty() && txt.lowercase().let { it == expectedLow || it.contains(expectedLow) || expectedLow.contains(it) }
                        val area = wRatio * hRatio
                        val hit = nodeToHit(node, w, h)
                        if (hit != null && hit.effectivelyEnabled) {
                            if ((textMatch && !bestMatchedText) || (textMatch == bestMatchedText && area < bestArea)) {
                                best = hit
                                bestArea = area
                                bestMatchedText = textMatch
                            }
                        }
                    }
                }
                for (i in 0 until node.childCount) {
                    val child = node.getChild(i) ?: continue
                    walk(child)
                }
            }
        }
        roots.firstOrNull()?.second?.let { walk(it) }
        return best
    }

    /**
     * Collects task cards currently visible in system Recents (HyperOS 2-column grid or AOSP carousel).
     */
    fun collectRecentTaskCards(): List<RecentTaskCard> {
        val roots = allInteractiveRoots().filter { it.second.packageName?.toString() != packageName }
        if (roots.isEmpty()) return emptyList()
        val (w, h) = getScreenMetrics()
        val wf = w.toFloat().coerceAtLeast(1f)
        val hf = h.toFloat().coerceAtLeast(1f)
        val rect = Rect()
        val out = mutableListOf<RecentTaskCard>()
        val ignoreWords = setOf("清理", "全部清除", "清除全部", "全部关闭", "小窗应用", "分屏", "清除后台", "clear all", "close all")

        fun extractChildLabel(node: AccessibilityNodeInfo, depth: Int = 0): String {
            if (depth > 3) return ""
            val t = node.text?.toString()?.trim().orEmpty().ifEmpty { node.contentDescription?.toString()?.trim().orEmpty() }
            if (t.isNotEmpty() && t.length <= 28 && !t.contains("内存") && !t.contains("GB")) return t
            for (i in 0 until node.childCount) {
                val c = node.getChild(i) ?: continue
                val sub = extractChildLabel(c, depth + 1)
                if (sub.isNotEmpty()) return sub
            }
            return ""
        }

        fun walk(node: AccessibilityNodeInfo) {
            if (!node.isVisibleToUser) return
            node.getBoundsInScreen(rect)
            val wRatio = rect.width() / wf
            val hRatio = rect.height() / hf
            val cx = ((rect.left + rect.right) * 0.5f / wf).coerceIn(0.01f, 0.99f)
            val cy = ((rect.top + rect.bottom) * 0.5f / hf).coerceIn(0.01f, 0.99f)
            val resTail = node.viewIdResourceName?.substringAfterLast('/')?.trim().orEmpty().lowercase()

            val looksLikeCard = wRatio in 0.24f..0.90f && hRatio in 0.16f..0.78f && cy in 0.12f..0.82f &&
                !resTail.contains("clear") && !resTail.contains("dock") && !resTail.contains("nav")

            if (looksLikeCard) {
                val rawDesc = node.contentDescription?.toString()?.trim().orEmpty()
                val rawText = node.text?.toString()?.trim().orEmpty()
                val candidateLabel = (rawDesc.ifEmpty { rawText }.ifEmpty { extractChildLabel(node) })
                    .substringBefore(",").substringBefore("，").trim()
                val low = candidateLabel.lowercase()
                if (candidateLabel.isNotEmpty() &&
                    ignoreWords.none { low == it || low.contains(it) } &&
                    !low.contains("可用") && !low.contains("gb")
                ) {
                    val dup = out.any { it.label.equals(candidateLabel, ignoreCase = true) }
                    if (!dup) {
                        val l = (rect.left / wf).coerceIn(0f, 1f)
                        val t = (rect.top / hf).coerceIn(0f, 1f)
                        val r = (rect.right / wf).coerceIn(0f, 1f)
                        val b = (rect.bottom / hf).coerceIn(0f, 1f)
                        out.add(RecentTaskCard(candidateLabel.take(28), cx, cy, wRatio, hRatio, l, t, r, b, zIndex = out.size))
                    }
                }
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                walk(child)
            }
        }

        for ((_, root) in roots) walk(root)
        return out
    }

    /**
     * Lightweight structured screen state summary injected into tool outputs so models understand
     * foreground app, keyboard/input focus, and active system dialogs without guessing.
     */
    fun inspectScreenContext(): JSONObject {
        val roots = allInteractiveRoots().filter { it.second.packageName?.toString() != packageName }
        val fg = getForegroundPackageName()
        var hasFocus = false
        var editableCount = 0
        val dialogButtons = mutableListOf<String>()

        fun walk(node: AccessibilityNodeInfo) {
            if (!node.isVisibleToUser) return
            if (node.isEditable) {
                editableCount++
                if (node.isFocused) hasFocus = true
            }
            val cls = node.className?.toString().orEmpty().lowercase()
            if (cls.contains("button") && dialogButtons.size < 6) {
                val t = node.text?.toString()?.trim().orEmpty().ifEmpty { node.contentDescription?.toString()?.trim().orEmpty() }
                if (t.isNotEmpty() && t.length <= 16 && t !in dialogButtons) {
                    dialogButtons.add(t)
                }
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                walk(child)
            }
        }
        roots.firstOrNull()?.second?.let { walk(it) }

        return JSONObject().apply {
            put("foreground_package", fg)
            put("has_input_focus", hasFocus)
            put("editable_count", editableCount)
            if (dialogButtons.isNotEmpty()) {
                put("visible_buttons", JSONArray(dialogButtons))
            }
        }
    }

    suspend fun tapNormalized(rx: Float, ry: Float): Boolean {
        val (w, h) = getScreenMetrics()
        val x = (rx.coerceIn(0.005f, 0.995f) * w)
        val y = (ry.coerceIn(0.005f, 0.995f) * h)
        Log.i(TAG, "tapNormalized rx=$rx ry=$ry -> px=($x, $y) on ${w}x${h}")
        annotationOverlay.showTapPulse(x, y, isLongPress = false)
        return dispatchTap(x, y, 75L)
    }

    suspend fun longPressNormalized(rx: Float, ry: Float, durationMs: Long = 700L): Boolean {
        val (w, h) = getScreenMetrics()
        val x = (rx.coerceIn(0.005f, 0.995f) * w)
        val y = (ry.coerceIn(0.005f, 0.995f) * h)
        val dur = durationMs.coerceIn(400L, 2500L)
        Log.i(TAG, "longPressNormalized rx=$rx ry=$ry dur=${dur}ms -> px=($x, $y) on ${w}x${h}")
        annotationOverlay.showTapPulse(x, y, isLongPress = true)
        return dispatchTap(x, y, dur)
    }

    suspend fun dragNormalized(
        fromRx: Float,
        fromRy: Float,
        toRx: Float,
        toRy: Float,
        durationMs: Long = 420L
    ): Boolean = suspendCancellableCoroutine { cont ->
        val (w, h) = getScreenMetrics()
        val x1 = fromRx.coerceIn(0.01f, 0.99f) * w
        val y1 = fromRy.coerceIn(0.01f, 0.99f) * h
        val x2 = toRx.coerceIn(0.01f, 0.99f) * w
        val y2 = toRy.coerceIn(0.01f, 0.99f) * h
        val dur = durationMs.coerceIn(180L, 1800L)
        Log.i(TAG, "dragNormalized ($fromRx,$fromRy)->($toRx,$toRy) dur=${dur}ms on ${w}x${h}")
        annotationOverlay.showDragTrail(x1, y1, x2, y2, dur)
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, dur)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val ok = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                if (cont.isActive) cont.resume(true)
            }
            override fun onCancelled(gestureDescription: GestureDescription?) {
                if (cont.isActive) cont.resume(false)
            }
        }, null)
        if (!ok && cont.isActive) cont.resume(false)
    }

    suspend fun dispatchTap(x: Float, y: Float, durationMs: Long = 75L): Boolean = suspendCancellableCoroutine { cont ->
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val ok = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                if (cont.isActive) cont.resume(true)
            }
            override fun onCancelled(gestureDescription: GestureDescription?) {
                if (cont.isActive) cont.resume(false)
            }
        }, null)
        if (!ok && cont.isActive) cont.resume(false)
    }

    suspend fun swipeDirection(direction: String, distanceRatio: Float = 0.48f): Boolean =
        suspendCancellableCoroutine { cont ->
            val (w, h) = getScreenMetrics()
            val d = distanceRatio.coerceIn(0.12f, 0.85f)
            val cx = w / 2f
            val cy = h / 2f
            val dx = w * d / 2f
            val dy = h * d / 2f
            val (x1, y1, x2, y2) = when (direction.lowercase()) {
                "down" -> listOf(cx, cy - dy, cx, cy + dy)
                "left" -> listOf(cx + dx, cy, cx - dx, cy)
                "right" -> listOf(cx - dx, cy, cx + dx, cy)
                else -> listOf(cx, cy + dy, cx, cy - dy)
            }
            annotationOverlay.showDragTrail(x1, y1, x2, y2, 280L)
            val path = Path().apply {
                moveTo(x1, y1)
                lineTo(x2, y2)
            }
            val stroke = GestureDescription.StrokeDescription(path, 0, 280)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            val ok = dispatchGesture(gesture, object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    if (cont.isActive) cont.resume(true)
                }
                override fun onCancelled(gestureDescription: GestureDescription?) {
                    if (cont.isActive) cont.resume(false)
                }
            }, null)
            if (!ok && cont.isActive) cont.resume(false)
        }

    fun performSystemKey(key: String): Boolean = when (key.lowercase()) {
        "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
        "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
        "recents" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
        "notifications" -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
        "quick_settings" -> performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
        "power" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
        } else false
        else -> false
    }

    fun inputTextIntoFocusedField(
        text: String,
        clearFirst: Boolean = false,
        submit: Boolean = false
    ): InputTextResult {
        val roots = allInteractiveRoots(includeIme = true).filter { it.second.packageName?.toString() != packageName }
        val target = roots.firstNotNullOfOrNull { (_, r) -> r.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }
            ?: roots.firstNotNullOfOrNull { (_, r) -> findFirstEditable(r) }
            ?: return InputTextResult(ok = false, submitted = false, method = "no_editable")

        if (clearFirst) {
            val clearArgs = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "")
            }
            runCatching { target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, clearArgs) }
        }

        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        var method = "set_text"
        var written = runCatching { target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) }.getOrDefault(false)
        if (!written) {
            // Fallback for custom WebView/chat inputs: paste via PasteGuard so user's clipboard is preserved!
            method = "paste_guard"
            written = PasteGuard.runWithTemporaryClipboard(this, text) {
                target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                target.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            }
        }

        var submitted = false
        if (written && submit) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                submitted = runCatching {
                    target.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                }.getOrDefault(false)
            }
            if (!submitted) {
                // Fallback: look for visible Search/Send/Go button in IME or app bar
                val submitBtn = findNodeByMatchers(
                    textKeywords = listOf("搜索", "发送", "前往", "完成", "search", "send", "go"),
                    resourceIdHints = listOf("search_go_btn", "action_search", "send_btn", "btn_send", "search_button")
                )
                if (submitBtn != null && submitBtn.effectivelyEnabled) {
                    val clickable = submitBtn.nodeRef?.let { findClickableAncestor(it, 3) }
                    submitted = clickable?.performAction(AccessibilityNodeInfo.ACTION_CLICK) ?: false
                }
            }
        }

        return InputTextResult(ok = written, submitted = submitted, method = method)
    }

    fun hasEditableField(): Boolean {
        val roots = allInteractiveRoots(includeIme = true).filter { it.second.packageName?.toString() != packageName }
        return roots.any { (_, r) ->
            r.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) != null || findFirstEditable(r) != null
        }
    }

    private fun findFirstEditable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isEditable && node.isVisibleToUser) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findFirstEditable(child)
            if (found != null) return found
        }
        return null
    }

    /**
     * Collects ALL visible interactive Accessibility nodes from the topmost interactive windows
     * (never prematurely aborting before reaching bottom keypads/tabs!), climbing to clickable
     * parents so coordinates hit the exact clickable container center, and normalizing against
     * [refW] x [refH] (matching the screenshot bitmap frame 1:1).
     */
    fun collectAccessibilityCandidates(
        maxItems: Int = 60,
        refW: Int = 0,
        refH: Int = 0
    ): List<ScreenMark> {
        val roots = allInteractiveRoots().filter { it.second.packageName?.toString() != packageName }
        if (roots.isEmpty()) return emptyList()
        val (fallbackW, fallbackH) = getScreenMetrics()
        val w = if (refW > 100) refW else fallbackW
        val h = if (refH > 100) refH else fallbackH
        val wf = w.toFloat().coerceAtLeast(1f)
        val hf = h.toFloat().coerceAtLeast(1f)
        val isLand = w > h
        val (gridCols, gridRows) = gridDimensions(isLand)
        val rect = Rect()
        val parentRect = Rect()
        val raw = mutableListOf<ScreenMark>()

        fun hasClickAction(node: AccessibilityNodeInfo): Boolean {
            if (node.isClickable || node.isCheckable || node.isEditable) return true
            return node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }
        }

        fun inferResourceHint(node: AccessibilityNodeInfo): String {
            val res = node.viewIdResourceName ?: return ""
            val tail = res.substringAfterLast('/').trim()
            if (tail.isEmpty() || tail.length > 28) return ""
            return tail
        }

        fun extractCompactLabel(node: AccessibilityNodeInfo, depth: Int = 0): String {
            val txt = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val self = txt.ifEmpty { desc }
            if (self.isNotEmpty() || depth >= 2) return self
            for (i in 0 until node.childCount.coerceAtMost(4)) {
                val c = node.getChild(i) ?: continue
                val sub = extractCompactLabel(c, depth + 1)
                if (sub.isNotEmpty()) return sub
            }
            return ""
        }

        fun walk(node: AccessibilityNodeInfo) {
            if (raw.size >= 240) return
            if (node.isVisibleToUser) {
                val txt = node.text?.toString()?.trim().orEmpty()
                val desc = node.contentDescription?.toString()?.trim().orEmpty()
                val directClickable = hasClickAction(node)
                val clickableParent = if (!directClickable && (txt.isNotEmpty() || desc.isNotEmpty())) {
                    findClickableAncestor(node, 2)
                } else null
                val effectiveClickable = directClickable || clickableParent != null
                val label = txt.ifEmpty { desc }.ifEmpty {
                    if (directClickable) extractCompactLabel(node) else ""
                }
                if (label.isNotEmpty() || directClickable) {
                    node.getBoundsInScreen(rect)
                    // If a label lives inside a reasonably compact clickable parent (e.g. button/tab/row),
                    // anchor to the clickable parent's bounds for zero-drift center clicking!
                    if (clickableParent != null) {
                        clickableParent.getBoundsInScreen(parentRect)
                        val pw = parentRect.width()
                        val ph = parentRect.height()
                        if (pw in 18..(wf * 0.94f).toInt() && ph in 18..(hf * 0.24f).toInt()) {
                            rect.set(parentRect)
                        }
                    }
                    val bw = rect.width()
                    val bh = rect.height()
                    val insideScreen = rect.right > 4 && rect.left < w - 4 && rect.bottom > 4 && rect.top < h - 4
                    val validSize = bw >= 16 && bh >= 16 && !(bw > wf * 0.88f && bh > hf * 0.50f)
                    if (insideScreen && validSize) {
                        val l = (rect.left / wf).coerceIn(0f, 1f)
                        val t = (rect.top / hf).coerceIn(0f, 1f)
                        val r = (rect.right / wf).coerceIn(0f, 1f)
                        val b = (rect.bottom / hf).coerceIn(0f, 1f)
                        val cx = ((l + r) * 0.5f).coerceIn(0.005f, 0.995f)
                        val cy = ((t + b) * 0.5f).coerceIn(0.005f, 0.995f)
                        val finalLabel = label.ifEmpty {
                            val hint = inferResourceHint(node)
                            if (hint.isNotEmpty()) "图标($hint)" else "图标按钮"
                        }
                        raw.add(
                            ScreenMark(
                                id = 0,
                                kind = "ui",
                                label = finalLabel.take(32),
                                left = l,
                                top = t,
                                right = r,
                                bottom = b,
                                rx = cx,
                                ry = cy,
                                gridCell = cellForPoint(cx, cy, gridCols, gridRows),
                                clickable = effectiveClickable
                            )
                        )
                    }
                }
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                walk(child)
            }
        }
        // Scan topmost interactive window first (captures dialogs / sheets cleanly without background leak!)
        val topLayer = roots.maxOf { it.first }
        for ((layer, root) in roots) {
            if (layer == topLayer || raw.size < 4) {
                walk(root)
            }
        }

        // Prioritize clickable & labeled controls before deduplicating and capping!
        val prioritized = raw.sortedWith(
            compareByDescending<ScreenMark> { it.clickable }
                .thenBy { it.label.startsWith("图标") }
                .thenBy { (it.right - it.left) * (it.bottom - it.top) }
        )

        val deduped = mutableListOf<ScreenMark>()
        for (m in prioritized) {
            val existingIdx = deduped.indexOfFirst {
                hypot((it.rx - m.rx).toDouble(), (it.ry - m.ry).toDouble()) < 0.024
            }
            if (existingIdx < 0) {
                deduped.add(m)
            } else {
                val old = deduped[existingIdx]
                val oldGeneric = old.label.startsWith("图标")
                val newGeneric = m.label.startsWith("图标")
                if ((!old.clickable && m.clickable) || (old.clickable == m.clickable && oldGeneric && !newGeneric)) {
                    deduped[existingIdx] = m
                }
            }
            if (deduped.size >= maxItems) break
        }
        return deduped
    }

    /**
     * Fast Accessibility text & toggle-state fingerprint of the topmost window.
     * Lets evaluateScreenChange detect subtle updates (Calculator "7"->"78", switch OFF->ON)
     * with zero false-negative miss alerts!
     */
    fun computeAccessibilityTextDigest(): String {
        val root = allInteractiveRoots()
            .firstOrNull { it.second.packageName?.toString() != packageName }
            ?.second ?: return ""
        val sb = StringBuilder(256)
        var count = 0
        fun walk(node: AccessibilityNodeInfo) {
            if (count >= 90) return
            if (node.isVisibleToUser) {
                val t = node.text?.toString()?.trim().orEmpty()
                val d = node.contentDescription?.toString()?.trim().orEmpty()
                if (t.isNotEmpty() || d.isNotEmpty() || node.isCheckable) {
                    count++
                    sb.append(t.ifEmpty { d }.take(28))
                    if (node.isCheckable) sb.append(if (node.isChecked) ":1" else ":0")
                    if (node.isSelected) sb.append(":S")
                    if (!node.isEnabled) sb.append(":D")
                    sb.append('|')
                }
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                walk(child)
            }
        }
        walk(root)
        return sb.toString()
    }

    fun dumpVisibleUiElements(maxItems: Int = 40): JSONArray {
        val arr = JSONArray()
        for (m in collectAccessibilityCandidates(maxItems)) {
            arr.put(JSONObject().apply {
                put("label", m.label)
                put("clickable", m.clickable)
                put("rx", (m.rx * 1000).toInt() / 1000.0)
                put("ry", (m.ry * 1000).toInt() / 1000.0)
                put("grid_cell", m.gridCell)
            })
        }
        return arr
    }

    /**
     * Rate-limit safe Android 11+ screenshot capture.
     * Android enforces ~1000ms minimum interval between takeScreenshot() calls (error code 3).
     */
    private suspend fun takeRawNativeBitmap(): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val hadVisiblePill = hudController.isShowing
        val hadAnnotations = annotationOverlay.hasAnnotations()
        if (hadVisiblePill || hadAnnotations) {
            if (hadVisiblePill) hudController.setTemporarilyHidden(true)
            if (hadAnnotations) annotationOverlay.setTemporarilyHidden(true)
            delay(85)
        }
        try {
            repeat(2) { attempt ->
                val elapsed = SystemClock.elapsedRealtime() - lastScreenshotElapsedMs
                if (lastScreenshotElapsedMs > 0L && elapsed < 1080L) {
                    delay(1080L - elapsed)
                }
                val (bmp, errCode) = suspendCancellableCoroutine<Pair<Bitmap?, Int>> { cont ->
                    takeScreenshot(
                        Display.DEFAULT_DISPLAY,
                        mainExecutor,
                        object : TakeScreenshotCallback {
                            override fun onSuccess(screenshot: ScreenshotResult) {
                                lastScreenshotElapsedMs = SystemClock.elapsedRealtime()
                                val decoded = runCatching {
                                    val hw = Bitmap.wrapHardwareBuffer(screenshot.hardwareBuffer, screenshot.colorSpace)
                                    screenshot.hardwareBuffer.close()
                                    hw?.copy(Bitmap.Config.ARGB_8888, false)?.also { hw.recycle() }
                                }.getOrNull()
                                if (cont.isActive) cont.resume(decoded to 0)
                            }

                            override fun onFailure(errorCode: Int) {
                                Log.w(TAG, "takeScreenshot failed code=$errorCode attempt=$attempt")
                                if (cont.isActive) cont.resume(null to errorCode)
                            }
                        }
                    )
                }
                if (bmp != null) return bmp
                if (errCode == 3 && attempt == 0) {
                    delay(1100L)
                } else {
                    return null
                }
            }
            return null
        } finally {
            if (hadVisiblePill) hudController.setTemporarilyHidden(false)
            if (hadAnnotations) annotationOverlay.setTemporarilyHidden(false)
        }
    }

    suspend fun captureCleanBitmap(): Bitmap? = takeRawNativeBitmap()

    /**
     * Captures a fresh full-screen screenshot, runs element-split Chinese OCR + Set-of-Mark (#1..#N),
     * optionally renders non-occluding grid + SoM tags + red tap crosshair, and can simultaneously
     * render a 3x Native-Resolution Sniper Zoom crop around (autoZoomRx, autoZoomRy) from the exact
     * same native bitmap with ZERO extra screenshot latency!
     */
    suspend fun captureScreenshot(
        drawOverlay: Boolean = true,
        lastTapRx: Float? = null,
        lastTapRy: Float? = null,
        runOcr: Boolean = true,
        includeMarks: Boolean = true,
        autoZoomCenter: Pair<Float, Float>? = null
    ): CapturedScreen? {
        val nativeBmp = takeRawNativeBitmap() ?: return null
        val origW = nativeBmp.width
        val origH = nativeBmp.height
        val isLand = origW > origH
        val orient = if (isLand) "landscape" else "portrait"
        val (gridCols, gridRows) = gridDimensions(isLand)

        // Use 1280px long side for sharper ML Kit Chinese OCR on small game fonts
        val ocrLongSide = 1280f
        val ocrScale = minOf(1f, ocrLongSide / maxOf(origW, origH).toFloat())
        val workBmp = if (ocrScale < 1f) {
            Bitmap.createScaledBitmap(
                nativeBmp,
                (origW * ocrScale).toInt().coerceAtLeast(1),
                (origH * ocrScale).toInt().coerceAtLeast(1),
                true
            )
        } else {
            nativeBmp.copy(Bitmap.Config.ARGB_8888, false)
        }

        val thumbHash = buildThumbHash(workBmp)
        val ocrTokens = if (runOcr) runChineseOcrTokens(workBmp) else emptyList()
        val ocrElements = JSONArray().apply {
            for (t in ocrTokens) {
                put(JSONObject().apply {
                    put("text", t.text)
                    put("rx", (t.rx * 1000).toInt() / 1000.0)
                    put("ry", (t.ry * 1000).toInt() / 1000.0)
                    put("grid_cell", cellForPoint(t.rx, t.ry, gridCols, gridRows))
                })
            }
        }

        val a11yDigest = computeAccessibilityTextDigest()
        val marks = if (includeMarks) {
            buildUnifiedMarks(workBmp, ocrTokens, gridCols, gridRows, origW, origH)
        } else {
            emptyList()
        }
        val marksJson = JSONArray().apply {
            for (m in marks) put(m.toJson())
        }

        // Optional 3x Native-Resolution Sniper Zoom crop (directly from unscaled nativeBmp!)
        var zoomDataUrl: String? = null
        var zoomRegion: ZoomRegion? = null
        if (autoZoomCenter != null) {
            val region = computeZoomRegion(autoZoomCenter.first, autoZoomCenter.second, isLand)
            val zoomBytes = renderZoomJpeg(nativeBmp, region, lastTapRx, lastTapRy)
            if (zoomBytes != null) {
                zoomRegion = region
                zoomDataUrl = "data:image/jpeg;base64,${Base64.encodeToString(zoomBytes, Base64.NO_WRAP)}"
                runCatching { java.io.File(cacheDir, "last_ai_zoom.jpg").writeBytes(zoomBytes) }
            }
        }
        nativeBmp.recycle()

        // Scale down to 1088px long side for crisp, compact VLM JPEG upload
        val sendLongSide = 1088f
        val sendScale = minOf(1f, sendLongSide / maxOf(workBmp.width, workBmp.height).toFloat())
        val editable = if (sendScale < 1f) {
            Bitmap.createScaledBitmap(
                workBmp,
                (workBmp.width * sendScale).toInt().coerceAtLeast(1),
                (workBmp.height * sendScale).toInt().coerceAtLeast(1),
                true
            ).also { workBmp.recycle() }
        } else {
            workBmp.copy(Bitmap.Config.ARGB_8888, true).also { workBmp.recycle() }
        }

        if (drawOverlay) {
            overlayGridAndMarks(editable, gridCols, gridRows, marks, lastTapRx, lastTapRy)
        }
        val baos = ByteArrayOutputStream()
        editable.compress(Bitmap.CompressFormat.JPEG, 80, baos)
        editable.recycle()
        val jpegBytes = baos.toByteArray()
        runCatching { java.io.File(cacheDir, "last_ai_screen.jpg").writeBytes(jpegBytes) }
        val b64 = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
        Log.i(
            TAG,
            "captureScreenshot OK ${origW}x${origH} ($orient ${gridCols}x${gridRows}), jpeg=${jpegBytes.size / 1024}KB ocr=${ocrTokens.size} marks=${marks.size}"
        )
        return CapturedScreen(
            dataUrl = "data:image/jpeg;base64,$b64",
            width = origW,
            height = origH,
            orientation = orient,
            gridCols = gridCols,
            gridRows = gridRows,
            thumbHash = thumbHash,
            ocrTokens = ocrTokens,
            ocrElements = ocrElements,
            marks = marks,
            marksJson = marksJson,
            zoomDataUrl = zoomDataUrl,
            zoomRegion = zoomRegion,
            a11yDigest = a11yDigest
        )
    }

    /**
     * Captures a fresh native-resolution screenshot and crops a crystal-clear ~3x magnified
     * region with a 6x6 sniper grid (Z1..Z36) + local OCR.
     */
    suspend fun captureZoomRegion(
        centerRx: Float,
        centerRy: Float,
        corner: String? = null,
        lastTapRx: Float? = null,
        lastTapRy: Float? = null
    ): ZoomCaptureResult? {
        val nativeBmp = takeRawNativeBitmap() ?: return null
        val origW = nativeBmp.width
        val origH = nativeBmp.height
        val isLand = origW > origH
        val orient = if (isLand) "landscape" else "portrait"
        val region = computeZoomRegion(centerRx, centerRy, isLand, corner)

        val x1 = (region.left * origW).toInt().coerceIn(0, origW - 2)
        val y1 = (region.top * origH).toInt().coerceIn(0, origH - 2)
        val cw = ((region.right - region.left) * origW).toInt().coerceIn(2, origW - x1)
        val ch = ((region.bottom - region.top) * origH).toInt().coerceIn(2, origH - y1)
        val rawCrop = Bitmap.createBitmap(nativeBmp, x1, y1, cw, ch)
        val localOcr = runChineseOcrTokens(rawCrop).map { t ->
            val globalRx = region.left + t.rx * (region.right - region.left)
            val globalRy = region.top + t.ry * (region.bottom - region.top)
            OcrToken(
                text = t.text,
                left = region.left + t.left * (region.right - region.left),
                top = region.top + t.top * (region.bottom - region.top),
                right = region.left + t.right * (region.right - region.left),
                bottom = region.top + t.bottom * (region.bottom - region.top),
                rx = globalRx.coerceIn(0.005f, 0.995f),
                ry = globalRy.coerceIn(0.005f, 0.995f)
            )
        }
        rawCrop.recycle()

        val jpegBytes = renderZoomJpeg(nativeBmp, region, lastTapRx, lastTapRy)
        nativeBmp.recycle()
        if (jpegBytes == null) return null
        runCatching { java.io.File(cacheDir, "last_ai_zoom.jpg").writeBytes(jpegBytes) }

        val ocrJson = JSONArray().apply {
            for (t in localOcr) {
                val c = (((t.rx - region.left) / (region.right - region.left)) * region.cols).toInt().coerceIn(0, region.cols - 1)
                val r = (((t.ry - region.top) / (region.bottom - region.top)) * region.rows).toInt().coerceIn(0, region.rows - 1)
                put(JSONObject().apply {
                    put("text", t.text)
                    put("zoom_cell", "Z${r * region.cols + c + 1}")
                    put("rx", (t.rx * 1000).toInt() / 1000.0)
                    put("ry", (t.ry * 1000).toInt() / 1000.0)
                })
            }
        }
        Log.i(TAG, "captureZoomRegion OK crop=[${"%.2f".format(region.left)},${"%.2f".format(region.top)}..${"%.2f".format(region.right)},${"%.2f".format(region.bottom)}] jpeg=${jpegBytes.size / 1024}KB ocr=${localOcr.size}")
        return ZoomCaptureResult(
            dataUrl = "data:image/jpeg;base64,${Base64.encodeToString(jpegBytes, Base64.NO_WRAP)}",
            region = region,
            width = origW,
            height = origH,
            orientation = orient,
            ocrTokens = localOcr,
            ocrElements = ocrJson
        )
    }

    /**
     * Renders a crisp 3x magnified native-resolution crop with a 6x6 numbered sniper grid (Z1..Z36)
     * and optional red crosshair showing where the previous tap landed.
     */
    private fun renderZoomJpeg(
        nativeBmp: Bitmap,
        region: ZoomRegion,
        lastTapRx: Float? = null,
        lastTapRy: Float? = null
    ): ByteArray? {
        return runCatching {
            val origW = nativeBmp.width
            val origH = nativeBmp.height
            val x1 = (region.left * origW).toInt().coerceIn(0, origW - 2)
            val y1 = (region.top * origH).toInt().coerceIn(0, origH - 2)
            val cw = ((region.right - region.left) * origW).toInt().coerceIn(2, origW - x1)
            val ch = ((region.bottom - region.top) * origH).toInt().coerceIn(2, origH - y1)
            val crop = Bitmap.createBitmap(nativeBmp, x1, y1, cw, ch)

            // Scale up to crisp ~840px long side for VLM reading
            val targetLong = 840f
            val scale = (targetLong / maxOf(cw, ch).toFloat()).coerceIn(0.6f, 2.2f)
            val outW = (cw * scale).toInt().coerceAtLeast(320)
            val outH = (ch * scale).toInt().coerceAtLeast(320)
            val zoomed = Bitmap.createScaledBitmap(crop, outW, outH, true)
            crop.recycle()

            val canvas = Canvas(zoomed)
            val cols = region.cols
            val rows = region.rows
            val cellW = outW.toFloat() / cols
            val cellH = outH.toFloat() / rows

            val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(135, 56, 189, 248)
                strokeWidth = 1.6f
                style = Paint.Style.STROKE
            }
            val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(115, 253, 224, 71)
                style = Paint.Style.FILL
            }
            val textSizePx = (minOf(cellW, cellH) * 0.22f).coerceIn(13f, 20f)
            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(135, 7, 11, 22)
                style = Paint.Style.FILL
            }
            val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(253, 224, 71)
                textSize = textSizePx
                typeface = Typeface.MONOSPACE
                isFakeBoldText = true
                textAlign = Paint.Align.LEFT
            }

            for (c in 1 until cols) {
                canvas.drawLine(c * cellW, 0f, c * cellW, outH.toFloat(), linePaint)
            }
            for (r in 1 until rows) {
                canvas.drawLine(0f, r * cellH, outW.toFloat(), r * cellH, linePaint)
            }

            for (r in 0 until rows) {
                for (c in 0 until cols) {
                    val idx = r * cols + c + 1
                    val tag = "Z$idx"
                    val lx = c * cellW + 3f
                    val ly = r * cellH + 3f
                    val tw = labelPaint.measureText(tag)
                    canvas.drawRoundRect(
                        RectF(lx, ly, lx + tw + 7f, ly + textSizePx + 5f),
                        4f, 4f, bgPaint
                    )
                    canvas.drawText(tag, lx + 3.5f, ly + textSizePx, labelPaint)
                    // Subtle micro-dot at exact center of each Z cell
                    canvas.drawCircle((c + 0.5f) * cellW, (r + 0.5f) * cellH, 2.5f, dotPaint)
                }
            }

            // Draw prominent red crosshair if previous tap fell inside this zoomed region
            if (lastTapRx != null && lastTapRy != null &&
                lastTapRx in region.left..region.right &&
                lastTapRy in region.top..region.bottom
            ) {
                val tx = ((lastTapRx - region.left) / (region.right - region.left)) * outW
                val ty = ((lastTapRy - region.top) / (region.bottom - region.top)) * outH
                val redStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.rgb(244, 63, 94)
                    strokeWidth = 4.5f
                    style = Paint.Style.STROKE
                }
                val whiteHalo = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.argb(200, 255, 255, 255)
                    strokeWidth = 7f
                    style = Paint.Style.STROKE
                }
                canvas.drawCircle(tx, ty, 22f, whiteHalo)
                canvas.drawCircle(tx, ty, 22f, redStroke)
                canvas.drawLine(tx - 32f, ty, tx + 32f, ty, redStroke)
                canvas.drawLine(tx, ty - 32f, tx, ty + 32f, redStroke)
            }

            val baos = ByteArrayOutputStream()
            zoomed.compress(Bitmap.CompressFormat.JPEG, 84, baos)
            zoomed.recycle()
            baos.toByteArray()
        }.getOrNull()
    }

    private fun buildThumbHash(bmp: Bitmap): IntArray {
        val tw = 32
        val th = 16
        val small = Bitmap.createScaledBitmap(bmp, tw, th, false)
        val pixels = IntArray(tw * th)
        small.getPixels(pixels, 0, tw, 0, 0, tw, th)
        small.recycle()
        return pixels
    }

    /**
     * Runs offline ML Kit Chinese OCR and splits wide multi-button lines via line.elements
     * whenever the horizontal gap between adjacent elements exceeds 0.85 * lineHeight.
     * Prevents side-by-side buttons like "确定   炫耀一下" from merging into an off-center box!
     */
    private suspend fun runChineseOcrTokens(bmp: Bitmap): List<OcrToken> = suspendCancellableCoroutine { cont ->
        val w = bmp.width.toFloat().coerceAtLeast(1f)
        val h = bmp.height.toFloat().coerceAtLeast(1f)
        val image = InputImage.fromBitmap(bmp, 0)
        ocrRecognizer.process(image)
            .addOnSuccessListener { visionText ->
                val out = mutableListOf<OcrToken>()
                for (block in visionText.textBlocks) {
                    for (line in block.lines) {
                        if (out.size >= 55) break
                        val elems = line.elements.filter { it.boundingBox != null && it.text.isNotBlank() }
                            .sortedBy { it.boundingBox!!.left }
                        if (elems.size >= 2) {
                            val lineH = (line.boundingBox?.height() ?: 24).coerceAtLeast(12).toFloat()
                            val gapThresh = maxOf(lineH * 0.85f, 14f)
                            var curText = StringBuilder(elems[0].text.trim())
                            var curRect = Rect(elems[0].boundingBox!!)
                            for (i in 1 until elems.size) {
                                val eb = elems[i].boundingBox!!
                                val gap = eb.left - curRect.right
                                if (gap > gapThresh) {
                                    emitOcrSpan(out, curText.toString(), curRect, w, h)
                                    curText = StringBuilder(elems[i].text.trim())
                                    curRect = Rect(eb)
                                } else {
                                    if (gap > lineH * 0.25f) curText.append(' ')
                                    curText.append(elems[i].text.trim())
                                    curRect.union(eb)
                                }
                            }
                            emitOcrSpan(out, curText.toString(), curRect, w, h)
                        } else {
                            val txt = line.text.trim()
                            val box = line.boundingBox
                            if (txt.isNotEmpty() && box != null) {
                                emitOcrSpan(out, txt, box, w, h)
                            }
                        }
                    }
                    if (out.size >= 55) break
                }
                if (cont.isActive) cont.resume(out)
            }
            .addOnFailureListener { err ->
                Log.w(TAG, "OCR failed: ${err.message}")
                if (cont.isActive) cont.resume(emptyList())
            }
    }

    private fun emitOcrSpan(out: MutableList<OcrToken>, rawText: String, box: Rect, w: Float, h: Float) {
        if (out.size >= 55) return
        val txt = rawText.trim().take(32)
        if (txt.isEmpty()) return
        val l = (box.left / w).coerceIn(0f, 1f)
        val t = (box.top / h).coerceIn(0f, 1f)
        val r = (box.right / w).coerceIn(0f, 1f)
        val b = (box.bottom / h).coerceIn(0f, 1f)
        val rx = ((l + r) * 0.5f).coerceIn(0.005f, 0.995f)
        val ry = ((t + b) * 0.5f).coerceIn(0.005f, 0.995f)
        out.add(OcrToken(txt, l, t, r, b, rx, ry))
    }

    /**
     * Merges Native Accessibility interactive nodes + Element-split OCR spans +
     * On-Device Visual Game Icon candidates (red dots & corner X close buttons for 3D games)
     * into a unified, deduplicated Set-of-Mark list (#1..#N).
     */
    private fun buildUnifiedMarks(
        bmp: Bitmap,
        ocrTokens: List<OcrToken>,
        gridCols: Int,
        gridRows: Int,
        refW: Int = 0,
        refH: Int = 0
    ): List<ScreenMark> {
        val raw = mutableListOf<ScreenMark>()
        val a11y = collectAccessibilityCandidates(52, refW, refH)
        raw.addAll(a11y)

        // Add OCR spans that aren't already covered by an identical/nearby A11y mark
        for (t in ocrTokens) {
            // Skip tiny watermark/version strings along very bottom copyright disclaimers when many items exist
            if (t.text.length > 24 && (t.right - t.left) > 0.45f) continue
            val dup = raw.any {
                hypot((it.rx - t.rx).toDouble(), (it.ry - t.ry).toDouble()) < 0.028
            }
            if (!dup) {
                raw.add(
                    ScreenMark(
                        id = 0,
                        kind = "ocr",
                        label = t.text,
                        left = t.left,
                        top = t.top,
                        right = t.right,
                        bottom = t.bottom,
                        rx = t.rx,
                        ry = t.ry,
                        gridCell = cellForPoint(t.rx, t.ry, gridCols, gridRows),
                        clickable = true
                    )
                )
            }
        }

        // For 3D games / SurfaceView apps (where A11y tree has <= 3 nodes), run fast CV icon detector
        if (a11y.size <= 3) {
            val visualIcons = detectVisualGameIcons(bmp, gridCols, gridRows)
            for (v in visualIcons) {
                val dup = raw.any {
                    hypot((it.rx - v.rx).toDouble(), (it.ry - v.ry).toDouble()) < 0.032
                }
                if (!dup) raw.add(v)
            }
        }

        // Sort cleanly top-to-bottom (in row bands), then left-to-right, and assign sequential IDs 1..N (up to 56 for keypads!)
        val sorted = raw
            .sortedWith(compareBy<ScreenMark> { (it.ry * 16).toInt() }.thenBy { it.rx })
            .take(56)
        return sorted.mapIndexed { index, m -> m.copy(id = index + 1) }
    }

    /**
     * Ultra-fast (<20ms) on-device visual detector for non-text icons in 3D games:
     * 1. Vivid red notification dots (auto-offsets click target slightly into the icon under the dot)
     * 2. Upper-right/modal high-contrast bright 'X' close buttons
     */
    private fun detectVisualGameIcons(bmp: Bitmap, gridCols: Int, gridRows: Int): List<ScreenMark> {
        val out = mutableListOf<ScreenMark>()
        val targetW = 480
        val scale = minOf(1f, targetW.toFloat() / maxOf(bmp.width, bmp.height).toFloat())
        val sw = (bmp.width * scale).toInt().coerceAtLeast(120)
        val sh = (bmp.height * scale).toInt().coerceAtLeast(120)
        val small = Bitmap.createScaledBitmap(bmp, sw, sh, false)
        val px = IntArray(sw * sh)
        small.getPixels(px, 0, sw, 0, 0, sw, sh)
        small.recycle()

        // 1. Vivid red notification dots / badges
        val visited = BooleanArray(sw * sh)
        val queue = IntArray(1024)
        val redCandidates = mutableListOf<Triple<Float, Float, Int>>()
        for (y in 4 until sh - 4) {
            val rowOff = y * sw
            for (x in 4 until sw - 4) {
                val idx = rowOff + x
                if (visited[idx]) continue
                val c = px[idx]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                if (r >= 195 && g <= 95 && b <= 95 && (r - g) >= 100 && (r - b) >= 100) {
                    var head = 0
                    var tail = 0
                    queue[tail++] = idx
                    visited[idx] = true
                    var minX = x; var maxX = x; var minY = y; var maxY = y
                    var count = 0
                    while (head < tail && count < 400) {
                        val cur = queue[head++]
                        val cx = cur % sw
                        val cy = cur / sw
                        count++
                        if (cx < minX) minX = cx
                        if (cx > maxX) maxX = cx
                        if (cy < minY) minY = cy
                        if (cy > maxY) maxY = cy
                        val neighbors = intArrayOf(cur - 1, cur + 1, cur - sw, cur + sw)
                        for (n in neighbors) {
                            if (n in 0 until px.size && !visited[n]) {
                                val nc = px[n]
                                val nr = (nc shr 16) and 0xFF
                                val ng = (nc shr 8) and 0xFF
                                val nb = nc and 0xFF
                                if (nr >= 180 && ng <= 102 && nb <= 102 && (nr - ng) >= 90) {
                                    visited[n] = true
                                    if (tail < queue.size) queue[tail++] = n
                                }
                            }
                        }
                    }
                    val bw = maxX - minX + 1
                    val bh = maxY - minY + 1
                    // Compact notification badge dot (incl. small top-bar mail/event badges!)
                    if (count in 5..240 && bw in 2..24 && bh in 2..24 && maxOf(bw, bh) <= minOf(bw, bh) * 2.4f) {
                        val dotRx = (minX + maxX) * 0.5f / sw
                        val dotRy = (minY + maxY) * 0.5f / sh
                        // Ignore top-right Android privacy green/red indicator dot
                        if (dotRx > 0.96f && dotRy < 0.08f) continue
                        redCandidates.add(Triple(dotRx, dotRy, count))
                    }
                }
            }
        }
        // Keep up to 6 distinct red-dot icons, offset slightly down-left from the top-right badge dot
        for ((dotRx, dotRy, _) in redCandidates.sortedByDescending { it.third }) {
            val iconRx = (dotRx - 0.012f).coerceIn(0.02f, 0.98f)
            val iconRy = (dotRy + 0.016f).coerceIn(0.02f, 0.98f)
            if (out.none { hypot((it.rx - iconRx).toDouble(), (it.ry - iconRy).toDouble()) < 0.055 }) {
                out.add(
                    ScreenMark(
                        id = 0,
                        kind = "icon",
                        label = "红点图标",
                        left = (iconRx - 0.022f).coerceIn(0f, 1f),
                        top = (iconRy - 0.032f).coerceIn(0f, 1f),
                        right = (iconRx + 0.022f).coerceIn(0f, 1f),
                        bottom = (iconRy + 0.032f).coerceIn(0f, 1f),
                        rx = iconRx,
                        ry = iconRy,
                        gridCell = cellForPoint(iconRx, iconRy, gridCols, gridRows)
                    )
                )
            }
            if (out.size >= 6) break
        }

        // 2. High-contrast compact bright 'X' close buttons in upper-right modal/corner zone
        val closeVis = BooleanArray(sw * sh)
        val xStart = (sw * 0.68f).toInt()
        val xEnd = (sw * 0.96f).toInt()
        val yStart = (sh * 0.03f).toInt()
        val yEnd = (sh * 0.34f).toInt()
        val closeCandidates = mutableListOf<Triple<Rect, Float, Float>>()
        for (y in yStart until yEnd) {
            val rowOff = y * sw
            for (x in xStart until xEnd) {
                val idx = rowOff + x
                if (closeVis[idx]) continue
                if (luma(px[idx]) >= 210) {
                    var head = 0
                    var tail = 0
                    queue[tail++] = idx
                    closeVis[idx] = true
                    var minX = x; var maxX = x; var minY = y; var maxY = y
                    var count = 0
                    while (head < tail && count < 450) {
                        val cur = queue[head++]
                        val cx = cur % sw
                        val cy = cur / sw
                        count++
                        if (cx < minX) minX = cx
                        if (cx > maxX) maxX = cx
                        if (cy < minY) minY = cy
                        if (cy > maxY) maxY = cy
                        val neighbors = intArrayOf(cur - 1, cur + 1, cur - sw, cur + sw)
                        for (n in neighbors) {
                            if (n in 0 until px.size && !closeVis[n]) {
                                val nx = n % sw
                                val ny = n / sw
                                if (nx in (xStart - 2)..(xEnd + 2) && ny in (yStart - 2)..(yEnd + 2) && luma(px[n]) >= 185) {
                                    closeVis[n] = true
                                    if (tail < queue.size) queue[tail++] = n
                                }
                            }
                        }
                    }
                    val bw = maxX - minX + 1
                    val bh = maxY - minY + 1
                    val fillRatio = count.toFloat() / (bw * bh).coerceAtLeast(1)
                    // An 'X' shape is roughly square (10..34px), hollow-ish (fill 0.22..0.62), bright at center & 4 corners, darker at N/S/E/W midpoints
                    if (bw in 9..34 && bh in 9..34 &&
                        abs(bw - bh) <= maxOf(bw, bh) * 0.35f &&
                        fillRatio in 0.20f..0.62f
                    ) {
                        val midX = (minX + maxX) / 2
                        val midY = (minY + maxY) / 2
                        val centerL = luma(px[midY * sw + midX])
                        val topMidL = luma(px[minY * sw + midX])
                        val botMidL = luma(px[maxY * sw + midX])
                        val leftMidL = luma(px[midY * sw + minX])
                        val rightMidL = luma(px[midY * sw + maxX])
                        val diagL = (
                            luma(px[(minY + 1).coerceAtMost(maxY) * sw + (minX + 1).coerceAtMost(maxX)]) +
                                luma(px[(minY + 1).coerceAtMost(maxY) * sw + (maxX - 1).coerceAtLeast(minX)]) +
                                luma(px[(maxY - 1).coerceAtLeast(minY) * sw + (minX + 1).coerceAtMost(maxX)]) +
                                luma(px[(maxY - 1).coerceAtLeast(minY) * sw + (maxX - 1).coerceAtLeast(minX)])
                            ) / 4f
                        val cardinalEdgeAvg = (topMidL + botMidL + leftMidL + rightMidL) / 4f
                        val score = (centerL + diagL) * 0.5f - cardinalEdgeAvg
                        if (centerL >= 175 && score >= 35f) {
                            closeCandidates.add(Triple(Rect(minX, minY, maxX, maxY), score, fillRatio))
                        }
                    }
                }
            }
        }
        for ((r, _, _) in closeCandidates.sortedByDescending { it.second }.take(2)) {
            val rx = ((r.left + r.right) * 0.5f / sw).coerceIn(0.02f, 0.98f)
            val ry = ((r.top + r.bottom) * 0.5f / sh).coerceIn(0.02f, 0.98f)
            out.add(
                ScreenMark(
                    id = 0,
                    kind = "icon",
                    label = "关闭X图标",
                    left = (r.left.toFloat() / sw).coerceIn(0f, 1f),
                    top = (r.top.toFloat() / sh).coerceIn(0f, 1f),
                    right = (r.right.toFloat() / sw).coerceIn(0f, 1f),
                    bottom = (r.bottom.toFloat() / sh).coerceIn(0f, 1f),
                    rx = rx,
                    ry = ry,
                    gridCell = cellForPoint(rx, ry, gridCols, gridRows)
                )
            )
        }
        return out
    }

    private fun luma(argb: Int): Int {
        val r = (argb shr 16) and 0xFF
        val g = (argb shr 8) and 0xFF
        val b = argb and 0xFF
        return (r * 77 + g * 150 + b * 29) shr 8
    }

    fun findVisibleNodeByText(query: String): Pair<Float, Float>? {
        val root = rootInActiveWindow ?: return null
        val (w, h) = getScreenMetrics()
        val rect = Rect()
        val target = query.trim().lowercase()
        var bestContains: Pair<Float, Float>? = null

        fun walk(node: AccessibilityNodeInfo): Pair<Float, Float>? {
            val label = (node.text?.toString()?.trim().orEmpty())
                .ifEmpty { node.contentDescription?.toString()?.trim().orEmpty() }
            if (label.isNotEmpty() && node.isVisibleToUser) {
                val low = label.lowercase()
                node.getBoundsInScreen(rect)
                if (!rect.isEmpty) {
                    val rx = ((rect.left + rect.right) / 2f / w).coerceIn(0.005f, 0.995f)
                    val ry = ((rect.top + rect.bottom) / 2f / h).coerceIn(0.005f, 0.995f)
                    if (low == target) return rx to ry
                    if (bestContains == null && (low.contains(target) || target.contains(low))) {
                        bestContains = rx to ry
                    }
                }
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                val exact = walk(child)
                if (exact != null) return exact
            }
            return null
        }
        return walk(root) ?: bestContains
    }

    /**
     * Draws:
     * 1. Aspect-matched subtle square grid (16x8 A1..P8 in landscape, 8x16 A1..H16 in portrait)
     *    with non-occluding micro-watermarks (never drawn over button text!)
     * 2. Crisp Set-of-Mark (#1..#N) thin outlines + tiny external ID pills anchored outside box edges
     * 3. High-visibility red target crosshair at the last tapped location
     */
    private fun overlayGridAndMarks(
        bmp: Bitmap,
        cols: Int,
        rows: Int,
        marks: List<ScreenMark>,
        lastTapRx: Float? = null,
        lastTapRy: Float? = null
    ) {
        val canvas = Canvas(bmp)
        val w = bmp.width.toFloat()
        val h = bmp.height.toFloat()
        val cellW = w / cols
        val cellH = h / rows

        // Adaptive SoM 2.0: On native Android apps with >= 6 rich UI marks, suppress the noisy 128-cell
        // yellow grid so the VLM reads high-contrast #1..#N badges with zero visual clutter!
        // Keep the full grid on 3D games / SurfaceViews where UI marks are sparse (< 6).
        val uiMarkCount = marks.count { it.kind == "ui" }
        val drawDenseGrid = uiMarkCount < 6
        if (drawDenseGrid) {
            val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(62, 56, 189, 248)
                strokeWidth = 1.0f
                style = Paint.Style.STROKE
            }
            for (c in 1 until cols) {
                canvas.drawLine(c * cellW, 0f, c * cellW, h, linePaint)
            }
            for (r in 1 until rows) {
                canvas.drawLine(0f, r * cellH, w, r * cellH, linePaint)
            }

            val textSizePx = (minOf(cellW, cellH) * 0.21f).coerceIn(9f, 12.5f)
            val cellShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(145, 5, 8, 16)
                textSize = textSizePx
                typeface = Typeface.MONOSPACE
                isFakeBoldText = true
                style = Paint.Style.STROKE
                strokeWidth = 2.6f
            }
            val cellPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(165, 253, 224, 71)
                textSize = textSizePx
                typeface = Typeface.MONOSPACE
                isFakeBoldText = true
            }

            val markRects = marks.map {
                RectF(it.left * w, it.top * h, it.right * w, it.bottom * h)
            }

            for (r in 0 until rows) {
                for (c in 0 until cols) {
                    val tag = "${'A' + c}${r + 1}"
                    val x = c * cellW + 3f
                    val y = r * cellH + textSizePx + 1f
                    val tagRect = RectF(x - 1f, r * cellH + 1f, x + textSizePx * 1.7f, y + 2f)
                    val collides = markRects.any { RectF.intersects(it, tagRect) }
                    if (!collides) {
                        canvas.drawText(tag, x, y, cellShadowPaint)
                        canvas.drawText(tag, x, y, cellPaint)
                    }
                }
            }
        }

        // Draw crisp Set-of-Mark (#1..#N) boxes and high-contrast external badge pills
        val uiBoxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(195, 16, 185, 129) // emerald
            strokeWidth = 1.6f
            style = Paint.Style.STROKE
        }
        val ocrBoxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(180, 245, 158, 11) // amber
            strokeWidth = 1.4f
            style = Paint.Style.STROKE
        }
        val iconBoxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(220, 244, 63, 94) // rose
            strokeWidth = 2.0f
            style = Paint.Style.STROKE
        }
        val idTextSize = 13f
        val idTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = idTextSize
            typeface = Typeface.MONOSPACE
            isFakeBoldText = true
        }
        val uiPillBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(235, 5, 122, 85) }
        val ocrPillBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(235, 180, 83, 9) }
        val iconPillBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(240, 225, 29, 72) }

        val placedPills = mutableListOf<RectF>()
        for (m in marks) {
            val box = RectF(m.left * w, m.top * h, m.right * w, m.bottom * h)
            val boxPaint = when (m.kind) {
                "ui" -> uiBoxPaint
                "icon" -> iconBoxPaint
                else -> ocrBoxPaint
            }
            val pillBg = when (m.kind) {
                "ui" -> uiPillBg
                "icon" -> iconPillBg
                else -> ocrPillBg
            }
            canvas.drawRoundRect(box, 3f, 3f, boxPaint)

            val idLabel = m.id.toString()
            val pw = idTextPaint.measureText(idLabel) + 7f
            val ph = idTextSize + 4f

            // Anchor pill OUTSIDE top-left of box (or below / to the left if near top edge)
            var px = (box.left - 1f).coerceIn(1f, w - pw - 1f)
            var py = if (box.top - ph - 1f >= 1f) box.top - ph - 1f else (box.bottom + 1f).coerceAtMost(h - ph - 1f)
            var pill = RectF(px, py, px + pw, py + ph)
            if (placedPills.any { RectF.intersects(it, pill) }) {
                px = (box.right - pw).coerceIn(1f, w - pw - 1f)
                pill = RectF(px, py, px + pw, py + ph)
            }
            placedPills.add(pill)
            canvas.drawRoundRect(pill, 3.5f, 3.5f, pillBg)
            canvas.drawText(idLabel, pill.left + 3.5f, pill.bottom - 3f, idTextPaint)
        }

        // High-visibility red target crosshair where the previous tap landed
        if (lastTapRx != null && lastTapRy != null) {
            val tx = lastTapRx.coerceIn(0.005f, 0.995f) * w
            val ty = lastTapRy.coerceIn(0.005f, 0.995f) * h
            val whiteHalo = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(190, 255, 255, 255)
                strokeWidth = 6f
                style = Paint.Style.STROKE
            }
            val redStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(244, 63, 94)
                strokeWidth = 3.5f
                style = Paint.Style.STROKE
            }
            canvas.drawCircle(tx, ty, 18f, whiteHalo)
            canvas.drawCircle(tx, ty, 18f, redStroke)
            canvas.drawLine(tx - 24f, ty, tx + 24f, ty, redStroke)
            canvas.drawLine(tx, ty - 24f, tx, ty + 24f, redStroke)
        }
    }

    // ---- System-level TYPE_ACCESSIBILITY_OVERLAY UI (works over full-screen apps & games) ----

    fun showStatusPill(
        message: String,
        micMuted: Boolean = false,
        statusDotColor: Int = Color.parseColor("#10B981"),
        onToggleMic: (() -> Boolean)? = null,
        onInterrupt: (() -> Unit)? = null,
        onStartLasso: (() -> Unit)? = null,
        onEmergencyStop: () -> Unit
    ) {
        currentStopCallback = onEmergencyStop
        if (onToggleMic != null) currentMicCallback = onToggleMic
        if (onInterrupt != null) currentInterruptCallback = onInterrupt
        if (onStartLasso != null) currentLassoCallback = onStartLasso
        hudController.show(
            message = message,
            micMuted = micMuted,
            statusDotColor = statusDotColor,
            hasAnnotations = annotationOverlay.hasAnnotations(),
            callbacks = object : FloatingHudController.Callbacks {
                override fun onToggleMic(): Boolean = currentMicCallback?.invoke() ?: false
                override fun onInterrupt() {
                    currentInterruptCallback?.invoke()
                    hudController.updateState(message = "已打断 · 继续聆听")
                }
                override fun onStartLasso() {
                    currentLassoCallback?.invoke()
                }
                override fun onClearAnnotations() {
                    clearScreenAnnotations()
                }
                override fun onEmergencyStop() {
                    currentStopCallback?.invoke()
                    clearScreenAnnotations()
                }
            }
        )
    }

    fun updateStatusPillState(message: String? = null, micMuted: Boolean? = null, statusDotColor: Int? = null) {
        hudController.updateState(
            message = message,
            micMuted = micMuted,
            statusDotColor = statusDotColor,
            hasAnnotations = annotationOverlay.hasAnnotations()
        )
    }

    fun updateHudAudioLevels(inputLevel: Float, outputLevel: Float) {
        hudController.updateAudioLevels(inputLevel, outputLevel)
    }

    fun hideStatusPill() {
        hudController.hide()
    }

    fun showScreenAnnotations(annotations: List<ScreenAnnotation>, clearPrevious: Boolean = true, autoFadeSec: Int = 18) {
        annotationOverlay.setAnnotations(annotations, clearPrevious, autoFadeSec) { count ->
            hudController.updateState(hasAnnotations = count > 0)
        }
    }

    fun clearScreenAnnotations() {
        annotationOverlay.clearAnnotations {
            hudController.updateState(hasAnnotations = false)
        }
    }

    fun startScreenLasso(
        baseScreenshot: Bitmap,
        onComplete: (annotatedDataUrl: String, bounds: LassoBounds) -> Unit,
        onCancel: () -> Unit
    ) {
        hudController.setTemporarilyHidden(true)
        lassoOverlay.show(
            baseScreenshot = baseScreenshot,
            onComplete = { url, bounds ->
                hudController.setTemporarilyHidden(false)
                onComplete(url, bounds)
            },
            onCancel = {
                hudController.setTemporarilyHidden(false)
                onCancel()
            }
        )
    }

    fun showFloatingStagePrompt(req: StagePromptRequest, onSelected: (String?) -> Unit) {
        stagePromptOverlay.showFloating(this, req, onSelected)
    }

    fun hideFloatingStagePrompt() {
        stagePromptOverlay.dismiss()
    }

    fun showFloatingConfirm(
        req: PhoneConfirmRequest,
        onDecision: (approved: Boolean, switchAutoAll: Boolean) -> Unit
    ) {
        mainHandler.post {
            hideFloatingConfirmInternal()
            runCatching {
                val wm = getSystemService(WINDOW_SERVICE) as WindowManager
                val isHardGuard = req.summary.contains("高危") || req.summary.contains("⚠️")
                val card = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(36, 28, 36, 28)
                    background = GradientDrawable(
                        GradientDrawable.Orientation.TL_BR,
                        intArrayOf(Color.argb(246, 12, 18, 34), Color.argb(246, 6, 10, 20))
                    ).apply {
                        cornerRadius = 38f
                        setStroke(
                            3,
                            if (isHardGuard) Color.parseColor("#FB7185") else Color.parseColor("#E5C98B")
                        )
                    }
                }
                card.addView(TextView(this).apply {
                    text = if (isHardGuard) "OMNILIVE · 高危操作硬护栏" else "OMNILIVE · 操控安全确认"
                    textSize = 11f
                    letterSpacing = 0.08f
                    setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
                    setTextColor(if (isHardGuard) Color.parseColor("#FDA4AF") else Color.parseColor("#E5C98B"))
                })
                card.addView(TextView(this).apply {
                    text = req.summary
                    textSize = 14.5f
                    setTextColor(Color.parseColor("#F8FAFC"))
                    setPadding(0, 10, 0, 16)
                })
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                }
                fun mkBtn(title: String, bgHex: String, fgHex: String, strokeHex: String? = null, onClick: () -> Unit): Button {
                    return Button(this).apply {
                        text = title
                        textSize = 12f
                        isAllCaps = false
                        isSingleLine = true
                        setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
                        setTextColor(Color.parseColor(fgHex))
                        background = GradientDrawable().apply {
                            setColor(Color.parseColor(bgHex))
                            cornerRadius = 24f
                            if (strokeHex != null) setStroke(2, Color.parseColor(strokeHex))
                        }
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                            marginEnd = 10
                        }
                        setOnClickListener {
                            hideFloatingConfirmInternal()
                            onClick()
                        }
                    }
                }
                row.addView(mkBtn("拒绝", "#3B111C", "#FDA4AF", "#881337") { onDecision(false, false) })
                row.addView(mkBtn("允许本次", "#34D399", "#03160E") { onDecision(true, false) })
                if (!isHardGuard) {
                    row.addView(mkBtn("连续自动", "#182235", "#E5C98B", "#665838") { onDecision(true, true) })
                }
                card.addView(row)

                val params = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                    y = 140
                }
                wm.addView(card, params)
                confirmOverlayView = card
            }.onFailure { Log.w(TAG, "showFloatingConfirm error: ${it.message}") }
        }
    }

    fun hideFloatingConfirm() {
        mainHandler.post { hideFloatingConfirmInternal() }
    }

    private fun hideFloatingConfirmInternal() {
        val v = confirmOverlayView ?: return
        confirmOverlayView = null
        runCatching {
            val wm = getSystemService(WINDOW_SERVICE) as WindowManager
            wm.removeViewImmediate(v)
        }
    }

    companion object {
        private const val TAG = "OmniLive"

        @Volatile
        var instance: OmniAccessibilityService? = null
            private set

        fun isConnected(): Boolean = instance != null

        fun gridDimensions(isLandscape: Boolean): Pair<Int, Int> =
            if (isLandscape) 16 to 8 else 8 to 16

        fun cellForPoint(rx: Float, ry: Float, cols: Int, rows: Int): String {
            val c = (rx * cols).toInt().coerceIn(0, cols - 1)
            val r = (ry * rows).toInt().coerceIn(0, rows - 1)
            return "${'A' + c}${r + 1}"
        }

        fun computeZoomRegion(
            centerRx: Float,
            centerRy: Float,
            isLandscape: Boolean,
            corner: String? = null
        ): ZoomRegion {
            // ~3x native zoom window matched to aspect ratio so each Z1..Z36 cell is tiny (~90x70px)
            val cropW = if (isLandscape) 0.28f else 0.48f
            val cropH = if (isLandscape) 0.42f else 0.28f
            val (l, t) = when (corner?.trim()?.lowercase()) {
                "top_left", "tl" -> 0f to 0f
                "top_right", "tr" -> (1f - cropW) to 0f
                "bottom_left", "bl" -> 0f to (1f - cropH)
                "bottom_right", "br" -> (1f - cropW) to (1f - cropH)
                "top" -> (0.5f - cropW / 2f) to 0f
                "bottom" -> (0.5f - cropW / 2f) to (1f - cropH)
                "left" -> 0f to (0.5f - cropH / 2f)
                "right" -> (1f - cropW) to (0.5f - cropH / 2f)
                "center" -> (0.5f - cropW / 2f) to (0.5f - cropH / 2f)
                else -> (centerRx - cropW / 2f).coerceIn(0f, 1f - cropW) to
                    (centerRy - cropH / 2f).coerceIn(0f, 1f - cropH)
            }
            return ZoomRegion(
                left = l.coerceIn(0f, 1f - cropW),
                top = t.coerceIn(0f, 1f - cropH),
                right = (l + cropW).coerceIn(cropW, 1f),
                bottom = (t + cropH).coerceIn(cropH, 1f),
                cols = 6,
                rows = 6
            )
        }

        fun computeDiffPercent(before: IntArray?, after: IntArray?): Float {
            if (before == null || after == null || before.size != after.size || before.isEmpty()) return 100f
            var changed = 0
            for (i in before.indices) {
                val p1 = before[i]
                val p2 = after[i]
                val dr = abs(((p1 shr 16) and 0xFF) - ((p2 shr 16) and 0xFF))
                val dg = abs(((p1 shr 8) and 0xFF) - ((p2 shr 8) and 0xFF))
                val db = abs((p1 and 0xFF) - (p2 and 0xFF))
                if (dr + dg + db > 36) changed++
            }
            return (changed * 100f) / before.size
        }

        /**
         * Combines foreground-package transition, position-aware OCR text overlap, and pixel diff.
         * Immune to animated 3D game lobbies / video feeds where background pixels change 50%+
         * while all UI buttons stay completely unchanged!
         */
        fun evaluateScreenChange(
            beforeHash: IntArray?,
            afterHash: IntArray?,
            beforeOcr: List<OcrToken>,
            afterOcr: List<OcrToken>,
            fgBefore: String,
            fgAfter: String,
            beforeA11yDigest: String = "",
            afterA11yDigest: String = ""
        ): ScreenChangeResult {
            val pixelDiff = computeDiffPercent(beforeHash, afterHash)
            if (fgBefore.isNotBlank() && fgAfter.isNotBlank() && fgBefore != fgAfter) {
                return ScreenChangeResult(true, pixelDiff, 0f, "前台应用已切换($fgBefore -> $fgAfter)")
            }
            // Tap Precision 3.0: Detect subtle UI text/state updates (e.g., Calculator "7"->"78", switch OFF->ON)
            // even when 98% of screen pixels and keypad OCR labels remain identical!
            if (beforeA11yDigest.isNotBlank() && afterA11yDigest.isNotBlank() && beforeA11yDigest != afterA11yDigest) {
                return ScreenChangeResult(true, pixelDiff, -1f, "控件文本/状态已更新(像素变化=${"%.1f".format(pixelDiff)}%)")
            }
            val bNorm = beforeOcr.mapNotNull { t ->
                val s = t.text.trim().lowercase().replace(" ", "")
                if (s.length >= 2 || s.any { it.code > 127 }) Triple(s, t.rx, t.ry) else null
            }
            val aNorm = afterOcr.mapNotNull { t ->
                val s = t.text.trim().lowercase().replace(" ", "")
                if (s.length >= 2 || s.any { it.code > 127 }) Triple(s, t.rx, t.ry) else null
            }
            if (bNorm.size >= 4 && aNorm.size >= 4) {
                val usedAfter = BooleanArray(aNorm.size)
                var matched = 0
                for ((bt, brx, bry) in bNorm) {
                    val idx = aNorm.indices.firstOrNull { j ->
                        !usedAfter[j] &&
                            aNorm[j].first == bt &&
                            hypot((aNorm[j].second - brx).toDouble(), (aNorm[j].third - bry).toDouble()) < 0.085
                    }
                    if (idx != null) {
                        usedAfter[idx] = true
                        matched++
                    }
                }
                val overlap = matched.toFloat() / max(bNorm.size, aNorm.size).toFloat()
                val changed = overlap < 0.72f || pixelDiff >= 82f
                val reason = if (changed) {
                    "页面结构已变化(文字重合度=${(overlap * 100).toInt()}%, 像素变化=${"%.1f".format(pixelDiff)}%)"
                } else {
                    "页面文字布局未变化(文字重合度=${(overlap * 100).toInt()}%, 仅背景动画变化=${"%.1f".format(pixelDiff)}%)"
                }
                return ScreenChangeResult(changed, pixelDiff, overlap, reason)
            }
            val changed = pixelDiff >= 3.5f
            return ScreenChangeResult(
                changed = changed,
                pixelDiffPct = pixelDiff,
                ocrOverlap = -1f,
                reason = if (changed) "画面像素变化=${"%.1f".format(pixelDiff)}%" else "画面几乎无变化(${"%.1f".format(pixelDiff)}%)"
            )
        }
    }
}
