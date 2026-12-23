package com.omnilive.app.stage

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.AppCompatButton
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.omnilive.app.R
import org.json.JSONObject

/**
 * Offline Interactive Rich-Media AI Stage Board (Markdown + KaTeX + Mermaid + DOMPurify):
 * - Hosts file:///android_asset/stage-board/index.html strictly offline (zero external network calls)
 * - Supports real-time streaming updates (stage_update_board), fullscreen expand, copy Markdown,
 *   minimize-to-pill, and clean close
 */
class StageBoardDialog(
    private val activity: AppCompatActivity,
    private val onMinimized: () -> Unit,
    private val onClosed: () -> Unit
) {
    private var dialog: BottomSheetDialog? = null
    private var webView: WebView? = null
    private var titleView: TextView? = null
    private var pageReady = false
    private var pendingPayload: JSONObject? = null
    private var lastState = StageBoardState()
    private var expandedFull = false

    val currentState: StageBoardState get() = lastState
    val isShowing: Boolean get() = dialog?.isShowing == true

    fun showOrUpdate(state: StageBoardState, append: Boolean = false) {
        lastState = state
        val payload = JSONObject().apply {
            put("title", state.title)
            put("markdown", state.markdown)
            put("append", append)
            put("mode", state.mode)
        }
        if (dialog?.isShowing != true) {
            createAndShowDialog(state)
        } else {
            titleView?.text = state.title.ifBlank { "AI 实时交互白板" }
        }
        pushPayload(payload)
    }

    fun reopenIfHasContent() {
        if (!lastState.hasContent()) {
            Toast.makeText(activity, "当前暂无 AI 白板内容，可直接让 AI「打开白板讲题/画流程图」", Toast.LENGTH_SHORT).show()
            return
        }
        showOrUpdate(lastState.copy(isVisible = true, isMinimized = false), append = false)
    }

    fun close() {
        lastState = lastState.withClosed()
        dismissDialogOnly()
        onClosed()
    }

    fun destroy() {
        dismissDialogOnly()
    }

    private fun dismissDialogOnly() {
        val d = dialog
        dialog = null
        pageReady = false
        pendingPayload = null
        runCatching { webView?.destroy() }
        webView = null
        titleView = null
        runCatching { d?.dismiss() }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createAndShowDialog(state: StageBoardState) {
        dismissDialogOnly()
        val density = activity.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()
        val screenH = activity.resources.displayMetrics.heightPixels

        val d = BottomSheetDialog(activity, R.style.OmniBottomSheet)
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#070B14"))
                cornerRadii = floatArrayOf(dp(22).toFloat(), dp(22).toFloat(), dp(22).toFloat(), dp(22).toFloat(), 0f, 0f, 0f, 0f)
            }
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (screenH * 0.72f).toInt())
        }

        // Top drag handle bar
        val handle = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(dp(42), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = dp(10)
                bottomMargin = dp(6)
            }
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#334155"))
                cornerRadius = dp(4).toFloat()
            }
        }
        root.addView(handle)

        // Toolbar row
        val toolbar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(4), dp(12), dp(8))
        }
        val tvTitle = TextView(activity).apply {
            text = state.title.ifBlank { "AI 实时交互白板" }
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleView = tvTitle
        toolbar.addView(tvTitle)

        fun makeActionBtn(label: String, bgHex: String, fgHex: String, onClick: () -> Unit): AppCompatButton {
            return AppCompatButton(activity).apply {
                text = label
                textSize = 11.5f
                isAllCaps = false
                setTextColor(Color.parseColor(fgHex))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor(bgHex))
                    cornerRadius = dp(14).toFloat()
                }
                minWidth = 0
                minimumWidth = 0
                minHeight = 0
                minimumHeight = 0
                setPadding(dp(10), dp(6), dp(10), dp(6))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(6) }
                setOnClickListener { onClick() }
            }
        }

        val btnExpand = makeActionBtn("全屏", "#1E293B", "#BAE6FD") {
            expandedFull = !expandedFull
            val targetH = if (expandedFull) (screenH * 0.92f).toInt() else (screenH * 0.72f).toInt()
            root.layoutParams = root.layoutParams.apply { height = targetH }
            root.requestLayout()
            d.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        }
        toolbar.addView(btnExpand)

        toolbar.addView(makeActionBtn("复制 MD", "#1E293B", "#6EE7B7") {
            copyToClipboard(lastState.markdown)
        })

        toolbar.addView(makeActionBtn("收起", "#1E293B", "#FDE68A") {
            lastState = lastState.withMinimized(true)
            dismissDialogOnly()
            onMinimized()
        })

        toolbar.addView(makeActionBtn("关闭", "#3F1D2E", "#FDA4AF") {
            close()
        })
        root.addView(toolbar)

        // Secure offline WebView
        val wv = WebView(activity).apply {
            setBackgroundColor(Color.parseColor("#070B14"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = false
                allowFileAccess = true
                allowContentAccess = false
                @Suppress("DEPRECATION")
                allowFileAccessFromFileURLs = false
                @Suppress("DEPRECATION")
                allowUniversalAccessFromFileURLs = false
                blockNetworkLoads = true
                cacheMode = WebSettings.LOAD_NO_CACHE
                builtInZoomControls = true
                displayZoomControls = false
            }
            addJavascriptInterface(object {
                @JavascriptInterface
                fun copyText(text: String) {
                    activity.runOnUiThread { copyToClipboard(text) }
                }
            }, "OmniBoardBridge")
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val u = request?.url?.toString().orEmpty()
                    return !u.startsWith("file:///android_asset/stage-board/")
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    pageReady = true
                    pendingPayload?.let { p ->
                        pendingPayload = null
                        evalRender(p)
                    }
                }
            }
            loadUrl("file:///android_asset/stage-board/index.html")
        }
        webView = wv
        root.addView(wv)

        d.setContentView(root)
        d.setOnCancelListener {
            // Swiping down minimizes rather than destroying board content so user can reopen anytime
            if (lastState.hasContent() && lastState.isVisible) {
                lastState = lastState.withMinimized(true)
                dismissDialogOnly()
                onMinimized()
            }
        }
        d.behavior.isDraggable = false
        d.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        d.show()
        dialog = d
    }

    private fun pushPayload(payload: JSONObject) {
        if (pageReady && webView != null) {
            evalRender(payload)
        } else {
            pendingPayload = payload
        }
    }

    private fun evalRender(payload: JSONObject) {
        val js = "window.StageBoard && window.StageBoard.render(${payload});"
        webView?.evaluateJavascript(js, null)
    }

    private fun copyToClipboard(text: String) {
        if (text.isBlank()) return
        val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("OmniLiveStageBoard", text))
        Toast.makeText(activity, "已复制白板 Markdown", Toast.LENGTH_SHORT).show()
    }
}
