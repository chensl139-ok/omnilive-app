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
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.AppCompatButton
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.omnilive.app.R
import com.omnilive.app.core.DesignTokens
import org.json.JSONObject

/**
 * Obsidian Titanium Offline Interactive AI Stage Board (Markdown + KaTeX + Mermaid SVG).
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
            titleView?.text = state.title.ifBlank { "AI 交互白板" }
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
        val screenH = activity.resources.displayMetrics.heightPixels

        val d = BottomSheetDialog(activity, R.style.OmniBottomSheet)
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xFF0C1221.toInt(), 0xFF050811.toInt())
            ).apply {
                val r = DesignTokens.dpF(activity, 24f)
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                setStroke(1, DesignTokens.BORDER_HAIRLINE)
            }
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (screenH * 0.74f).toInt())
        }

        val handleWrap = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, DesignTokens.dp(activity, 10), 0, 0)
        }
        handleWrap.addView(DesignTokens.sheetDragHandle(activity).apply {
            (layoutParams as LinearLayout.LayoutParams).bottomMargin = DesignTokens.dp(activity, 8)
        })
        root.addView(handleWrap)

        // Obsidian Titanium Toolbar
        val toolbar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(
                DesignTokens.dp(activity, 16),
                DesignTokens.dp(activity, 2),
                DesignTokens.dp(activity, 14),
                DesignTokens.dp(activity, 10)
            )
        }
        val tvTitle = TextView(activity).apply {
            text = state.title.ifBlank { "AI 交互白板" }
            textSize = 15.5f
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            setTextColor(DesignTokens.TEXT_PLATINUM)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleView = tvTitle
        toolbar.addView(tvTitle)

        fun makeActionBtn(label: String, fill: Int, stroke: Int, fg: Int, onClick: () -> Unit): AppCompatButton {
            return AppCompatButton(activity).apply {
                text = label
                textSize = 11f
                typeface = Typeface.DEFAULT_BOLD
                isAllCaps = false
                stateListAnimator = null
                setTextColor(fg)
                background = DesignTokens.glassPill(activity, fill, stroke, 14f)
                minWidth = 0
                minimumWidth = 0
                minHeight = 0
                minimumHeight = 0
                setPadding(
                    DesignTokens.dp(activity, 10),
                    DesignTokens.dp(activity, 6),
                    DesignTokens.dp(activity, 10),
                    DesignTokens.dp(activity, 6)
                )
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = DesignTokens.dp(activity, 6) }
                setOnClickListener { onClick() }
            }
        }

        toolbar.addView(makeActionBtn("全屏", DesignTokens.SURFACE_ELEVATED, DesignTokens.BORDER_HAIRLINE, DesignTokens.TEXT_SILVER) {
            expandedFull = !expandedFull
            val targetH = if (expandedFull) (screenH * 0.92f).toInt() else (screenH * 0.74f).toInt()
            root.layoutParams = root.layoutParams.apply { height = targetH }
            root.requestLayout()
            d.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        })

        toolbar.addView(makeActionBtn("复制", DesignTokens.FILL_GOLD_SOFT, DesignTokens.BORDER_GOLD, DesignTokens.GOLD_CHAMPAGNE) {
            copyToClipboard(lastState.markdown)
        })

        toolbar.addView(makeActionBtn("收起", DesignTokens.SURFACE_ELEVATED, DesignTokens.BORDER_HAIRLINE, DesignTokens.SAPPHIRE) {
            lastState = lastState.withMinimized(true)
            dismissDialogOnly()
            onMinimized()
        })

        toolbar.addView(makeActionBtn("关闭", DesignTokens.FILL_CRIMSON_SOFT, 0x44FB7185, DesignTokens.CRIMSON) {
            close()
        })
        root.addView(toolbar)

        // Hairline divider
        root.addView(android.view.View(activity).apply {
            setBackgroundColor(DesignTokens.BORDER_SUBTLE)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1)
        })

        val wv = WebView(activity).apply {
            setBackgroundColor(Color.parseColor("#050811"))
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
