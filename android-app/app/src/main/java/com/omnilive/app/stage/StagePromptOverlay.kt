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

/**
 * Mossdive-inspired Structured User Decision Card (StagePrompts):
 * - Displays an interactive multi-option card from the AI ("stage_prompt_user")
 * - Renders as a sleek dark BottomSheet when OmniLive is in foreground, or as a floating
 *   TYPE_ACCESSIBILITY_OVERLAY card when OmniLive is controlling/viewing another app!
 * - Fully supports BOTH touch selection AND hands-free spoken selection via VoiceIntentParser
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
            val box = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(44, 38, 44, 52)
            }
            box.addView(TextView(activity).apply {
                text = "✦ AI 交互决策卡"
                textSize = 11.5f
                setTextColor(Color.parseColor("#38BDF8"))
                typeface = Typeface.DEFAULT_BOLD
            })
            box.addView(TextView(activity).apply {
                text = req.title
                textSize = 17.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
                setPadding(0, 8, 0, 8)
            })
            if (req.message.isNotBlank()) {
                box.addView(TextView(activity).apply {
                    text = req.message
                    textSize = 13f
                    setTextColor(Color.parseColor("#CBD5E1"))
                    setPadding(0, 0, 0, 14)
                })
            }
            if (req.allowVoice) {
                box.addView(TextView(activity).apply {
                    text = "🎙️ 可直接点击下方选项，或开口说「选第 1 个 / 取消」"
                    textSize = 11.5f
                    setTextColor(Color.parseColor("#6EE7B7"))
                    setPadding(0, 0, 0, 14)
                })
            }
            req.options.forEachIndexed { idx, opt ->
                val btn = AppCompatButton(activity).apply {
                    text = "${idx + 1}.  $opt"
                    textSize = 14f
                    isAllCaps = false
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    setTextColor(Color.WHITE)
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor("#16233B"))
                        cornerRadius = 24f
                        setStroke(2, Color.parseColor("#334155"))
                    }
                    setPadding(30, 26, 30, 26)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = 14 }
                    setOnClickListener {
                        dismissInternal()
                        onSelected(opt)
                    }
                }
                box.addView(btn)
            }
            val cancelBtn = AppCompatButton(activity).apply {
                text = "取消 / 不选择"
                textSize = 13f
                isAllCaps = false
                setTextColor(Color.parseColor("#FDA4AF"))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#3F1D2E"))
                    cornerRadius = 22f
                }
                setPadding(24, 22, 24, 22)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = 6 }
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
                    background = GradientDrawable().apply {
                        setColor(Color.argb(246, 11, 18, 34))
                        cornerRadius = dp(20).toFloat()
                        setStroke(dp(1), Color.parseColor("#38BDF8"))
                    }
                    elevation = dp(12).toFloat()
                }
                card.addView(TextView(serviceContext).apply {
                    text = "✦ AI 交互决策卡${if (req.allowVoice) " · 可口头选" else ""}"
                    textSize = 11f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Color.parseColor("#38BDF8"))
                })
                card.addView(TextView(serviceContext).apply {
                    text = req.title
                    textSize = 15f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Color.WHITE)
                    setPadding(0, dp(4), 0, dp(4))
                })
                if (req.message.isNotBlank()) {
                    card.addView(TextView(serviceContext).apply {
                        text = req.message
                        textSize = 12f
                        setTextColor(Color.parseColor("#CBD5E1"))
                        setPadding(0, 0, 0, dp(8))
                    })
                }
                req.options.forEachIndexed { idx, opt ->
                    card.addView(TextView(serviceContext).apply {
                        text = "${idx + 1}. $opt"
                        textSize = 13f
                        setTextColor(Color.WHITE)
                        setPadding(dp(12), dp(9), dp(12), dp(9))
                        background = GradientDrawable().apply {
                            setColor(Color.parseColor("#182844"))
                            cornerRadius = dp(12).toFloat()
                            setStroke(1, Color.parseColor("#334155"))
                        }
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = dp(6) }
                        setOnClickListener {
                            dismissInternal()
                            onSelected(opt)
                        }
                    })
                }
                card.addView(TextView(serviceContext).apply {
                    text = "取消"
                    textSize = 12f
                    gravity = Gravity.CENTER
                    setTextColor(Color.parseColor("#FDA4AF"))
                    setPadding(dp(10), dp(7), dp(10), dp(7))
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor("#3F1D2E"))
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
