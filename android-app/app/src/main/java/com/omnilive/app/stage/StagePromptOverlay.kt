package com.omnilive.app.stage

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.AppCompatButton
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.omnilive.app.R
import com.omnilive.app.core.DesignTokens

/**
 * Obsidian Titanium Structured User Decision Card (StagePrompts, v3.1.0).
 * Supports both in-app BottomSheet & cross-app TYPE_ACCESSIBILITY_OVERLAY + hands-free voice picking.
 */
class StagePromptOverlay {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var sheetDialog: BottomSheetDialog? = null
    private var floatingView: View? = null
    private var floatingContext: Context? = null

    fun showInApp(
        activity: AppCompatActivity,
        req: StagePromptRequest,
        onSelected: (String?) -> Unit
    ) {
        mainHandler.post {
            dismissInternal()
            val dialog = BottomSheetDialog(activity, R.style.OmniBottomSheet)
            val scroll = ScrollView(activity)
            val padH = DesignTokens.dp(activity, 20)
            val box = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(padH, DesignTokens.dp(activity, 14), padH, DesignTokens.dp(activity, 28))
            }
            box.addView(DesignTokens.sheetDragHandle(activity))
            box.addView(DesignTokens.sheetEyebrow(activity, "STAGE DECISION · AI 交互决策"))
            box.addView(DesignTokens.sheetTitle(activity, req.title))

            if (req.message.isNotBlank()) {
                box.addView(DesignTokens.sheetSubtitle(activity, req.message))
            } else {
                box.addView(View(activity).apply {
                    layoutParams = LinearLayout.LayoutParams(1, DesignTokens.dp(activity, 10))
                })
            }

            if (req.allowVoice) {
                box.addView(TextView(activity).apply {
                    text = "可直接点选下方卡片，或开口说「选第 1 个 / 取消」"
                    textSize = 11.5f
                    setTextColor(DesignTokens.EMERALD)
                    setPadding(
                        DesignTokens.dp(activity, 12),
                        DesignTokens.dp(activity, 7),
                        DesignTokens.dp(activity, 12),
                        DesignTokens.dp(activity, 7)
                    )
                    background = DesignTokens.glassPill(activity, DesignTokens.FILL_EMERALD_SOFT, DesignTokens.BORDER_ACTIVE_EMERALD, 12f)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = DesignTokens.dp(activity, 14) }
                })
            }

