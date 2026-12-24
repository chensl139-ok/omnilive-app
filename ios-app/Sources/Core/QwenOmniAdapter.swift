import Foundation

/// Direct native iOS Alibaba DashScope Qwen-Omni-Realtime adapter.
public final class QwenOmniAdapter: NSObject, LiveProviderAdapter, URLSessionWebSocketDelegate {
    public let providerId = "qwen_omni"
    private let settings: ProviderSettings
    private let phoneControlEnabled: Bool
    private weak var delegate: LiveAdapterDelegate?

    private var session: URLSession?
    private var task: URLSessionWebSocketTask?
    private var closed = false
    private var socketReadyForMedia = false
    private var audioChunksSent = 0
    private var currentRunId = "qwen-1"

    public init(settings: ProviderSettings, phoneControlEnabled: Bool, delegate: LiveAdapterDelegate) {
        self.settings = settings
        self.phoneControlEnabled = phoneControlEnabled
        self.delegate = delegate
        super.init()
    }

    public func connect() {
        let key = settings.apiKey.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !key.isEmpty else {
            delegate?.onError(code: "missing_key", message: "通义千问 DashScope API Key 未配置。")
            return
        }
        let base = settings.wsUrl.isEmpty ? "wss://dashscope.aliyuncs.com/api-ws/v1/realtime" : settings.wsUrl
        let model = settings.model.isEmpty ? "qwen-omni-turbo-realtime" : settings.model
        let sep = base.contains("?") ? "&" : "?"
        guard let url = URL(string: "\(base)\(sep)model=\(model)") else { return }

        var req = URLRequest(url: url)
        req.setValue("Bearer \(key)", forHTTPHeaderField: "Authorization")

        delegate?.onStatusChanged(state: "connecting", detail: "正在连接通义千问 (\(model))...")
        let sess = URLSession(configuration: .default, delegate: self, delegateQueue: nil)
        self.session = sess
        let ws = sess.webSocketTask(with: req)
        self.task = ws
        ws.resume()
        receiveLoop()
    }

    public func urlSession(_ session: URLSession, webSocketTask: URLSessionWebSocketTask, didOpenWithProtocol protocol: String?) {
        var sessObj: [String: Any] = [
            "modalities": ["text", "audio"],
            "voice": settings.voiceId.isEmpty ? "Chelsie" : settings.voiceId,
            "input_audio_format": "pcm16",
            "output_audio_format": "pcm16",
            "smooth_output": true,
            "turn_detection": ["type": "server_vad", "threshold": 0.5, "silence_duration_ms": 800]
        ]
        let inst = AgentPromptBuilder.buildInstructions(baseInstructions: settings.instructions, phoneControlEnabled: phoneControlEnabled)
        if !inst.isEmpty { sessObj["instructions"] = inst }
        sessObj["tools"] = IosPhoneToolCatalog.openAiToolsJson(includePhoneTools: phoneControlEnabled)
        sendJson(["event_id": "ev-\(UUID().uuidString.prefix(8))", "type": "session.update", "session": sessObj])
        socketReadyForMedia = true

        delegate?.onSessionReady(SessionReadyInfo(
            providerId: providerId,
            sessionId: "qwen-\(UUID().uuidString.prefix(8))",
            outputSampleRate: 24000,
            negotiatedVideo: NegotiatedVideo(codec: nil, mode: "jpeg", fps: 1),
            requirePlaybackAck: false
        ))
        delegate?.onStatusChanged(state: "ready", detail: "通义千问 Qwen-Omni 已就绪")
    }

