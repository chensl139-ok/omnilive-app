import Foundation
import OmniLiveCore

@main
struct OmniLiveCoreVerify {
    static func main() async {
        // 1. MOSS endpoint resolution & zero hardcoded keys
        let eps = ProviderCatalog.resolveMossEndpoints("https://platform.moss.cn/")
        precondition(eps.apiBaseUrl == "https://api.mosi.cn", "Expected api.mosi.cn")
        precondition(eps.wsUrl == "wss://api.mosi.cn/v1/realtime", "Expected wss://api.mosi.cn/v1/realtime")
        let customEps = ProviderCatalog.resolveMossEndpoints("https://proxy.example.com:8443/live")
        precondition(customEps.wsUrl == "wss://proxy.example.com:8443/live", "Expected custom wss URL")
        for spec in ProviderCatalog.specs {
            let def = ProviderCatalog.defaultSettings(for: spec.id)
            precondition(def.apiKey.isEmpty, "Hardcoded key found for \(spec.id)")
            precondition(!def.isConfigured, "Default settings should not be configured")
        }
        print("[PASS] 1. ProviderCatalog & Zero-Key Audit")

        // 2. PCM16 resampler 16k <-> 24k
        let pcm16k = Data(count: 640)
        let up24k = PcmResampler.resampleMonoPcm16(pcm16k, from: 16000, to: 24000)
        precondition(up24k.count == 960, "Expected 960 bytes at 24kHz")
        let back16k = PcmResampler.resampleMonoPcm16(up24k, from: 24000, to: 16000)
        precondition(back16k.count == 640, "Expected 640 bytes back at 16kHz")
        print("[PASS] 2. PcmResampler 16kHz <-> 24kHz")

        // 3. iOS Phone Tools & Apple Shortcuts URL encoding
        precondition(IosPhoneToolCatalog.resolveIosUrlScheme(for: "微信") == "weixin://")
        precondition(IosPhoneToolCatalog.resolveIosUrlScheme(for: "高德地图") == "iosamap://")
        let scUrl = IosPhoneToolCatalog.buildShortcutUrl(name: "回家导航", inputText: "公司")
        precondition(scUrl.hasPrefix("shortcuts://run-shortcut?name="))
        let mossTools = IosPhoneToolCatalog.mossToolsJson()
        precondition(mossTools.count >= 5)
        for t in mossTools {
            let mode = (t["execution_mode"] as? String) ?? ""
            let ro = (t["read_only"] as? Bool) ?? false
            if mode == "async_query" { precondition(ro) }
            if mode == "async_effect" { precondition(!ro) }
        }
        print("[PASS] 3. IosPhoneToolCatalog & MOSS Tool Schema Invariants")

        // 4. Doubao v3 binary framing roundtrip
        let payload = Data("{\"hello\":\"ios\"}".utf8)
        let encoded = DoubaoFrameCodec.encodeFrame(messageType: 1, eventId: 100, payload: payload, sessionId: "sid-ios")
        let decoded = DoubaoFrameCodec.decodeFrame(encoded)
        precondition(decoded?.messageType == 1 && decoded?.eventId == 100 && decoded?.payload == payload)
        print("[PASS] 4. DoubaoFrameCodec v3 Binary Roundtrip")

        // 5. SessionHistoryStore persistence, search, cap & Markdown export
        let suiteName = "com.omnilive.verify.\(UUID().uuidString)"
        let ud = UserDefaults(suiteName: suiteName)!
        defer { ud.removePersistentDomain(forName: suiteName) }
        let hist = SessionHistoryStore(defaults: ud, storageKey: "test_hist", maxSessions: 3)
        let s1 = SavedSession(
            id: "s1", providerId: "moss_live", providerName: "MOSS-Live", model: "moss-live-1.1",
            startedAtMs: 1_700_000_001_000, durationSec: 45,
            messages: [
                SavedMessage(id: "m1", role: "user", text: "帮我打开微信", tsText: "14:00"),
                SavedMessage(id: "a1", role: "action", text: "打开应用：微信", tsText: "14:00", status: "done"),
                SavedMessage(id: "m2", role: "assistant", text: "微信已打开", tsText: "14:00")
            ]
        )
        hist.saveOrUpdate(s1)
        precondition(hist.sessions.count == 1 && hist.search("微信").count == 1 && hist.search("不存在").isEmpty)
        let md = SessionHistoryStore.exportAsMarkdown(s1)
        precondition(md.contains("# OmniLive 对话记录") && md.contains("帮我打开微信") && md.contains("✓ iPhone 操控"))
        print("[PASS] 5. SessionHistoryStore Persistence, Search & Markdown Export")

        // 6. SessionHistoryStore capacity eviction & delete
        for i in 2...5 {
            hist.saveOrUpdate(SavedSession(
                id: "s\(i)", providerId: "moss_live", providerName: "MOSS-Live", model: "moss-live-1.1",
                startedAtMs: Int64(1_700_000_000_000 + i * 1000), durationSec: 10,
                messages: [SavedMessage(id: "x\(i)", role: "user", text: "turn \(i)", tsText: "14:0\(i)")]
            ))
        }
        precondition(hist.sessions.count == 3 && hist.sessions.first?.id == "s5", "Expected max 3 newest sessions")
        hist.delete(id: "s5")
        precondition(hist.sessions.count == 2 && hist.sessions.first?.id == "s4")
        print("[PASS] 6. SessionHistoryStore Capacity Eviction & Deletion")

        // 7. QuickPresetStore CRUD & Reset
        let presets = QuickPresetStore(defaults: ud, storageKey: "test_presets")
        let initialCount = presets.presets.count
        precondition(initialCount >= 4)
        presets.upsert(QuickPreset(id: "custom_1", emoji: "🗺️", title: "回家导航", subtitle: "高德导航", actionType: "prompt", promptText: "导航回家"))
        precondition(presets.presets.count == initialCount + 1)
        presets.delete(id: "custom_1")
        precondition(presets.presets.count == initialCount)
        presets.resetDefaults()
        precondition(presets.presets.count == QuickPresetStore.defaultPresets().count)
        print("[PASS] 7. QuickPresetStore CRUD & Reset")

        // 8. ReconnectPolicy exponential backoff schedule
        precondition(ReconnectPolicy.maxAttempts == 3)
        precondition(ReconnectPolicy.backoffSeconds(attempt: 1) == 1.0)
        precondition(ReconnectPolicy.backoffSeconds(attempt: 2) == 2.5)
        precondition(ReconnectPolicy.backoffSeconds(attempt: 3) == 5.0)
        print("[PASS] 8. ReconnectPolicy Exponential Backoff")

        // 9. ProviderSettings Codable roundtrip preserving advanced MOSS/OpenAI/Doubao fields
        let testVault = InMemorySecretVault()
        let store = AppConfigStore(defaults: ud, vault: testVault)
        var mossCfg = store.getSettings(for: "moss_live")
        mossCfg.replyLanguage = "en"
        mossCfg.scenarioPreset = "eager"
        mossCfg.personaName = "Nova"
        store.saveSettings(mossCfg)
        let loadedMoss = store.getSettings(for: "moss_live")
        precondition(loadedMoss.replyLanguage == "en" && loadedMoss.scenarioPreset == "eager" && loadedMoss.personaName == "Nova")
        print("[PASS] 9. AppConfigStore Advanced Settings Persistence")

        // 10. ConnectionTester empty-key guard (offline deterministic check)
        let res = await ConnectionTester.test(ProviderCatalog.defaultSettings(for: "moss_live"))
        precondition(!res.ok && res.summary.contains("API Key"))
        print("[PASS] 10. ConnectionTester Unconfigured Guard")

        // 11. v5.0.0 Stage + Memory + Native iOS Tools catalog & phone-disabled filtering
        let allMoss = IosPhoneToolCatalog.mossToolsJson(includePhoneTools: true)
        let stageOnlyMoss = IosPhoneToolCatalog.mossToolsJson(includePhoneTools: false)
        let allNames = Set(allMoss.compactMap { $0["name"] as? String })
        let stageNames = Set(stageOnlyMoss.compactMap { $0["name"] as? String })
        precondition(allNames.count == 14, "Expected 14 iOS tools, got \(allNames.count)")
        precondition(allNames.contains("phone_toggle_flashlight") && allNames.contains("phone_navigate"))
        precondition(stageNames == Set([
            "stage_show_board", "stage_update_board", "stage_close_board", "stage_prompt_user",
            "memory_save", "memory_forget", "memory_list"
        ]))
        print("[PASS] 11. v5.0.0 Stage, Memory & Native Tools Catalog Filtering")

        // 12. StageBoardState lifecycle (show, append, replace, minimize, close)
        var board = StageBoardState()
        precondition(!board.hasContent)
        board = board.showing(title: "欧拉公式", markdown: "$$e^{i\\pi}+1=0$$", mode: "math", nowMs: 100)
        precondition(board.isVisible && !board.isMinimized && board.hasContent)
        board = board.updating(title: nil, markdown: "推导完成", append: true, nowMs: 200)
        precondition(board.title == "欧拉公式" && board.markdown.contains("推导完成"))
        board = board.minimized(true)
        precondition(board.isMinimized)
        board = board.closed()
        precondition(!board.isVisible)
        print("[PASS] 12. StageBoardState Lifecycle & Streaming Append")

        // 13. LassoBounds Circle-to-Ask geometry & minimum-box expansion
        let lasso = LassoBounds.fromPoints([(200, 400), (600, 800)], width: 1000, height: 2000)!
        precondition(abs(lasso.cx - 0.4) < 0.001 && abs(lasso.cy - 0.3) < 0.001)
        precondition(lasso.buildPromptInstruction(userNote: "帮我翻译").contains("帮我翻译"))
        let tinyLasso = LassoBounds.fromPoints([(500, 1000)], width: 1000, height: 2000)!
        precondition(tinyLasso.width >= 0.079 && tinyLasso.height >= 0.059)
        print("[PASS] 13. LassoBounds Circle-to-Ask Geometry")

        // 14. VoiceIntentParser verbal confirmation & chatter rejection
        precondition(VoiceIntentParser.parseConfirmIntent("允许") == true)
        precondition(VoiceIntentParser.parseConfirmIntent("好的确认") == true)
        precondition(VoiceIntentParser.parseConfirmIntent("拒绝") == false)
        precondition(VoiceIntentParser.parseConfirmIntent("取消！") == false)
        precondition(VoiceIntentParser.parseConfirmIntent("今天中午去吃什么好呢我想吃拉面") == nil)
        print("[PASS] 14. VoiceIntentParser Verbal Confirm & Chatter Rejection")

        // 15. VoiceIntentParser emergency stop & Stage Prompt spoken option matching
        precondition(VoiceIntentParser.parseEmergencyStopIntent("停"))
        precondition(VoiceIntentParser.parseEmergencyStopIntent("别动"))
        precondition(!VoiceIntentParser.parseEmergencyStopIntent("帮我找附近的停车场"))
        let opts = ["方案一：高铁", "方案二：飞机", "方案三：自驾"]
        precondition(VoiceIntentParser.matchPromptOption("选第二个", options: opts) == "方案二：飞机")
        precondition(VoiceIntentParser.matchPromptOption("自驾", options: opts) == "方案三：自驾")
        precondition(VoiceIntentParser.matchPromptOption("取消", options: opts) == "__CANCEL__")
        print("[PASS] 15. VoiceIntentParser Emergency Stop & Spoken Option Pick")

        // 16. v3.1.0 Offline Stage Board resource integrity & Mermaid auto-quoting check
        let stageIndexPath = FileManager.default.currentDirectoryPath + "/Resources/stage-board/index.html"
        let stageKatexPath = FileManager.default.currentDirectoryPath + "/Resources/stage-board/vendor/katex.min.js"
        let stageMermaidPath = FileManager.default.currentDirectoryPath + "/Resources/stage-board/vendor/mermaid.min.js"
        precondition(FileManager.default.fileExists(atPath: stageIndexPath), "Missing Resources/stage-board/index.html")
        precondition(FileManager.default.fileExists(atPath: stageKatexPath), "Missing katex.min.js")
        precondition(FileManager.default.fileExists(atPath: stageMermaidPath), "Missing mermaid.min.js")
        let stageHtml = (try? String(contentsOfFile: stageIndexPath, encoding: .utf8)) ?? ""
        precondition(stageHtml.contains("sanitizeMermaidCode"), "Expected Mermaid auto-quoting sanitizer in stage-board/index.html")
        print("[PASS] 16. Offline Stage Board Bundle & Mermaid Auto-Quoting Integrity")

        // 17. v3.1.0 CallSessionStore UDF lifecycle & preset queueing
        let session = CallSessionStore()
        precondition(session.state.isIdle && session.state.orbDimensionPoints == 168)
        let demoPreset = QuickPreset(id: "p_demo", emoji: "✦", title: "白板讲题", subtitle: "公式", actionType: "prompt", promptText: "打开白板")
        session.queuePreset(demoPreset)
        session.beginConnecting(providerId: "moss_live", providerName: "MOSS-Live", model: "moss-live-1.1")
        precondition(session.state.callPhase == .connecting)
        let readyRes = session.markSessionReady()
        precondition(readyRes.isFreshStart && readyRes.queuedPreset?.id == "p_demo" && session.state.isLive)
        let reconnectRes = session.markSessionReady()
        precondition(!reconnectRes.isFreshStart && reconnectRes.queuedPreset == nil)
        print("[PASS] 17. CallSessionStore UDF Lifecycle & Preset Queuing")

        // 18. CallSessionStore Stage Board, Vision & Duration Telemetry
        session.applyStageBoardShow(title: "傅里叶变换", markdown: "$$F(\\omega)$$", mode: "rich", nowMs: 100)
        precondition(session.state.stageBoard.isVisible && !session.state.showStageBoardMiniBar)
        session.applyStageBoardMinimize(true)
        precondition(session.state.showStageBoardMiniBar)
        session.setVision(source: .camera, streaming: true)
        precondition(session.state.orbDimensionPoints == 86)
        for _ in 0..<65 { session.tickDuration() }
        precondition(session.state.formattedDuration() == "01:05")
        session.applyUsageReceipt(audioMs: 65000, videoMs: 12000)
        precondition(session.state.bannerText.contains("65.0s") && session.state.bannerText.contains("12.0s"))
        print("[PASS] 18. CallSessionStore Stage Board, Vision & Duration Telemetry")

        // 19. CallSessionStore Voice Safety Loop Routing (confirm / prompt / urgent stop)
        let confirmRoute = session.routeVoiceSafetyLoop(
            userText: "允许执行",
            tryResolveConfirm: { VoiceIntentParser.parseConfirmIntent($0) },
            tryResolvePrompt: { _ in nil },
            allowEmergencyStop: true
        )
        if case .confirmResolved(let approved, _) = confirmRoute { precondition(approved) } else { preconditionFailure("Expected confirmResolved") }

        let promptRoute = session.routeVoiceSafetyLoop(
            userText: "选第二个",
            tryResolveConfirm: { _ in nil },
            tryResolvePrompt: { VoiceIntentParser.matchPromptOption($0, options: opts) },
            allowEmergencyStop: true
        )
        if case .promptResolved(let choice, _) = promptRoute { precondition(choice == "方案二：飞机") } else { preconditionFailure("Expected promptResolved") }

        let stopRoute = session.routeVoiceSafetyLoop(
            userText: "停！别动了",
            tryResolveConfirm: { _ in nil },
            tryResolvePrompt: { _ in nil },
            allowEmergencyStop: true
        )
        if case .emergencyStop = stopRoute {} else { preconditionFailure("Expected emergencyStop on 停！别动了") }
        print("[PASS] 19. CallSessionStore Voice Safety Loop Routing")

        // 20. CallSessionStore graceful hangup & local finish
        session.beginClosing()
        precondition(session.state.callPhase == .closing)
        session.finishLocally(detail: "通话已结束", hasTranscripts: true)
        precondition(session.state.isIdle && session.state.showingTranscriptStage && !session.state.stageBoard.isVisible)
        print("[PASS] 20. CallSessionStore Hangup & Local Finish")

        // 21. v5.0.0 Unified AgentPromptBuilder (phone on vs off + memory & continuation digests)
        let promptOn = AgentPromptBuilder.buildInstructions(
            baseInstructions: "你是助手",
            phoneControlEnabled: true,
            memoryDigest: "用户长期记忆：\n- [控机规则] 优先用高德导航",
            continuationDigest: "上一次会话延续上下文：\n- 用户：继续聊西湖路线"
        )
        let promptOff = AgentPromptBuilder.buildInstructions(baseInstructions: "你是助手", phoneControlEnabled: false, memoryDigest: "", continuationDigest: "")
        precondition(promptOn.contains("stage_show_board") && promptOn.contains("Phone Agent 4.0") && promptOn.contains("phone_open_app"))
        precondition(promptOn.contains("phone_toggle_flashlight") && promptOn.contains("优先用高德导航") && promptOn.contains("西湖路线"))
        precondition(promptOff.contains("stage_show_board") && promptOff.contains("memory_save") && !promptOff.contains("phone_open_app"))
        print("[PASS] 21. AgentPromptBuilder Unified Multimodal & Memory Prompting")

        // 22. v5.0.0 Multi-provider tool parity when phoneControlEnabled=false (Stage + Memory remain active!)
        let oaiStageOnly = IosPhoneToolCatalog.openAiToolsJson(includePhoneTools: false)
        let gemStageOnly = IosPhoneToolCatalog.geminiToolsJson(includePhoneTools: false)
        let gemDecls = (gemStageOnly.first?["functionDeclarations"] as? [[String: Any]]) ?? []
        precondition(oaiStageOnly.count == 7 && gemDecls.count == 7)
        print("[PASS] 22. Multi-Provider Stage & Memory Tool Parity (OpenAI / Gemini / MOSS)")

        // 23. v4.0.0 AgentLoopGuard stagnation & A<->B oscillation detection
        var fakeClock: Int64 = 1_000_000
        let loopGuard = AgentLoopGuard(softStepBudget: 6, idleResetWindowMs: 30_000, clockMs: { fakeClock })
        let v1 = loopGuard.recordStep(toolName: "phone_open_app", targetSignature: "微信", screenChanged: false, ok: true)
        precondition(!v1.stagnant && v1.recoveryHint.isEmpty)
        fakeClock += 1000
        let v2 = loopGuard.recordStep(toolName: "phone_open_app", targetSignature: "微信", screenChanged: false, ok: true)
        precondition(v2.stagnant && v2.recoveryHint.contains("连续重复执行"))
        loopGuard.reset()
        _ = loopGuard.recordStep(toolName: "a", targetSignature: "1", screenChanged: true, ok: true)
        _ = loopGuard.recordStep(toolName: "b", targetSignature: "2", screenChanged: true, ok: true)
        _ = loopGuard.recordStep(toolName: "a", targetSignature: "1", screenChanged: true, ok: true)
        let vOsc = loopGuard.recordStep(toolName: "b", targetSignature: "2", screenChanged: true, ok: true)
        precondition(vOsc.oscillating && vOsc.recoveryHint.contains("震荡"))
        print("[PASS] 23. AgentLoopGuard Stagnation & Oscillation Detection")

        // 24. v4.0.0 AgentLoopGuard soft step budget & idle window auto-reset
        let budgetGuard = AgentLoopGuard(softStepBudget: 3, idleResetWindowMs: 5_000, clockMs: { fakeClock })
        _ = budgetGuard.recordStep(toolName: "t1", targetSignature: "a", screenChanged: true, ok: true)
        _ = budgetGuard.recordStep(toolName: "t2", targetSignature: "b", screenChanged: true, ok: true)
        let vBudget = budgetGuard.recordStep(toolName: "t3", targetSignature: "c", screenChanged: true, ok: true)
        precondition(vBudget.budgetWarning && vBudget.stepIndex == 3 && vBudget.recoveryHint.contains("软上限"))
        fakeClock += 10_000
        let vReset = budgetGuard.recordStep(toolName: "t4", targetSignature: "d", screenChanged: true, ok: true)
        precondition(!vReset.budgetWarning && vReset.stepIndex == 1)
        print("[PASS] 24. AgentLoopGuard Soft Step Budget & Idle Auto-Reset")

        // 25. v5.0.0 SecretKeyVault Scrubbing (API keys NEVER stored in UserDefaults JSON!)
        let secVault = InMemorySecretVault()
        let secStore = AppConfigStore(defaults: ud, vault: secVault)
        var secretCfg = secStore.getSettings(for: "openai_realtime")
        secretCfg.apiKey = "sk-ios-keychain-verified-999"
        secStore.saveSettings(secretCfg)
        let rawJson = ud.data(forKey: "cfg_openai_realtime").flatMap { String(data: $0, encoding: .utf8) } ?? ""
        precondition(!rawJson.contains("sk-ios-keychain-verified-999"), "API key leaked into UserDefaults JSON!")
        precondition(secVault.loadSecret(forAccount: "key_openai_realtime") == "sk-ios-keychain-verified-999")
        precondition(secStore.getSettings(for: "openai_realtime").apiKey == "sk-ios-keychain-verified-999")
        print("[PASS] 25. SecretKeyVault Scrubbing (Zero Plaintext in UserDefaults)")

        // 26. v5.0.0 Seamless Auto-Migration of Legacy Plaintext UserDefaults Key into Vault
        let migVault = InMemorySecretVault()
        var legacyCfg = ProviderCatalog.defaultSettings(for: "gemini_live")
        legacyCfg.apiKey = "sk-legacy-plaintext-migrate-123"
        if let legacyData = try? JSONEncoder().encode(legacyCfg) {
            ud.set(legacyData, forKey: "cfg_gemini_live")
        }
        let migStore = AppConfigStore(defaults: ud, vault: migVault)
        let migrated = migStore.getSettings(for: "gemini_live")
        precondition(migrated.apiKey == "sk-legacy-plaintext-migrate-123")
        precondition(migVault.loadSecret(forAccount: "key_gemini_live") == "sk-legacy-plaintext-migrate-123")
        let postMigJson = ud.data(forKey: "cfg_gemini_live").flatMap { String(data: $0, encoding: .utf8) } ?? ""
        precondition(!postMigJson.contains("sk-legacy-plaintext-migrate-123"), "Legacy key was not scrubbed after migration!")
        print("[PASS] 26. Seamless Legacy Plaintext -> Vault Key Auto-Migration")

        // 27. v5.0.0 UserMemoryStore CRUD, Smart Deduplication, Toggle & Atomic Disk Reload
        let memUrl = URL(fileURLWithPath: NSTemporaryDirectory()).appendingPathComponent("omnilive_mem_verify_\(UUID().uuidString).json")
        defer { try? FileManager.default.removeItem(at: memUrl) }
        let memStore = UserMemoryStore(fileURL: memUrl)
        let saved1 = memStore.saveMemory(category: "控机规则", content: "清后台永远保留微信和支付宝")
        precondition(saved1?.category == "app_rule")
        let saved2 = memStore.saveMemory(category: "preference", content: "默认用高德地图导航")
        precondition(memStore.items.count == 2)
        // Smart dedup merges superset in place
        memStore.saveMemory(category: "app_rule", content: "清后台永远保留微信和支付宝以及钉钉")
        precondition(memStore.items.count == 2)
        let memReloaded = UserMemoryStore(fileURL: memUrl)
        precondition(memReloaded.items.count == 2 && memReloaded.enabledItems.contains { $0.content.contains("钉钉") })
        memReloaded.toggleEnabled(id: saved2!.id)
        precondition(memReloaded.enabledItems.count == 1)
        precondition(memReloaded.forgetByKeyword("微信") == 1 && memReloaded.items.count == 1)
        print("[PASS] 27. UserMemoryStore CRUD, Dedup, Toggle & Atomic Reload")

        // 28. v5.0.0 UserMemoryStore Prompt Digest Budget Cap
        let capUrl = URL(fileURLWithPath: NSTemporaryDirectory()).appendingPathComponent("omnilive_cap_\(UUID().uuidString).json")
        defer { try? FileManager.default.removeItem(at: capUrl) }
        let capStore = UserMemoryStore(fileURL: capUrl)
        for i in 1...18 {
            capStore.saveMemory(category: "habit", content: "长期记忆预算压力测试条目 #\(i)：验证注入长度绝不超限")
        }
        let digest = capStore.buildPromptDigest(maxChars: 300)
        precondition(digest.hasPrefix("用户长期记忆") && digest.count <= 300)
        print("[PASS] 28. UserMemoryStore Prompt Digest Character Budget")

        // 29. v5.0.0 Session Continuation Digest Builder
        let contDigest = UserMemoryStore.buildContinuationDigest(from: s1, maxChars: 500)
        precondition(contDigest.contains("上一次会话延续上下文") && contDigest.contains("帮我打开微信") && contDigest.contains("微信已打开"))
        precondition(!contDigest.contains("打开应用：微信"), "Action rows must be excluded from conversational continuation digest")
        print("[PASS] 29. Session Continuation Digest Builder")

        // 30. v5.0.0 Cross-Provider Tool Parity (OpenAI / Gemini / MOSS expose all 14 tools)
        let oaiFull = IosPhoneToolCatalog.openAiToolsJson(includePhoneTools: true)
        let gemFull = IosPhoneToolCatalog.geminiToolsJson(includePhoneTools: true)
        let gemFullDecls = (gemFull.first?["functionDeclarations"] as? [[String: Any]]) ?? []
        precondition(oaiFull.count == 14 && gemFullDecls.count == 14)
        print("[PASS] 30. v5.0.0 Full Cross-Provider Tool Parity (14/14)")

        print("ALL 30 SWIFT CORE VERIFICATION TESTS PASSED!")
    }
}
