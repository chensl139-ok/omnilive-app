import Foundation

/// Direct native iOS MOSS-Live 1.1 / 1.0 / Simultaneous Interpretation URLSessionWebSocketTask adapter.
public final class MossLiveAdapter: NSObject, LiveProviderAdapter, URLSessionWebSocketDelegate {
    public let providerId = "moss_live"
    private let settings: ProviderSettings
    private let phoneControlEnabled: Bool
    private weak var delegate: LiveAdapterDelegate?

    private var session: URLSession?
    private var task: URLSessionWebSocketTask?
    private var closed = false
    private var taggedV1 = false
    private var mediaInitialized = false
    private var sessionId = ""
    private var outputSampleRate = 48000
    private var negotiatedVideo: NegotiatedVideo?
    private var pendingAudioCtx: [String: Any]?
    private var activeRunId = "run"
    private var activeTurnId = "turn"
    private var seenCallIds = Set<String>()
    private var sessionEstablished = false
    private var socketReadyForMedia = false
    private var attempt = 0
    private var reconnectAttempt = 0
    private var lastMicEnabled = true
    private var lastVideoSource: String?
    private var lastVideoEnabled = false
    private let isInterpret: Bool

    public init(settings: ProviderSettings, phoneControlEnabled: Bool, delegate: LiveAdapterDelegate) {
        self.settings = settings
        self.phoneControlEnabled = phoneControlEnabled
        self.delegate = delegate
        self.isInterpret = settings.model.hasSuffix(":interpret")
        super.init()
    }

    private func buildWsUrl() -> URL? {
        let rawModel = settings.model.isEmpty ? "moss-live-1.1" : settings.model
        let base = (settings.wsUrl.isEmpty ? "wss://api.mosi.cn/v1/realtime" : settings.wsUrl)
            .trimmingCharacters(in: CharacterSet(charactersIn: "/"))
        if isInterpret {
            let model = rawModel.components(separatedBy: ":").first ?? "moss-live-1.1"
            let root = base.replacingOccurrences(of: "/v1/realtime", with: "")
            var qs = "model=\(enc(model))&source=zh&target=en&bidirectional=1"
            if !settings.voiceId.isEmpty { qs += "&voice=\(enc(settings.voiceId))" }
            return URL(string: "\(root)/v1/realtime/interpret?\(qs)")
        }
        let sep = base.contains("?") ? "&" : "?"
        return URL(string: "\(base)\(sep)model=\(enc(rawModel))")
    }

