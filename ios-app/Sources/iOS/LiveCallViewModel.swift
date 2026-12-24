#if os(iOS)
import AVFoundation
import Combine
import Foundation
import SwiftUI
import UIKit

public struct TranscriptItem: Identifiable, Equatable {
    public let id: String
    public let role: String // "user" | "assistant" | "action"
    public var text: String
    public var isFinal: Bool
    public let timeLabel: String
    public var status: String
    public var detail: String

    public init(id: String, role: String, text: String, isFinal: Bool, timeLabel: String? = nil, status: String = "done", detail: String = "") {
        self.id = id
        self.role = role
        self.text = text
        self.isFinal = isFinal
        if let tl = timeLabel {
            self.timeLabel = tl
        } else {
            let df = DateFormatter()
            df.dateFormat = "HH:mm"
            self.timeLabel = df.string(from: Date())
        }
        self.status = status
        self.detail = detail
    }
}

@MainActor
public final class LiveCallViewModel: ObservableObject, LiveAdapterDelegate, NativeAudioDelegate {
    @Published public var callState: String = "idle" // idle | connecting | live | closing
    @Published public var orbState: String = "idle"
    @Published public var statusText: String = "准备就绪 · 轻点极光球或下方通话键"
    @Published public var callDurationSec: Int = 0
    @Published public var transcripts: [TranscriptItem] = []
    @Published public var debugLogs: [String] = []
    @Published public var bannerText: String = ""
    @Published public var toastText: String = ""
    @Published public var mossVoices: [VoiceItem] = ProviderCatalog.byId("moss_live").defaultVoices
    @Published public var showTextComposer: Bool = false
    @Published public var showingTranscriptStage: Bool = false
    @Published public var stageBoard: StageBoardState = StageBoardState()
    @Published public var showStageBoardSheet: Bool = false
    @Published public var showLassoSheet: Bool = false
    @Published public var lassoInitialImage: UIImage? = nil

    public let sessionStore = CallSessionStore()
    public let configStore = AppConfigStore()
    public let historyStore = SessionHistoryStore()
    public let presetStore = QuickPresetStore()
    public let memoryStore = UserMemoryStore()
    public let audioEngine = NativeAudioEngine()
    public let cameraEngine = CameraEngine()
    public let screenBroadcast = ScreenBroadcastManager()
    public lazy var phoneController = IosPhoneController(configStore: configStore, memoryStore: memoryStore)

    private var activeAdapter: LiveProviderAdapter?
    private var negotiatedVideo: NegotiatedVideo?
    private var requirePlaybackAck = false
    private var callTimer: Timer?
    private var currentSessionId: String = ""
    private var callStartedAtMs: Int64 = 0
    private var lastAudioUsageSec: Double = 0
    private var lastVideoUsageSec: Double = 0
    private var pendingPreset: QuickPreset?
    private var pendingResumeSession: SavedSession?
    private var cancellables = Set<AnyCancellable>()

