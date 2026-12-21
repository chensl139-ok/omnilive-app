#if os(iOS)
import SwiftUI

public struct ContentView: View {
    @StateObject private var vm = LiveCallViewModel()
    @State private var showProviders = false
    @State private var showSettings = false
    @State private var showPhoneControl = false
    @State private var showDebug = false
    @State private var textDraft = ""

    public init() {}

    private var timerText: String {
        let m = vm.callDurationSec / 60
        let s = vm.callDurationSec % 60
        return String(format: "%02d:%02d", m, s)
    }

    public var body: some View {
        ZStack {
            // Obsidian dark gradient backdrop
            RadialGradient(
                colors: [Color(hex: 0x111C3A), Color(hex: 0x070911)],
                center: .top,
                startRadius: 20,
                endRadius: 520
            )
            .ignoresSafeArea()

            // Full-bleed camera preview when active
            if vm.cameraEngine.isActive {
                CameraPreviewView(session: vm.cameraEngine.session)
                    .ignoresSafeArea()
                    .overlay(Color.black.opacity(0.38).ignoresSafeArea())
            }

            VStack(spacing: 8) {
                topBar

                // Status & route badge
                VStack(spacing: 4) {
                    Text(vm.statusText)
                        .font(.system(size: 12.5, weight: .medium))
                        .foregroundColor(.white.opacity(0.92))
                        .padding(.horizontal, 14)
                        .padding(.vertical, 6)
                        .background(Color(hex: 0x0F172A).opacity(0.82))
                        .clipShape(Capsule())
                        .overlay(Capsule().stroke(Color.white.opacity(0.14), lineWidth: 1))

                    if vm.callState == "live" {
                        Text("\(timerText) · \(vm.audioEngine.routeLabel)\(vm.screenBroadcast.isSharing ? " · 屏幕共享中" : "")")
                            .font(.system(size: 11, design: .monospaced))
                            .foregroundColor(.gray)
                    } else {
                        Text("iOS 原生直连 · 无需电脑 · 零内置密钥")
                            .font(.system(size: 11))
                            .foregroundColor(.gray)
                    }
                }

                // Camera quick toolbar
                if vm.cameraEngine.isActive {
                    HStack(spacing: 10) {
                        Button("翻转镜头") { vm.cameraEngine.switchCamera() }
                            .buttonStyle(PillStyle())
                        Button("拍照问 AI") { vm.sendCameraSnapshot() }
                            .buttonStyle(PillStyle(accent: Color(hex: 0x38BDF8)))
                    }
                }

                VoiceOrbView(
                    state: vm.orbState,
                    accentColor: Color(hex: vm.activeSpec.accentHex),
                    inputLevel: vm.audioEngine.inputLevel,
                    outputLevel: vm.audioEngine.outputLevel
                )
                .frame(width: vm.cameraEngine.isActive ? 92 : 185, height: vm.cameraEngine.isActive ? 92 : 185)

                // Subtitles / Welcome card
                if vm.transcripts.isEmpty {
                    welcomeCard
                } else {
                    transcriptScroll
                }

                if !vm.bannerText.isEmpty {
                    Text(vm.bannerText)
                        .font(.system(size: 12))
                        .foregroundColor(Color(hex: 0xA7F3D0))
                        .padding(.horizontal, 12)
                        .padding(.vertical, 7)
                        .background(Color(hex: 0x10B981).opacity(0.18))
                        .cornerRadius(12)
                        .padding(.horizontal, 16)
                }

                // Tiered confirmation card
                if let req = vm.phoneController.pendingConfirm {
                    confirmCard(req)
                }

                // In-call extra strip: Bluetooth/Speaker route, ReplayKit screen share, Emergency Stop
                if vm.callState == "live" {
                    HStack(spacing: 8) {
                        Button(vm.audioEngine.isBluetoothRoute ? "🎧 \(vm.audioEngine.routeLabel)" : "🔊 \(vm.audioEngine.routeLabel)") {
                            vm.audioEngine.toggleSpeakerBluetooth()
                        }
                        .buttonStyle(PillStyle(accent: vm.audioEngine.isBluetoothRoute ? Color(hex: 0x34D399) : .white))

                        AudioRoutePickerView()
                            .frame(width: 32, height: 32)
                            .background(Color(hex: 0x0F172A).opacity(0.85))
                            .clipShape(Circle())

                        HStack(spacing: 4) {
                            BroadcastPickerButton()
                                .frame(width: 24, height: 24)
                            Text(vm.screenBroadcast.isSharing ? "共享中" : "共享屏幕")
                                .font(.system(size: 12))
                                .foregroundColor(Color(hex: 0xBAE6FD))
                        }
                        .padding(.horizontal, 10)
                        .padding(.vertical, 5)
                        .background(Color(hex: 0x0F172A).opacity(0.85))
                        .clipShape(Capsule())
                        .overlay(Capsule().stroke(Color.white.opacity(0.16), lineWidth: 1))

                        Button("急停") { vm.emergencyStop() }
                            .buttonStyle(PillStyle(accent: Color(hex: 0xFDA4AF)))
                    }
                    .padding(.horizontal, 12)
                }

                // Text composer
                if vm.showTextComposer && vm.callState == "live" {
                    HStack(spacing: 8) {
                        TextField("输入文字发给 AI...", text: $textDraft)
                            .textFieldStyle(.plain)
                            .foregroundColor(.white)
                            .padding(.horizontal, 12)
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

                bottomDock
            }

            if !vm.toastText.isEmpty {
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
        .sheet(isPresented: $showProviders) { ProviderPickerSheet(vm: vm) }
        .sheet(isPresented: $showSettings) { SettingsSheet(vm: vm) }
        .sheet(isPresented: $showPhoneControl) { PhoneControlSheet(vm: vm, configStore: vm.configStore) }
        .sheet(isPresented: $showDebug) { DebugLogsSheet(logs: vm.debugLogs) }
    }

    private var topBar: some View {
        HStack(spacing: 8) {
            Button { showProviders = true } label: {
                HStack(spacing: 8) {
                    Circle().fill(Color(hex: vm.activeSpec.accentHex)).frame(width: 9, height: 9)
                    VStack(alignment: .leading, spacing: 1) {
                        Text(vm.activeSpec.name).font(.system(size: 14, weight: .semibold)).foregroundColor(.white)
                        Text(vm.activeSettings.model).font(.system(size: 11)).foregroundColor(.gray).lineLimit(1)
                    }
                    Image(systemName: "chevron.down").font(.system(size: 11)).foregroundColor(.gray)
                }
                .padding(.horizontal, 12)
                .padding(.vertical, 7)
                .background(Color(hex: 0x111727).opacity(0.88))
                .clipShape(Capsule())
                .overlay(Capsule().stroke(Color.white.opacity(0.15), lineWidth: 1))
            }

            Spacer()

            Button { showPhoneControl = true } label: {
                Image(systemName: "iphone.radiowaves.left.and.right")
                    .foregroundColor(vm.configStore.phoneControlEnabled ? Color(hex: 0x6EE7B7) : .gray)
                    .frame(width: 38, height: 38)
                    .background(Color(hex: 0x111727).opacity(0.88))
                    .clipShape(Circle())
            }
            Button { showDebug = true } label: {
                Image(systemName: "terminal")
                    .foregroundColor(.white)
                    .frame(width: 38, height: 38)
                    .background(Color(hex: 0x111727).opacity(0.88))
                    .clipShape(Circle())
            }
            Button { showSettings = true } label: {
                Image(systemName: "gearshape")
                    .foregroundColor(.white)
                    .frame(width: 38, height: 38)
                    .background(Color(hex: 0x111727).opacity(0.88))
                    .clipShape(Circle())
            }
        }
        .padding(.horizontal, 16)
        .padding(.top, 8)
    }

    private var welcomeCard: some View {
        VStack(spacing: 8) {
            Text("iOS 原生独立版 · 多模型实时多模态")
                .font(.system(size: 15, weight: .semibold))
                .foregroundColor(.white)
            Text("支持 MOSS-Live（platform.moss.cn）、Gemini Live、OpenAI Realtime、通义千问、豆包与自定义接口；内置 AirPods 蓝牙全双工、ReplayKit 全局屏幕共享与 Apple 快捷指令操控。请先点右上角「⚙️」填入你的 API Key。")
                .font(.system(size: 12))
                .foregroundColor(.gray)
                .multilineTextAlignment(.center)
            if !vm.activeSettings.isConfigured {
                Button("去设置填写 \(vm.activeSpec.name) Key") { showSettings = true }
                    .font(.system(size: 13, weight: .semibold))
                    .foregroundColor(Color(hex: 0x070911))
                    .padding(.horizontal, 16)
                    .padding(.vertical, 8)
                    .background(Color(hex: 0x38BDF8))
                    .clipShape(Capsule())
                    .padding(.top, 4)
            }
        }
        .padding(16)
        .background(Color(hex: 0x162038).opacity(0.76))
        .cornerRadius(20)
        .overlay(RoundedRectangle(cornerRadius: 20).stroke(Color.white.opacity(0.14), lineWidth: 1))
        .padding(.horizontal, 16)
        .frame(maxHeight: .infinity, alignment: .top)
    }

    private var transcriptScroll: some View {
        ScrollViewReader { proxy in
            ScrollView {
                LazyVStack(spacing: 8) {
                    ForEach(vm.transcripts) { item in
                        HStack {
                            if item.role == "user" { Spacer(minLength: 40) }
                            VStack(alignment: .leading, spacing: 2) {
                                Text(item.role == "user" ? "我" : "AI")
                                    .font(.system(size: 10.5))
                                    .foregroundColor(.gray)
                                Text(item.text)
                                    .font(.system(size: 14))
                                    .foregroundColor(.white)
                            }
                            .padding(.horizontal, 13)
                            .padding(.vertical, 9)
                            .background(item.role == "user" ? Color(hex: 0x38BDF8).opacity(0.24) : Color(hex: 0x0F172A).opacity(0.84))
                            .cornerRadius(16)
                            .opacity(item.isFinal ? 1.0 : 0.82)
                            if item.role != "user" { Spacer(minLength: 40) }
                        }
                        .id(item.id)
                    }
                }
                .padding(.horizontal, 16)
            }
            .onChange(of: vm.transcripts.count) { _ in
                if let last = vm.transcripts.last { proxy.scrollTo(last.id, anchor: .bottom) }
            }
        }
    }

    private func confirmCard(_ req: PhoneConfirmRequest) -> some View {
        VStack(alignment: .leading, spacing: 6) {
            Text("iPhone 操控确认请求")
                .font(.system(size: 11, weight: .bold))
                .foregroundColor(Color(hex: 0xFDE68A))
            Text(req.summary)
                .font(.system(size: 14, weight: .semibold))
                .foregroundColor(.white)
            Text(req.argsSummary)
                .font(.system(size: 11, design: .monospaced))
                .foregroundColor(.gray)
                .lineLimit(2)
            HStack(spacing: 10) {
                Button("拒绝") { vm.phoneController.resolveConfirmation(approved: false) }
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 9)
                    .background(Color(hex: 0xF43F5E).opacity(0.22))
                    .foregroundColor(Color(hex: 0xFDA4AF))
                    .cornerRadius(12)
                Button("允许执行") { vm.phoneController.resolveConfirmation(approved: true) }
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 9)
                    .background(Color(hex: 0x10B981))
                    .foregroundColor(Color(hex: 0x04130B))
                    .font(.system(size: 13.5, weight: .bold))
                    .cornerRadius(12)
            }
            .padding(.top, 4)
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
            dockButton(icon: "video.fill", label: vm.cameraEngine.isActive ? "关镜头" : "摄像头", active: vm.cameraEngine.isActive, enabled: isLive) {
                vm.toggleCamera()
            }
            Button {
                if isIdle { vm.startCall() } else { vm.hangUp() }
            } label: {
                Image(systemName: isIdle ? "phone.fill" : "phone.down.fill")
                    .font(.system(size: 24, weight: .bold))
                    .foregroundColor(isIdle ? Color(hex: 0x04130B) : .white)
                    .frame(width: 68, height: 68)
                    .background(isIdle ? Color(hex: 0x10B981) : Color(hex: 0xF43F5E))
                    .clipShape(Circle())
                    .shadow(color: (isIdle ? Color(hex: 0x10B981) : Color(hex: 0xF43F5E)).opacity(0.45), radius: 14)
            }
            dockButton(icon: "stop.fill", label: "打断", active: false, enabled: isLive) {
                vm.manualInterrupt()
            }
            dockButton(icon: "keyboard", label: "键盘", active: vm.showTextComposer, enabled: isLive) {
                vm.showTextComposer.toggle()
            }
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
            .frame(maxWidth: .infinity)
            .frame(height: 54)
            .background(active ? Color(hex: 0x38BDF8).opacity(0.22) : Color(hex: 0x111727).opacity(0.88))
            .cornerRadius(16)
            .overlay(RoundedRectangle(cornerRadius: 16).stroke(Color.white.opacity(0.14), lineWidth: 1))
        }
        .disabled(!enabled)
        .opacity(enabled ? 1.0 : 0.36)
    }
}

private struct PillStyle: ButtonStyle {
    var accent: Color = .white
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .font(.system(size: 12, weight: .medium))
            .foregroundColor(accent)
            .padding(.horizontal, 12)
            .padding(.vertical, 6)
            .background(Color(hex: 0x0F172A).opacity(0.86))
            .clipShape(Capsule())
            .overlay(Capsule().stroke(Color.white.opacity(0.16), lineWidth: 1))
            .scaleEffect(configuration.isPressed ? 0.96 : 1)
    }
}

private struct ProviderPickerSheet: View {
    @ObservedObject var vm: LiveCallViewModel
    @Environment(\.dismiss) var dismiss

