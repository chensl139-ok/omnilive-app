#if os(iOS)
import SwiftUI
import UIKit

struct ProviderPickerSheet: View {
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
                            Text(spec.name).font(.headline).foregroundColor(OmniTheme.textPlatinum)
                            Spacer()
                            Text(cfg.isConfigured ? "已就绪" : "待配置")
                                .font(.caption.bold())
                                .foregroundColor(cfg.isConfigured ? OmniTheme.emerald : OmniTheme.goldChampagne)
                        }
                        Text(spec.description).font(.caption).foregroundColor(.secondary)
                    }.padding(.vertical, 4)
                }
            }
            .navigationTitle("选择 Live 实时模型")
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("关闭") { dismiss() } } }
        }.preferredColorScheme(.dark)
    }
}

struct SettingsSheet: View {
    @ObservedObject var vm: LiveCallViewModel
    @Environment(\.dismiss) var dismiss
    @State private var selectedPid: String = "moss_live"
    @State private var draft = ProviderCatalog.defaultSettings(for: "moss_live")
    @State private var testing = false
    @State private var testStatus = ""
    @State private var testOk = false

    var body: some View {
        NavigationView {
            Form {
                Section("厂商") {
                    Picker("模型厂商", selection: $selectedPid) {
                        ForEach(ProviderCatalog.specs) { s in Text(s.name).tag(s.id) }
                    }
                    .onChange(of: selectedPid) { newId in
                        draft = vm.configStore.getSettings(for: newId)
                        testStatus = ""
                    }
                }

                Section("接入凭证（本机 Keychain 硬件加密，未写入安装包）") {
                    if selectedPid == "moss_live" {
                        TextField("平台 URL (https://platform.moss.cn/)", text: $draft.platformUrl).textInputAutocapitalization(.never)
                    } else {
                        TextField("WebSocket URL", text: $draft.wsUrl).textInputAutocapitalization(.never)
                    }
                    SecureField("粘贴你的 API Key (sk-...)", text: $draft.apiKey).textInputAutocapitalization(.never)
                    if selectedPid == "doubao_realtime" {
                        TextField("火山引擎 App ID", text: $draft.appId).textInputAutocapitalization(.never)
                        TextField("App Key", text: $draft.appKey).textInputAutocapitalization(.never)
                        TextField("Resource ID", text: $draft.resourceId).textInputAutocapitalization(.never)
                    }
                }

                Section("模型、协议与音色") {
                    let spec = ProviderCatalog.byId(selectedPid)
                    if selectedPid == "custom_realtime" {
                        TextField("自定义模型 ID", text: $draft.model).textInputAutocapitalization(.never)
                    } else {
                        Picker("模型", selection: $draft.model) {
                            ForEach(spec.models, id: \.id) { m in Text(m.label).tag(m.id) }
                        }
                    }

                    if selectedPid == "openai_realtime" || selectedPid == "custom_realtime" {
                        Picker("协议版本", selection: $draft.apiMode) {
                            Text("GA 正式版（推荐）").tag("ga")
                            Text("Beta 兼容协议").tag("beta")
                        }
                    }
                    if selectedPid == "custom_realtime" {
                        Picker("鉴权方式", selection: $draft.authMode) {
                            Text("Bearer Header").tag("bearer")
                            Text("Query api_key").tag("query")
                        }
                        Picker("采样率", selection: $draft.sampleRate) {
                            Text("24 kHz").tag(24000)
                            Text("16 kHz").tag(16000)
                        }
                    }

                    let voices = (selectedPid == "moss_live") ? vm.mossVoices : spec.defaultVoices
                    Picker("音色", selection: $draft.voiceId) {
                        ForEach(voices) { v in Text(v.name).tag(v.id) }
                    }
                }

                if selectedPid == "moss_live" {
                    Section("MOSS 高级参数") {
                        TextField("助手称呼", text: $draft.personaName)
                        Picker("回复语种", selection: $draft.replyLanguage) {
                            Text("中文 (zh)").tag("zh")
                            Text("自动 (auto)").tag("auto")
                            Text("English (en)").tag("en")
                            Text("日本語 (ja)").tag("ja")
                            Text("한국어 (ko)").tag("ko")
                        }
                        Picker("打断灵敏度", selection: $draft.scenarioPreset) {
                            Text("均衡 (normal)").tag("normal")
                            Text("灵敏打断 (eager)").tag("eager")
                            Text("稳重抗噪 (cautious)").tag("cautious")
                        }
                    }
                }

                Section("系统人设 / 指令") {
                    TextEditor(text: $draft.instructions).frame(minHeight: 84)
                }

                Section("连通性测试") {
                    Button(testing ? "正在探测延迟..." : "一键测试连通性") {
                        testing = true
                        testStatus = ""
                        Task {
                            let res = await ConnectionTester.test(draft)
                            testing = false
                            testOk = res.ok
                            testStatus = (res.ok ? "✓ " : "✕ ") + res.summary
                            if res.ok, let voices = res.voices, selectedPid == "moss_live" {
                                vm.mossVoices = voices
                            }
                        }
                    }
                    .disabled(testing)
                    if !testStatus.isEmpty {
                        Text(testStatus)
                            .font(.caption)
                            .foregroundColor(testOk ? Color(hex: 0x6EE7B7) : Color(hex: 0xFDA4AF))
                    }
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
        }.preferredColorScheme(.dark)
    }
}

struct HistorySheet: View {
    @ObservedObject var vm: LiveCallViewModel
    @Environment(\.dismiss) var dismiss
    @State private var query = ""

    private var filtered: [SavedSession] {
        vm.historyStore.search(query)
    }

    var body: some View {
        NavigationView {
            List {
                if filtered.isEmpty {
                    Text("暂无历史会话，通话结束后会自动归档保存在本机。")
                        .font(.caption)
                        .foregroundColor(.secondary)
                } else {
                    ForEach(filtered) { sess in
                        VStack(alignment: .leading, spacing: 6) {
                            Text(sess.previewTitle).font(.subheadline.bold()).foregroundColor(.white)
                            Text("\(sess.providerName) · \(sess.messages.count) 条消息 · \(sess.durationSec)s")
                                .font(.caption2).foregroundColor(.secondary)
                            HStack(spacing: 12) {
                                Button("继续聊") {
                                    dismiss()
                                    vm.resumeSession(sess)
                                }.font(.caption.bold()).foregroundColor(OmniTheme.emerald)
                                Button("回看") {
                                    dismiss()
                                    vm.replaySession(sess)
                                }.font(.caption).foregroundColor(Color(hex: 0x38BDF8))
                                Button("复制 Markdown") {
                                    UIPasteboard.general.string = SessionHistoryStore.exportAsMarkdown(sess)
                                    vm.showToast("已复制 Markdown")
                                }.font(.caption).foregroundColor(Color(hex: 0x6EE7B7))
                            }
                        }
                        .padding(.vertical, 4)
                    }
                    .onDelete { offsets in
                        for i in offsets { vm.historyStore.delete(id: filtered[i].id) }
                    }
                }
            }
            .searchable(text: $query, prompt: "搜索历史对话...")
            .navigationTitle("会话历史归档")
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("关闭") { dismiss() } }
                ToolbarItem(placement: .destructiveAction) {
                    Button("清空") { vm.historyStore.clearAll() }
                }
            }
        }.preferredColorScheme(.dark)
    }
}

