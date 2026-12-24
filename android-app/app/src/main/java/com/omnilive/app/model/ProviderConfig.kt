package com.omnilive.app.model

import android.content.Context
import org.json.JSONObject
import java.net.URI

data class VoiceItem(val id: String, val name: String)

data class ProviderSpec(
    val id: String,
    val name: String,
    val vendor: String,
    val accentHex: Int,
    val description: String,
    val models: List<Pair<String, String>>,
    val defaultVoices: List<VoiceItem>,
    val supportsVideoStream: Boolean,
    val supportsScreenShare: Boolean,
    val supportsPhoneControl: Boolean,
    val supportsDynamicVoices: Boolean
)

data class ProviderSettings(
    val providerId: String,
    val platformUrl: String = "",
    val wsUrl: String = "",
    val apiBaseUrl: String = "",
    val apiKey: String = "",
    val model: String = "",
    val voiceId: String = "",
    val instructions: String = "",
    val personaName: String = "MOSS",
    val replyLanguage: String = "zh",
    val scenarioPreset: String = "normal",
    val apiMode: String = "ga",
    val authMode: String = "bearer",
    val sampleRate: Int = 24000,
    val appId: String = "",
    val appKey: String = "PlgvMymc7f3tQnJ6",
    val resourceId: String = "volc.speech.dialog"
) {
    fun isConfigured(): Boolean =
        apiKey.isNotBlank() && (providerId != "custom_realtime" || wsUrl.isNotBlank())
}

