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
import com.omnilive.app.stage.ScreenAnnotation
import com.omnilive.app.stage.StagePromptRequest
import com.omnilive.app.stage.VoiceIntentParser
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
    val ts: Long = System.currentTimeMillis(),
    val actionId: String = UUID.randomUUID().toString().take(8)
)

interface PhoneControlUiBridge {
    fun isActivityForeground(): Boolean
    fun isMicMuted(): Boolean = false
    fun onConfirmRequested(req: PhoneConfirmRequest)
    fun onActionLogged(record: PhoneActionRecord)
    fun onEmergencyStopTriggered()
    fun onToggleMicFromOverlay(): Boolean = false
    fun onInterruptFromOverlay() {}
    fun onStartLassoFromOverlay() {}
    fun onStageBoardShow(title: String, markdown: String, mode: String) {}
    fun onStageBoardUpdate(title: String?, markdown: String, append: Boolean) {}
    fun onStageBoardClose() {}
    fun onStagePromptRequested(req: StagePromptRequest, onSelected: (String?) -> Unit) {
        onSelected(null)
    }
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
    private val pendingStagePrompts = ConcurrentHashMap<String, Pair<StagePromptRequest, CompletableDeferred<String?>>>()
    private val execMutex = Mutex()
    @Volatile private var activePhoneExecution = false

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
        "phone_copy_text",
        "stage_show_board",
        "stage_update_board",
        "stage_close_board",
        "stage_prompt_user",
        "screen_annotate",
        "screen_clear_annotations"
    )

    private val stageUiOnlyTools = setOf(
        "stage_show_board",
        "stage_update_board",
        "stage_close_board",
        "stage_prompt_user"
    )

    fun hasPendingConfirmation(): Boolean = pendingConfirmations.isNotEmpty()
    fun hasPendingStagePrompt(): Boolean = pendingStagePrompts.isNotEmpty()
    fun isActivelyControllingPhone(): Boolean = activePhoneExecution

    fun resolveConfirmation(requestId: String, approved: Boolean) {
        pendingConfirmations.remove(requestId)?.complete(approved)
    }

    /**
     * Allows hands-free voice confirmation ("允许" / "取消") to resolve the active pending confirmation.
     */
    fun tryResolveConfirmationByVoice(transcript: String): Boolean? {
        if (pendingConfirmations.isEmpty()) return null
        val decision = VoiceIntentParser.parseConfirmIntent(transcript) ?: return null
        val key = pendingConfirmations.keys.firstOrNull() ?: return null
        resolveConfirmation(key, decision)
        OmniAccessibilityService.instance?.hideFloatingConfirm()
        return decision
    }

    fun resolveStagePrompt(promptId: String, choice: String?) {
        pendingStagePrompts.remove(promptId)?.second?.complete(choice)
    }

    /**
     * Allows hands-free spoken selection ("选第二个" / option keyword / "取消") on an active Stage Prompt card.
     */
    fun tryResolveStagePromptByVoice(transcript: String): String? {
        val entry = pendingStagePrompts.entries.firstOrNull() ?: return null
        val req = entry.value.first
        if (!req.allowVoice) return null
        val matched = VoiceIntentParser.matchPromptOption(transcript, req.options) ?: return null
        val choice = if (matched == "__CANCEL__") null else matched
        resolveStagePrompt(entry.key, choice)
        OmniAccessibilityService.instance?.hideFloatingStagePrompt()
        return matched
    }

    fun emergencyStop() {
        configStore.phoneControlEnabled = false
        pendingConfirmations.values.forEach { it.complete(false) }
        pendingConfirmations.clear()
        pendingStagePrompts.values.forEach { it.second.complete(null) }
        pendingStagePrompts.clear()
        OmniAccessibilityService.instance?.clearScreenAnnotations()
        OmniAccessibilityService.instance?.hideFloatingStagePrompt()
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
        "phone_scroll_find" -> "滚动查找「${args.optString("text")}」"
        "phone_long_press" -> {
            val reason = args.optString("reason").trim()
            val text = args.optString("text").trim()
            val id = args.optInt("id", -1)
            val label = reason.ifEmpty { text.ifEmpty { if (id > 0) "编号 #$id" else args.optString("grid_cell", "目标") } }
            "长按「$label」"
        }
        "phone_drag" -> {
            val from = args.optString("from_cell").uppercase()
            val to = args.optString("to_cell").uppercase()
            val reason = args.optString("reason").trim()
            if (reason.isNotEmpty()) "拖拽「$reason」($from→$to)" else "拖拽 $from → $to"
        }
        "phone_key" -> "按下系统键：${args.optString("key", "back")}"
        "phone_input_text" -> "输入文字：「${args.optString("text").take(32)}」"
        "phone_open_app" -> "打开应用：${args.optString("app_name")}"
        "phone_open_url" -> "打开链接：${args.optString("url").take(50)}"
        "phone_copy_text" -> "复制到剪贴板：「${args.optString("text").take(28)}」"
        "stage_show_board" -> "展开 AI 白板：「${args.optString("title", "交互白板").take(24)}」"
        "stage_update_board" -> "更新 AI 白板内容"
        "stage_close_board" -> "关闭 AI 白板"
        "stage_prompt_user" -> "发起交互选择：「${args.optString("title", "请选择").take(24)}」"
        "screen_annotate" -> "屏幕上标注指引（${args.optJSONArray("annotations")?.length() ?: 0} 处）"
        "screen_clear_annotations" -> "清除屏幕标注"
        else -> "执行手机操作：$toolName"
    }

    fun clearActionLogs() {
        synchronized(recentActions) { recentActions.clear() }
    }

    private fun log(tool: String, summary: String, status: String, detail: String = "", actionId: String = UUID.randomUUID().toString().take(8)): PhoneActionRecord {
        Log.i("OmniLive", "PhoneAgent [$tool] $status: $summary ${if (detail.isNotBlank()) "($detail)" else ""}")
        val rec = PhoneActionRecord(tool, summary, status, detail, System.currentTimeMillis(), actionId)
        synchronized(recentActions) {
            val existingIdx = recentActions.indexOfFirst { it.actionId == actionId }
            if (existingIdx >= 0) recentActions[existingIdx] = rec else recentActions.add(rec)
            if (recentActions.size > 60) recentActions.removeAt(0)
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

        // Stage Board & Interactive Decision Prompts always work even if physical phone clicking is paused!
        if (toolName in stageUiOnlyTools) {
            return execStageUiTool(toolName, args, summary)
        }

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

        // Hard financial / credential / destructive guardrail — enforces explicit confirmation EVEN in auto_all mode!
        val resolvedMarkLabel = if (toolName == "phone_tap_id" || toolName == "phone_long_press") {
            val id = args.optInt("id", -1)
            lastMarks.firstOrNull { it.id == id }?.label.orEmpty()
        } else ""
        val guard = PhoneSafetyGuard.evaluate(toolName, args, resolvedMarkLabel)

        val needConfirm = guard.requiresForceConfirm || when (configStore.safetyMode) {
            "confirm_all" -> true
            "auto_all" -> false
            else -> isSensitive(toolName, args)
        }
        if (needConfirm) {
            val reqId = UUID.randomUUID().toString().take(10)
            val deferred = CompletableDeferred<Boolean>()
            pendingConfirmations[reqId] = deferred
            val displaySummary = if (guard.requiresForceConfirm) "${guard.warningMessage}\n$summary" else summary
            val req = PhoneConfirmRequest(reqId, toolName, displaySummary, args.toString())
            val svc = OmniAccessibilityService.instance
            if (!uiBridge.isActivityForeground() && svc != null) {
                svc.showFloatingConfirm(req) { approved, switchAutoAll ->
                    if (switchAutoAll && !guard.requiresForceConfirm) configStore.safetyMode = "auto_all"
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
                val reason = if (guard.requiresForceConfirm) "高危支付/敏感操作硬护栏已拦截并由用户拒绝" else "用户拒绝"
                log(toolName, summary, "denied", reason)
                return JSONObject().put("ok", false).put("error", "user_denied").put("message", "$reason，请跳过该付费/高危操作并告知用户。")
            }
        }

        OmniAccessibilityService.instance?.let { svc ->
            if (!uiBridge.isActivityForeground() || toolName == "phone_open_app") {
                svc.showStatusPill(
                    message = "AI · $summary",
                    micMuted = uiBridge.isMicMuted(),
                    statusDotColor = android.graphics.Color.parseColor("#F59E0B"),
                    onToggleMic = { uiBridge.onToggleMicFromOverlay() },
                    onInterrupt = { uiBridge.onInterruptFromOverlay() },
                    onStartLasso = { uiBridge.onStartLassoFromOverlay() },
                    onEmergencyStop = { uiBridge.onEmergencyStopTriggered() }
                )
            }
        }

        return execMutex.withLock {
            activePhoneExecution = true
            try {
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
                    "phone_scroll_find" -> execScrollFind(args, summary)
                    "phone_long_press" -> execLongPress(args, summary)
                    "phone_drag" -> execDrag(args, summary)
                    "phone_input_text" -> execInputText(args.optString("text"), summary)
                    "phone_get_screen" -> execGetScreen(summary)
                    "phone_wait" -> execWait(args, summary)
                    "screen_annotate" -> execScreenAnnotate(args, summary)
                    "screen_clear_annotations" -> execScreenClearAnnotations(summary)
                    else -> JSONObject().put("ok", false).put("message", "不支持的工具: $toolName")
                }
            } finally {
                activePhoneExecution = false
            }
        }
    }

    private suspend fun execStageUiTool(toolName: String, args: JSONObject, summary: String): JSONObject {
        return when (toolName) {
            "stage_show_board" -> {
                val title = args.optString("title", "AI 实时交互白板").trim().ifEmpty { "AI 实时交互白板" }
                val md = args.optString("markdown", "").ifBlank { args.optString("content", "") }
                val mode = args.optString("mode", "rich")
                uiBridge.onStageBoardShow(title, md, mode)
                log(toolName, summary, "done", "len=${md.length}")
                JSONObject().put("ok", true).put("title", title)
                    .put("message", "交互白板已展示给用户（支持 Markdown/LaTeX公式/Mermaid流程图），你现在可以结合白板内容自然语音讲解。")
            }
            "stage_update_board" -> {
                val title = args.optString("title").takeIf { it.isNotBlank() }
                val md = args.optString("markdown", "").ifBlank { args.optString("content", "") }
                val append = args.optBoolean("append", false)
                uiBridge.onStageBoardUpdate(title, md, append)
                log(toolName, summary, "done", "append=$append len=${md.length}")
                JSONObject().put("ok", true).put("append", append).put("message", "白板内容已实时更新。")
            }
            "stage_close_board" -> {
                uiBridge.onStageBoardClose()
                log(toolName, summary, "done")
                JSONObject().put("ok", true).put("message", "已关闭交互白板。")
            }
            "stage_prompt_user" -> {
                val title = args.optString("title", "请做出选择").trim().ifEmpty { "请做出选择" }
                val msg = args.optString("message", "").trim()
                val arr = args.optJSONArray("options")
                val opts = mutableListOf<String>()
                if (arr != null) {
                    for (i in 0 until arr.length().coerceAtMost(6)) {
                        val s = arr.optString(i).trim()
                        if (s.isNotEmpty()) opts.add(s)
                    }
                }
                if (opts.isEmpty()) {
                    opts.addAll(listOf("确认继续", "取消"))
                }
                val allowVoice = args.optBoolean("allow_voice", true)
                val req = StagePromptRequest(title = title, message = msg, options = opts, allowVoice = allowVoice)
                val deferred = CompletableDeferred<String?>()
                pendingStagePrompts[req.promptId] = req to deferred

                val svc = OmniAccessibilityService.instance
                if (!uiBridge.isActivityForeground() && svc != null) {
                    svc.showFloatingStagePrompt(req) { picked -> resolveStagePrompt(req.promptId, picked) }
                } else {
                    uiBridge.onStagePromptRequested(req) { picked -> resolveStagePrompt(req.promptId, picked) }
                }
                val picked = withTimeoutOrNull(45_000L) { deferred.await() }
                pendingStagePrompts.remove(req.promptId)
                svc?.hideFloatingStagePrompt()
                if (picked == null) {
                    log(toolName, summary, "denied", "用户未选择或关闭卡片")
                    JSONObject().put("ok", false).put("dismissed", true).put("message", "用户关掉了这张选择卡片，没有选择。")
                } else {
                    log(toolName, summary, "done", "选择：$picked")
                    JSONObject().put("ok", true).put("selected", picked).put("message", "用户选择了：「$picked」，请按该选择继续。")
                }
            }
            else -> JSONObject().put("ok", false).put("message", "未知 Stage 工具: $toolName")
        }
    }

    private fun execScreenAnnotate(args: JSONObject, summary: String): JSONObject {
        val svc = OmniAccessibilityService.instance ?: return noAccessibilityError("screen_annotate", summary)
        val parsed = ScreenAnnotation.parseList(args.optJSONArray("annotations"), lastGridCols, lastGridRows)
        if (parsed.isEmpty()) {
            return JSONObject().put("ok", false).put("message", "annotations 参数为空，请至少传入 1 个标注项。")
        }
        val clearPrev = args.optBoolean("clear_previous", true)
        val autoFade = args.optInt("auto_fade_sec", 18).coerceIn(3, 120)
        svc.showScreenAnnotations(parsed, clearPrev, autoFade)
        log("screen_annotate", summary, "done", "count=${parsed.size} fade=${autoFade}s")
        return JSONObject()
            .put("ok", true)
            .put("count", parsed.size)
            .put("message", "已在手机屏幕上绘制 ${parsed.size} 处高亮指引标注（触摸穿透，不遮挡用户点击），请直接边指路边语音讲解。")
    }

    private fun execScreenClearAnnotations(summary: String): JSONObject {
        OmniAccessibilityService.instance?.clearScreenAnnotations()
        log("screen_clear_annotations", summary, "done")
        return JSONObject().put("ok", true).put("message", "已清除屏幕上的全部指引标注。")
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

    /**
     * Automatically scrolls a long list (Settings, WeChat, Taobao, game menus) up to max_scrolls times
     * until target text appears in element-split OCR or Accessibility tree, optionally tapping it immediately!
     * Note: direction="down" means scrolling DOWN the page (finger swipes UP).
     */
    private suspend fun execScrollFind(args: JSONObject, summary: String): JSONObject {
        val svc = OmniAccessibilityService.instance
            ?: return noAccessibilityError("phone_scroll_find", summary)
        val query = args.optString("text").trim()
        if (query.isEmpty()) return JSONObject().put("ok", false).put("message", "text 参数不能为空")
        val scrollDir = args.optString("direction", "down").trim().lowercase()
        val swipeDir = when (scrollDir) {
            "up", "top" -> "down"     // scroll page upward -> finger swipes down
            "left" -> "right"
            "right" -> "left"
            else -> "up"              // scroll page downward -> finger swipes up
        }
        val maxScrolls = args.optInt("max_scrolls", 5).coerceIn(1, 8)
        val tapIfFound = args.optBoolean("tap_if_found", true)
        activeZoomRegion = null

        var scrollsDone = 0
        var lastShot: CapturedScreen? = null
        var prevHash: IntArray? = null

        for (step in 0..maxScrolls) {
            val fgBefore = svc.getForegroundPackageName()
            val shot = svc.captureScreenshot(drawOverlay = false, runOcr = true, includeMarks = true)
            if (shot != null) {
                lastShot = shot
                updateScreenState(shot)
                val pool = mutableListOf<Triple<String, Float, Float>>()
                for (t in shot.ocrTokens) pool.add(Triple(t.text, t.rx, t.ry))
                for (m in shot.marks) {
                    if (m.kind == "ui" && !m.label.startsWith("图标")) pool.add(Triple(m.label, m.rx, m.ry))
                }
                val (picked, _) = selectBestTextCandidate(query, pool)
                if (picked != null) {
                    if (!tapIfFound) {
                        val annotated = svc.captureScreenshot(drawOverlay = true, runOcr = true, includeMarks = true)
                        if (annotated != null) updateScreenState(annotated)
                        log("phone_scroll_find", summary, "done", "scrolls=$scrollsDone match=${picked.text} (仅定位)")
                        return JSONObject().apply {
                            put("ok", true)
                            put("found", true)
                            put("scrolls_used", scrollsDone)
                            put("matched_text", picked.text)
                            put("found_rx", (picked.rx * 1000).toInt() / 1000.0)
                            put("found_ry", (picked.ry * 1000).toInt() / 1000.0)
                            if (annotated != null) {
                                put("marks", annotated.marksJson)
                                put("ocr_elements", annotated.ocrElements)
                                put("screenshot_data_url", annotated.dataUrl)
                                put("screenshot_caption", fullScreenCaption(annotated))
                            }
                            put("message", "滚动 $scrollsDone 次后已找到「${picked.text}」！")
                        }
                    }
                    // Safety check on resolved text before tapping
                    val guard = PhoneSafetyGuard.evaluate("phone_tap_text", JSONObject().put("text", picked.text), picked.text)
                    if (guard.requiresForceConfirm) {
                        log("phone_scroll_find", summary, "blocked", "命中高危词 ${guard.matchedKeyword}")
                        return JSONObject().put("ok", false).put("error", "safety_guard_blocked")
                            .put("message", "${guard.warningMessage} 请改用 phone_tap_text 单独发起确认。")
                    }
                    return performTapAndVerify(
                        svc = svc,
                        toolName = "phone_scroll_find",
                        summary = summary,
                        rx = picked.rx,
                        ry = picked.ry,
                        tapDesc = "滚动${scrollsDone}次后命中「${picked.text}」",
                        beforeHash = shot.thumbHash,
                        beforeOcr = shot.ocrTokens,
                        fgBefore = fgBefore,
                        extraFields = {
                            put("found", true)
                            put("scrolls_used", scrollsDone)
                            put("matched_text", picked.text)
                        }
                    )
                }
                // Stop early if scrolling hit the bottom/top of the list (screen stopped changing)
                if (step > 0 && prevHash != null && OmniAccessibilityService.computeDiffPercent(prevHash, shot.thumbHash) < 1.2f) {
                    break
                }
                prevHash = shot.thumbHash
            }
            if (step < maxScrolls) {
                svc.swipeDirection(swipeDir, 0.52f)
                scrollsDone++
                delay(700)
            }
        }

        val finalShot = svc.captureScreenshot(drawOverlay = true, runOcr = true, includeMarks = true) ?: lastShot
        if (finalShot != null) updateScreenState(finalShot)
        log("phone_scroll_find", summary, "error", "滚动 $scrollsDone 次仍未找到「$query」")
        return JSONObject().apply {
            put("ok", false)
            put("found", false)
            put("scrolls_used", scrollsDone)
            if (finalShot != null) {
                put("marks", finalShot.marksJson)
                put("ocr_elements", finalShot.ocrElements)
                put("screenshot_data_url", finalShot.dataUrl)
                put("screenshot_caption", fullScreenCaption(finalShot))
            }
            put("message", "向 $scrollDir 滚动 $scrollsDone 次后未找到「$query」（可能已到列表尽头或文字表述不同）。请查看当前画面 ocr_elements 尝试近义词或换方向查找。")
        }
    }

    private suspend fun execLongPress(args: JSONObject, summary: String): JSONObject {
        val svc = OmniAccessibilityService.instance
            ?: return noAccessibilityError("phone_long_press", summary)
        val dur = args.optLong("duration_ms", 700L).coerceIn(400L, 2500L)
        val (w, h) = svc.getScreenMetrics()
        val (defCols, defRows) = OmniAccessibilityService.gridDimensions(w > h)
        val cols = if ((w > h) == (lastGridCols > lastGridRows)) lastGridCols else defCols
        val rows = if ((w > h) == (lastGridCols > lastGridRows)) lastGridRows else defRows

        val fgBefore = svc.getForegroundPackageName()
        val beforeShot = svc.captureScreenshot(drawOverlay = false, runOcr = true, includeMarks = true)
        val beforeHash = beforeShot?.thumbHash ?: lastThumbHash
        val beforeOcr = beforeShot?.ocrTokens ?: lastOcrTokens

        val id = args.optInt("id", -1)
        val zoomCell = args.optString("zoom_cell").trim().uppercase()
        val gridCell = args.optString("grid_cell").trim().uppercase()
        val text = args.optString("text").trim()

        val pt: Pair<Float, Float>? = when {
            id > 0 -> lastMarks.firstOrNull { it.id == id }?.let { it.rx to it.ry }
            zoomCell.isNotEmpty() -> activeZoomRegion?.resolveZoomCell(zoomCell)
            text.isNotEmpty() -> {
                val pool = mutableListOf<Triple<String, Float, Float>>()
                beforeOcr.forEach { pool.add(Triple(it.text, it.rx, it.ry)) }
                (beforeShot?.marks ?: lastMarks).filter { it.kind == "ui" && !it.label.startsWith("图标") }
                    .forEach { pool.add(Triple(it.label, it.rx, it.ry)) }
                selectBestTextCandidate(text, pool).first?.let { it.rx to it.ry }
            }
            gridCell.isNotEmpty() -> parseGridCell(gridCell, args.optString("sub", "center"), cols, rows)
            args.has("rx") && args.has("ry") -> args.optDouble("rx").toFloat() to args.optDouble("ry").toFloat()
            else -> null
        }

        if (pt == null) {
            log("phone_long_press", summary, "error", "无法定位长按目标")
            return JSONObject().put("ok", false).put("message", "无法定位长按目标，请提供有效的 id / text / zoom_cell / grid_cell。")
        }

        val ok = svc.longPressNormalized(pt.first, pt.second, dur)
        if (ok) delay(900)
        val fgAfter = svc.getForegroundPackageName()
        val afterShot = svc.captureScreenshot(drawOverlay = true, lastTapRx = pt.first, lastTapRy = pt.second, runOcr = true, includeMarks = true)
        val change = OmniAccessibilityService.evaluateScreenChange(beforeHash, afterShot?.thumbHash, beforeOcr, afterShot?.ocrTokens ?: emptyList(), fgBefore, fgAfter)
        if (afterShot != null) updateScreenState(afterShot)
        log("phone_long_press", summary, if (ok) "done" else "error", "rx=${"%.3f".format(pt.first)} ry=${"%.3f".format(pt.second)} dur=${dur}ms changed=${change.changed}")
        return JSONObject().apply {
            put("ok", ok)
            put("screen_changed", change.changed)
            if (afterShot != null) {
                put("marks", afterShot.marksJson)
                put("ocr_elements", afterShot.ocrElements)
                put("screenshot_data_url", afterShot.dataUrl)
                put("screenshot_caption", fullScreenCaption(afterShot))
            }
            put("message", if (ok) "已长按目标（${dur}ms）并附带最新标注截屏。" else "长按手势被中断")
        }
    }

    private suspend fun execDrag(args: JSONObject, summary: String): JSONObject {
        val svc = OmniAccessibilityService.instance
            ?: return noAccessibilityError("phone_drag", summary)
        val fromCell = args.optString("from_cell").trim().uppercase()
        val toCell = args.optString("to_cell").trim().uppercase()
        val dur = args.optLong("duration_ms", 420L).coerceIn(180L, 1800L)
        val (w, h) = svc.getScreenMetrics()
        val (defCols, defRows) = OmniAccessibilityService.gridDimensions(w > h)
        val cols = if ((w > h) == (lastGridCols > lastGridRows)) lastGridCols else defCols
        val rows = if ((w > h) == (lastGridCols > lastGridRows)) lastGridRows else defRows

        val fromPt = parseGridCell(fromCell, "center", cols, rows)
        val toPt = parseGridCell(toCell, "center", cols, rows)
        if (fromPt == null || toPt == null) {
            log("phone_drag", summary, "error", "无效的格子 from=$fromCell to=$toCell")
            return JSONObject().put("ok", false).put("message", "拖拽起止格子无效（横屏 A1~P8，竖屏 A1~H16）。")
        }
        val ok = svc.dragNormalized(fromPt.first, fromPt.second, toPt.first, toPt.second, dur)
        activeZoomRegion = null
        if (ok) delay(850)
        val shot = svc.captureScreenshot(drawOverlay = true, lastTapRx = toPt.first, lastTapRy = toPt.second, runOcr = true, includeMarks = true)
        if (shot != null) updateScreenState(shot)
        log("phone_drag", summary, if (ok) "done" else "error", "$fromCell->$toCell dur=${dur}ms")
        return JSONObject().apply {
            put("ok", ok)
            if (shot != null) {
                put("marks", shot.marksJson)
                put("ocr_elements", shot.ocrElements)
                put("screenshot_data_url", shot.dataUrl)
                put("screenshot_caption", fullScreenCaption(shot))
            }
            put("message", if (ok) "已将目标从 $fromCell 拖拽至 $toCell 并附带最新截屏。" else "拖拽失败")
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
                "phone_scroll_find",
                "【长列表神器】在设置、微信、商城或活动长页面中自动连续滚动查找指定文字（默认往下翻页 direction='down'），一找到就立刻停止并可直接点击（tap_if_found=true），避免反复手动滑动！",
                JSONObject().put("type", "object").put("properties", JSONObject()
                    .put("text", JSONObject().put("type", "string").put("description", "要查找的菜单项或按钮文字，例如 关于手机、我的设备、电池、蓝牙"))
                    .put("direction", JSONObject().put("type", "string").put("enum", JSONArray().put("down").put("up").put("left").put("right")).put("description", "页面滚动方向：down 向下翻页（默认），up 向上翻页"))
                    .put("max_scrolls", JSONObject().put("type", "integer").put("description", "最多滚动次数（1~8，默认 5）"))
                    .put("tap_if_found", JSONObject().put("type", "boolean").put("description", "找到后是否立即精准点击（默认 true）"))
                ).put("required", JSONArray().put("text")),
                "async_effect", false
            ),
            ToolSpec(
                "phone_long_press",
                "长按屏幕上的按钮、消息气泡或应用图标以呼出快捷菜单（支持传 id、text、zoom_cell 或 grid_cell）。",
                JSONObject().put("type", "object").put("properties", JSONObject()
                    .put("id", JSONObject().put("type", "integer").put("description", "截屏标注的数字编号"))
                    .put("text", JSONObject().put("type", "string").put("description", "目标文字"))
                    .put("zoom_cell", JSONObject().put("type", "string").put("description", "放大图狙击格 Z1~Z36"))
                    .put("grid_cell", JSONObject().put("type", "string").put("description", "全屏网格编号"))
                    .put("duration_ms", JSONObject().put("type", "integer").put("description", "长按时长毫秒（400~2500，默认 700）"))
                    .put("reason", JSONObject().put("type", "string").put("description", "长按目标说明"))
                ),
                "async_effect", false
            ),
            ToolSpec(
                "phone_drag",
                "按全屏网格编号执行精确两点拖拽（用于拖动进度条、亮度滑块、地图平移或排序）。",
                JSONObject().put("type", "object").put("properties", JSONObject()
                    .put("from_cell", JSONObject().put("type", "string").put("description", "起点网格编号（如 C5）"))
                    .put("to_cell", JSONObject().put("type", "string").put("description", "终点网格编号（如 H5）"))
                    .put("duration_ms", JSONObject().put("type", "integer").put("description", "拖拽耗时毫秒（180~1800，默认 420）"))
                    .put("reason", JSONObject().put("type", "string").put("description", "拖拽目的"))
                ).put("required", JSONArray().put("from_cell").put("to_cell")),
                "async_effect", false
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
            ),
            // === OmniLive v3.0.0 Mossdive Stage & Bidirectional Visual Teaching Tools ===
            ToolSpec(
                "stage_show_board",
                "【富媒体交互白板】当需要讲题、推导数学公式（支持 LaTeX \$...\$ 与 \$\$...\$\$）、画架构/流程图（支持 ```mermaid 代码块）、写代码、做比价表格或结构化行程/总结时，主动调用此工具弹出精美暗黑交互白板，边展示边用语音讲解！",
                JSONObject().put("type", "object").put("properties", JSONObject()
                    .put("title", JSONObject().put("type", "string").put("description", "白板顶部简洁标题，例如「欧拉公式推导」或「三日旅行行程表」"))
                    .put("markdown", JSONObject().put("type", "string").put("description", "支持 GFM Markdown、表格、代码块、LaTeX 公式与 ```mermaid 流程图"))
                    .put("mode", JSONObject().put("type", "string").put("description", "可选：rich（默认）/ math / diagram / code"))
                ).put("required", JSONArray().put("title").put("markdown")),
                "sync", true
            ),
            ToolSpec(
                "stage_update_board",
                "实时更新或追加当前已打开的 AI 交互白板内容（适合边讲边逐步追加推导步骤、公式或图表）。",
                JSONObject().put("type", "object").put("properties", JSONObject()
                    .put("title", JSONObject().put("type", "string").put("description", "可选新标题"))
                    .put("markdown", JSONObject().put("type", "string").put("description", "新的 Markdown / LaTeX / Mermaid 内容"))
                    .put("append", JSONObject().put("type", "boolean").put("description", "true 追加到白板末尾，false 整体替换"))
                ).put("required", JSONArray().put("markdown")),
                "sync", true
            ),
            ToolSpec(
                "stage_close_board",
                "当讲解结束或用户说关掉白板时，关闭当前 AI 交互白板。",
                JSONObject().put("type", "object").put("properties", JSONObject()),
                "sync", true
            ),
            ToolSpec(
                "stage_prompt_user",
                "【交互式决策卡片】当任务有多个明确方案需要用户拍板（例如选择哪个套餐、确认发给哪位联系人、选择解题思路）时，弹出精美选项卡片让用户点选或直接口头回答，并返回用户的最终选择。",
                JSONObject().put("type", "object").put("properties", JSONObject()
                    .put("title", JSONObject().put("type", "string").put("description", "卡片主标题问题"))
                    .put("message", JSONObject().put("type", "string").put("description", "可选补充说明"))
                    .put("options", JSONObject().put("type", "array").put("items", JSONObject().put("type", "string")).put("description", "2~6 个清晰简短的选项文案"))
                    .put("allow_voice", JSONObject().put("type", "boolean").put("description", "是否支持用户口头说出选项（默认 true）"))
                ).put("required", JSONArray().put("title").put("options")),
                "async_query", true
            ),
            ToolSpec(
                "screen_annotate",
                "【AI 屏幕指路画板（只画不点）】当你教用户自己操作手机、讲解屏幕内容或指出某个按钮位置时，直接在当前屏幕上绘制触摸穿透的霓虹高亮框（box）、圆圈（circle）、指向箭头（arrow）、文字气泡（label）或聚光灯遮罩（spotlight）！",
                JSONObject().put("type", "object").put("properties", JSONObject()
                    .put("annotations", JSONObject().put("type", "array").put("items", JSONObject().put("type", "object").put("properties", JSONObject()
                        .put("kind", JSONObject().put("type", "string").put("enum", JSONArray().put("box").put("circle").put("arrow").put("label").put("spotlight")))
                        .put("rx", JSONObject().put("type", "number").put("description", "中心水平归一化坐标 0~1"))
                        .put("ry", JSONObject().put("type", "number").put("description", "中心垂直归一化坐标 0~1"))
                        .put("grid_cell", JSONObject().put("type", "string").put("description", "可选：用全屏网格编号如 C5 代替 rx/ry"))
                        .put("width", JSONObject().put("type", "number").put("description", "框宽比例 0.04~0.95"))
                        .put("height", JSONObject().put("type", "number").put("description", "框高比例 0.03~0.95"))
                        .put("to_rx", JSONObject().put("type", "number").put("description", "箭头终点水平坐标 0~1"))
                        .put("to_ry", JSONObject().put("type", "number").put("description", "箭头终点垂直坐标 0~1"))
                        .put("text", JSONObject().put("type", "string").put("description", "高亮气泡提示文案"))
                        .put("color", JSONObject().put("type", "string").put("description", "颜色：cyan/green/amber/red/purple 或 #RRGGBB"))
                    )))
                    .put("clear_previous", JSONObject().put("type", "boolean").put("description", "是否先清除旧标注（默认 true）"))
                    .put("auto_fade_sec", JSONObject().put("type", "integer").put("description", "自动淡出秒数（默认 18）"))
                ).put("required", JSONArray().put("annotations")),
                "sync", true
            ),
            ToolSpec(
                "screen_clear_annotations",
                "立即清除手机屏幕上的所有 AI 指路标注框与箭头。",
                JSONObject().put("type", "object").put("properties", JSONObject()),
                "sync", true
            )
        )

        private fun filteredSpecs(includePhoneTools: Boolean): List<ToolSpec> =
            if (includePhoneTools) canonicalSpecs()
            else canonicalSpecs().filter { it.name.startsWith("stage_") }

        fun mossToolsJson(includePhoneTools: Boolean = true): JSONArray = JSONArray().apply {
            for (t in filteredSpecs(includePhoneTools)) {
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

        fun openAiToolsJson(includePhoneTools: Boolean = true): JSONArray = JSONArray().apply {
            for (t in filteredSpecs(includePhoneTools)) {
                put(JSONObject().apply {
                    put("type", "function")
                    put("name", t.name)
                    put("description", t.desc)
                    put("parameters", t.params)
                })
            }
        }

        fun geminiToolsJson(includePhoneTools: Boolean = true): JSONArray = JSONArray().put(
            JSONObject().put("functionDeclarations", JSONArray().apply {
                for (t in filteredSpecs(includePhoneTools)) {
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
