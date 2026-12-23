#if os(iOS)
import AVFoundation
import SwiftUI

/// Interactive AI Decision Prompt Card (StagePrompts) supporting both touch & spoken selection.
public struct StagePromptCardView: View {
    public let request: StagePromptRequest
    public let onSelect: (String?) -> Void

    public var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack {
                Text("✦ AI 交互决策卡")
                    .font(.caption.bold())
                    .foregroundColor(.cyan)
                Spacer()
                if request.allowVoice {
                    Text("🎙️ 可口头选")
                        .font(.caption2.bold())
                        .foregroundColor(.mint)
                }
            }
            Text(request.title)
                .font(.subheadline.bold())
                .foregroundColor(.white)
            if !request.message.isEmpty {
                Text(request.message)
                    .font(.caption)
                    .foregroundColor(.white.opacity(0.75))
            }
            VStack(spacing: 8) {
                ForEach(Array(request.options.enumerated()), id: \.offset) { idx, opt in
                    Button {
                        UIImpactFeedbackGenerator(style: .light).impactOccurred()
                        onSelect(opt)
                    } label: {
                        HStack {
                            Text("\(idx + 1).  \(opt)")
                                .font(.subheadline)
                                .foregroundColor(.white)
                            Spacer()
                            Image(systemName: "chevron.right")
                                .font(.caption2)
                                .foregroundColor(.cyan.opacity(0.7))
                        }
                        .padding(.horizontal, 14)
                        .padding(.vertical, 11)
                        .background(Color(red: 0.086, green: 0.137, blue: 0.231), in: RoundedRectangle(cornerRadius: 12))
                        .overlay(RoundedRectangle(cornerRadius: 12).stroke(Color.white.opacity(0.14), lineWidth: 1))
                    }
                }
            }
            Button {
                onSelect(nil)
            } label: {
                Text("取消 / 不选择")
                    .font(.caption.bold())
                    .foregroundColor(.pink)
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 9)
                    .background(Color.pink.opacity(0.16), in: RoundedRectangle(cornerRadius: 10))
            }
        }
        .padding(14)
        .background(Color(red: 0.055, green: 0.09, blue: 0.17), in: RoundedRectangle(cornerRadius: 18))
        .overlay(RoundedRectangle(cornerRadius: 18).stroke(Color.cyan.opacity(0.45), lineWidth: 1.2))
        .padding(.horizontal, 14)
    }
}

/// Mossdive-inspired First-Run / 1-Tap iOS Readiness Checklist Wizard:
/// 1. Active Live Model API Key & live connectivity probe
/// 2. Microphone permission
/// 3. Camera permission (real-time H.264 vision + Circle-to-Ask)
public struct SetupWizardSheet: View {
    @ObservedObject public var vm: LiveCallViewModel
    public let onOpenSettings: () -> Void
    @Environment(\.dismiss) private var dismiss

    @State private var probeText: String = ""
    @State private var probeOk: Bool = false
    @State private var testing: Bool = false
    @State private var micGranted: Bool = false
    @State private var camGranted: Bool = false

