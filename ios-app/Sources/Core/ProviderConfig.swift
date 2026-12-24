import Combine
import Foundation

public struct VoiceItem: Identifiable, Hashable, Codable {
    public let id: String
    public let name: String

    public init(id: String, name: String) {
        self.id = id
        self.name = name
    }
}

public struct ProviderSpec: Identifiable {
    public let id: String
    public let name: String
    public let vendor: String
    public let accentHex: UInt32
    public let description: String
    public let models: [(id: String, label: String)]
    public let defaultVoices: [VoiceItem]
    public let supportsVideoStream: Bool
    public let supportsScreenShare: Bool
    public let supportsPhoneControl: Bool
    public let supportsDynamicVoices: Bool
}

public struct ProviderSettings: Codable, Equatable {
    public var providerId: String
    public var platformUrl: String = ""
    public var wsUrl: String = ""
    public var apiBaseUrl: String = ""
    public var apiKey: String = ""
    public var model: String = ""
    public var voiceId: String = ""
    public var instructions: String = ""
    public var personaName: String = "MOSS"
    public var replyLanguage: String = "zh"
    public var scenarioPreset: String = "normal"
    public var apiMode: String = "ga"
    public var authMode: String = "bearer"
    public var sampleRate: Int = 24000
    public var appId: String = ""
    public var appKey: String = "PlgvMymc7f3tQnJ6"
    public var resourceId: String = "volc.speech.dialog"

    public var isConfigured: Bool {
        let hasKey = !apiKey.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        if providerId == "custom_realtime" {
            return hasKey && !wsUrl.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        }
        return hasKey
    }
}

