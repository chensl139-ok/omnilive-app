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
import com.omnilive.app.model.AppConfigStore
import kotlinx.coroutines.CompletableDeferred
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
    fun onConfirmRequested(req: PhoneConfirmRequest)
    fun onActionLogged(record: PhoneActionRecord)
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
        "youtube" to "com.google.android.youtube",
        "spotify" to "com.spotify.music"
    )

    private val lowRiskTools = setOf("phone_status", "phone_get_screen", "phone_swipe", "phone_copy_text")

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
        "phone_get_screen" -> "截取手机屏幕并读取可见控件"
        "phone_tap" -> {
            val rx = args.optDouble("rx", 0.5)
            val ry = args.optDouble("ry", 0.5)
            "点击屏幕位置 (${(rx * 100).toInt()}%, ${(ry * 100).toInt()}%)"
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
            uiBridge.onConfirmRequested(PhoneConfirmRequest(reqId, toolName, summary, args.toString()))
            val approved = withTimeoutOrNull(25_000L) { deferred.await() }
            pendingConfirmations.remove(reqId)
            if (approved == null) {
                log(toolName, summary, "timeout", "等待确认超时")
                return JSONObject().put("ok", false).put("error", "timeout").put("message", "用户 25 秒内未确认，已取消。")
            }
            if (!approved) {
                log(toolName, summary, "denied", "用户拒绝")
                return JSONObject().put("ok", false).put("error", "user_denied").put("message", "用户拒绝了本次操作。")
            }
        }

        return when (toolName) {
            "phone_open_app" -> execOpenApp(args.optString("app_name"), summary)
            "phone_open_url" -> execOpenUrl(args.optString("url"), summary)
            "phone_copy_text" -> execCopyText(args.optString("text"), summary)
            "phone_key" -> execKey(args.optString("key"), summary)
            "phone_tap" -> execTap(args, summary)
            "phone_swipe" -> execSwipe(args, summary)
            "phone_input_text" -> execInputText(args.optString("text"), summary)
            "phone_get_screen" -> execGetScreen(summary)
            else -> JSONObject().put("ok", false).put("message", "不支持的工具: $toolName")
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
        context.startActivity(launch)
        log("phone_open_app", summary, "done", pkg)
        return JSONObject().put("ok", true).put("package", pkg).put("message", "已打开 $raw")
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

    private suspend fun execTap(args: JSONObject, summary: String): JSONObject {
        val svc = OmniAccessibilityService.instance
            ?: return noAccessibilityError("phone_tap", summary)
        val ok = if (args.has("rx") && args.has("ry")) {
            svc.tapNormalized(args.optDouble("rx", 0.5).toFloat(), args.optDouble("ry", 0.5).toFloat())
        } else {
            svc.dispatchTap(args.optDouble("x", 540.0).toFloat(), args.optDouble("y", 1000.0).toFloat())
        }
        log("phone_tap", summary, if (ok) "done" else "error")
        return JSONObject().put("ok", ok).put("message", if (ok) "已完成点击" else "点击手势被中断")
    }

    private suspend fun execSwipe(args: JSONObject, summary: String): JSONObject {
        val svc = OmniAccessibilityService.instance
            ?: return noAccessibilityError("phone_swipe", summary)
        val dir = args.optString("direction", "up")
        val dist = args.optDouble("distance_ratio", 0.48).toFloat()
        val ok = svc.swipeDirection(dir, dist)
        log("phone_swipe", summary, if (ok) "done" else "error")
        return JSONObject().put("ok", ok).put("message", if (ok) "已向 $dir 滑动" else "滑动失败")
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
        val elements = svc.dumpVisibleUiElements(35)
        val screenshot = svc.captureScreenshotDataUrl()
        log("phone_get_screen", summary, "done", "控件=${elements.length()}")
        return JSONObject().apply {
            put("ok", true)
            put("screen_width", w)
            put("screen_height", h)
            put("ui_elements", elements)
            if (screenshot != null) put("screenshot_data_url", screenshot)
            put("message", "已读取当前屏幕，共识别 ${elements.length()} 个可见文本/按钮。")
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
                "读取手机当前屏幕截图与所有可见按钮的文字和归一化坐标(rx, ry)，帮助模型看懂屏幕内容再决定点击哪里。",
                JSONObject().put("type", "object").put("properties", JSONObject()),
                "async_query", true
            ),
            ToolSpec(
                "phone_tap",
                "点击手机屏幕指定位置，传归一化比例坐标 rx/ry（0.0 到 1.0）。",
                JSONObject().put("type", "object").put("properties", JSONObject()
                    .put("rx", JSONObject().put("type", "number").put("description", "水平比例 0~1"))
                    .put("ry", JSONObject().put("type", "number").put("description", "垂直比例 0~1"))
                ).put("required", JSONArray().put("rx").put("ry")),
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
                "打开手机上的指定应用，如微信、支付宝、抖音、小红书、淘宝、美团、高德地图、B站、设置、网易云音乐等。",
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
