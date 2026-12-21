package com.omnilive.app.phone

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.util.Base64
import android.util.DisplayMetrics
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume

/**
 * Native on-device Android AccessibilityService enabling AI to tap, swipe, navigate,
 * type text, inspect visible UI controls, and capture screenshots across ALL apps
 * without needing a computer or ADB.
 */
class OmniAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // On-demand traversal when AI invokes phone control tools
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    fun getScreenMetrics(): Pair<Int, Int> {
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(dm)
        return dm.widthPixels.coerceAtLeast(360) to dm.heightPixels.coerceAtLeast(640)
    }

    suspend fun tapNormalized(rx: Float, ry: Float): Boolean {
        val (w, h) = getScreenMetrics()
        val x = (rx.coerceIn(0.01f, 0.99f) * w)
        val y = (ry.coerceIn(0.01f, 0.99f) * h)
        return dispatchTap(x, y)
    }

    suspend fun dispatchTap(x: Float, y: Float): Boolean = suspendCancellableCoroutine { cont ->
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0, 65)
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
                else -> listOf(cx, cy + dy, cx, cy - dy) // up
            }
            val path = Path().apply {
                moveTo(x1, y1)
                lineTo(x2, y2)
            }
            val stroke = GestureDescription.StrokeDescription(path, 0, 260)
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
        val ok = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        return ok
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

    fun dumpVisibleUiElements(maxItems: Int = 35): JSONArray {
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

    suspend fun captureScreenshotDataUrl(): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return suspendCancellableCoroutine { cont ->
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        val bmp = runCatching {
                            val hw = Bitmap.wrapHardwareBuffer(screenshot.hardwareBuffer, screenshot.colorSpace)
                            screenshot.hardwareBuffer.close()
                            hw?.copy(Bitmap.Config.ARGB_8888, false)?.also { hw.recycle() }
                        }.getOrNull()
                        if (bmp == null) {
                            if (cont.isActive) cont.resume(null)
                            return
                        }
                        val longest = maxOf(bmp.width, bmp.height)
                        val scale = minOf(1f, 768f / longest.toFloat())
                        val scaled = if (scale < 1f) {
                            Bitmap.createScaledBitmap(bmp, (bmp.width * scale).toInt(), (bmp.height * scale).toInt(), true)
                                .also { bmp.recycle() }
                        } else bmp
                        val baos = ByteArrayOutputStream()
                        scaled.compress(Bitmap.CompressFormat.JPEG, 76, baos)
                        scaled.recycle()
                        val b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
                        if (cont.isActive) cont.resume("data:image/jpeg;base64,$b64")
                    }

                    override fun onFailure(errorCode: Int) {
                        if (cont.isActive) cont.resume(null)
                    }
                }
            )
        }
    }

    companion object {
        @Volatile
        var instance: OmniAccessibilityService? = null
            private set

        fun isConnected(): Boolean = instance != null
    }
}