public enum ProviderCatalog {
    public static let specs: [ProviderSpec] = [
        ProviderSpec(
            id: "moss_live",
            name: "MOSS-Live",
            vendor: "模思智能 / OpenMOSS",
            accentHex: 0x38BDF8,
            description: "全双工实时音视频对话，支持 AirPods 蓝牙语音、自然打断、实时摄像头/ReplayKit 屏幕共享、动态音色与 Apple 快捷指令操控。",
            models: [
                ("moss-live-1.1", "moss-live-1.1（推荐 · 全双工音视频）"),
                ("moss-live-1.1-2026-12-03", "moss-live-1.1-2026-12-03（快照版）"),
                ("moss-live-1.0", "moss-live-1.0（兼容映射）"),
                ("moss-live-1.1:interpret", "MOSS 同声传译（中英双向）")
            ],
            defaultVoices: [
                VoiceItem(id: "6c3152b1-1d4f-4e49-ade3-09f447712fec", name: "暖暖（官方默认女声）"),
                VoiceItem(id: "6cc93520-3207-4f7a-bca9-2d560b9c306b", name: "沐沐（官方默认男声）")
            ],
            supportsVideoStream: true,
            supportsScreenShare: true,
            supportsPhoneControl: true,
            supportsDynamicVoices: true
        ),
        ProviderSpec(
            id: "gemini_live",
            name: "Gemini Live",
            vendor: "Google DeepMind",
            accentHex: 0x818CF8,
            description: "Google Gemini Multimodal Live API，支持原生语音、1fps 摄像头与屏幕视觉流及工具调用。",
            models: [
                ("gemini-2.5-flash-native-audio-preview-12-2025", "Gemini 2.5 Flash Native Audio"),
                ("gemini-2.5-flash-native-audio-preview-09-2025", "Gemini 2.5 Flash Native Audio (09)"),
                ("gemini-2.0-flash-live-001", "Gemini 2.0 Flash Live")
            ],
            defaultVoices: [
                VoiceItem(id: "Aoede", name: "Aoede（柔和清亮）"),
                VoiceItem(id: "Puck", name: "Puck（活泼自然）"),
                VoiceItem(id: "Charon", name: "Charon（沉稳磁性）"),
                VoiceItem(id: "Kore", name: "Kore（专业清晰）"),
                VoiceItem(id: "Fenrir", name: "Fenrir（浑厚有力）")
            ],
            supportsVideoStream: true,
            supportsScreenShare: true,
            supportsPhoneControl: true,
            supportsDynamicVoices: false
        ),
        ProviderSpec(
            id: "openai_realtime",
            name: "OpenAI Realtime",
            vendor: "OpenAI",
            accentHex: 0x34D399,
            description: "OpenAI Realtime API，兼容 GA（gpt-realtime）与 Beta 协议，支持拍照识图与 iOS 快捷指令工具。",
            models: [
                ("gpt-realtime", "gpt-realtime (GA 推荐)"),
                ("gpt-realtime-mini", "gpt-realtime-mini"),
                ("gpt-4o-realtime-preview", "gpt-4o-realtime-preview (Beta)")
            ],
            defaultVoices: [
                VoiceItem(id: "marin", name: "Marin (GA)"),
                VoiceItem(id: "cedar", name: "Cedar (GA)"),
                VoiceItem(id: "alloy", name: "Alloy"),
                VoiceItem(id: "coral", name: "Coral"),
                VoiceItem(id: "shimmer", name: "Shimmer"),
                VoiceItem(id: "verse", name: "Verse")
            ],
            supportsVideoStream: false,
            supportsScreenShare: false,
            supportsPhoneControl: true,
            supportsDynamicVoices: false
        ),
        ProviderSpec(
            id: "qwen_omni",
            name: "通义千问 Qwen-Omni",
            vendor: "阿里云百炼 DashScope",
            accentHex: 0xA78BFA,
            description: "阿里云 Qwen-Omni-Realtime，支持实时语音、1fps 视觉/屏幕理解与工具调用。",
            models: [
                ("qwen-omni-turbo-realtime", "qwen-omni-turbo-realtime"),
                ("qwen-omni-turbo-realtime-latest", "qwen-omni-turbo-realtime-latest")
            ],
            defaultVoices: [
                VoiceItem(id: "Chelsie", name: "Chelsie（温柔女声）"),
                VoiceItem(id: "Cherry", name: "Cherry（清甜女声）"),
                VoiceItem(id: "Ethan", name: "Ethan（阳光男声）"),
                VoiceItem(id: "Serena", name: "Serena（知性女声）")
            ],
            supportsVideoStream: true,
            supportsScreenShare: true,
            supportsPhoneControl: true,
            supportsDynamicVoices: false
        ),
        ProviderSpec(
            id: "doubao_realtime",
            name: "豆包 Realtime",
            vendor: "火山引擎 ByteDance",
            accentHex: 0xFB923C,
            description: "火山引擎豆包端到端实时语音大模型（v3 二进制帧协议），超低延迟拟人中文对话。",
            models: [("volc.speech.dialog", "豆包端到端实时语音 (volc.speech.dialog)")],
            defaultVoices: [
                VoiceItem(id: "zh_female_vv_jupiter_bigtts", name: "VV（活泼女声）"),
                VoiceItem(id: "zh_female_xiaohe_jupiter_bigtts", name: "小禾（亲切女声）"),
                VoiceItem(id: "zh_male_yunzhou_jupiter_bigtts", name: "云舟（自然男声）"),
                VoiceItem(id: "zh_male_xiaotian_jupiter_bigtts", name: "小天（爽朗男声）")
            ],
            supportsVideoStream: false,
            supportsScreenShare: false,
            supportsPhoneControl: false,
            supportsDynamicVoices: false
        ),
        ProviderSpec(
            id: "custom_realtime",
            name: "自定义 Live 接入",
            vendor: "OpenAI Realtime 兼容协议",
            accentHex: 0xF472B6,
            description: "接入任意 OpenAI Realtime 兼容的第三方或自托管 Live 模型（智谱 GLM / StepFun / 中转网关等）。",
            models: [("custom", "自定义模型 ID")],
            defaultVoices: [VoiceItem(id: "alloy", name: "alloy")],
            supportsVideoStream: false,
            supportsScreenShare: false,
            supportsPhoneControl: true,
            supportsDynamicVoices: false
        )
    ]