    public func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        guard let error = error, !closed else { return }
        delegate?.onError(code: "qwen_error", message: error.localizedDescription)
        delegate?.onStatusChanged(state: "closed", detail: "通义千问连接失败: \(error.localizedDescription)")
    }

    private func receiveLoop() {
        task?.receive { [weak self] result in
            guard let self = self, !self.closed else { return }
            if case .success(.string(let s)) = result {
                self.handleEvent(s)
                self.receiveLoop()
            }
        }
    }

    private func handleEvent(_ raw: String) {
        guard let d = raw.data(using: .utf8),
              let ev = (try? JSONSerialization.jsonObject(with: d)) as? [String: Any] else { return }
        let type = (ev["type"] as? String) ?? ""
        switch type {
        case "input_audio_buffer.speech_started":
            delegate?.onAudioStop(runId: currentRunId, turnId: currentRunId, reason: "speech_started", requireAck: false)
            delegate?.onStatusChanged(state: "listening", detail: "正在聆听...")
        case "input_audio_buffer.speech_stopped":
            delegate?.onStatusChanged(state: "thinking", detail: "思考中...")
        case "conversation.item.input_audio_transcription.completed":
            delegate?.onTranscript(role: "user", text: (ev["transcript"] as? String) ?? "", mode: "replace", final: true, key: "u:\((ev["item_id"] as? String) ?? "u")")
        case "response.created":
            currentRunId = ((ev["response"] as? [String: Any])?["id"] as? String) ?? currentRunId
        case "response.audio.delta":
            if let b64 = ev["delta"] as? String, let pcm = Data(base64Encoded: b64) {
                delegate?.onStatusChanged(state: "speaking", detail: "Qwen-Omni 回复中...")
                delegate?.onAudioChunk(pcm: pcm, sampleRate: 24000, runId: (ev["response_id"] as? String) ?? currentRunId, turnId: (ev["item_id"] as? String) ?? currentRunId, chunkId: String(UUID().uuidString.prefix(8)), requireAck: false)
            }
        case "response.audio.done":
            delegate?.onAudioDone(runId: (ev["response_id"] as? String) ?? currentRunId, turnId: (ev["item_id"] as? String) ?? currentRunId, requireAck: false)
        case "response.audio_transcript.delta", "response.text.delta":
            if let delta = ev["delta"] as? String, !delta.isEmpty {
                delegate?.onTranscript(role: "assistant", text: delta, mode: "delta", final: false, key: "a:\((ev["item_id"] as? String) ?? currentRunId)")
            }
        case "response.audio_transcript.done", "response.text.done":
            let t = (ev["transcript"] as? String) ?? (ev["text"] as? String) ?? ""
            if !t.isEmpty { delegate?.onTranscript(role: "assistant", text: t, mode: "replace", final: true, key: "a:\((ev["item_id"] as? String) ?? currentRunId)") }
        case "response.function_call_arguments.done":
            let cid = (ev["call_id"] as? String) ?? ""
            let name = (ev["name"] as? String) ?? ""
            let rawArgs = (ev["arguments"] as? String) ?? "{}"
            if !cid.isEmpty && !name.isEmpty {
                Task {
                    let args = (rawArgs.data(using: .utf8).flatMap { try? JSONSerialization.jsonObject(with: $0) } as? [String: Any]) ?? [:]
                    var res = await (self.delegate?.executePhoneTool(name: name, args: args) ?? ["ok": false])
                    if let shot = res.removeValue(forKey: "screenshot_data_url") as? String, !shot.isEmpty {
                        if self.audioChunksSent == 0 { self.sendAudioPcm16(Data(count: 640)) }
                        let b64 = shot.contains(",") ? String(shot.split(separator: ",", maxSplits: 1)[1]) : shot
                        self.sendJson(["event_id": "timg-\(UUID().uuidString.prefix(8))", "type": "input_image_buffer.append", "image": b64])
                    }
                    res.removeValue(forKey: "screenshot_caption")
                    let outStr = (try? JSONSerialization.data(withJSONObject: res)).flatMap { String(data: $0, encoding: .utf8) } ?? "{}"
                    self.sendJson(["type": "conversation.item.create", "item": ["type": "function_call_output", "call_id": cid, "output": outStr]])
                    self.sendJson(["type": "response.create"])
                }
            }
        case "response.done":
            delegate?.onStatusChanged(state: "ready", detail: "对话就绪")
        case "error":
            let e = ev["error"] as? [String: Any]
            delegate?.onError(code: (e?["code"] as? String) ?? "qwen_error", message: (e?["message"] as? String) ?? raw)
        default: break
        }
    }

    private func sendJson(_ obj: [String: Any]) {
        guard !closed, let data = try? JSONSerialization.data(withJSONObject: obj),
              let s = String(data: data, encoding: .utf8) else { return }
        task?.send(.string(s)) { _ in }
    }

    public func sendAudioPcm16(_ pcm16k: Data) {
        guard !closed, socketReadyForMedia, !pcm16k.isEmpty else { return }
        audioChunksSent += 1
        sendJson(["event_id": "aud-\(UUID().uuidString.prefix(8))", "type": "input_audio_buffer.append", "audio": pcm16k.base64EncodedString()])
    }

    public func sendVideoJpeg(_ jpegData: Data) {
        guard !closed, socketReadyForMedia, !jpegData.isEmpty, audioChunksSent > 0 else { return }
        sendJson(["event_id": "img-\(UUID().uuidString.prefix(8))", "type": "input_image_buffer.append", "image": jpegData.base64EncodedString()])
    }

    public func sendImageSnapshot(dataUrl: String, prompt: String) {
        if audioChunksSent == 0 { sendAudioPcm16(Data(count: 640)) }
        let b64 = dataUrl.contains(",") ? String(dataUrl.split(separator: ",", maxSplits: 1)[1]) : dataUrl
        sendJson(["event_id": "snap-\(UUID().uuidString.prefix(8))", "type": "input_image_buffer.append", "image": b64])
        if !prompt.isEmpty { sendText(prompt) }
    }

    public func sendText(_ text: String) {
        let clean = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !clean.isEmpty else { return }
        sendJson(["type": "conversation.item.create", "item": ["type": "message", "role": "user", "content": [["type": "input_text", "text": clean]]]])
        sendJson(["type": "response.create"])
        delegate?.onTranscript(role: "user", text: clean, mode: "replace", final: true, key: "u:\(UUID().uuidString.prefix(6))")
    }

    public func cancelResponse() { sendJson(["type": "response.cancel"]) }

    public func close() {
        closed = true
        socketReadyForMedia = false
        task?.cancel(with: .normalClosure, reason: nil)
        session?.invalidateAndCancel()
    }
}
