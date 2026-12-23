package com.omnilive.app.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.AppCompatButton
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.omnilive.app.R
import com.omnilive.app.core.DesignTokens
import com.omnilive.app.model.AppConfigStore
import com.omnilive.app.model.ProviderCatalog
import com.omnilive.app.model.VoiceItem
import com.omnilive.app.phone.OmniAccessibilityService
import com.omnilive.app.phone.PhoneAgentController
import com.omnilive.app.providers.ConnectionTester
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Obsidian Titanium 4-Step Readiness Setup Wizard (v3.1.0).
 */
object SetupWizardSheet {

    private const val PREF_SETUP_DISMISSED = "setup_wizard_v3_seen"

    fun shouldAutoShow(context: Context, configStore: AppConfigStore): Boolean {
        val prefs = context.getSharedPreferences("omnilive_ui_v3", Context.MODE_PRIVATE)
        if (prefs.getBoolean(PREF_SETUP_DISMISSED, false)) return false
        val cfgOk = configStore.getSettings(configStore.activeProviderId).isConfigured()
        val micOk = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val a11yOk = OmniAccessibilityService.isConnected()
        return !(cfgOk && micOk && a11yOk)
    }

    fun markSeen(context: Context) {
        context.getSharedPreferences("omnilive_ui_v3", Context.MODE_PRIVATE)
            .edit().putBoolean(PREF_SETUP_DISMISSED, true).apply()
    }

    fun isBatteryUnrestricted(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
        return pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    fun show(
        activity: AppCompatActivity,
        configStore: AppConfigStore,
        phoneController: PhoneAgentController,
        onOpenSettings: () -> Unit,
        onRequestMic: () -> Unit,
        onVoicesSynced: (List<VoiceItem>) -> Unit
    ) {
        val dialog = BottomSheetDialog(activity, R.style.OmniBottomSheet)
        val scroll = ScrollView(activity)
        val padH = DesignTokens.dp(activity, 20)
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padH, DesignTokens.dp(activity, 14), padH, DesignTokens.dp(activity, 28))
        }

        box.addView(DesignTokens.sheetDragHandle(activity))
        box.addView(DesignTokens.sheetEyebrow(activity, "SYSTEM READINESS · v3.1"))
        box.addView(DesignTokens.sheetTitle(activity, "OmniLive 环境就绪检查"))
        box.addView(DesignTokens.sheetSubtitle(activity, "完成以下 4 项核心配置，即可全开灵动胶囊、跨 App 圈画提问、AI 交互白板与高精度操控。"))