    public static func byId(_ id: String) -> ProviderSpec {
        specs.first { $0.id == id } ?? specs[0]
    }

    public static func resolveMossEndpoints(_ rawUrl: String) -> (platformUrl: String, apiBaseUrl: String, wsUrl: String) {
        let trimmed = rawUrl.trimmingCharacters(in: .whitespacesAndNewlines)
        let effective = trimmed.isEmpty ? "https://platform.moss.cn/" : trimmed
        let normalized = effective.contains("://") ? effective : "https://\(effective)"
        let url = URL(string: normalized)
        let host = (url?.host ?? "").lowercased()
        if host.isEmpty || ["platform.moss.cn", "www.moss.cn", "moss.cn", "api.mosi.cn"].contains(host) {
            return ("https://platform.moss.cn/", "https://api.mosi.cn", "wss://api.mosi.cn/v1/realtime")
        }
        let scheme = (url?.scheme ?? "https").lowercased()
        let portPart = url?.port.map { ":\($0)" } ?? ""
        let authority = "\(host)\(portPart)"
        if scheme == "ws" || scheme == "wss" {
            let httpScheme = scheme == "wss" ? "https" : "http"
            return (effective, "\(httpScheme)://\(authority)", effective.trimmingCharacters(in: CharacterSet(charactersIn: "/")))
        }
        let wsScheme = scheme == "https" ? "wss" : "ws"
        let path = (url?.path ?? "").trimmingCharacters(in: CharacterSet(charactersIn: "/"))
        let wsPath = path.isEmpty ? "/v1/realtime" : "/\(path)"
        return (effective, "\(scheme)://\(authority)", "\(wsScheme)://\(authority)\(wsPath)")
    }

    /// Clean defaults — NEVER embeds any API key in the iOS binary!
    public static func defaultSettings(for id: String) -> ProviderSettings {
        switch id {
        case "moss_live":
            return ProviderSettings(
                providerId: "moss_live",
                platformUrl: "https://platform.moss.cn/",
                wsUrl: "wss://api.mosi.cn/v1/realtime",
                apiBaseUrl: "https://api.mosi.cn",
                apiKey: "",
                model: "moss-live-1.1",
                voiceId: "6c3152b1-1d4f-4e49-ade3-09f447712fec",
                instructions: "你是用户的全双工实时多模态 iPhone 助手，语气自然亲切、回答简洁口语化；支持看懂摄像头和共享屏幕，并可调用快捷指令和工具帮助用户操作手机。",
                personaName: "MOSS",
                replyLanguage: "zh",
                scenarioPreset: "normal"
            )
        case "gemini_live":
            return ProviderSettings(
                providerId: "gemini_live",
                wsUrl: "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent",
                apiKey: "",
                model: "gemini-2.5-flash-native-audio-preview-12-2025",
                voiceId: "Aoede",
                instructions: "你是自然简洁的中文多模态实时 iPhone 助手。"
            )
        case "openai_realtime":
            return ProviderSettings(
                providerId: "openai_realtime",
                wsUrl: "wss://api.openai.com/v1/realtime",
                apiKey: "",
                model: "gpt-realtime",
                voiceId: "marin",
                instructions: "你是自然友好的中文实时语音 iPhone 助手。",
                apiMode: "ga"
            )
        case "qwen_omni":
            return ProviderSettings(
                providerId: "qwen_omni",
                wsUrl: "wss://dashscope.aliyuncs.com/api-ws/v1/realtime",
                apiKey: "",
                model: "qwen-omni-turbo-realtime",
                voiceId: "Chelsie",
                instructions: "你是通义千问实时音视频 iPhone 助手，回答简明口语化。"
            )
        case "doubao_realtime":
            return ProviderSettings(
                providerId: "doubao_realtime",
                wsUrl: "wss://openspeech.bytedance.com/api/v3/realtime/dialogue",
                apiKey: "",
                model: "volc.speech.dialog",
                voiceId: "zh_female_vv_jupiter_bigtts",
                instructions: "你是豆包实时语音助手，语气轻松自然。",
                appKey: "PlgvMymc7f3tQnJ6",
                resourceId: "volc.speech.dialog"
            )
        default:
            return ProviderSettings(
                providerId: "custom_realtime",
                wsUrl: "",
                apiKey: "",
                model: "gpt-4o-realtime-preview",
                voiceId: "alloy",
                instructions: "你是用户的实时语音助手。",
                apiMode: "beta",
                authMode: "bearer",
                sampleRate: 24000
            )
        }
    }
}

