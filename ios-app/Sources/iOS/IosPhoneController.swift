#if os(iOS)
import AVFoundation
import Combine
import Foundation
import UIKit

public struct PhoneConfirmRequest: Identifiable {
    public let id: String
    public let toolName: String
    public let summary: String
    public let argsSummary: String
}

public struct PhoneActionLog: Identifiable {
    public let id = UUID()
    public let toolName: String
    public let summary: String
    public let status: String
    public let ts = Date()
}

/// Native iOS Phone Control coordinator using Apple Shortcuts, official URL Schemes,
/// UIPasteboard, and UIDevice with tiered safety confirmation and emergency stop.
@MainActor
public final class IosPhoneController: ObservableObject {
    @Published public var pendingConfirm: PhoneConfirmRequest?
    @Published public var pendingStagePrompt: StagePromptRequest?
    @Published public var recentLogs: [PhoneActionLog] = []

    public var onStageBoardShow: ((String, String, String) -> Void)?
    public var onStageBoardUpdate: ((String?, String, Bool) -> Void)?
    public var onStageBoardClose: (() -> Void)?

    private let configStore: AppConfigStore
    private let memoryStore: UserMemoryStore
    private var continuation: CheckedContinuation<Bool, Never>?
    private var promptContinuation: CheckedContinuation<String?, Never>?
    private let lowRiskTools: Set<String> = [
        "phone_status", "phone_copy_text", "phone_toggle_flashlight", "phone_navigate",
        "memory_save", "memory_forget", "memory_list",
        "stage_show_board", "stage_update_board", "stage_close_board", "stage_prompt_user"
    ]
    private let stageTools: Set<String> = [
        "stage_show_board", "stage_update_board", "stage_close_board", "stage_prompt_user",
        "memory_save", "memory_forget", "memory_list"
    ]

    public init(configStore: AppConfigStore, memoryStore: UserMemoryStore = UserMemoryStore()) {
        self.configStore = configStore
        self.memoryStore = memoryStore
        UIDevice.current.isBatteryMonitoringEnabled = true
    }

    public func resolveConfirmation(approved: Bool) {
        pendingConfirm = nil
        continuation?.resume(returning: approved)
        continuation = nil
    }

    public func resolveStagePrompt(choice: String?) {
        pendingStagePrompt = nil
        promptContinuation?.resume(returning: choice)
        promptContinuation = nil
    }

    public func tryResolveConfirmationByVoice(_ transcript: String) -> Bool? {
        guard pendingConfirm != nil, let decision = VoiceIntentParser.parseConfirmIntent(transcript) else { return nil }
        resolveConfirmation(approved: decision)
        return decision
    }

    public func tryResolveStagePromptByVoice(_ transcript: String) -> String? {
        guard let req = pendingStagePrompt, req.allowVoice,
              let matched = VoiceIntentParser.matchPromptOption(transcript, options: req.options) else { return nil }
        let choice = (matched == "__CANCEL__") ? nil : matched
        resolveStagePrompt(choice: choice)
        return matched
    }

    public func emergencyStop() {
        configStore.phoneControlEnabled = false
        resolveConfirmation(approved: false)
        resolveStagePrompt(choice: nil)
        appendLog(tool: "emergency_stop", summary: "已急停：暂停所有 AI 操控", status: "blocked")
    }

    public func openUrlDirectly(_ urlStr: String) {
        guard let url = URL(string: urlStr) else { return }
        UIImpactFeedbackGenerator(style: .light).impactOccurred()
        UIApplication.shared.open(url, options: [:], completionHandler: nil)
    }

    private func appendLog(tool: String, summary: String, status: String) {
        recentLogs.insert(PhoneActionLog(toolName: tool, summary: summary, status: status), at: 0)
        if recentLogs.count > 30 { recentLogs.removeLast() }
    }