    private func enc(_ s: String) -> String {
        s.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) ?? s
    }

    public func connect() {
        let key = settings.apiKey.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !key.isEmpty else {
            delegate?.onError(code: "missing_key", message: "MOSS-Live API Key 未配置，请在右上角「设置」中填写。")
            return
        }
        attempt = 0
        openSocket()
    }

    private func openSocket() {
        guard !closed, let url = buildWsUrl() else { return }
        socketReadyForMedia = false
        mediaInitialized = false
        taggedV1 = false
        delegate?.onStatusChanged(state: "connecting", detail: "正在连接 MOSS-Live (\(settings.model))...")
        delegate?.onDebugLog(dir: "sys", event: "ws.connect", summary: url.absoluteString)

        var req = URLRequest(url: url)
        req.timeoutInterval = 15
        req.setValue("Bearer \(settings.apiKey.trimmingCharacters(in: .whitespacesAndNewlines))", forHTTPHeaderField: "Authorization")

        let cfg = URLSessionConfiguration.default
        let sess = URLSession(configuration: cfg, delegate: self, delegateQueue: nil)
        self.session = sess
        let wsTask = sess.webSocketTask(with: req)
        self.task = wsTask
        wsTask.resume()
        receiveLoop()
    }

    public func urlSession(_ session: URLSession, webSocketTask: URLSessionWebSocketTask, didOpenWithProtocol protocol: String?) {
        sendJson(["action": "attach_session", "session_id": NSNull()])
    }

    public func urlSession(_ session: URLSession, webSocketTask: URLSessionWebSocketTask, didCloseWith closeCode: URLSessionWebSocketTask.CloseCode, reason: Data?) {
        guard webSocketTask === self.task else { return }
        socketReadyForMedia = false
        if !closed {
            if sessionEstablished && closeCode != .normalClosure && scheduleReconnect(reason: "连接异常中断 (code \(closeCode.rawValue))") {
                return
            }
            delegate?.onStatusChanged(state: "closed", detail: "连接已断开 (code \(closeCode.rawValue))")
        }
    }

    public func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        guard let error = error, !closed else { return }
        if task === self.task { socketReadyForMedia = false }
        let httpResp = task.response as? HTTPURLResponse
        let statusCode = httpResp?.statusCode ?? 0
        let trace = httpResp?.value(forHTTPHeaderField: "x-trace-id") ?? ""

        let retryableHttp = [429, 500, 502, 503, 504].contains(statusCode)
        if sessionEstablished && (statusCode == 0 || retryableHttp) {
            if scheduleReconnect(reason: error.localizedDescription) { return }
        }
        if !sessionEstablished && retryableHttp && attempt < 2 {
            attempt += 1
            let delaySec: Double = (attempt == 1) ? 0.8 : 1.8
            delegate?.onDebugLog(dir: "sys", event: "ws.retry", summary: "HTTP \(statusCode)，\(delaySec)s 后自动重试")
            delegate?.onStatusChanged(state: "connecting", detail: "MOSS 服务端瞬时波动 (HTTP \(statusCode))，正在自动重试 (\(attempt + 1)/3)...")
            DispatchQueue.global().asyncAfter(deadline: .now() + delaySec) { [weak self] in
                self?.openSocket()
            }
            return
        }

        let tracePart = trace.isEmpty ? "" : " [trace:\(trace)]"
        let msg: String
        switch statusCode {
        case 401, 403: msg = "MOSS API Key 鉴权失败 (HTTP \(statusCode))\(tracePart)"
        case 402: msg = "MOSS 账号余额/额度不足 (HTTP 402)\(tracePart)"
        case 429: msg = "MOSS 限流或并发已满 (HTTP 429)\(tracePart)"
        case 500...599: msg = "MOSS 服务端临时异常 (HTTP \(statusCode))\(tracePart)"
        default: msg = "连接异常: \(error.localizedDescription)"
        }
        delegate?.onError(code: "connect_failed", message: msg)
        delegate?.onStatusChanged(state: "closed", detail: msg)
    }

    private func scheduleReconnect(reason: String) -> Bool {
        guard !closed, reconnectAttempt < ReconnectPolicy.maxAttempts else { return false }
        reconnectAttempt += 1
        let delaySec = ReconnectPolicy.backoffSeconds(attempt: reconnectAttempt)
        delegate?.onDebugLog(dir: "sys", event: "ws.reconnect", summary: "attempt=\(reconnectAttempt)/\(ReconnectPolicy.maxAttempts) wait=\(delaySec)s (\(reason))")
        delegate?.onStatusChanged(state: "reconnecting", detail: "网络波动，正在自动重连 (\(reconnectAttempt)/\(ReconnectPolicy.maxAttempts))...")
        DispatchQueue.global().asyncAfter(deadline: .now() + delaySec) { [weak self] in
            self?.openSocket()
        }
        return true
    }

    private func receiveLoop() {
        task?.receive { [weak self] result in
            guard let self = self, !self.closed else { return }
            switch result {
            case .success(let message):
                switch message {
                case .string(let text): self.handleText(text)
                case .data(let data): self.handleBinary(data)
                @unknown default: break
                }
                self.receiveLoop()
            case .failure:
                break
            }
        }
    }

    private func sendJson(_ obj: [String: Any], logSummary: String? = nil) {
        guard !closed, let ws = task,
              let data = try? JSONSerialization.data(withJSONObject: obj),
              let str = String(data: data, encoding: .utf8) else { return }
        ws.send(.string(str)) { _ in }
        let action = (obj["action"] as? String) ?? "json"
        if action != "playback.chunk.completed" {
            delegate?.onDebugLog(dir: "out", event: action, summary: String((logSummary ?? str).prefix(220)))
        }
    }

    private func handleBinary(_ data: Data) {
        let ctx = pendingAudioCtx
        pendingAudioCtx = nil
        let runId = (ctx?["run_id"] as? String) ?? activeRunId
        let turnId = (ctx?["turn_id"] as? String) ?? activeTurnId
        let chunkId = (ctx?["chunk_id"] as? String) ?? String(UUID().uuidString.prefix(8))
        delegate?.onAudioChunk(pcm: data, sampleRate: outputSampleRate, runId: runId, turnId: turnId, chunkId: chunkId, requireAck: true)
    }

    private func handleText(_ raw: String) {
        guard let data = raw.data(using: .utf8),
              let msg = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] else { return }
        let action = (msg["action"] as? String) ?? (msg["type"] as? String) ?? "unknown"
        let payload = (msg["data"] as? [String: Any]) ?? [:]

        if action != "response.audio.context" {
            delegate?.onDebugLog(dir: "in", event: action, summary: String(raw.prefix(240)))
        }

        switch action {
        case "session_attached":
            sessionId = (payload["session_id"] as? String) ?? ""
            if isInterpret {
                sendMediaInit()
            } else if !settings.voiceId.isEmpty {
                sendJson(["action": "change_voice", "voice_name": settings.voiceId])
            } else {
                sendSessionUpdate()
            }

        case "voice_changed":
            if !mediaInitialized { sendSessionUpdate() }

        case "session.updated":
            if let err = payload["error"] as? String, !err.isEmpty {
                delegate?.onError(code: "session_update_failed", message: err)
            }
            if !mediaInitialized { sendMediaInit() }

        case "media.configured":
            if let outAud = payload["output_audio"] as? [String: Any], let sr = outAud["sample_rate"] as? Int, sr > 0 {
                outputSampleRate = sr
            }
            if let video = payload["video"] as? [String: Any],
               let stream = video["stream"] as? [String: Any],
               let codec = stream["codec"] as? String, !codec.isEmpty {
                negotiatedVideo = NegotiatedVideo(
                    codec: codec,
                    mode: "stream",
                    fps: (stream["fps"] as? Int) ?? 8,
                    bitrateKbps: (stream["bitrate_kbps"] as? Int) ?? 600,
                    maxLongSide: (stream["max_long_side"] as? Int) ?? 640
                )
            }
            let wasReconnect = sessionEstablished
            sessionEstablished = true
            socketReadyForMedia = true
            reconnectAttempt = 0
            sendJson(["action": "mic_state", "enabled": lastMicEnabled])
            if wasReconnect, lastVideoEnabled, let src = lastVideoSource {
                setVideoState(source: src, enabled: true)
            }
            delegate?.onSessionReady(SessionReadyInfo(
                providerId: providerId,
                sessionId: sessionId,
                outputSampleRate: outputSampleRate,
                negotiatedVideo: negotiatedVideo,
                requirePlaybackAck: true
            ))
            delegate?.onStatusChanged(
                state: "ready",
                detail: wasReconnect ? "已自动重连恢复通话 · 继续对话" : "MOSS-Live 已连通 · 直接说话、共享屏幕或调用快捷指令"
            )

        case "input.speech.started":
            delegate?.onStatusChanged(state: "listening", detail: "正在聆听...")
        case "input.speech.stopped":
            delegate?.onStatusChanged(state: "thinking", detail: "思考中...")

        case "input.transcript.updated":
            let turn = (payload["turn"] as? String) ?? "latest"
            delegate?.onTranscript(role: "user", text: (payload["text"] as? String) ?? "", mode: "replace", final: false, key: "u:\(turn)")
        case "input.transcript.done", "input.transcript.revised":
            let turn = (payload["turn"] as? String) ?? "latest"
            delegate?.onTranscript(role: "user", text: (payload["text"] as? String) ?? "", mode: "replace", final: true, key: "u:\(turn)")

        case "response.created":
            activeRunId = (payload["run_id"] as? String) ?? activeRunId
            activeTurnId = (payload["turn_id"] as? String) ?? activeRunId
            delegate?.onStatusChanged(state: "thinking", detail: "正在回复...")

        case "response.audio.started":
            activeRunId = (payload["run_id"] as? String) ?? activeRunId
            activeTurnId = (payload["turn_id"] as? String) ?? activeRunId
            delegate?.onStatusChanged(state: "speaking", detail: "AI 回复中（随时插话打断）")

        case "response.audio.context":
            pendingAudioCtx = payload

        case "response.audio.done":
            let r = (payload["run_id"] as? String) ?? activeRunId
            let t = (payload["turn_id"] as? String) ?? r
            delegate?.onAudioDone(runId: r, turnId: t, requireAck: true)

        case "response.audio.stop":
            let r = (payload["run_id"] as? String) ?? activeRunId
            let t = (payload["turn_id"] as? String) ?? r
            let reason = (payload["reason"] as? String) ?? "interrupted"
            delegate?.onAudioStop(runId: r, turnId: t, reason: reason, requireAck: true)
            delegate?.onStatusChanged(state: "listening", detail: "已打断，继续聆听...")

        case "output.transcript.updated":
            let key = "a:\((payload["run_id"] as? String) ?? (payload["turn_id"] as? String) ?? "latest")"
            delegate?.onTranscript(role: "assistant", text: (payload["text"] as? String) ?? "", mode: "replace", final: false, key: key)
        case "output.transcript.done":
            let key = "a:\((payload["run_id"] as? String) ?? (payload["turn_id"] as? String) ?? "latest")"
            delegate?.onTranscript(role: "assistant", text: (payload["text"] as? String) ?? "", mode: "replace", final: true, key: key)

        case "response.interrupted":
            if let txt = payload["text"] as? String, !txt.isEmpty {
                let key = "a:\((payload["run_id"] as? String) ?? (payload["turn_id"] as? String) ?? "latest")"
                delegate?.onTranscript(role: "assistant", text: txt, mode: "replace", final: true, key: key)
            }
            delegate?.onStatusChanged(state: "ready", detail: "对话就绪")

        case "response.ended":
            delegate?.onStatusChanged(state: "ready", detail: "对话就绪")

        case "response.function_call_arguments.done":
            let callId = (payload["call_id"] as? String) ?? ""
            let name = (payload["name"] as? String) ?? ""
            let rawArgs = (payload["arguments"] as? String) ?? "{}"
            if !callId.isEmpty && !name.isEmpty && !seenCallIds.contains(callId) {
                seenCallIds.insert(callId)
                Task { await self.runToolCall(callId: callId, name: name, rawArgs: rawArgs) }
            }

        case "session.closed":
            if let usage = payload["usage"] as? [String: Any] {
                let a = (usage["audio_duration_ms"] as? NSNumber)?.int64Value ?? 0
                let v = (usage["video_duration_ms"] as? NSNumber)?.int64Value ?? 0
                let s = (usage["web_search_count"] as? NSNumber)?.intValue ?? 0
                delegate?.onUsageReceipt(audioMs: a, videoMs: v, searchCount: s)
            }

        case "error":
            let errObj = payload["error"] as? [String: Any]
            let code = (errObj?["code"] as? String) ?? "moss_error"
            let message = (errObj?["message"] as? String) ?? raw
            delegate?.onError(code: code, message: message)

        default:
            break
        }
    }

    private func sendSessionUpdate() {
        var sess: [String: Any] = [:]
        if !settings.personaName.isEmpty {
            sess["persona"] = ["name": settings.personaName]
        }
        let inst = AgentPromptBuilder.buildInstructions(baseInstructions: settings.instructions, phoneControlEnabled: phoneControlEnabled)
        sess["tools"] = IosPhoneToolCatalog.mossToolsJson(includePhoneTools: phoneControlEnabled)
        if !inst.isEmpty { sess["instructions"] = inst }
        let validLangs = Set(["zh","en","ja","ko","de","fr","es","ru","it","pt","tr","el","id","ms","auto"])
        if validLangs.contains(settings.replyLanguage) {
            sess["reply_language"] = settings.replyLanguage
        }
        if ["eager", "normal", "cautious"].contains(settings.scenarioPreset) {
            sess["scenario"] = ["preset": settings.scenarioPreset]
        }
        sendJson(["action": "session.update", "session": sess])
    }

    private func sendMediaInit() {
        mediaInitialized = true
        if !isInterpret {
            sendJson(["action": "client_context.update", "context": ["time_zone": TimeZone.current.identifier]])
        }
        sendJson(["action": "media.mode", "binary_protocol": "tagged-v1"])
        taggedV1 = true

        var cfg: [String: Any] = [
            "action": "media.configure",
            "output_audio": ["format": "pcm16", "sample_rate": 48000],
            "input_audio": ["format": "pcm16"],
            "playback": "client"
        ]
        if !isInterpret {
            cfg["video"] = [
                "stream": [
                    "codecs": ["h264", "vp8"],
                    "fps": 8,
                    "bitrate_kbps": 600,
                    "keyframe_interval_ms": 3000,
                    "max_long_side": 640
                ],
                "interval_ms": 1000,
                "max_long_side": 512,
                "jpeg_quality": 0.75
            ]
        }
        sendJson(cfg)
    }

    private func runToolCall(callId: String, name: String, rawArgs: String) async {
        let args = (rawArgs.data(using: .utf8).flatMap { try? JSONSerialization.jsonObject(with: $0) } as? [String: Any]) ?? [:]
        delegate?.onDebugLog(dir: "sys", event: "tool.exec", summary: "\(name)(\(rawArgs.prefix(160)))")
        let res = await (delegate?.executePhoneTool(name: name, args: args) ?? ["ok": false, "message": "未启用手机操控"])
        guard !closed else { return }
        let outStr = (try? JSONSerialization.data(withJSONObject: res)).flatMap { String(data: $0, encoding: .utf8) } ?? "{}"
        sendJson([
            "action": "conversation.item.create",
            "item": ["type": "function_call_output", "call_id": callId, "output": outStr]
        ])
        try? await Task.sleep(nanoseconds: 250_000_000)
        sendJson([
            "action": "response.create",
            "response": ["call_ids": [callId]]
        ])
    }

    public func sendAudioPcm16(_ pcm16k: Data) {
        guard !closed, socketReadyForMedia, !pcm16k.isEmpty, let ws = task else { return }
        var frame = Data(capacity: 1 + pcm16k.count)
        if taggedV1 { frame.append(0x00) }
        frame.append(pcm16k)
        ws.send(.data(frame)) { _ in }
    }

    public func sendVideoEncoded(source: String, captureSamples: UInt64, keyFrame: Bool, encoded: Data) {
        guard !closed, socketReadyForMedia, !isInterpret, negotiatedVideo != nil, !encoded.isEmpty, let ws = task else { return }
        var frame = Data(capacity: 10 + encoded.count)
        frame.append(source == "screen" ? 0x06 : 0x05)
        var le = captureSamples.littleEndian
        withUnsafeBytes(of: &le) { frame.append(contentsOf: $0) }
        frame.append(keyFrame ? 1 : 0)
        frame.append(encoded)
        ws.send(.data(frame)) { _ in }
    }

    public func setMicState(_ enabled: Bool) {
        lastMicEnabled = enabled
        guard socketReadyForMedia else { return }
        sendJson(["action": "mic_state", "enabled": enabled])
    }

    public func setVideoState(source: String, enabled: Bool) {
        guard !isInterpret, negotiatedVideo != nil else { return }
        let src = (source == "screen") ? "screen" : "camera"
        lastVideoSource = src
        lastVideoEnabled = enabled
        sendJson(["action": "video.state", "source": src, "enabled": enabled])
        if enabled { sendJson(["action": "video.stream_focus", "source": src]) }
    }

    public func changeVoice(_ voiceId: String) {
        if !voiceId.isEmpty && !isInterpret {
            sendJson(["action": "change_voice", "voice_name": voiceId])
        }
    }

    public func sendText(_ text: String) {
        let clean = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !clean.isEmpty, !isInterpret else { return }
        let itemId = "usr-\(UUID().uuidString.prefix(10))"
        sendJson(["action": "conversation.item.create", "item": ["id": itemId, "type": "message", "role": "user", "content": clean]])
        delegate?.onTranscript(role: "user", text: clean, mode: "replace", final: true, key: "u:\(itemId)")
        sendJson(["action": "response.create", "response": ["instructions": "请直接回复用户刚发送的消息：\(clean.prefix(2000))", "interrupt": true]])
    }

    public func sendImageSnapshot(dataUrl: String, prompt: String) {
        guard !dataUrl.isEmpty, !isInterpret else { return }
        let itemId = "img-\(UUID().uuidString.prefix(10))"
        let p = prompt.isEmpty ? "请描述我发给你的画面并简短回答。" : prompt
        sendJson([
            "action": "conversation.item.create",
            "item": [
                "id": itemId,
                "type": "message",
                "role": "user",
                "content": [
                    ["type": "input_text", "text": p],
                    ["type": "input_image", "image_url": dataUrl]
                ]
            ]
        ], logSummary: "snapshot image + prompt")
        delegate?.onTranscript(role: "user", text: "[画面] \(p)", mode: "replace", final: true, key: "u:\(itemId)")
        sendJson(["action": "response.create", "response": ["instructions": "请结合用户刚发来的画面回答：\(p)", "interrupt": true]])
    }

    public func reportPlaybackChunkCompleted(runId: String, turnId: String, chunkId: String) {
        var obj: [String: Any] = ["action": "playback.chunk.completed", "run_id": runId, "chunk_id": chunkId]
        if !isInterpret { obj["turn_id"] = turnId }
        sendJson(obj)
    }

    public func reportPlaybackCompleted(runId: String, turnId: String) {
        var obj: [String: Any] = ["action": "playback.completed", "run_id": runId]
        if !isInterpret { obj["turn_id"] = turnId }
        sendJson(obj)
    }

    public func reportPlaybackStopped(runId: String, turnId: String, playedAudioMs: Int, reason: String) {
        var obj: [String: Any] = ["action": "playback.stopped", "run_id": runId, "played_audio_ms": max(0, playedAudioMs), "reason": reason]
        if !isInterpret { obj["turn_id"] = turnId }
        sendJson(obj)
    }

    public func cancelResponse() {
        if !isInterpret { sendJson(["action": "response.cancel"]) }
    }

    public func close() {
        guard !closed else { return }
        if let ws = task {
            sendJson(["action": "session.close"])
            DispatchQueue.global().asyncAfter(deadline: .now() + 3.0) { [weak self] in
                self?.closed = true
                ws.cancel(with: .normalClosure, reason: nil)
                self?.session?.invalidateAndCancel()
            }
        } else {
            closed = true
            session?.invalidateAndCancel()
        }
    }

    public static func fetchVoices(apiBaseUrl: String, apiKey: String) async -> [VoiceItem] {
        var result = ProviderCatalog.byId("moss_live").defaultVoices
        let key = apiKey.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !key.isEmpty,
              let url = URL(string: "\(apiBaseUrl.trimmingCharacters(in: CharacterSet(charactersIn: "/")))/v1/audio/voices?limit=25") else {
            return result
        }
        var req = URLRequest(url: url)
        req.timeoutInterval = 10
        req.setValue("Bearer \(key)", forHTTPHeaderField: "Authorization")
        guard let (data, resp) = try? await URLSession.shared.data(for: req),
              (resp as? HTTPURLResponse)?.statusCode == 200,
              let json = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any],
              let arr = json["data"] as? [[String: Any]] else {
            return result
        }
        var seen = Set(result.map { $0.id })
        for item in arr {
            if let id = item["id"] as? String, !id.isEmpty, !seen.contains(id) {
                seen.insert(id)
                result.append(VoiceItem(id: id, name: (item["name"] as? String) ?? id))
            }
        }
        return result
    }
}
