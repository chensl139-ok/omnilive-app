package com.omnilive.app.model

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

data class QuickPreset(
    val id: String,
    val emoji: String,
    val title: String,
    val subtitle: String,
    val actionType: String, // "camera" | "screen" | "lasso" | "prompt" | "phone_sheet"
    val promptText: String = "",
    val builtIn: Boolean = false
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("emoji", emoji)
        put("title", title)
        put("subtitle", subtitle)
        put("actionType", actionType)
        put("promptText", promptText)
        put("builtIn", builtIn)
    }

    companion object {
        fun fromJson(j: JSONObject): QuickPreset = QuickPreset(
            id = j.optString("id", UUID.randomUUID().toString().take(8)),
            emoji = j.optString("emoji", "⚡"),
            title = j.optString("title", "快捷任务"),
            subtitle = j.optString("subtitle", ""),
            actionType = j.optString("actionType", "prompt"),
            promptText = j.optString("promptText", ""),
            builtIn = j.optBoolean("builtIn", false)
        )
    }
}

/**
 * Persistent customizable quick-action launchpad presets.
 * Pure File constructor supports fast headless unit testing.
 */
class QuickPresetStore(private val storageFile: File) {
    constructor(context: Context) : this(File(context.filesDir, "quick_presets_v2.json"))

    private val lock = Any()

    fun listPresets(): List<QuickPreset> = synchronized(lock) {
        if (!storageFile.exists()) return defaultPresets()
        val loaded = runCatching {
            val arr = JSONArray(storageFile.readText(Charsets.UTF_8))
            val out = mutableListOf<QuickPreset>()
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { out.add(QuickPreset.fromJson(it)) }
            }
            out
        }.getOrDefault(emptyList())
        if (loaded.isEmpty()) defaultPresets() else loaded
    }

    fun upsertPreset(preset: QuickPreset): List<QuickPreset> = synchronized(lock) {
        val cur = listPresets().toMutableList()
        val idx = cur.indexOfFirst { it.id == preset.id }
        if (idx >= 0) cur[idx] = preset else cur.add(preset)
        writeLocked(cur)
        cur
    }

    fun deletePreset(id: String): List<QuickPreset> = synchronized(lock) {
        val cur = listPresets().filterNot { it.id == id }
        val finalList = cur.ifEmpty { defaultPresets() }
        writeLocked(finalList)
        finalList
    }

    fun resetDefaults(): List<QuickPreset> = synchronized(lock) {
        val defs = defaultPresets()
        writeLocked(defs)
        defs
    }

    private fun writeLocked(presets: List<QuickPreset>) {
        runCatching {
            storageFile.parentFile?.mkdirs()
            val arr = JSONArray().apply { presets.forEach { put(it.toJson()) } }
            storageFile.writeText(arr.toString(), Charsets.UTF_8)
        }
    }

    companion object {
        fun defaultPresets(): List<QuickPreset> = listOf(
            QuickPreset(
                id = "preset_clear_bg",
                emoji = "🧹",
                title = "一键清后台",
                subtitle = "安全强停，通话不断",
                actionType = "prompt",
                promptText = "帮我一键清理手机后台，保留 OmniLive。",
                builtIn = true
            ),
            QuickPreset(
                id = "preset_camera",
                emoji = "👁️",
                title = "视觉实时问答",
                subtitle = "实时镜头，指哪问哪",
                actionType = "camera",
                builtIn = true
            ),
            QuickPreset(
                id = "preset_board_demo",
                emoji = "🧮",
                title = "AI 交互白板",
                subtitle = "公式图表，边画边讲",
                actionType = "prompt",
                promptText = "请调用 stage_show_board 打开交互白板，用清晰的 LaTeX 公式简短讲一下欧拉公式和傅里叶变换的核心思想，并附上一张 Mermaid 流程图，同时用自然口语给我讲一遍。",
                builtIn = true
            ),
            QuickPreset(
                id = "preset_lasso",
                emoji = "✏️",
                title = "圈画屏幕提问",
                subtitle = "跨屏手绘，一圈即答",
                actionType = "lasso",
                builtIn = true
            ),
            QuickPreset(
                id = "preset_calc_kill",
                emoji = "🔢",
                title = "算题并杀后台",
                subtitle = "计算器连点后自动强停",
                actionType = "prompt",
                promptText = "帮我打开计算器，用 phone_tap_sequence 连续算出 78 加 22 等于多少，告诉我结果后再把计算器后台杀掉。",
                builtIn = true
            ),
            QuickPreset(
                id = "preset_settings_bt",
                emoji = "🔍",
                title = "设置搜索蓝牙",
                subtitle = "自动聚焦搜索并提交",
                actionType = "prompt",
                promptText = "帮我打开手机设置，在搜索框输入蓝牙并搜索。",
                builtIn = true
            ),
            QuickPreset(
                id = "preset_screen",
                emoji = "🖥️",
                title = "共享屏幕协作",
                subtitle = "横竖屏自适应 8fps",
                actionType = "screen",
                builtIn = true
            ),
            QuickPreset(
                id = "preset_hok",
                emoji = "🎮",
                title = "游戏托管领礼包",
                subtitle = "3倍狙击点控，防误氪",
                actionType = "prompt",
                promptText = "帮我打开王者荣耀，点开始游戏进入大厅，关掉弹窗，去邮件、活动和战令免费区领每日礼包，注意不要点任何付费充值。",
                builtIn = true
            )
        )
    }
}
