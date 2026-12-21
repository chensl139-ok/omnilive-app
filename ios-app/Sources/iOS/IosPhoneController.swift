#if os(iOS)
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
    @Published public var recentLogs: [PhoneActionLog] = []

    private let configStore: AppConfigStore
    private var continuation: CheckedContinuation<Bool, Never>?
    private let lowRiskTools: Set<String> = ["phone_status", "phone_copy_text"]

    public init(configStore: AppConfigStore) {
        self.configStore = configStore
        UIDevice.current.isBatteryMonitoringEnabled = true
    }

    public func resolveConfirmation(approved: Bool) {
        pendingConfirm = nil
        continuation?.resume(returning: approved)
        continuation = nil
    }

    public func emergencyStop() {
        configStore.phoneControlEnabled = false
        resolveConfirmation(approved: false)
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
        default: return "手机操作：\(tool)"
        }
    }

    public func executeTool(name: String, args: [String: Any], audioRouteLabel: String) async -> [String: Any] {
        let summary = summarize(name, args)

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

        default:
            appendLog(tool: name, summary: summary, status: "unsupported")
            return ["ok": false, "message": "iOS 沙箱不支持该底层操作，请改用 phone_run_shortcut 或 phone_open_app。"]
        }
    }
}
#endif
