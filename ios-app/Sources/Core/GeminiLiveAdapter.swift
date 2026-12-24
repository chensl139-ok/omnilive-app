import Foundation

/// Direct native iOS Gemini Live API (BidiGenerateContent) adapter.
public final class GeminiLiveAdapter: NSObject, LiveProviderAdapter, URLSessionWebSocketDelegate {
    public let providerId = "gemini_live"
    private let settings: ProviderSettings
    private let phoneControlEnabled: Bool
    private weak var delegate: LiveAdapterDelegate?

    private var session: URLSession?
    private var task: URLSessionWebSocketTask?
    private var closed = false
    private var socketReadyForMedia = false
    private var turnSeq = 0
    private var currentRunId = "gemini-1"

    public init(settings: ProviderSettings, phoneControlEnabled: Bool, delegate: LiveAdapterDelegate) {
        self.settings = settings
        self.phoneControlEnabled = phoneControlEnabled
        self.delegate = delegate
        super.init()
    }

    public func connect() {
        let key = settings.apiKey.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !key.isEmpty else {
            delegate?.onError(code: "missing_key", message: "Gemini API Key 未配置，请在设置中填写。")
            return
        }
        let base = settings.wsUrl.isEmpty
            ? "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
            : settings.wsUrl
        let sep = base.contains("?") ? "&" : "?"
        let encKey = key.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) ?? key
        guard let url = URL(string: "\(base)\(sep)key=\(encKey)") else { return }

