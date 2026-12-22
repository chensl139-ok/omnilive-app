package com.omnilive.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.RecyclerView
import com.omnilive.app.R
import com.omnilive.app.model.SavedMessage
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class TranscriptMessage(
    val key: String,
    val role: String, // "user" | "assistant" | "action"
    var text: String,
    var isFinal: Boolean,
    val tsText: String = SimpleDateFormat("HH:mm", Locale.US).format(Date()),
    var status: String = "done",
    var detail: String = ""
)

class TranscriptAdapter : RecyclerView.Adapter<TranscriptAdapter.VH>() {
    private val items = mutableListOf<TranscriptMessage>()

    fun clear() {
        items.clear()
        notifyDataSetChanged()
    }

    fun exportMessages(): List<SavedMessage> = items.map {
        SavedMessage(
            key = it.key,
            role = it.role,
            text = it.text,
            tsText = it.tsText,
            status = it.status,
            detail = it.detail
        )
    }

    fun loadMessages(saved: List<SavedMessage>) {
        items.clear()
        saved.forEach {
            items.add(
                TranscriptMessage(
                    key = it.key,
                    role = it.role,
                    text = it.text,
                    isFinal = true,
                    tsText = it.tsText,
                    status = it.status,
                    detail = it.detail
                )
            )
        }
        notifyDataSetChanged()
    }

    fun upsert(key: String, role: String, text: String, mode: String, isFinal: Boolean): Int {
        if (text.isEmpty() && !isFinal) return items.size
        val idx = items.indexOfFirst { it.key == key }
        if (idx >= 0) {
            val cur = items[idx]
            cur.text = if (mode == "delta") cur.text + text else text
            cur.isFinal = isFinal
            notifyItemChanged(idx)
        } else {
            items.add(TranscriptMessage(key, role, text, isFinal))
            if (items.size > 120) {
                items.removeAt(0)
                notifyItemRemoved(0)
            }
            notifyItemInserted(items.size - 1)
        }
        return items.size
    }

    fun upsertAction(actionId: String, summary: String, status: String, detail: String = ""): Int {
        val key = "act:$actionId"
        val idx = items.indexOfFirst { it.key == key }
        if (idx >= 0) {
            val cur = items[idx]
            cur.text = summary
            cur.status = status
            cur.detail = detail
            cur.isFinal = status != "running"
            notifyItemChanged(idx)
        } else {
            items.add(
                TranscriptMessage(
                    key = key,
                    role = "action",
                    text = summary,
                    isFinal = status != "running",
                    status = status,
                    detail = detail
                )
            )
            if (items.size > 120) {
                items.removeAt(0)
                notifyItemRemoved(0)
            }
            notifyItemInserted(items.size - 1)
        }
        return items.size
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_transcript, parent, false)
        return VH(v)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        when (item.role) {
            "action" -> {
                holder.container.gravity = Gravity.START
                holder.bubble.setBackgroundResource(R.drawable.bg_bubble_action)
                val (badge, colorHex) = when (item.status) {
                    "done" -> "✓ AI 手机操控" to "#6EE7B7"
                    "denied", "blocked" -> "🛡️ 安全拦截" to "#FDE68A"
                    "error", "timeout" -> "✕ 操控未命中" to "#FDA4AF"
                    else -> "⏳ 正在执行" to "#7DD3FC"
                }
                holder.role.text = "$badge · ${item.tsText}"
                holder.role.setTextColor(Color.parseColor(colorHex))
                holder.body.text = item.text
                holder.body.textSize = 13f
                if (item.detail.isNotBlank()) {
                    holder.detail.visibility = View.VISIBLE
                    holder.detail.text = item.detail.take(96)
                } else {
                    holder.detail.visibility = View.GONE
                }
                holder.bubble.alpha = 1f
            }
            "user" -> {
                holder.container.gravity = Gravity.END
                holder.bubble.setBackgroundResource(R.drawable.bg_bubble_user)
                holder.role.text = "我 · ${item.tsText}"
                holder.role.setTextColor(Color.parseColor("#94A3B8"))
                holder.body.text = item.text
                holder.body.textSize = 14.5f
                holder.detail.visibility = View.GONE
                holder.bubble.alpha = if (item.isFinal) 1f else 0.88f
            }
            else -> {
                holder.container.gravity = Gravity.START
                holder.bubble.setBackgroundResource(R.drawable.bg_bubble_ai)
                holder.role.text = if (item.isFinal) "AI · ${item.tsText}" else "AI · 正在说..."
                holder.role.setTextColor(Color.parseColor("#94A3B8"))
                holder.body.text = item.text
                holder.body.textSize = 14.5f
                holder.detail.visibility = View.GONE
                holder.bubble.alpha = if (item.isFinal) 1f else 0.88f
            }
        }

        holder.bubble.setOnLongClickListener { v ->
            val cm = v.context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val copyContent = if (item.detail.isNotBlank()) "${item.text} (${item.detail})" else item.text
            cm.setPrimaryClip(ClipData.newPlainText("OmniLive", copyContent))
            Toast.makeText(v.context, "已复制消息", Toast.LENGTH_SHORT).show()
            true
        }
    }

    override fun getItemCount(): Int = items.size

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val container: LinearLayout = v.findViewById(R.id.msgContainer)
        val bubble: LinearLayout = v.findViewById(R.id.msgBubble)
        val role: TextView = v.findViewById(R.id.msgRole)
        val body: TextView = v.findViewById(R.id.msgBody)
        val detail: TextView = v.findViewById(R.id.msgDetail)
    }
}
