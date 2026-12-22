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
import kotlin.math.abs
import kotlin.math.hypot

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

data class TextMatchCandidate(
    val text: String,
    val rx: Float,
    val ry: Float,
    val score: Int
)

/**
 * High-Precision On-Device Android Phone Controller:
 * - Tier 1: phone_tap_text(text, near?, position?, index?) — element-split Chinese OCR + A11y tree + fuzzy fallback
 * - Tier 2: phone_tap_id(id) — Set-of-Mark (#1..#N) exact bounding-box center click (incl. icon-only buttons & red dots)
 * - Tier 3: phone_zoom(corner/grid_cell) + phone_tap(zoom_cell="Z1..Z36") — 3x Native-Res Sniper Zoom (±20px precision!)
 * - Auto Miss Recovery: when a tap does not change the page (verified via OCR-overlap + pixel-diff),
 *   automatically crops and returns a 3x magnified Z1..Z36 sniper view centered on the red crosshair!
 */
class PhoneAgentController(
    private val context: Context,
    private val configStore: AppConfigStore,
    private val uiBridge: PhoneControlUiBridge
) {
    private val pendingConfirmations = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    private val execMutex = Mutex()

    @Volatile private var lastThumbHash: IntArray? = null
    @Volatile private var lastOcrTokens: List<OcrToken> = emptyList()
    @Volatile private var lastOcrElements: JSONArray = JSONArray()
    @Volatile private var lastMarks: List<ScreenMark> = emptyList()
    @Volatile private var lastGridCols: Int = 16
    @Volatile private var lastGridRows: Int = 8
    @Volatile private var activeZoomRegion: ZoomRegion? = null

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

    private val lowRiskTools = setOf(
        "phone_status",
        "phone_get_screen",
        "phone_zoom",
        "phone_wait",
        "phone_swipe",
        "phone_copy_text"
    )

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
        "phone_get_screen" -> "截屏并标注可点目标编号"
        "phone_zoom" -> {
            val corner = args.optString("corner").trim()
            val cell = args.optString("grid_cell").trim().uppercase()
            val reason = args.optString("reason").trim()
            val where = corner.ifEmpty { cell.ifEmpty { "目标区域" } }
            if (reason.isNotEmpty()) "3倍放大瞄准「$reason」($where)" else "3倍放大瞄准区域($where)"
        }
        "phone_wait" -> "等待 ${args.optDouble("seconds", 3.0).toInt().coerceIn(1, 8)} 秒加载"
        "phone_tap_text" -> "精准点击文字「${args.optString("text")}」"
        "phone_tap_id" -> {
            val id = args.optInt("id", -1)
            val reason = args.optString("reason").trim()
            if (reason.isNotEmpty()) "精准点击编号 #$id「$reason」" else "精准点击编号 #$id"
        }
        "phone_tap" -> {
            val zCell = args.optString("zoom_cell").trim().uppercase()
            val cell = args.optString("grid_cell").trim().uppercase()
            val reason = args.optString("reason").trim()
            when {
                zCell.isNotEmpty() -> if (reason.isNotEmpty()) "狙击点击 $zCell「$reason」" else "狙击点击 $zCell"
                cell.isNotEmpty() -> if (reason.isNotEmpty()) "点击格子 $cell「$reason」" else "点击格子 $cell"
                else -> {
                    val rx = args.optDouble("rx", 0.5)
                    val ry = args.optDouble("ry", 0.5)
                    if (reason.isNotEmpty()) "点击「$reason」(${(rx * 100).toInt()}%, ${(ry * 100).toInt()}%)"
                    else "点击屏幕位置 (${(rx * 100).toInt()}%, ${(ry * 100).toInt()}%)"
                }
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

    private fun updateScreenState(shot: CapturedScreen) {
        lastThumbHash = shot.thumbHash
        lastOcrTokens = shot.ocrTokens
        lastOcrElements = shot.ocrElements
        lastMarks = shot.marks
        lastGridCols = shot.gridCols
        lastGridRows = shot.gridRows
    }

    private fun gridRangeHint(cols: Int, rows: Int): String =
        "A1~${'A' + (cols - 1)}$rows（${cols}列×${rows}行）"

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
                "phone_tap_id" -> execTapId(args, summary)
                "phone_zoom" -> execZoom(args, summary)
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
        activeZoomRegion = null
        log("phone_open_app", summary, "done", pkg)
        return JSONObject()
            .put("ok", true)
            .put("package", pkg)
            .put("message", "已启动 $raw ($pkg)。若为大型应用或游戏，请先调用 phone_wait 等待加载，再根据截图上的编号 #1..#N 或文字继续操作。")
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
        activeZoomRegion = null
        log("phone_key", summary, if (ok) "done" else "error")
        return JSONObject().put("ok", ok).put("message", if (ok) "已按下 $k" else "按键执行失败")
    }

    private suspend fun execWait(args: JSONObject, summary: String): JSONObject {
        val sec = args.optDouble("seconds", 4.0).coerceIn(1.0, 8.0)
        delay((sec * 1000).toLong())
        val svc = OmniAccessibilityService.instance
        val fg = svc?.getForegroundPackageName().orEmpty()
        val shot = svc?.captureScreenshot(drawOverlay = true, runOcr = true, includeMarks = true)
        activeZoomRegion = null
        if (shot != null) updateScreenState(shot)
        log("phone_wait", summary, "done", "fg=$fg ocr=${shot?.ocrTokens?.size ?: 0} marks=${shot?.marks?.size ?: 0}")
        val range = shot?.let { gridRangeHint(it.gridCols, it.gridRows) } ?: "A1~P8"
        return JSONObject().apply {
            put("ok", true)
            put("waited_seconds", sec)
            put("foreground_package", fg)
            if (shot != null) {
                put("orientation", shot.orientation)
                put("grid_range", range)
                put("marks", shot.marksJson)
                put("ocr_elements", shot.ocrElements)
                put("screenshot_data_url", shot.dataUrl)
                put("screenshot_caption", fullScreenCaption(shot))
            }
            put("message", "已等待 ${sec}s 并标注了 ${shot?.marks?.size ?: 0} 个可点编号（#1..#${shot?.marks?.size ?: 0}）。有文字按钮用 phone_tap_text，有编号图标用 phone_tap_id(id)，无编号小图标请先 phone_zoom 放大瞄准！")
        }
    }

    /**
     * Tier-1 Pinpoint Tap by Text:
     * Element-split Chinese OCR + Accessibility tree + multi-occurrence disambiguation (near / position / index)
     * + smart page-change verification + auto 3x sniper-zoom recovery if missed!
     */
    private suspend fun execTapText(args: JSONObject, summary: String): JSONObject {
        val svc = OmniAccessibilityService.instance
            ?: return noAccessibilityError("phone_tap_text", summary)
        val query = args.optString("text").trim()
        if (query.isEmpty()) return JSONObject().put("ok", false).put("message", "text 参数不能为空")
        val near = args.optString("near").trim()
        val position = args.optString("position").trim().lowercase()
        val index = args.optInt("index", 1).coerceAtLeast(1)

        val fgBefore = svc.getForegroundPackageName()
        val beforeShot = svc.captureScreenshot(drawOverlay = false, runOcr = true, includeMarks = true)
        val beforeHash = beforeShot?.thumbHash ?: lastThumbHash
        val beforeOcr = beforeShot?.ocrTokens ?: lastOcrTokens
        val beforeMarks = beforeShot?.marks ?: lastMarks
        if (beforeShot != null) updateScreenState(beforeShot)

        // Build unified candidate list from split OCR + Accessibility marks
        val pool = mutableListOf<Triple<String, Float, Float>>()
        for (t in beforeOcr) pool.add(Triple(t.text, t.rx, t.ry))
        for (m in beforeMarks) {
            if (m.kind == "ui" && !m.label.startsWith("图标")) {
                pool.add(Triple(m.label, m.rx, m.ry))
            }
        }

        val (picked, totalMatches) = selectBestTextCandidate(query, pool, near, position, index)
        if (picked == null) {
            // Re-send annotated screenshot so model immediately sees real labels & marks
            val annotated = svc.captureScreenshot(drawOverlay = true, runOcr = true, includeMarks = true)
            if (annotated != null) updateScreenState(annotated)
            log("phone_tap_text", summary, "error", "未在当前画面识别到「$query」")
            return JSONObject().apply {
                put("ok", false)
                put("error", "text_not_found")
                put("marks", annotated?.marksJson ?: beforeShot?.marksJson ?: JSONArray())
                put("ocr_elements", annotated?.ocrElements ?: beforeShot?.ocrElements ?: lastOcrElements)
                if (annotated != null) {
                    put("screenshot_data_url", annotated.dataUrl)
                    put("screenshot_caption", fullScreenCaption(annotated))
                }
                put("message", "当前屏幕未识别到文字「$query」。请直接查看 marks 编号改用 phone_tap_id(id)，或对无文字图标先调 phone_zoom(corner/grid_cell) 放大瞄准！")
            }
        }

        return performTapAndVerify(
            svc = svc,
            toolName = "phone_tap_text",
            summary = summary,
            rx = picked.rx,
            ry = picked.ry,
            tapDesc = "文字「${picked.text}」",
            beforeHash = beforeHash,
            beforeOcr = beforeOcr,
            fgBefore = fgBefore,
            extraFields = {
                put("matched_text", picked.text)
                if (totalMatches > 1) put("other_matches_count", totalMatches - 1)
            }
        )
    }

    /**
     * Tier-2 Set-of-Mark (#1..#N) Zero-Error Tap:
     * Clicks the exact pixel center of mark #id from the latest annotated screen!
     */
    private suspend fun execTapId(args: JSONObject, summary: String): JSONObject {
        val svc = OmniAccessibilityService.instance
            ?: return noAccessibilityError("phone_tap_id", summary)
        val id = args.optInt("id", -1)
        val mark = lastMarks.firstOrNull { it.id == id }
        if (mark == null) {
            val shot = svc.captureScreenshot(drawOverlay = true, runOcr = true, includeMarks = true)
            if (shot != null) updateScreenState(shot)
            log("phone_tap_id", summary, "error", "编号 #$id 不存在(当前共 ${lastMarks.size} 个)")
            return JSONObject().apply {
                put("ok", false)
                put("error", "mark_not_found")
                put("marks", shot?.marksJson ?: JSONArray())
                if (shot != null) {
                    put("screenshot_data_url", shot.dataUrl)
                    put("screenshot_caption", fullScreenCaption(shot))
                }
                put("message", "当前屏幕没有编号 #$id。已刷新截屏并重新标注 #1..#${lastMarks.size}，请按新编号调用 phone_tap_id。")
            }
        }

        val fgBefore = svc.getForegroundPackageName()
        val beforeShot = svc.captureScreenshot(drawOverlay = false, runOcr = true, includeMarks = false)
        val beforeHash = beforeShot?.thumbHash ?: lastThumbHash
        val beforeOcr = beforeShot?.ocrTokens ?: lastOcrTokens

        return performTapAndVerify(
            svc = svc,
            toolName = "phone_tap_id",
            summary = summary,
            rx = mark.rx,
            ry = mark.ry,
            tapDesc = "编号 #${mark.id}「${mark.label}」",
            beforeHash = beforeHash,
            beforeOcr = beforeOcr,
            fgBefore = fgBefore,
            extraFields = {
                put("mark_id", mark.id)
                put("mark_label", mark.label)
                put("mark_kind", mark.kind)
            }
        )
    }

    /**
     * Tier-3 3x Native-Resolution Sniper Zoom:
     * Crops a crystal-clear ~3x magnified window with a 6x6 sniper grid (Z1..Z36) for tiny icons,
     * avatars, top-right X buttons, and dense game HUDs!
     */
    private suspend fun execZoom(args: JSONObject, summary: String): JSONObject {
        val svc = OmniAccessibilityService.instance
            ?: return noAccessibilityError("phone_zoom", summary)
        val corner = args.optString("corner").trim().lowercase().ifEmpty { null }
        val cell = args.optString("grid_cell").trim().uppercase()
        val (w, h) = svc.getScreenMetrics()
        val isLand = w > h
        val (cols, rows) = OmniAccessibilityService.gridDimensions(isLand)
        val fromCell = if (cell.isNotEmpty()) parseGridCell(cell, "center", cols, rows) else null
        val cx = fromCell?.first ?: args.optDouble("rx", 0.5).toFloat()
        val cy = fromCell?.second ?: args.optDouble("ry", 0.5).toFloat()

        val zoom = svc.captureZoomRegion(cx, cy, corner)
        if (zoom == null) {
            log("phone_zoom", summary, "error", "放大截屏失败")
            return JSONObject().put("ok", false).put("message", "放大截屏失败，请稍后重试。")
        }
        activeZoomRegion = zoom.region
        log("phone_zoom", summary, "done", "corner=${corner ?: cell} ocr=${zoom.ocrTokens.size}")
        return JSONObject().apply {
            put("ok", true)
            put("orientation", zoom.orientation)
            put("zoom_grid", "Z1~Z36 (6x6)")
            put("ocr_elements", zoom.ocrElements)
            put("screenshot_data_url", zoom.dataUrl)
            put(
                "screenshot_caption",
                "这是目标区域的【3倍高清放大狙击图】，已叠加 6×6 精准狙击格 Z1~Z36（每格中心有黄点）。请直接读出你要点的小图标/头像/叉号正中心所在的 Z 编号，立即调用 phone_tap(zoom_cell=\"Z...\") 一击命中！"
            )
            put("message", "已放大 3 倍并叠加 Z1~Z36 狙击格！请看清目标图标中心对应的 Z 编号（例如 Z8、Z14），立刻调用 phone_tap(zoom_cell=\"Z...\") 精准点击。")
        }
    }

    /**
     * Precision Coordinate Tap:
     * Priority: zoom_cell (Z1..Z36, ±20px) -> grid_cell (A1..P8 landscape / A1..H16 portrait) -> rx/ry
     * Always captures a fresh baseline right before tapping, verifies real page change via OCR-overlap,
     * and automatically attaches a 3x Sniper Zoom crop centered on the red crosshair if the tap missed!
     */
    private suspend fun execTap(args: JSONObject, summary: String): JSONObject {
        val svc = OmniAccessibilityService.instance
            ?: return noAccessibilityError("phone_tap", summary)
        val zoomCell = args.optString("zoom_cell").trim().uppercase()
        val cell = args.optString("grid_cell").trim().uppercase()
        val sub = args.optString("sub", "center").trim().lowercase()

        val (w, h) = svc.getScreenMetrics()
        val (defCols, defRows) = OmniAccessibilityService.gridDimensions(w > h)
        val cols = if ((w > h) == (lastGridCols > lastGridRows)) lastGridCols else defCols
        val rows = if ((w > h) == (lastGridCols > lastGridRows)) lastGridRows else defRows

        val resolvedZoom = if (zoomCell.isNotEmpty()) activeZoomRegion?.resolveZoomCell(zoomCell, sub) else null
        if (zoomCell.isNotEmpty() && resolvedZoom == null) {
            log("phone_tap", summary, "error", "无效的 zoom_cell=$zoomCell 或当前无放大区域")
            return JSONObject().put("ok", false).put(
                "message",
                "zoom_cell「$zoomCell」无效或尚未调用 phone_zoom。请先调用 phone_zoom(corner/grid_cell) 获取 Z1~Z36 放大图。"
            )
        }
        val resolvedCell = if (resolvedZoom == null && cell.isNotEmpty()) parseGridCell(cell, sub, cols, rows) else null
        val rx = resolvedZoom?.first ?: resolvedCell?.first ?: args.optDouble("rx", 0.5).toFloat()
        val ry = resolvedZoom?.second ?: resolvedCell?.second ?: args.optDouble("ry", 0.5).toFloat()

        val fgBefore = svc.getForegroundPackageName()
        // ALWAYS take fresh baseline right before tapping so 3D game change detection is never stale!
        val beforeShot = svc.captureScreenshot(drawOverlay = false, runOcr = true, includeMarks = false)
        val beforeHash = beforeShot?.thumbHash ?: lastThumbHash
        val beforeOcr = beforeShot?.ocrTokens ?: lastOcrTokens

        val tapDesc = when {
            resolvedZoom != null -> "狙击格 $zoomCell"
            resolvedCell != null -> "格子 $cell"
            else -> "坐标(${"%.3f".format(rx)}, ${"%.3f".format(ry)})"
        }

        return performTapAndVerify(
            svc = svc,
            toolName = "phone_tap",
            summary = summary,
            rx = rx,
            ry = ry,
            tapDesc = tapDesc,
            beforeHash = beforeHash,
            beforeOcr = beforeOcr,
            fgBefore = fgBefore,
            extraFields = {
                if (zoomCell.isNotEmpty()) put("zoom_cell", zoomCell)
                if (cell.isNotEmpty()) put("grid_cell", cell)
            }
        )
    }

    /**
     * Shared tap + wait + smart OCR/pixel change verification + Automatic 3x Miss-Recovery Sniper Zoom!
     */
    private suspend fun performTapAndVerify(
        svc: OmniAccessibilityService,
        toolName: String,
        summary: String,
        rx: Float,
        ry: Float,
        tapDesc: String,
        beforeHash: IntArray?,
        beforeOcr: List<OcrToken>,
        fgBefore: String,
        extraFields: JSONObject.() -> Unit = {}
    ): JSONObject {
        val ok = svc.tapNormalized(rx, ry)
        if (ok) delay(1350)
        val fgAfter = svc.getForegroundPackageName()

        // Capture full annotated screen AND simultaneously build a 3x native-res sniper crop around (rx, ry)
        // in case verification detects a miss — ZERO extra takeScreenshot() delay!
        val afterShot = svc.captureScreenshot(
            drawOverlay = true,
            lastTapRx = rx,
            lastTapRy = ry,
            runOcr = true,
            includeMarks = true,
            autoZoomCenter = rx to ry
        )
        val change = OmniAccessibilityService.evaluateScreenChange(
            beforeHash = beforeHash,
            afterHash = afterShot?.thumbHash,
            beforeOcr = beforeOcr,
            afterOcr = afterShot?.ocrTokens ?: emptyList(),
            fgBefore = fgBefore,
            fgAfter = fgAfter
        )
        if (afterShot != null) updateScreenState(afterShot)

        val missedAndZoomed = ok && !change.changed && afterShot?.zoomDataUrl != null && afterShot.zoomRegion != null
        if (missedAndZoomed) {
            activeZoomRegion = afterShot!!.zoomRegion
        } else {
            activeZoomRegion = null
        }

        log(
            toolName,
            summary,
            if (ok) "done" else "error",
            "desc=$tapDesc rx=${"%.3f".format(rx)} ry=${"%.3f".format(ry)} diff=${"%.1f".format(change.pixelDiffPct)}% ocrOverlap=${if (change.ocrOverlap >= 0) "${(change.ocrOverlap * 100).toInt()}%" else "n/a"} changed=${change.changed} autoZoom=$missedAndZoomed fg=$fgAfter"
        )

        return JSONObject().apply {
            put("ok", ok)
            extraFields()
            put("tapped_rx", (rx * 1000).toInt() / 1000.0)
            put("tapped_ry", (ry * 1000).toInt() / 1000.0)
            put("screen_changed", change.changed)
            put("diff_percent", (change.pixelDiffPct * 10).toInt() / 10.0)
            if (change.ocrOverlap >= 0f) put("ocr_overlap", (change.ocrOverlap * 100).toInt() / 100.0)
            put("change_reason", change.reason)
            put("foreground_package", fgAfter)
            if (afterShot != null) {
                put("orientation", afterShot.orientation)
                put("grid_range", gridRangeHint(afterShot.gridCols, afterShot.gridRows))
                put("marks", afterShot.marksJson)
                put("ocr_elements", afterShot.ocrElements)
                if (missedAndZoomed) {
                    // Send the crystal-clear 3x Sniper Zoom with red crosshair directly!
                    put("auto_zoom_active", true)
                    put("zoom_grid", "Z1~Z36 (6x6)")
                    put("screenshot_data_url", afterShot.zoomDataUrl)
                    put(
                        "screenshot_caption",
                        "⚠️ 上次点击点偏了！这是以红十字（上次实际落点）为中心的【3倍高清放大狙击图】，已叠加 Z1~Z36 狙击格。请看清目标按钮/图标相对于红十字的准确位置，直接调用 phone_tap(zoom_cell=\"Z...\") 一击修正！若目标不在放大框内，可改用 phone_tap_text 或 phone_tap_id。"
                    )
                } else {
                    put("screenshot_data_url", afterShot.dataUrl)
                    put("screenshot_caption", fullScreenCaption(afterShot))
                }
            }
            put(
                "message",
                when {
                    !ok -> "点击手势被中断"
                    change.changed -> "已点击 $tapDesc，界面已切换（${change.reason}）。已附带新画面及 #1..#${afterShot?.marks?.size ?: 0} 编号标注，请立刻执行下一步！"
                    missedAndZoomed -> "⚠️ 点击 $tapDesc 未触发界面切换（${change.reason}），大概率点偏了！已自动将红十字周围放大 3 倍并标注 Z1~Z36 狙击格：请看清红十字偏了多少，直接调用 phone_tap(zoom_cell=\"Z...\") 精准命中，绝对不要谎称点开了或空等！"
                    else -> "⚠️ 点击 $tapDesc 后画面几乎未变化（${change.reason}）。请改用 phone_tap_text、phone_tap_id 或 phone_zoom 精准修正，不要空等！"
                }
            )
        }
    }

    private suspend fun execSwipe(args: JSONObject, summary: String): JSONObject {
        val svc = OmniAccessibilityService.instance
            ?: return noAccessibilityError("phone_swipe", summary)
        val dir = args.optString("direction", "up")
        val dist = args.optDouble("distance_ratio", 0.48).toFloat()
        val ok = svc.swipeDirection(dir, dist)
        activeZoomRegion = null
        if (ok) delay(900)
        val shot = svc.captureScreenshot(drawOverlay = true, runOcr = true, includeMarks = true)
        if (shot != null) updateScreenState(shot)
        log("phone_swipe", summary, if (ok) "done" else "error")
        return JSONObject().apply {
            put("ok", ok)
            if (shot != null) {
                put("marks", shot.marksJson)
                put("ocr_elements", shot.ocrElements)
                put("screenshot_data_url", shot.dataUrl)
                put("screenshot_caption", fullScreenCaption(shot))
            }
            put("message", if (ok) "已向 $dir 滑动并附带滑动后的标注截屏" else "滑动失败")
        }
    }

    private fun execInputText(text: String, summary: String): JSONObject {
        val svc = OmniAccessibilityService.instance
            ?: return noAccessibilityError("phone_input_text", summary)
        val ok = svc.inputTextIntoFocusedField(text)
        if (!ok) {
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
        val shot = svc.captureScreenshot(drawOverlay = true, runOcr = true, includeMarks = true)
        activeZoomRegion = null
        if (shot != null) updateScreenState(shot)
        val orient = shot?.orientation ?: if (w > h) "landscape" else "portrait"
        val range = shot?.let { gridRangeHint(it.gridCols, it.gridRows) } ?: "A1~P8"
        log("phone_get_screen", summary, "done", "fg=$fg orient=$orient marks=${shot?.marks?.size ?: 0} ocr=${shot?.ocrTokens?.size ?: 0}")
        val hint = "已截取最新屏幕（$orient，网格 $range）并标注 ${shot?.marks?.size ?: 0} 个编号目标（marks）。" +
            "【精准点击规则】1) 带文字按钮用 phone_tap_text(text)；2) 图中已标数字编号的按钮/红点/叉号直接用 phone_tap_id(id)；" +
            "3) 未标号的小图标/头像/小宠物，请先调 phone_zoom(corner 或 grid_cell) 放大 3 倍看 Z1~Z36 再点，绝不点偏！"
        return JSONObject().apply {
            put("ok", true)
            put("foreground_package", fg)
            put("orientation", orient)
            put("grid_range", range)
            put("screen_width", shot?.width ?: w)
            put("screen_height", shot?.height ?: h)
            if (shot != null) {
                put("marks", shot.marksJson)
                put("ocr_elements", shot.ocrElements)
                put("screenshot_data_url", shot.dataUrl)
                put("screenshot_caption", fullScreenCaption(shot))
            }
            put("message", hint)
        }
    }

    private fun fullScreenCaption(shot: CapturedScreen): String {
        val range = gridRangeHint(shot.gridCols, shot.gridRows)
        return "这是刚截取的手机全屏画面（${shot.orientation}，网格 $range，且用数字小标签 1~${shot.marks.size} 标注了识别到的控件/文字/图标框，红十字表示上次点击落点）。" +
            "有文字优先 phone_tap_text；有数字编号直接 phone_tap_id(id)；无编号的小图标/头像/关闭X请先用 phone_zoom 放大 3 倍后再用 phone_tap(zoom_cell) 精准点击！"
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
        /**
         * Parses an aspect-matched grid cell (Landscape: A1..P8 16x8; Portrait: A1..H16 8x16).
         * Gracefully clamps legacy row 0 (e.g. A0) to row 1 so the model never hard-fails on habit.
         */
        fun parseGridCell(
            cell: String,
            sub: String = "center",
            cols: Int = 16,
            rows: Int = 8
        ): Pair<Float, Float>? {
            val clean = cell.trim().uppercase()
            if (clean.length < 2) return null
            val colChar = clean[0]
            val maxColChar = ('A'.code + cols - 1).toChar()
            if (colChar !in 'A'..maxColChar) return null
            val rawRow = clean.substring(1).toIntOrNull() ?: return null
            val rowIdx = when {
                rawRow == 0 -> 0 // backward-compat clamp for legacy A0 habit
                rawRow in 1..rows -> rawRow - 1
                else -> return null
            }
            val colIdx = colChar - 'A'
            val cellW = 1f / cols
            val cellH = 1f / rows
            val (dx, dy) = ZoomRegion.subCellOffset(sub, cellW, cellH)
            val rx = (colIdx + 0.5f) * cellW + dx
            val ry = (rowIdx + 0.5f) * cellH + dy
            return rx.coerceIn(0.005f, 0.995f) to ry.coerceIn(0.005f, 0.995f)
        }

        /**
         * Multi-occurrence, anchor-aware, fuzzy-resilient text matcher for phone_tap_text.
         * Returns Pair(selectedCandidate, totalMatchedCount).
         */
        fun selectBestTextCandidate(
            query: String,
            pool: List<Triple<String, Float, Float>>,
            near: String = "",
            position: String = "",
            index: Int = 1
        ): Pair<TextMatchCandidate?, Int> {
            val q = query.trim().lowercase().replace(" ", "")
            if (q.isEmpty()) return null to 0

            val exact = mutableListOf<TextMatchCandidate>()
            val substr = mutableListOf<TextMatchCandidate>()
            val fuzzy = mutableListOf<TextMatchCandidate>()

            for ((raw, rx, ry) in pool) {
                val norm = raw.trim().lowercase().replace(" ", "")
                if (norm.isEmpty()) continue
                when {
                    norm == q -> exact.add(TextMatchCandidate(raw, rx, ry, 100))
                    norm.contains(q) -> {
                        val lenPenalty = (norm.length - q.length).coerceAtMost(20)
                        substr.add(TextMatchCandidate(raw, rx, ry, 85 - lenPenalty))
                    }
                    q.contains(norm) && norm.length >= 2 -> {
                        substr.add(TextMatchCandidate(raw, rx, ry, 75))
                    }
                    q.length >= 2 && norm.length >= 2 -> {
                        val common = q.count { it in norm }
                        val ratio = common.toFloat() / maxOf(q.length, norm.length).toFloat()
                        if (ratio >= 0.66f) {
                            fuzzy.add(TextMatchCandidate(raw, rx, ry, (ratio * 60).toInt()))
                        }
                    }
                }
            }

            // Deduplicate candidates pointing to essentially the same screen point
            fun dedupe(list: List<TextMatchCandidate>): List<TextMatchCandidate> {
                val out = mutableListOf<TextMatchCandidate>()
                for (c in list.sortedByDescending { it.score }) {
                    if (out.none { hypot((it.rx - c.rx).toDouble(), (it.ry - c.ry).toDouble()) < 0.03 }) {
                        out.add(c)
                    }
                }
                return out
            }

            val candidates = when {
                exact.isNotEmpty() -> dedupe(exact)
                substr.isNotEmpty() -> dedupe(substr)
                fuzzy.isNotEmpty() -> dedupe(fuzzy)
                else -> return null to 0
            }

            if (candidates.size == 1) return candidates[0] to 1

            // 1. Anchor disambiguation via `near` (e.g. text="去领奖", near="战令")
            if (near.isNotBlank()) {
                val nq = near.trim().lowercase().replace(" ", "")
                val anchor = pool.firstOrNull { it.first.trim().lowercase().replace(" ", "") == nq }
                    ?: pool.firstOrNull {
                        val ln = it.first.trim().lowercase().replace(" ", "")
                        ln.contains(nq) || nq.contains(ln)
                    }
                if (anchor != null) {
                    // Weight vertical alignment (same row) strongly for list-row buttons!
                    val bestNear = candidates.minByOrNull { c ->
                        val dx = abs(c.rx - anchor.second)
                        val dy = abs(c.ry - anchor.third)
                        dy * 2.5f + dx
                    }
                    if (bestNear != null) return bestNear to candidates.size
                }
            }

            // 2. Positional disambiguation
            val posPicked = when (position.trim().lowercase()) {
                "top", "up" -> candidates.minByOrNull { it.ry }
                "bottom", "down" -> candidates.maxByOrNull { it.ry }
                "left" -> candidates.minByOrNull { it.rx }
                "right" -> candidates.maxByOrNull { it.rx }
                "top_left", "tl" -> candidates.minByOrNull { it.rx + it.ry }
                "top_right", "tr" -> candidates.minByOrNull { (1f - it.rx) + it.ry }
                "bottom_left", "bl" -> candidates.minByOrNull { it.rx + (1f - it.ry) }
                "bottom_right", "br" -> candidates.minByOrNull { (1f - it.rx) + (1f - it.ry) }
                else -> null
            }
            if (posPicked != null) return posPicked to candidates.size

            // 3. Deterministic reading order (top-to-bottom, left-to-right) + 1-based index
            val ordered = candidates.sortedWith(compareBy<TextMatchCandidate> { (it.ry * 16).toInt() }.thenBy { it.rx })
            val pickIdx = (index - 1).coerceIn(0, ordered.lastIndex)
            return ordered[pickIdx] to ordered.size
        }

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
                "截取手机当前屏幕，叠加精准网格（横屏 A1~P8 / 竖屏 A1~H16）并为所有可点控件、文字按钮和红点/关闭X图标标注数字编号（#1..#N）。请优先使用 phone_tap_text 或 phone_tap_id(id) 零误差点击！",
                JSONObject().put("type", "object").put("properties", JSONObject()),
                "async_query", true
            ),
            ToolSpec(
                "phone_zoom",
                "【小图标/头像/关闭叉号专用！3倍高清放大镜】将屏幕指定角落或格子区域按原生高分辨率放大 3 倍，并叠加 6×6 精准狙击格 Z1~Z36。凡是要点击无文字小图标（如左上角玩家头像、弹窗右上角X叉号、右下角宠物、顶栏小图标），先调 phone_zoom 再调 phone_tap(zoom_cell) 即可零偏差一击命中！",
                JSONObject().put("type", "object").put("properties", JSONObject()
                    .put("corner", JSONObject().put("type", "string").put("description", "优先填写快捷区域：top_left / top_right / bottom_left / bottom_right / top / bottom / left / right / center"))
                    .put("grid_cell", JSONObject().put("type", "string").put("description", "或填全屏网格编号（如 B1、O2、N7），以该格为中心放大 3 倍"))
                    .put("rx", JSONObject().put("type", "number").put("description", "备用中心横坐标 0~1"))
                    .put("ry", JSONObject().put("type", "number").put("description", "备用中心纵坐标 0~1"))
                    .put("reason", JSONObject().put("type", "string").put("description", "要放大瞄准的目标名称，如 左上角头像、关闭叉号、右下角宠物"))
                ),
                "async_query", true
            ),
            ToolSpec(
                "phone_wait",
                "等待指定秒数（1~8秒）并自动回传最新标注截屏（含 #1..#N 编号与文字列表），用于等待游戏或页面加载完成。",
                JSONObject().put("type", "object").put("properties", JSONObject()
                    .put("seconds", JSONObject().put("type", "number").put("description", "等待秒数，1 到 8"))
                ).put("required", JSONArray().put("seconds")),
                "async_query", true
            ),
            ToolSpec(
                "phone_tap_text",
                "【第1推荐·像素级零误差】按屏幕按钮文字精准点击（底层本地拆词 OCR + 无障碍树双引擎，支持多个同名按钮用 near/position/index 区分，如 text='去领奖', near='战令'）。点击后自动校验页面是否真实变化！",
                JSONObject().put("type", "object").put("properties", JSONObject()
                    .put("text", JSONObject().put("type", "string").put("description", "屏幕上看到的按钮文字，例如 开始游戏、确定、活动、领取、收下、一键领取"))
                    .put("near", JSONObject().put("type", "string").put("description", "可选：当屏幕有多个同名按钮时，指定它旁边的参考文字（例如 near='战令' 或 near='邮件'）"))
                    .put("position", JSONObject().put("type", "string").put("description", "可选方位筛选：top/bottom/left/right/top_left/top_right/bottom_left/bottom_right"))
                    .put("index", JSONObject().put("type", "integer").put("description", "可选：多个同名按钮时选第几个（从 1 开始，按从上到下、从左到右）"))
                ).put("required", JSONArray().put("text")),
                "async_effect", false
            ),
            ToolSpec(
                "phone_tap_id",
                "【第2推荐·编号零误差】直接点击截屏上标注的数字编号 #id（涵盖无文字的原生图标按钮、拆词文字按钮、红点图标和关闭X图标），100% 精准命中框中心！",
                JSONObject().put("type", "object").put("properties", JSONObject()
                    .put("id", JSONObject().put("type", "integer").put("description", "截屏上绿色/橙色/红色小标签里的数字编号（如 1、12、24）"))
                    .put("reason", JSONObject().put("type", "string").put("description", "要点击的目标名称"))
                ).put("required", JSONArray().put("id")),
                "async_effect", false
            ),
            ToolSpec(
                "phone_tap",
                "按狙击格 zoom_cell（Z1~Z36，最准！）或全屏网格 grid_cell（横屏 A1~P8 / 竖屏 A1~H16）点击无文字图标。若上次点偏，系统会自动返回 3 倍放大狙击图，直接填 zoom_cell 即可修正命中！",
                JSONObject().put("type", "object").put("properties", JSONObject()
                    .put("zoom_cell", JSONObject().put("type", "string").put("description", "最精准！在 3 倍放大狙击图上看到的格子编号 Z1~Z36（例如 Z8、Z14）"))
                    .put("grid_cell", JSONObject().put("type", "string").put("description", "全屏网格编号（横屏 A1~P8，竖屏 A1~H16，例如 B1、O2）"))
                    .put("sub", JSONObject().put("type", "string").put("description", "可选格内微调：center/top/bottom/left/right/tl/tr/bl/br"))
                    .put("rx", JSONObject().put("type", "number").put("description", "备用水平比例 0~1"))
                    .put("ry", JSONObject().put("type", "number").put("description", "备用垂直比例 0~1"))
                    .put("reason", JSONObject().put("type", "string").put("description", "要点击的目标名称，如 左上角头像、关闭弹窗X、右下角宠物"))
                ),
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