        fun makeItemCard(
            iconRes: Int,
            title: String,
            subtitle: String,
            ready: Boolean,
            actionText: String,
            onAction: () -> Unit
        ): LinearLayout {
            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = DesignTokens.glassCard(
                    ctx = activity,
                    radiusDp = 18f,
                    strokeColor = if (ready) DesignTokens.BORDER_ACTIVE_EMERALD else DesignTokens.BORDER_HAIRLINE,
                    topColor = if (ready) 0xEB0B1F1E.toInt() else 0xEB111829.toInt(),
                    bottomColor = if (ready) 0xF2071416.toInt() else 0xF20A0F1C.toInt()
                )
                setPadding(
                    DesignTokens.dp(activity, 14),
                    DesignTokens.dp(activity, 13),
                    DesignTokens.dp(activity, 14),
                    DesignTokens.dp(activity, 13)
                )
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = DesignTokens.dp(activity, 10) }
            }
            val top = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            top.addView(
                DesignTokens.iconSquircle(
                    ctx = activity,
                    iconRes = iconRes,
                    tintColor = if (ready) DesignTokens.EMERALD else DesignTokens.GOLD_CHAMPAGNE,
                    fillColor = if (ready) DesignTokens.FILL_EMERALD_SOFT else DesignTokens.FILL_GOLD_SOFT,
                    sizeDp = 30,
                    iconSizeDp = 16
                ).apply {
                    (layoutParams as LinearLayout.LayoutParams).marginEnd = DesignTokens.dp(activity, 10)
                }
            )
            top.addView(TextView(activity).apply {
                text = title
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(DesignTokens.TEXT_PLATINUM)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            top.addView(AppCompatButton(activity).apply {
                text = actionText
                textSize = 11.5f
                typeface = Typeface.DEFAULT_BOLD
                isAllCaps = false
                stateListAnimator = null
                setTextColor(if (ready) DesignTokens.EMERALD else DesignTokens.BG_OBSIDIAN)
                background = if (ready) {
                    DesignTokens.glassPill(activity, DesignTokens.FILL_EMERALD_SOFT, DesignTokens.BORDER_ACTIVE_EMERALD, 12f)
                } else {
                    DesignTokens.primaryCtaDrawable(activity, radiusDp = 12f)
                }
                minWidth = 0
                minimumWidth = 0
                minHeight = 0
                minimumHeight = 0
                setPadding(
                    DesignTokens.dp(activity, 12),
                    DesignTokens.dp(activity, 7),
                    DesignTokens.dp(activity, 12),
                    DesignTokens.dp(activity, 7)
                )
                setOnClickListener { onAction() }
            })
            card.addView(top)
            card.addView(TextView(activity).apply {
                text = subtitle
                textSize = 12f
                setTextColor(DesignTokens.TEXT_MUTED)
                setLineSpacing(DesignTokens.dpF(activity, 2f), 1f)
                setPadding(DesignTokens.dp(activity, 40), DesignTokens.dp(activity, 6), 0, 0)
            })
            return card
        }

        val spec = ProviderCatalog.byId(configStore.activeProviderId)
        val settings = configStore.getSettings(spec.id)
        val keyReady = settings.isConfigured()
        val micReady = ContextCompat.checkSelfPermission(activity, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val a11yReady = OmniAccessibilityService.isConnected()
        val batteryReady = isBatteryUnrestricted(activity)

        val tvProbeNote = TextView(activity).apply {
            textSize = 11.5f
            setTextColor(DesignTokens.SAPPHIRE)
            setPadding(DesignTokens.dp(activity, 40), DesignTokens.dp(activity, 5), 0, 0)
            visibility = android.view.View.GONE
        }
        val keyCard = makeItemCard(
            iconRes = R.drawable.ic_sparkle,
            title = "1. ${spec.name} 密钥与连通性",
            subtitle = if (keyReady) "本机已配置 API Key（零云端留存），可一键测速同步音色。" else "尚未配置 API Key，请前往设置填入你的模型密钥。",
            ready = keyReady,
            actionText = if (keyReady) "一键测速" else "去配置"
        ) {
            if (!keyReady) {
                dialog.dismiss()
                onOpenSettings()
            } else {
                tvProbeNote.visibility = android.view.View.VISIBLE
                tvProbeNote.setTextColor(DesignTokens.GOLD_CHAMPAGNE)
                tvProbeNote.text = "正在探测 ${spec.name} 延迟与音色..."
                activity.lifecycleScope.launch(Dispatchers.IO) {
                    val res = ConnectionTester.test(settings)
                    withContext(Dispatchers.Main) {
                        tvProbeNote.setTextColor(if (res.ok) DesignTokens.EMERALD else DesignTokens.CRIMSON)
                        tvProbeNote.text = if (res.ok) "✓ ${res.summary}" else "✕ ${res.summary}"
                        if (res.ok && res.voices != null) onVoicesSynced(res.voices)
                    }
                }
            }
        }
        keyCard.addView(tvProbeNote)
        box.addView(keyCard)

        box.addView(makeItemCard(
            iconRes = R.drawable.ic_mic,
            title = "2. 麦克风权限（全双工语音 & 打断）",
            subtitle = if (micReady) "已授权，支持扬声器与蓝牙耳机随时插话。" else "需要麦克风权限以开启实时全双工语音。",
            ready = micReady,
            actionText = if (micReady) "已就绪" else "去授权"
        ) {
            if (!micReady) {
                dialog.dismiss()
                onRequestMic()
            } else {
                Toast.makeText(activity, "麦克风权限已就绪", Toast.LENGTH_SHORT).show()
            }
        })

        box.addView(makeItemCard(
            iconRes = R.drawable.ic_phone_agent,
            title = "3. 灵动胶囊 · 圈画提问 · AI 操控",
            subtitle = if (a11yReady) "无障碍服务已连接，全套跨 App 悬浮与精准操控已激活。" else "开启系统无障碍中的「OmniLive AI 手机操控服务」解锁全能力。",
            ready = a11yReady,
            actionText = if (a11yReady) "已连接" else "去开启"
        ) {
            dialog.dismiss()
            phoneController.openAccessibilitySettings()
        })

        box.addView(makeItemCard(
            iconRes = R.drawable.ic_shield_check,
            title = "4. 后台保活（忽略电池优化）",
            subtitle = if (batteryReady) "已加入电池白名单，跨 App 盯屏与操控持续稳定。" else "建议设为无限制后台运行，防止切到游戏或其他 App 时休眠。",
            ready = batteryReady,
            actionText = if (batteryReady) "已优化" else "去设置"
        ) {
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                        data = Uri.parse("package:${activity.packageName}")
                    }
                    activity.startActivity(intent)
                }
            }.onFailure {
                runCatching {
                    activity.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                }
            }
        })

        val allCoreReady = keyReady && micReady && a11yReady
        val btnStart = DesignTokens.actionButton(
            ctx = activity,
            title = if (allCoreReady) "全部核心已就绪 · 进入 OmniLive" else "完成并返回主界面",
            bg = if (allCoreReady) DesignTokens.emeraldCtaDrawable(activity) else DesignTokens.primaryCtaDrawable(activity),
            textColor = DesignTokens.BG_OBSIDIAN,
            bold = true,
            topMarginDp = 8
        ).apply {
            setOnClickListener {
                markSeen(activity)
                dialog.dismiss()
            }
        }
        box.addView(btnStart)

        scroll.addView(box)
        dialog.setContentView(scroll)
        dialog.show()
    }
}
