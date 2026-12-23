#if os(iOS)
import AVFoundation
import SwiftUI

/// Obsidian Titanium Interactive AI Decision Card (v3.1.0).
public struct StagePromptCardView: View {
    public let request: StagePromptRequest
    public let onSelect: (String?) -> Void

    public var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack {
                Text("STAGE DECISION · AI 交互决策")
                    .font(.system(size: 10, weight: .bold))
                    .tracking(1.1)
                    .foregroundColor(OmniTheme.goldChampagne)
                Spacer()
                if request.allowVoice {
                    Label("可口头选", systemImage: "waveform")
                        .font(.caption2.bold())
                        .foregroundColor(OmniTheme.emerald)
                }
            }
            Text(request.title)
                .font(.subheadline.bold())
                .foregroundColor(OmniTheme.textPlatinum)
            if !request.message.isEmpty {
                Text(request.message)
                    .font(.caption)
                    .foregroundColor(OmniTheme.textMuted)
            }
            VStack(spacing: 8) {
                ForEach(Array(request.options.enumerated()), id: \.offset) { idx, opt in
                    Button {
                        UIImpactFeedbackGenerator(style: .light).impactOccurred()
                        onSelect(opt)
                    } label: {
                        HStack(spacing: 10) {
                            Text(String(format: "%02d", idx + 1))
                                .font(.system(size: 10.5, weight: .bold, design: .monospaced))
                                .foregroundColor(OmniTheme.goldChampagne)
                                .padding(.horizontal, 7)
                                .padding(.vertical, 4)
                                .background(OmniTheme.goldChampagne.opacity(0.14), in: RoundedRectangle(cornerRadius: 8))
                            Text(opt)
                                .font(.subheadline.bold())
                                .foregroundColor(OmniTheme.textPlatinum)
                            Spacer()
                            Image(systemName: "arrow.right")
                                .font(.caption2)
                                .foregroundColor(OmniTheme.textMuted)
                        }
                        .padding(.horizontal, 12)
                        .padding(.vertical, 11)
                        .background(OmniTheme.surfaceElevated.opacity(0.9), in: RoundedRectangle(cornerRadius: 14))
                        .overlay(RoundedRectangle(cornerRadius: 14).stroke(OmniTheme.borderHairline, lineWidth: 1))
                    }
                }
            }
            Button {
                onSelect(nil)
            } label: {
                Text("取消 / 暂不选择")
                    .font(.caption.bold())
                    .foregroundColor(OmniTheme.crimson)
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 9.5)
                    .background(OmniTheme.crimson.opacity(0.15), in: RoundedRectangle(cornerRadius: 12))
            }
        }
        .padding(14)
        .background(OmniTheme.obsidianCardGradient, in: RoundedRectangle(cornerRadius: 18, style: .continuous))
        .overlay(RoundedRectangle(cornerRadius: 18, style: .continuous).stroke(OmniTheme.borderGold, lineWidth: 1))
        .padding(.horizontal, 14)
    }
}

/// Obsidian Titanium 3-Step iOS Readiness Checklist Wizard (v3.1.0).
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
                    Text("SYSTEM READINESS · v3.1")
                        .font(.system(size: 10.5, weight: .bold))
                        .tracking(1.5)
                        .foregroundColor(OmniTheme.goldChampagne)
                    Text("完成以下 3 项核心配置，即可全开全双工蓝牙通话、离线 AI 交互白板、圈画提问与实时 H.264 镜头理解。")
                        .font(.caption)
                        .foregroundColor(OmniTheme.textMuted)

                    readinessCard(
                        symbol: "sparkles",
                        title: "1. \(vm.activeSpec.name) 密钥与连通性",
                        subtitle: vm.activeSettings.isConfigured
                            ? "已配置本机密钥（零云端留存），点击右侧实时测速同步音色。"
                            : "尚未填写 API Key，请前往设置填入你的模型密钥。",
                        ready: vm.activeSettings.isConfigured,
                        actionTitle: vm.activeSettings.isConfigured ? (testing ? "测速中..." : "一键测速") : "去配置"
                    ) {
                        if !vm.activeSettings.isConfigured {
                            dismiss()
                            onOpenSettings()
                        } else {
                            testing = true
                            probeText = "正在探测 \(vm.activeSpec.name) 延迟与音色..."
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
                            .foregroundColor(probeOk ? OmniTheme.emerald : OmniTheme.crimson)
                            .padding(.horizontal, 8)
                    }

                    readinessCard(
                        symbol: "mic.fill",
                        title: "2. 麦克风权限（全双工语音 & 打断）",
                        subtitle: micGranted ? "已授权，支持 AirPods 与外放随时插话。" : "需要麦克风权限听取你的实时语音。",
                        ready: micGranted,
                        actionTitle: micGranted ? "已就绪" : "立即授权"
                    ) {
                        AVAudioSession.sharedInstance().requestRecordPermission { ok in
                            DispatchQueue.main.async { micGranted = ok }
                        }
                    }

                    readinessCard(
                        symbol: "video.fill",
                        title: "3. 摄像头权限（实时 H.264 视觉 & 圈画）",
                        subtitle: camGranted ? "已授权，可直接开启镜头问答与圈画标注。" : "授予后可实时推流摄像头画面或定格圈画提问。",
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
                        Text((vm.activeSettings.isConfigured && micGranted) ? "全部核心已就绪 · 进入 OmniLive" : "完成并进入主界面")
                            .font(.subheadline.bold())
                            .foregroundColor(OmniTheme.bgObsidian)
                            .frame(maxWidth: .infinity)
                            .padding(.vertical, 14)
                            .background(
                                (vm.activeSettings.isConfigured && micGranted)
                                    ? AnyShapeStyle(LinearGradient(colors: [OmniTheme.emerald, Color(hex: 0x059669)], startPoint: .topLeading, endPoint: .bottomTrailing))
                                    : AnyShapeStyle(OmniTheme.goldGradient),
                                in: RoundedRectangle(cornerRadius: 16, style: .continuous)
                            )
                    }
                    .padding(.top, 8)
                }
                .padding(18)
            }
            .background(OmniTheme.bgObsidian.ignoresSafeArea())
            .navigationTitle("OmniLive 环境就绪检查")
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
    private func readinessCard(symbol: String, title: String, subtitle: String, ready: Bool, actionTitle: String, action: @escaping () -> Void) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack(spacing: 10) {
                OmniIconSquircle(symbol: symbol, accent: ready ? OmniTheme.emerald : OmniTheme.goldChampagne, size: 30)
                Text(title)
                    .font(.subheadline.bold())
                    .foregroundColor(OmniTheme.textPlatinum)
                Spacer()
                Button(actionTitle, action: action)
                    .font(.caption.bold())
                    .padding(.horizontal, 12)
                    .padding(.vertical, 6)
                    .background(
                        ready ? AnyShapeStyle(OmniTheme.emerald.opacity(0.18)) : AnyShapeStyle(OmniTheme.goldGradient),
                        in: Capsule()
                    )
                    .foregroundColor(ready ? OmniTheme.emerald : OmniTheme.bgObsidian)
            }
            Text(subtitle)
                .font(.caption)
                .foregroundColor(OmniTheme.textMuted)
                .padding(.leading, 40)
        }
        .padding(14)
        .background(OmniTheme.obsidianCardGradient, in: RoundedRectangle(cornerRadius: 18, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: 18, style: .continuous)
                .stroke(ready ? OmniTheme.emerald.opacity(0.45) : OmniTheme.borderHairline, lineWidth: 1)
        )
    }
}
#endif
