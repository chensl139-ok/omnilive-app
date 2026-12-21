#if os(iOS)
import AVFoundation
import Combine
import Foundation
import SwiftUI

public struct TranscriptItem: Identifiable, Equatable {
    public let id: String
    public let role: String // "user" | "assistant"
    public var text: String
    public var isFinal: Bool
}

@MainActor
public final class LiveCallViewModel: ObservableObject, LiveAdapterDelegate, NativeAudioDelegate {
    @Published public var callState: String = "idle" // idle | connecting | live | closing
    @Published public var orbState: String = "idle"
    @Published public var statusText: String = "准备就绪 · 点击下方绿色按钮通话"
    @Published public var callDurationSec: Int = 0
    @Published public var transcripts: [TranscriptItem] = []
    @Published public var debugLogs: [String] = []
    @Published public var bannerText: String = ""
    @Published public var toastText: String = ""
    @Published public var mossVoices: [VoiceItem] = ProviderCatalog.byId("moss_live").defaultVoices
    @Published public var showTextComposer: Bool = false

    public let configStore = AppConfigStore()
    public let audioEngine = NativeAudioEngine()
    public let cameraEngine = CameraEngine()
    public let screenBroadcast = ScreenBroadcastManager()
    public lazy var phoneController = IosPhoneController(configStore: configStore)

    private var activeAdapter: LiveProviderAdapter?
    private var negotiatedVideo: NegotiatedVideo?
    private var requirePlaybackAck = false
    private var callTimer: Timer?
    private var cancellables = Set<AnyCancellable>()

