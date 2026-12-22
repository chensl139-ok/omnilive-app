package com.omnilive.app.model

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

data class SavedMessage(
    val key: String,
    val role: String, // "user" | "assistant" | "action"
    val text: String,
    val tsText: String,
    val status: String = "done", // for action cards: running | done | error | blocked | denied
    val detail: String = ""
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("key", key)
        put("role", role)
        put("text", text)
        put("tsText", tsText)
        put("status", status)
        put("detail", detail)
    }

    companion object {
        fun fromJson(j: JSONObject): SavedMessage = SavedMessage(
            key = j.optString("key", UUID.randomUUID().toString().take(8)),
            role = j.optString("role", "assistant"),
            text = j.optString("text", ""),
            tsText = j.optString("tsText", ""),
            status = j.optString("status", "done"),
            detail = j.optString("detail", "")
        )
    }
}

data class SavedSession(
    val id: String,
    val providerId: String,
    val providerName: String,
    val model: String,
    val startedAtMs: Long,
    val durationSec: Int,
    val audioUsageSec: Double = 0.0,
    val videoUsageSec: Double = 0.0,
    val messages: List<SavedMessage>
) {
    val previewTitle: String
        get() {
            val firstUser = messages.firstOrNull { it.role == "user" && it.text.isNotBlank() }?.text
            val firstAny = messages.firstOrNull { it.text.isNotBlank() }?.text
            return (firstUser ?: firstAny ?: "$providerName 语音通话").replace("\n", " ").take(42)
        }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("providerId", providerId)
        put("providerName", providerName)
        put("model", model)
        put("startedAtMs", startedAtMs)
        put("durationSec", durationSec)
        put("audioUsageSec", audioUsageSec)
        put("videoUsageSec", videoUsageSec)
        put("messages", JSONArray().apply { messages.forEach { put(it.toJson()) } })
    }

    companion object {
        fun fromJson(j: JSONObject): SavedSession {
            val arr = j.optJSONArray("messages") ?: JSONArray()
            val msgs = mutableListOf<SavedMessage>()
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { msgs.add(SavedMessage.fromJson(it)) }
            }
            return SavedSession(
                id = j.optString("id", UUID.randomUUID().toString().take(12)),
                providerId = j.optString("providerId", "moss_live"),
                providerName = j.optString("providerName", "MOSS-Live"),
                model = j.optString("model", ""),
                startedAtMs = j.optLong("startedAtMs", System.currentTimeMillis()),
                durationSec = j.optInt("durationSec", 0),
                audioUsageSec = j.optDouble("audioUsageSec", 0.0),
                videoUsageSec = j.optDouble("videoUsageSec", 0.0),
                messages = msgs
            )
        }
    }
}

/**
 * Atomic JSON-file-backed session history archive (max 50 sessions).
 * Pure File constructor enables headless JUnit testing without Android Context mocks.
 */
class ConversationHistoryStore(
    private val storageFile: File,
    private val maxSessions: Int = 50
) {
    constructor(context: Context) : this(File(context.filesDir, "history_sessions_v2.json"))

    private val lock = Any()

    fun listSessions(): List<SavedSession> = synchronized(lock) {
        readLocked()
    }

    fun getSession(id: String): SavedSession? = synchronized(lock) {
        readLocked().firstOrNull { it.id == id }
    }

    fun saveOrUpdate(session: SavedSession) = synchronized(lock) {
        if (session.messages.isEmpty()) return
        val cur = readLocked().toMutableList()
        val idx = cur.indexOfFirst { it.id == session.id }
        if (idx >= 0) {
            cur[idx] = session
        } else {
            cur.add(0, session)
        }
        val trimmed = cur.sortedByDescending { it.startedAtMs }.take(maxSessions)
        writeLocked(trimmed)
    }

    fun search(keyword: String): List<SavedSession> {
        val q = keyword.trim().lowercase()
        val all = listSessions()
        if (q.isEmpty()) return all
        return all.filter { s ->
            s.providerName.lowercase().contains(q) ||
                s.model.lowercase().contains(q) ||
                s.messages.any { it.text.lowercase().contains(q) || it.detail.lowercase().contains(q) }
        }
    }

    fun deleteSession(id: String): Boolean = synchronized(lock) {
        val cur = readLocked().toMutableList()
        val removed = cur.removeAll { it.id == id }
        if (removed) writeLocked(cur)
        removed
    }

    fun clearAll() = synchronized(lock) {
        writeLocked(emptyList())
    }

    private fun readLocked(): List<SavedSession> {
        if (!storageFile.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(storageFile.readText(Charsets.UTF_8))
            val out = mutableListOf<SavedSession>()
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { out.add(SavedSession.fromJson(it)) }
            }
            out.sortedByDescending { it.startedAtMs }
        }.getOrDefault(emptyList())
    }

    private fun writeLocked(sessions: List<SavedSession>) {
        runCatching {
            storageFile.parentFile?.mkdirs()
            val arr = JSONArray().apply { sessions.forEach { put(it.toJson()) } }
            val tmp = File(storageFile.parentFile, "${storageFile.name}.tmp")
            tmp.writeText(arr.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(storageFile)) {
                storageFile.writeText(arr.toString(), Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    companion object {
        fun exportAsMarkdown(session: SavedSession): String {
            val df = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
            val sb = StringBuilder()
            sb.appendLine("# OmniLive 对话记录")
            sb.appendLine("- **时间**：${df.format(Date(session.startedAtMs))}")
            sb.appendLine("- **模型**：${session.providerName} (`${session.model}`)")
            val mm = session.durationSec / 60
            val ss = session.durationSec % 60
            sb.appendLine("- **时长**：${"%02d:%02d".format(mm, ss)}" +
                if (session.audioUsageSec > 0 || session.videoUsageSec > 0) {
                    "（语音 ${"%.1f".format(session.audioUsageSec)}s · 视频 ${"%.1f".format(session.videoUsageSec)}s）"
                } else "")
            sb.appendLine()
            for (m in session.messages) {
                when (m.role) {
                    "user" -> sb.appendLine("**我** (`${m.tsText}`): ${m.text}")
                    "action" -> {
                        val badge = when (m.status) {
                            "done" -> "✓"
                            "error", "denied", "blocked" -> "✕"
                            else -> "…"
                        }
                        val extra = if (m.detail.isNotBlank()) " — _${m.detail}_" else ""
                        sb.appendLine("> [$badge 手机操控 · ${m.tsText}] ${m.text}$extra")
                    }
                    else -> sb.appendLine("**AI** (`${m.tsText}`): ${m.text}")
                }
                sb.appendLine()
            }
            return sb.toString().trim()
        }
    }
}