    public var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 14) {
                    Text("完成以下 3 项检查，即可畅享全双工蓝牙通话、离线 AI 交互白板、圈画提问与实时镜头理解。")
                        .font(.caption)
                        .foregroundColor(.white.opacity(0.72))

                    readinessCard(
                        title: "1. \(vm.activeSpec.name) API 密钥与连通性",
                        subtitle: vm.activeSettings.isConfigured
                            ? "已配置本机密钥（零云端留存），点击右侧可实时测速并同步音色。"
                            : "尚未填写 API Key，请前往设置页填入你的模型密钥。",
                        ready: vm.activeSettings.isConfigured,
                        actionTitle: vm.activeSettings.isConfigured ? (testing ? "测速中..." : "一键测速") : "去填 Key"
                    ) {
                        if !vm.activeSettings.isConfigured {
                            dismiss()
                            onOpenSettings()
                        } else {
                            testing = true
                            probeText = "正在测试 \(vm.activeSpec.name)..."
                            Task {
                                let res = await ConnectionTester.test(vm.activeSettings)
                                await MainActor.run {
                                    testing = false
                                    probeOk = res.ok
                                    probeText = res.ok ? "✓ \(res.summary)" : "✕ \(res.summary)"
                                    if let voices = res.voices { vm.mossVoices = voices }
                                }
                            }
                        }
                    }
                    if !probeText.isEmpty {
                        Text(probeText)
                            .font(.caption)
                            .foregroundColor(probeOk ? .mint : .pink)
                            .padding(.horizontal, 8)
                    }

                    readinessCard(
                        title: "2. 麦克风权限（全双工语音 & 打断）",
                        subtitle: micGranted ? "已授予麦克风权限，支持 AirPods 与外放随时插话。" : "需要麦克风权限听取你的实时语音。",
                        ready: micGranted,
                        actionTitle: micGranted ? "已就绪" : "立即授权"
                    ) {
                        AVAudioSession.sharedInstance().requestRecordPermission { ok in
                            DispatchQueue.main.async { micGranted = ok }
                        }
                    }

                    readinessCard(
                        title: "3. 摄像头权限（实时 H.264 视觉 & 圈画提问）",
                        subtitle: camGranted ? "已授予摄像头权限，可直接开启镜头问答与圈画标注。" : "授予后可实时推流摄像头画面或定格圈画提问。",
                        ready: camGranted,
                        actionTitle: camGranted ? "已就绪" : "立即授权"
                    ) {
                        AVCaptureDevice.requestAccess(for: .video) { ok in
                            DispatchQueue.main.async { camGranted = ok }
                        }
                    }

                    Button {
                        UserDefaults.standard.set(true, forKey: "omnilive_setup_v3_seen")
                        dismiss()
                    } label: {
                        Text((vm.activeSettings.isConfigured && micGranted) ? "✨ 准备就绪 · 开始使用" : "完成并进入主界面")
                            .font(.headline)
                            .foregroundColor(.black)
                            .frame(maxWidth: .infinity)
                            .padding(.vertical, 14)
                            .background((vm.activeSettings.isConfigured && micGranted) ? Color.mint : Color.cyan, in: RoundedRectangle(cornerRadius: 16))
                    }
                    .padding(.top, 8)
                }
                .padding(18)
            }
            .background(Color(red: 0.035, green: 0.05, blue: 0.1).ignoresSafeArea())
            .navigationTitle("✦ OmniLive v3.0 就绪向导")
            .navigationBarTitleDisplayMode(.inline)
            .onAppear { refreshPermissions() }
        }
        .preferredColorScheme(.dark)
    }

    private func refreshPermissions() {
        micGranted = AVAudioSession.sharedInstance().recordPermission == .granted
        camGranted = AVCaptureDevice.authorizationStatus(for: .video) == .authorized
    }

    @ViewBuilder
    private func readinessCard(title: String, subtitle: String, ready: Bool, actionTitle: String, action: @escaping () -> Void) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack {
                Image(systemName: ready ? "checkmark.circle.fill" : "circle")
                    .foregroundColor(ready ? .mint : .yellow)
                Text(title)
                    .font(.subheadline.bold())
                    .foregroundColor(.white)
                Spacer()
                Button(actionTitle, action: action)
                    .font(.caption.bold())
                    .padding(.horizontal, 12)
                    .padding(.vertical, 6)
                    .background(ready ? Color.mint.opacity(0.18) : Color.cyan, in: Capsule())
                    .foregroundColor(ready ? .mint : .black)
            }
            Text(subtitle)
                .font(.caption)
                .foregroundColor(.white.opacity(0.68))
                .padding(.leading, 26)
        }
        .padding(14)
        .background(Color(red: 0.07, green: 0.105, blue: 0.19), in: RoundedRectangle(cornerRadius: 16))
        .overlay(RoundedRectangle(cornerRadius: 16).stroke(ready ? Color.mint.opacity(0.5) : Color.white.opacity(0.12), lineWidth: 1))
    }
}
#endif