object ProviderCatalog {
    val specs: List<ProviderSpec> = listOf(
        ProviderSpec(
            id = "moss_live",
            name = "MOSS-Live",
            vendor = "模思智能 / OpenMOSS",
            accentHex = 0xFF38BDF8.toInt(),
            description = "全双工实时音视频对话，支持随时打断、VP8/H.264 实时摄像头与全屏共享、动态音色库与语音操控手机。",
            models = listOf(
                "moss-live-1.1" to "moss-live-1.1（推荐 · 全双工音视频）",
                "moss-live-1.1-2026-12-03" to "moss-live-1.1-2026-12-03（快照版）",
                "moss-live-1.0" to "moss-live-1.0（兼容映射）",
                "moss-live-1.1:interpret" to "MOSS 同声传译（中英双向）"
            ),
            defaultVoices = listOf(
                VoiceItem("6c3152b1-1d4f-4e49-ade3-09f447712fec", "暖暖（官方默认女声）"),
                VoiceItem("6cc93520-3207-4f7a-bca9-2d560b9c306b", "沐沐（官方默认男声）")
            ),
            supportsVideoStream = true,
            supportsScreenShare = true,
            supportsPhoneControl = true,
            supportsDynamicVoices = true
        ),
        ProviderSpec(
            id = "gemini_live",
            name = "Gemini Live",
            vendor = "Google DeepMind",
            accentHex = 0xFF818CF8.toInt(),
            description = "Google Gemini Multimodal Live API，支持原生语音、1fps 摄像头与屏幕共享及手机工具调用。",
            models = listOf(
                "gemini-2.5-flash-native-audio-preview-12-2025" to "Gemini 2.5 Flash Native Audio",
                "gemini-2.5-flash-native-audio-preview-09-2025" to "Gemini 2.5 Flash Native Audio (09)",
                "gemini-2.0-flash-live-001" to "Gemini 2.0 Flash Live"
            ),
            defaultVoices = listOf(
                VoiceItem("Aoede", "Aoede（柔和清亮）"),
                VoiceItem("Puck", "Puck（活泼自然）"),
                VoiceItem("Charon", "Charon（沉稳磁性）"),
                VoiceItem("Kore", "Kore（专业清晰）"),
                VoiceItem("Fenrir", "Fenrir（浑厚有力）")
            ),
            supportsVideoStream = true,
            supportsScreenShare = true,
            supportsPhoneControl = true,
            supportsDynamicVoices = false
        ),
        ProviderSpec(
            id = "openai_realtime",
            name = "OpenAI Realtime",
            vendor = "OpenAI",
            accentHex = 0xFF34D399.toInt(),
            description = "OpenAI Realtime API，兼容 GA（gpt-realtime）与 Beta 协议，支持拍照识图与手机操控工具。",
            models = listOf(
                "gpt-realtime" to "gpt-realtime (GA 推荐)",
                "gpt-realtime-mini" to "gpt-realtime-mini",
                "gpt-4o-realtime-preview" to "gpt-4o-realtime-preview (Beta)"
            ),
            defaultVoices = listOf(
                VoiceItem("marin", "Marin (GA)"),
                VoiceItem("cedar", "Cedar (GA)"),
                VoiceItem("alloy", "Alloy"),
                VoiceItem("coral", "Coral"),
                VoiceItem("shimmer", "Shimmer"),
                VoiceItem("verse", "Verse")
            ),
            supportsVideoStream = false,
            supportsScreenShare = false,
            supportsPhoneControl = true,
            supportsDynamicVoices = false
        ),
        ProviderSpec(
            id = "qwen_omni",
            name = "通义千问 Qwen-Omni",
            vendor = "阿里云百炼 DashScope",
            accentHex = 0xFFA78BFA.toInt(),
            description = "阿里云 Qwen-Omni-Realtime，支持实时语音、1fps 视觉/屏幕理解与工具调用。",
            models = listOf(
                "qwen-omni-turbo-realtime" to "qwen-omni-turbo-realtime",
                "qwen-omni-turbo-realtime-latest" to "qwen-omni-turbo-realtime-latest"
            ),
            defaultVoices = listOf(
                VoiceItem("Chelsie", "Chelsie（温柔女声）"),
                VoiceItem("Cherry", "Cherry（清甜女声）"),
                VoiceItem("Ethan", "Ethan（阳光男声）"),
                VoiceItem("Serena", "Serena（知性女声）")
            ),
            supportsVideoStream = true,
            supportsScreenShare = true,
            supportsPhoneControl = true,
            supportsDynamicVoices = false
        ),
        ProviderSpec(
            id = "doubao_realtime",
            name = "豆包 Realtime",
            vendor = "火山引擎 ByteDance",
            accentHex = 0xFFFB923C.toInt(),
            description = "火山引擎豆包端到端实时语音大模型（v3 二进制帧协议），超低延迟拟人中文对话。",
            models = listOf(
                "volc.speech.dialog" to "豆包端到端实时语音 (volc.speech.dialog)"
            ),
            defaultVoices = listOf(
                VoiceItem("zh_female_vv_jupiter_bigtts", "VV（活泼女声）"),
                VoiceItem("zh_female_xiaohe_jupiter_bigtts", "小禾（亲切女声）"),
                VoiceItem("zh_male_yunzhou_jupiter_bigtts", "云舟（自然男声）"),
                VoiceItem("zh_male_xiaotian_jupiter_bigtts", "小天（爽朗男声）")
            ),
            supportsVideoStream = false,
            supportsScreenShare = false,
            supportsPhoneControl = false,
            supportsDynamicVoices = false
        ),
        ProviderSpec(
            id = "custom_realtime",
            name = "自定义 Live 接入",
            vendor = "OpenAI Realtime 兼容协议",
            accentHex = 0xFFF472B6.toInt(),
            description = "接入任意 OpenAI Realtime 兼容的第三方或自托管 Live 模型（智谱 GLM / StepFun / 中转网关等）。",
            models = listOf("custom" to "自定义模型 ID"),
            defaultVoices = listOf(VoiceItem("alloy", "alloy")),
            supportsVideoStream = false,
            supportsScreenShare = false,
            supportsPhoneControl = true,
            supportsDynamicVoices = false
        )
    )

    fun byId(id: String): ProviderSpec = specs.firstOrNull { it.id == id } ?: specs.first()

