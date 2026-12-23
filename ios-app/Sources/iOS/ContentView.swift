#if os(iOS)
import PhotosUI
import SwiftUI
import UIKit

public struct ContentView: View {
    @StateObject private var vm = LiveCallViewModel()
    @State private var showProviders = false
    @State private var showHistory = false
    @State private var showSettings = false
    @State private var showPhoneControl = false
    @State private var showVoicePicker = false
    @State private var showDebug = false
    @State private var showSetupWizard = false
    @State private var editingPreset: QuickPreset?
    @State private var showNewPresetSheet = false
    @State private var selectedPhotoItem: PhotosPickerItem?
    @State private var textDraft = ""

    public init() {}

    private var timerText: String {
        String(format: "%02d:%02d", vm.callDurationSec / 60, vm.callDurationSec % 60)
    }

    private var orbDimension: CGFloat {
        if vm.cameraEngine.isActive { return 88 }
        if vm.showingTranscriptStage { return 118 }
        return 168
    }

    public var body: some View {
        ZStack {
            backdropLayer
            if vm.cameraEngine.isActive {
                CameraPreviewView(session: vm.cameraEngine.session)
                    .ignoresSafeArea()
                    .overlay(Color.black.opacity(0.32).ignoresSafeArea())
            }

            VStack(spacing: 8) {
                topBar
                statusHeader
                if vm.cameraEngine.isActive { cameraHudBar }
                VoiceOrbView(
                    state: vm.orbState,
                    accentColor: Color(hex: vm.activeSpec.accentHex),
                    inputLevel: vm.audioEngine.inputLevel,
                    outputLevel: vm.audioEngine.outputLevel,
                    visionActive: vm.isVisionLive
                )
                .frame(width: orbDimension, height: orbDimension)
                .contentShape(Circle())
                .onTapGesture { vm.handleOrbTap() }
                .animation(.easeInOut(duration: 0.25), value: orbDimension)

                if vm.showingTranscriptStage || vm.cameraEngine.isActive {
                    transcriptStage
                } else {
                    quickLaunchpad
                }

                if vm.stageBoard.hasContent && vm.stageBoard.isVisible && vm.stageBoard.isMinimized {
                    Button { vm.reopenStageBoard() } label: {
                        Text("📋 白板：\(vm.stageBoard.title)（轻点继续展开）")
                            .font(.system(size: 12, weight: .semibold))
                            .foregroundColor(Color(hex: 0x7DD3FC))
                            .frame(maxWidth: .infinity)
                            .padding(.vertical, 8)
                            .background(Color(hex: 0x0C233A).opacity(0.92))
                            .cornerRadius(12)
                            .overlay(RoundedRectangle(cornerRadius: 12).stroke(Color(hex: 0x38BDF8).opacity(0.45), lineWidth: 1))
                            .padding(.horizontal, 14)
                    }
                }
                if !vm.bannerText.isEmpty { bannerView }
                if let req = vm.phoneController.pendingConfirm { confirmCard(req) }
                if let promptReq = vm.phoneController.pendingStagePrompt {
                    StagePromptCardView(request: promptReq) { choice in
                        vm.phoneController.resolveStagePrompt(choice: choice)
                    }
                }
                if vm.callState == "live" { liveExtraStrip }
                if vm.showTextComposer && vm.callState == "live" { textComposerBar }
                bottomDock
            }

            if !vm.toastText.isEmpty { toastOverlay }
        }
        .onChange(of: selectedPhotoItem) { newItem in
            guard let item = newItem else { return }
            selectedPhotoItem = nil
            Task {
                if let data = try? await item.loadTransferable(type: Data.self) {
                    let prompt = textDraft
                    textDraft = ""
                    vm.sendGalleryImageData(data, prompt: prompt)
                }
            }
        }
        .sheet(isPresented: $showProviders) { ProviderPickerSheet(vm: vm) }
        .sheet(isPresented: $showHistory) { HistorySheet(vm: vm) }
        .sheet(isPresented: $showSettings) { SettingsSheet(vm: vm) }
        .sheet(isPresented: $showPhoneControl) { PhoneControlSheet(vm: vm, configStore: vm.configStore) }
        .sheet(isPresented: $showVoicePicker) { LiveVoicePickerSheet(vm: vm) }
        .sheet(isPresented: $showDebug) { DebugLogsSheet(logs: vm.debugLogs) }
        .sheet(isPresented: $showNewPresetSheet) { PresetEditorSheet(store: vm.presetStore, editing: nil) }
        .sheet(item: $editingPreset) { preset in PresetEditorSheet(store: vm.presetStore, editing: preset) }
        .sheet(isPresented: $vm.showStageBoardSheet) {
            StageBoardSheet(
                state: vm.stageBoard,
                onCopyMarkdown: { md in
                    UIPasteboard.general.string = md
                    vm.showToast("已复制白板 Markdown")
                },
                onMinimize: { vm.minimizeStageBoard() },
                onClose: { vm.closeStageBoard() }
            )
        }
        .sheet(isPresented: $vm.showLassoSheet) {
            LassoAnnotateSheet(initialImage: vm.lassoInitialImage) { dataUrl, bounds, note in
                vm.sendLassoImage(dataUrl: dataUrl, bounds: bounds, note: note)
            }
        }
        .sheet(isPresented: $showSetupWizard) {
            SetupWizardSheet(vm: vm) { showSettings = true }
        }
        .onAppear {
            if !UserDefaults.standard.bool(forKey: "omnilive_setup_v3_seen") && !vm.activeSettings.isConfigured {
                showSetupWizard = true
            }
        }
    }