    private func summarize(_ tool: String, _ args: [String: Any]) -> String {
        switch tool {
        case "phone_status": return "查询 iPhone 状态与电量"
        case "phone_open_app": return "打开应用：\((args["app_name"] as? String) ?? "")"
        case "phone_open_url": return "打开链接：\((args["url"] as? String) ?? "")"
        case "phone_run_shortcut": return "运行快捷指令：「\((args["shortcut_name"] as? String) ?? "")」"
        case "phone_copy_text": return "复制到剪贴板：「\(String(((args["text"] as? String) ?? "").prefix(24)))」"
        case "phone_toggle_flashlight": return ((args["enabled"] as? Bool) ?? true) ? "打开 iPhone 手电筒" : "关闭 iPhone 手电筒"
        case "phone_navigate": return "地图导航前往：「\(String(((args["destination"] as? String) ?? "").prefix(24)))」"
        case "memory_save": return "记住偏好：「\(String(((args["content"] as? String) ?? "").prefix(24)))」"
        case "memory_forget": return "忘掉记忆：「\(String(((args["keyword"] as? String) ?? "").prefix(24)))」"
        case "memory_list": return "查看本机长期记忆"
        case "stage_show_board": return "展开 AI 白板：「\(String(((args["title"] as? String) ?? "交互白板").prefix(22)))」"
        case "stage_update_board": return "更新 AI 白板内容"
        case "stage_close_board": return "关闭 AI 白板"
        case "stage_prompt_user": return "发起交互选择：「\(String(((args["title"] as? String) ?? "请选择").prefix(22)))」"
        default: return "手机操作：\(tool)"
        }
    }

