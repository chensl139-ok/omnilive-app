import Foundation

/// Direct native iOS ByteDance Volcengine Doubao Realtime Dialogue (v3 binary framing) adapter.
public final class DoubaoRealtimeAdapter: NSObject, LiveProviderAdapter, URLSessionWebSocketDelegate {
    public let providerId = "doubao_realtime"
    private let settings: ProviderSettings
    private weak var delegate: LiveAdapterDelegate?

    private var session: URLSession?
    private var task: URLSessionWebSocketTask?
    private var closed = false
    private var socketReadyForMedia = false
    private let sessionId = UUID().uuidString
    private var turnSeq = 0
    private var currentRunId = "doubao-1"

    public init(settings: ProviderSettings, delegate: LiveAdapterDelegate) {
        self.settings = settings
        self.delegate = delegate
        super.init()
    }

    public func connect() {
        let key = settings.apiKey.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !key.isEmpty else {
            delegate?.onError(code: "missing_key", message: "豆包 Realtime API Key 未配置。")
            return
        }
        let urlStr = settings.wsUrl.isEmpty ? "wss://openspeech.bytedance.com/api/v3/realtime/dialogue" : settings.wsUrl
        guard let url = URL(string: urlStr) else { return }

        var req = URLRequest(url: url)
        req.setValue(settings.resourceId.isEmpty ? "volc.speech.dialog" : settings.resourceId, forHTTPHeaderField: "X-Api-Resource-Id")
        req.setValue(settings.appKey.isEmpty ? "PlgvMymc7f3tQnJ6" : settings.appKey, forHTTPHeaderField: "X-Api-App-Key")
        req.setValue(UUID().uuidString, forHTTPHeaderField: "X-Api-Connect-Id")
        if !settings.appId.isEmpty {
            req.setValue(settings.appId, forHTTPHeaderField: "X-Api-App-ID")
            req.setValue(key, forHTTPHeaderField: "X-Api-Access-Key")
        } else {
            req.setValue(key, forHTTPHeaderField: "X-Api-Key")
        }

        delegate?.onStatusChanged(state: "connecting", detail: "正在连接豆包 Realtime...")
        let sess = URLSession(configuration: .default, delegate: self, delegateQueue: nil)
        self.session = sess
        let ws = sess.webSocketTask(with: req)
        self.task = ws
        ws.resume()
        receiveLoop()
    }

    public func urlSession(_ session: URLSession, webSocketTask: URLSessionWebSocketTask, didOpenWithProtocol protocol: String?) {
        let frame = DoubaoFrameCodec.encodeFrame(messageType: 1, eventId: 1, payload: Data("{}".utf8))
        webSocketTask.send(.data(frame)) { _ in }
    }

