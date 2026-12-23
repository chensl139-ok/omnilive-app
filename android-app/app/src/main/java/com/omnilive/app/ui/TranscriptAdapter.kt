package com.omnilive.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.RecyclerView
import com.omnilive.app.R
import com.omnilive.app.core.DesignTokens
import com.omnilive.app.core.TranscriptEntry

/**
 * Editorial Obsidian Titanium transcript & AI Phone Agent timeline adapter.
 * Driven declaratively via submitList(entries) from SessionCoordinator's StateFlow.
 */
class TranscriptAdapter : RecyclerView.Adapter<TranscriptAdapter.VH>() {
    private var items: List<TranscriptEntry> = emptyList()

    fun submitList(newItems: List<TranscriptEntry>) {
        items = newItems
        notifyDataSetChanged()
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
                val (badge, colorInt) = when (item.status) {
                    "done" -> "AGENT ✓ 已验证" to DesignTokens.EMERALD
                    "denied", "blocked" -> "GUARD 🛡 已拦截" to DesignTokens.GOLD_CHAMPAGNE
                    "error", "timeout" -> "AGENT ! 需修正" to DesignTokens.CRIMSON
                    else -> "AGENT ⚡ 执行中" to DesignTokens.SAPPHIRE
                }
                holder.accentRail.visibility = View.VISIBLE
                holder.accentRail.background = GradientDrawable().apply {
                    setColor(colorInt)
                    cornerRadius = 6f
                }
                holder.role.text = "$badge  ·  ${item.tsText}"
                holder.role.setTextColor(colorInt)
                holder.body.text = item.text
                holder.body.textSize = 13.5f
                if (item.detail.isNotBlank()) {
                    holder.detail.visibility = View.VISIBLE
                    holder.detail.text = item.detail.take(120)
                } else {
                    holder.detail.visibility = View.GONE
                }
                holder.bubble.alpha = 1f
            }
            "user" -> {
                holder.container.gravity = Gravity.END
                holder.bubble.setBackgroundResource(R.drawable.bg_bubble_user)
                holder.accentRail.visibility = View.GONE
                holder.role.text = "YOU  ·  ${item.tsText}"
                holder.role.setTextColor(0xBBE2E8F0.toInt())
                holder.body.text = item.text
                holder.body.textSize = 14.5f
                holder.detail.visibility = View.GONE
                holder.bubble.alpha = if (item.isFinal) 1f else 0.88f
            }
            else -> {
                holder.container.gravity = Gravity.START
                holder.bubble.setBackgroundResource(R.drawable.bg_bubble_ai)
                holder.accentRail.visibility = View.GONE
                holder.role.text = if (item.isFinal) "OMNILIVE  ·  ${item.tsText}" else "OMNILIVE  ·  回复中..."
                holder.role.setTextColor(DesignTokens.GOLD_CHAMPAGNE)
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
        val accentRail: View = v.findViewById(R.id.msgAccentRail)
        val role: TextView = v.findViewById(R.id.msgRole)
        val body: TextView = v.findViewById(R.id.msgBody)
        val detail: TextView = v.findViewById(R.id.msgDetail)
    }
}