    var body: some View {
        NavigationView {
            List(ProviderCatalog.specs) { spec in
                let cfg = vm.configStore.getSettings(for: spec.id)
                Button {
                    if vm.callState != "idle" {
                        vm.showToast("请先挂断当前通话再切换模型厂商")
                    } else {
                        vm.configStore.activeProviderId = spec.id
                        dismiss()
                    }
                } label: {
                    VStack(alignment: .leading, spacing: 5) {
                        HStack {
                            Circle().fill(Color(hex: spec.accentHex)).frame(width: 9, height: 9)
                            Text(spec.name).font(.headline)
                            Spacer()
                            Text(cfg.isConfigured ? "已配置" : "待填 Key")
                                .font(.caption)
                                .foregroundColor(cfg.isConfigured ? .green : .orange)
                        }
                        Text(spec.description).font(.caption).foregroundColor(.secondary)
                    }
                    .padding(.vertical, 4)
                }
            }
            .navigationTitle("选择 Live 实时模型")
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("关闭") { dismiss() } } }
        }
        .preferredColorScheme(.dark)
    }
}

private struct SettingsSheet: View {
    @ObservedObject var vm: LiveCallViewModel
    @Environment(\.dismiss) var dismiss
    @State private var selectedPid: String = ""
    @State private var draft = ProviderCatalog.defaultSettings(for: "moss_live")

