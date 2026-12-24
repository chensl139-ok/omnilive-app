import Foundation

/// Direct native iOS OpenAI Realtime (GA & Beta) + Custom Realtime compatible adapter.
public final class OpenAiRealtimeAdapter: NSObject, LiveProviderAdapter, URLSessionWebSocketDelegate {
    public let providerId: String
    private let settings: ProviderSettings
    private let phoneControlEnabled: Bool
    private weak var delegate: LiveAdapterDelegate?

    private var session: URLSession?
    private var task: URLSessionWebSocketTask?
    private var closed = false
    private var socketReadyForMedia = false
    private let apiMode: String
    private let providerRate: Int
    private var currentRunId = "oai-1"

    public init(settings: ProviderSettings, phoneControlEnabled: Bool, delegate: LiveAdapterDelegate) {
        self.providerId = settings.providerId
        self.settings = settings
        self.phoneControlEnabled = phoneControlEnabled
        self.delegate = delegate
        self.apiMode = settings.apiMode.lowercased().isEmpty ? "ga" : settings.apiMode.lowercased()
        self.providerRate = settings.sampleRate > 0 ? settings.sampleRate : 24000
        super.init()
    }

    public func connect() {
        let key = settings.apiKey.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !key.isEmpty else {
            delegate?.onError(code: "missing_key", message: "API Key 未配置，请在设置中填写。")
            return
        }
        let base = settings.wsUrl.isEmpty ? "wss://api.openai.com/v1/realtime" : settings.wsUrl
        var qs: [String] = []
        if !settings.model.isEmpty && settings.model != "custom" {
            let m = settings.model.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) ?? settings.model
            qs.append("model=\(m)")
        }
        if settings.authMode == "query_key" {
            let k = key.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) ?? key
            qs.append("api_key=\(k)")
        }
        let sep = base.contains("?") ? "&" : "?"
        let full = qs.isEmpty ? base : "\(base)\(sep)\(qs.joined(separator: "&"))"
        guard let url = URL(string: full) else {
            delegate?.onError(code: "bad_url", message: "WebSocket URL 格式不正确")
            return
        }

        var req = URLRequest(url: url)
        switch settings.authMode {
        case "api_key_header": req.setValue(key, forHTTPHeaderField: "api-key")
        case "query_key": break
        default: req.setValue("Bearer \(key)", forHTTPHeaderField: "Authorization")
        }
        if apiMode == "beta" { req.setValue("realtime=v1", forHTTPHeaderField: "OpenAI-Beta") }

        delegate?.onStatusChanged(state: "connecting", detail: "正在连接 \(providerId)...")
        let sess = URLSession(configuration: .default, delegate: self, delegateQueue: nil)
        self.session = sess
        let ws = sess.webSocketTask(with: req)
        self.task = ws
        ws.resume()
        receiveLoop()
    }

    public func urlSession(_ session: URLSession, webSocketTask: URLSessionWebSocketTask, didOpenWithProtocol protocol: String?) {
        let voice = settings.voiceId.isEmpty ? (apiMode == "ga" ? "marin" : "alloy") : settings.voiceId
        var sessObj: [String: Any]
        if apiMode == "ga" {
            sessObj = [
                "type": "realtime",
                "output_modalities": ["audio"],
                "audio": [
                    "input": [
                        "format": ["type": "audio/pcm", "rate": providerRate],
                        "turn_detection": ["type": "server_vad", "create_response": true, "interrupt_response": true]
                    ],
                    "output": [
                        "format": ["type": "audio/pcm", "rate": providerRate],
                        "voice": voice
                    ]
                ]
            ]
        } else {
            sessObj = [
                "modalities": ["text", "audio"],
                "voice": voice,
                "input_audio_format": "pcm16",
                "output_audio_format": "pcm16",
                "input_audio_transcription": ["model": "whisper-1"],
                "turn_detection": ["type": "server_vad"]
            ]
        }
        let inst = AgentPromptBuilder.buildInstructions(baseInstructions: settings.instructions, phoneControlEnabled: phoneControlEnabled)
        if !inst.isEmpty { sessObj["instructions"] = inst }
        sessObj["tools"] = IosPhoneToolCatalog.openAiToolsJson(includePhoneTools: phoneControlEnabled)
        sendJson(["type": "session.update", "session": sessObj])
        socketReadyForMedia = true

        delegate?.onSessionReady(SessionReadyInfo(
            providerId: providerId,
            sessionId: "rt-\(UUID().uuidString.prefix(8))",
            outputSampleRate: providerRate,
            negotiatedVideo: nil,
            requirePlaybackAck: false
        ))
        delegate?.onStatusChanged(state: "ready", detail: "Realtime 会话已就绪")
    }

    public func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        guard let error = error, !closed else { return }
        delegate?.onError(code: "realtime_error", message: error.localizedDescription)
        delegate?.onStatusChanged(state: "closed", detail: "连接失败: \(error.localizedDescription)")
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
        case "response.audio.delta", "response.output_audio.delta":
            if let b64 = ev["delta"] as? String, let pcm = Data(base64Encoded: b64) {
                delegate?.onStatusChanged(state: "speaking", detail: "AI 回复中...")
                delegate?.onAudioChunk(pcm: pcm, sampleRate: providerRate, runId: (ev["response_id"] as? String) ?? currentRunId, turnId: (ev["item_id"] as? String) ?? currentRunId, chunkId: String(UUID().uuidString.prefix(8)), requireAck: false)
            }
        case "response.audio.done", "response.output_audio.done":
            delegate?.onAudioDone(runId: (ev["response_id"] as? String) ?? currentRunId, turnId: (ev["item_id"] as? String) ?? currentRunId, requireAck: false)
        case "response.audio_transcript.delta", "response.output_audio_transcript.delta", "response.text.delta":
            if let delta = ev["delta"] as? String, !delta.isEmpty {
                delegate?.onTranscript(role: "assistant", text: delta, mode: "delta", final: false, key: "a:\((ev["item_id"] as? String) ?? currentRunId)")
            }
        case "response.audio_transcript.done", "response.output_audio_transcript.done", "response.text.done":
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
                        let caption = (res.removeValue(forKey: "screenshot_caption") as? String) ?? "这是工具返回的手机画面，请继续下一步。"
                        self.sendJson(["type": "conversation.item.create", "item": ["type": "message", "role": "user", "content": [
                            ["type": "input_text", "text": caption],
                            ["type": "input_image", "image_url": shot]
                        ]]])
                    } else {
                        res.removeValue(forKey: "screenshot_caption")
                    }
                    let outStr = (try? JSONSerialization.data(withJSONObject: res)).flatMap { String(data: $0, encoding: .utf8) } ?? "{}"
                    self.sendJson(["type": "conversation.item.create", "item": ["type": "function_call_output", "call_id": cid, "output": outStr]])
                    self.sendJson(["type": "response.create"])
                }
            }
        case "response.done":
            delegate?.onStatusChanged(state: "ready", detail: "对话就绪")
        case "error":
            let e = ev["error"] as? [String: Any]
            delegate?.onError(code: (e?["code"] as? String) ?? "realtime_error", message: (e?["message"] as? String) ?? raw)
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
        let up = PcmResampler.resampleMonoPcm16(pcm16k, from: 16000, to: providerRate)
        sendJson(["type": "input_audio_buffer.append", "audio": up.base64EncodedString()])
    }

    public func sendText(_ text: String) {
        let clean = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !closed, socketReadyForMedia, !clean.isEmpty else { return }
        sendJson(["type": "conversation.item.create", "item": ["type": "message", "role": "user", "content": [["type": "input_text", "text": clean]]]])
        sendJson(["type": "response.create"])
        delegate?.onTranscript(role: "user", text: clean, mode: "replace", final: true, key: "u:\(UUID().uuidString.prefix(6))")
    }

    public func sendImageSnapshot(dataUrl: String, prompt: String) {
        let p = prompt.isEmpty ? "请结合这张画面回答。" : prompt
        sendJson(["type": "conversation.item.create", "item": ["type": "message", "role": "user", "content": [
            ["type": "input_text", "text": p],
            ["type": "input_image", "image_url": dataUrl]
        ]]])
        sendJson(["type": "response.create"])
        delegate?.onTranscript(role: "user", text: "[画面] \(p)", mode: "replace", final: true, key: "u:\(UUID().uuidString.prefix(6))")
    }

    public func cancelResponse() { sendJson(["type": "response.cancel"]) }

    public func close() {
        closed = true
        socketReadyForMedia = false
        task?.cancel(with: .normalClosure, reason: nil)
        session?.invalidateAndCancel()
    }
}