    public init() {
        audioEngine.delegate = self
        configStore.objectWillChange.sink { [weak self] _ in self?.objectWillChange.send() }.store(in: &cancellables)
        historyStore.objectWillChange.sink { [weak self] _ in self?.objectWillChange.send() }.store(in: &cancellables)
        presetStore.objectWillChange.sink { [weak self] _ in self?.objectWillChange.send() }.store(in: &cancellables)
        memoryStore.objectWillChange.sink { [weak self] _ in self?.objectWillChange.send() }.store(in: &cancellables)
        audioEngine.objectWillChange.sink { [weak self] _ in self?.objectWillChange.send() }.store(in: &cancellables)
        cameraEngine.objectWillChange.sink { [weak self] _ in self?.objectWillChange.send() }.store(in: &cancellables)
        screenBroadcast.objectWillChange.sink { [weak self] _ in self?.objectWillChange.send() }.store(in: &cancellables)
        phoneController.objectWillChange.sink { [weak self] _ in self?.objectWillChange.send() }.store(in: &cancellables)
        NotificationCenter.default.publisher(for: .omniLiveQuickAction)
            .receive(on: RunLoop.main)
            .sink { [weak self] note in
                guard let self = self, let action = note.object as? String else { return }
                switch action {
                case "start_call":
                    if self.callState == "idle" { self.startCall() }
                case "start_vision":
                    let visionPreset = QuickPreset(id: "intent_vision", emoji: "📷", title: "实时视觉", subtitle: "", actionType: "camera", promptText: "", builtIn: true)
                    self.runPreset(visionPreset) {}
                default:
                    break
                }
            }
            .store(in: &cancellables)
        phoneController.onStageBoardShow = { [weak self] title, md, mode in
            guard let self = self else { return }
            self.sessionStore.applyStageBoardShow(title: title, markdown: md, mode: mode)
            self.stageBoard = self.sessionStore.state.stageBoard
            self.showStageBoardSheet = true
        }
        phoneController.onStageBoardUpdate = { [weak self] title, md, append in
            guard let self = self else { return }
            self.sessionStore.applyStageBoardUpdate(title: title, markdown: md, append: append)
            self.stageBoard = self.sessionStore.state.stageBoard
            self.showStageBoardSheet = true
        }
        phoneController.onStageBoardClose = { [weak self] in
            guard let self = self else { return }
            self.sessionStore.applyStageBoardClose()
            self.stageBoard = self.sessionStore.state.stageBoard
            self.showStageBoardSheet = false
        }

        cameraEngine.getCaptureSamples = { [weak self] in
            self?.audioEngine.getCaptureSamples() ?? 0
        }
        cameraEngine.onEncodedFrame = { [weak self] samples, isKey, bytes in
            guard let self = self else { return }
            Task { @MainActor in
                if self.callState == "live" {
                    self.activeAdapter?.sendVideoEncoded(source: "camera", captureSamples: samples, keyFrame: isKey, encoded: bytes)
                }
            }
        }
        cameraEngine.onJpegFrame = { [weak self] jpeg in
            guard let self = self else { return }
            Task { @MainActor in
                if self.callState == "live" { self.activeAdapter?.sendVideoJpeg(jpeg) }
            }
        }

        screenBroadcast.getCaptureSamples = { [weak self] in
            self?.audioEngine.getCaptureSamples() ?? 0
        }
        screenBroadcast.onSharingStateChanged = { [weak self] active, usesH264 in
            guard let self = self else { return }
            Task { @MainActor in
                if self.callState == "live" && usesH264 {
                    self.activeAdapter?.setVideoState(source: "screen", enabled: active)
                }
            }
        }
        screenBroadcast.onScreenEncodedFrame = { [weak self] samples, isKey, bytes in
            guard let self = self else { return }
            Task { @MainActor in
                if self.callState == "live" {
                    self.activeAdapter?.sendVideoEncoded(source: "screen", captureSamples: samples, keyFrame: isKey, encoded: bytes)
                }
            }
        }
        screenBroadcast.onScreenJpegFrame = { [weak self] jpeg in
            guard let self = self else { return }
            Task { @MainActor in
                if self.callState == "live" { self.activeAdapter?.sendVideoJpeg(jpeg) }
            }
        }
        Task { await refreshMossVoices(silent: true) }
    }

    public var isVisionLive: Bool {
        cameraEngine.isStreamingVideo || (cameraEngine.isActive && negotiatedVideo?.mode == "jpeg") || screenBroadcast.isSharing
    }

    public var activeVisionBadge: String {
        if screenBroadcast.isSharing {
            let fpsStr = screenBroadcast.liveFps > 0 ? " · \(screenBroadcast.liveFps)fps" : ""
            return "● \(screenBroadcast.modeLabel)\(fpsStr)"
        }
        if cameraEngine.isActive {
            let fpsStr = cameraEngine.liveFps > 0 ? " · \(cameraEngine.liveFps)fps" : ""
            return "● \(cameraEngine.modeLabel)\(fpsStr)"
        }
        return ""
    }

    public var activeSpec: ProviderSpec {
        ProviderCatalog.byId(configStore.activeProviderId)
    }

    public var activeSettings: ProviderSettings {
        configStore.getSettings(for: configStore.activeProviderId)
    }

    public func showToast(_ msg: String) {
        toastText = msg
        Task {
            try? await Task.sleep(nanoseconds: 2_600_000_000)
            if self.toastText == msg { self.toastText = "" }
        }
    }

    public func refreshMossVoices(silent: Bool = false) async {
        let cfg = configStore.getSettings(for: "moss_live")
        let fetched = await MossLiveAdapter.fetchVoices(apiBaseUrl: cfg.apiBaseUrl, apiKey: cfg.apiKey)
        mossVoices = fetched
        if !silent { showToast("已同步 \(fetched.count) 个 MOSS 音色") }
    }