    var body: some View {
        NavigationView {
            Form {
                Section("厂商") {
                    Picker("模型厂商", selection: $selectedPid) {
                        ForEach(ProviderCatalog.specs) { s in Text(s.name).tag(s.id) }
                    }
                    .onChange(of: selectedPid) { newId in
                        draft = vm.configStore.getSettings(for: newId)
                    }
                }

                Section("接入凭证（仅保存在本机，未写入安装包）") {
                    if selectedPid == "moss_live" {
                        TextField("平台 URL (https://platform.moss.cn/)", text: $draft.platformUrl)
                            .textInputAutocapitalization(.never)
                    } else {
                        TextField("WebSocket URL", text: $draft.wsUrl)
                            .textInputAutocapitalization(.never)
                    }
                    SecureField("粘贴你的 API Key (sk-...)", text: $draft.apiKey)
                        .textInputAutocapitalization(.never)
                }

                Section("模型与音色") {
                    let spec = ProviderCatalog.byId(selectedPid)
                    if selectedPid == "custom_realtime" {
                        TextField("自定义模型 ID", text: $draft.model)
                            .textInputAutocapitalization(.never)
                    } else {
                        Picker("模型", selection: $draft.model) {
                            ForEach(spec.models, id: \.id) { m in Text(m.label).tag(m.id) }
                        }
                    }

                    let voices = (selectedPid == "moss_live") ? vm.mossVoices : spec.defaultVoices
                    Picker("音色", selection: $draft.voiceId) {
                        ForEach(voices) { v in Text(v.name).tag(v.id) }
                    }

                    if selectedPid == "moss_live" {
                        Button("刷新 MOSS 账号音色库") {
                            vm.configStore.saveSettings(draft)
                            Task { await vm.refreshMossVoices(silent: false) }
                        }
                    }
                }

                Section("系统人设 / 指令") {
                    TextEditor(text: $draft.instructions).frame(minHeight: 88)
                }
            }
            .navigationTitle("模型配置")
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("取消") { dismiss() } }
                ToolbarItem(placement: .confirmationAction) {
                    Button("保存") {
                        vm.configStore.saveSettings(draft)
                        vm.showToast("配置已保存")
                        dismiss()
                    }
                }
            }
            .onAppear {
                selectedPid = vm.configStore.activeProviderId
                draft = vm.configStore.getSettings(for: selectedPid)
            }
        }
        .preferredColorScheme(.dark)
    }
}