    private var backdropLayer: some View {
        ZStack {
            LinearGradient(
                colors: [Color(hex: 0x0C1631), Color(hex: 0x070B18), Color(hex: 0x05070F)],
                startPoint: .top,
                endPoint: .bottom
            ).ignoresSafeArea()
            RadialGradient(
                colors: [Color(hex: 0x38BDF8).opacity(0.18), Color(hex: 0x6366F1).opacity(0.08), .clear],
                center: UnitPoint(x: 0.5, y: 0.16),
                startRadius: 10,
                endRadius: 340
            ).ignoresSafeArea()
        }
    }

    private var statusHeader: some View {
        VStack(spacing: 4) {
            Text(vm.statusText)
                .font(.system(size: 12.5, weight: .medium))
                .foregroundColor(.white.opacity(0.94))
                .padding(.horizontal, 14)
                .padding(.vertical, 6)
                .background(Color(hex: 0x0F172A).opacity(0.84))
                .clipShape(Capsule())
                .overlay(Capsule().stroke(Color.white.opacity(0.14), lineWidth: 1))

            HStack(spacing: 8) {
                if vm.callState == "live" {
                    Text("\(timerText) · \(vm.audioEngine.routeLabel)")
                        .font(.system(size: 11, design: .monospaced))
                        .foregroundColor(Color(hex: 0x94A3B8))
                } else {
                    Text("v3.0 iOS 原生直连 · 离线白板 · 圈画提问 · 零内置密钥")
                        .font(.system(size: 11))
                        .foregroundColor(Color(hex: 0x94A3B8))
                }
                if !vm.activeVisionBadge.isEmpty {
                    Text(vm.activeVisionBadge)
                        .font(.system(size: 10.5, weight: .bold))
                        .foregroundColor(Color(hex: 0x6EE7B7))
                        .padding(.horizontal, 8)
                        .padding(.vertical, 2.5)
                        .background(Color(hex: 0x0B1120).opacity(0.88))
                        .clipShape(Capsule())
                        .overlay(Capsule().stroke(Color(hex: 0x10B981).opacity(0.55), lineWidth: 1))
                }
            }
        }
    }

    private var cameraHudBar: some View {
        HStack(spacing: 8) {
            if !vm.cameraEngine.usingFrontCamera {
                Button(vm.cameraEngine.isTorchOn ? "关补光" : "补光") { vm.cameraEngine.toggleTorch() }
                    .buttonStyle(OmniPillStyle(accent: vm.cameraEngine.isTorchOn ? Color(hex: 0xFDE047) : .white))
            }
            Button("翻转") { vm.cameraEngine.switchCamera() }.buttonStyle(OmniPillStyle())
            Button("高清特写") { vm.sendCameraSnapshot() }.buttonStyle(OmniPillStyle(accent: Color(hex: 0x7DD3FC)))
        }
    }