    public func runPreset(_ preset: QuickPreset, onOpenPhoneSheet: () -> Void) {
        switch preset.actionType {
        case "phone_sheet":
            onOpenPhoneSheet()
        case "camera":
            if callState == "live" { toggleCamera() } else { startCall(preset: preset) }
        case "screen":
            if callState == "live" {
                showToast("点击下方「共享屏幕」图标开始")
            } else {
                startCall(preset: preset)
            }
        case "lasso":
            if callState == "live" {
                openLassoSheet()
            } else {
                startCall(preset: preset)
            }
        default:
            if callState == "live" {
                if !preset.promptText.isEmpty {
                    sendText(preset.promptText)
                    showToast("已派发：\(preset.title)")
                }
            } else {
                startCall(preset: preset)
            }
        }
    }

    public func openLassoSheet() {
        guard callState == "live" else {
            showToast("请先发起通话后再使用圈画提问")
            return
        }
        lassoInitialImage = cameraEngine.isActive ? cameraEngine.captureLatestUIImage() : nil
        showLassoSheet = true
    }

    public func sendLassoImage(dataUrl: String, bounds: LassoBounds, note: String) {
        guard callState == "live" else { return }
        let prompt = bounds.buildPromptInstruction(userNote: note)
        activeAdapter?.sendImageSnapshot(dataUrl: dataUrl, prompt: prompt)
        showingTranscriptStage = true
        let cxPct = Int(bounds.cx * 100)
        let cyPct = Int(bounds.cy * 100)
        transcripts.append(
            TranscriptItem(
                id: "u:lasso:\(UUID().uuidString.prefix(6))",
                role: "user",
                text: "✏️ [圈画提问 · 区域 (\(cxPct)%, \(cyPct)%)]\(note.isEmpty ? "" : " \(note)")",
                isFinal: true
            )
        )
        showToast("已发送圈画区域给 AI")
    }

    public func reopenStageBoard() {
        guard stageBoard.hasContent else {
            showToast("暂无 AI 白板内容，可直接说「打开白板讲题或画流程图」")
            return
        }
        stageBoard = stageBoard.minimized(false)
        stageBoard.isVisible = true
        showStageBoardSheet = true
    }

    public func minimizeStageBoard() {
        stageBoard = stageBoard.minimized(true)
        showStageBoardSheet = false
    }

    public func closeStageBoard() {
        stageBoard = stageBoard.closed()
        showStageBoardSheet = false
    }

    public func replaySession(_ session: SavedSession) {
        guard callState == "idle" else {
            showToast("请先挂断当前通话再回看历史记录")
            return
        }
        transcripts = session.messages.map {
            TranscriptItem(id: $0.id, role: $0.role, text: $0.text, isFinal: true, timeLabel: $0.tsText, status: $0.status, detail: $0.detail)
        }
        showingTranscriptStage = true
        bannerText = "历史会话 · \(session.providerName) · \(session.messages.count) 条记录"
    }

    public func resumeSession(_ session: SavedSession) {
        guard callState == "idle" else {
            showToast("请先挂断当前通话再延续历史会话")
            return
        }
        pendingResumeSession = session
        startCall()
    }

    public func returnToLaunchpad() {
        showingTranscriptStage = false
        bannerText = ""
    }

    public func copyCurrentTranscriptMarkdown() {
        let saved = transcripts.map {
            SavedMessage(id: $0.id, role: $0.role, text: $0.text, tsText: $0.timeLabel, status: $0.status, detail: $0.detail)
        }
        guard !saved.isEmpty else { return }
        let sess = SavedSession(
            id: "export",
            providerId: activeSpec.id,
            providerName: activeSpec.name,
            model: activeSettings.model,
            startedAtMs: Int64(Date().timeIntervalSince1970 * 1000),
            durationSec: callDurationSec,
            audioUsageSec: lastAudioUsageSec,
            videoUsageSec: lastVideoUsageSec,
            messages: saved
        )
        UIPasteboard.general.string = SessionHistoryStore.exportAsMarkdown(sess)
        showToast("已复制对话 Markdown")
    }

