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
        let store = AppConfigStore(defaults: ud)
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

        print("ALL 10 SWIFT CORE VERIFICATION TESTS PASSED!")
    }
}
