import Foundation

/// Pure-Swift Stage models, Circle-to-Ask geometry, and hands-free Voice Intent Parser
/// shared between OmniLive iOS UI and OmniLiveCoreVerify automated tests.
public struct StageBoardState: Equatable {
    public var title: String
    public var markdown: String
    public var mode: String
    public var updatedAtMs: Int64
    public var isVisible: Bool
    public var isMinimized: Bool
    public var appendFlag: Bool

    public init(
        title: String = "",
        markdown: String = "",
        mode: String = "rich",
        updatedAtMs: Int64 = 0,
        isVisible: Bool = false,
        isMinimized: Bool = false,
        appendFlag: Bool = false
    ) {
        self.title = title
        self.markdown = markdown
        self.mode = mode
        self.updatedAtMs = updatedAtMs
        self.isVisible = isVisible
        self.isMinimized = isMinimized
        self.appendFlag = appendFlag
    }

    public var hasContent: Bool {
        !title.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ||
            !markdown.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    }

    public func showing(title: String, markdown: String, mode: String = "rich", nowMs: Int64 = Int64(Date().timeIntervalSince1970 * 1000)) -> StageBoardState {
        let cleanTitle = title.trimmingCharacters(in: .whitespacesAndNewlines)
        return StageBoardState(
            title: cleanTitle.isEmpty ? "AI 实时交互白板" : cleanTitle,
            markdown: markdown,
            mode: mode.isEmpty ? "rich" : mode,
            updatedAtMs: nowMs,
            isVisible: true,
            isMinimized: false,
            appendFlag: false
        )
    }

    public func updating(title: String?, markdown: String, append: Bool, nowMs: Int64 = Int64(Date().timeIntervalSince1970 * 1000)) -> StageBoardState {
        let cleanTitle = title?.trimmingCharacters(in: .whitespacesAndNewlines)
        let nextTitle = (cleanTitle?.isEmpty == false ? cleanTitle! : (self.title.isEmpty ? "AI 实时交互白板" : self.title))
        let nextMd = (append && !self.markdown.isEmpty) ? "\(self.markdown)\n\n\(markdown)" : markdown
        return StageBoardState(
            title: nextTitle,
            markdown: nextMd,
            mode: self.mode,
            updatedAtMs: nowMs,
            isVisible: true,
            isMinimized: false,
            appendFlag: append
        )
    }

    public func closed() -> StageBoardState {
        var copy = self
        copy.isVisible = false
        copy.isMinimized = false
        return copy
    }

    public func minimized(_ value: Bool) -> StageBoardState {
        var copy = self
        copy.isMinimized = value
        return copy
    }
}

public struct StagePromptRequest: Identifiable, Equatable {
    public let id: String
    public let title: String
    public let message: String
    public let options: [String]
    public let allowVoice: Bool

    public init(id: String = String(UUID().uuidString.prefix(8)), title: String, message: String = "", options: [String], allowVoice: Bool = true) {
        self.id = id
        self.title = title
        self.message = message
        self.options = options
        self.allowVoice = allowVoice
    }
}

public struct LassoBounds: Equatable {
    public let left: Double
    public let top: Double
    public let right: Double
    public let bottom: Double
    public let cx: Double
    public let cy: Double
    public let pointCount: Int

    public var width: Double { max(0.01, right - left) }
    public var height: Double { max(0.01, bottom - top) }
    public var areaRatio: Double { width * height }

    public func buildPromptInstruction(userNote: String = "") -> String {
        let cxPct = Int(cx * 100.0)
        let cyPct = Int(cy * 100.0)
        let lPct = Int(left * 100.0)
        let tPct = Int(top * 100.0)
        let rPct = Int(right * 100.0)
        let bPct = Int(bottom * 100.0)
        let rxStr = String(format: "%.3f", cx)
        let ryStr = String(format: "%.3f", cy)
        let base = "用户在画面上用青色荧光线圈出了一块重点区域：中心约 (\(cxPct)%, \(cyPct)%)，归一化坐标 rx=\(rxStr), ry=\(ryStr)，范围 [\(lPct)%..\(rPct)%, \(tPct)%..\(bPct)%]。请重点观察青色圈选框及局部特写里的内容并简洁回答用户的问题。"
        let note = userNote.trimmingCharacters(in: .whitespacesAndNewlines)
        return note.isEmpty ? base : "\(base)\n用户补充说明：\(note)"
    }