    public func switchVoiceLive(_ voice: VoiceItem) {
        var cfg = activeSettings
        cfg.voiceId = voice.id
        configStore.saveSettings(cfg)
        if callState == "live" && cfg.providerId == "moss_live" {
            activeAdapter?.changeVoice(voice.id)
        }
        showToast("已切换音色：\(voice.name)")
    }

    public func sendGalleryImageData(_ rawData: Data, prompt: String = "") {
        guard callState == "live", let image = UIImage(data: rawData) else { return }
        let longest = max(image.size.width, image.size.height)
        let scale = min(1.0, 1024.0 / max(1.0, longest))
        let targetSize = CGSize(width: image.size.width * scale, height: image.size.height * scale)
        let renderer = UIGraphicsImageRenderer(size: targetSize)
        let resized = renderer.image { _ in image.draw(in: CGRect(origin: .zero, size: targetSize)) }
        guard let jpeg = resized.jpegData(compressionQuality: 0.80) else { return }
        let dataUrl = "data:image/jpeg;base64,\(jpeg.base64EncodedString())"
        let textPrompt = prompt.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
            ? "请帮我分析这张图片里的内容，简短清晰地回答我。"
            : prompt
        activeAdapter?.sendImageSnapshot(dataUrl: dataUrl, prompt: textPrompt)
        showToast("已发送相册图片给 AI")
    }

    public func startCall(preset: QuickPreset? = nil) {
        let cfg = activeSettings
        guard cfg.isConfigured else {
            showToast("请先点击右上角「⚙️」填写 \(activeSpec.name) 的 API Key")
            return
        }
        pendingPreset = preset
        UIImpactFeedbackGenerator(style: .medium).impactOccurred()
        AVAudioSession.sharedInstance().requestRecordPermission { [weak self] granted in
            Task { @MainActor in
                guard let self = self else { return }
                if !granted {
                    self.pendingPreset = nil
                    self.showToast("请在系统设置中允许 OmniLive 使用麦克风")
                    return
                }
                self.beginCall(with: cfg)
            }
        }
    }

    public func handleOrbTap() {
        UIImpactFeedbackGenerator(style: .light).impactOccurred()
        if callState == "idle" {
            startCall()
        } else if callState == "live" && orbState == "speaking" {
            manualInterrupt()
        }
    }

    private func beginCall(with cfg: ProviderSettings) {
        let resuming = pendingResumeSession
        pendingResumeSession = nil
        AgentPromptBuilder.activeMemoryDigest = memoryStore.buildPromptDigest()
        AgentPromptBuilder.activeContinuationDigest = resuming.map { UserMemoryStore.buildContinuationDigest(from: $0) } ?? ""

        callState = "connecting"
        orbState = "connecting"
        if let prev = resuming {
            statusText = "正在延续上次对话 · 连接 \(activeSpec.name)..."
            transcripts = prev.messages.map {
                TranscriptItem(id: $0.id, role: $0.role, text: $0.text, isFinal: true, timeLabel: $0.tsText, status: $0.status, detail: $0.detail)
            }
            showingTranscriptStage = !transcripts.isEmpty
            bannerText = "已载入历史上下文 · \(prev.previewTitle)"
        } else {
            statusText = "正在连接 \(activeSpec.name)..."
            bannerText = ""
            transcripts.removeAll()
            showingTranscriptStage = false
        }
        currentSessionId = String(UUID().uuidString.prefix(12))
        callStartedAtMs = Int64(Date().timeIntervalSince1970 * 1000)
        lastAudioUsageSec = 0
        lastVideoUsageSec = 0
        audioEngine.isMuted = false
        negotiatedVideo = nil
        requirePlaybackAck = false

        let adapter = LiveProviderFactory.create(
            settings: cfg,
            phoneControlEnabled: configStore.phoneControlEnabled,
            delegate: self
        )
        activeAdapter = adapter
        adapter.connect()
    }

    private func persistCurrentSession() {
        guard !transcripts.isEmpty, !currentSessionId.isEmpty else { return }
        let savedMsgs = transcripts.map {
            SavedMessage(id: $0.id, role: $0.role, text: $0.text, tsText: $0.timeLabel, status: $0.status, detail: $0.detail)
        }
        let session = SavedSession(
            id: currentSessionId,
            providerId: activeSpec.id,
            providerName: activeSpec.name,
            model: activeSettings.model,
            startedAtMs: callStartedAtMs > 0 ? callStartedAtMs : Int64(Date().timeIntervalSince1970 * 1000),
            durationSec: max(1, callDurationSec),
            audioUsageSec: lastAudioUsageSec,
            videoUsageSec: lastVideoUsageSec,
            messages: savedMsgs
        )
        historyStore.saveOrUpdate(session)
    }