struct PresetEditorSheet: View {
    @ObservedObject var store: QuickPresetStore
    let editing: QuickPreset?
    @Environment(\.dismiss) var dismiss
    @State private var emoji = "⚡"
    @State private var title = ""
    @State private var subtitle = ""
    @State private var promptText = ""

    var body: some View {
        NavigationView {
            Form {
                Section("快捷场景信息") {
                    TextField("图标 Emoji", text: $emoji)
                    TextField("标题（如：回家导航）", text: $title)
                    TextField("副标题说明", text: $subtitle)
                }
                Section("一键派发指令") {
                    TextEditor(text: $promptText).frame(minHeight: 96)
                }
                if let ed = editing {
                    Section {
                        Button("删除此场景卡", role: .destructive) {
                            store.delete(id: ed.id)
                            dismiss()
                        }
                    }
                }
                Section {
                    Button("恢复默认场景卡") {
                        store.resetDefaults()
                        dismiss()
                    }
                }
            }
            .navigationTitle(editing == nil ? "新建快捷场景" : "编辑快捷场景")
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("取消") { dismiss() } }
                ToolbarItem(placement: .confirmationAction) {
                    Button("保存") {
                        let t = title.trimmingCharacters(in: .whitespacesAndNewlines)
                        guard !t.isEmpty else { return }
                        let p = QuickPreset(
                            id: editing?.id ?? "custom_\(UUID().uuidString.prefix(8))",
                            emoji: emoji.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? "⚡" : emoji,
                            title: t,
                            subtitle: subtitle.trimmingCharacters(in: .whitespacesAndNewlines),
                            actionType: (editing?.builtIn == true && editing?.actionType != "prompt") ? (editing?.actionType ?? "prompt") : "prompt",
                            promptText: promptText.trimmingCharacters(in: .whitespacesAndNewlines),
                            builtIn: editing?.builtIn ?? false
                        )
                        store.upsert(p)
                        dismiss()
                    }
                }
            }
            .onAppear {
                if let ed = editing {
                    emoji = ed.emoji
                    title = ed.title
                    subtitle = ed.subtitle
                    promptText = ed.promptText
                }
            }
        }.preferredColorScheme(.dark)
    }
}

struct LiveVoicePickerSheet: View {
    @ObservedObject var vm: LiveCallViewModel
    @Environment(\.dismiss) var dismiss

