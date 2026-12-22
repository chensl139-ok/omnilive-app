package com.omnilive.app.phone

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.provider.Settings
import android.util.Log
import com.omnilive.app.model.AppConfigStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

data class PhoneConfirmRequest(
    val requestId: String,
    val toolName: String,
    val summary: String,
    val argsJson: String
)

data class PhoneActionRecord(
    val toolName: String,
    val summary: String,
    val status: String,
    val detail: String = "",
    val ts: Long = System.currentTimeMillis()
)

interface PhoneControlUiBridge {
    fun isActivityForeground(): Boolean
    fun onConfirmRequested(req: PhoneConfirmRequest)
    fun onActionLogged(record: PhoneActionRecord)
    fun onEmergencyStopTriggered()
}

/**
 * On-device Android Phone Controller bridging Live AI Tool Calling to AccessibilityService,
 * PackageManager, AudioManager, ClipboardManager, and Intents with tiered safety confirmation.
 */
class PhoneAgentController(
    private val context: Context,
    private val configStore: AppConfigStore,
    private val uiBridge: PhoneControlUiBridge
) {
    private val pendingConfirmations = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    private val execMutex = Mutex()
    @Volatile private var lastThumbHash: IntArray? = null
    @Volatile private var lastOcrElements: JSONArray = JSONArray()
    val recentActions = mutableListOf<PhoneActionRecord>()

    private val appPackages = mapOf(
        "微信" to "com.tencent.mm",
        "wechat" to "com.tencent.mm",
        "支付宝" to "com.eg.android.AlipayGphone",
        "alipay" to "com.eg.android.AlipayGphone",
        "抖音" to "com.ss.android.ugc.aweme",
        "douyin" to "com.ss.android.ugc.aweme",
        "小红书" to "com.xingin.xhs",
        "xiaohongshu" to "com.xingin.xhs",
        "淘宝" to "com.taobao.taobao",
        "京东" to "com.jingdong.app.mall",
        "美团" to "com.sankuai.meituan",
        "高德地图" to "com.autonavi.minimap",
        "高德" to "com.autonavi.minimap",
        "百度地图" to "com.baidu.BaiduMap",
        "哔哩哔哩" to "tv.danmaku.bili",
        "b站" to "tv.danmaku.bili",
        "bilibili" to "tv.danmaku.bili",
        "网易云音乐" to "com.netease.cloudmusic",
        "qq音乐" to "com.tencent.qqmusic",
        "qq" to "com.tencent.mobileqq",
        "微博" to "com.sina.weibo",
        "设置" to "com.android.settings",
        "settings" to "com.android.settings",
        "浏览器" to "com.android.chrome",
        "chrome" to "com.android.chrome",
        "相机" to "com.android.camera",
        "王者荣耀" to "com.tencent.tmgp.sgame",
        "王者" to "com.tencent.tmgp.sgame",
        "honor of kings" to "com.tencent.tmgp.sgame",
        "王者营地" to "com.tencent.gamehelper.smoba",
        "和平精英" to "com.tencent.tmgp.pubgmhd",
        "原神" to "com.miHoYo.Yuanshen",
        "崩坏星穹铁道" to "com.miHoYo.hkrpg",
        "星穹铁道" to "com.miHoYo.hkrpg",
        "飞书" to "com.ss.android.lark",
        "钉钉" to "com.alibaba.android.rimet",
        "企业微信" to "com.tencent.wework",
        "拼多多" to "com.xunmeng.pinduoduo",
        "知乎" to "com.zhihu.android",
        "携程" to "ctrip.android.view",
        "滴滴" to "com.sdu.didi.psnger",
        "大众点评" to "com.dianping.v1",
        "youtube" to "com.google.android.youtube",
        "spotify" to "com.spotify.music"
    )

    private val lowRiskTools = setOf("phone_status", "phone_get_screen", "phone_wait", "phone_swipe", "phone_copy_text")

    fun resolveConfirmation(requestId: String, approved: Boolean) {
        pendingConfirmations.remove(requestId)?.complete(approved)
    }

    fun emergencyStop() {
        configStore.phoneControlEnabled = false
        pendingConfirmations.values.forEach { it.complete(false) }
        pendingConfirmations.clear()
        log("emergency_stop", "已急停：暂停所有 AI 手机操控", "blocked")
    }

    fun openAccessibilitySettings() {
        val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    private fun isSensitive(toolName: String, args: JSONObject): Boolean {
        if (toolName in lowRiskTools) return false
        if (toolName == "phone_key") {
            val k = args.optString("key").lowercase()
            return k in setOf("power", "sleep")
        }
        return true
    }

    private fun summarize(toolName: String, args: JSONObject): String = when (toolName) {
        "phone_status" -> "查询手机状态与无障碍权限"
        "phone_get_screen" -> "截取手机屏幕并识别文字按钮"
        "phone_wait" -> "等待 ${args.optDouble("seconds", 3.0).toInt().coerceIn(1, 8)} 秒加载"
        "phone_tap_text" -> "精准点击文字「${args.optString("text")}」"
        "phone_tap" -> {
            val cell = args.optString("grid_cell").trim().uppercase()
            val reason = args.optString("reason").trim()
            if (cell.isNotEmpty()) {
                if (reason.isNotEmpty()) "点击格子 $cell「$reason」" else "点击格子 $cell"
            } else {
                val rx = args.optDouble("rx", 0.5)
                val ry = args.optDouble("ry", 0.5)
                if (reason.isNotEmpty()) "点击「$reason」(${(rx * 100).toInt()}%, ${(ry * 100).toInt()}%)"
                else "点击屏幕位置 (${(rx * 100).toInt()}%, ${(ry * 100).toInt()}%)"
            }
        }
        "phone_swipe" -> "滑动屏幕：${args.optString("direction", "up")}"
        "phone_key" -> "按下系统键：${args.optString("key", "back")}"
        "phone_input_text" -> "输入文字：「${args.optString("text").take(32)}」"
        "phone_open_app" -> "打开应用：${args.optString("app_name")}"
        "phone_open_url" -> "打开链接：${args.optString("url").take(50)}"
        "phone_copy_text" -> "复制到剪贴板：「${args.optString("text").take(28)}」"
        else -> "执行手机操作：$toolName"
    }

    private fun log(tool: String, summary: String, status: String, detail: String = ""): PhoneActionRecord {
        Log.i("OmniLive", "PhoneAgent [$tool] $status: $summary ${if (detail.isNotBlank()) "($detail)" else ""}")
        val rec = PhoneActionRecord(tool, summary, status, detail)
        synchronized(recentActions) {
            recentActions.add(rec)
            if (recentActions.size > 40) recentActions.removeAt(0)
        }
        uiBridge.onActionLogged(rec)
        return rec
    }

    suspend fun executeTool(toolName: String, args: JSONObject): JSONObject {
        val summary = summarize(toolName, args)

        if (!configStore.phoneControlEnabled && toolName != "phone_status") {
            log(toolName, summary, "blocked", "手机操控开关已关闭")
            return JSONObject().apply {
                put("ok", false)
                put("error", "phone_control_disabled")
                put("message", "用户已暂停 AI 操控手机，请提醒用户在右上角操控面板开启。")
            }
        }

        if (toolName == "phone_status") {
            val bm = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
            val level = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            val a11y = OmniAccessibilityService.isConnected()
            log(toolName, summary, "done")
            return JSONObject().apply {
                put("ok", true)
                put("platform", "android_native")
                put("model", "${Build.MANUFACTURER} ${Build.MODEL}")
                put("android_version", Build.VERSION.RELEASE)
                put("battery_percent", level)
                put("accessibility_enabled", a11y)
                put("safety_mode", configStore.safetyMode)
            }
        }

        // Tiered confirmation gate
        val needConfirm = when (configStore.safetyMode) {
            "confirm_all" -> true
            "auto_all" -> false
            else -> isSensitive(toolName, args)
        }
        if (needConfirm) {
            val reqId = UUID.randomUUID().toString().take(10)
            val deferred = CompletableDeferred<Boolean>()
            pendingConfirmations[reqId] = deferred
            val req = PhoneConfirmRequest(reqId, toolName, summary, args.toString())
            val svc = OmniAccessibilityService.instance
            if (!uiBridge.isActivityForeground() && svc != null) {
                svc.showFloatingConfirm(req) { approved, switchAutoAll ->
                    if (switchAutoAll) configStore.safetyMode = "auto_all"
                    resolveConfirmation(reqId, approved)
                }
            } else {
                uiBridge.onConfirmRequested(req)
            }
            val approved = withTimeoutOrNull(25_000L) { deferred.await() }
            pendingConfirmations.remove(reqId)
            svc?.hideFloatingConfirm()
            if (approved == null) {
                log(toolName, summary, "timeout", "等待确认超时")
                return JSONObject().put("ok", false).put("error", "timeout").put("message", "用户 25 秒内未确认，已取消。")
            }
            if (!approved) {
                log(toolName, summary, "denied", "用户拒绝")
                return JSONObject().put("ok", false).put("error", "user_denied").put("message", "用户拒绝了本次操作。")
            }
        }

        // Update floating AI status pill whenever controlling another app in foreground
        OmniAccessibilityService.instance?.let { svc ->
            if (!uiBridge.isActivityForeground() || toolName == "phone_open_app") {
                svc.showStatusPill("AI · $summary") { uiBridge.onEmergencyStopTriggered() }
            }
        }

        return execMutex.withLock {
            when (toolName) {
                "phone_open_app" -> execOpenApp(args.optString("app_name"), summary)
                "phone_open_url" -> execOpenUrl(args.optString("url"), summary)
                "phone_copy_text" -> execCopyText(args.optString("text"), summary)
                "phone_key" -> execKey(args.optString("key"), summary)
                "phone_tap_text" -> execTapText(args, summary)
                "phone_tap" -> execTap(args, summary)
                "phone_swipe" -> execSwipe(args, summary)
                "phone_input_text" -> execInputText(args.optString("text"), summary)
                "phone_get_screen" -> execGetScreen(summary)
                "phone_wait" -> execWait(args, summary)
                else -> JSONObject().put("ok", false).put("message", "不支持的工具: $toolName")
            }
        }
    }

    private fun execOpenApp(appName: String, summary: String): JSONObject {
        val raw = appName.trim()
        if (raw.isEmpty()) return JSONObject().put("ok", false).put("message", "应用名称为空")
        val pm = context.packageManager

        val pkg = appPackages[raw.lowercase()]
            ?: appPackages.entries.firstOrNull { raw.lowercase().contains(it.key) || it.key.contains(raw.lowercase()) }?.value
            ?: if ('.' in raw && ' ' !in raw) raw else findInstalledPackageByLabel(raw)

        if (pkg == null) {
            log("phone_open_app", summary, "error", "未找到应用 $raw")
            return JSONObject().put("ok", false).put("message", "手机上未找到应用「$raw」")
        }
        val launch = pm.getLaunchIntentForPackage(pkg)
        if (launch == null) {
            log("phone_open_app", summary, "error", "无法启动 $pkg")
            return JSONObject().put("ok", false).put("message", "未安装或无法启动「$raw」($pkg)")
        }
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val launcherCtx: Context = OmniAccessibilityService.instance ?: context
        launcherCtx.startActivity(launch)
        log("phone_open_app", summary, "done", pkg)
        return JSONObject()
            .put("ok", true)
            .put("package", pkg)
            .put("message", "已启动 $raw ($pkg)。若为大型应用或游戏，请先调用 phone_wait 等待加载，再调用 phone_get_screen 查看当前界面。")
    }

    private fun findInstalledPackageByLabel(label: String): String? {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = runCatching { pm.queryIntentActivities(intent, 0) }.getOrNull() ?: return null
        val low = label.lowercase()
        for (ri in apps) {
            val appLabel = ri.loadLabel(pm).toString().lowercase()
            if (appLabel == low || appLabel.contains(low)) {
                return ri.activityInfo.packageName
            }
        }
        return null
    }

    private fun execOpenUrl(url: String, summary: String): JSONObject {
        return runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url.trim())).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            log("phone_open_url", summary, "done")
            JSONObject().put("ok", true).put("message", "已打开链接 $url")
        }.getOrElse {
            log("phone_open_url", summary, "error", it.message ?: "")
            JSONObject().put("ok", false).put("message", "打开链接失败: ${it.message}")
        }
    }

    private fun execCopyText(text: String, summary: String): JSONObject {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("OmniLive", text))
        log("phone_copy_text", summary, "done")
        return JSONObject().put("ok", true).put("message", "已复制到手机剪贴板")
    }

    private fun execKey(key: String, summary: String): JSONObject {
        val k = key.lowercase()
        if (k == "volume_up" || k == "volume_down") {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val dir = if (k == "volume_up") AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, AudioManager.FLAG_SHOW_UI)
            log("phone_key", summary, "done")
            return JSONObject().put("ok", true).put("message", "已调整音量")
        }
        val svc = OmniAccessibilityService.instance
            ?: return noAccessibilityError("phone_key", summary)
        val ok = svc.performSystemKey(k)
        log("phone_key", summary, if (ok) "done" else "error")
        return JSONObject().put("ok", ok).put("message", if (ok) "已按下 $k" else "按键执行失败")
    }

    private suspend fun execWait(args: JSONObject, summary: String): JSONObject {
        val sec = args.optDouble("seconds", 4.0).coerceIn(1.0, 8.0)
        delay((sec * 1000).toLong())
        val svc = OmniAccessibilityService.instance
        val fg = svc?.getForegroundPackageName().orEmpty()
        val shot = svc?.captureScreenshot(drawCoordGrid = true, runOcr = true)
        if (shot != null) {
            lastThumbHash = shot.thumbHash
            lastOcrElements = shot.ocrElements
        }
        log("phone_wait", summary, "done", "fg=$fg ocr=${shot?.ocrElements?.length() ?: 0}")
        return JSONObject().apply {
            put("ok", true)
            put("waited_seconds", sec)
            put("foreground_package", fg)
            if (shot != null) {
                put("orientation", shot.orientation)
                put("ocr_elements", shot.ocrElements)
                put("screenshot_data_url", shot.dataUrl)
            }
            put("message", "已等待 ${sec}s 并完成屏幕 OCR 识别（${shot?.ocrElements?.length() ?: 0} 个文字按钮，见 ocr_elements）。按钮有文字请优先用 phone_tap_text(text) 像素级点击，无文字图标请用 phone_tap(grid_cell)。")
        }
    }

    private suspend fun execTapText(args: JSONObject, summary: String): JSONObject {
        val svc = OmniAccessibilityService.instance
            ?: return noAccessibilityError("phone_tap_text", summary)
        val query = args.optString("text").trim()
        if (query.isEmpty()) return JSONObject().put("ok", false).put("message", "text 参数不能为空")

        // Ensure fresh OCR + baseline screenshot before tapping
        val beforeShot = svc.captureScreenshot(drawCoordGrid = false, runOcr = true)
        val beforeHash = beforeShot?.thumbHash ?: lastThumbHash
        val ocrList = beforeShot?.ocrElements ?: lastOcrElements
        if (beforeShot != null) {
            lastThumbHash = beforeShot.thumbHash
            lastOcrElements = beforeShot.ocrElements
        }

        // 1. Try Android Accessibility tree exact/substring match
        // 2. Try ML Kit Chinese OCR exact/substring match
        val matched = findInOcr(query, ocrList)
            ?: svc.findVisibleNodeByText(query)?.let { Triple(query, it.first, it.second) }

        if (matched == null) {
            log("phone_tap_text", summary, "error", "未在当前画面识别到「$query」")
            return JSONObject().apply {
                put("ok", false)
                put("error", "text_not_found")
                put("ocr_elements", ocrList)
                if (beforeShot != null) put("screenshot_data_url", beforeShot.dataUrl)
                put("message", "当前屏幕未识别到文字「$query」。请查看 ocr_elements 里实际存在的文字重新调用 phone_tap_text，或对无文字图标改用 phone_tap(grid_cell)。")
            }
        }

        val (matchedText, rx, ry) = matched
        val ok = svc.tapNormalized(rx, ry)
        if (ok) delay(1500)
        val fg = svc.getForegroundPackageName()
        val afterShot = svc.captureScreenshot(drawCoordGrid = true, lastTapRx = rx, lastTapRy = ry, runOcr = true)
        val diffPct = OmniAccessibilityService.computeDiffPercent(beforeHash, afterShot?.thumbHash)
        val changed = diffPct >= 1.5f
        if (afterShot != null) {
            lastThumbHash = afterShot.thumbHash
            lastOcrElements = afterShot.ocrElements
        }
        log("phone_tap_text", summary, if (ok) "done" else "error", "match=$matchedText rx=$rx ry=$ry diff=${"%.1f".format(diffPct)}% changed=$changed")
        return JSONObject().apply {
            put("ok", ok)
            put("matched_text", matchedText)
            put("tapped_rx", rx)
            put("tapped_ry", ry)
            put("screen_changed", changed)
            put("diff_percent", (diffPct * 10).toInt() / 10.0)
            put("foreground_package", fg)
            if (afterShot != null) {
                put("orientation", afterShot.orientation)
                put("ocr_elements", afterShot.ocrElements)
                put("screenshot_data_url", afterShot.dataUrl)
            }
            put(
                "message",
                if (!ok) "点击手势被中断"
                else if (changed) "已精准点击「$matchedText」并检测到界面已切换（变化率 ${"%.1f".format(diffPct)}%）。已附带新画面与 ocr_elements，请立刻执行下一步！"
                else "已点击「$matchedText」，但画面变化极小（${"%.1f".format(diffPct)}%）。请检查是否需要点其他按钮或关闭按钮，切勿空等！"
            )
        }
    }

    private fun findInOcr(query: String, arr: JSONArray): Triple<String, Float, Float>? {
        val q = query.trim().lowercase().replace(" ", "")
        var partial: Triple<String, Float, Float>? = null
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val raw = o.optString("text").trim()
            val norm = raw.lowercase().replace(" ", "")
            val rx = o.optDouble("rx", -1.0).toFloat()
            val ry = o.optDouble("ry", -1.0).toFloat()
            if (rx < 0f || ry < 0f) continue
            if (norm == q) return Triple(raw, rx, ry)
            if (partial == null && (norm.contains(q) || q.contains(norm))) {
                partial = Triple(raw, rx, ry)
            }
        }
        return partial
    }

    private suspend fun execTap(args: JSONObject, summary: String): JSONObject {
        val svc = OmniAccessibilityService.instance
            ?: return noAccessibilityError("phone_tap", summary)
        val cell = args.optString("grid_cell").trim().uppercase()
        val sub = args.optString("sub", "center").trim().lowercase()
        val resolvedFromCell = parseGridCell(cell, sub)
        val rx = resolvedFromCell?.first ?: args.optDouble("rx", 0.5).toFloat()
        val ry = resolvedFromCell?.second ?: args.optDouble("ry", 0.5).toFloat()
        val beforeHash = lastThumbHash
        val ok = if (resolvedFromCell != null || (args.has("rx") && args.has("ry"))) {
            svc.tapNormalized(rx, ry)
        } else {
            svc.dispatchTap(args.optDouble("x", 540.0).toFloat(), args.optDouble("y", 1000.0).toFloat())
        }
        if (ok) delay(1500)
        val fg = svc.getForegroundPackageName()
        val shot = svc.captureScreenshot(drawCoordGrid = true, lastTapRx = rx, lastTapRy = ry, runOcr = true)
        val diffPct = OmniAccessibilityService.computeDiffPercent(beforeHash, shot?.thumbHash)
        val changed = diffPct >= 1.5f
        if (shot != null) {
            lastThumbHash = shot.thumbHash
            lastOcrElements = shot.ocrElements
        }
        log("phone_tap", summary, if (ok) "done" else "error", "cell=$cell rx=$rx ry=$ry diff=${"%.1f".format(diffPct)}% changed=$changed fg=$fg")
        return JSONObject().apply {
            put("ok", ok)
            if (cell.isNotEmpty()) put("grid_cell", cell)
            put("tapped_rx", rx)
            put("tapped_ry", ry)
            put("screen_changed", changed)
            put("diff_percent", (diffPct * 10).toInt() / 10.0)
            put("foreground_package", fg)
            if (shot != null) {
                put("orientation", shot.orientation)
                put("ocr_elements", shot.ocrElements)
                put("screenshot_data_url", shot.dataUrl)
            }
            put(
                "message",
                if (!ok) "点击手势被中断"
                else if (changed) "已点击(${if (cell.isNotEmpty()) "格子 $cell" else "rx=$rx,ry=$ry"})，画面已变化（${"%.1f".format(diffPct)}%）。已附带最新截屏和 ocr_elements，请立刻继续下一步！"
                else "⚠️ 警告：点击(${if (cell.isNotEmpty()) "格子 $cell" else "rx=$rx,ry=$ry"})后画面几乎没有变化（变化率 ${"%.1f".format(diffPct)}%），说明没有点中有效按钮！绝对不要再 phone_wait 等待，请改用 phone_tap_text 点击 ocr_elements 中的按钮文字，或看红圈偏差改点邻近格子！"
            )
        }
    }

    private fun parseGridCell(cell: String, sub: String): Pair<Float, Float>? {
        if (cell.length < 2) return null
        val colChar = cell[0]
        if (colChar !in 'A'..'J') return null
        val rowNum = cell.substring(1).toIntOrNull() ?: return null
        if (rowNum !in 0..9) return null
        val baseX = (colChar - 'A' + 0.5f) / 10f
        val baseY = (rowNum + 0.5f) / 10f
        val (dx, dy) = when (sub) {
            "top", "up" -> 0f to -0.03f
            "bottom", "down" -> 0f to 0.03f
            "left" -> -0.03f to 0f
            "right" -> 0.03f to 0f
            "tl", "top_left" -> -0.03f to -0.03f
            "tr", "top_right" -> 0.03f to -0.03f
            "bl", "bottom_left" -> -0.03f to 0.03f
            "br", "bottom_right" -> 0.03f to 0.03f
            else -> 0f to 0f
        }
        return (baseX + dx).coerceIn(0.01f, 0.99f) to (baseY + dy).coerceIn(0.01f, 0.99f)
    }

    private suspend fun execSwipe(args: JSONObject, summary: String): JSONObject {
        val svc = OmniAccessibilityService.instance
            ?: return noAccessibilityError("phone_swipe", summary)
        val dir = args.optString("direction", "up")
        val dist = args.optDouble("distance_ratio", 0.48).toFloat()
        val ok = svc.swipeDirection(dir, dist)
        if (ok) delay(900)
        val shot = svc.captureScreenshot(drawCoordGrid = true)
        log("phone_swipe", summary, if (ok) "done" else "error")
        return JSONObject().apply {
            put("ok", ok)
            if (shot != null) put("screenshot_data_url", shot.dataUrl)
            put("message", if (ok) "已向 $dir 滑动并附带滑动后的最新截屏" else "滑动失败")
        }
    }

    private fun execInputText(text: String, summary: String): JSONObject {
        val svc = OmniAccessibilityService.instance
            ?: return noAccessibilityError("phone_input_text", summary)
        val ok = svc.inputTextIntoFocusedField(text)
        if (!ok) {
            // Fallback: copy to clipboard so user can paste
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("OmniLive", text))
            log("phone_input_text", summary, "done", "未找到焦点输入框，已复制到剪贴板")
            return JSONObject().put("ok", true).put("message", "当前未检测到聚焦的输入框，已将文字复制到剪贴板方便粘贴。")
        }
        log("phone_input_text", summary, "done")
        return JSONObject().put("ok", true).put("message", "已输入文字：$text")
    }

    private suspend fun execGetScreen(summary: String): JSONObject {
        val svc = OmniAccessibilityService.instance
            ?: return noAccessibilityError("phone_get_screen", summary)
        val (w, h) = svc.getScreenMetrics()
        val fg = svc.getForegroundPackageName()
        val elements = svc.dumpVisibleUiElements(40)
        val shot = svc.captureScreenshot(drawCoordGrid = true, runOcr = true)
        if (shot != null) {
            lastThumbHash = shot.thumbHash
            lastOcrElements = shot.ocrElements
        }
        val orient = shot?.orientation ?: if (w > h) "landscape" else "portrait"
        log("phone_get_screen", summary, "done", "fg=$fg orient=$orient 控件=${elements.length()} ocr=${shot?.ocrElements?.length() ?: 0}")
        val hint = "已截取最新屏幕（$orient）并完成中文 OCR 识别（共 ${shot?.ocrElements?.length() ?: 0} 个文字项，见 ocr_elements）。点击带文字按钮请优先调用 phone_tap_text(text) 像素级命中，点击无文字图标（如关闭叉号 X）请调用 phone_tap(grid_cell)。"
        return JSONObject().apply {
            put("ok", true)
            put("foreground_package", fg)
            put("orientation", orient)
            put("screen_width", shot?.width ?: w)
            put("screen_height", shot?.height ?: h)
            put("ui_elements", elements)
            if (shot != null) {
                put("ocr_elements", shot.ocrElements)
                put("screenshot_data_url", shot.dataUrl)
            }
            put("message", hint)
        }
    }

    private fun noAccessibilityError(tool: String, summary: String): JSONObject {
        log(tool, summary, "error", "未开启无障碍服务")
        return JSONObject().apply {
            put("ok", false)
            put("error", "accessibility_not_enabled")
            put("message", "尚未开启「OmniLive AI 手机操控服务」无障碍权限。请提醒用户点击右上角操控按钮前往系统无障碍设置中开启。")
        }
    }

    companion object {
        private data class ToolSpec(
            val name: String,
            val desc: String,
            val params: JSONObject,
            val mossExecMode: String,
            val readOnly: Boolean
        )

        private fun canonicalSpecs(): List<ToolSpec> = listOf(
            ToolSpec(
                "phone_status",
                "获取当前 Android 手机型号、电量及无障碍操控权限是否已开启。",
                JSONObject().put("type", "object").put("properties", JSONObject()),
                "sync", true
            ),
            ToolSpec(
                "phone_get_screen",
                "截取带 10x10 棋盘格子编号（列 A~J、行 0~9，即 A0~J9）的手机当前屏幕画面，并读取前台应用名与可见控件。请直接读出目标按钮所在的格子编号（如 E7、G2、I1）传给 phone_tap(grid_cell)。",
                JSONObject().put("type", "object").put("properties", JSONObject()),
                "async_query", true
            ),
            ToolSpec(
                "phone_wait",
                "等待指定秒数（1~8秒）并自动回传最新棋盘网格截屏，用于等待游戏加载或动画完成。",
                JSONObject().put("type", "object").put("properties", JSONObject()
                    .put("seconds", JSONObject().put("type", "number").put("description", "等待秒数，1 到 8"))
                ).put("required", JSONArray().put("seconds")),
                "async_query", true
            ),
            ToolSpec(
                "phone_tap_text",
                "【最推荐！像素级精准】按屏幕上的中文/英文按钮文字精准点击（底层用本地 OCR + 无障碍双重定位，完美适配 3D 游戏如王者荣耀中的「开始游戏」「确定」「活动」「一键领取」「领取」「邮件」「跳过」等所有带文字按钮），点击后自动返回是否生效(screen_changed)和最新截屏！",
                JSONObject().put("type", "object").put("properties", JSONObject()
                    .put("text", JSONObject().put("type", "string").put("description", "屏幕上看到的按钮文字，例如 开始游戏、确定、活动、领取、一键领取"))
                ).put("required", JSONArray().put("text")),
                "async_effect", false
            ),
            ToolSpec(
                "phone_tap",
                "按棋盘格编号点击无文字的图形图标（如弹窗右上角 X 关闭按钮、红点图标等）。直接传截图上格子编号 grid_cell（A0~J9）。有文字的按钮请优先使用 phone_tap_text！",
                JSONObject().put("type", "object").put("properties", JSONObject()
                    .put("grid_cell", JSONObject().put("type", "string").put("description", "优先填写！截图棋盘格编号，列A~J、行0~9，例如 E7、G2、I1"))
                    .put("sub", JSONObject().put("type", "string").put("description", "可选微调格子内位置：center/top/bottom/left/right/tl/tr/bl/br"))
                    .put("rx", JSONObject().put("type", "number").put("description", "备用水平比例 0~1（填了 grid_cell 时可不填）"))
                    .put("ry", JSONObject().put("type", "number").put("description", "备用垂直比例 0~1（填了 grid_cell 时可不填）"))
                    .put("reason", JSONObject().put("type", "string").put("description", "要点击的按钮名称，如 开始游戏、关闭弹窗、活动、领取"))
                ).put("required", JSONArray().put("grid_cell")),
                "async_effect", false
            ),
            ToolSpec(
                "phone_swipe",
                "在手机屏幕上滑动（up 上滑翻页、down 下拉、left 左滑、right 右滑）。",
                JSONObject().put("type", "object").put("properties", JSONObject()
                    .put("direction", JSONObject().put("type", "string").put("enum", JSONArray().put("up").put("down").put("left").put("right")))
                    .put("distance_ratio", JSONObject().put("type", "number"))
                ).put("required", JSONArray().put("direction")),
                "sync", false
            ),
            ToolSpec(
                "phone_key",
                "按下手机系统键：back 返回、home 主屏、recents 多任务、notifications 通知栏、volume_up 音量加、volume_down 音量减。",
                JSONObject().put("type", "object").put("properties", JSONObject()
                    .put("key", JSONObject().put("type", "string").put("enum", JSONArray()
                        .put("back").put("home").put("recents").put("notifications").put("volume_up").put("volume_down")))
                ).put("required", JSONArray().put("key")),
                "sync", false
            ),
            ToolSpec(
                "phone_input_text",
                "在手机当前聚焦的输入框中输入中英文文字。",
                JSONObject().put("type", "object").put("properties", JSONObject()
                    .put("text", JSONObject().put("type", "string"))
                ).put("required", JSONArray().put("text")),
                "async_effect", false
            ),
            ToolSpec(
                "phone_open_app",
                "打开手机上的指定应用或游戏，如王者荣耀、王者营地、微信、支付宝、抖音、小红书、淘宝、美团、高德地图、B站、设置、网易云音乐等。",
                JSONObject().put("type", "object").put("properties", JSONObject()
                    .put("app_name", JSONObject().put("type", "string"))
                ).put("required", JSONArray().put("app_name")),
                "async_effect", false
            ),
            ToolSpec(
                "phone_open_url",
                "在手机上打开网址或系统链接（如 https://...、tel:10086、sms:）。",
                JSONObject().put("type", "object").put("properties", JSONObject()
                    .put("url", JSONObject().put("type", "string"))
                ).put("required", JSONArray().put("url")),
                "async_effect", false
            ),
            ToolSpec(
                "phone_copy_text",
                "复制文字到手机剪贴板。",
                JSONObject().put("type", "object").put("properties", JSONObject()
                    .put("text", JSONObject().put("type", "string"))
                ).put("required", JSONArray().put("text")),
                "sync", false
            )
        )

        fun mossToolsJson(): JSONArray = JSONArray().apply {
            for (t in canonicalSpecs()) {
                put(JSONObject().apply {
                    put("type", "function")
                    put("name", t.name)
                    put("description", t.desc)
                    put("parameters", t.params)
                    put("execution_mode", t.mossExecMode)
                    put("read_only", t.readOnly)
                })
            }
        }

        fun openAiToolsJson(): JSONArray = JSONArray().apply {
            for (t in canonicalSpecs()) {
                put(JSONObject().apply {
                    put("type", "function")
                    put("name", t.name)
                    put("description", t.desc)
                    put("parameters", t.params)
                })
            }
        }

        fun geminiToolsJson(): JSONArray = JSONArray().put(
            JSONObject().put("functionDeclarations", JSONArray().apply {
                for (t in canonicalSpecs()) {
                    put(JSONObject().apply {
                        put("name", t.name)
                        put("description", t.desc)
                        put("parameters", t.params)
                    })
                }
            })
        )
    }
}
