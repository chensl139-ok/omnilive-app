package com.omnilive.app.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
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
 * Mossdive-inspired First-Run / 1-Tap Readiness Setup Wizard:
 * Shows live green-checkmark status for all 4 core mobile capabilities:
 * 1. Active Live Model API Key & live connectivity probe
 * 2. Microphone permission (full-duplex voice & barge-in)
 * 3. Accessibility service (Dynamic Island HUD, Cross-App Circle-to-Ask, AI Annotations & Phone Control)
 * 4. Battery optimization exemption (keeps background voice/screen-share alive on HyperOS/MIUI/HarmonyOS)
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
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(42, 36, 42, 52)
        }

        box.addView(TextView(activity).apply {
            text = "✦ OmniLive v3.0 就绪向导"
            textSize = 18.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
        })
        box.addView(TextView(activity).apply {
            text = "完成以下 4 项检查，即可解锁灵动胶囊、跨 App 圈画提问、AI 交互白板与精准手机操控。"
            textSize = 12.5f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, 8, 0, 20)
        })

        fun makeItemCard(
            title: String,
            subtitle: String,
            ready: Boolean,
            actionText: String,
            onAction: () -> Unit
        ): LinearLayout {
            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = GradientDrawable().apply {
                    setColor(Color.parseColor(if (ready) "#0F2422" else "#121C32"))
                    cornerRadius = 26f
                    setStroke(2, Color.parseColor(if (ready) "#10B981" else "#28354E"))
                }
                setPadding(28, 22, 28, 22)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = 16 }
            }
            val top = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            top.addView(TextView(activity).apply {
                text = if (ready) "✓" else "○"
                textSize = 16f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.parseColor(if (ready) "#34D399" else "#FBBF24"))
                setPadding(0, 0, 14, 0)
            })
            top.addView(TextView(activity).apply {
                text = title
                textSize = 14.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            top.addView(AppCompatButton(activity).apply {
                text = actionText
                textSize = 12f
                isAllCaps = false
                setTextColor(Color.parseColor(if (ready) "#6EE7B7" else "#04130B"))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor(if (ready) "#123430" else "#38BDF8"))
                    cornerRadius = 18f
                }
                minWidth = 0
                minimumWidth = 0
                minHeight = 0
                minimumHeight = 0
                setPadding(20, 12, 20, 12)
                setOnClickListener { onAction() }
            })
            card.addView(top)
            card.addView(TextView(activity).apply {
                text = subtitle
                textSize = 12f
                setTextColor(Color.parseColor("#94A3B8"))
                setPadding(30, 8, 0, 0)
            })
            return card
        }

        val spec = ProviderCatalog.byId(configStore.activeProviderId)
        val settings = configStore.getSettings(spec.id)
        val keyReady = settings.isConfigured()
        val micReady = ContextCompat.checkSelfPermission(activity, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val a11yReady = OmniAccessibilityService.isConnected()
        val batteryReady = isBatteryUnrestricted(activity)

        // 1. Model API Key + live test
        val tvProbeNote = TextView(activity).apply {
            textSize = 11.5f
            setTextColor(Color.parseColor("#7DD3FC"))
            setPadding(30, 6, 0, 0)
        }
        val keyCard = makeItemCard(
            title = "1. ${spec.name} API 密钥与连通性",
            subtitle = if (keyReady) "已配置本机密钥（零云端留存），可点击右侧一键测速。" else "尚未填写 API Key，请前往设置填入你的模型密钥。",
            ready = keyReady,
            actionText = if (keyReady) "一键测速" else "去填 Key"
        ) {
            if (!keyReady) {
                dialog.dismiss()
                onOpenSettings()
            } else {
                tvProbeNote.text = "正在测试 ${spec.name} 连通性..."
                activity.lifecycleScope.launch(Dispatchers.IO) {
                    val res = ConnectionTester.test(settings)
                    withContext(Dispatchers.Main) {
                        tvProbeNote.setTextColor(Color.parseColor(if (res.ok) "#6EE7B7" else "#FDA4AF"))
                        tvProbeNote.text = if (res.ok) "✓ ${res.summary}" else "✕ ${res.summary}"
                        if (res.ok && res.voices != null) onVoicesSynced(res.voices)
                    }
                }
            }
        }
        keyCard.addView(tvProbeNote)
        box.addView(keyCard)

        // 2. Microphone
        box.addView(makeItemCard(
            title = "2. 麦克风权限（全双工语音 & 打断）",
            subtitle = if (micReady) "已授予麦克风权限，支持扬声器与蓝牙耳机随时插话。" else "需要麦克风权限才能听取你的语音指令。",
            ready = micReady,
            actionText = if (micReady) "已就绪" else "一键授权"
        ) {
            if (!micReady) {
                dialog.dismiss()
                onRequestMic()
            } else {
                Toast.makeText(activity, "麦克风权限已就绪", Toast.LENGTH_SHORT).show()
            }
        })

        // 3. Accessibility & Dynamic Island HUD
        box.addView(makeItemCard(
            title = "3. 灵动胶囊 · 圈画提问 · AI 操控权限",
            subtitle = if (a11yReady) "无障碍服务已连接，支持跨 App 悬浮胶囊、圈画提问、屏幕指路与高精度操控。" else "开启系统无障碍中的「OmniLive AI 手机操控服务」即可解锁全套跨 App 能力。",
            ready = a11yReady,
            actionText = if (a11yReady) "已连接" else "去开启"
        ) {
            dialog.dismiss()
            phoneController.openAccessibilitySettings()
        })

        // 4. Battery optimization whitelist
        box.addView(makeItemCard(
            title = "4. 后台保活（忽略电池优化）",
            subtitle = if (batteryReady) "已加入电池白名单，后台共享屏幕与跨 App 操控更稳定。" else "建议开启无限制后台运行，防止切到游戏或其他 App 时断连。",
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
        val btnStart = AppCompatButton(activity).apply {
            text = if (allCoreReady) "✨ 全部核心已就绪 · 开始使用" else "完成并进入主界面"
            textSize = 14.5f
            typeface = Typeface.DEFAULT_BOLD
            isAllCaps = false
            setTextColor(Color.parseColor("#04130B"))
            background = GradientDrawable().apply {
                setColor(Color.parseColor(if (allCoreReady) "#34D399" else "#38BDF8"))
                cornerRadius = 26f
            }
            setPadding(24, 26, 24, 26)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 12 }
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