    /**
     * Resolves MOSS portal URL (https://platform.moss.cn/) into official API/WSS endpoints
     * while preserving custom enterprise/proxy overrides.
     */
    fun resolveMossEndpoints(rawUrl: String): Triple<String, String, String> {
        val trimmed = rawUrl.trim().ifEmpty { "https://platform.moss.cn/" }
        val normalized = if ("://" in trimmed) trimmed else "https://$trimmed"
        val uri = runCatching { URI(normalized) }.getOrNull()
        val host = uri?.host?.lowercase().orEmpty()
        if (host.isEmpty() || host in setOf("platform.moss.cn", "www.moss.cn", "moss.cn", "api.mosi.cn")) {
            return Triple("https://platform.moss.cn/", "https://api.mosi.cn", "wss://api.mosi.cn/v1/realtime")
        }
        val scheme = uri?.scheme?.lowercase().orEmpty().ifEmpty { "https" }
        val portPart = uri?.port?.takeIf { it > 0 }?.let { ":$it" }.orEmpty()
        val authority = "$host$portPart"
        if (scheme == "ws" || scheme == "wss") {
            val httpScheme = if (scheme == "wss") "https" else "http"
            return Triple(trimmed, "$httpScheme://$authority", trimmed.trimEnd('/'))
        }
        val wsScheme = if (scheme == "https") "wss" else "ws"
        val path = uri?.rawPath?.trimEnd('/').orEmpty().ifEmpty { "/v1/realtime" }
        return Triple(trimmed, "$scheme://$authority", "$wsScheme://$authority$path")
    }
}

class AppConfigStore(context: Context) {
    private val prefs = context.getSharedPreferences("omnilive_prefs_v1", Context.MODE_PRIVATE)

    var activeProviderId: String
        get() = prefs.getString("active_provider", "moss_live") ?: "moss_live"
        set(value) = prefs.edit().putString("active_provider", value).apply()

    var phoneControlEnabled: Boolean
        get() = prefs.getBoolean("phone_control_enabled", true)
        set(value) = prefs.edit().putBoolean("phone_control_enabled", value).apply()

    // tiered | confirm_all | auto_all
    var safetyMode: String
        get() = prefs.getString("safety_mode", "tiered") ?: "tiered"
        set(value) = prefs.edit().putString("safety_mode", value).apply()

    private fun defaultFor(id: String): ProviderSettings = when (id) {
        "moss_live" -> ProviderSettings(
            providerId = "moss_live",
            platformUrl = "https://platform.moss.cn/",
            apiBaseUrl = "https://api.mosi.cn",
            wsUrl = "wss://api.mosi.cn/v1/realtime",
            apiKey = "",
            model = "moss-live-1.1",
            voiceId = "6c3152b1-1d4f-4e49-ade3-09f447712fec",
            personaName = "MOSS",
            replyLanguage = "zh",
            scenarioPreset = "normal",
            instructions = "你是用户的全双工实时多模态手机助手，语气自然亲切、回答简洁口语化；支持看懂摄像头与手机屏幕，并可调用工具帮助用户操控手机。"
        )
        "gemini_live" -> ProviderSettings(
            providerId = "gemini_live",
            wsUrl = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent",
            model = "gemini-2.5-flash-native-audio-preview-12-2025",
            voiceId = "Aoede",
            instructions = "你是简洁友好的中文实时多模态手机助手。"
        )
        "openai_realtime" -> ProviderSettings(
            providerId = "openai_realtime",
            wsUrl = "wss://api.openai.com/v1/realtime",
            model = "gpt-realtime",
            voiceId = "marin",
            apiMode = "ga",
            instructions = "你是自然简洁的中文实时语音手机助手。"
        )
        "qwen_omni" -> ProviderSettings(
            providerId = "qwen_omni",
            wsUrl = "wss://dashscope.aliyuncs.com/api-ws/v1/realtime",
            model = "qwen-omni-turbo-realtime",
            voiceId = "Chelsie",
            instructions = "你是通义千问实时音视频手机助手，回答简明口语化。"
        )
        "doubao_realtime" -> ProviderSettings(
            providerId = "doubao_realtime",
            wsUrl = "wss://openspeech.bytedance.com/api/v3/realtime/dialogue",
            model = "volc.speech.dialog",
            voiceId = "zh_female_vv_jupiter_bigtts",
            appKey = "PlgvMymc7f3tQnJ6",
            resourceId = "volc.speech.dialog",
            instructions = "你是豆包实时语音助手，语气轻松自然。"
        )
        else -> ProviderSettings(
            providerId = "custom_realtime",
            wsUrl = "",
            model = "gpt-4o-realtime-preview",
            voiceId = "alloy",
            apiMode = "beta",
            authMode = "bearer",
            sampleRate = 24000,
            instructions = "你是用户的实时语音助手。"
        )
    }