    public func hangUp() {
        guard callState != "idle" else { return }
        persistCurrentSession()
        UIImpactFeedbackGenerator(style: .medium).impactOccurred()
        callState = "closing"
        orbState = "closing"
        statusText = "正在挂断并获取用量回执..."
        pendingPreset = nil
        stopMedia()
        let ad = activeAdapter
        activeAdapter = nil
        ad?.close()

        Task {
            try? await Task.sleep(nanoseconds: 3_500_000_000)
            if self.callState == "closing" {
                self.finishCallLocally("通话已结束")
            }
        }
    }

    private func stopMedia() {
        callTimer?.invalidate()
        callTimer = nil
        cameraEngine.stop()
        screenBroadcast.stopListening()
        audioEngine.stop()
        phoneController.resolveConfirmation(approved: false)
        phoneController.resolveStagePrompt(choice: nil)
    }

    private func finishCallLocally(_ detail: String) {
        persistCurrentSession()
        callState = "idle"
        orbState = "idle"
        callDurationSec = 0
        showTextComposer = false
        showStageBoardSheet = false
        showLassoSheet = false
        stageBoard = stageBoard.closed()
        pendingPreset = nil
        stopMedia()
        showingTranscriptStage = !transcripts.isEmpty
        statusText = detail.isEmpty ? "准备就绪 · 轻点极光球或下方通话键" : detail
    }

    public func toggleMic() {
        guard callState == "live" else { return }
        UIImpactFeedbackGenerator(style: .light).impactOccurred()
        audioEngine.isMuted.toggle()
        activeAdapter?.setMicState(!audioEngine.isMuted)
        showToast(audioEngine.isMuted ? "麦克风已静音" : "麦克风已开启")
    }

    public func toggleCamera() {
        guard callState == "live" else { return }
        UIImpactFeedbackGenerator(style: .light).impactOccurred()
        if cameraEngine.isActive {
            cameraEngine.stop()
            activeAdapter?.setVideoState(source: "camera", enabled: false)
            return
        }
        AVCaptureDevice.requestAccess(for: .video) { [weak self] ok in
            Task { @MainActor in
                guard let self = self else { return }
                if !ok {
                    self.showToast("请在系统设置中允许使用摄像头")
                    return
                }
                let neg = self.negotiatedVideo
                let useH264 = (neg?.mode == "stream" && (neg?.codec?.lowercased() == "h264" || neg?.codec?.lowercased() == "avc"))
                let useJpeg = (neg?.mode == "jpeg")
                self.cameraEngine.start(
                    enableH264Stream: useH264,
                    maxLongSide: neg?.maxLongSide ?? 640,
                    bitrateKbps: neg?.bitrateKbps ?? 600,
                    fps: neg?.fps ?? 8,
                    streamJpeg: useJpeg
                )
                if self.cameraEngine.isStreamingVideo {
                    self.activeAdapter?.setVideoState(source: "camera", enabled: true)
                    self.showToast("已开启 H.264 实时视觉理解，直接对准画面提问即可")
                }
            }
        }
    }

    public func sendCameraSnapshot() {
        guard callState == "live", cameraEngine.isActive else { return }
        guard let url = cameraEngine.captureSnapshotDataUrl() else {
            showToast("摄像头尚未就绪")
            return
        }
        UIImpactFeedbackGenerator(style: .light).impactOccurred()
        activeAdapter?.sendImageSnapshot(dataUrl: url, prompt: "请仔细看我发的高清特写画面，简短告诉我你看到了什么。")
        showToast("已发送高清特写给 AI")
    }

    public func manualInterrupt() {
        guard callState == "live" else { return }
        UIImpactFeedbackGenerator(style: .light).impactOccurred()
        audioEngine.stopPlayback(runId: nil, turnId: nil, reason: "user_button", emitAck: requirePlaybackAck)
        activeAdapter?.cancelResponse()
        orbState = "listening"
        statusText = "已手动打断，请继续说..."
    }

