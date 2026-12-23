package com.omnilive.app.phone

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log

/**
 * Mossdive-inspired PasteGuard:
 * Snapshots the user's existing clipboard before AI uses clipboard-paste fallback for text entry,
 * then silently restores the original clipboard content so AI automation never clobbers copied links/notes.
 */
object PasteGuard {
    private val mainHandler = Handler(Looper.getMainLooper())

    fun isSensitiveClip(clip: ClipData?): Boolean {
        val extras = clip?.description?.extras ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            extras.getBoolean("android.content.extra.IS_SENSITIVE", false)
        } else {
            extras.getBoolean("android.content.extra.IS_SENSITIVE", false)
        }
    }

    fun snapshotPlainText(context: Context): String? {
        return runCatching {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = cm.primaryClip ?: return@runCatching null
            if (isSensitiveClip(clip) || clip.itemCount == 0) return@runCatching null
            clip.getItemAt(0)?.coerceToText(context)?.toString()
        }.getOrNull()
    }

    /**
     * Temporarily writes [tempText] to clipboard, invokes [performPaste], and restores the
     * user's previous clipboard plain text after [restoreDelayMs].
     */
    fun runWithTemporaryClipboard(
        context: Context,
        tempText: String,
        restoreDelayMs: Long = 900L,
        performPaste: () -> Boolean
    ): Boolean {
        val cm = runCatching { context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager }.getOrNull()
            ?: return false
        val previousText = snapshotPlainText(context)
        return try {
            cm.setPrimaryClip(ClipData.newPlainText("OmniLiveInput", tempText))
            performPaste()
        } catch (e: Exception) {
            Log.w("OmniLive", "PasteGuard error: ${e.message}")
            false
        } finally {
            mainHandler.postDelayed({
                runCatching {
                    val cur = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()
                    // Only restore if clipboard still holds our temporary AI text
                    if (cur == tempText) {
                        if (previousText != null) {
                            cm.setPrimaryClip(ClipData.newPlainText("RestoredClip", previousText))
                        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            cm.clearPrimaryClip()
                        }
                    }
                }
            }, restoreDelayMs.coerceIn(200L, 3000L))
        }
    }
}