public final class AppConfigStore: ObservableObject {
    private let defaults: UserDefaults
    private let vault: SecretKeyVault

    @Published public var activeProviderId: String {
        didSet { defaults.set(activeProviderId, forKey: "active_provider") }
    }
    @Published public var phoneControlEnabled: Bool {
        didSet { defaults.set(phoneControlEnabled, forKey: "phone_control_enabled") }
    }
    /// tiered | confirm_all | auto_all
    @Published public var safetyMode: String {
        didSet { defaults.set(safetyMode, forKey: "safety_mode") }
    }

    public init(defaults: UserDefaults = .standard, vault: SecretKeyVault = KeychainSecretVault()) {
        self.defaults = defaults
        self.vault = vault
        self.activeProviderId = defaults.string(forKey: "active_provider") ?? "moss_live"
        self.phoneControlEnabled = defaults.object(forKey: "phone_control_enabled") as? Bool ?? true
        self.safetyMode = defaults.string(forKey: "safety_mode") ?? "tiered"
    }

    public func getSettings(for providerId: String) -> ProviderSettings {
        let def = ProviderCatalog.defaultSettings(for: providerId)
        guard let data = defaults.data(forKey: "cfg_\(providerId)"),
              var decoded = try? JSONDecoder().decode(ProviderSettings.self, from: data) else {
            var res = def
            if let k = vault.loadSecret(forAccount: "key_\(providerId)"), !k.isEmpty {
                res.apiKey = k
            }
            return res
        }
        // Seamless auto-migration: move any legacy plaintext UserDefaults key into Apple Keychain
        if let vaultKey = vault.loadSecret(forAccount: "key_\(providerId)"), !vaultKey.isEmpty {
            decoded.apiKey = vaultKey
        } else if !decoded.apiKey.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            let legacyKey = decoded.apiKey.trimmingCharacters(in: .whitespacesAndNewlines)
            vault.saveSecret(legacyKey, forAccount: "key_\(providerId)")
            var scrubbed = decoded
            scrubbed.apiKey = ""
            if let scrubbedData = try? JSONEncoder().encode(scrubbed) {
                defaults.set(scrubbedData, forKey: "cfg_\(providerId)")
            }
            decoded.apiKey = legacyKey
        }
        if providerId == "moss_live" {
            let eps = ProviderCatalog.resolveMossEndpoints(decoded.platformUrl)
            decoded.platformUrl = eps.platformUrl
            decoded.apiBaseUrl = eps.apiBaseUrl
            decoded.wsUrl = eps.wsUrl
        }
        return decoded
    }

    public func saveSettings(_ settings: ProviderSettings) {
        var toSave = settings
        if toSave.providerId == "moss_live" {
            let eps = ProviderCatalog.resolveMossEndpoints(toSave.platformUrl)
            toSave.platformUrl = eps.platformUrl
            toSave.apiBaseUrl = eps.apiBaseUrl
            toSave.wsUrl = eps.wsUrl
        }
        let cleanKey = toSave.apiKey.trimmingCharacters(in: .whitespacesAndNewlines)
        vault.saveSecret(cleanKey, forAccount: "key_\(toSave.providerId)")
        toSave.apiKey = "" // Never persist plaintext API keys in UserDefaults!
        if let data = try? JSONEncoder().encode(toSave) {
            defaults.set(data, forKey: "cfg_\(toSave.providerId)")
            objectWillChange.send()
        }
    }
}
