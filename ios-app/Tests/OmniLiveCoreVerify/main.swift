import Foundation
import OmniLiveCore

@main
struct OmniLiveCoreVerify {
    static func main() {
        // 1. MOSS endpoint resolution & zero hardcoded keys
        let eps = ProviderCatalog.resolveMossEndpoints("https://platform.moss.cn/")
        precondition(eps.apiBaseUrl == "https://api.mosi.cn", "Expected api.mosi.cn")
        precondition(eps.wsUrl == "wss://api.mosi.cn/v1/realtime", "Expected wss://api.mosi.cn/v1/realtime")
        for spec in ProviderCatalog.specs {
            let def = ProviderCatalog.defaultSettings(for: spec.id)
            precondition(def.apiKey.isEmpty, "Hardcoded key found for \(spec.id)")
            precondition(!def.isConfigured, "Default settings should not be configured")
        }
        print("[PASS] ProviderCatalog & Zero-Key Audit")

        // 2. PCM16 resampler 16k <-> 24k
        let pcm16k = Data(count: 640)
        let up24k = PcmResampler.resampleMonoPcm16(pcm16k, from: 16000, to: 24000)
        precondition(up24k.count == 960, "Expected 960 bytes at 24kHz")
        let back16k = PcmResampler.resampleMonoPcm16(up24k, from: 24000, to: 16000)
        precondition(back16k.count == 640, "Expected 640 bytes back at 16kHz")
        print("[PASS] PcmResampler 16kHz <-> 24kHz")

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
        print("[PASS] IosPhoneToolCatalog & MOSS Tool Schema Invariants")

        // 4. Doubao v3 binary framing roundtrip
        let payload = Data("{\"hello\":\"ios\"}".utf8)
        let encoded = DoubaoFrameCodec.encodeFrame(messageType: 1, eventId: 100, payload: payload, sessionId: "sid-ios")
        let decoded = DoubaoFrameCodec.decodeFrame(encoded)
        precondition(decoded?.messageType == 1 && decoded?.eventId == 100 && decoded?.payload == payload)
        print("[PASS] DoubaoFrameCodec v3 Binary Roundtrip")

        print("ALL 4 SWIFT CORE VERIFICATION TESTS PASSED!")
    }
}
