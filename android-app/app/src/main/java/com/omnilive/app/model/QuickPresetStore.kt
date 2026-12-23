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
                id = "preset_camera",
                emoji = "👁️",
                title = "镜头实时问答",
                subtitle = "直推 VP8 实时视觉流，指哪问哪",
                actionType = "camera",
                builtIn = true
            ),
            QuickPreset(
                id = "preset_screen",
                emoji = "🖥️",
                title = "共享屏幕协作",
                subtitle = "自动横竖屏 8fps，边看边聊",
                actionType = "screen",
                builtIn = true
            ),
            QuickPreset(
                id = "preset_board_demo",
                emoji = "🧮",
                title = "AI 白板讲题演示",
                subtitle = "公式推导 + Mermaid 流程图边画边讲",
                actionType = "prompt",
                promptText = "请调用 stage_show_board 打开交互白板，用清晰的 LaTeX 公式简短讲一下欧拉公式和傅里叶变换的核心思想，并附上一张 Mermaid 流程图，同时用自然口语给我讲一遍。",
                builtIn = true
            ),
            QuickPreset(
                id = "preset_lasso",
                emoji = "✏️",
                title = "圈画屏幕提问",
                subtitle = "在任意界面手绘圈出重点，开口即答",
                actionType = "lasso",
                builtIn = true
            ),
            QuickPreset(
                id = "preset_hok",
                emoji = "🎮",
                title = "游戏托管领礼包",
                subtitle = "3倍狙击点控，自动防误氪",
                actionType = "prompt",
                promptText = "帮我打开王者荣耀，点开始游戏进入大厅，关掉弹窗，去邮件、活动和战令免费区领每日礼包，注意不要点任何付费充值。",
                builtIn = true
            ),
            QuickPreset(
                id = "preset_settings_demo",
                emoji = "🔍",
                title = "自动查系统信息",
                subtitle = "滚动查找设置项，一触直达",
                actionType = "prompt",
                promptText = "帮我打开手机设置，自动往下滚动找到「关于手机」或「我的设备」并点进去，念一下手机型号和系统版本。",
                builtIn = true
            )
        )
    }
}
