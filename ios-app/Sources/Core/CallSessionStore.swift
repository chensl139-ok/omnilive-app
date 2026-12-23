import Foundation

/// Pure Swift Unidirectional Data Flow (UDF) call-session state machine for OmniLive v3.1.0.
/// Zero UIKit/SwiftUI imports so it is 100% testable via `swift run OmniLiveCoreVerify`.
public enum CallPhase: String, Equatable, Sendable {
    case idle
    case connecting
    case live
    case closing
}

public enum VisionSource: String, Equatable, Sendable {
    case none
    case camera
    case screen
}

public struct CallSessionState: Equatable {
    public var providerId: String = "moss_live"
    public var providerName: String = "MOSS-Live"
    public var modelName: String = "moss-live-1.1"
    public var callPhase: CallPhase = .idle
    public var orbState: String = "idle"
    public var statusText: String = "准备就绪 · 轻点极光球或下方通话键"
    public var bannerText: String = ""
    public var micMuted: Bool = false
    public var visionSource: VisionSource = .none
    public var visionLiveStreaming: Bool = false
    public var showingTranscriptStage: Bool = false
    public var stageBoard: StageBoardState = StageBoardState()
    public var callDurationSec: Int = 0
    public var lastAudioUsageSec: Double = 0
    public var lastVideoUsageSec: Double = 0

    public init() {}

    public var isIdle: Bool { callPhase == .idle }
    public var isLive: Bool { callPhase == .live }

    public var showStageBoardMiniBar: Bool {
        stageBoard.hasContent && stageBoard.isVisible && stageBoard.isMinimized
    }

    public var orbDimensionPoints: Double {
        if visionSource == .camera { return 86 }
        if showingTranscriptStage { return 114 }
        return 168
    }

    public func formattedDuration() -> String {
        String(format: "%02d:%02d", callDurationSec / 60, callDurationSec % 60)
    }
}

public enum VoiceSafetyRouteResult: Equatable {
    case none
    case confirmResolved(approved: Bool, toast: String)
    case promptResolved(choice: String, toast: String)
    case emergencyStop(toast: String)
}

public final class CallSessionStore {
    public private(set) var state = CallSessionState()
    private var pendingPreset: QuickPreset?

    public init() {}

    public func syncProvider(id: String, name: String, model: String) {
        state.providerId = id
        state.providerName = name
        state.modelName = model
    }

    public func beginConnecting(providerId: String, providerName: String, model: String) {
        state.providerId = providerId
        state.providerName = providerName
        state.modelName = model
        state.callPhase = .connecting
        state.orbState = "connecting"
        state.statusText = "正在建立 \(providerName) 实时链路..."
        state.bannerText = ""
        state.micMuted = false
        state.visionSource = .none
        state.visionLiveStreaming = false
        state.showingTranscriptStage = false
        state.callDurationSec = 0
        state.lastAudioUsageSec = 0
        state.lastVideoUsageSec = 0
    }

    /// Marks session live. Returns `(isFreshStart, queuedPreset)` so the caller starts audio only once.
    public func markSessionReady() -> (isFreshStart: Bool, queuedPreset: QuickPreset?) {
        let wasLive = (state.callPhase == .live)
        state.callPhase = .live
        if !wasLive {
            state.orbState = "ready"
        }
        let queued = pendingPreset
        pendingPreset = nil
        return (!wasLive, queued)
    }

    public func applyStatusChanged(rawState: String, detail: String) {
        state.orbState = (rawState == "reconnecting") ? "connecting" : rawState
        if !detail.isEmpty {
            state.statusText = detail
        }
        if rawState == "reconnecting" {
            state.bannerText = "网络波动 · \(detail)"
        }
    }

    public func beginClosing() {
        guard state.callPhase != .idle else { return }
        state.callPhase = .closing
        state.orbState = "closing"
        state.statusText = "正在安全挂断并同步用量回执..."
        pendingPreset = nil
    }

    public func finishLocally(detail: String, hasTranscripts: Bool) {
        state.callPhase = .idle
        state.orbState = "idle"
        state.callDurationSec = 0
        state.micMuted = false
        state.visionSource = .none
        state.visionLiveStreaming = false
        state.stageBoard = state.stageBoard.closed()
        state.showingTranscriptStage = hasTranscripts
        state.statusText = detail.isEmpty ? "准备就绪 · 轻点极光球或下方通话键" : detail
        pendingPreset = nil
    }

    public func queuePreset(_ preset: QuickPreset?) {
        pendingPreset = preset
    }

    public func tickDuration() {
        if state.callPhase == .live {
            state.callDurationSec += 1
        }
    }

    public func setVision(source: VisionSource, streaming: Bool) {
        state.visionSource = source
        state.visionLiveStreaming = streaming
    }

    public func setMicMuted(_ muted: Bool) {
        state.micMuted = muted
    }

    public func setShowingTranscriptStage(_ showing: Bool, clearBanner: Bool = false) {
        state.showingTranscriptStage = showing
        if clearBanner { state.bannerText = "" }
    }

    public func applyUsageReceipt(audioMs: Int64, videoMs: Int64) {
        state.lastAudioUsageSec = Double(audioMs) / 1000.0
        state.lastVideoUsageSec = Double(videoMs) / 1000.0
        let a = String(format: "%.1f", state.lastAudioUsageSec)
        let v = String(format: "%.1f", state.lastVideoUsageSec)
        state.bannerText = "本次用量回执 · 语音 \(a)s · 视频 \(v)s（已归档）"
    }

    public func applyStageBoardShow(title: String, markdown: String, mode: String, nowMs: Int64 = Int64(Date().timeIntervalSince1970 * 1000)) {
        state.stageBoard = state.stageBoard.showing(title: title, markdown: markdown, mode: mode, nowMs: nowMs)
    }

    public func applyStageBoardUpdate(title: String?, markdown: String, append: Bool, nowMs: Int64 = Int64(Date().timeIntervalSince1970 * 1000)) {
        state.stageBoard = state.stageBoard.updating(title: title, markdown: markdown, append: append, nowMs: nowMs)
    }

    public func applyStageBoardMinimize(_ minimized: Bool) {
        state.stageBoard = state.stageBoard.minimized(minimized)
        if !minimized { state.stageBoard.isVisible = true }
    }

    public func applyStageBoardClose() {
        state.stageBoard = state.stageBoard.closed()
    }

    public func routeVoiceSafetyLoop(
        userText: String,
        tryResolveConfirm: (String) -> Bool?,
        tryResolvePrompt: (String) -> String?,
        allowEmergencyStop: Bool
    ) -> VoiceSafetyRouteResult {
        if let decision = tryResolveConfirm(userText) {
            return .confirmResolved(approved: decision, toast: decision ? "已口头允许执行" : "已口头拒绝操作")
        }
        if let picked = tryResolvePrompt(userText) {
            let msg = picked == "__CANCEL__" ? "已口头取消决策卡" : "已口头选择：\(picked)"
            return .promptResolved(choice: picked, toast: msg)
        }
        if allowEmergencyStop && VoiceIntentParser.parseEmergencyStopIntent(userText) {
            return .emergencyStop(toast: "收到口头指令，已立即急停操控")
        }
        return .none
    }
}