private struct PhoneControlSheet: View {
    @ObservedObject var vm: LiveCallViewModel
    @ObservedObject var configStore: AppConfigStore
    @Environment(\.dismiss) var dismiss
    @State private var testShortcutName = ""

    var body: some View {
        NavigationView {
            Form {
                Section("AI 语音操控开关") {
                    Toggle("允许 AI 调用快捷指令与打开应用", isOn: $configStore.phoneControlEnabled)
                    Picker("安全确认策略", selection: $configStore.safetyMode) {
                        Text("分级确认（推荐）").tag("tiered")
                        Text("全部操作弹窗确认").tag("confirm_all")
                        Text("全自动免确认").tag("auto_all")
                    }
                }

                Section("快捷测试（Apple 快捷指令 & URL Scheme）") {
                    HStack {
                        TextField("输入 iPhone 快捷指令名称", text: $testShortcutName)
                        Button("运行") {
                            guard !testShortcutName.isEmpty else { return }
                            vm.phoneController.openUrlDirectly(IosPhoneToolCatalog.buildShortcutUrl(name: testShortcutName))
                        }
                    }
                    HStack(spacing: 12) {
                        Button("打开微信") { vm.phoneController.openUrlDirectly("weixin://") }
                        Button("高德地图") { vm.phoneController.openUrlDirectly("iosamap://") }
                        Button("快捷指令") { vm.phoneController.openUrlDirectly("shortcuts://") }
                    }
                }

                Section("最近 AI 操控记录") {
                    if vm.phoneController.recentLogs.isEmpty {
                        Text("暂无记录。通话时可直接说「帮我打开微信」「运行快捷指令回家导航」。")
                            .font(.caption)
                            .foregroundColor(.secondary)
                    } else {
                        ForEach(vm.phoneController.recentLogs) { item in
                            HStack {
                                Text(item.summary).font(.caption)
                                Spacer()
                                Text(item.status).font(.caption2).foregroundColor(.secondary)
                            }
                        }
                    }
                }
            }
            .navigationTitle("iPhone 操控中心")
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("完成") { dismiss() } } }
        }
        .preferredColorScheme(.dark)
    }
}

private struct DebugLogsSheet: View {
    let logs: [String]
    @Environment(\.dismiss) var dismiss

    var body: some View {
        NavigationView {
            ScrollView {
                LazyVStack(alignment: .leading, spacing: 6) {
                    ForEach(Array(logs.enumerated()), id: \.offset) { _, line in
                        Text(line).font(.system(size: 11, design: .monospaced)).foregroundColor(.gray)
                    }
                }
                .padding()
            }
            .navigationTitle("实时协议日志")
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("关闭") { dismiss() } } }
        }
        .preferredColorScheme(.dark)
    }
}
#endif
