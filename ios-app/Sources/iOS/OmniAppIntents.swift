#if os(iOS)
import AppIntents
import Foundation

public extension Notification.Name {
    static let omniLiveQuickAction = Notification.Name("com.omnilive.app.quickAction")
}

/// Bind directly to iPhone 15 Pro / 16 Action Button, Lock Screen, or Siri Shortcuts!
@available(iOS 16.0, *)
public struct StartOmniLiveCallIntent: AppIntent {
    public static var title: LocalizedStringResource = "开始 OmniLive 实时对话"
    public static var description = IntentDescription("一键唤起 OmniLive 并直接接通全双工多模态语音通话。")
    public static var openAppWhenRun: Bool = true

    public init() {}

    @MainActor
    public func perform() async throws -> some IntentResult {
        NotificationCenter.default.post(name: .omniLiveQuickAction, object: "start_call")
        return .result()
    }
}

@available(iOS 16.0, *)
public struct StartOmniVisionIntent: AppIntent {
    public static var title: LocalizedStringResource = "OmniLive 实时视觉问答"
    public static var description = IntentDescription("一键打开 OmniLive 实时摄像头与多模态语音问答。")
    public static var openAppWhenRun: Bool = true

    public init() {}

    @MainActor
    public func perform() async throws -> some IntentResult {
        NotificationCenter.default.post(name: .omniLiveQuickAction, object: "start_vision")
        return .result()
    }
}

@available(iOS 16.0, *)
public struct OmniLiveAppShortcuts: AppShortcutsProvider {
    public static var appShortcuts: [AppShortcut] {
        AppShortcut(
            intent: StartOmniLiveCallIntent(),
            phrases: [
                "用 \(.applicationName) 开始对话",
                "打开 \(.applicationName) 语音",
                "Start \(.applicationName)"
            ],
            shortTitle: "开始对话",
            systemImageName: "waveform.circle.fill"
        )
        AppShortcut(
            intent: StartOmniVisionIntent(),
            phrases: [
                "用 \(.applicationName) 看画面",
                "打开 \(.applicationName) 实时视觉"
            ],
            shortTitle: "实时视觉",
            systemImageName: "video.circle.fill"
        )
    }
}
#endif