            req.options.forEachIndexed { idx, opt ->
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    isClickable = true
                    isFocusable = true
                    background = DesignTokens.glassCard(activity, radiusDp = 16f)
                    setPadding(
                        DesignTokens.dp(activity, 14),
                        DesignTokens.dp(activity, 14),
                        DesignTokens.dp(activity, 14),
                        DesignTokens.dp(activity, 14)
                    )
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = DesignTokens.dp(activity, 10) }
                    setOnClickListener {
                        dismissInternal()
                        onSelected(opt)
                    }
                }
                row.addView(TextView(activity).apply {
                    text = String.format("%02d", idx + 1)
                    textSize = 11f
                    typeface = Typeface.MONOSPACE
                    gravity = Gravity.CENTER
                    setTextColor(DesignTokens.GOLD_CHAMPAGNE)
                    background = DesignTokens.glassPill(activity, DesignTokens.FILL_GOLD_SOFT, DesignTokens.BORDER_GOLD, 10f)
                    layoutParams = LinearLayout.LayoutParams(DesignTokens.dp(activity, 28), DesignTokens.dp(activity, 26)).apply {
                        marginEnd = DesignTokens.dp(activity, 12)
                    }
                })
                row.addView(TextView(activity).apply {
                    text = opt
                    textSize = 14.5f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(DesignTokens.TEXT_PLATINUM)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                })
                row.addView(TextView(activity).apply {
                    text = "→"
                    textSize = 14f
                    setTextColor(DesignTokens.TEXT_MUTED)
                })
                box.addView(row)
            }

            val cancelBtn = DesignTokens.actionButton(
                ctx = activity,
                title = "取消 / 暂不选择",
                bg = DesignTokens.secondaryBtnDrawable(activity, DesignTokens.FILL_CRIMSON_SOFT, 0x44FB7185, 14f),
                textColor = DesignTokens.CRIMSON,
                bold = true,
                topMarginDp = 4
            ).apply {
                setOnClickListener {
                    dismissInternal()
                    onSelected(null)
                }
            }
            box.addView(cancelBtn)

            scroll.addView(box)
            dialog.setContentView(scroll)
            dialog.setOnCancelListener {
                sheetDialog = null
                onSelected(null)
            }
            dialog.show()
            sheetDialog = dialog
        }
    }

    fun showFloating(
        serviceContext: Context,
        req: StagePromptRequest,
        onSelected: (String?) -> Unit
    ) {
        mainHandler.post {
            dismissInternal()
            runCatching {
                val wm = serviceContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                val density = serviceContext.resources.displayMetrics.density
                fun dp(v: Int): Int = (v * density).toInt()

                val card = LinearLayout(serviceContext).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(16), dp(14), dp(16), dp(14))
                    background = GradientDrawable(
                        GradientDrawable.Orientation.TOP_BOTTOM,
                        intArrayOf(Color.argb(248, 14, 20, 36), Color.argb(250, 6, 9, 18))
                    ).apply {
                        cornerRadius = dp(20).toFloat()
                        setStroke(dp(1), Color.parseColor("#E5C98B"))
                    }
                    elevation = dp(14).toFloat()
                }
                card.addView(TextView(serviceContext).apply {
                    text = "STAGE DECISION${if (req.allowVoice) " · 可口头选择" else ""}"
                    textSize = 10f
                    letterSpacing = 0.12f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Color.parseColor("#E5C98B"))
                })
                card.addView(TextView(serviceContext).apply {
                    text = req.title
                    textSize = 15.5f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Color.WHITE)
                    setPadding(0, dp(4), 0, dp(4))
                })
                if (req.message.isNotBlank()) {
                    card.addView(TextView(serviceContext).apply {
                        text = req.message
                        textSize = 12f
                        setTextColor(Color.parseColor("#8C9BB5"))
                        setPadding(0, 0, 0, dp(10))
                    })
                }
                req.options.forEachIndexed { idx, opt ->
                    card.addView(TextView(serviceContext).apply {
                        text = "${idx + 1}.  $opt"
                        textSize = 13.5f
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(Color.WHITE)
                        setPadding(dp(12), dp(10), dp(12), dp(10))
                        background = GradientDrawable().apply {
                            setColor(Color.parseColor("#131C30"))
                            cornerRadius = dp(13).toFloat()
                            setStroke(1, Color.argb(46, 255, 255, 255))
                        }
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = dp(7) }
                        setOnClickListener {
                            dismissInternal()
                            onSelected(opt)
                        }
                    })
                }
                card.addView(TextView(serviceContext).apply {
                    text = "取消"
                    textSize = 12f
                    typeface = Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER
                    setTextColor(Color.parseColor("#FB7185"))
                    setPadding(dp(10), dp(8), dp(10), dp(8))
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor("#2E1320"))
                        cornerRadius = dp(12).toFloat()
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(2) }
                    setOnClickListener {
                        dismissInternal()
                        onSelected(null)
                    }
                })

                val params = WindowManager.LayoutParams(
                    (serviceContext.resources.displayMetrics.widthPixels - dp(28)).coerceAtLeast(dp(260)),
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                    y = dp(92)
                }
                wm.addView(card, params)
                floatingView = card
                floatingContext = serviceContext
            }.onFailure { Log.w("OmniLive", "StagePromptOverlay floating error: ${it.message}") }
        }
    }

    fun dismiss() {
        mainHandler.post { dismissInternal() }
    }

    private fun dismissInternal() {
        runCatching { sheetDialog?.dismiss() }
        sheetDialog = null
        val fv = floatingView
        val ctx = floatingContext
        floatingView = null
        floatingContext = null
        if (fv != null && ctx != null) {
            runCatching {
                val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                wm.removeViewImmediate(fv)
            }
        }
    }
}