    public func emergencyStop() {
        UINotificationFeedbackGenerator().notificationOccurred(.warning)
        phoneController.emergencyStop()
        audioEngine.stopPlayback(runId: nil, turnId: nil, reason: "emergency_stop", emitAck: requirePlaybackAck)
        activeAdapter?.cancelResponse()
        showToast("已急停：暂停所有 AI 手机操控")
    }

    public func sendText(_ text: String) {
        guard callState == "live", !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return }
        activeAdapter?.sendText(text)
    }

    // MARK: - LiveAdapterDelegate
    public nonisolated func onSessionReady(_ info: SessionReadyInfo) {
        Task { @MainActor in
            let wasAlreadyLive = (self.callState == "live")
            self.negotiatedVideo = info.negotiatedVideo
            self.requirePlaybackAck = info.requirePlaybackAck
            do {
                if !wasAlreadyLive {
                    try self.audioEngine.start(outputSampleRate: info.outputSampleRate)
                    let useH264Screen = (info.negotiatedVideo?.mode == "stream" && (info.negotiatedVideo?.codec?.lowercased() == "h264" || info.negotiatedVideo?.codec?.lowercased() == "avc"))
                    self.screenBroadcast.startListening(
                        enableH264Stream: useH264Screen,
                        maxLongSide: info.negotiatedVideo?.maxLongSide ?? 640,
                        bitrateKbps: info.negotiatedVideo?.bitrateKbps ?? 600
                    )
                    self.callDurationSec = 0
                    self.callTimer?.invalidate()
                    self.callTimer = Timer.scheduledTimer(withTimeInterval: 1.0, repeats: true) { [weak self] _ in
                        Task { @MainActor in self?.callDurationSec += 1 }
                    }
                }
                self.callState = "live"
                self.orbState = "ready"
                if let preset = self.pendingPreset {
                    self.pendingPreset = nil
                    switch preset.actionType {
                    case "camera": self.toggleCamera()
                    case "screen": self.showToast("已接通！点击下方「共享屏幕」即可开始实时全屏视觉理解")
                    case "lasso": self.openLassoSheet()
                    case "prompt":
                        if !preset.promptText.isEmpty {
                            try? await Task.sleep(nanoseconds: 450_000_000)
                            if self.callState == "live" { self.sendText(preset.promptText) }
                        }
                    default: break
                    }
                }
            } catch {
                self.showToast("音频初始化失败: \(error.localizedDescription)")
                self.hangUp()
            }
        }
    }

    public nonisolated func onStatusChanged(state: String, detail: String) {
        Task { @MainActor in
            self.orbState = (state == "reconnecting") ? "connecting" : state
            self.statusText = detail
            if state == "reconnecting" {
                self.bannerText = "🔄 \(detail)"
            } else if state == "closed" && self.callState != "idle" {
                self.finishCallLocally(detail)
            }
        }
    }

    public nonisolated func onTranscript(role: String, text: String, mode: String, final: Bool, key: String) {
        Task { @MainActor in
            if text.isEmpty && !final { return }
            if role == "user" && final && !text.isEmpty {
                let routeRes = self.sessionStore.routeVoiceSafetyLoop(
                    userText: text,
                    tryResolveConfirm: { self.phoneController.tryResolveConfirmationByVoice($0) },
                    tryResolvePrompt: { self.phoneController.tryResolveStagePromptByVoice($0) },
                    allowEmergencyStop: self.configStore.phoneControlEnabled
                )
                switch routeRes {
                case .confirmResolved(_, let toast), .promptResolved(_, let toast):
                    self.showToast(toast)
                case .emergencyStop(let toast):
                    self.emergencyStop()
                    self.showToast(toast)
                case .none:
                    break
                }
            }
            self.showingTranscriptStage = true
            if let idx = self.transcripts.firstIndex(where: { $0.id == key }) {
                if mode == "delta" {
                    self.transcripts[idx].text += text
                } else {
                    self.transcripts[idx].text = text
                }
                self.transcripts[idx].isFinal = final
            } else {
                self.transcripts.append(TranscriptItem(id: key, role: role, text: text, isFinal: final))
                if self.transcripts.count > 120 { self.transcripts.removeFirst() }
            }
        }
    }

    public nonisolated func onAudioChunk(pcm: Data, sampleRate: Int, runId: String, turnId: String, chunkId: String, requireAck: Bool) {
        Task { @MainActor in
            self.audioEngine.enqueuePcm16(pcm, sampleRate: sampleRate, runId: runId, turnId: turnId, chunkId: chunkId, requireAck: requireAck)
        }
    }

    public nonisolated func onAudioDone(runId: String, turnId: String, requireAck: Bool) {
        Task { @MainActor in
            self.audioEngine.markAudioDone(runId: runId, turnId: turnId, requireAck: requireAck)
        }
    }

    public nonisolated func onAudioStop(runId: String, turnId: String, reason: String, requireAck: Bool) {
        Task { @MainActor in
            self.audioEngine.stopPlayback(runId: runId, turnId: turnId, reason: reason, emitAck: requireAck)
        }
    }

    public nonisolated func onUsageReceipt(audioMs: Int64, videoMs: Int64, searchCount: Int) {
        Task { @MainActor in
            self.lastAudioUsageSec = Double(audioMs) / 1000.0
            self.lastVideoUsageSec = Double(videoMs) / 1000.0
            self.persistCurrentSession()
            let a = String(format: "%.1f", self.lastAudioUsageSec)
            let v = String(format: "%.1f", self.lastVideoUsageSec)
            self.bannerText = "本次用量回执 · 语音 \(a)s · 视频 \(v)s（已归档至历史）"
        }
    }

    public nonisolated func onDebugLog(dir: String, event: String, summary: String) {
        let df = DateFormatter()
        df.dateFormat = "HH:mm:ss"
        let line = "[\(df.string(from: Date()))] \(dir.uppercased()) \(event): \(summary.prefix(160))"
        Task { @MainActor in
            self.debugLogs.append(line)
            if self.debugLogs.count > 200 { self.debugLogs.removeFirst() }
        }
    }

    public nonisolated func onError(code: String, message: String) {
        onDebugLog(dir: "err", event: code, summary: message)
        Task { @MainActor in self.showToast("\(code): \(message)") }
    }

    public nonisolated func executePhoneTool(name: String, args: [String: Any]) async -> [String: Any] {
        let actionId = "act:\(UUID().uuidString.prefix(8))"
        await MainActor.run {
            self.onDebugLog(dir: "sys", event: "phone.\(name)", summary: "executing")
            self.showingTranscriptStage = true
            self.transcripts.append(TranscriptItem(id: actionId, role: "action", text: "执行工具：\(name)", isFinal: false, status: "running"))
        }
        let route = await MainActor.run { self.audioEngine.routeLabel }
        let res = await phoneController.executeTool(name: name, args: args, audioRouteLabel: route)
        let ok = (res["ok"] as? Bool) ?? false
        let msg = (res["message"] as? String) ?? ""
        await MainActor.run {
            if let idx = self.transcripts.firstIndex(where: { $0.id == actionId }) {
                self.transcripts[idx].status = ok ? "done" : "error"
                self.transcripts[idx].detail = msg
                self.transcripts[idx].isFinal = true
            }
        }
        return res
    }

    // MARK: - NativeAudioDelegate
    public nonisolated func onMicPcm16(_ pcm640: Data, captureSamples: UInt64) {
        Task { @MainActor in
            if self.callState == "live" { self.activeAdapter?.sendAudioPcm16(pcm640) }
        }
    }

    public nonisolated func onChunkPlayed(runId: String, turnId: String, chunkId: String) {
        Task { @MainActor in self.activeAdapter?.reportPlaybackChunkCompleted(runId: runId, turnId: turnId, chunkId: chunkId) }
    }

    public nonisolated func onTurnPlaybackCompleted(runId: String, turnId: String) {
        Task { @MainActor in self.activeAdapter?.reportPlaybackCompleted(runId: runId, turnId: turnId) }
    }

    public nonisolated func onTurnPlaybackStopped(runId: String, turnId: String, playedAudioMs: Int, reason: String) {
        Task { @MainActor in self.activeAdapter?.reportPlaybackStopped(runId: runId, turnId: turnId, playedAudioMs: playedAudioMs, reason: reason) }
    }

    public nonisolated func onAudioRouteChanged(label: String, isBluetooth: Bool) {
        onDebugLog(dir: "sys", event: "audio.route", summary: "\(label) (bt=\(isBluetooth))")
    }
}
#endif