    private var topBar: some View {
        HStack(spacing: 7) {
            Button { showProviders = true } label: {
                HStack(spacing: 8) {
                    Circle().fill(Color(hex: vm.activeSpec.accentHex)).frame(width: 9, height: 9)
                    VStack(alignment: .leading, spacing: 1) {
                        Text(vm.activeSpec.name).font(.system(size: 13.5, weight: .semibold)).foregroundColor(.white)
                        Text(vm.activeSettings.model).font(.system(size: 10.5)).foregroundColor(Color(hex: 0x94A3B8)).lineLimit(1)
                    }
                    Image(systemName: "chevron.down").font(.system(size: 10.5)).foregroundColor(Color(hex: 0x94A3B8))
                }
                .padding(.horizontal, 11)
                .padding(.vertical, 6)
                .background(Color(hex: 0x111727).opacity(0.88))
                .clipShape(Capsule())
                .overlay(Capsule().stroke(Color.white.opacity(0.15), lineWidth: 1))
            }
            Spacer()
            topIconButton("checkmark.shield", color: Color(hex: 0x7DD3FC)) { showSetupWizard = true }
            topIconButton("clock.arrow.circlepath", color: .white) { showHistory = true }
            topIconButton("iphone.radiowaves.left.and.right", color: vm.configStore.phoneControlEnabled ? Color(hex: 0x6EE7B7) : .gray) { showPhoneControl = true }
            topIconButton("terminal", color: .white) { showDebug = true }
            topIconButton("gearshape", color: .white) { showSettings = true }
        }
        .padding(.horizontal, 14)
        .padding(.top, 8)
    }

