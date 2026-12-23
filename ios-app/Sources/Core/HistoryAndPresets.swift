import Combine
import Foundation

public struct SavedMessage: Identifiable, Codable, Equatable {
    public let id: String
    public let role: String // "user" | "assistant" | "action"
    public let text: String
    public let tsText: String
    public let status: String
    public let detail: String

    public init(id: String, role: String, text: String, tsText: String, status: String = "done", detail: String = "") {
        self.id = id
        self.role = role
        self.text = text
        self.tsText = tsText
        self.status = status
        self.detail = detail
    }
}

public struct SavedSession: Identifiable, Codable, Equatable {
    public let id: String
    public let providerId: String
    public let providerName: String
    public let model: String
    public let startedAtMs: Int64
    public let durationSec: Int
    public let audioUsageSec: Double
    public let videoUsageSec: Double
    public let messages: [SavedMessage]

    public init(
        id: String,
        providerId: String,
        providerName: String,
        model: String,
        startedAtMs: Int64,
        durationSec: Int,
        audioUsageSec: Double = 0,
        videoUsageSec: Double = 0,
        messages: [SavedMessage]
    ) {
        self.id = id
        self.providerId = providerId
        self.providerName = providerName
        self.model = model
        self.startedAtMs = startedAtMs
        self.durationSec = durationSec
        self.audioUsageSec = audioUsageSec
        self.videoUsageSec = videoUsageSec
        self.messages = messages
    }

    public var previewTitle: String {
        let firstUser = messages.first { $0.role == "user" && !$0.text.isEmpty }?.text
        let firstAny = messages.first { !$0.text.isEmpty }?.text
        return String((firstUser ?? firstAny ?? "\(providerName) 语音通话").replacingOccurrences(of: "\n", with: " ").prefix(42))
    }
}

public final class SessionHistoryStore: ObservableObject {
    private let defaults: UserDefaults
    private let storageKey: String
    private let maxSessions: Int

    @Published public private(set) var sessions: [SavedSession] = []

    public init(defaults: UserDefaults = .standard, storageKey: String = "omnilive_history_v2", maxSessions: Int = 50) {
        self.defaults = defaults
        self.storageKey = storageKey
        self.maxSessions = maxSessions
        self.sessions = Self.load(from: defaults, key: storageKey)
    }

    public func saveOrUpdate(_ session: SavedSession) {
        guard !session.messages.isEmpty else { return }
        var cur = sessions
        if let idx = cur.firstIndex(where: { $0.id == session.id }) {
            cur[idx] = session
        } else {
            cur.insert(session, at: 0)
        }
        cur.sort { $0.startedAtMs > $1.startedAtMs }
        if cur.count > maxSessions { cur = Array(cur.prefix(maxSessions)) }
        sessions = cur
        persist(cur)
    }

    public func search(_ keyword: String) -> [SavedSession] {
        let q = keyword.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        if q.isEmpty { return sessions }
        return sessions.filter { s in
            s.providerName.lowercased().contains(q) ||
                s.model.lowercased().contains(q) ||
                s.messages.contains { $0.text.lowercased().contains(q) || $0.detail.lowercased().contains(q) }
        }
    }

    public func delete(id: String) {
        sessions.removeAll { $0.id == id }
        persist(sessions)
    }

    public func clearAll() {
        sessions.removeAll()
        persist([])
    }

    public static func exportAsMarkdown(_ session: SavedSession) -> String {
        let df = DateFormatter()
        df.dateFormat = "yyyy-MM-dd HH:mm"
        let dt = Date(timeIntervalSince1970: Double(session.startedAtMs) / 1000.0)
        let mm = session.durationSec / 60
        let ss = session.durationSec % 60
        var lines = [
            "# OmniLive 对话记录",
            "- **时间**：\(df.string(from: dt))",
            "- **模型**：\(session.providerName) (`\(session.model)`)",
            String(format: "- **时长**：%02d:%02d", mm, ss),
            ""
        ]
        for m in session.messages {
            switch m.role {
            case "user":
                lines.append("**我** (`\(m.tsText)`): \(m.text)")
            case "action":
                let mark = m.status == "done" ? "✓" : "✕"
                lines.append("> [\(mark) iPhone 操控 · \(m.tsText)] \(m.text)")
            default:
                lines.append("**AI** (`\(m.tsText)`): \(m.text)")
            }
            lines.append("")
        }
        return lines.joined(separator: "\n").trimmingCharacters(in: .whitespacesAndNewlines)
    }

