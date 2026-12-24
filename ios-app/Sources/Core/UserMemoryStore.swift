import Combine
import Foundation

public struct UserMemoryItem: Identifiable, Codable, Equatable {
    public let id: String
    public var category: String // preference | app_rule | habit | fact
    public var content: String
    public var enabled: Bool
    public var updatedAtMs: Int64

    public init(
        id: String = String(UUID().uuidString.prefix(10)),
        category: String = "preference",
        content: String,
        enabled: Bool = true,
        updatedAtMs: Int64 = Int64(Date().timeIntervalSince1970 * 1000)
    ) {
        self.id = id
        self.category = UserMemoryItem.normalizeCategory(category)
        self.content = content.trimmingCharacters(in: .whitespacesAndNewlines)
        self.enabled = enabled
        self.updatedAtMs = updatedAtMs
    }

    public var categoryLabel: String {
        switch category.lowercased() {
        case "app_rule": return "控机规则"
        case "habit": return "日常习惯"
        case "fact": return "个人事实"
        default: return "个人偏好"
        }
    }

    public static func normalizeCategory(_ raw: String) -> String {
        switch raw.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() {
        case "app_rule", "rule", "phone", "控机规则": return "app_rule"
        case "habit", "routine", "习惯", "日常习惯": return "habit"
        case "fact", "profile", "事实", "个人事实": return "fact"
        default: return "preference"
        }
    }
}

/// Local-first structured Long-Term User Memory Vault (v5.0.0) + Session Continuation digest builder.
public final class UserMemoryStore: ObservableObject {
    @Published public private(set) var items: [UserMemoryItem] = []

    private let fileURL: URL
    private let maxItems: Int

    public init(fileURL: URL? = nil, maxItems: Int = 80) {
        self.maxItems = maxItems
        if let custom = fileURL {
            self.fileURL = custom
        } else {
            let docs = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask).first
                ?? URL(fileURLWithPath: NSTemporaryDirectory())
            self.fileURL = docs.appendingPathComponent("user_memory_v5.json")
        }
        self.items = Self.loadFromDisk(self.fileURL)
    }

    public var enabledItems: [UserMemoryItem] {
        items.filter { $0.enabled && !$0.content.isEmpty }
    }

    @discardableResult
    public func saveMemory(category: String, content: String) -> UserMemoryItem? {
        let clean = content
            .trimmingCharacters(in: .whitespacesAndNewlines)
            .replacingOccurrences(of: "\\s+", with: " ", options: .regularExpression)
        let bounded = String(clean.prefix(180))
        guard !bounded.isEmpty else { return nil }
        let cat = UserMemoryItem.normalizeCategory(category)
        let normNew = bounded.lowercased()
        let nowMs = Int64(Date().timeIntervalSince1970 * 1000)

        var next = items
        let dupIdx = next.firstIndex { existing in
            let old = existing.content.lowercased()
            return old == normNew || (old.count >= 6 && normNew.count >= 6 && (old.contains(normNew) || normNew.contains(old)))
        }
        let item: UserMemoryItem
        if let idx = dupIdx {
            var updated = next.remove(at: idx)
            updated.category = cat
            updated.content = bounded
            updated.enabled = true
            updated.updatedAtMs = nowMs
            item = updated
        } else {
            item = UserMemoryItem(category: cat, content: bounded, enabled: true, updatedAtMs: nowMs)
        }
        next.insert(item, at: 0)
        if next.count > maxItems { next = Array(next.prefix(maxItems)) }
        items = next
        persist()
        return item
    }

    @discardableResult
    public func forgetByKeyword(_ keyword: String) -> Int {
        let q = keyword.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        guard !q.isEmpty else { return 0 }
        let before = items.count
        items.removeAll { $0.content.lowercased().contains(q) || $0.categoryLabel.lowercased().contains(q) }
        let removed = before - items.count
        if removed > 0 { persist() }
        return removed
    }

    public func delete(id: String) {
        items.removeAll { $0.id == id }
        persist()
    }

    public func toggleEnabled(id: String) {
        guard let idx = items.firstIndex(where: { $0.id == id }) else { return }
        items[idx].enabled.toggle()
        persist()
    }

    public func clearAll() {
        items = []
        persist()
    }

    public func buildPromptDigest(maxChars: Int = 620) -> String {
        let active = enabledItems
        guard !active.isEmpty else { return "" }
        var out = "用户长期记忆（本机私密档案，请自然尊重并主动遵守）：\n"
        for item in active {
            let line = "- [\(item.categoryLabel)] \(item.content)\n"
            if out.count + line.count > maxChars { break }
            out += line
        }
        return out.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    public static func buildContinuationDigest(from session: SavedSession, maxChars: Int = 720) -> String {
        let turns = session.messages
            .filter { ($0.role == "user" || $0.role == "assistant") && !$0.text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }
            .suffix(8)
        guard !turns.isEmpty else { return "" }
        var out = "上一次会话延续上下文（用户选择从此处继续聊，请自然衔接，无需重复打招呼）：\n"
        for m in turns {
            let who = (m.role == "user") ? "用户" : "助手"
            let snippet = String(m.text.replacingOccurrences(of: "\n", with: " ").trimmingCharacters(in: .whitespacesAndNewlines).prefix(110))
            let line = "- \(who)：\(snippet)\n"
            if out.count + line.count > maxChars { break }
            out += line
        }
        return out.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    private func persist() {
        guard let data = try? JSONEncoder().encode(items) else { return }
        try? FileManager.default.createDirectory(at: fileURL.deletingLastPathComponent(), withIntermediateDirectories: true)
        try? data.write(to: fileURL, options: .atomic)
    }

    private static func loadFromDisk(_ url: URL) -> [UserMemoryItem] {
        guard let data = try? Data(contentsOf: url),
              let arr = try? JSONDecoder().decode([UserMemoryItem].self, from: data) else {
            return []
        }
        return arr.sorted { $0.updatedAtMs > $1.updatedAtMs }
    }
}