    private func topIconButton(_ systemName: String, color: Color, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Image(systemName: systemName)
                .font(.system(size: 15))
                .foregroundColor(color)
                .frame(width: 36, height: 36)
                .background(Color(hex: 0x111727).opacity(0.88))
                .clipShape(Circle())
                .overlay(Circle().stroke(Color.white.opacity(0.14), lineWidth: 1))
        }
    }

    private var quickLaunchpad: some View {
        ScrollView {
            VStack(spacing: 10) {
                if !vm.activeSettings.isConfigured {
                    Button { showSettings = true } label: {
                        HStack(spacing: 6) {
                            Image(systemName: "key.fill")
                            Text("去设置填写 \(vm.activeSpec.name) API Key（仅保存在本机）")
                        }
                        .font(.system(size: 12.5, weight: .semibold))
                        .foregroundColor(Color(hex: 0x070911))
                        .padding(.horizontal, 16)
                        .padding(.vertical, 9)
                        .background(Color(hex: 0x38BDF8))
                        .clipShape(Capsule())
                    }
                } else {
                    HStack {
                        Text("快捷场景（长按卡片可编辑）")
                            .font(.system(size: 12, weight: .semibold))
                            .foregroundColor(Color(hex: 0xCBD5E1))
                        Spacer()
                        Button("+ 自定义") { showNewPresetSheet = true }
                            .font(.system(size: 11.5, weight: .semibold))
                            .foregroundColor(Color(hex: 0x7DD3FC))
                    }
                    .padding(.horizontal, 4)
                }

                LazyVGrid(columns: [GridItem(.flexible(), spacing: 10), GridItem(.flexible(), spacing: 10)], spacing: 10) {
                    ForEach(vm.presetStore.presets) { preset in
                        presetCard(preset)
                    }
                }
            }
            .padding(.horizontal, 14)
        }
        .frame(maxHeight: .infinity)
    }

    private func presetCard(_ preset: QuickPreset) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            Text("\(preset.emoji) \(preset.title)")
                .font(.system(size: 13.5, weight: .semibold))
                .foregroundColor(.white)
                .lineLimit(1)
            Text(preset.subtitle.isEmpty ? preset.promptText : preset.subtitle)
                .font(.system(size: 11))
                .foregroundColor(Color(hex: 0x94A3B8))
                .lineLimit(1)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(13)
        .background(
            LinearGradient(
                colors: [Color(hex: 0x1E293B).opacity(0.62), Color(hex: 0x0F172A).opacity(0.88)],
                startPoint: .topLeading,
                endPoint: .bottomTrailing
            )
        )
        .cornerRadius(16)
        .overlay(RoundedRectangle(cornerRadius: 16).stroke(Color(hex: 0x38BDF8).opacity(0.24), lineWidth: 1))
        .onTapGesture { vm.runPreset(preset) { showPhoneControl = true } }
        .onLongPressGesture { editingPreset = preset }
    }

    private var transcriptStage: some View {
        VStack(spacing: 4) {
            if vm.callState == "idle" && !vm.transcripts.isEmpty {
                HStack {
                    Button("← 返回快捷场景") { vm.returnToLaunchpad() }
                        .buttonStyle(OmniPillStyle(accent: Color(hex: 0xBAE6FD)))
                    Spacer()
                    Button("复制对话") { vm.copyCurrentTranscriptMarkdown() }
                        .buttonStyle(OmniPillStyle(accent: Color(hex: 0x6EE7B7)))
                }
                .padding(.horizontal, 14)
            }

            ScrollViewReader { proxy in
                ScrollView {
                    LazyVStack(spacing: 8) {
                        ForEach(vm.transcripts) { item in
                            transcriptRow(item).id(item.id)
                        }
                    }
                    .padding(.horizontal, 14)
                }
                .onChange(of: vm.transcripts.count) { _ in
                    if let last = vm.transcripts.last { proxy.scrollTo(last.id, anchor: .bottom) }
                }
            }
        }
    }

    private func transcriptRow(_ item: TranscriptItem) -> some View {
        HStack {
            if item.role == "user" { Spacer(minLength: 40) }
            VStack(alignment: .leading, spacing: 3) {
                Text(roleHeader(item))
                    .font(.system(size: 10.5, weight: .semibold))
                    .foregroundColor(roleColor(item))
                Text(item.text)
                    .font(.system(size: item.role == "action" ? 13 : 14.5))
                    .foregroundColor(.white)
                if item.role == "action" && !item.detail.isEmpty {
                    Text(item.detail)
                        .font(.system(size: 11))
                        .foregroundColor(Color(hex: 0x94A3B8))
                }
            }
            .padding(.horizontal, 13)
            .padding(.vertical, 9)
            .background(bubbleBackground(item))
            .cornerRadius(15)
            .overlay(RoundedRectangle(cornerRadius: 15).stroke(Color.white.opacity(0.1), lineWidth: 1))
            .opacity(item.isFinal ? 1.0 : 0.88)
            .onLongPressGesture {
                UIPasteboard.general.string = item.text
                vm.showToast("已复制消息")
            }
            if item.role != "user" { Spacer(minLength: 40) }
        }
    }

    private func roleHeader(_ item: TranscriptItem) -> String {
        switch item.role {
        case "user": return "我 · \(item.timeLabel)"
        case "action":
            let icon = item.status == "done" ? "✓ iPhone 操控" : (item.status == "running" ? "⏳ 正在执行" : "✕ 操控异常")
            return "\(icon) · \(item.timeLabel)"
        default:
            return item.isFinal ? "AI · \(item.timeLabel)" : "AI · 正在说..."
        }
    }

    private func roleColor(_ item: TranscriptItem) -> Color {
        guard item.role == "action" else { return Color(hex: 0x94A3B8) }
        if item.status == "done" { return Color(hex: 0x6EE7B7) }
        if item.status == "running" { return Color(hex: 0x7DD3FC) }
        return Color(hex: 0xFDA4AF)
    }

    private func bubbleBackground(_ item: TranscriptItem) -> Color {
        switch item.role {
        case "user": return Color(hex: 0x38BDF8).opacity(0.24)
        case "action": return Color(hex: 0x0B1A26).opacity(0.92)
        default: return Color(hex: 0x0F172A).opacity(0.86)
        }
    }

    private var bannerView: some View {
        Text(vm.bannerText)
            .font(.system(size: 12))
            .foregroundColor(Color(hex: 0xA7F3D0))
            .padding(.horizontal, 12)
            .padding(.vertical, 7)
            .background(Color(hex: 0x10B981).opacity(0.18))
            .cornerRadius(12)
            .padding(.horizontal, 14)
    }

    private var liveExtraStrip: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 8) {
                Button(vm.audioEngine.isBluetoothRoute ? "🎧 \(vm.audioEngine.routeLabel)" : "🔊 \(vm.audioEngine.routeLabel)") {
                    vm.audioEngine.toggleSpeakerBluetooth()
                }
                .buttonStyle(OmniPillStyle(accent: vm.audioEngine.isBluetoothRoute ? Color(hex: 0x34D399) : .white))

                AudioRoutePickerView()
                    .frame(width: 30, height: 30)
                    .background(Color(hex: 0x0F172A).opacity(0.85))
                    .clipShape(Circle())

                HStack(spacing: 4) {
                    BroadcastPickerButton().frame(width: 22, height: 22)
                    Text(vm.screenBroadcast.isSharing ? "共享中" : "共享屏幕")
                        .font(.system(size: 11.5, weight: .medium))
                        .foregroundColor(vm.screenBroadcast.isSharing ? Color(hex: 0x6EE7B7) : Color(hex: 0xBAE6FD))
                }
                .padding(.horizontal, 10)
                .padding(.vertical, 5)
                .background(Color(hex: 0x0F172A).opacity(0.85))
                .clipShape(Capsule())
                .overlay(Capsule().stroke((vm.screenBroadcast.isSharing ? Color(hex: 0x10B981) : Color.white).opacity(0.35), lineWidth: 1))

                Button("✏️ 圈画提问") { vm.openLassoSheet() }
                    .buttonStyle(OmniPillStyle(accent: Color(hex: 0x7DD3FC)))

                Button("📋 白板") { vm.reopenStageBoard() }
                    .buttonStyle(OmniPillStyle(accent: Color(hex: 0x6EE7B7)))

                PhotosPicker(selection: $selectedPhotoItem, matching: .images) {
                    Text("🖼️ 相册识图")
                        .font(.system(size: 11.5, weight: .medium))
                        .foregroundColor(Color(hex: 0xC4B5FD))
                        .padding(.horizontal, 11)
                        .padding(.vertical, 6)
                        .background(Color(hex: 0x0F172A).opacity(0.86))
                        .clipShape(Capsule())
                        .overlay(Capsule().stroke(Color.white.opacity(0.16), lineWidth: 1))
                }

                Button("🎙️ 换音色") { showVoicePicker = true }
                    .buttonStyle(OmniPillStyle(accent: Color(hex: 0xFDE68A)))

                Button("⛔ 急停") { vm.emergencyStop() }
                    .buttonStyle(OmniPillStyle(accent: Color(hex: 0xFDA4AF)))
            }
            .padding(.horizontal, 12)
        }
    }

    private var textComposerBar: some View {
        HStack(spacing: 8) {
            PhotosPicker(selection: $selectedPhotoItem, matching: .images) {
                Image(systemName: "photo.on.rectangle.angled")
                    .foregroundColor(Color(hex: 0x7DD3FC))
                    .padding(.leading, 8)
            }
            TextField("输入文字发给 AI，或点左侧相册发图...", text: $textDraft)
                .textFieldStyle(.plain)
                .foregroundColor(.white)
                .padding(.horizontal, 8)
                .padding(.vertical, 9)
            Button("发送") {
                let t = textDraft
                textDraft = ""
                vm.sendText(t)
            }
            .font(.system(size: 13, weight: .semibold))
            .foregroundColor(Color(hex: 0x070911))
            .padding(.horizontal, 14)
            .padding(.vertical, 8)
            .background(Color(hex: 0x38BDF8))
            .clipShape(Capsule())
        }
        .padding(4)
        .background(Color(hex: 0x0F172A).opacity(0.92))
        .clipShape(Capsule())
        .overlay(Capsule().stroke(Color.white.opacity(0.16), lineWidth: 1))
        .padding(.horizontal, 14)
    }

    private func confirmCard(_ req: PhoneConfirmRequest) -> some View {
        VStack(alignment: .leading, spacing: 6) {
            Text("iPhone 操控确认请求").font(.system(size: 11, weight: .bold)).foregroundColor(Color(hex: 0xFDE68A))
            Text(req.summary).font(.system(size: 14, weight: .semibold)).foregroundColor(.white)
            Text(req.argsSummary).font(.system(size: 11, design: .monospaced)).foregroundColor(.gray).lineLimit(2)
            HStack(spacing: 10) {
                Button("拒绝") { vm.phoneController.resolveConfirmation(approved: false) }
                    .frame(maxWidth: .infinity).padding(.vertical, 9)
                    .background(Color(hex: 0xF43F5E).opacity(0.22)).foregroundColor(Color(hex: 0xFDA4AF)).cornerRadius(12)
                Button("允许执行") { vm.phoneController.resolveConfirmation(approved: true) }
                    .frame(maxWidth: .infinity).padding(.vertical, 9)
                    .background(Color(hex: 0x10B981)).foregroundColor(Color(hex: 0x04130B)).font(.system(size: 13.5, weight: .bold)).cornerRadius(12)
            }.padding(.top, 4)
        }
        .padding(14)
        .background(Color(hex: 0x0F172A).opacity(0.96))
        .cornerRadius(18)
        .overlay(RoundedRectangle(cornerRadius: 18).stroke(Color.orange.opacity(0.55), lineWidth: 1))
        .padding(.horizontal, 14)
    }

    private var bottomDock: some View {
        let isLive = vm.callState == "live"
        let isIdle = vm.callState == "idle"
        return HStack(spacing: 10) {
            dockButton(icon: vm.audioEngine.isMuted ? "mic.slash.fill" : "mic.fill", label: vm.audioEngine.isMuted ? "已静音" : "麦克风", active: !vm.audioEngine.isMuted && isLive, enabled: isLive) {
                vm.toggleMic()
            }
            dockButton(icon: "video.fill", label: vm.cameraEngine.isActive ? "关镜头" : "实时视觉", active: vm.cameraEngine.isActive, enabled: isLive) {
                vm.toggleCamera()
            }
            Button { if isIdle { vm.startCall() } else { vm.hangUp() } } label: {
                VStack(spacing: 2) {
                    Image(systemName: isIdle ? "phone.fill" : "phone.down.fill").font(.system(size: 21, weight: .bold))
                    Text(isIdle ? "通话" : "挂断").font(.system(size: 10.5, weight: .bold))
                }
                .foregroundColor(isIdle ? Color(hex: 0x04130B) : .white)
                .frame(width: 70, height: 70)
                .background(
                    LinearGradient(
                        colors: isIdle ? [Color(hex: 0x22C55E), Color(hex: 0x10B981)] : [Color(hex: 0xF43F5E), Color(hex: 0xE11D48)],
                        startPoint: .topLeading,
                        endPoint: .bottomTrailing
                    )
                )
                .clipShape(Circle())
                .shadow(color: (isIdle ? Color(hex: 0x10B981) : Color(hex: 0xF43F5E)).opacity(0.5), radius: 14)
            }
            dockButton(icon: "stop.fill", label: "打断", active: false, enabled: isLive) { vm.manualInterrupt() }
            dockButton(icon: "keyboard", label: "键盘", active: vm.showTextComposer && isLive, enabled: isLive) { vm.showTextComposer.toggle() }
        }
        .padding(.horizontal, 16)
        .padding(.bottom, 14)
        .padding(.top, 4)
    }

    private func dockButton(icon: String, label: String, active: Bool, enabled: Bool, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            VStack(spacing: 4) {
                Image(systemName: icon).font(.system(size: 18))
                Text(label).font(.system(size: 10.5))
            }
            .foregroundColor(active ? Color(hex: 0x7DD3FC) : .white)
            .frame(maxWidth: .infinity).frame(height: 56)
            .background(active ? Color(hex: 0x38BDF8).opacity(0.24) : Color(hex: 0x111727).opacity(0.88))
            .cornerRadius(17)
            .overlay(RoundedRectangle(cornerRadius: 17).stroke((active ? Color(hex: 0x38BDF8) : Color.white).opacity(active ? 0.55 : 0.14), lineWidth: 1))
        }
        .disabled(!enabled)
        .opacity(enabled ? 1.0 : 0.40)
    }

    private var toastOverlay: some View {
        VStack {
            Text(vm.toastText)
                .font(.system(size: 13))
                .foregroundColor(.white)
                .padding(.horizontal, 16)
                .padding(.vertical, 9)
                .background(Color(hex: 0x0F172A).opacity(0.95))
                .clipShape(Capsule())
                .overlay(Capsule().stroke(Color(hex: 0x38BDF8).opacity(0.6), lineWidth: 1))
                .padding(.top, 64)
            Spacer()
        }
    }
}

struct OmniPillStyle: ButtonStyle {
    var accent: Color = .white
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .font(.system(size: 11.5, weight: .medium))
            .foregroundColor(accent)
            .padding(.horizontal, 11)
            .padding(.vertical, 6)
            .background(Color(hex: 0x0F172A).opacity(0.86))
            .clipShape(Capsule())
            .overlay(Capsule().stroke(Color.white.opacity(0.16), lineWidth: 1))
            .scaleEffect(configuration.isPressed ? 0.96 : 1)
    }
}
#endif
