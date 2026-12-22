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
    val zoomRegion: ZoomRegion? = null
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
    private var statusPillView: View? = null
    private var statusDotView: View? = null
    private var statusTextView: TextView? = null
    private var statusMicBtn: TextView? = null
    private var confirmOverlayView: View? = null
    private var tapIndicatorView: View? = null
    private var currentStopCallback: (() -> Unit)? = null
    private var currentMicCallback: (() -> Boolean)? = null
    private var currentInterruptCallback: (() -> Unit)? = null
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
        removeTapIndicator()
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
        return runCatching { rootInActiveWindow?.packageName?.toString().orEmpty() }.getOrDefault("")
    }

    suspend fun tapNormalized(rx: Float, ry: Float): Boolean {
        val (w, h) = getScreenMetrics()
        val x = (rx.coerceIn(0.005f, 0.995f) * w)
        val y = (ry.coerceIn(0.005f, 0.995f) * h)
        Log.i(TAG, "tapNormalized rx=$rx ry=$ry -> px=($x, $y) on ${w}x${h}")
        showTapIndicator(x, y)
        return dispatchTap(x, y, 75L)
    }

    suspend fun longPressNormalized(rx: Float, ry: Float, durationMs: Long = 700L): Boolean {
        val (w, h) = getScreenMetrics()
        val x = (rx.coerceIn(0.005f, 0.995f) * w)
        val y = (ry.coerceIn(0.005f, 0.995f) * h)
        val dur = durationMs.coerceIn(400L, 2500L)
        Log.i(TAG, "longPressNormalized rx=$rx ry=$ry dur=${dur}ms -> px=($x, $y) on ${w}x${h}")
        showTapIndicator(x, y)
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
        showTapIndicator(x1, y1)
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

    fun inputTextIntoFocusedField(text: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val target = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: findFirstEditable(root)
            ?: return false
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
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
     * Collects ALL visible interactive Accessibility nodes, INCLUDING icon-only clickable buttons
     * that have no text or contentDescription (inferring friendly hints from viewIdResourceName).
     */
    fun collectAccessibilityCandidates(maxItems: Int = 50): List<ScreenMark> {
        val root = rootInActiveWindow ?: return emptyList()
        val (w, h) = getScreenMetrics()
        val wf = w.toFloat().coerceAtLeast(1f)
        val hf = h.toFloat().coerceAtLeast(1f)
        val isLand = w > h
        val (gridCols, gridRows) = gridDimensions(isLand)
        val rect = Rect()
        val raw = mutableListOf<ScreenMark>()

        fun hasClickAction(node: AccessibilityNodeInfo): Boolean {
            if (node.isClickable || node.isCheckable) return true
            return node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }
        }

        fun inferResourceHint(node: AccessibilityNodeInfo): String {
            val res = node.viewIdResourceName ?: return ""
            val tail = res.substringAfterLast('/').trim()
            if (tail.isEmpty() || tail.length > 28) return ""
            return tail
        }

        fun walk(node: AccessibilityNodeInfo) {
            if (raw.size >= maxItems * 2) return
            if (node.isVisibleToUser) {
                val txt = node.text?.toString()?.trim().orEmpty()
                val desc = node.contentDescription?.toString()?.trim().orEmpty()
                val clickable = hasClickAction(node)
                val label = txt.ifEmpty { desc }
                if (label.isNotEmpty() || clickable) {
                    node.getBoundsInScreen(rect)
                    val bw = rect.width()
                    val bh = rect.height()
                    val insideScreen = rect.right > 4 && rect.left < w - 4 && rect.bottom > 4 && rect.top < h - 4
                    val validSize = bw >= 18 && bh >= 18 && !(bw > wf * 0.86f && bh > hf * 0.55f)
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
                                clickable = clickable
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
        walk(root)

        // Deduplicate nested wrapper + child pairs: prefer labeled & tighter box
        val deduped = mutableListOf<ScreenMark>()
        for (m in raw) {
            val existingIdx = deduped.indexOfFirst {
                hypot((it.rx - m.rx).toDouble(), (it.ry - m.ry).toDouble()) < 0.025
            }
            if (existingIdx < 0) {
                deduped.add(m)
            } else {
                val old = deduped[existingIdx]
                val oldGeneric = old.label.startsWith("图标")
                val newGeneric = m.label.startsWith("图标")
                val oldArea = (old.right - old.left) * (old.bottom - old.top)
                val newArea = (m.right - m.left) * (m.bottom - m.top)
                if ((oldGeneric && !newGeneric) || (oldGeneric == newGeneric && newArea < oldArea)) {
                    deduped[existingIdx] = m
                }
            }
            if (deduped.size >= maxItems) break
        }
        return deduped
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
        val hadVisiblePill = statusPillView?.visibility == View.VISIBLE
        if (hadVisiblePill) {
            setStatusPillVisibility(View.INVISIBLE)
            delay(75)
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
                    // ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> wait and retry once
                    delay(1100L)
                } else {
                    return null
                }
            }
            return null
        } finally {
            if (hadVisiblePill) {
                setStatusPillVisibility(View.VISIBLE)
            }
        }
    }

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

        val marks = if (includeMarks) {
            buildUnifiedMarks(workBmp, ocrTokens, gridCols, gridRows)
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
            zoomRegion = zoomRegion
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
        gridRows: Int
    ): List<ScreenMark> {
        val raw = mutableListOf<ScreenMark>()
        val a11y = collectAccessibilityCandidates(36)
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

        // Sort cleanly top-to-bottom (in row bands), then left-to-right, and assign sequential IDs 1..N
        val sorted = raw
            .sortedWith(compareBy<ScreenMark> { (it.ry * 16).toInt() }.thenBy { it.rx })
            .take(44)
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

        // Subtle semi-transparent cell labels — skipped if a mark overlaps that cell's corner!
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

        // Draw crisp Set-of-Mark (#1..#N) boxes and non-occluding external badge pills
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
        val idTextSize = 11.5f
        val idTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = idTextSize
            typeface = Typeface.MONOSPACE
            isFakeBoldText = true
        }
        val uiPillBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(225, 5, 150, 105) }
        val ocrPillBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(225, 180, 83, 9) }
        val iconPillBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(235, 225, 29, 72) }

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
        onEmergencyStop: () -> Unit
    ) {
        currentStopCallback = onEmergencyStop
        if (onToggleMic != null) currentMicCallback = onToggleMic
        if (onInterrupt != null) currentInterruptCallback = onInterrupt
        mainHandler.post {
            val wm = getSystemService(WINDOW_SERVICE) as WindowManager
            if (statusPillView != null) {
                statusTextView?.text = message
                statusDotView?.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(statusDotColor)
                }
                statusMicBtn?.text = if (micMuted) "已静音" else "静音"
                statusMicBtn?.setTextColor(if (micMuted) Color.parseColor("#FDA4AF") else Color.parseColor("#E2E8F0"))
                statusPillView?.visibility = View.VISIBLE
                return@post
            }
            runCatching {
                val container = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(18, 10, 12, 10)
                    background = GradientDrawable().apply {
                        setColor(Color.argb(235, 11, 17, 32))
                        cornerRadius = 999f
                        setStroke(2, Color.argb(195, 56, 189, 248))
                    }
                }
                val dot = View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(16, 16).apply { marginEnd = 10 }
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(statusDotColor)
                    }
                }
                val tv = TextView(this).apply {
                    text = message
                    textSize = 11.5f
                    setTextColor(Color.WHITE)
                    maxWidth = 360
                    maxLines = 1
                }
                fun mkPillBtn(label: String, bgHex: String, fgHex: String, marginStartPx: Int = 8, onClick: () -> Unit): TextView {
                    return TextView(this).apply {
                        text = label
                        textSize = 10.5f
                        setTextColor(Color.parseColor(fgHex))
                        setPadding(12, 5, 12, 5)
                        background = GradientDrawable().apply {
                            setColor(Color.parseColor(bgHex))
                            cornerRadius = 999f
                        }
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { marginStart = marginStartPx }
                        setOnClickListener { onClick() }
                    }
                }
                val btnMic = mkPillBtn(if (micMuted) "已静音" else "静音", "#1E293B", if (micMuted) "#FDA4AF" else "#E2E8F0", 10) {
                    val nowMuted = currentMicCallback?.invoke() ?: false
                    statusMicBtn?.text = if (nowMuted) "已静音" else "静音"
                    statusMicBtn?.setTextColor(if (nowMuted) Color.parseColor("#FDA4AF") else Color.parseColor("#E2E8F0"))
                }
                val btnInterrupt = mkPillBtn("打断", "#312E81", "#C7D2FE", 6) {
                    currentInterruptCallback?.invoke()
                    statusTextView?.text = "已打断 · 继续聆听"
                }
                val btnReturn = mkPillBtn("回App", "#1E293B", "#BAE6FD", 6) {
                    runCatching {
                        val launch = packageManager.getLaunchIntentForPackage(packageName)?.apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        }
                        if (launch != null) startActivity(launch)
                    }
                }
                val btnStop = mkPillBtn("急停", "#E11D48", "#FFFFFF", 6) {
                    currentStopCallback?.invoke()
                    hideStatusPill()
                }
                container.addView(dot)
                container.addView(tv)
                container.addView(btnMic)
                container.addView(btnInterrupt)
                container.addView(btnReturn)
                container.addView(btnStop)

                val params = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                    x = 0
                    y = 72
                }
                var downX = 0f
                var downY = 0f
                var initX = 0
                var initY = 0
                tv.setOnTouchListener { _, ev ->
                    when (ev.action) {
                        MotionEvent.ACTION_DOWN -> {
                            downX = ev.rawX
                            downY = ev.rawY
                            initX = params.x
                            initY = params.y
                            true
                        }
                        MotionEvent.ACTION_MOVE -> {
                            params.x = initX + (ev.rawX - downX).toInt()
                            params.y = (initY + (ev.rawY - downY).toInt()).coerceAtLeast(24)
                            runCatching { wm.updateViewLayout(container, params) }
                            true
                        }
                        else -> false
                    }
                }
                wm.addView(container, params)
                statusPillView = container
                statusDotView = dot
                statusTextView = tv
                statusMicBtn = btnMic
            }.onFailure { Log.w(TAG, "showStatusPill error: ${it.message}") }
        }
    }

    fun updateStatusPillState(message: String? = null, micMuted: Boolean? = null, statusDotColor: Int? = null) {
        mainHandler.post {
            if (statusPillView == null) return@post
            if (message != null) statusTextView?.text = message
            if (micMuted != null) {
                statusMicBtn?.text = if (micMuted) "已静音" else "静音"
                statusMicBtn?.setTextColor(if (micMuted) Color.parseColor("#FDA4AF") else Color.parseColor("#E2E8F0"))
            }
            if (statusDotColor != null) {
                statusDotView?.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(statusDotColor)
                }
            }
        }
    }

    private fun setStatusPillVisibility(vis: Int) {
        mainHandler.post { statusPillView?.visibility = vis }
    }

    fun hideStatusPill() {
        mainHandler.post {
            val view = statusPillView ?: return@post
            statusPillView = null
            statusDotView = null
            statusTextView = null
            statusMicBtn = null
            runCatching {
                val wm = getSystemService(WINDOW_SERVICE) as WindowManager
                wm.removeViewImmediate(view)
            }
        }
    }

    fun showFloatingConfirm(
        req: PhoneConfirmRequest,
        onDecision: (approved: Boolean, switchAutoAll: Boolean) -> Unit
    ) {
        mainHandler.post {
            hideFloatingConfirmInternal()
            runCatching {
                val wm = getSystemService(WINDOW_SERVICE) as WindowManager
                val card = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(32, 26, 32, 26)
                    background = GradientDrawable().apply {
                        setColor(Color.argb(242, 15, 23, 42))
                        cornerRadius = 32f
                        setStroke(3, Color.parseColor("#F59E0B"))
                    }
                }
                card.addView(TextView(this).apply {
                    text = "OmniLive 操控确认"
                    textSize = 11.5f
                    setTextColor(Color.parseColor("#FDE68A"))
                })
                card.addView(TextView(this).apply {
                    text = req.summary
                    textSize = 14.5f
                    setTextColor(Color.WHITE)
                    setPadding(0, 8, 0, 14)
                })
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                }
                fun mkBtn(title: String, bgHex: String, fgHex: String, onClick: () -> Unit): Button {
                    return Button(this).apply {
                        text = title
                        textSize = 12f
                        setTextColor(Color.parseColor(fgHex))
                        background = GradientDrawable().apply {
                            setColor(Color.parseColor(bgHex))
                            cornerRadius = 20f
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
                row.addView(mkBtn("拒绝", "#4C1D24", "#FDA4AF") { onDecision(false, false) })
                row.addView(mkBtn("允许本次", "#10B981", "#04130B") { onDecision(true, false) })
                row.addView(mkBtn("连续自动", "#0EA5E9", "#04130B") { onDecision(true, true) })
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

    private fun showTapIndicator(x: Float, y: Float) {
        mainHandler.post {
            removeTapIndicatorInternal()
            runCatching {
                val wm = getSystemService(WINDOW_SERVICE) as WindowManager
                val size = 84
                val dot = View(this).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(Color.argb(95, 56, 189, 248))
                        setStroke(5, Color.rgb(56, 189, 248))
                    }
                }
                val params = WindowManager.LayoutParams(
                    size,
                    size,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                    this.x = (x - size / 2f).toInt()
                    this.y = (y - size / 2f).toInt()
                }
                wm.addView(dot, params)
                tapIndicatorView = dot
                mainHandler.postDelayed({ removeTapIndicatorInternal() }, 650L)
            }
        }
    }

    private fun removeTapIndicator() {
        mainHandler.post { removeTapIndicatorInternal() }
    }

    private fun removeTapIndicatorInternal() {
        val v = tapIndicatorView ?: return
        tapIndicatorView = null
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
            fgAfter: String
        ): ScreenChangeResult {
            val pixelDiff = computeDiffPercent(beforeHash, afterHash)
            if (fgBefore.isNotBlank() && fgAfter.isNotBlank() && fgBefore != fgAfter) {
                return ScreenChangeResult(true, pixelDiff, 0f, "前台应用已切换($fgBefore -> $fgAfter)")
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
