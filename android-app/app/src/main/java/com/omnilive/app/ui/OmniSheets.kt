package com.omnilive.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.AppCompatButton
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.omnilive.app.R
import com.omnilive.app.core.DesignTokens
import com.omnilive.app.model.AppConfigStore
import com.omnilive.app.model.ConversationHistoryStore
import com.omnilive.app.model.ProviderCatalog
import com.omnilive.app.model.ProviderSettings
import com.omnilive.app.model.QuickPreset
import com.omnilive.app.model.QuickPresetStore
import com.omnilive.app.model.SavedSession
import com.omnilive.app.model.UserMemoryStore
import com.omnilive.app.model.VoiceItem
import com.omnilive.app.phone.OmniAccessibilityService
import com.omnilive.app.phone.PhoneAgentController
import com.omnilive.app.providers.ConnectionTester
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * Obsidian Titanium & Liquid Aurora BottomSheets (v3.1.0).
 * Every modal shares unified specular glass cards, champagne-gold hierarchy, drag handle, and crisp controls.
 */
object OmniSheets {

    private fun darkSpinnerAdapter(ctx: Context, labels: List<String>): ArrayAdapter<String> {
        return object : ArrayAdapter<String>(ctx, android.R.layout.simple_spinner_item, labels) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val tv = (convertView as? TextView) ?: TextView(ctx)
                tv.text = "${getItem(position).orEmpty()}   ▾"
                tv.textSize = 13.5f
                tv.setTextColor(DesignTokens.TEXT_PLATINUM)
                tv.setPadding(DesignTokens.dp(ctx, 14), DesignTokens.dp(ctx, 12), DesignTokens.dp(ctx, 14), DesignTokens.dp(ctx, 12))
                tv.gravity = Gravity.CENTER_VERTICAL
                return tv
            }

            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
                val tv = (convertView as? TextView) ?: TextView(ctx)
                tv.text = getItem(position).orEmpty()
                tv.textSize = 13.5f
                tv.setTextColor(DesignTokens.TEXT_PLATINUM)
                tv.setBackgroundColor(DesignTokens.SURFACE_GLASS)
                tv.setPadding(DesignTokens.dp(ctx, 16), DesignTokens.dp(ctx, 13), DesignTokens.dp(ctx, 16), DesignTokens.dp(ctx, 13))
                tv.gravity = Gravity.CENTER_VERTICAL
                return tv
            }
        }
    }

    private fun makeSheetContainer(ctx: Context): Pair<ScrollView, LinearLayout> {
        val scroll = ScrollView(ctx)
        val padH = DesignTokens.dp(ctx, 20)
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padH, DesignTokens.dp(ctx, 14), padH, DesignTokens.dp(ctx, 30))
        }
        box.addView(DesignTokens.sheetDragHandle(ctx))
        scroll.addView(box)
        return scroll to box
    }

    fun showProviderPicker(
        activity: AppCompatActivity,
        configStore: AppConfigStore,
        callState: String,
        onProviderSelected: (String, Boolean) -> Unit
    ) {
        val dialog = BottomSheetDialog(activity, R.style.OmniBottomSheet)
        val (scroll, box) = makeSheetContainer(activity)
        box.addView(DesignTokens.sheetEyebrow(activity, "MODEL GATEWAY · 6 PROVIDERS"))
        box.addView(DesignTokens.sheetTitle(activity, "选择实时多模态引擎"))
        box.addView(DesignTokens.sheetSubtitle(activity, "全协议原生直连，支持 MOSS-Live / OpenAI / Gemini / 豆包 / 通义千问 / 自定义接入。"))

        for (spec in ProviderCatalog.specs) {
            val cfg = configStore.getSettings(spec.id)
            val isActive = spec.id == configStore.activeProviderId
            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = DesignTokens.glassCard(
                    ctx = activity,
                    radiusDp = 18f,
                    strokeColor = if (isActive) DesignTokens.BORDER_GOLD else DesignTokens.BORDER_HAIRLINE,
                    strokeWidthDp = if (isActive) 1.5f else 1f,
                    topColor = if (isActive) 0xEB151E34.toInt() else 0xEB0E1525.toInt(),
                    bottomColor = 0xF2080C17.toInt()
                )
                setPadding(
                    DesignTokens.dp(activity, 16),
                    DesignTokens.dp(activity, 14),
                    DesignTokens.dp(activity, 16),
                    DesignTokens.dp(activity, 14)
                )
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = DesignTokens.dp(activity, 10) }
            }

            val topRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            topRow.addView(View(activity).apply {
                layoutParams = LinearLayout.LayoutParams(DesignTokens.dp(activity, 9), DesignTokens.dp(activity, 9)).apply {
                    marginEnd = DesignTokens.dp(activity, 9)
                }
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(spec.accentHex)
                }
            })
            topRow.addView(TextView(activity).apply {
                text = spec.name
                textSize = 15.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(if (isActive) DesignTokens.GOLD_CHAMPAGNE else DesignTokens.TEXT_PLATINUM)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            val configured = cfg.isConfigured()
            topRow.addView(TextView(activity).apply {
                text = if (configured) "已就绪" else "待配置"
                textSize = 10.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(if (configured) DesignTokens.EMERALD else DesignTokens.TEXT_MUTED)
                background = DesignTokens.glassPill(
                    activity,
                    if (configured) DesignTokens.FILL_EMERALD_SOFT else DesignTokens.SURFACE_ELEVATED,
                    if (configured) DesignTokens.BORDER_ACTIVE_EMERALD else DesignTokens.BORDER_HAIRLINE,
                    99f
                )
                setPadding(
                    DesignTokens.dp(activity, 9),
                    DesignTokens.dp(activity, 3),
                    DesignTokens.dp(activity, 9),
                    DesignTokens.dp(activity, 3)
                )
            })
            card.addView(topRow)

            val caps = buildList {
                if (spec.supportsVideoStream) add("实时视频流")
                if (spec.supportsScreenShare) add("屏幕共享")
                if (spec.supportsPhoneControl) add("手机操控")
                if (spec.supportsDynamicVoices) add("动态音色")
            }.joinToString(" · ")
            if (caps.isNotEmpty()) {
                card.addView(TextView(activity).apply {
                    text = caps
                    textSize = 11f
                    setTextColor(DesignTokens.AURORA_TEAL)
                    setPadding(DesignTokens.dp(activity, 18), DesignTokens.dp(activity, 5), 0, 0)
                })
            }
            card.addView(TextView(activity).apply {
                text = spec.description
                textSize = 12f
                setTextColor(DesignTokens.TEXT_MUTED)
                setPadding(DesignTokens.dp(activity, 18), DesignTokens.dp(activity, 4), 0, 0)
            })
            card.setOnClickListener {
                if (callState != "idle") {
                    Toast.makeText(activity, "请先挂断当前通话再切换模型引擎", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                configStore.activeProviderId = spec.id
                dialog.dismiss()
                onProviderSelected(spec.id, cfg.isConfigured())
            }
            box.addView(card)
        }
        dialog.setContentView(scroll)
        dialog.show()
    }

    fun showSettings(
        activity: AppCompatActivity,
        providerId: String,
        configStore: AppConfigStore,
        mossVoices: List<VoiceItem>,
        onVoicesSynced: (List<VoiceItem>) -> Unit,
        onSaved: (ProviderSettings, Boolean) -> Unit,
        onOpenSetupWizard: (() -> Unit)? = null,
        onOpenHistory: (() -> Unit)? = null,
        onOpenMemory: (() -> Unit)? = null,
        onOpenLogs: (() -> Unit)? = null
    ) {
        val spec = ProviderCatalog.byId(providerId)
        val cur = configStore.getSettings(providerId)
        val dialog = BottomSheetDialog(activity, R.style.OmniBottomSheet)
        val (scroll, box) = makeSheetContainer(activity)

        fun addLabel(title: String) {
            box.addView(TextView(activity).apply {
                text = title
                textSize = 11.5f
                typeface = Typeface.DEFAULT_BOLD
                letterSpacing = 0.04f
                setTextColor(DesignTokens.TEXT_SILVER)
                setPadding(DesignTokens.dp(activity, 2), DesignTokens.dp(activity, 14), 0, DesignTokens.dp(activity, 6))
            })
        }

        fun addInput(initial: String, hint: String, password: Boolean = false, multiline: Boolean = false): EditText {
            return EditText(activity).apply {
                setText(initial)
                this.hint = hint
                setTextColor(DesignTokens.TEXT_PLATINUM)
                setHintTextColor(DesignTokens.TEXT_DIM)
                background = DesignTokens.secondaryBtnDrawable(activity, DesignTokens.SURFACE_INPUT, DesignTokens.BORDER_HAIRLINE, 14f)
                setPadding(
                    DesignTokens.dp(activity, 14),
                    DesignTokens.dp(activity, 12),
                    DesignTokens.dp(activity, 14),
                    DesignTokens.dp(activity, 12)
                )
                textSize = 13.5f
                if (password) inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                if (multiline) minLines = 3
                box.addView(this)
            }
        }

        fun addSpinner(labels: List<String>, selectedIdx: Int): Spinner {
            return Spinner(activity).apply {
                adapter = darkSpinnerAdapter(activity, labels)
                setSelection(selectedIdx.coerceIn(0, (labels.size - 1).coerceAtLeast(0)))
                background = DesignTokens.secondaryBtnDrawable(activity, DesignTokens.SURFACE_INPUT, DesignTokens.BORDER_HAIRLINE, 14f)
                setPopupBackgroundDrawable(GradientDrawable().apply {
                    setColor(DesignTokens.SURFACE_GLASS)
                    cornerRadius = DesignTokens.dpF(activity, 16f)
                    setStroke(1, DesignTokens.BORDER_GOLD)
                })
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                setPadding(DesignTokens.dp(activity, 4), DesignTokens.dp(activity, 2), DesignTokens.dp(activity, 4), DesignTokens.dp(activity, 2))
                box.addView(this)
            }
        }

        box.addView(DesignTokens.sheetEyebrow(activity, "ENGINE CONFIGURATION · KEYSTORE AES-256"))
        box.addView(DesignTokens.sheetTitle(activity, "${spec.name} 参数配置"))
        box.addView(DesignTokens.sheetSubtitle(activity, "密钥通过本机 Android Keystore 硬件级 AES-256-GCM 加密存储，安装包绝不内置任何 API Key。"))

        if (onOpenSetupWizard != null || onOpenHistory != null || onOpenMemory != null || onOpenLogs != null) {
            val utilRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = DesignTokens.dp(activity, 10) }
            }
            fun addUtilBtn(title: String, tint: Int, cb: (() -> Unit)?) {
                if (cb == null) return
                utilRow.addView(TextView(activity).apply {
                    text = title
                    textSize = 11f
                    typeface = Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER
                    setTextColor(tint)
                    setPadding(DesignTokens.dp(activity, 6), DesignTokens.dp(activity, 9), DesignTokens.dp(activity, 6), DesignTokens.dp(activity, 9))
                    background = DesignTokens.glassPill(activity, 0xE6111829.toInt(), DesignTokens.BORDER_HAIRLINE, 12f)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (utilRow.childCount > 0) marginStart = DesignTokens.dp(activity, 5)
                    }
                    setOnClickListener {
                        dialog.dismiss()
                        cb()
                    }
                })
            }
            addUtilBtn("环境检查", DesignTokens.GOLD_CHAMPAGNE, onOpenSetupWizard)
            addUtilBtn("我的记忆", DesignTokens.AURORA_TEAL, onOpenMemory)
            addUtilBtn("会话历史", DesignTokens.TEXT_PLATINUM, onOpenHistory)
            addUtilBtn("协议日志", DesignTokens.SAPPHIRE, onOpenLogs)
            box.addView(utilRow)
        }

        addLabel(if (providerId == "moss_live") "平台 / API URL" else "WebSocket URL")
        val etUrl = addInput(if (providerId == "moss_live") cur.platformUrl else cur.wsUrl, "https://platform.moss.cn/ 或 wss://...")

        addLabel("API Key / Access Key")
        val etKey = addInput(cur.apiKey, "sk-...", password = true)

        val etAppId = if (providerId == "doubao_realtime") {
            addLabel("火山引擎 App ID (X-Api-App-ID)")
            addInput(cur.appId, "填入火山控制台 App ID")
        } else null
        val etAppKey = if (providerId == "doubao_realtime") {
            addLabel("App Key (X-Api-App-Key)")
            addInput(cur.appKey, "PlgvMymc7f3tQnJ6")
        } else null
        val etResourceId = if (providerId == "doubao_realtime") {
            addLabel("Resource ID (X-Api-Resource-Id)")
            addInput(cur.resourceId, "volc.speech.dialog")
        } else null

        addLabel("模型版本")
        val modelChoices = spec.models
        val spModel = addSpinner(
            modelChoices.map { it.second },
            modelChoices.indexOfFirst { it.first == cur.model }.coerceAtLeast(0)
        )
        val etCustomModel = if (providerId == "custom_realtime") {
            addLabel("自定义模型 ID")
            addInput(cur.model, "glm-realtime / step-1o-audio")
        } else null

        val apiModes = listOf("ga" to "GA 正式版协议（推荐）", "beta" to "Beta 兼容协议 (OpenAI-Beta)")
        val spApiMode = if (providerId == "openai_realtime" || providerId == "custom_realtime") {
            addLabel("Realtime 协议版本")
            addSpinner(apiModes.map { it.second }, apiModes.indexOfFirst { it.first == cur.apiMode }.coerceAtLeast(0))
        } else null

        val authModes = listOf("bearer" to "Header: Authorization Bearer", "query" to "Query 参数: ?api_key=...")
        val spAuthMode = if (providerId == "custom_realtime") {
            addLabel("鉴权方式")
            addSpinner(authModes.map { it.second }, authModes.indexOfFirst { it.first == cur.authMode }.coerceAtLeast(0))
        } else null

        val sampleRates = listOf(24000 to "24 kHz（OpenAI 标准）", 16000 to "16 kHz（国内常见）")
        val spSampleRate = if (providerId == "custom_realtime") {
            addLabel("音频采样率")
            addSpinner(sampleRates.map { it.second }, sampleRates.indexOfFirst { it.first == cur.sampleRate }.coerceAtLeast(0))
        } else null

        addLabel("默认音色")
        var activeVoices = if (providerId == "moss_live") mossVoices else spec.defaultVoices
        val spVoice = addSpinner(
            activeVoices.map { it.name },
            activeVoices.indexOfFirst { it.id == cur.voiceId }.coerceAtLeast(0)
        )

        val etPersona = if (providerId == "moss_live") {
            addLabel("助手称呼 / 人设名")
            addInput(cur.personaName, "MOSS")
        } else null

        val langChoices = listOf(
            "zh" to "中文 (zh)",
            "auto" to "自动识别 (auto)",
            "en" to "English (en)",
            "ja" to "日本語 (ja)",
            "ko" to "한국어 (ko)"
        )
        val spLang = if (providerId == "moss_live") {
            addLabel("回复语种")
            addSpinner(langChoices.map { it.second }, langChoices.indexOfFirst { it.first == cur.replyLanguage }.coerceAtLeast(0))
        } else null

        val scenarioChoices = listOf(
            "normal" to "均衡模式 (normal · 推荐)",
            "eager" to "灵敏打断 (eager · 响应更快)",
            "cautious" to "稳重抗噪 (cautious · 嘈杂环境)"
        )
        val spScenario = if (providerId == "moss_live") {
            addLabel("对话节奏与打断灵敏度")
            addSpinner(scenarioChoices.map { it.second }, scenarioChoices.indexOfFirst { it.first == cur.scenarioPreset }.coerceAtLeast(0))
        } else null

        addLabel("系统人设 / 指令")
        val etInst = addInput(cur.instructions, "你是自然亲切的实时语音助手...", multiline = true)

        fun buildDraft(): ProviderSettings {
            val urlVal = etUrl.text.toString().trim()
            val keyVal = etKey.text.toString().trim()
            val selectedModel = etCustomModel?.text?.toString()?.trim()?.ifBlank { cur.model }
                ?: modelChoices.getOrNull(spModel.selectedItemPosition)?.first ?: cur.model
            val selectedVoice = activeVoices.getOrNull(spVoice.selectedItemPosition)?.id ?: cur.voiceId
            val apiModeVal = spApiMode?.let { apiModes.getOrNull(it.selectedItemPosition)?.first } ?: cur.apiMode
            val authModeVal = spAuthMode?.let { authModes.getOrNull(it.selectedItemPosition)?.first } ?: cur.authMode
            val sampleRateVal = spSampleRate?.let { sampleRates.getOrNull(it.selectedItemPosition)?.first } ?: cur.sampleRate
            return if (providerId == "moss_live") {
                val (p, a, w) = ProviderCatalog.resolveMossEndpoints(urlVal)
                cur.copy(
                    platformUrl = p,
                    apiBaseUrl = a,
                    wsUrl = w,
                    apiKey = keyVal,
                    model = selectedModel,
                    voiceId = selectedVoice,
                    personaName = etPersona?.text?.toString()?.trim()?.ifBlank { "MOSS" } ?: cur.personaName,
                    replyLanguage = spLang?.let { langChoices.getOrNull(it.selectedItemPosition)?.first } ?: cur.replyLanguage,
                    scenarioPreset = spScenario?.let { scenarioChoices.getOrNull(it.selectedItemPosition)?.first } ?: cur.scenarioPreset,
                    instructions = etInst.text.toString()
                )
            } else {
                cur.copy(
                    wsUrl = urlVal,
                    apiKey = keyVal,
                    model = selectedModel,
                    voiceId = selectedVoice,
                    apiMode = apiModeVal,
                    authMode = authModeVal,
                    sampleRate = sampleRateVal,
                    appId = etAppId?.text?.toString()?.trim() ?: cur.appId,
                    appKey = etAppKey?.text?.toString()?.trim()?.ifBlank { cur.appKey } ?: cur.appKey,
                    resourceId = etResourceId?.text?.toString()?.trim()?.ifBlank { cur.resourceId } ?: cur.resourceId,
                    instructions = etInst.text.toString()
                )
            }
        }

        val tvTestStatus = TextView(activity).apply {
            textSize = 12.5f
            setPadding(DesignTokens.dp(activity, 14), DesignTokens.dp(activity, 11), DesignTokens.dp(activity, 14), DesignTokens.dp(activity, 11))
            background = DesignTokens.glassCard(activity, 14f)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = DesignTokens.dp(activity, 14) }
        }
        box.addView(tvTestStatus)

        val btnTest = DesignTokens.actionButton(
            ctx = activity,
            title = "一键测试连通性与延迟",
            bg = DesignTokens.secondaryBtnDrawable(activity, DesignTokens.SURFACE_ELEVATED, DesignTokens.BORDER_GOLD, 15f),
            textColor = DesignTokens.GOLD_CHAMPAGNE,
            bold = true,
            topMarginDp = 16
        )
        btnTest.setOnClickListener {
            val draft = buildDraft()
            tvTestStatus.visibility = View.VISIBLE
            tvTestStatus.setTextColor(DesignTokens.TEXT_SILVER)
            tvTestStatus.text = "正在探测 ${spec.name} 实时链路..."
            btnTest.isEnabled = false
            activity.lifecycleScope.launch(Dispatchers.IO) {
                val res = ConnectionTester.test(draft)
                withContext(Dispatchers.Main) {
                    btnTest.isEnabled = true
                    tvTestStatus.setTextColor(if (res.ok) DesignTokens.EMERALD else DesignTokens.CRIMSON)
                    tvTestStatus.text = if (res.ok) "✓ ${res.summary}" else "✕ ${res.summary}"
                    if (res.ok && res.voices != null && providerId == "moss_live") {
                        activeVoices = res.voices
                        onVoicesSynced(res.voices)
                        val prevId = draft.voiceId
                        spVoice.adapter = darkSpinnerAdapter(activity, activeVoices.map { it.name })
                        spVoice.setSelection(activeVoices.indexOfFirst { it.id == prevId }.coerceAtLeast(0))
                    }
                }
            }
        }
        box.addView(btnTest)

        val btnSave = DesignTokens.actionButton(
            ctx = activity,
            title = "保存引擎配置",
            bg = DesignTokens.primaryCtaDrawable(activity),
            textColor = DesignTokens.BG_OBSIDIAN,
            bold = true,
            topMarginDp = 10
        )
        btnSave.setOnClickListener {
            val updated = buildDraft()
            val voiceChanged = updated.voiceId != cur.voiceId
            configStore.saveSettings(updated)
            onSaved(updated, voiceChanged)
            dialog.dismiss()
        }
        box.addView(btnSave)

        dialog.setContentView(scroll)
        dialog.show()
    }

    fun showVoiceQuickPicker(
        activity: AppCompatActivity,
        providerId: String,
        currentVoiceId: String,
        voices: List<VoiceItem>,
        onVoicePicked: (VoiceItem) -> Unit
    ) {
        val dialog = BottomSheetDialog(activity, R.style.OmniBottomSheet)
        val (scroll, box) = makeSheetContainer(activity)
        box.addView(DesignTokens.sheetEyebrow(activity, "VOICE STUDIO · LIVE SWITCH"))
        box.addView(DesignTokens.sheetTitle(activity, "实时切换声线音色"))
        if (providerId != "moss_live") {
            box.addView(DesignTokens.sheetSubtitle(activity, "当前厂商音色将在下次建立连接时生效（MOSS-Live 支持通话中无感秒切）。"))
        } else {
            box.addView(DesignTokens.sheetSubtitle(activity, "已同步 ${voices.size} 个可用音色，点击即刻无感切换。"))
        }
        for (v in voices) {
            val selected = v.id == currentVoiceId
            val btn = DesignTokens.actionButton(
                ctx = activity,
                title = if (selected) "●  ${v.name}  （当前使用）" else v.name,
                bg = if (selected) {
                    DesignTokens.secondaryBtnDrawable(activity, DesignTokens.FILL_GOLD_SOFT, DesignTokens.BORDER_GOLD, 15f)
                } else {
                    DesignTokens.secondaryBtnDrawable(activity, DesignTokens.SURFACE_GLASS, DesignTokens.BORDER_HAIRLINE, 15f)
                },
                textColor = if (selected) DesignTokens.GOLD_CHAMPAGNE else DesignTokens.TEXT_PLATINUM,
                bold = selected,
                topMarginDp = 8
            )
            btn.setOnClickListener {
                onVoicePicked(v)
                dialog.dismiss()
            }
            box.addView(btn)
        }
        dialog.setContentView(scroll)
        dialog.show()
    }

    fun showHistorySheet(
        activity: AppCompatActivity,
        historyStore: ConversationHistoryStore,
        onReplaySession: (SavedSession) -> Unit,
        onResumeSession: ((SavedSession) -> Unit)? = null
    ) {
        val dialog = BottomSheetDialog(activity, R.style.OmniBottomSheet)
        val (scroll, box) = makeSheetContainer(activity)
        val df = SimpleDateFormat("MM-dd HH:mm", Locale.US)

        box.addView(DesignTokens.sheetEyebrow(activity, "SESSION ARCHIVE"))
        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        headerRow.addView(DesignTokens.sheetTitle(activity, "会话历史归档").apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        val btnClearAll = AppCompatButton(activity).apply {
            text = "清空"
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            isAllCaps = false
            stateListAnimator = null
            setTextColor(DesignTokens.CRIMSON)
            background = DesignTokens.glassPill(activity, DesignTokens.FILL_CRIMSON_SOFT, 0x44FB7185, 14f)
            minWidth = 0; minimumWidth = 0; minHeight = 0; minimumHeight = 0
            setPadding(DesignTokens.dp(activity, 12), DesignTokens.dp(activity, 6), DesignTokens.dp(activity, 12), DesignTokens.dp(activity, 6))
        }
        headerRow.addView(btnClearAll)
        box.addView(headerRow)

        val etSearch = EditText(activity).apply {
            hint = "搜索历史对话或操控记录..."
            setTextColor(DesignTokens.TEXT_PLATINUM)
            setHintTextColor(DesignTokens.TEXT_DIM)
            background = DesignTokens.secondaryBtnDrawable(activity, DesignTokens.SURFACE_INPUT, DesignTokens.BORDER_HAIRLINE, 14f)
            setPadding(DesignTokens.dp(activity, 14), DesignTokens.dp(activity, 11), DesignTokens.dp(activity, 14), DesignTokens.dp(activity, 11))
            textSize = 13.5f
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = DesignTokens.dp(activity, 14)
                bottomMargin = DesignTokens.dp(activity, 14)
            }
        }
        box.addView(etSearch)

        val listBox = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        box.addView(listBox)

        fun renderList(query: String) {
            listBox.removeAllViews()
            val sessions = historyStore.search(query)
            if (sessions.isEmpty()) {
                listBox.addView(TextView(activity).apply {
                    text = if (query.isBlank()) "暂无历史会话。通话结束后将自动归档至本机。" else "未找到包含「$query」的会话。"
                    textSize = 13f
                    setTextColor(DesignTokens.TEXT_MUTED)
                    setPadding(DesignTokens.dp(activity, 6), DesignTokens.dp(activity, 20), DesignTokens.dp(activity, 6), DesignTokens.dp(activity, 20))
                })
                return
            }
            for (s in sessions) {
                val card = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    background = DesignTokens.glassCard(activity, 16f)
                    setPadding(DesignTokens.dp(activity, 15), DesignTokens.dp(activity, 13), DesignTokens.dp(activity, 15), DesignTokens.dp(activity, 12))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = DesignTokens.dp(activity, 10) }
                }
                card.addView(TextView(activity).apply {
                    text = s.previewTitle
                    textSize = 14.5f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(DesignTokens.TEXT_PLATINUM)
                })
                val mm = s.durationSec / 60
                val ss = s.durationSec % 60
                val actCount = s.messages.count { it.role == "action" }
                card.addView(TextView(activity).apply {
                    text = "${df.format(Date(s.startedAtMs))} · ${s.providerName} · ${"%02d:%02d".format(mm, ss)} · ${s.messages.size} 条" +
                        if (actCount > 0) "（含 $actCount 步操控）" else ""
                    textSize = 11.5f
                    setTextColor(DesignTokens.TEXT_MUTED)
                    setPadding(0, DesignTokens.dp(activity, 5), 0, DesignTokens.dp(activity, 10))
                })

                val btnRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
                fun mkSmall(label: String, fill: Int, stroke: Int, fg: Int, onClick: () -> Unit): AppCompatButton {
                    return AppCompatButton(activity).apply {
                        text = label
                        textSize = 11.5f
                        typeface = Typeface.DEFAULT_BOLD
                        isAllCaps = false
                        stateListAnimator = null
                        setTextColor(fg)
                        background = DesignTokens.glassPill(activity, fill, stroke, 12f)
                        minHeight = 0; minimumHeight = 0
                        setPadding(DesignTokens.dp(activity, 10), DesignTokens.dp(activity, 8), DesignTokens.dp(activity, 10), DesignTokens.dp(activity, 8))
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                            marginEnd = DesignTokens.dp(activity, 7)
                        }
                        setOnClickListener { onClick() }
                    }
                }
                if (onResumeSession != null) {
                    btnRow.addView(mkSmall("继续聊", DesignTokens.FILL_EMERALD_SOFT, DesignTokens.BORDER_ACTIVE_EMERALD, DesignTokens.EMERALD) {
                        dialog.dismiss()
                        onResumeSession(s)
                    })
                }
                btnRow.addView(mkSmall("回看", DesignTokens.FILL_GOLD_SOFT, DesignTokens.BORDER_GOLD, DesignTokens.GOLD_CHAMPAGNE) {
                    dialog.dismiss()
                    onReplaySession(s)
                })
                btnRow.addView(mkSmall("复制 MD", DesignTokens.SURFACE_ELEVATED, DesignTokens.BORDER_HAIRLINE, DesignTokens.TEXT_SILVER) {
                    val md = ConversationHistoryStore.exportAsMarkdown(s)
                    val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("OmniLiveSession", md))
                    Toast.makeText(activity, "已复制会话 Markdown", Toast.LENGTH_SHORT).show()
                })
                btnRow.addView(mkSmall("删除", DesignTokens.FILL_CRIMSON_SOFT, 0x44FB7185, DesignTokens.CRIMSON) {
                    historyStore.deleteSession(s.id)
                    renderList(etSearch.text.toString())
                })
                card.addView(btnRow)
                listBox.addView(card)
            }
        }

        btnClearAll.setOnClickListener {
            historyStore.clearAll()
            renderList("")
            Toast.makeText(activity, "已清空历史记录", Toast.LENGTH_SHORT).show()
        }
        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                renderList(s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        renderList("")
        dialog.setContentView(scroll)
        dialog.show()
    }

    fun showPresetEditor(
        activity: AppCompatActivity,
        presetStore: QuickPresetStore,
        editing: QuickPreset? = null,
        onUpdated: () -> Unit
    ) {
        val dialog = BottomSheetDialog(activity, R.style.OmniBottomSheet)
        val (scroll, box) = makeSheetContainer(activity)
        box.addView(DesignTokens.sheetEyebrow(activity, "QUICK SCENE BUILDER"))
        box.addView(DesignTokens.sheetTitle(activity, if (editing == null) "新建快捷场景卡" else "编辑快捷场景卡"))
        box.addView(DesignTokens.sheetSubtitle(activity, "打造专属一键直达工作流，自动匹配矢量徽标与视觉动效。"))

        fun addField(label: String, initial: String, hint: String, multi: Boolean = false): EditText {
            box.addView(TextView(activity).apply {
                text = label
                textSize = 11.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(DesignTokens.TEXT_SILVER)
                setPadding(DesignTokens.dp(activity, 2), DesignTokens.dp(activity, 12), 0, DesignTokens.dp(activity, 6))
            })
            return EditText(activity).apply {
                setText(initial)
                this.hint = hint
                setTextColor(DesignTokens.TEXT_PLATINUM)
                setHintTextColor(DesignTokens.TEXT_DIM)
                background = DesignTokens.secondaryBtnDrawable(activity, DesignTokens.SURFACE_INPUT, DesignTokens.BORDER_HAIRLINE, 14f)
                setPadding(DesignTokens.dp(activity, 14), DesignTokens.dp(activity, 11), DesignTokens.dp(activity, 14), DesignTokens.dp(activity, 11))
                textSize = 13.5f
                if (multi) minLines = 3
                box.addView(this)
            }
        }

        val etTitle = addField("场景标题", editing?.title ?: "", "例如：微信查未读 / 每日日程播报")
        val etSubtitle = addField("副标题说明", editing?.subtitle ?: "", "例如：一键自动查看并语音总结重点")
        val etPrompt = addField(
            "派发给 AI 的指令内容",
            editing?.promptText ?: "",
            "例如：帮我打开微信，看看有没有未读消息并简短念给我听。",
            multi = true
        )

        val btnSave = DesignTokens.actionButton(
            ctx = activity,
            title = "保存快捷场景",
            bg = DesignTokens.primaryCtaDrawable(activity),
            textColor = DesignTokens.BG_OBSIDIAN,
            bold = true,
            topMarginDp = 18
        )
        btnSave.setOnClickListener {
            val title = etTitle.text.toString().trim()
            val prompt = etPrompt.text.toString().trim()
            if (title.isEmpty()) {
                Toast.makeText(activity, "请填写场景标题", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val preset = QuickPreset(
                id = editing?.id ?: "custom_${UUID.randomUUID().toString().take(8)}",
                emoji = editing?.emoji ?: "✦",
                title = title,
                subtitle = etSubtitle.text.toString().trim().ifEmpty { prompt.take(20) },
                actionType = editing?.actionType?.takeIf { editing.builtIn && it != "prompt" } ?: "prompt",
                promptText = prompt,
                builtIn = editing?.builtIn ?: false
            )
            presetStore.upsertPreset(preset)
            onUpdated()
            dialog.dismiss()
            Toast.makeText(activity, "快捷场景已保存", Toast.LENGTH_SHORT).show()
        }
        box.addView(btnSave)

        if (editing != null) {
            box.addView(DesignTokens.actionButton(
                ctx = activity,
                title = "删除此卡片",
                bg = DesignTokens.secondaryBtnDrawable(activity, DesignTokens.FILL_CRIMSON_SOFT, 0x44FB7185, 14f),
                textColor = DesignTokens.CRIMSON,
                bold = true,
                topMarginDp = 10
            ).apply {
                setOnClickListener {
                    presetStore.deletePreset(editing.id)
                    onUpdated()
                    dialog.dismiss()
                    Toast.makeText(activity, "已删除卡片", Toast.LENGTH_SHORT).show()
                }
            })
        }

        box.addView(DesignTokens.actionButton(
            ctx = activity,
            title = "恢复默认场景卡",
            bg = DesignTokens.secondaryBtnDrawable(activity, DesignTokens.SURFACE_ELEVATED, DesignTokens.BORDER_HAIRLINE, 14f),
            textColor = DesignTokens.TEXT_MUTED,
            bold = false,
            topMarginDp = 10
        ).apply {
            setOnClickListener {
                presetStore.resetDefaults()
                onUpdated()
                dialog.dismiss()
                Toast.makeText(activity, "已恢复默认场景卡", Toast.LENGTH_SHORT).show()
            }
        })

        dialog.setContentView(scroll)
        dialog.show()
    }

    fun showPhoneControlSheet(
        activity: AppCompatActivity,
        configStore: AppConfigStore,
        phoneController: PhoneAgentController,
        onStateChanged: () -> Unit,
        onOpenSetupWizard: (() -> Unit)? = null
    ) {
        val dialog = BottomSheetDialog(activity, R.style.OmniBottomSheet)
        val (scroll, box) = makeSheetContainer(activity)
        val a11yOk = OmniAccessibilityService.isConnected()

        box.addView(DesignTokens.sheetEyebrow(activity, "PHONE AGENT 4.0 & SAFETY GUARD · v5.0"))
        box.addView(DesignTokens.sheetTitle(activity, "AI 手机操控与安全中心"))

        val statusCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = DesignTokens.glassCard(
                ctx = activity,
                radiusDp = 16f,
                strokeColor = if (a11yOk) DesignTokens.BORDER_ACTIVE_EMERALD else DesignTokens.BORDER_GOLD,
                topColor = if (a11yOk) 0xEB0B1F1E.toInt() else 0xEB1D1810.toInt(),
                bottomColor = 0xF2080C17.toInt()
            )
            setPadding(DesignTokens.dp(activity, 14), DesignTokens.dp(activity, 13), DesignTokens.dp(activity, 14), DesignTokens.dp(activity, 13))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = DesignTokens.dp(activity, 12)
                bottomMargin = DesignTokens.dp(activity, 12)
            }
        }
        statusCard.addView(TextView(activity).apply {
            text = if (a11yOk) "● 无障碍操控核心已就绪" else "○ 无障碍操控服务尚未开启"
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(if (a11yOk) DesignTokens.EMERALD else DesignTokens.GOLD_CHAMPAGNE)
        })
        statusCard.addView(TextView(activity).apply {
            text = "0.1 秒原生系统直调（手电筒/闹钟/倒计时/音量/导航）· 跨页搜索框两阶段聚焦 · 确定性杀后台 · 支付/卸载硬护栏 · 3倍狙击精校 已常驻守护。"
            textSize = 11.5f
            setTextColor(DesignTokens.TEXT_MUTED)
            setLineSpacing(DesignTokens.dpF(activity, 2f), 1f)
            setPadding(0, DesignTokens.dp(activity, 5), 0, 0)
        })
        box.addView(statusCard)

        if (onOpenSetupWizard != null) {
            box.addView(DesignTokens.actionButton(
                ctx = activity,
                title = "打开 4 项环境就绪向导",
                bg = DesignTokens.secondaryBtnDrawable(activity, DesignTokens.FILL_GOLD_SOFT, DesignTokens.BORDER_GOLD, 14f),
                textColor = DesignTokens.GOLD_CHAMPAGNE,
                bold = true,
                topMarginDp = 4
            ).apply {
                setOnClickListener {
                    dialog.dismiss()
                    onOpenSetupWizard()
                }
            })
        }

        box.addView(DesignTokens.actionButton(
            ctx = activity,
            title = if (a11yOk) "前往系统无障碍设置" else "一键前往开启无障碍操控权限",
            bg = DesignTokens.primaryCtaDrawable(activity),
            textColor = DesignTokens.BG_OBSIDIAN,
            bold = true,
            topMarginDp = 10
        ).apply { setOnClickListener { phoneController.openAccessibilitySettings() } })

        box.addView(DesignTokens.actionButton(
            ctx = activity,
            title = if (configStore.phoneControlEnabled) "AI 语音操控已开启（点击暂停）" else "AI 语音操控已暂停（点击开启）",
            bg = DesignTokens.secondaryBtnDrawable(activity, DesignTokens.SURFACE_ELEVATED, DesignTokens.BORDER_HAIRLINE, 14f),
            textColor = DesignTokens.TEXT_PLATINUM,
            bold = false,
            topMarginDp = 10
        ).apply {
            setOnClickListener {
                configStore.phoneControlEnabled = !configStore.phoneControlEnabled
                onStateChanged()
                dialog.dismiss()
                Toast.makeText(activity, if (configStore.phoneControlEnabled) "已开启 AI 操控手机" else "已暂停 AI 操控手机", Toast.LENGTH_SHORT).show()
            }
        })

        box.addView(TextView(activity).apply {
            text = "SAFETY POLICY · 安全确认策略"
            textSize = 10.5f
            letterSpacing = 0.12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(DesignTokens.GOLD_CHAMPAGNE)
            setPadding(0, DesignTokens.dp(activity, 18), 0, DesignTokens.dp(activity, 4))
        })
        val modes = listOf("tiered" to "分级确认（推荐 · 高敏拦截）", "confirm_all" to "全部操作均需确认", "auto_all" to "全自动免确认（保留支付硬护栏）")
        for ((key, label) in modes) {
            val active = configStore.safetyMode == key
            box.addView(DesignTokens.actionButton(
                ctx = activity,
                title = if (active) "●  $label" else label,
                bg = if (active) {
                    DesignTokens.secondaryBtnDrawable(activity, DesignTokens.FILL_EMERALD_SOFT, DesignTokens.BORDER_ACTIVE_EMERALD, 14f)
                } else {
                    DesignTokens.secondaryBtnDrawable(activity, DesignTokens.SURFACE_GLASS, DesignTokens.BORDER_HAIRLINE, 14f)
                },
                textColor = if (active) DesignTokens.EMERALD else DesignTokens.TEXT_SILVER,
                bold = active,
                topMarginDp = 7
            ).apply {
                setOnClickListener {
                    configStore.safetyMode = key
                    Toast.makeText(activity, "已切换为：$label", Toast.LENGTH_SHORT).show()
                    dialog.dismiss()
                }
            })
        }

        val logHeader = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, DesignTokens.dp(activity, 18), 0, DesignTokens.dp(activity, 8))
        }
        logHeader.addView(TextView(activity).apply {
            text = "AUDIT TRAIL · 操控审计日志"
            textSize = 10.5f
            letterSpacing = 0.12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(DesignTokens.TEXT_SILVER)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        val tvLogs = TextView(activity).apply {
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTextColor(DesignTokens.TEXT_MUTED)
            background = DesignTokens.glassCard(activity, 14f)
            setPadding(DesignTokens.dp(activity, 14), DesignTokens.dp(activity, 12), DesignTokens.dp(activity, 14), DesignTokens.dp(activity, 12))
        }
        fun refreshLogs() {
            tvLogs.text = synchronized(phoneController.recentActions) {
                phoneController.recentActions.takeLast(18).reversed().joinToString("\n") {
                    "[${it.status}] ${it.summary} ${it.detail}"
                }.ifBlank { "暂无操控记录。通话中可直接说「打开设置滚动找关于手机」或「打开白板讲欧拉公式」。" }
            }
        }
        logHeader.addView(TextView(activity).apply {
            text = "清空"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(DesignTokens.CRIMSON)
            setPadding(DesignTokens.dp(activity, 10), DesignTokens.dp(activity, 4), DesignTokens.dp(activity, 4), DesignTokens.dp(activity, 4))
            setOnClickListener {
                phoneController.clearActionLogs()
                refreshLogs()
            }
        })
        box.addView(logHeader)
        refreshLogs()
        box.addView(tvLogs)

        dialog.setContentView(scroll)
        dialog.show()
    }

    fun showDebugLogs(
        activity: AppCompatActivity,
        debugLogs: MutableList<String>
    ) {
        val dialog = BottomSheetDialog(activity, R.style.OmniBottomSheet)
        val (scroll, box) = makeSheetContainer(activity)
        box.addView(DesignTokens.sheetEyebrow(activity, "PROTOCOL TELEMETRY"))
        box.addView(DesignTokens.sheetTitle(activity, "实时协议与连接日志"))
        val content = synchronized(debugLogs) {
            debugLogs.takeLast(160).joinToString("\n").ifBlank { "暂无日志" }
        }
        box.addView(DesignTokens.actionButton(
            ctx = activity,
            title = "复制全部协议日志",
            bg = DesignTokens.secondaryBtnDrawable(activity, DesignTokens.FILL_GOLD_SOFT, DesignTokens.BORDER_GOLD, 14f),
            textColor = DesignTokens.GOLD_CHAMPAGNE,
            bold = true,
            topMarginDp = 12
        ).apply {
            setOnClickListener {
                val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("OmniLiveLogs", content))
                Toast.makeText(activity, "已复制协议日志到剪贴板", Toast.LENGTH_SHORT).show()
            }
        })
        box.addView(TextView(activity).apply {
            text = content
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(DesignTokens.TEXT_MUTED)
            background = DesignTokens.glassCard(activity, 14f)
            setPadding(DesignTokens.dp(activity, 14), DesignTokens.dp(activity, 12), DesignTokens.dp(activity, 14), DesignTokens.dp(activity, 12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = DesignTokens.dp(activity, 12) }
        })
        dialog.setContentView(scroll)
        dialog.show()
    }

    /**
     * Unified All-Scenes & Custom Preset Drawer (keeps Home screen serene with Top-4 cards only).
     */
    fun showAllPresetsSheet(
        activity: AppCompatActivity,
        presetStore: QuickPresetStore,
        onLaunch: (QuickPreset) -> Unit,
        onChanged: () -> Unit
    ) {
        val dialog = BottomSheetDialog(activity, R.style.OmniBottomSheet)
        val (scroll, box) = makeSheetContainer(activity)
        box.addView(DesignTokens.sheetEyebrow(activity, "QUICK SCENES & AGENT PRESETS"))
        box.addView(DesignTokens.sheetTitle(activity, "全部快捷场景"))
        box.addView(DesignTokens.sheetSubtitle(activity, "点击立即触发，长按可编辑或删除；前 4 项自动呈现在极简首页。"))

        box.addView(DesignTokens.actionButton(
            ctx = activity,
            title = "+ 新建自定义场景",
            bg = DesignTokens.secondaryBtnDrawable(activity, DesignTokens.FILL_GOLD_SOFT, DesignTokens.BORDER_GOLD, 14f),
            textColor = DesignTokens.GOLD_CHAMPAGNE,
            bold = true,
            topMarginDp = 0
        ).apply {
            setOnClickListener {
                dialog.dismiss()
                showPresetEditor(activity, presetStore, null) { onChanged() }
            }
        })

        for (p in presetStore.listPresets()) {
            val visual = DesignTokens.presetVisualSpec(p)
            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = DesignTokens.glassCard(activity, 16f, visual.borderTint)
                setPadding(DesignTokens.dp(activity, 13), DesignTokens.dp(activity, 12), DesignTokens.dp(activity, 13), DesignTokens.dp(activity, 12))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = DesignTokens.dp(activity, 10) }
                setOnClickListener {
                    dialog.dismiss()
                    onLaunch(p)
                }
                setOnLongClickListener {
                    dialog.dismiss()
                    showPresetEditor(activity, presetStore, p) { onChanged() }
                    true
                }
            }
            card.addView(DesignTokens.iconSquircle(activity, visual.iconRes, visual.tintColor, visual.badgeFillColor, 34, 17))
            val txtCol = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = DesignTokens.dp(activity, 12)
                }
            }
            txtCol.addView(TextView(activity).apply {
                text = p.title
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(DesignTokens.TEXT_PLATINUM)
            })
            txtCol.addView(TextView(activity).apply {
                text = p.subtitle.ifBlank { p.promptText.take(36) }
                textSize = 11.5f
                setTextColor(DesignTokens.TEXT_MUTED)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            card.addView(txtCol)
            box.addView(card)
        }
        dialog.setContentView(scroll)
        dialog.show()
    }

    /**
     * Long-Term User Memory Vault Manager (v5.0.0):
     * View, add, enable/pause, or delete local private preferences & Phone Agent rules.
     */
    fun showMemorySheet(
        activity: AppCompatActivity,
        memoryStore: UserMemoryStore,
        onChanged: () -> Unit = {}
    ) {
        val dialog = BottomSheetDialog(activity, R.style.OmniBottomSheet)
        val (scroll, box) = makeSheetContainer(activity)

        box.addView(DesignTokens.sheetEyebrow(activity, "MEMORY VAULT · LOCAL ONLY"))
        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        headerRow.addView(DesignTokens.sheetTitle(activity, "我的长期记忆").apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        val btnClearAll = AppCompatButton(activity).apply {
            text = "清空"
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            isAllCaps = false
            stateListAnimator = null
            setTextColor(DesignTokens.CRIMSON)
            background = DesignTokens.glassPill(activity, DesignTokens.FILL_CRIMSON_SOFT, 0x44FB7185, 14f)
            minWidth = 0; minimumWidth = 0; minHeight = 0; minimumHeight = 0
            setPadding(DesignTokens.dp(activity, 12), DesignTokens.dp(activity, 6), DesignTokens.dp(activity, 12), DesignTokens.dp(activity, 6))
        }
        headerRow.addView(btnClearAll)
        box.addView(headerRow)
        box.addView(DesignTokens.sheetSubtitle(activity, "保存在本机私密档案，通话中对 AI 说「记住…」即可自动入库，并跨所有实时模型自动生效。"))

        val categories = listOf(
            "app_rule" to "控机规则",
            "preference" to "个人偏好",
            "habit" to "日常习惯",
            "fact" to "个人事实"
        )
        val spCategory = Spinner(activity).apply {
            adapter = darkSpinnerAdapter(activity, categories.map { it.second })
            background = DesignTokens.secondaryBtnDrawable(activity, DesignTokens.SURFACE_INPUT, DesignTokens.BORDER_HAIRLINE, 14f)
            setPopupBackgroundDrawable(GradientDrawable().apply {
                setColor(DesignTokens.SURFACE_GLASS)
                cornerRadius = DesignTokens.dpF(activity, 16f)
                setStroke(1, DesignTokens.BORDER_GOLD)
            })
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = DesignTokens.dp(activity, 10) }
        }
        box.addView(spCategory)

        val addRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = DesignTokens.dp(activity, 8)
                bottomMargin = DesignTokens.dp(activity, 14)
            }
        }
        val etNew = EditText(activity).apply {
            hint = "例如：清后台永远保留微信和支付宝"
            setTextColor(DesignTokens.TEXT_PLATINUM)
            setHintTextColor(DesignTokens.TEXT_DIM)
            background = DesignTokens.secondaryBtnDrawable(activity, DesignTokens.SURFACE_INPUT, DesignTokens.BORDER_HAIRLINE, 14f)
            setPadding(DesignTokens.dp(activity, 13), DesignTokens.dp(activity, 10), DesignTokens.dp(activity, 13), DesignTokens.dp(activity, 10))
            textSize = 13f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = DesignTokens.dp(activity, 8)
            }
        }
        val btnAdd = AppCompatButton(activity).apply {
            text = "记住"
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            isAllCaps = false
            stateListAnimator = null
            setTextColor(DesignTokens.BG_OBSIDIAN)
            background = DesignTokens.primaryCtaDrawable(activity)
            minWidth = 0; minimumWidth = 0; minHeight = 0; minimumHeight = 0
            setPadding(DesignTokens.dp(activity, 16), DesignTokens.dp(activity, 10), DesignTokens.dp(activity, 16), DesignTokens.dp(activity, 10))
        }
        addRow.addView(etNew)
        addRow.addView(btnAdd)
        box.addView(addRow)

        val listBox = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        box.addView(listBox)

        fun renderItems() {
            listBox.removeAllViews()
            val all = memoryStore.listAll()
            if (all.isEmpty()) {
                listBox.addView(TextView(activity).apply {
                    text = "暂无长期记忆。可在上方手动添加，或在通话中直接告诉 AI：「记住我习惯用高德导航」。"
                    textSize = 13f
                    setTextColor(DesignTokens.TEXT_MUTED)
                    setPadding(DesignTokens.dp(activity, 6), DesignTokens.dp(activity, 18), DesignTokens.dp(activity, 6), DesignTokens.dp(activity, 18))
                })
                return
            }
            for (item in all) {
                val badgeTint = when (item.category) {
                    "app_rule" -> DesignTokens.EMERALD
                    "habit" -> DesignTokens.SAPPHIRE
                    "fact" -> DesignTokens.AURORA_TEAL
                    else -> DesignTokens.GOLD_CHAMPAGNE
                }
                val card = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    background = DesignTokens.glassCard(
                        ctx = activity,
                        radiusDp = 16f,
                        strokeColor = if (item.enabled) DesignTokens.BORDER_HAIRLINE else 0x22FFFFFF
                    )
                    alpha = if (item.enabled) 1f else 0.55f
                    setPadding(DesignTokens.dp(activity, 14), DesignTokens.dp(activity, 12), DesignTokens.dp(activity, 14), DesignTokens.dp(activity, 11))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = DesignTokens.dp(activity, 9) }
                }
                val top = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                top.addView(TextView(activity).apply {
                    text = item.categoryLabel()
                    textSize = 10.5f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(badgeTint)
                    background = DesignTokens.glassPill(activity, 0x1F38BDF8, 0x33FFFFFF, 10f)
                    setPadding(DesignTokens.dp(activity, 8), DesignTokens.dp(activity, 2), DesignTokens.dp(activity, 8), DesignTokens.dp(activity, 2))
                })
                top.addView(View(activity).apply {
                    layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
                })
                top.addView(TextView(activity).apply {
                    text = if (item.enabled) "生效中" else "已暂停"
                    textSize = 11f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(if (item.enabled) DesignTokens.EMERALD else DesignTokens.TEXT_MUTED)
                    setPadding(DesignTokens.dp(activity, 10), DesignTokens.dp(activity, 4), DesignTokens.dp(activity, 10), DesignTokens.dp(activity, 4))
                    setOnClickListener {
                        memoryStore.toggleEnabled(item.id)
                        onChanged()
                        renderItems()
                    }
                })
                top.addView(TextView(activity).apply {
                    text = "删除"
                    textSize = 11f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(DesignTokens.CRIMSON)
                    setPadding(DesignTokens.dp(activity, 8), DesignTokens.dp(activity, 4), DesignTokens.dp(activity, 2), DesignTokens.dp(activity, 4))
                    setOnClickListener {
                        memoryStore.deleteById(item.id)
                        onChanged()
                        renderItems()
                    }
                })
                card.addView(top)
                card.addView(TextView(activity).apply {
                    text = item.content
                    textSize = 13.5f
                    setTextColor(DesignTokens.TEXT_PLATINUM)
                    setPadding(0, DesignTokens.dp(activity, 7), 0, 0)
                })
                listBox.addView(card)
            }
        }

        btnAdd.setOnClickListener {
            val txt = etNew.text.toString().trim()
            if (txt.isEmpty()) {
                Toast.makeText(activity, "请输入要记住的内容", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val cat = categories.getOrNull(spCategory.selectedItemPosition)?.first ?: "preference"
            memoryStore.saveMemory(cat, txt)
            etNew.setText("")
            onChanged()
            renderItems()
            Toast.makeText(activity, "已存入本机长期记忆", Toast.LENGTH_SHORT).show()
        }
        btnClearAll.setOnClickListener {
            memoryStore.clearAll()
            onChanged()
            renderItems()
            Toast.makeText(activity, "已清空全部长期记忆", Toast.LENGTH_SHORT).show()
        }

        renderItems()
        dialog.setContentView(scroll)
        dialog.show()
    }
}