    private func persist(_ list: [SavedSession]) {
        if let data = try? JSONEncoder().encode(list) {
            defaults.set(data, forKey: storageKey)
        }
    }

    private static func load(from defaults: UserDefaults, key: String) -> [SavedSession] {
        guard let data = defaults.data(forKey: key),
              let decoded = try? JSONDecoder().decode([SavedSession].self, from: data) else {
            return []
        }
        return decoded.sorted { $0.startedAtMs > $1.startedAtMs }
    }
}

public struct QuickPreset: Identifiable, Codable, Equatable {
    public let id: String
    public var emoji: String
    public var title: String
    public var subtitle: String
    public var actionType: String // "camera" | "screen" | "prompt" | "phone_sheet"
    public var promptText: String
    public var builtIn: Bool

    public init(id: String, emoji: String, title: String, subtitle: String, actionType: String, promptText: String = "", builtIn: Bool = false) {
        self.id = id
        self.emoji = emoji
        self.title = title
        self.subtitle = subtitle
        self.actionType = actionType
        self.promptText = promptText
        self.builtIn = builtIn
    }
}

public final class QuickPresetStore: ObservableObject {
    private let defaults: UserDefaults
    private let storageKey: String

    @Published public private(set) var presets: [QuickPreset] = []

    public init(defaults: UserDefaults = .standard, storageKey: String = "omnilive_presets_v2") {
        self.defaults = defaults
        self.storageKey = storageKey
        if let data = defaults.data(forKey: storageKey),
           let decoded = try? JSONDecoder().decode([QuickPreset].self, from: data),
           !decoded.isEmpty {
            self.presets = decoded
        } else {
            self.presets = Self.defaultPresets()
        }
    }

    public func upsert(_ preset: QuickPreset) {
        var cur = presets
        if let idx = cur.firstIndex(where: { $0.id == preset.id }) {
            cur[idx] = preset
        } else {
            cur.append(preset)
        }
        presets = cur
        persist(cur)
    }

    public func delete(id: String) {
        let filtered = presets.filter { $0.id != id }
        presets = filtered.isEmpty ? Self.defaultPresets() : filtered
        persist(presets)
    }

    public func resetDefaults() {
        presets = Self.defaultPresets()
        persist(presets)
    }

    private func persist(_ list: [QuickPreset]) {
        if let data = try? JSONEncoder().encode(list) {
            defaults.set(data, forKey: storageKey)
        }
    }

    public static func defaultPresets() -> [QuickPreset] {
        [
            QuickPreset(id: "ios_camera", emoji: "👁️", title: "镜头实时问答", subtitle: "硬件 H.264 实时视觉流", actionType: "camera", builtIn: true),
            QuickPreset(id: "ios_screen", emoji: "🖥️", title: "共享屏幕协作", subtitle: "ReplayKit 横竖屏自适应", actionType: "screen", builtIn: true),
            QuickPreset(id: "ios_board", emoji: "🧮", title: "AI 白板讲题演示", subtitle: "LaTeX 公式 + Mermaid 流程图", actionType: "prompt", promptText: "请调用 stage_show_board 打开交互白板，用清晰的 LaTeX 公式简短讲一下欧拉公式的核心思想，并附一张 Mermaid 流程图，同时用自然口语讲解。", builtIn: true),
            QuickPreset(id: "ios_lasso", emoji: "✏️", title: "圈画图片提问", subtitle: "镜头定格或相册手绘圈出重点", actionType: "lasso", builtIn: true),
            QuickPreset(id: "ios_english", emoji: "🗣️", title: "英文口语陪练", subtitle: "AirPods 自然对话随时打断", actionType: "prompt", promptText: "请作为我的母语级英语口语私教，用简短自然的英文和我聊天，并在我表达不地道时用中文一句话温和纠正。", builtIn: true),
            QuickPreset(id: "ios_phone", emoji: "📱", title: "iPhone 快捷操控", subtitle: "快捷指令与 25+ App 唤起", actionType: "phone_sheet", builtIn: true)
        ]
    }
}

public enum ReconnectPolicy {
    public static let maxAttempts = 3

    public static func backoffSeconds(attempt: Int) -> Double {
        switch attempt {
        case 1: return 1.0
        case 2: return 2.5
        default: return 5.0
        }
    }
}
