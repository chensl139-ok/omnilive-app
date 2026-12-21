import Foundation

public struct NegotiatedVideo {
    public let codec: String?
    public let mode: String // "stream" | "jpeg"
    public let fps: Int
    public let bitrateKbps: Int
    public let maxLongSide: Int

    public init(codec: String? = nil, mode: String = "stream", fps: Int = 8, bitrateKbps: Int = 600, maxLongSide: Int = 640) {
        self.codec = codec
        self.mode = mode
        self.fps = fps
        self.bitrateKbps = bitrateKbps
        self.maxLongSide = maxLongSide
    }
}

public struct SessionReadyInfo {
    public let providerId: String
    public let sessionId: String
    public let outputSampleRate: Int
    public let negotiatedVideo: NegotiatedVideo?
    public let requirePlaybackAck: Bool
}

public protocol LiveAdapterDelegate: AnyObject {
    func onSessionReady(_ info: SessionReadyInfo)
    func onStatusChanged(state: String, detail: String)
    func onTranscript(role: String, text: String, mode: String, final: Bool, key: String)
    func onAudioChunk(pcm: Data, sampleRate: Int, runId: String, turnId: String, chunkId: String, requireAck: Bool)
    func onAudioDone(runId: String, turnId: String, requireAck: Bool)
    func onAudioStop(runId: String, turnId: String, reason: String, requireAck: Bool)
    func onUsageReceipt(audioMs: Int64, videoMs: Int64, searchCount: Int)
    func onDebugLog(dir: String, event: String, summary: String)
    func onError(code: String, message: String)
    func executePhoneTool(name: String, args: [String: Any]) async -> [String: Any]
}

public protocol LiveProviderAdapter: AnyObject {
    var providerId: String { get }
    func connect()
    func sendAudioPcm16(_ pcm16k: Data)
    func sendVideoEncoded(source: String, captureSamples: UInt64, keyFrame: Bool, encoded: Data)
    func sendVideoJpeg(_ jpegData: Data)
    func sendText(_ text: String)
    func sendImageSnapshot(dataUrl: String, prompt: String)
    func setMicState(_ enabled: Bool)
    func setVideoState(source: String, enabled: Bool)
    func changeVoice(_ voiceId: String)
    func reportPlaybackChunkCompleted(runId: String, turnId: String, chunkId: String)
    func reportPlaybackCompleted(runId: String, turnId: String)
    func reportPlaybackStopped(runId: String, turnId: String, playedAudioMs: Int, reason: String)
    func cancelResponse()
    func close()
}

public extension LiveProviderAdapter {
    func sendVideoEncoded(source: String, captureSamples: UInt64, keyFrame: Bool, encoded: Data) {}
    func sendVideoJpeg(_ jpegData: Data) {}
    func sendText(_ text: String) {}
    func sendImageSnapshot(dataUrl: String, prompt: String) {}
    func setMicState(_ enabled: Bool) {}
    func setVideoState(source: String, enabled: Bool) {}
    func changeVoice(_ voiceId: String) {}
    func reportPlaybackChunkCompleted(runId: String, turnId: String, chunkId: String) {}
    func reportPlaybackCompleted(runId: String, turnId: String) {}
    func reportPlaybackStopped(runId: String, turnId: String, playedAudioMs: Int, reason: String) {}
    func cancelResponse() {}
}

public enum LiveProviderFactory {
    public static func create(
        settings: ProviderSettings,
        phoneControlEnabled: Bool,
        delegate: LiveAdapterDelegate
    ) -> LiveProviderAdapter {
        switch settings.providerId {
        case "moss_live":
            return MossLiveAdapter(settings: settings, phoneControlEnabled: phoneControlEnabled, delegate: delegate)
        case "gemini_live":
            return GeminiLiveAdapter(settings: settings, phoneControlEnabled: phoneControlEnabled, delegate: delegate)
        case "openai_realtime", "custom_realtime":
            return OpenAiRealtimeAdapter(settings: settings, phoneControlEnabled: phoneControlEnabled, delegate: delegate)
        case "qwen_omni":
            return QwenOmniAdapter(settings: settings, phoneControlEnabled: phoneControlEnabled, delegate: delegate)
        case "doubao_realtime":
            return DoubaoRealtimeAdapter(settings: settings, delegate: delegate)
        default:
            return MossLiveAdapter(settings: settings, phoneControlEnabled: phoneControlEnabled, delegate: delegate)
        }
    }
}