    var body: some View {
        let voices = (vm.configStore.activeProviderId == "moss_live") ? vm.mossVoices : vm.activeSpec.defaultVoices
        NavigationView {
            List(voices) { v in
                Button {
                    vm.switchVoiceLive(v)
                    dismiss()
                } label: {
                    HStack {
                        Text(v.name).foregroundColor(.white)
                        Spacer()
                        if v.id == vm.activeSettings.voiceId {
                            Image(systemName: "checkmark.circle.fill").foregroundColor(OmniTheme.goldChampagne)
                        }
                    }
                }
            }
            .navigationTitle("切换实时音色")
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("关闭") { dismiss() } } }
        }.preferredColorScheme(.dark)
    }
}

struct PhoneControlSheet: View {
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
                        Text("暂无记录。通话时可直接说「帮我打开微信」「运行快捷指令回家导航」。").font(.caption).foregroundColor(.secondary)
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
        }.preferredColorScheme(.dark)
    }
}

struct DebugLogsSheet: View {
    let logs: [String]
    @Environment(\.dismiss) var dismiss

    var body: some View {
        NavigationView {
            ScrollView {
                LazyVStack(alignment: .leading, spacing: 6) {
                    ForEach(Array(logs.enumerated()), id: \.offset) { _, line in
                        Text(line).font(.system(size: 11, design: .monospaced)).foregroundColor(.gray)
                    }
                }.padding()
            }
            .navigationTitle("实时协议日志")
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("关闭") { dismiss() } }
                ToolbarItem(placement: .primaryAction) {
                    Button("复制") { UIPasteboard.general.string = logs.joined(separator: "\n") }
                }
            }
        }.preferredColorScheme(.dark)
    }
}

struct MemorySheet: View {
    @ObservedObject var vm: LiveCallViewModel
    @Environment(\.dismiss) var dismiss
    @State private var category = "app_rule"
    @State private var draft = ""

    var body: some View {
        NavigationView {
            List {
                Section("新增本机长期记忆（跨所有实时模型自动生效）") {
                    Picker("分类", selection: $category) {
                        Text("控机规则").tag("app_rule")
                        Text("个人偏好").tag("preference")
                        Text("日常习惯").tag("habit")
                        Text("个人事实").tag("fact")
                    }
                    HStack(spacing: 8) {
                        TextField("例如：常用高德地图导航", text: $draft)
                        Button("记住") {
                            let clean = draft.trimmingCharacters(in: .whitespacesAndNewlines)
                            guard !clean.isEmpty else { return }
                            vm.memoryStore.saveMemory(category: category, content: clean)
                            AgentPromptBuilder.activeMemoryDigest = vm.memoryStore.buildPromptDigest()
                            draft = ""
                            vm.showToast("已存入本机长期记忆")
                        }
                        .font(.caption.bold())
                        .foregroundColor(OmniTheme.goldChampagne)
                    }
                }

                Section("已保存记忆 (\(vm.memoryStore.items.count))") {
                    if vm.memoryStore.items.isEmpty {
                        Text("暂无长期记忆。通话中直接对 AI 说「记住我习惯用高德导航」也会自动入库。")
                            .font(.caption)
                            .foregroundColor(.secondary)
                    } else {
                        ForEach(vm.memoryStore.items) { item in
                            HStack(alignment: .top, spacing: 10) {
                                VStack(alignment: .leading, spacing: 4) {
                                    Text(item.categoryLabel)
                                        .font(.caption2.bold())
                                        .foregroundColor(OmniTheme.goldChampagne)
                                    Text(item.content)
                                        .font(.subheadline)
                                        .foregroundColor(item.enabled ? OmniTheme.textPlatinum : OmniTheme.textMuted)
                                }
                                Spacer()
                                Button(item.enabled ? "生效中" : "已暂停") {
                                    vm.memoryStore.toggleEnabled(id: item.id)
                                    AgentPromptBuilder.activeMemoryDigest = vm.memoryStore.buildPromptDigest()
                                }
                                .font(.caption2.bold())
                                .foregroundColor(item.enabled ? OmniTheme.emerald : OmniTheme.textMuted)
                            }
                            .padding(.vertical, 3)
                        }
                        .onDelete { offsets in
                            let current = vm.memoryStore.items
                            for idx in offsets {
                                vm.memoryStore.delete(id: current[idx].id)
                            }
                            AgentPromptBuilder.activeMemoryDigest = vm.memoryStore.buildPromptDigest()
                        }
                    }
                }
            }
            .navigationTitle("我的长期记忆")
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("关闭") { dismiss() } }
                ToolbarItem(placement: .destructiveAction) {
                    Button("清空") {
                        vm.memoryStore.clearAll()
                        AgentPromptBuilder.activeMemoryDigest = ""
                    }
                }
            }
        }.preferredColorScheme(.dark)
    }
}
#endif
