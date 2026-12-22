package com.omnilive.app.phone

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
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

data class CapturedScreen(
    val dataUrl: String,
    val width: Int,
    val height: Int,
    val orientation: String,
    val thumbHash: IntArray,
    val ocrElements: JSONArray
)

/**
 * Native on-device Android AccessibilityService enabling AI to tap, swipe, navigate,
 * type text, inspect visible UI controls, capture coordinate-gridded screenshots (portrait & landscape),
 * and display system-level floating status/confirmation overlays across ALL apps & games.
 */
class OmniAccessibilityService : AccessibilityService() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ocrRecognizer by lazy {
        TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
    }
    private var statusPillView: View? = null
    private var statusTextView: TextView? = null
    private var confirmOverlayView: View? = null
    private var tapIndicatorView: View? = null
    private var currentStopCallback: (() -> Unit)? = null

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
        val x = (rx.coerceIn(0.01f, 0.99f) * w)
        val y = (ry.coerceIn(0.01f, 0.99f) * h)
        Log.i(TAG, "tapNormalized rx=$rx ry=$ry -> px=($x, $y) on ${w}x${h}")
        showTapIndicator(x, y)
        return dispatchTap(x, y)
    }

    suspend fun dispatchTap(x: Float, y: Float): Boolean = suspendCancellableCoroutine { cont ->
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0, 75)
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

    fun dumpVisibleUiElements(maxItems: Int = 40): JSONArray {
        val arr = JSONArray()
        val root = rootInActiveWindow ?: return arr
        val (w, h) = getScreenMetrics()
        val rect = Rect()

        fun walk(node: AccessibilityNodeInfo) {
            if (arr.length() >= maxItems) return
            val label = (node.text?.toString()?.trim().orEmpty())
                .ifEmpty { node.contentDescription?.toString()?.trim().orEmpty() }
            if (label.isNotEmpty() && node.isVisibleToUser) {
                node.getBoundsInScreen(rect)
                if (!rect.isEmpty) {
                    val cx = ((rect.left + rect.right) / 2f / w).coerceIn(0f, 1f)
                    val cy = ((rect.top + rect.bottom) / 2f / h).coerceIn(0f, 1f)
                    arr.put(JSONObject().apply {
                        put("label", label.take(40))
                        put("clickable", node.isClickable)
                        put("rx", (cx * 1000).toInt() / 1000.0)
                        put("ry", (cy * 1000).toInt() / 1000.0)
                    })
                }
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                walk(child)
                if (arr.length() >= maxItems) break
            }
        }
        walk(root)
        return arr
    }

    suspend fun captureScreenshot(
        drawCoordGrid: Boolean = true,
        lastTapRx: Float? = null,
        lastTapRy: Float? = null,
        runOcr: Boolean = true
    ): CapturedScreen? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val hadPill = statusPillView != null
        if (hadPill) {
            setStatusPillVisibility(View.INVISIBLE)
            delay(45)
        }
        val cleanBmp = suspendCancellableCoroutine<Bitmap?> { cont ->
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        val bmp = runCatching {
                            val hw = Bitmap.wrapHardwareBuffer(screenshot.hardwareBuffer, screenshot.colorSpace)
                            screenshot.hardwareBuffer.close()
                            hw?.copy(Bitmap.Config.ARGB_8888, true)?.also { hw.recycle() }
                        }.getOrNull()
                        if (cont.isActive) cont.resume(bmp)
                    }

                    override fun onFailure(errorCode: Int) {
                        Log.w(TAG, "takeScreenshot failed code=$errorCode")
                        if (cont.isActive) cont.resume(null)
                    }
                }
            )
        }
        if (hadPill) {
            setStatusPillVisibility(View.VISIBLE)
        }
        val bmp = cleanBmp ?: return null

        val origW = bmp.width
        val origH = bmp.height
        val orient = if (origW > origH) "landscape" else "portrait"
        val longest = maxOf(origW, origH)
        val scale = minOf(1f, 1024f / longest.toFloat())
        val scaled = if (scale < 1f) {
            Bitmap.createScaledBitmap(
                bmp,
                (origW * scale).toInt().coerceAtLeast(1),
                (origH * scale).toInt().coerceAtLeast(1),
                true
            ).also { bmp.recycle() }
        } else bmp

        val thumbHash = buildThumbHash(scaled)
        val ocrElements = if (runOcr) runChineseOcr(scaled) else JSONArray()

        val editable = if (scaled.isMutable) scaled else {
            scaled.copy(Bitmap.Config.ARGB_8888, true).also { scaled.recycle() }
        }
        if (drawCoordGrid) {
            overlayCoordinateGrid(editable, lastTapRx, lastTapRy)
        }
        val baos = ByteArrayOutputStream()
        editable.compress(Bitmap.CompressFormat.JPEG, 78, baos)
        editable.recycle()
        val jpegBytes = baos.toByteArray()
        runCatching { java.io.File(cacheDir, "last_ai_screen.jpg").writeBytes(jpegBytes) }
        val b64 = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
        Log.i(TAG, "captureScreenshot OK ${origW}x${origH} ($orient), jpeg=${jpegBytes.size / 1024}KB ocr=${ocrElements.length()}")
        return CapturedScreen(
            dataUrl = "data:image/jpeg;base64,$b64",
            width = origW,
            height = origH,
            orientation = orient,
            thumbHash = thumbHash,
            ocrElements = ocrElements
        )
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

    private suspend fun runChineseOcr(bmp: Bitmap): JSONArray = suspendCancellableCoroutine { cont ->
        val w = bmp.width.toFloat().coerceAtLeast(1f)
        val h = bmp.height.toFloat().coerceAtLeast(1f)
        val colLetters = "ABCDEFGHIJ"
        val image = InputImage.fromBitmap(bmp, 0)
        ocrRecognizer.process(image)
            .addOnSuccessListener { visionText ->
                val arr = JSONArray()
                for (block in visionText.textBlocks) {
                    for (line in block.lines) {
                        if (arr.length() >= 45) break
                        val txt = line.text.trim()
                        val box = line.boundingBox ?: continue
                        if (txt.isEmpty()) continue
                        val rx = ((box.left + box.right) * 0.5f / w).coerceIn(0.01f, 0.99f)
                        val ry = ((box.top + box.bottom) * 0.5f / h).coerceIn(0.01f, 0.99f)
                        val colIdx = (rx * 10f).toInt().coerceIn(0, 9)
                        val rowIdx = (ry * 10f).toInt().coerceIn(0, 9)
                        arr.put(JSONObject().apply {
                            put("text", txt.take(30))
                            put("rx", (rx * 1000).toInt() / 1000.0)
                            put("ry", (ry * 1000).toInt() / 1000.0)
                            put("grid_cell", "${colLetters[colIdx]}$rowIdx")
                        })
                    }
                    if (arr.length() >= 45) break
                }
                if (cont.isActive) cont.resume(arr)
            }
            .addOnFailureListener { err ->
                Log.w(TAG, "OCR failed: ${err.message}")
                if (cont.isActive) cont.resume(JSONArray())
            }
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
                    val rx = ((rect.left + rect.right) / 2f / w).coerceIn(0.01f, 0.99f)
                    val ry = ((rect.top + rect.bottom) / 2f / h).coerceIn(0.01f, 0.99f)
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
     * Draws a crisp 10x10 chessboard grid (Columns A..J, Rows 0..9 -> cells A0..J9)
     * directly onto the screenshot copy. Using discrete cell IDs completely eliminates VLM
     * aspect-ratio/letterbox coordinate bias on wide landscape 3D games!
     */
    private fun overlayCoordinateGrid(bmp: Bitmap, lastTapRx: Float? = null, lastTapRy: Float? = null) {
        val canvas = Canvas(bmp)
        val w = bmp.width.toFloat()
        val h = bmp.height.toFloat()
        val cols = 10
        val rows = 10
        val cellW = w / cols
        val cellH = h / rows

        val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(85, 56, 189, 248)
            strokeWidth = 1.2f
            style = Paint.Style.STROKE
        }
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(110, 7, 9, 17)
            style = Paint.Style.FILL
        }
        val textSizePx = (minOf(cellW, cellH) * 0.24f).coerceIn(10f, 13f)
        val cellPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(210, 253, 224, 71)
            textSize = textSizePx
            typeface = Typeface.MONOSPACE
            isFakeBoldText = true
            textAlign = Paint.Align.LEFT
        }

        // Draw 10x10 grid lines
        for (c in 1 until cols) {
            val x = c * cellW
            canvas.drawLine(x, 0f, x, h, linePaint)
        }
        for (r in 1 until rows) {
            val y = r * cellH
            canvas.drawLine(0f, y, w, y, linePaint)
        }

        // Stamp crisp A0..J9 label at top-left corner of every cell (never obscures button center)
        val colLetters = "ABCDEFGHIJ"
        val badgeW = textSizePx * 1.65f
        val badgeH = textSizePx * 1.25f
        for (r in 0 until rows) {
            for (c in 0 until cols) {
                val tag = "${colLetters[c]}$r"
                val x = c * cellW + 2f
                val y = r * cellH + 2f
                canvas.drawRoundRect(RectF(x, y, x + badgeW, y + badgeH), 3f, 3f, bgPaint)
                canvas.drawText(tag, x + 2.5f, y + textSizePx * 0.96f, cellPaint)
            }
        }

        // Mark last tapped point with a high-visibility red target crosshair so VLM immediately sees where tap landed
        if (lastTapRx != null && lastTapRy != null) {
            val tx = lastTapRx.coerceIn(0.01f, 0.99f) * w
            val ty = lastTapRy.coerceIn(0.01f, 0.99f) * h
            val redStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(244, 63, 94)
                strokeWidth = 3.5f
                style = Paint.Style.STROKE
            }
            canvas.drawCircle(tx, ty, 18f, redStroke)
            canvas.drawLine(tx - 24f, ty, tx + 24f, ty, redStroke)
            canvas.drawLine(tx, ty - 24f, tx, ty + 24f, redStroke)
        }
    }

    // ---- System-level TYPE_ACCESSIBILITY_OVERLAY UI (works over full-screen apps & games) ----

    fun showStatusPill(message: String, onEmergencyStop: () -> Unit) {
        currentStopCallback = onEmergencyStop
        mainHandler.post {
            val wm = getSystemService(WINDOW_SERVICE) as WindowManager
            if (statusPillView != null) {
                statusTextView?.text = message
                statusPillView?.visibility = View.VISIBLE
                return@post
            }
            runCatching {
                val container = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(22, 11, 14, 11)
                    background = GradientDrawable().apply {
                        setColor(Color.argb(230, 11, 17, 32))
                        cornerRadius = 999f
                        setStroke(2, Color.argb(190, 56, 189, 248))
                    }
                }
                val tv = TextView(this).apply {
                    text = message
                    textSize = 12f
                    setTextColor(Color.WHITE)
                    maxWidth = 480
                    maxLines = 1
                }
                val btnReturn = TextView(this).apply {
                    text = "回App"
                    textSize = 11f
                    setTextColor(Color.parseColor("#BAE6FD"))
                    setPadding(14, 6, 14, 6)
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor("#1E293B"))
                        cornerRadius = 999f
                    }
                    val lp = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                    lp.marginStart = 12
                    layoutParams = lp
                    setOnClickListener {
                        runCatching {
                            val launch = packageManager.getLaunchIntentForPackage(packageName)?.apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                            }
                            if (launch != null) startActivity(launch)
                        }
                    }
                }
                val btnStop = TextView(this).apply {
                    text = "急停"
                    textSize = 11f
                    setTextColor(Color.WHITE)
                    setPadding(16, 6, 16, 6)
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor("#E11D48"))
                        cornerRadius = 999f
                    }
                    val lp = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                    lp.marginStart = 8
                    layoutParams = lp
                    setOnClickListener {
                        currentStopCallback?.invoke()
                        hideStatusPill()
                    }
                }
                container.addView(tv)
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
                // Make the status pill smoothly draggable so it never blocks game/app HUDs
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
                statusTextView = tv
            }.onFailure { Log.w(TAG, "showStatusPill error: ${it.message}") }
        }
    }

    private fun setStatusPillVisibility(vis: Int) {
        mainHandler.post { statusPillView?.visibility = vis }
    }

    fun hideStatusPill() {
        mainHandler.post {
            val view = statusPillView ?: return@post
            statusPillView = null
            statusTextView = null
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
    }
}