    fun getSettings(providerId: String): ProviderSettings {
        val def = defaultFor(providerId)
        val raw = prefs.getString("cfg_$providerId", null) ?: return def
        return runCatching {
            val j = JSONObject(raw)
            val platformUrl = j.optString("platformUrl", def.platformUrl)
            var apiBase = j.optString("apiBaseUrl", def.apiBaseUrl)
            var wsUrl = j.optString("wsUrl", def.wsUrl)
            val storedKey = j.optString("apiKey", def.apiKey)
            val plainKey = SecureKeyVault.decrypt(storedKey)
            // Seamless zero-loss migration: auto-upgrade legacy plaintext API key to Keystore AES-256-GCM
            if (plainKey.isNotBlank() && !SecureKeyVault.isEncrypted(storedKey)) {
                val enc = SecureKeyVault.encrypt(plainKey)
                if (SecureKeyVault.isEncrypted(enc)) {
                    j.put("apiKey", enc)
                    prefs.edit().putString("cfg_$providerId", j.toString()).apply()
                }
            }
            if (providerId == "moss_live") {
                val (p, a, w) = ProviderCatalog.resolveMossEndpoints(platformUrl)
                apiBase = a
                wsUrl = w
                ProviderSettings(
                    providerId = providerId,
                    platformUrl = p,
                    apiBaseUrl = apiBase,
                    wsUrl = wsUrl,
                    apiKey = plainKey,
                    model = j.optString("model", def.model),
                    voiceId = j.optString("voiceId", def.voiceId),
                    instructions = j.optString("instructions", def.instructions),
                    personaName = j.optString("personaName", def.personaName),
                    replyLanguage = j.optString("replyLanguage", def.replyLanguage),
                    scenarioPreset = j.optString("scenarioPreset", def.scenarioPreset)
                )
            } else {
                ProviderSettings(
                    providerId = providerId,
                    platformUrl = platformUrl,
                    apiBaseUrl = apiBase,
                    wsUrl = wsUrl,
                    apiKey = plainKey,
                    model = j.optString("model", def.model),
                    voiceId = j.optString("voiceId", def.voiceId),
                    instructions = j.optString("instructions", def.instructions),
                    personaName = j.optString("personaName", def.personaName),
                    replyLanguage = j.optString("replyLanguage", def.replyLanguage),
                    scenarioPreset = j.optString("scenarioPreset", def.scenarioPreset),
                    apiMode = j.optString("apiMode", def.apiMode),
                    authMode = j.optString("authMode", def.authMode),
                    sampleRate = j.optInt("sampleRate", def.sampleRate),
                    appId = j.optString("appId", def.appId),
                    appKey = j.optString("appKey", def.appKey),
                    resourceId = j.optString("resourceId", def.resourceId)
                )
            }
        }.getOrDefault(def)
    }

    fun isApiKeyEncryptedAtRest(providerId: String): Boolean {
        val raw = prefs.getString("cfg_$providerId", null) ?: return false
        val storedKey = runCatching { JSONObject(raw).optString("apiKey", "") }.getOrDefault("")
        return storedKey.isNotBlank() && SecureKeyVault.isEncrypted(storedKey)
    }

    fun saveSettings(s: ProviderSettings) {
        val encryptedKey = if (s.apiKey.isBlank()) "" else SecureKeyVault.encrypt(s.apiKey.trim())
        val j = JSONObject().apply {
            put("platformUrl", s.platformUrl)
            put("apiBaseUrl", s.apiBaseUrl)
            put("wsUrl", s.wsUrl)
            put("apiKey", encryptedKey)
            put("model", s.model)
            put("voiceId", s.voiceId)
            put("instructions", s.instructions)
            put("personaName", s.personaName)
            put("replyLanguage", s.replyLanguage)
            put("scenarioPreset", s.scenarioPreset)
            put("apiMode", s.apiMode)
            put("authMode", s.authMode)
            put("sampleRate", s.sampleRate)
            put("appId", s.appId)
            put("appKey", s.appKey)
            put("resourceId", s.resourceId)
        }
        prefs.edit().putString("cfg_${s.providerId}", j.toString()).apply()
    }
}