    public init() {
        audioEngine.delegate = self
        configStore.objectWillChange.sink { [weak self] _ in self?.objectWillChange.send() }.store(in: &cancellables)
        audioEngine.objectWillChange.sink { [weak self] _ in self?.objectWillChange.send() }.store(in: &cancellables)
        cameraEngine.objectWillChange.sink { [weak self] _ in self?.objectWillChange.send() }.store(in: &cancellables)
        screenBroadcast.objectWillChange.sink { [weak self] _ in self?.objectWillChange.send() }.store(in: &cancellables)
        phoneController.objectWillChange.sink { [weak self] _ in self?.objectWillChange.send() }.store(in: &cancellables)
        cameraEngine.onJpegFrame = { [weak self] jpeg in
            guard let self = self else { return }
            Task { @MainActor in
                if self.callState == "live" { self.activeAdapter?.sendVideoJpeg(jpeg) }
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

    public func startCall() {
        let cfg = activeSettings
        guard cfg.isConfigured else {
            showToast("请先点击右上角「设置」填写 \(activeSpec.name) 的 API Key")
            return
        }
        AVAudioSession.sharedInstance().requestRecordPermission { [weak self] granted in
            Task { @MainActor in
                guard let self = self else { return }
                if !granted {
                    self.showToast("请在系统设置中允许 OmniLive 使用麦克风")
                    return
                }
                self.beginCall(with: cfg)
            }
        }
    }

    private func beginCall(with cfg: ProviderSettings) {
        callState = "connecting"
        orbState = "connecting"
        statusText = "正在连接 \(activeSpec.name)..."
        bannerText = ""
        transcripts.removeAll()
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

    public func hangUp() {
        guard callState != "idle" else { return }
        callState = "closing"
        orbState = "closing"
        statusText = "正在挂断并获取用量回执..."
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
    }

    private func finishCallLocally(_ detail: String) {
        callState = "idle"
        orbState = "idle"
        callDurationSec = 0
        showTextComposer = false
        stopMedia()
        statusText = detail.isEmpty ? "准备就绪 · 点击下方绿色按钮通话" : detail
    }

    public func toggleMic() {
        guard callState == "live" else { return }
        audioEngine.isMuted.toggle()
        activeAdapter?.setMicState(!audioEngine.isMuted)
        showToast(audioEngine.isMuted ? "麦克风已静音" : "麦克风已开启")
    }

    public func toggleCamera() {
        guard callState == "live" else { return }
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
                let jpegStream = (self.negotiatedVideo?.mode == "jpeg")
                self.cameraEngine.start(streamJpeg: jpegStream)
            }
        }
    }

    public func sendCameraSnapshot() {
        guard callState == "live", cameraEngine.isActive else { return }
        guard let url = cameraEngine.captureSnapshotDataUrl() else {
            showToast("摄像头尚未就绪")
            return
        }
        activeAdapter?.sendImageSnapshot(dataUrl: url, prompt: "请看我刚拍的画面，简短告诉我你看到了什么。")
        showToast("已发送当前画面给 AI")
    }

    public func manualInterrupt() {
        guard callState == "live" else { return }
        audioEngine.stopPlayback(runId: nil, turnId: nil, reason: "user_button", emitAck: requirePlaybackAck)
        activeAdapter?.cancelResponse()
        orbState = "listening"
        statusText = "已手动打断，请继续说..."
    }

    public func emergencyStop() {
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
            self.negotiatedVideo = info.negotiatedVideo
            self.requirePlaybackAck = info.requirePlaybackAck
            do {
                try self.audioEngine.start(outputSampleRate: info.outputSampleRate)
                self.screenBroadcast.startListening()
                self.callState = "live"
                self.orbState = "ready"
                self.callDurationSec = 0
                self.callTimer?.invalidate()
                self.callTimer = Timer.scheduledTimer(withTimeInterval: 1.0, repeats: true) { [weak self] _ in
                    Task { @MainActor in self?.callDurationSec += 1 }
                }
            } catch {
                self.showToast("音频初始化失败: \(error.localizedDescription)")
                self.hangUp()
            }
        }
    }

    public nonisolated func onStatusChanged(state: String, detail: String) {
        Task { @MainActor in
            self.orbState = state
            self.statusText = detail
            if state == "closed" && self.callState != "idle" {
                self.finishCallLocally(detail)
            }
        }
    }

    public nonisolated func onTranscript(role: String, text: String, mode: String, final: Bool, key: String) {
        Task { @MainActor in
            if text.isEmpty && !final { return }
            if let idx = self.transcripts.firstIndex(where: { $0.id == key }) {
                if mode == "delta" {
                    self.transcripts[idx].text += text
                } else {
                    self.transcripts[idx].text = text
                }
                self.transcripts[idx].isFinal = final
            } else {
                self.transcripts.append(TranscriptItem(id: key, role: role, text: text, isFinal: final))
                if self.transcripts.count > 60 { self.transcripts.removeFirst() }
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
            let a = String(format: "%.1f", Double(audioMs) / 1000.0)
            let v = String(format: "%.1f", Double(videoMs) / 1000.0)
            self.bannerText = "本次用量回执 · 语音 \(a)s · 视频 \(v)s"
        }
    }

    public nonisolated func onDebugLog(dir: String, event: String, summary: String) {
        let df = DateFormatter()
        df.dateFormat = "HH:mm:ss"
        let line = "[\(df.string(from: Date()))] \(dir.uppercased()) \(event): \(summary.prefix(160))"
        Task { @MainActor in
            self.debugLogs.append(line)
            if self.debugLogs.count > 180 { self.debugLogs.removeFirst() }
        }
    }

    public nonisolated func onError(code: String, message: String) {
        onDebugLog(dir: "err", event: code, summary: message)
        Task { @MainActor in self.showToast("\(code): \(message)") }
    }

    public nonisolated func executePhoneTool(name: String, args: [String: Any]) async -> [String: Any] {
        await MainActor.run {
            self.onDebugLog(dir: "sys", event: "phone.\(name)", summary: "executing")
        }
        let route = await MainActor.run { self.audioEngine.routeLabel }
        return await phoneController.executeTool(name: name, args: args, audioRouteLabel: route)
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
