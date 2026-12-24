package com.omnilive.app.model

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

data class UserMemoryItem(
    val id: String = UUID.randomUUID().toString().take(10),
    val category: String = "preference", // preference | app_rule | habit | fact
    val content: String,
    val enabled: Boolean = true,
    val updatedAtMs: Long = System.currentTimeMillis()
) {
    fun categoryLabel(): String = when (category.lowercase()) {
        "app_rule" -> "控机规则"
        "habit" -> "日常习惯"
        "fact" -> "个人事实"
        else -> "个人偏好"
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("category", category)
        put("content", content)
        put("enabled", enabled)
        put("updatedAtMs", updatedAtMs)
    }

    companion object {
        fun normalizeCategory(raw: String): String = when (raw.trim().lowercase()) {
            "app_rule", "rule", "phone", "控机规则" -> "app_rule"
            "habit", "routine", "习惯", "日常习惯" -> "habit"
            "fact", "profile", "事实", "个人事实" -> "fact"
            else -> "preference"
        }

        fun fromJson(j: JSONObject): UserMemoryItem = UserMemoryItem(
            id = j.optString("id", UUID.randomUUID().toString().take(10)),
            category = normalizeCategory(j.optString("category", "preference")),
            content = j.optString("content", "").trim(),
            enabled = j.optBoolean("enabled", true),
            updatedAtMs = j.optLong("updatedAtMs", System.currentTimeMillis())
        )
    }
}

/**
 * Local-first structured Long-Term User Memory Vault (v5.0.0) + Session Continuation digest builder.
 * Pure File constructor allows 100% deterministic headless JVM unit testing.
 */
class UserMemoryStore(
    private val storageFile: File,
    private val maxItems: Int = 80
) {
    constructor(context: Context) : this(File(context.filesDir, "user_memory_v5.json"))

    private val lock = Any()

    fun listAll(): List<UserMemoryItem> = synchronized(lock) { readLocked() }

    fun listEnabled(): List<UserMemoryItem> = listAll().filter { it.enabled && it.content.isNotBlank() }

    fun saveMemory(category: String, content: String): UserMemoryItem = synchronized(lock) {
        val clean = content.trim().replace(Regex("\\s+"), " ").take(180)
        require(clean.isNotEmpty()) { "记忆内容不能为空" }
        val cat = UserMemoryItem.normalizeCategory(category)
        val cur = readLocked().toMutableList()
        val normNew = clean.lowercase()
        // Deduplicate exact or near-identical memory entries in place
        val dupIdx = cur.indexOfFirst {
            val oldNorm = it.content.lowercase()
            oldNorm == normNew || (oldNorm.length >= 6 && normNew.length >= 6 && (oldNorm.contains(normNew) || normNew.contains(oldNorm)))
        }
        val item = if (dupIdx >= 0) {
            cur[dupIdx].copy(category = cat, content = clean, enabled = true, updatedAtMs = System.currentTimeMillis())
                .also { cur.removeAt(dupIdx) }
        } else {
            UserMemoryItem(category = cat, content = clean)
        }
        cur.add(0, item)
        writeLocked(cur.take(maxItems))
        item
    }

    fun forgetByKeyword(keyword: String): Int = synchronized(lock) {
        val q = keyword.trim().lowercase()
        if (q.isEmpty()) return 0
        val cur = readLocked().toMutableList()
        val before = cur.size
        cur.removeAll { it.content.lowercase().contains(q) || it.categoryLabel().lowercase().contains(q) }
        val removed = before - cur.size
        if (removed > 0) writeLocked(cur)
        removed
    }

    fun deleteById(id: String): Boolean = synchronized(lock) {
        val cur = readLocked().toMutableList()
        val removed = cur.removeAll { it.id == id }
        if (removed) writeLocked(cur)
        removed
    }

    fun toggleEnabled(id: String): Boolean = synchronized(lock) {
        val cur = readLocked().toMutableList()
        val idx = cur.indexOfFirst { it.id == id }
        if (idx < 0) return false
        cur[idx] = cur[idx].copy(enabled = !cur[idx].enabled)
        writeLocked(cur)
        cur[idx].enabled
    }

    fun clearAll() = synchronized(lock) { writeLocked(emptyList()) }

    /**
     * Compact, token-budgeted prompt section injected across ALL 6 Live model providers.
     */
    fun buildPromptDigest(maxChars: Int = 620): String {
        val active = listEnabled()
        if (active.isEmpty()) return ""
        val sb = StringBuilder("用户长期记忆（本机私密档案，请自然尊重并主动遵守）：\n")
        for (item in active) {
            val line = "- [${item.categoryLabel()}] ${item.content}\n"
            if (sb.length + line.length > maxChars) break
            sb.append(line)
        }
        return sb.toString().trim()
    }

    private fun readLocked(): List<UserMemoryItem> {
        if (!storageFile.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(storageFile.readText(Charsets.UTF_8))
            val out = mutableListOf<UserMemoryItem>()
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let {
                    val item = UserMemoryItem.fromJson(it)
                    if (item.content.isNotBlank()) out.add(item)
                }
            }
            out.sortedByDescending { it.updatedAtMs }
        }.getOrDefault(emptyList())
    }

    private fun writeLocked(items: List<UserMemoryItem>) {
        runCatching {
            storageFile.parentFile?.mkdirs()
            val arr = JSONArray()
            items.forEach { arr.put(it.toJson()) }
            val tmp = File(storageFile.parentFile, "${storageFile.name}.tmp")
            tmp.writeText(arr.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(storageFile)) {
                storageFile.writeText(arr.toString(), Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    companion object {
        /**
         * Builds a compact continuation context digest from a previous archived session so the user
         * can tap "继续聊" in Session Archive and seamlessly pick up where they left off.
         */
        fun buildContinuationDigest(session: SavedSession, maxChars: Int = 720): String {
            val turns = session.messages
                .filter { (it.role == "user" || it.role == "assistant") && it.text.isNotBlank() }
                .takeLast(8)
            if (turns.isEmpty()) return ""
            val sb = StringBuilder("上一次会话延续上下文（用户选择从此处继续聊，请自然衔接，无需重复打招呼）：\n")
            for (m in turns) {
                val who = if (m.role == "user") "用户" else "助手"
                val snippet = m.text.replace("\n", " ").trim().take(110)
                val line = "- $who：$snippet\n"
                if (sb.length + line.length > maxChars) break
                sb.append(line)
            }
            return sb.toString().trim()
        }
    }
}