    public func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        guard let error = error, !closed else { return }
        delegate?.onError(code: "doubao_error", message: error.localizedDescription)
        delegate?.onStatusChanged(state: "closed", detail: "豆包连接失败: \(error.localizedDescription)")
    }

    private func receiveLoop() {
        task?.receive { [weak self] result in
            guard let self = self, !self.closed else { return }
            if case .success(.data(let data)) = result {
                self.handleBinary(data)
                self.receiveLoop()
            }
        }
    }

    private func handleBinary(_ data: Data) {
        guard let frame = DoubaoFrameCodec.decodeFrame(data) else { return }
        if let errCode = frame.errorCode {
            delegate?.onError(code: "doubao_\(errCode)", message: String(data: frame.payload, encoding: .utf8) ?? "error")
            return
        }
        switch frame.eventId {
        case 50: // ConnectionStarted -> StartSession(100)
            let sysRole = AgentPromptBuilder.buildInstructions(
                baseInstructions: settings.instructions.isEmpty ? "你是自然热情的中文助手。" : settings.instructions,
                phoneControlEnabled: false
            )
            let obj: [String: Any] = [
                "asr": ["extra": ["end_smooth_window_ms": 1500]],
                "tts": [
                    "speaker": settings.voiceId.isEmpty ? "zh_female_vv_jupiter_bigtts" : settings.voiceId,
                    "audio_config": ["channel": 1, "format": "pcm_s16le", "sample_rate": 24000]
                ],
                "dialog": ["bot_name": "豆包", "system_role": sysRole]
            ]
            if let body = try? JSONSerialization.data(withJSONObject: obj) {
                let startFrame = DoubaoFrameCodec.encodeFrame(messageType: 1, eventId: 100, payload: body, sessionId: sessionId)
                task?.send(.data(startFrame)) { _ in }
            }
        case 150: // SessionStarted
            socketReadyForMedia = true
            delegate?.onSessionReady(SessionReadyInfo(providerId: providerId, sessionId: sessionId, outputSampleRate: 24000, negotiatedVideo: nil, requirePlaybackAck: false))
            delegate?.onStatusChanged(state: "ready", detail: "豆包 Realtime 已就绪")
        case 352:
            if !frame.payload.isEmpty {
                delegate?.onStatusChanged(state: "speaking", detail: "豆包回复中...")
                delegate?.onAudioChunk(pcm: frame.payload, sampleRate: 24000, runId: currentRunId, turnId: currentRunId, chunkId: String(UUID().uuidString.prefix(8)), requireAck: false)
            }
        case 450:
            delegate?.onAudioStop(runId: currentRunId, turnId: currentRunId, reason: "barge_in", requireAck: false)
            delegate?.onStatusChanged(state: "listening", detail: "正在聆听...")
        case 451:
            if let j = (try? JSONSerialization.jsonObject(with: frame.payload)) as? [String: Any],
               let first = (j["results"] as? [[String: Any]])?.first,
               let text = first["text"] as? String {
                let isInterim = (first["is_interim"] as? Bool) ?? false
                delegate?.onTranscript(role: "user", text: text, mode: "replace", final: !isInterim, key: "u:\(turnSeq)")
            }
        case 550:
            if let j = (try? JSONSerialization.jsonObject(with: frame.payload)) as? [String: Any],
               let content = j["content"] as? String, !content.isEmpty {
                delegate?.onTranscript(role: "assistant", text: content, mode: "delta", final: false, key: "a:\(currentRunId)")
            }
        case 359, 559:
            delegate?.onAudioDone(runId: currentRunId, turnId: currentRunId, requireAck: false)
            turnSeq += 1
            currentRunId = "doubao-\(turnSeq)"
            delegate?.onStatusChanged(state: "ready", detail: "对话就绪")
        default:
            if frame.messageType == 11 && !frame.payload.isEmpty {
                delegate?.onAudioChunk(pcm: frame.payload, sampleRate: 24000, runId: currentRunId, turnId: currentRunId, chunkId: String(UUID().uuidString.prefix(8)), requireAck: false)
            }
        }
    }

    public func sendAudioPcm16(_ pcm16k: Data) {
        guard !closed, socketReadyForMedia, !pcm16k.isEmpty else { return }
        let frame = DoubaoFrameCodec.encodeFrame(messageType: 2, eventId: 200, payload: pcm16k, sessionId: sessionId, serialization: 0)
        task?.send(.data(frame)) { _ in }
    }

    public func sendText(_ text: String) {
        let clean = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !closed, socketReadyForMedia, !clean.isEmpty, let body = try? JSONSerialization.data(withJSONObject: ["content": clean]) else { return }
        let frame = DoubaoFrameCodec.encodeFrame(messageType: 1, eventId: 501, payload: body, sessionId: sessionId)
        task?.send(.data(frame)) { _ in }
        delegate?.onTranscript(role: "user", text: clean, mode: "replace", final: true, key: "u:\(UUID().uuidString.prefix(6))")
    }

    public func close() {
        guard !closed else { return }
        closed = true
        socketReadyForMedia = false
        let f1 = DoubaoFrameCodec.encodeFrame(messageType: 1, eventId: 102, payload: Data("{}".utf8), sessionId: sessionId)
        let f2 = DoubaoFrameCodec.encodeFrame(messageType: 1, eventId: 2, payload: Data("{}".utf8))
        task?.send(.data(f1)) { _ in }
        task?.send(.data(f2)) { _ in }
        task?.cancel(with: .normalClosure, reason: nil)
        session?.invalidateAndCancel()
    }
}
