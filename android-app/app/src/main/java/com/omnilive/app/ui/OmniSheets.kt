package com.omnilive.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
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
import com.omnilive.app.model.AppConfigStore
import com.omnilive.app.model.ConversationHistoryStore
import com.omnilive.app.model.ProviderCatalog
import com.omnilive.app.model.ProviderSettings
import com.omnilive.app.model.QuickPreset
import com.omnilive.app.model.QuickPresetStore
import com.omnilive.app.model.SavedSession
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
 * Modular, dark-themed BottomSheet dialogs for OmniLive v2.0.0:
 * Provider Picker, Complete Multi-Provider Settings (+ 1-tap Connection Test),
 * Conversation History Archive, Custom Preset Editor, In-Call Quick Voice Switcher,
 * Phone Agent & Hard-Guardrail Center, and Protocol Debug Logs.
 */
object OmniSheets {

    private fun styledBtn(
        ctx: Context,
        title: String,
        bgHex: String,
        fgHex: String = "#FFFFFF",
        topMarginPx: Int = 14
    ): AppCompatButton = AppCompatButton(ctx).apply {
        text = title
        textSize = 13.5f
        isAllCaps = false
        setTextColor(Color.parseColor(fgHex))
        background = GradientDrawable().apply {
            setColor(Color.parseColor(bgHex))
            cornerRadius = 24f
        }
        setPadding(24, 22, 24, 22)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = topMarginPx }
    }

    private fun darkSpinnerAdapter(ctx: Context, labels: List<String>): ArrayAdapter<String> {
        return object : ArrayAdapter<String>(ctx, android.R.layout.simple_spinner_item, labels) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val tv = (convertView as? TextView) ?: TextView(ctx)
                tv.text = "${getItem(position).orEmpty()}   ▾"
                tv.textSize = 13.5f
                tv.setTextColor(Color.parseColor("#F8FAFC"))
                tv.setPadding(24, 22, 24, 22)
                tv.gravity = Gravity.CENTER_VERTICAL
                return tv
            }

            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
                val tv = (convertView as? TextView) ?: TextView(ctx)
                tv.text = getItem(position).orEmpty()
                tv.textSize = 13.5f
                tv.setTextColor(Color.parseColor("#F8FAFC"))
                tv.setBackgroundColor(Color.parseColor("#111B33"))
                tv.setPadding(32, 26, 32, 26)
                tv.gravity = Gravity.CENTER_VERTICAL
                return tv
            }
        }
    }

    private fun makeSheetContainer(ctx: Context): Pair<ScrollView, LinearLayout> {
        val scroll = ScrollView(ctx)
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 36, 40, 56)
        }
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
        box.addView(TextView(activity).apply {
            text = "选择 Live 实时模型"
            textSize = 18f
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, 20)
        })

        for (spec in ProviderCatalog.specs) {
            val cfg = configStore.getSettings(spec.id)
            val isActive = spec.id == configStore.activeProviderId
            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = GradientDrawable().apply {
                    setColor(Color.parseColor(if (isActive) "#152642" else "#121B30"))
                    cornerRadius = 28f
                    setStroke(if (isActive) 3 else 1, if (isActive) spec.accentHex else Color.parseColor("#28354E"))
                }
                setPadding(32, 26, 32, 26)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = 18 }
            }
            val statusTag = if (cfg.isConfigured()) "已配置 · 直连" else "待填 Key"
            card.addView(TextView(activity).apply {
                text = "${spec.name}   [$statusTag]"
                textSize = 15.5f
                setTextColor(if (isActive) Color.parseColor("#38BDF8") else Color.WHITE)
            })
            val caps = buildList {
                if (spec.supportsVideoStream) add("实时视频")
                if (spec.supportsScreenShare) add("屏幕共享")
                if (spec.supportsPhoneControl) add("手机操控")
                if (spec.supportsDynamicVoices) add("动态音色")
            }.joinToString(" · ")
            if (caps.isNotEmpty()) {
                card.addView(TextView(activity).apply {
                    text = caps
                    textSize = 11f
                    setTextColor(Color.parseColor("#6EE7B7"))
                    setPadding(0, 6, 0, 0)
                })
            }
            card.addView(TextView(activity).apply {
                text = spec.description
                textSize = 12f
                setTextColor(Color.parseColor("#94A3B8"))
                setPadding(0, 6, 0, 0)
            })
            card.setOnClickListener {
                if (callState != "idle") {
                    Toast.makeText(activity, "请先挂断当前通话再切换模型厂商", Toast.LENGTH_SHORT).show()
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
        onSaved: (ProviderSettings, Boolean) -> Unit
    ) {
        val spec = ProviderCatalog.byId(providerId)
        val cur = configStore.getSettings(providerId)
        val dialog = BottomSheetDialog(activity, R.style.OmniBottomSheet)
        val (scroll, box) = makeSheetContainer(activity)

        fun addLabel(title: String) {
            box.addView(TextView(activity).apply {
                text = title
                textSize = 12.5f
                setTextColor(Color.parseColor("#CBD5E1"))
                setPadding(0, 18, 0, 6)
            })
        }

        fun addInput(initial: String, hint: String, password: Boolean = false, multiline: Boolean = false): EditText {
            return EditText(activity).apply {
                setText(initial)
                this.hint = hint
                setTextColor(Color.WHITE)
                setHintTextColor(Color.parseColor("#64748B"))
                setBackgroundResource(R.drawable.bg_card)
                setPadding(28, 22, 28, 22)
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
                setBackgroundResource(R.drawable.bg_card)
                setPopupBackgroundDrawable(GradientDrawable().apply {
                    setColor(Color.parseColor("#111B33"))
                    cornerRadius = 24f
                    setStroke(2, Color.parseColor("#334155"))
                })
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                setPadding(8, 2, 8, 2)
                box.addView(this)
            }
        }

        box.addView(TextView(activity).apply {
            text = "${spec.name} 配置（零云端留存，仅保存在本机）"
            textSize = 16.5f
            setTextColor(Color.WHITE)
        })

        addLabel(if (providerId == "moss_live") "平台 / API URL" else "WebSocket URL")
        val etUrl = addInput(if (providerId == "moss_live") cur.platformUrl else cur.wsUrl, "https://platform.moss.cn/ 或 wss://...")

        addLabel("API Key / Access Key")
        val etKey = addInput(cur.apiKey, "sk-...", password = true)

        // Doubao-specific credentials (previously missing in UI!)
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

        addLabel("模型")
        val modelChoices = spec.models
        val spModel = addSpinner(
            modelChoices.map { it.second },
            modelChoices.indexOfFirst { it.first == cur.model }.coerceAtLeast(0)
        )
        val etCustomModel = if (providerId == "custom_realtime") {
            addLabel("自定义模型 ID")
            addInput(cur.model, "glm-realtime / step-1o-audio")
        } else null

        // OpenAI & Custom protocol mode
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

        addLabel("音色")
        var activeVoices = if (providerId == "moss_live") mossVoices else spec.defaultVoices
        val spVoice = addSpinner(
            activeVoices.map { it.name },
            activeVoices.indexOfFirst { it.id == cur.voiceId }.coerceAtLeast(0)
        )

        // MOSS-Live advanced settings (previously hidden!)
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

        // One-tap Connection Test result box
        val tvTestStatus = TextView(activity).apply {
            textSize = 12.5f
            setPadding(24, 18, 24, 18)
            setBackgroundResource(R.drawable.bg_card)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 18 }
        }
        box.addView(tvTestStatus)

        val btnTest = styledBtn(activity, "⚡ 一键测试连通性", "#1E293B", "#7DD3FC", 20)
        btnTest.setOnClickListener {
            val draft = buildDraft()
            tvTestStatus.visibility = View.VISIBLE
            tvTestStatus.setTextColor(Color.parseColor("#CBD5E1"))
            tvTestStatus.text = "正在测试 ${spec.name} 连通性..."
            btnTest.isEnabled = false
            activity.lifecycleScope.launch(Dispatchers.IO) {
                val res = ConnectionTester.test(draft)
                withContext(Dispatchers.Main) {
                    btnTest.isEnabled = true
                    tvTestStatus.setTextColor(Color.parseColor(if (res.ok) "#6EE7B7" else "#FDA4AF"))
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

        val btnSave = styledBtn(activity, "保存配置", "#38BDF8", "#070911", 14)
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
        box.addView(TextView(activity).apply {
            text = "通话中实时切换音色"
            textSize = 17.5f
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, 16)
        })
        if (providerId != "moss_live") {
            box.addView(TextView(activity).apply {
                text = "当前厂商音色将在下次连接生效（MOSS-Live 支持通话中秒切音色）。"
                textSize = 12f
                setTextColor(Color.parseColor("#94A3B8"))
                setPadding(0, 0, 0, 16)
            })
        }
        for (v in voices) {
            val selected = v.id == currentVoiceId
            val btn = styledBtn(
                activity,
                if (selected) "● ${v.name}（当前）" else v.name,
                if (selected) "#0E7490" else "#162038",
                if (selected) "#FFFFFF" else "#E2E8F0",
                10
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
        onReplaySession: (SavedSession) -> Unit
    ) {
        val dialog = BottomSheetDialog(activity, R.style.OmniBottomSheet)
        val (scroll, box) = makeSheetContainer(activity)
        val df = SimpleDateFormat("MM-dd HH:mm", Locale.US)

        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        headerRow.addView(TextView(activity).apply {
            text = "会话历史归档"
            textSize = 18f
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        val btnClearAll = AppCompatButton(activity).apply {
            text = "清空全部"
            textSize = 12f
            isAllCaps = false
            setTextColor(Color.parseColor("#FDA4AF"))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#3F1D2E"))
                cornerRadius = 20f
            }
            setPadding(20, 10, 20, 10)
        }
        headerRow.addView(btnClearAll)
        box.addView(headerRow)

        val etSearch = EditText(activity).apply {
            hint = "搜索历史对话或操控关键词..."
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#64748B"))
            setBackgroundResource(R.drawable.bg_card)
            setPadding(28, 20, 28, 20)
            textSize = 13.5f
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 16; bottomMargin = 16 }
        }
        box.addView(etSearch)

        val listBox = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        box.addView(listBox)

        fun renderList(query: String) {
            listBox.removeAllViews()
            val sessions = historyStore.search(query)
            if (sessions.isEmpty()) {
                listBox.addView(TextView(activity).apply {
                    text = if (query.isBlank()) "暂无历史会话。通话结束后会自动保存在本机。" else "未找到包含「$query」的历史会话。"
                    textSize = 13f
                    setTextColor(Color.parseColor("#94A3B8"))
                    setPadding(12, 24, 12, 24)
                })
                return
            }
            for (s in sessions) {
                val card = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setBackgroundResource(R.drawable.bg_card)
                    setPadding(28, 22, 28, 20)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = 16 }
                }
                card.addView(TextView(activity).apply {
                    text = s.previewTitle
                    textSize = 14.5f
                    setTextColor(Color.WHITE)
                })
                val mm = s.durationSec / 60
                val ss = s.durationSec % 60
                val actCount = s.messages.count { it.role == "action" }
                card.addView(TextView(activity).apply {
                    text = "${df.format(Date(s.startedAtMs))} · ${s.providerName} · ${"%02d:%02d".format(mm, ss)} · ${s.messages.size} 条消息" +
                        if (actCount > 0) "（含 $actCount 步操控）" else ""
                    textSize = 11.5f
                    setTextColor(Color.parseColor("#94A3B8"))
                    setPadding(0, 6, 0, 12)
                })

                val btnRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
                fun mkSmall(label: String, bg: String, fg: String, onClick: () -> Unit): AppCompatButton {
                    return AppCompatButton(activity).apply {
                        text = label
                        textSize = 12f
                        isAllCaps = false
                        setTextColor(Color.parseColor(fg))
                        background = GradientDrawable().apply {
                            setColor(Color.parseColor(bg))
                            cornerRadius = 18f
                        }
                        setPadding(16, 10, 16, 10)
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                            marginEnd = 10
                        }
                        setOnClickListener { onClick() }
                    }
                }
                btnRow.addView(mkSmall("回看", "#0E7490", "#FFFFFF") {
                    dialog.dismiss()
                    onReplaySession(s)
                })
                btnRow.addView(mkSmall("复制 Markdown", "#1E293B", "#7DD3FC") {
                    val md = ConversationHistoryStore.exportAsMarkdown(s)
                    val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("OmniLiveSession", md))
                    Toast.makeText(activity, "已复制会话 Markdown", Toast.LENGTH_SHORT).show()
                })
                btnRow.addView(mkSmall("删除", "#3F1D2E", "#FDA4AF") {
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
        box.addView(TextView(activity).apply {
            text = if (editing == null) "新建快捷场景卡" else "编辑快捷场景卡"
            textSize = 17.5f
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, 12)
        })

        fun addField(label: String, initial: String, hint: String, multi: Boolean = false): EditText {
            box.addView(TextView(activity).apply {
                text = label
                textSize = 12.5f
                setTextColor(Color.parseColor("#CBD5E1"))
                setPadding(0, 14, 0, 6)
            })
            return EditText(activity).apply {
                setText(initial)
                this.hint = hint
                setTextColor(Color.WHITE)
                setHintTextColor(Color.parseColor("#64748B"))
                setBackgroundResource(R.drawable.bg_card)
                setPadding(24, 20, 24, 20)
                textSize = 13.5f
                if (multi) minLines = 3
                box.addView(this)
            }
        }

        val etEmoji = addField("图标 Emoji", editing?.emoji ?: "⚡", "例如 ⚡ / 💬 / 🗺️ / 🎵")
        val etTitle = addField("标题", editing?.title ?: "", "例如：微信查未读 / 导航回家")
        val etSubtitle = addField("副标题说明", editing?.subtitle ?: "", "例如：一键自动查看并摘要未读消息")
        val etPrompt = addField(
            "一键派发给 AI 的指令内容",
            editing?.promptText ?: "",
            "例如：帮我打开微信，看看有没有未读消息并念给我听。",
            multi = true
        )

        val btnSave = styledBtn(activity, "保存快捷场景", "#38BDF8", "#070911", 24)
        btnSave.setOnClickListener {
            val title = etTitle.text.toString().trim()
            val prompt = etPrompt.text.toString().trim()
            if (title.isEmpty()) {
                Toast.makeText(activity, "请填写标题", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val preset = QuickPreset(
                id = editing?.id ?: "custom_${UUID.randomUUID().toString().take(8)}",
                emoji = etEmoji.text.toString().trim().ifEmpty { "⚡" },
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
            val btnDel = styledBtn(activity, "删除此卡片", "#3F1D2E", "#FDA4AF", 12)
            btnDel.setOnClickListener {
                presetStore.deletePreset(editing.id)
                onUpdated()
                dialog.dismiss()
                Toast.makeText(activity, "已删除卡片", Toast.LENGTH_SHORT).show()
            }
            box.addView(btnDel)
        }

        val btnReset = styledBtn(activity, "恢复全部默认场景卡", "#1E293B", "#94A3B8", 12)
        btnReset.setOnClickListener {
            presetStore.resetDefaults()
            onUpdated()
            dialog.dismiss()
            Toast.makeText(activity, "已恢复默认场景卡", Toast.LENGTH_SHORT).show()
        }
        box.addView(btnReset)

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

        box.addView(TextView(activity).apply {
            text = "手机操控 & 安全护栏中心 (v3.0)"
            textSize = 17.5f
            setTextColor(Color.WHITE)
        })
        box.addView(TextView(activity).apply {
            text = "无障碍操控服务：${if (a11yOk) "✓ 已连接（支持灵动胶囊 / 圈画提问 / AI 屏幕指路 / 3倍狙击 / 滚动查找）" else "✕ 未开启（点击下方前往系统设置开启「OmniLive AI 手机操控服务」）"}"
            textSize = 12.5f
            setTextColor(if (a11yOk) Color.parseColor("#6EE7B7") else Color.parseColor("#FDE68A"))
            setPadding(0, 12, 0, 8)
        })
        box.addView(TextView(activity).apply {
            text = "🛡️ 支付/充值/密码硬护栏 + PasteGuard 剪贴板保护 + 喊「停」急停均已常驻生效。"
            textSize = 11.5f
            setTextColor(Color.parseColor("#93C5FD"))
            setPadding(0, 0, 0, 14)
        })

        if (onOpenSetupWizard != null) {
            box.addView(styledBtn(activity, "✨ 打开 4 项环境就绪向导", "#0C4A6E", "#7DD3FC", 4).apply {
                setOnClickListener {
                    dialog.dismiss()
                    onOpenSetupWizard()
                }
            })
        }

        box.addView(styledBtn(
            activity,
            if (a11yOk) "前往系统无障碍设置" else "一键前往开启无障碍操控权限",
            "#38BDF8",
            "#070911",
            4
        ).apply { setOnClickListener { phoneController.openAccessibilitySettings() } })

        box.addView(styledBtn(
            activity,
            if (configStore.phoneControlEnabled) "当前：允许 AI 语音操控手机（点此暂停）" else "当前：已暂停 AI 操控（点此开启）",
            "#1E293B",
            "#FFFFFF",
            12
        ).apply {
            setOnClickListener {
                configStore.phoneControlEnabled = !configStore.phoneControlEnabled
                onStateChanged()
                dialog.dismiss()
                Toast.makeText(activity, if (configStore.phoneControlEnabled) "已开启 AI 操控手机" else "已暂停 AI 操控手机", Toast.LENGTH_SHORT).show()
            }
        })

        box.addView(TextView(activity).apply {
            text = "安全确认策略"
            textSize = 13f
            setTextColor(Color.parseColor("#CBD5E1"))
            setPadding(0, 22, 0, 4)
        })
        val modes = listOf("tiered" to "分级确认（推荐）", "confirm_all" to "全部操作需确认", "auto_all" to "全自动免确认（含支付硬护栏）")
        for ((key, label) in modes) {
            val active = configStore.safetyMode == key
            box.addView(styledBtn(
                activity,
                if (active) "● $label" else label,
                if (active) "#0E7490" else "#162038",
                "#FFFFFF",
                8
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
            setPadding(0, 22, 0, 8)
        }
        logHeader.addView(TextView(activity).apply {
            text = "最近操控审计记录"
            textSize = 13f
            setTextColor(Color.parseColor("#CBD5E1"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        val tvLogs = TextView(activity).apply {
            textSize = 11.5f
            setTextColor(Color.parseColor("#94A3B8"))
            setBackgroundResource(R.drawable.bg_card)
            setPadding(24, 20, 24, 20)
        }
        fun refreshLogs() {
            tvLogs.text = synchronized(phoneController.recentActions) {
                phoneController.recentActions.takeLast(18).reversed().joinToString("\n") {
                    "[${it.status}] ${it.summary} ${it.detail}"
                }.ifBlank { "暂无操控记录。通话中可直接说「打开设置滚动找关于手机」「打开微信」等。" }
            }
        }
        logHeader.addView(TextView(activity).apply {
            text = "清空"
            textSize = 12f
            setTextColor(Color.parseColor("#FDA4AF"))
            setPadding(16, 4, 8, 4)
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
        box.addView(TextView(activity).apply {
            text = "实时协议与连接日志"
            textSize = 16.5f
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, 12)
        })
        val content = synchronized(debugLogs) {
            debugLogs.takeLast(160).joinToString("\n").ifBlank { "暂无日志" }
        }
        box.addView(styledBtn(activity, "复制全部日志", "#1E293B", "#7DD3FC", 0).apply {
            setOnClickListener {
                val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("OmniLiveLogs", content))
                Toast.makeText(activity, "已复制协议日志到剪贴板", Toast.LENGTH_SHORT).show()
            }
        })
        box.addView(TextView(activity).apply {
            text = content
            textSize = 11f
            setTextColor(Color.parseColor("#94A3B8"))
            setBackgroundResource(R.drawable.bg_card)
            setPadding(22, 18, 22, 18)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 14 }
        })
        dialog.setContentView(scroll)
        dialog.show()
    }
}