    public static func fromPoints(_ points: [(Double, Double)], width: Double, height: Double) -> LassoBounds? {
        guard !points.isEmpty, width > 0, height > 0 else { return nil }
        var minX = Double.greatestFiniteMagnitude
        var minY = Double.greatestFiniteMagnitude
        var maxX = -Double.greatestFiniteMagnitude
        var maxY = -Double.greatestFiniteMagnitude
        for (x, y) in points {
            minX = min(minX, x)
            minY = min(minY, y)
            maxX = max(maxX, x)
            maxY = max(maxY, y)
        }
        var l = max(0.0, min(1.0, minX / width))
        var t = max(0.0, min(1.0, minY / height))
        var r = max(0.0, min(1.0, maxX / width))
        var b = max(0.0, min(1.0, maxY / height))

        let minW = 0.08
        let minH = 0.06
        if r - l < minW {
            let mid = (l + r) / 2.0
            l = max(0.0, min(1.0 - minW, mid - minW / 2.0))
            r = min(1.0, max(minW, l + minW))
        }
        if b - t < minH {
            let mid = (t + b) / 2.0
            t = max(0.0, min(1.0 - minH, mid - minH / 2.0))
            b = min(1.0, max(minH, t + minH))
        }
        let cx = max(0.01, min(0.99, (l + r) / 2.0))
        let cy = max(0.01, min(0.99, (t + b) / 2.0))
        return LassoBounds(left: l, top: t, right: r, bottom: b, cx: cx, cy: cy, pointCount: points.count)
    }
}

public enum VoiceIntentParser {
    private static let approveTokens: Set<String> = [
        "允许", "确认", "同意", "好的", "可以", "行", "确定", "继续", "执行", "允许本次", "确认执行",
        "yes", "ok", "okay", "approve", "confirm", "proceed", "goahead"
    ]
    private static let denyTokens: Set<String> = [
        "拒绝", "取消", "不要", "不行", "算了", "别点", "不许", "停", "停止", "别执行", "关闭",
        "no", "cancel", "deny", "reject", "stop", "abort"
    ]
    private static let stopTokens: Set<String> = [
        "停", "停一下", "停下", "停止", "别动", "别点了", "急停", "停止操作", "停止操控", "住手", "暂停操控",
        "stop", "halt", "freeze", "emergencystop"
    ]

    private static func normalize(_ raw: String) -> String {
        let lower = raw.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let allowed = CharacterSet.alphanumerics
        return lower.unicodeScalars.filter { allowed.contains($0) }.map(String.init).joined()
    }

    public static func parseConfirmIntent(_ transcript: String) -> Bool? {
        let norm = normalize(transcript)
        guard !norm.isEmpty, norm.count <= 14 else { return nil }
        if denyTokens.contains(norm) { return false }
        if approveTokens.contains(norm) { return true }
        if denyTokens.contains(where: { $0.count >= 2 && norm.contains($0) }) { return false }
        if approveTokens.contains(where: { $0.count >= 2 && norm.contains($0) }) { return true }
        return nil
    }

    public static func parseEmergencyStopIntent(_ transcript: String) -> Bool {
        let norm = normalize(transcript)
        guard !norm.isEmpty, norm.count <= 10 else { return false }
        if stopTokens.contains(norm) { return true }
        return norm.count <= 6 && stopTokens.contains(where: { $0.count >= 2 && norm.contains($0) })
    }

    public static func matchPromptOption(_ transcript: String, options: [String]) -> String? {
        guard !options.isEmpty else { return nil }
        let norm = normalize(transcript)
        guard !norm.isEmpty, norm.count <= 36 else { return nil }
        let cancelWords: Set<String> = ["取消", "算了", "关闭", "不选", "都不选", "cancel", "close", "none"]
        if cancelWords.contains(norm) || (norm.count <= 8 && cancelWords.contains(where: { $0.count >= 2 && norm.contains($0) })) {
            return "__CANCEL__"
        }
        let ordinals: [(Int, [String])] = [
            (0, ["第一", "选一", "选1", "第1", "一号", "1号", "first", "option1", "number1"]),
            (1, ["第二", "选二", "选两", "选2", "第2", "二号", "2号", "second", "option2", "number2"]),
            (2, ["第三", "选三", "选3", "第3", "三号", "3号", "third", "option3", "number3"]),
            (3, ["第四", "选四", "选4", "第4", "四号", "4号", "fourth", "option4", "number4"]),
            (4, ["第五", "选五", "选5", "第5", "五号", "5号", "fifth", "option5", "number5"]),
            (5, ["第六", "选六", "选6", "第6", "六号", "6号", "sixth", "option6", "number6"])
        ]
        for (idx, pats) in ordinals where idx < options.count {
            if pats.contains(where: { norm.contains($0) }) {
                return options[idx]
            }
        }
        if let digit = Int(norm), digit >= 1 && digit <= options.count {
            return options[digit - 1]
        }
        var best: String?
        var bestLen = 0
        for opt in options {
            let optNorm = normalize(opt)
            guard !optNorm.isEmpty else { continue }
            if norm == optNorm { return opt }
            if optNorm.count >= 2 && (norm.contains(optNorm) || (norm.count >= 2 && optNorm.contains(norm))) {
                let score = min(norm.count, optNorm.count)
                if score > bestLen && abs(norm.count - optNorm.count) <= 12 {
                    bestLen = score
                    best = opt
                }
            }
        }
        return best
    }
}