        delegate?.onStatusChanged(state: "connecting", detail: "正在连接 Gemini Live...")
        let sess = URLSession(configuration: .default, delegate: self, delegateQueue: nil)
        self.session = sess
        let ws = sess.webSocketTask(with: url)
        self.task = ws
        ws.resume()
        receiveLoop()
    }

    public func urlSession(_ session: URLSession, webSocketTask: URLSessionWebSocketTask, didOpenWithProtocol protocol: String?) {
        let rawModel = settings.model.isEmpty ? "gemini-2.5-flash-native-audio-preview-12-2025" : settings.model
        let model = rawModel.hasPrefix("models/") ? rawModel : "models/\(rawModel)"
        var setup: [String: Any] = [
            "model": model,
            "generationConfig": [
                "responseModalities": ["AUDIO"],
                "speechConfig": [
                    "voiceConfig": ["prebuiltVoiceConfig": ["voiceName": settings.voiceId.isEmpty ? "Aoede" : settings.voiceId]]
                ]
            ],
            "inputAudioTranscription": [:],
            "outputAudioTranscription": [:]
        ]
        let inst = AgentPromptBuilder.buildInstructions(baseInstructions: settings.instructions, phoneControlEnabled: phoneControlEnabled)
        if !inst.isEmpty {
            setup["systemInstruction"] = ["parts": [["text": inst]]]
        }
        setup["tools"] = IosPhoneToolCatalog.geminiToolsJson(includePhoneTools: phoneControlEnabled)
        sendJson(["setup": setup])
    }

    public func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        guard let error = error, !closed else { return }
        delegate?.onError(code: "gemini_error", message: error.localizedDescription)
        delegate?.onStatusChanged(state: "closed", detail: "Gemini 连接失败: \(error.localizedDescription)")
    }

    private func receiveLoop() {
        task?.receive { [weak self] result in
            guard let self = self, !self.closed else { return }
            if case .success(let msg) = result {
                switch msg {
                case .string(let s): self.handleMessage(s)
                case .data(let d): if let s = String(data: d, encoding: .utf8) { self.handleMessage(s) }
                @unknown default: break
                }
                self.receiveLoop()
            }
        }
    }

    private func handleMessage(_ raw: String) {
        guard let d = raw.data(using: .utf8),
              let msg = (try? JSONSerialization.jsonObject(with: d)) as? [String: Any] else { return }
        if msg["setupComplete"] != nil {
            socketReadyForMedia = true
            delegate?.onSessionReady(SessionReadyInfo(
                providerId: providerId,
                sessionId: "gemini-\(UUID().uuidString.prefix(8))",
                outputSampleRate: 24000,
                negotiatedVideo: NegotiatedVideo(codec: nil, mode: "jpeg", fps: 1),
                requirePlaybackAck: false
            ))
            delegate?.onStatusChanged(state: "ready", detail: "Gemini Live 已就绪")
            return
        }
        if let tc = msg["toolCall"] as? [String: Any], let calls = tc["functionCalls"] as? [[String: Any]] {
            Task { await self.handleToolCalls(calls) }
            return
        }
        guard let sc = msg["serverContent"] as? [String: Any] else { return }
        if (sc["interrupted"] as? Bool) == true {
            delegate?.onAudioStop(runId: currentRunId, turnId: currentRunId, reason: "interrupted", requireAck: false)
            delegate?.onStatusChanged(state: "listening", detail: "已打断，继续聆听...")
        }
        if let inTx = (sc["inputTranscription"] as? [String: Any])?["text"] as? String, !inTx.isEmpty {
            delegate?.onTranscript(role: "user", text: inTx, mode: "delta", final: false, key: "u:\(turnSeq)")
        }
        if let outTx = (sc["outputTranscription"] as? [String: Any])?["text"] as? String, !outTx.isEmpty {
            delegate?.onTranscript(role: "assistant", text: outTx, mode: "delta", final: false, key: "a:\(currentRunId)")
        }
        if let parts = (sc["modelTurn"] as? [String: Any])?["parts"] as? [[String: Any]] {
            for p in parts {
                if let inline = p["inlineData"] as? [String: Any],
                   let mime = inline["mimeType"] as? String, mime.hasPrefix("audio/"),
                   let b64 = inline["data"] as? String, let pcm = Data(base64Encoded: b64) {
                    delegate?.onStatusChanged(state: "speaking", detail: "Gemini 回复中...")
                    delegate?.onAudioChunk(pcm: pcm, sampleRate: 24000, runId: currentRunId, turnId: currentRunId, chunkId: String(UUID().uuidString.prefix(8)), requireAck: false)
                }
            }
        }
        if (sc["turnComplete"] as? Bool) == true {
            delegate?.onAudioDone(runId: currentRunId, turnId: currentRunId, requireAck: false)
            turnSeq += 1
            currentRunId = "gemini-\(turnSeq)"
            delegate?.onStatusChanged(state: "ready", detail: "对话就绪")
        }
    }

    private func handleToolCalls(_ calls: [[String: Any]]) async {
        var responses: [[String: Any]] = []
        for fc in calls {
            let cid = (fc["id"] as? String) ?? String(UUID().uuidString.prefix(8))
            let name = (fc["name"] as? String) ?? ""
            let args = (fc["args"] as? [String: Any]) ?? [:]
            let res = await (delegate?.executePhoneTool(name: name, args: args) ?? ["ok": false])
            responses.append(["id": cid, "name": name, "response": res])
        }
        if !closed && !responses.isEmpty {
            sendJson(["toolResponse": ["functionResponses": responses]])
        }
    }

    private func sendJson(_ obj: [String: Any]) {
        guard !closed, let data = try? JSONSerialization.data(withJSONObject: obj),
              let s = String(data: data, encoding: .utf8) else { return }
        task?.send(.string(s)) { _ in }
    }

    public func sendAudioPcm16(_ pcm16k: Data) {
        guard !closed, socketReadyForMedia, !pcm16k.isEmpty else { return }
        sendJson(["realtimeInput": ["mediaChunks": [["mimeType": "audio/pcm;rate=16000", "data": pcm16k.base64EncodedString()]]]])
    }

    public func sendVideoJpeg(_ jpegData: Data) {
        guard !closed, socketReadyForMedia, !jpegData.isEmpty else { return }
        sendJson(["realtimeInput": ["mediaChunks": [["mimeType": "image/jpeg", "data": jpegData.base64EncodedString()]]]])
    }

    public func sendText(_ text: String) {
        let clean = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !closed, socketReadyForMedia, !clean.isEmpty else { return }
        sendJson(["clientContent": ["turns": [["role": "user", "parts": [["text": clean]]]], "turnComplete": true]])
        delegate?.onTranscript(role: "user", text: clean, mode: "replace", final: true, key: "u:\(UUID().uuidString.prefix(6))")
    }

    public func sendImageSnapshot(dataUrl: String, prompt: String) {
        let b64 = dataUrl.contains(",") ? String(dataUrl.split(separator: ",", maxSplits: 1)[1]) : dataUrl
        let p = prompt.isEmpty ? "请描述这个画面。" : prompt
        sendJson(["clientContent": ["turns": [["role": "user", "parts": [
            ["inlineData": ["mimeType": "image/jpeg", "data": b64]],
            ["text": p]
        ]]], "turnComplete": true]])
        delegate?.onTranscript(role: "user", text: "[画面] \(p)", mode: "replace", final: true, key: "u:\(UUID().uuidString.prefix(6))")
    }

    public func close() {
        closed = true
        socketReadyForMedia = false
        task?.cancel(with: .normalClosure, reason: nil)
        session?.invalidateAndCancel()
    }
}
