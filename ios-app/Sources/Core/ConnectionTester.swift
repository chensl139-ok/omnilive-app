import Foundation

public struct ConnectionTestResult: Equatable {
    public let ok: Bool
    public let latencyMs: Int
    public let summary: String
    public let voices: [VoiceItem]?

    public init(ok: Bool, latencyMs: Int, summary: String, voices: [VoiceItem]? = nil) {
        self.ok = ok
        self.latencyMs = latencyMs
        self.summary = summary
        self.voices = voices
    }
}

public enum ConnectionTester {
    public static func test(_ settings: ProviderSettings) async -> ConnectionTestResult {
        guard settings.isConfigured else {
            return ConnectionTestResult(ok: false, latencyMs: 0, summary: "尚未填写 API Key 或服务地址")
        }
        if settings.providerId == "moss_live" {
            return await testMoss(settings)
        }
        return await testWebSocketProbe(settings)
    }

    private static func testMoss(_ s: ProviderSettings) async -> ConnectionTestResult {
        let eps = ProviderCatalog.resolveMossEndpoints(s.platformUrl.isEmpty ? s.apiBaseUrl : s.platformUrl)
        guard let url = URL(string: "\(eps.apiBaseUrl.trimmingCharacters(in: CharacterSet(charactersIn: "/")))/v1/audio/voices?limit=25") else {
            return ConnectionTestResult(ok: false, latencyMs: 0, summary: "MOSS 地址格式无效")
        }
        var req = URLRequest(url: url)
        req.timeoutInterval = 7
        req.setValue("Bearer \(s.apiKey.trimmingCharacters(in: .whitespacesAndNewlines))", forHTTPHeaderField: "Authorization")
        let t0 = Date()
        do {
            let (data, resp) = try await URLSession.shared.data(for: req)
            let ms = max(1, Int(Date().timeIntervalSince(t0) * 1000))
            let code = (resp as? HTTPURLResponse)?.statusCode ?? 0
            if code != 200 {
                switch code {
                case 401, 403: return ConnectionTestResult(ok: false, latencyMs: ms, summary: "鉴权失败 (HTTP \(code))：请检查 API Key")
                case 402: return ConnectionTestResult(ok: false, latencyMs: ms, summary: "账号额度不足 (HTTP 402)")
                case 429: return ConnectionTestResult(ok: false, latencyMs: ms, summary: "请求限流 (HTTP 429)")
                default: return ConnectionTestResult(ok: false, latencyMs: ms, summary: "服务异常 (HTTP \(code))")
                }
            }
            var voices = ProviderCatalog.byId("moss_live").defaultVoices
            var seen = Set(voices.map { $0.id })
            if let json = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any],
               let arr = json["data"] as? [[String: Any]] {
                for item in arr {
                    if let id = item["id"] as? String, !id.isEmpty, !seen.contains(id) {
                        seen.insert(id)
                        voices.append(VoiceItem(id: id, name: (item["name"] as? String) ?? id))
                    }
                }
            }
            return ConnectionTestResult(ok: true, latencyMs: ms, summary: "连通正常 (\(ms)ms · 已同步 \(voices.count) 个可用音色)", voices: voices)
        } catch {
            let ms = max(1, Int(Date().timeIntervalSince(t0) * 1000))
            return ConnectionTestResult(ok: false, latencyMs: ms, summary: "网络不可达：\(error.localizedDescription)")
        }
    }

    private static func testWebSocketProbe(_ s: ProviderSettings) async -> ConnectionTestResult {
        guard let req = buildProbeRequest(s) else {
            return ConnectionTestResult(ok: false, latencyMs: 0, summary: "WebSocket 地址格式无效")
        }
        let t0 = Date()
        let session = URLSession(configuration: .default)
        let ws = session.webSocketTask(with: req)
        ws.resume()
        return await withCheckedContinuation { cont in
            var resumed = false
            let lock = NSLock()
            func finish(_ res: ConnectionTestResult) {
                lock.lock()
                defer { lock.unlock() }
                guard !resumed else { return }
                resumed = true
                ws.cancel(with: .normalClosure, reason: nil)
                session.invalidateAndCancel()
                cont.resume(returning: res)
            }
            ws.sendPing { err in
                let ms = max(1, Int(Date().timeIntervalSince(t0) * 1000))
                if let err = err {
                    finish(ConnectionTestResult(ok: false, latencyMs: ms, summary: "握手失败：\(err.localizedDescription)"))
                } else {
                    finish(ConnectionTestResult(ok: true, latencyMs: ms, summary: "WebSocket 握手成功 (\(ms)ms)"))
                }
            }
            DispatchQueue.global().asyncAfter(deadline: .now() + 7.0) {
                finish(ConnectionTestResult(ok: false, latencyMs: 7000, summary: "连接超时 (7s)"))
            }
        }
    }

    private static func buildProbeRequest(_ s: ProviderSettings) -> URLRequest? {
        let key = s.apiKey.trimmingCharacters(in: .whitespacesAndNewlines)
        let enc: (String) -> String = { $0.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) ?? $0 }
        switch s.providerId {
        case "gemini_live":
            let base = s.wsUrl.isEmpty ? "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent" : s.wsUrl
            let sep = base.contains("?") ? "&" : "?"
            guard let u = URL(string: "\(base)\(sep)key=\(enc(key))") else { return nil }
            return URLRequest(url: u)
        case "openai_realtime", "custom_realtime":
            let base = s.wsUrl.isEmpty ? "wss://api.openai.com/v1/realtime" : s.wsUrl
            let sep = base.contains("?") ? "&" : "?"
            let withModel = (!s.model.isEmpty && !base.contains("model=")) ? "\(base)\(sep)model=\(enc(s.model))" : base
            let finalStr = s.authMode == "query" ? "\(withModel)\(withModel.contains("?") ? "&" : "?")api_key=\(enc(key))" : withModel
            guard let u = URL(string: finalStr) else { return nil }
            var r = URLRequest(url: u)
            if s.authMode != "query" { r.setValue("Bearer \(key)", forHTTPHeaderField: "Authorization") }
            if s.apiMode == "beta" { r.setValue("realtime=v1", forHTTPHeaderField: "OpenAI-Beta") }
            return r
        case "qwen_omni":
            let base = s.wsUrl.isEmpty ? "wss://dashscope.aliyuncs.com/api-ws/v1/realtime" : s.wsUrl
            let sep = base.contains("?") ? "&" : "?"
            let model = s.model.isEmpty ? "qwen-omni-turbo-realtime" : s.model
            guard let u = URL(string: "\(base)\(sep)model=\(enc(model))") else { return nil }
            var r = URLRequest(url: u)
            r.setValue("Bearer \(key)", forHTTPHeaderField: "Authorization")
            return r
        case "doubao_realtime":
            let base = s.wsUrl.isEmpty ? "wss://openspeech.bytedance.com/api/v3/realtime/dialogue" : s.wsUrl
            guard let u = URL(string: base) else { return nil }
            var r = URLRequest(url: u)
            r.setValue(s.appId.trimmingCharacters(in: .whitespacesAndNewlines), forHTTPHeaderField: "X-Api-App-ID")
            r.setValue(key, forHTTPHeaderField: "X-Api-Access-Key")
            r.setValue(s.resourceId.isEmpty ? "volc.speech.dialog" : s.resourceId, forHTTPHeaderField: "X-Api-Resource-Id")
            r.setValue(s.appKey.isEmpty ? "PlgvMymc7f3tQnJ6" : s.appKey, forHTTPHeaderField: "X-Api-App-Key")
            r.setValue(UUID().uuidString, forHTTPHeaderField: "X-Api-Connect-Id")
            return r
        default:
            return nil
        }
    }
}
