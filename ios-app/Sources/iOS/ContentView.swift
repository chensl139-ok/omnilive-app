#if os(iOS)
import PhotosUI
import SwiftUI
import UIKit

/// Obsidian Titanium & Liquid Aurora Flagship Main View (OmniLive iOS v3.1.0).
public struct ContentView: View {
    @StateObject private var vm = LiveCallViewModel()
    @State private var showProviders = false
    @State private var showHistory = false
    @State private var showMemory = false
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
        if vm.cameraEngine.isActive { return 86 }
        if vm.showingTranscriptStage { return 114 }
        return 168
    }

    public var body: some View {
        ZStack {
            backdropLayer
            if vm.cameraEngine.isActive {
                CameraPreviewView(session: vm.cameraEngine.session)
                    .ignoresSafeArea()
                    .overlay(OmniTheme.bgObsidian.opacity(0.36).ignoresSafeArea())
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
                .animation(.spring(response: 0.46, dampingFraction: 0.84), value: orbDimension)

                if vm.showingTranscriptStage || vm.cameraEngine.isActive {
                    transcriptStage
                } else {
                    quickLaunchpad
                }

                if vm.stageBoard.hasContent && vm.stageBoard.isVisible && vm.stageBoard.isMinimized {
                    Button { vm.reopenStageBoard() } label: {
                        HStack(spacing: 6) {
                            Image(systemName: "rectangle.on.rectangle.angled")
                                .font(.system(size: 12, weight: .bold))
                            Text("白板：\(vm.stageBoard.title)（轻点继续展开）")
                                .font(.system(size: 12, weight: .semibold))
                                .lineLimit(1)
                        }
                        .foregroundColor(OmniTheme.goldChampagne)
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 8.5)
                        .background(OmniTheme.surfaceGlass.opacity(0.95))
                        .clipShape(Capsule())
                        .overlay(Capsule().stroke(OmniTheme.borderGold, lineWidth: 1))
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
                floatingBottomDock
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
        .sheet(isPresented: $showMemory) { MemorySheet(vm: vm) }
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

    private var ambientTint: Color {
        if vm.isVisionLive { return OmniTheme.auroraTeal }
        switch vm.orbState {
        case "listening": return OmniTheme.emerald
        case "thinking": return OmniTheme.violet
        case "speaking": return OmniTheme.sapphire
        case "connecting": return OmniTheme.goldChampagne
        default: return OmniTheme.sapphire
        }
    }

    private var backdropLayer: some View {
        ZStack {
            LinearGradient(
                colors: [Color(hex: 0x080D1B), Color(hex: 0x050812), Color(hex: 0x03050B)],
                startPoint: .top,
                endPoint: .bottom
            ).ignoresSafeArea()
            RadialGradient(
                colors: [ambientTint.opacity(vm.callState == "live" ? 0.20 : 0.14), Color.indigo.opacity(0.06), .clear],
                center: UnitPoint(x: 0.5, y: 0.18),
                startRadius: 10,
                endRadius: 360
            )
            .ignoresSafeArea()
            .animation(.easeInOut(duration: 0.6), value: vm.orbState)
            RadialGradient(
                colors: [OmniTheme.violet.opacity(0.09), .clear],
                center: UnitPoint(x: 0.82, y: 0.28),
                startRadius: 5,
                endRadius: 260
            ).ignoresSafeArea()
        }
    }

    private var statusHeader: some View {
        VStack(spacing: 4) {
            Text(vm.callState == "idle" ? "轻点极光球，或直接说出指令" : vm.statusText)
                .font(.system(size: 12.5, weight: .medium))
                .foregroundColor(vm.callState == "idle" ? OmniTheme.textMuted : OmniTheme.textPlatinum)
                .lineLimit(1)

            if vm.callState == "live" {
                HStack(spacing: 8) {
                    Text("\(timerText) · \(vm.audioEngine.routeLabel)")
                        .font(.system(size: 10.5, design: .monospaced))
                        .foregroundColor(OmniTheme.textDim)
                    if !vm.activeVisionBadge.isEmpty {
                        Text(vm.activeVisionBadge)
                            .font(.system(size: 10, weight: .bold))
                            .foregroundColor(OmniTheme.emerald)
                            .padding(.horizontal, 9)
                            .padding(.vertical, 2)
                            .background(OmniTheme.surfaceGlass.opacity(0.92))
                            .clipShape(Capsule())
                            .overlay(Capsule().stroke(OmniTheme.emerald.opacity(0.55), lineWidth: 1))
                    }
                }
            }
        }
    }

    private var cameraHudBar: some View {
        HStack(spacing: 8) {
            if !vm.cameraEngine.usingFrontCamera {
                Button(vm.cameraEngine.isTorchOn ? "关补光" : "补光") { vm.cameraEngine.toggleTorch() }
                    .buttonStyle(OmniPillStyle(accent: vm.cameraEngine.isTorchOn ? OmniTheme.goldChampagne : OmniTheme.textPlatinum))
            }
            Button("翻转") { vm.cameraEngine.switchCamera() }.buttonStyle(OmniPillStyle())
            Button("高清特写") { vm.sendCameraSnapshot() }.buttonStyle(OmniPillStyle(accent: OmniTheme.goldChampagne))
        }
    }

    private var topBar: some View {
        HStack(spacing: 8) {
            Button { showProviders = true } label: {
                HStack(spacing: 8) {
                    Circle().fill(Color(hex: vm.activeSpec.accentHex)).frame(width: 7, height: 7)
                    VStack(alignment: .leading, spacing: 1) {
                        Text(vm.activeSpec.name).font(.system(size: 12.5, weight: .bold)).foregroundColor(OmniTheme.textPlatinum)
                        Text(vm.activeSettings.model).font(.system(size: 9, weight: .medium)).foregroundColor(OmniTheme.goldChampagne).lineLimit(1)
                    }
                    Image(systemName: "chevron.down").font(.system(size: 10, weight: .semibold)).foregroundColor(OmniTheme.textMuted)
                }
                .padding(.horizontal, 12)
                .padding(.vertical, 6)
                .background(OmniTheme.surfaceGlass.opacity(0.92))
                .clipShape(Capsule())
                .overlay(Capsule().stroke(OmniTheme.borderHairline, lineWidth: 1))
            }
            Spacer()
            topIconButton("iphone.radiowaves.left.and.right", color: vm.configStore.phoneControlEnabled ? OmniTheme.emerald : OmniTheme.textMuted) { showPhoneControl = true }
            Menu {
                Button { showSettings = true } label: { Label("模型与密钥设置", systemImage: "gearshape") }
                Button { showMemory = true } label: { Label("我的长期记忆", systemImage: "brain.head.profile") }
                Button { showSetupWizard = true } label: { Label("环境就绪检查", systemImage: "checkmark.shield") }
                Button { showHistory = true } label: { Label("会话历史记录", systemImage: "clock.arrow.circlepath") }
                Button { showDebug = true } label: { Label("实时协议日志", systemImage: "terminal") }
            } label: {
                Image(systemName: "gearshape")
                    .font(.system(size: 14.5, weight: .medium))
                    .foregroundColor(OmniTheme.textPlatinum)
                    .frame(width: 38, height: 38)
                    .background(OmniTheme.surfaceGlass.opacity(0.92))
                    .clipShape(Circle())
                    .overlay(Circle().stroke(OmniTheme.borderHairline, lineWidth: 1))
            }
        }
        .padding(.horizontal, 16)
        .padding(.top, 10)
    }

    private func topIconButton(_ systemName: String, color: Color, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Image(systemName: systemName)
                .font(.system(size: 14.5, weight: .medium))
                .foregroundColor(color)
                .frame(width: 36, height: 36)
                .background(OmniTheme.surfaceGlass.opacity(0.92))
                .clipShape(Circle())
                .overlay(Circle().stroke(OmniTheme.borderHairline, lineWidth: 1))
        }
    }

    private var quickLaunchpad: some View {
        VStack(spacing: 10) {
            Spacer(minLength: 4)
            if !vm.activeSettings.isConfigured {
                Button { showSettings = true } label: {
                    HStack(spacing: 7) {
                        Image(systemName: "key.fill")
                        Text("配置 \(vm.activeSpec.name) API Key（仅保存在本机）")
                    }
                    .font(.system(size: 12.5, weight: .bold))
                    .foregroundColor(OmniTheme.bgObsidian)
                    .padding(.horizontal, 18)
                    .padding(.vertical, 10)
                    .background(OmniTheme.goldGradient)
                    .clipShape(Capsule())
                }
            } else {
                HStack {
                    Text("快捷场景")
                        .font(.system(size: 11.5, weight: .bold))
                        .foregroundColor(OmniTheme.textDim)
                    Spacer()
                    Button("+ 自定义") { showNewPresetSheet = true }
                        .font(.system(size: 11.5, weight: .bold))
                        .foregroundColor(OmniTheme.goldChampagne)
                }
                .padding(.horizontal, 4)
            }

            LazyVGrid(columns: [GridItem(.flexible(), spacing: 10), GridItem(.flexible(), spacing: 10)], spacing: 10) {
                ForEach(vm.presetStore.presets.prefix(4)) { preset in
                    presetCard(preset)
                }
            }
        }
        .padding(.horizontal, 16)
        .padding(.bottom, 10)
        .frame(maxHeight: .infinity)
    }

    private func presetCard(_ preset: QuickPreset) -> some View {
        let visual = OmniTheme.visualSpec(for: preset)
        return VStack(alignment: .leading, spacing: 0) {
            OmniIconSquircle(symbol: visual.symbol, accent: visual.accent, size: 30)
            Text(preset.title)
                .font(.system(size: 13.5, weight: .bold))
                .foregroundColor(OmniTheme.textPlatinum)
                .lineLimit(1)
                .padding(.top, 10)
            Text(preset.subtitle.isEmpty ? preset.promptText : preset.subtitle)
                .font(.system(size: 11))
                .foregroundColor(OmniTheme.textMuted)
                .lineLimit(1)
                .padding(.top, 3)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(13)
        .background(OmniTheme.obsidianCardGradient)
        .clipShape(RoundedRectangle(cornerRadius: 18, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: 18, style: .continuous)
                .stroke(OmniTheme.borderHairline, lineWidth: 1)
        )
        .onTapGesture { vm.runPreset(preset) { showPhoneControl = true } }
        .onLongPressGesture { editingPreset = preset }
    }

    private var transcriptStage: some View {
        VStack(spacing: 4) {
            if vm.callState == "idle" && !vm.transcripts.isEmpty {
                HStack {
                    Button("← 快捷场景") { vm.returnToLaunchpad() }
                        .buttonStyle(OmniPillStyle(accent: OmniTheme.textPlatinum))
                    Spacer()
                    Button("复制 Markdown") { vm.copyCurrentTranscriptMarkdown() }
                        .buttonStyle(OmniPillStyle(accent: OmniTheme.goldChampagne))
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
            HStack(spacing: 10) {
                if item.role == "action" {
                    RoundedRectangle(cornerRadius: 2)
                        .fill(roleColor(item))
                        .frame(width: 3)
                }
                VStack(alignment: .leading, spacing: 4) {
                    Text(roleHeader(item))
                        .font(.system(size: 10, weight: .bold))
                        .tracking(0.8)
                        .foregroundColor(roleColor(item))
                    Text(item.text)
                        .font(.system(size: item.role == "action" ? 13.5 : 14.5))
                        .foregroundColor(OmniTheme.textPlatinum)
                    if item.role == "action" && !item.detail.isEmpty {
                        Text(item.detail)
                            .font(.system(size: 10.5, design: .monospaced))
                            .foregroundColor(OmniTheme.textMuted)
                    }
                }
            }
            .padding(.horizontal, 14)
            .padding(.vertical, 10)
            .background(bubbleBackground(item))
            .clipShape(RoundedRectangle(cornerRadius: 16, style: .continuous))
            .overlay(
                RoundedRectangle(cornerRadius: 16, style: .continuous)
                    .stroke(item.role == "action" ? OmniTheme.emerald.opacity(0.35) : OmniTheme.borderHairline, lineWidth: 1)
            )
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
        case "user": return "YOU  ·  \(item.timeLabel)"
        case "action":
            let tag = item.status == "done" ? "AGENT ✓ 已验证" : (item.status == "running" ? "AGENT ⚡ 执行中" : "AGENT ! 需修正")
            return "\(tag)  ·  \(item.timeLabel)"
        default:
            return item.isFinal ? "OMNILIVE  ·  \(item.timeLabel)" : "OMNILIVE  ·  回复中..."
        }
    }

    private func roleColor(_ item: TranscriptItem) -> Color {
        switch item.role {
        case "user": return OmniTheme.textSilver
        case "action":
            if item.status == "done" { return OmniTheme.emerald }
            if item.status == "running" { return OmniTheme.sapphire }
            return OmniTheme.crimson
        default: return OmniTheme.goldChampagne
        }
    }

    private func bubbleBackground(_ item: TranscriptItem) -> Color {
        switch item.role {
        case "user": return OmniTheme.sapphire.opacity(0.22)
        case "action": return Color(hex: 0x0B1922).opacity(0.94)
        default: return OmniTheme.surfaceGlass.opacity(0.92)
        }
    }

    private var bannerView: some View {
        Text(vm.bannerText)
            .font(.system(size: 12, weight: .medium))
            .foregroundColor(OmniTheme.emerald)
            .padding(.horizontal, 14)
            .padding(.vertical, 8)
            .background(OmniTheme.surfaceGlass.opacity(0.94))
            .clipShape(RoundedRectangle(cornerRadius: 14, style: .continuous))
            .overlay(RoundedRectangle(cornerRadius: 14, style: .continuous).stroke(OmniTheme.borderHairline, lineWidth: 1))
            .padding(.horizontal, 14)
    }

    private var liveExtraStrip: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 8) {
                Button {
                    vm.audioEngine.toggleSpeakerBluetooth()
                } label: {
                    Label(vm.audioEngine.routeLabel, systemImage: vm.audioEngine.isBluetoothRoute ? "airpodspro" : "speaker.wave.2")
                }
                .buttonStyle(OmniPillStyle(accent: vm.audioEngine.isBluetoothRoute ? OmniTheme.emerald : OmniTheme.textPlatinum))

                AudioRoutePickerView()
                    .frame(width: 30, height: 30)
                    .background(OmniTheme.surfaceGlass.opacity(0.92))
                    .clipShape(Circle())
                    .overlay(Circle().stroke(OmniTheme.borderHairline, lineWidth: 1))

                HStack(spacing: 5) {
                    BroadcastPickerButton().frame(width: 20, height: 20)
                    Text(vm.screenBroadcast.isSharing ? "共享中" : "共享屏幕")
                        .font(.system(size: 11.5, weight: .semibold))
                        .foregroundColor(vm.screenBroadcast.isSharing ? OmniTheme.emerald : OmniTheme.textPlatinum)
                }
                .padding(.horizontal, 11)
                .padding(.vertical, 5.5)
                .background(OmniTheme.surfaceGlass.opacity(0.92))
                .clipShape(Capsule())
                .overlay(Capsule().stroke((vm.screenBroadcast.isSharing ? OmniTheme.emerald : Color.white).opacity(0.32), lineWidth: 1))

                Button { vm.openLassoSheet() } label: {
                    Label("圈画提问", systemImage: "pencil.tip.crop.circle")
                }
                .buttonStyle(OmniPillStyle(accent: OmniTheme.goldChampagne))

                Button { vm.reopenStageBoard() } label: {
                    Label("白板", systemImage: "rectangle.on.rectangle.angled")
                }
                .buttonStyle(OmniPillStyle(accent: OmniTheme.auroraTeal, highlighted: vm.stageBoard.hasContent && vm.stageBoard.isVisible))

                PhotosPicker(selection: $selectedPhotoItem, matching: .images) {
                    Label("相册识图", systemImage: "photo")
                        .font(.system(size: 11.5, weight: .semibold))
                        .foregroundColor(OmniTheme.textPlatinum)
                        .padding(.horizontal, 12)
                        .padding(.vertical, 6.5)
                        .background(OmniTheme.surfaceGlass.opacity(0.92))
                        .clipShape(Capsule())
                        .overlay(Capsule().stroke(OmniTheme.borderHairline, lineWidth: 1))
                }

                Button { showVoicePicker = true } label: {
                    Label("音色", systemImage: "waveform")
                }
                .buttonStyle(OmniPillStyle(accent: OmniTheme.goldChampagne))

                Button { vm.emergencyStop() } label: {
                    Label("急停", systemImage: "stop.circle.fill")
                }
                .buttonStyle(OmniPillStyle(accent: OmniTheme.crimson))
            }
            .padding(.horizontal, 14)
        }
    }

    private var textComposerBar: some View {
        VStack(spacing: 6) {
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 6) {
                    liveQuickCmdChip("白板讲欧拉公式", accent: OmniTheme.goldChampagne, prompt: "请调用 stage_show_board 用 LaTeX 公式和 Mermaid 流程图讲一下欧拉公式")
                    liveQuickCmdChip("查设备状态", accent: OmniTheme.emerald, prompt: "帮我查一下 iPhone 电量、系统版本和当前音频路由")
                    liveQuickCmdChip("打开备忘录", accent: OmniTheme.textSilver, prompt: "帮我打开备忘录")
                    liveQuickCmdChip("决策卡演示", accent: OmniTheme.sapphire, prompt: "请调用 stage_prompt_user 给我出 3 个周末放松方案让我选")
                }
                .padding(.horizontal, 14)
            }
            HStack(spacing: 8) {
                PhotosPicker(selection: $selectedPhotoItem, matching: .images) {
                    Image(systemName: "photo.on.rectangle.angled")
                        .foregroundColor(OmniTheme.goldChampagne)
                        .padding(.leading, 10)
                }
                TextField("输入文字发给 AI，或点左侧相册发图...", text: $textDraft)
                    .textFieldStyle(.plain)
                    .foregroundColor(OmniTheme.textPlatinum)
                    .padding(.horizontal, 8)
                    .padding(.vertical, 9)
                Button("发送") {
                    let t = textDraft
                    textDraft = ""
                    vm.sendText(t)
                }
                .font(.system(size: 13, weight: .bold))
                .foregroundColor(OmniTheme.bgObsidian)
                .padding(.horizontal, 15)
                .padding(.vertical, 8)
                .background(OmniTheme.goldGradient)
                .clipShape(Capsule())
            }
            .padding(4)
            .background(OmniTheme.surfaceGlass.opacity(0.95))
            .clipShape(Capsule())
            .overlay(Capsule().stroke(OmniTheme.borderHairline, lineWidth: 1))
            .padding(.horizontal, 14)
        }
    }

    private func liveQuickCmdChip(_ title: String, accent: Color, prompt: String) -> some View {
        Button { vm.sendText(prompt) } label: {
            Text(title)
                .font(.system(size: 11, weight: .bold))
                .foregroundColor(accent)
                .padding(.horizontal, 11)
                .padding(.vertical, 5)
                .background(OmniTheme.surfaceGlass.opacity(0.92))
                .clipShape(Capsule())
                .overlay(Capsule().stroke(accent.opacity(0.32), lineWidth: 1))
        }
    }

    private func confirmCard(_ req: PhoneConfirmRequest) -> some View {
        VStack(alignment: .leading, spacing: 6) {
            Text("SAFETY GUARD · IPHONE 操控确认")
                .font(.system(size: 10, weight: .bold))
                .tracking(1.0)
                .foregroundColor(OmniTheme.goldChampagne)
            Text(req.summary).font(.system(size: 14.5, weight: .bold)).foregroundColor(OmniTheme.textPlatinum)
            Text(req.argsSummary).font(.system(size: 11, design: .monospaced)).foregroundColor(OmniTheme.textMuted).lineLimit(2)
            HStack(spacing: 10) {
                Button("拒绝") { vm.phoneController.resolveConfirmation(approved: false) }
                    .font(.system(size: 13, weight: .bold))
                    .frame(maxWidth: .infinity).padding(.vertical, 10)
                    .background(OmniTheme.crimson.opacity(0.18)).foregroundColor(OmniTheme.crimson).cornerRadius(13)
                Button("允许执行") { vm.phoneController.resolveConfirmation(approved: true) }
                    .font(.system(size: 13, weight: .bold))
                    .frame(maxWidth: .infinity).padding(.vertical, 10)
                    .background(OmniTheme.emerald).foregroundColor(Color(hex: 0x04130B)).cornerRadius(13)
            }.padding(.top, 5)
        }
        .padding(14)
        .background(OmniTheme.obsidianCardGradient)
        .clipShape(RoundedRectangle(cornerRadius: 18, style: .continuous))
        .overlay(RoundedRectangle(cornerRadius: 18, style: .continuous).stroke(OmniTheme.borderGold, lineWidth: 1))
        .padding(.horizontal, 14)
    }

    private var floatingBottomDock: some View {
        let isLive = vm.callState == "live"
        let isIdle = vm.callState == "idle"
        return Group {
            if isIdle {
                HStack(spacing: 14) {
                    Button { showHistory = true } label: {
                        Image(systemName: "clock.arrow.circlepath")
                            .font(.system(size: 16, weight: .medium))
                            .foregroundColor(OmniTheme.textPlatinum)
                            .frame(width: 46, height: 46)
                            .background(OmniTheme.surfaceGlass.opacity(0.92))
                            .clipShape(Circle())
                            .overlay(Circle().stroke(OmniTheme.borderHairline, lineWidth: 1))
                    }
                    Button { vm.startCall() } label: {
                        HStack(spacing: 8) {
                            Image(systemName: "phone.fill").font(.system(size: 16, weight: .bold))
                            Text("开始对话").font(.system(size: 14.5, weight: .bold))
                        }
                        .foregroundColor(Color(hex: 0x04130B))
                        .frame(maxWidth: .infinity)
                        .frame(height: 52)
                        .background(
                            LinearGradient(
                                colors: [Color(hex: 0x5EEAD4), Color(hex: 0x10B981), Color(hex: 0x047857)],
                                startPoint: .topLeading,
                                endPoint: .bottomTrailing
                            )
                        )
                        .clipShape(Capsule())
                        .overlay(Capsule().stroke(Color.white.opacity(0.32), lineWidth: 1))
                        .shadow(color: OmniTheme.emerald.opacity(0.40), radius: 14)
                    }
                    Button {
                        vm.showTextComposer = true
                        vm.startCall()
                    } label: {
                        Image(systemName: "keyboard")
                            .font(.system(size: 16, weight: .medium))
                            .foregroundColor(OmniTheme.textPlatinum)
                            .frame(width: 46, height: 46)
                            .background(OmniTheme.surfaceGlass.opacity(0.92))
                            .clipShape(Circle())
                            .overlay(Circle().stroke(OmniTheme.borderHairline, lineWidth: 1))
                    }
                }
                .padding(.horizontal, 24)
                .padding(.bottom, 16)
                .padding(.top, 4)
            } else {
                HStack(spacing: 6) {
                    dockButton(icon: vm.audioEngine.isMuted ? "mic.slash.fill" : "mic.fill", label: vm.audioEngine.isMuted ? "已静音" : "麦克风", active: !vm.audioEngine.isMuted && isLive, enabled: isLive) {
                        vm.toggleMic()
                    }
                    dockButton(icon: "video.fill", label: vm.cameraEngine.isActive ? "关镜头" : "实时视觉", active: vm.cameraEngine.isActive, enabled: isLive) {
                        vm.toggleCamera()
                    }
                    Button { vm.hangUp() } label: {
                        VStack(spacing: 2) {
                            Image(systemName: "phone.down.fill").font(.system(size: 20, weight: .bold))
                            Text("挂断").font(.system(size: 10.5, weight: .bold))
                        }
                        .foregroundColor(.white)
                        .frame(width: 68, height: 68)
                        .background(
                            LinearGradient(
                                colors: [OmniTheme.crimson, Color(hex: 0xBE123C)],
                                startPoint: .topLeading,
                                endPoint: .bottomTrailing
                            )
                        )
                        .clipShape(Circle())
                        .overlay(Circle().stroke(Color.white.opacity(0.35), lineWidth: 1.2))
                        .shadow(color: OmniTheme.crimson.opacity(0.45), radius: 14)
                    }
                    .padding(.horizontal, 4)
                    dockButton(icon: "stop.fill", label: "打断", active: false, enabled: isLive) { vm.manualInterrupt() }
                    dockButton(icon: "keyboard", label: "键盘", active: vm.showTextComposer && isLive, enabled: isLive) { vm.showTextComposer.toggle() }
                }
                .padding(.horizontal, 8)
                .padding(.vertical, 7)
                .background(
                    RoundedRectangle(cornerRadius: 30, style: .continuous)
                        .fill(OmniTheme.obsidianCardGradient)
                )
                .overlay(
                    RoundedRectangle(cornerRadius: 30, style: .continuous)
                        .stroke(Color.white.opacity(0.16), lineWidth: 1)
                )
                .shadow(color: .black.opacity(0.45), radius: 16, y: 6)
                .padding(.horizontal, 14)
                .padding(.bottom, 12)
                .padding(.top, 2)
            }
        }
    }

    private func dockButton(icon: String, label: String, active: Bool, enabled: Bool, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            VStack(spacing: 4) {
                Image(systemName: icon).font(.system(size: 17, weight: .medium))
                Text(label).font(.system(size: 10, weight: .medium))
            }
            .foregroundColor(active ? OmniTheme.sapphire : OmniTheme.textPlatinum)
            .frame(maxWidth: .infinity).frame(height: 54)
            .background(active ? OmniTheme.sapphire.opacity(0.18) : Color.clear)
            .clipShape(RoundedRectangle(cornerRadius: 18, style: .continuous))
            .overlay(
                RoundedRectangle(cornerRadius: 18, style: .continuous)
                    .stroke(active ? OmniTheme.sapphire.opacity(0.45) : Color.clear, lineWidth: 1)
            )
        }
        .disabled(!enabled)
        .opacity(enabled ? 1.0 : 0.36)
    }

    private var toastOverlay: some View {
        VStack {
            Text(vm.toastText)
                .font(.system(size: 12.5, weight: .semibold))
                .foregroundColor(OmniTheme.textPlatinum)
                .padding(.horizontal, 18)
                .padding(.vertical, 9.5)
                .background(OmniTheme.surfaceGlass.opacity(0.96))
                .clipShape(Capsule())
                .overlay(Capsule().stroke(OmniTheme.borderGold, lineWidth: 1))
                .shadow(color: .black.opacity(0.4), radius: 10)
                .padding(.top, 64)
            Spacer()
        }
    }
}
#endif
