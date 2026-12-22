package com.omnilive.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.RecyclerView
import com.omnilive.app.R
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class TranscriptMessage(
    val key: String,
    val role: String, // "user" | "assistant"
    var text: String,
    var isFinal: Boolean,
    val tsText: String = SimpleDateFormat("HH:mm", Locale.US).format(Date())
)

class TranscriptAdapter : RecyclerView.Adapter<TranscriptAdapter.VH>() {
    private val items = mutableListOf<TranscriptMessage>()

    fun clear() {
        items.clear()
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
            if (items.size > 80) {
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
        val isUser = item.role == "user"
        holder.container.gravity = if (isUser) Gravity.END else Gravity.START
        holder.bubble.setBackgroundResource(if (isUser) R.drawable.bg_bubble_user else R.drawable.bg_bubble_ai)
        holder.role.text = if (isUser) "我 · ${item.tsText}" else if (item.isFinal) "AI · ${item.tsText}" else "AI · 正在说..."
        holder.body.text = item.text
        holder.bubble.alpha = if (item.isFinal) 1f else 0.88f

        holder.bubble.setOnLongClickListener { v ->
            val cm = v.context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("OmniLive", item.text))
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
    }
}