    public func executeTool(name: String, args: [String: Any], audioRouteLabel: String) async -> [String: Any] {
        let summary = summarize(name, args)

        if stageTools.contains(name) {
            return await executeStageTool(name: name, args: args, summary: summary)
        }

        if !configStore.phoneControlEnabled && name != "phone_status" {
            appendLog(tool: name, summary: summary, status: "blocked")
            return ["ok": false, "error": "phone_control_disabled", "message": "用户已暂停 AI 操控手机。"]
        }

        if name == "phone_status" {
            let pct = Int(max(0, UIDevice.current.batteryLevel * 100))
            appendLog(tool: name, summary: summary, status: "done")
            return [
                "ok": true,
                "platform": "ios_native",
                "model": UIDevice.current.model,
                "ios_version": UIDevice.current.systemVersion,
                "battery_percent": pct,
                "audio_route": audioRouteLabel,
                "safety_mode": configStore.safetyMode
            ]
        }

        let needConfirm: Bool
        switch configStore.safetyMode {
        case "confirm_all": needConfirm = true
        case "auto_all": needConfirm = false
        default: needConfirm = !lowRiskTools.contains(name)
        }

        if needConfirm {
            let argsText = (try? JSONSerialization.data(withJSONObject: args)).flatMap { String(data: $0, encoding: .utf8) } ?? "{}"
            let req = PhoneConfirmRequest(id: String(UUID().uuidString.prefix(8)), toolName: name, summary: summary, argsSummary: argsText)
            UIImpactFeedbackGenerator(style: .medium).impactOccurred()
            let approved = await withCheckedContinuation { (cont: CheckedContinuation<Bool, Never>) in
                self.pendingConfirm = req
                self.continuation = cont
            }
            if !approved {
                appendLog(tool: name, summary: summary, status: "denied")
                return ["ok": false, "error": "user_denied", "message": "用户拒绝了本次手机操作请求。"]
            }
        }

        switch name {
        case "phone_open_app":
            let appName = (args["app_name"] as? String) ?? ""
            guard let scheme = IosPhoneToolCatalog.resolveIosUrlScheme(for: appName),
                  let url = URL(string: scheme) else {
                appendLog(tool: name, summary: summary, status: "error")
                return ["ok": false, "message": "未找到「\(appName)」对应的 iOS URL Scheme，可改用 phone_run_shortcut 调用快捷指令打开。"]
            }
            let opened = await UIApplication.shared.open(url)
            appendLog(tool: name, summary: summary, status: opened ? "done" : "error")
            return ["ok": opened, "url": scheme, "message": opened ? "已在 iPhone 打开 \(appName)" : "未能打开 \(appName)（请确认已安装该 App）"]

        case "phone_open_url":
            let urlStr = (args["url"] as? String) ?? ""
            guard let url = URL(string: urlStr) else {
                appendLog(tool: name, summary: summary, status: "error")
                return ["ok": false, "message": "链接格式无效"]
            }
            let opened = await UIApplication.shared.open(url)
            appendLog(tool: name, summary: summary, status: opened ? "done" : "error")
            return ["ok": opened, "message": opened ? "已打开链接" : "无法打开该链接"]

        case "phone_run_shortcut":
            let scName = (args["shortcut_name"] as? String) ?? ""
            let input = (args["input_text"] as? String) ?? ""
            let scUrlStr = IosPhoneToolCatalog.buildShortcutUrl(name: scName, inputText: input)
            guard let url = URL(string: scUrlStr) else {
                appendLog(tool: name, summary: summary, status: "error")
                return ["ok": false, "message": "快捷指令名称编码失败"]
            }
            let opened = await UIApplication.shared.open(url)
            appendLog(tool: name, summary: summary, status: opened ? "done" : "error")
            return ["ok": opened, "message": opened ? "已触发 Apple 快捷指令「\(scName)」" : "未能唤起快捷指令，请确认已安装 Apple 快捷指令 App"]

        case "phone_copy_text":
            let text = (args["text"] as? String) ?? ""
            UIPasteboard.general.string = text
            UIImpactFeedbackGenerator(style: .light).impactOccurred()
            appendLog(tool: name, summary: summary, status: "done")
            return ["ok": true, "message": "已复制到 iPhone 剪贴板"]

        case "phone_toggle_flashlight":
            let enabled = (args["enabled"] as? Bool) ?? true
            guard let dev = AVCaptureDevice.default(for: .video), dev.hasTorch else {
                appendLog(tool: name, summary: summary, status: "error")
                return ["ok": false, "message": "当前设备不支持手电筒控制"]
            }
            do {
                try dev.lockForConfiguration()
                if enabled {
                    try dev.setTorchModeOn(level: AVCaptureDevice.maxAvailableTorchLevel)
                } else {
                    dev.torchMode = .off
                }
                dev.unlockForConfiguration()
                appendLog(tool: name, summary: summary, status: "done")
                return ["ok": true, "enabled": enabled, "message": enabled ? "已打开 iPhone 手电筒" : "已关闭 iPhone 手电筒"]
            } catch {
                appendLog(tool: name, summary: summary, status: "error")
                return ["ok": false, "message": "手电筒切换失败：\(error.localizedDescription)"]
            }

        case "phone_navigate":
            let dest = ((args["destination"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            guard !dest.isEmpty else {
                return ["ok": false, "message": "目的地不能为空"]
            }
            let mode = ((args["mode"] as? String) ?? "driving").lowercased()
            let dirFlg = mode == "walking" ? "w" : (mode == "transit" ? "r" : "d")
            let enc = dest.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) ?? dest
            let mapUrlStr = "http://maps.apple.com/?daddr=\(enc)&dirflg=\(dirFlg)"
            guard let url = URL(string: mapUrlStr) else {
                return ["ok": false, "message": "导航地址编码失败"]
            }
            let opened = await UIApplication.shared.open(url)
            appendLog(tool: name, summary: summary, status: opened ? "done" : "error")
            return ["ok": opened, "destination": dest, "message": opened ? "已通过苹果地图发起前往「\(dest)」的导航" : "拉起导航失败"]

        default:
            appendLog(tool: name, summary: summary, status: "unsupported")
            return ["ok": false, "message": "iOS 沙箱不支持该底层操作，请改用 phone_run_shortcut 或 phone_open_app。"]
        }
    }

    private func executeStageTool(name: String, args: [String: Any], summary: String) async -> [String: Any] {
        switch name {
        case "stage_show_board":
            let title = ((args["title"] as? String) ?? "AI 实时交互白板").trimmingCharacters(in: .whitespacesAndNewlines)
            let md = (args["markdown"] as? String) ?? (args["content"] as? String) ?? ""
            let mode = (args["mode"] as? String) ?? "rich"
            onStageBoardShow?(title.isEmpty ? "AI 实时交互白板" : title, md, mode)
            appendLog(tool: name, summary: summary, status: "done")
            return ["ok": true, "title": title, "message": "交互白板已展示给用户（支持 Markdown/LaTeX公式/Mermaid流程图），请结合白板语音讲解。"]

        case "stage_update_board":
            let title = (args["title"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines)
            let md = (args["markdown"] as? String) ?? (args["content"] as? String) ?? ""
            let append = (args["append"] as? Bool) ?? false
            onStageBoardUpdate?(title?.isEmpty == false ? title : nil, md, append)
            appendLog(tool: name, summary: summary, status: "done")
            return ["ok": true, "append": append, "message": "白板内容已实时更新。"]

        case "stage_close_board":
            onStageBoardClose?()
            appendLog(tool: name, summary: summary, status: "done")
            return ["ok": true, "message": "已关闭交互白板。"]

        case "stage_prompt_user":
            let title = ((args["title"] as? String) ?? "请做出选择").trimmingCharacters(in: .whitespacesAndNewlines)
            let msg = ((args["message"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            var opts = ((args["options"] as? [String]) ?? []).map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }.filter { !$0.isEmpty }
            if opts.isEmpty { opts = ["确认继续", "取消"] }
            let allowVoice = (args["allow_voice"] as? Bool) ?? true
            let req = StagePromptRequest(title: title.isEmpty ? "请做出选择" : title, message: msg, options: Array(opts.prefix(6)), allowVoice: allowVoice)
            UIImpactFeedbackGenerator(style: .medium).impactOccurred()
            let choice = await withCheckedContinuation { (cont: CheckedContinuation<String?, Never>) in
                self.pendingStagePrompt = req
                self.promptContinuation = cont
            }
            if let picked = choice {
                appendLog(tool: name, summary: "\(summary) -> \(picked)", status: "done")
                return ["ok": true, "selected": picked, "message": "用户选择了：「\(picked)」，请继续。"]
            } else {
                appendLog(tool: name, summary: summary, status: "denied")
                return ["ok": false, "dismissed": true, "message": "用户关闭了决策卡片，未选择任何选项。"]
            }

        case "memory_save":
            let cat = (args["category"] as? String) ?? "preference"
            let content = ((args["content"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            guard let saved = memoryStore.saveMemory(category: cat, content: content) else {
                return ["ok": false, "message": "记忆内容不能为空"]
            }
            AgentPromptBuilder.activeMemoryDigest = memoryStore.buildPromptDigest()
            appendLog(tool: name, summary: summary, status: "done")
            return ["ok": true, "id": saved.id, "category": saved.categoryLabel, "content": saved.content, "message": "已记入本机长期记忆（\(saved.categoryLabel)）：\(saved.content)"]

        case "memory_forget":
            let kw = ((args["keyword"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            let count = memoryStore.forgetByKeyword(kw)
            AgentPromptBuilder.activeMemoryDigest = memoryStore.buildPromptDigest()
            appendLog(tool: name, summary: summary, status: "done")
            return ["ok": true, "removed_count": count, "message": count > 0 ? "已忘掉 \(count) 条包含「\(kw)」的记忆。" : "未找到包含「\(kw)」的记忆条目。"]

        case "memory_list":
            let items = memoryStore.enabledItems.map { ["id": $0.id, "category": $0.categoryLabel, "content": $0.content] }
            appendLog(tool: name, summary: summary, status: "done")
            return ["ok": true, "count": items.count, "memories": items, "message": items.isEmpty ? "当前暂无保存的长期记忆。" : "共保存 \(items.count) 条长期记忆。"]

        default:
            return ["ok": false, "message": "未知 Stage 工具"]
        }
    }
}
#endif
