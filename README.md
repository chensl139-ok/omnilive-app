<div align="center">

<img src="docs/images/v410-app-icon.png" alt="OmniLive Flagship Icon" width="112" style="border-radius: 26px;" />

# OmniLive

**Obsidian Titanium · Lumina 3.1 全双工实时多模态 AI 手机客户端（Android 原生 · iOS 原生 · Web PWA）**

原生直连 **MOSS-Live / Gemini Live / OpenAI Realtime / 通义千问 Qwen-Omni / 豆包 Realtime / 自定义 WSS**  
**硬件级 Keystore / Keychain 加密** · **跨引擎长期记忆 & 一键继续聊** · **Phone Agent 4.0（0.1 秒系统直调 & 跨页搜索框精准聚焦）** · **控制中心磁贴 / 桌面微件 / iPhone Action Button** · **Lumina 3.1 水晶声纹球**

[![Version](https://img.shields.io/badge/release-v5.0.0-E5C98B?style=flat-square)](https://github.com/chensl139-ok/omnilive-app/releases/latest)
[![Android](https://img.shields.io/badge/Android-Kotlin%20UDF%20APK-34D399?style=flat-square&logo=android&logoColor=white)](https://github.com/chensl139-ok/omnilive-app/releases/latest)
[![iOS](https://img.shields.io/badge/iOS-SwiftUI%20%2B%20ReplayKit%20IPA-60A5FA?style=flat-square&logo=apple&logoColor=white)](https://github.com/chensl139-ok/omnilive-app/releases/latest)
[![Tests](https://img.shields.io/badge/Tests-131%20Passed-2DD4BF?style=flat-square)](#源码编译与自动化测试)
[![Zero Key](https://img.shields.io/badge/Security-Keystore%20%2F%20Keychain%20AES--256-F59E0B?style=flat-square)](#安全与隐私说明)

[下载 v5.0.0 安装包 (Android APK / iOS IPA)](https://github.com/chensl139-ok/omnilive-app/releases/latest) · [v5.0 旗舰升级](#v500-硬件加密--跨引擎长期记忆--phone-agent-40-与系统级直达) · [图标与 Lumina 3.1 动效](#v410-品牌图标与-lumina-31-光学流体动效升级) · [实机视觉效果](#实机视觉与交互效果) · [安装指南](#安装与使用指南)

</div>

---

## v5.0.0 硬件加密 · 跨引擎长期记忆 · Phone Agent 4.0 与系统级直达

- **硬件级密钥保险箱 & 全协议断线重连加固**：
  - **Android Keystore AES-256-GCM（`SecureKeyVault`）** 与 **iOS Keychain（`KeychainSecretVault`）** 加密存储所有 API Key，升级覆盖安装时自动将旧版明文密钥无感迁移至硬件加密存储，磁盘零明文残留。
  - OpenAI Realtime / Gemini Live / Qwen-Omni / 豆包全线同步 `socketReadyForMedia` 握手隔离门控、指数退避自动重连与首音延迟（TTFA）遥测。
- **跨模型长期记忆 & 历史会话一键「继续聊」**：
  - 本机私密结构化记忆库（`UserMemoryStore`），通话中对 AI 说「记住我清后台永远保留微信和支付宝」「我常用高德导航」自动调用 `memory_save` 入库（支持 `memory_forget` / `memory_list`），并在设置 →「我的记忆」中可视化增删、暂停与分类管理，跨 6 大实时模型自动生效。
  - 会话历史归档新增 **「继续聊」** 按钮：一键加载历史上下文摘要与原有对话流，无缝衔接上次讨论。
- **Phone Agent 4.0（0.1 秒原生系统直调 + 跨页假搜索框两阶段聚焦）**：
  - 新增 5 项确定性 OS 原生工具：`phone_toggle_flashlight`（手电筒）、`phone_set_alarm`（闹钟）、`phone_set_timer`（倒计时）、`phone_set_volume`（媒体/闹钟/通话音量）、`phone_navigate`（高德/百度/系统地图一键导航；iOS 同步支持手电筒与苹果地图导航），绕过脆弱点屏，0.1 秒零误差直达。
  - 攻克 HyperOS / 电商 App 假搜索栏点击后延迟弹出的痛点：`phone_input_text` 点击入口后智能轮询等待新页面真实 `EditText` 就绪再输入与提交。
- **零摩擦系统级入口**：
  - **Android**：新增下拉控制中心快捷磁贴（`OmniQuickTileService`）与曜石玻璃桌面微件（`OmniOrbWidgetProvider`，一键发起对话或安全清后台）。
  - **iOS 16+**：内置 `AppIntents`（`StartOmniLiveCallIntent` / `StartOmniVisionIntent`），可直接绑定至 **iPhone Action Button 操作按钮、锁屏快捷组件与 Siri 语音指令**。

---

## v4.1.0 品牌图标与 Lumina 3.1 光学流体动效升级

<div align="center">
  <img src="docs/images/v410-lumina-orb-states.png" alt="Lumina 3.1 四态光学水晶流光球：待机 / 聆听 / 思考 / 回复" width="100%" /><br />
  <sub><b>Lumina 3.1 光学水晶流体声纹球（左→右：待机 Idle · 聆听 Listening · 思考 Thinking · 回复 Speaking）</b><br/>告别粗糙多边形与刻度线，采用 Screen 光学混色、拉伸高斯丝绸流光波与内羽化双半球菲涅尔玻璃折射，与桌面 3D 光学水晶图标 1:1 同源</sub>
</div>

- **全新 3D 光学水晶流光桌面图标**：以深曜石水晶球为载体，内部体渲染交织极光青与兰花紫流光丝带，同步覆盖 **Android Adaptive 自适应图标 + 全密度 Mipmap**、**iOS `Assets.xcassets/AppIcon`（1024×1024）** 与 **Web PWA 图标**。
- **全套应用内矢量图标精修**：全面替换早期实心厚重图标，统一为 `1.75dp` 圆角细线风格（设置、操控、镜头、麦克风、键盘、通话、共享屏幕等）。
- **Lumina 3.1 流体声纹球 & 沉浸式动效**：
  - Android & iOS 双端同步引入时间步长无关（支持 60/90/120Hz OLED）的临界阻尼弹簧声学物理，实时通话态自动隐去球内拥挤文字，呈现纯净无遮挡的流动水晶光球。
  - 新增 **OLED 氛围极光背景层（`AmbientAuroraView`）**、400ms 苹果级缓动弹簧布局切换（`idleDock ↔ liveDock` / 声纹球缩放 / 实时任务脉冲点）与 **5 柱渐变灵动胶囊声波条**。

---

## 实机视觉与交互效果

### 1. 「曜石钛金 · 极简交互」v4.0 实机效果（Redmi K70 Pro · HyperOS 3 / Android 16）

<div align="center">
<table>
  <tr>
    <td align="center" width="33%">
      <img src="docs/images/v400-home-minimal.png" alt="OmniLive v4.0 极简曜石主界面" width="250" /><br />
      <sub><b>极简曜石主界面 & 状态自适应 Dock</b><br/>首页减重 60%+：3 元素极简顶栏、176dp 极光球、2×2 核心场景卡与居中「开始对话」大胶囊</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/images/v400-agent-live-timeline.png" alt="Phone Agent 3.0 实况任务栏与步骤时间线" width="250" /><br />
      <sub><b>Phone Agent 3.0 实况任务流</b><br/>顶部执行状态条 + 左轨 emerald 验证卡（7/7 连续点按 + 强停闭环验证）+ 通话快捷指令</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/images/v400-stage-board.png" alt="离线 AI 交互白板 KaTeX 公式" width="250" /><br />
      <sub><b>离线 AI 交互白板（KaTeX + Mermaid）</b><br/>纯离线渲染 LaTeX 公式卡片与深色 Mermaid 矢量流程图，通话中随时收起/展开</sub>
    </td>
  </tr>
  <tr>
    <td align="center" width="33%">
      <img src="docs/images/v400-provider-gateway.png" alt="6 大实时多模态引擎直连切换" width="250" /><br />
      <sub><b>6 大实时多模态模型直连网关</b><br/>MOSS-Live / Gemini Live / OpenAI Realtime / Qwen-Omni / 豆包 / 自定义 WSS 统一工具调用</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/images/v310-dynamic-hud.png" alt="跨 App 单行灵动胶囊 HUD" width="250" /><br />
      <sub><b>跨 App 曜石单行灵动胶囊 HUD</b><br/>4 柱实时音频律动条，圈画 / 静音 / 打断 / 回App / 急停严格单行呈现</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/images/v310-circle-to-ask.png" alt="跨 App 鎏金圈画提问 Circle-to-Ask" width="250" /><br />
      <sub><b>跨 App 鎏金圈画提问（Circle-to-Ask）</b><br/>在任意应用界面手指圈出重点区域，自动叠加 2 倍清晰局部放大图发给 AI</sub>
    </td>
  </tr>
</table>
</div>

### 2. 高精度 AI 手机操控与支付硬护栏

<div align="center">
<table>
  <tr>
    <td align="center" width="34%">
      <img src="docs/images/v310-phone-guard.png" alt="AI 手机操控与安全中心" width="240" /><br />
      <sub><b>AI 操控 & 安全护栏中心</b><br/>支付/充值/密码硬护栏、PasteGuard 剪贴板防污染、喊「停」秒级急停与审计轨迹</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/images/demo-som-precision.jpg" alt="Set-of-Mark 全屏精准标注" width="100%" /><br />
      <sub><b>Set-of-Mark + 非遮挡等比网格</b><br/>离线中文 OCR + 无障碍树融合外置标号</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/images/demo-sniper-zoom.jpg" alt="3倍原生高清放大狙击镜" width="100%" /><br />
      <sub><b>3 倍原生高清狙击镜（Z1~Z36）</b><br/>小图标 / 头像 / 叉号自动放大纠偏一次命中</sub>
    </td>
  </tr>
</table>
</div>

---

## v4.0.0 极简旗舰界面 · Phone Agent 3.0 与点按精度 3.0

### 1. 首页极简减负（Android & iOS 双端统一）
- **视觉元素精简 60%+**：顶部收拢为 3 元素极简导航（模型切换胶囊 + 手机操控指示圆钮 + 设置），将「环境检查 / 会话历史 / 协议日志」收纳至设置面板快捷工具条。
- **状态自适应底部 Dock**：待机态仅展示「历史 + 居中 `开始对话` 渐变大胶囊 + 键盘」三项核心入口（彻底消除 4 颗置灰不可用按钮），接通瞬间平滑切换为 5 键实况通话 Dock。
- **实时任务中控条 & 左轨步骤卡**：操控执行期间实时流式展示 `STEP 01..N` 进度脉冲与一键「急停」，字幕流内以左轨验证卡清晰呈现工具状态与结果，并配备通话内一键快捷操控指令条。

### 2. Phone Agent 3.0（确定性杀后台与跨模型统一操控）
- **确定性应用强停 (`phone_kill_app`)**：通过 `AppResolver`（80+ 中英文别名 + `PackageManager` 实时查询）解析包名，直达系统应用信息页定位「强行停止/结束运行」，自动识别二次确认弹窗（`button1`）、幂等短回路检测（已停则立即返回 `already_stopped`）并闭环校验按钮置灰与进程退出。
- **零误杀确定性清后台 (`phone_clear_background`)**：支持 `keep_apps` 保留名单，内置不可绕过的自保护墙（硬拦截 `com.omnilive.app`、系统桌面、输入法、安全中心），并规避 HyperOS 层叠最近任务卡片遮挡误杀，实机验证清理后 **OmniLive 进程、无障碍服务与实况通话 100% 存活**。
- **防死循环守卫 (`AgentLoopGuard`) & 跨厂商视觉回传统一**：检测连续停滞、A↔B 震荡并注入策略纠偏建议；统一 MOSS-Live / OpenAI Realtime / Qwen-Omni / Gemini Live 的工具串行锁（`toolMutex`）与最新截屏多模态回传，同时加固断线重连握手期间媒体帧竞态防护。

### 3. 点按精度 3.0（Tap Precision 3.0 — 根治点偏与漏点）
- **状态栏窗口隔离 & 全树无障碍优先**：过滤顶部状态栏与底部导航条 `TYPE_SYSTEM` 窗口，杜绝状态栏抢占前景应用窗口层，完整采集底部键盘/菜单栏全部可点击原生控件并按截图物理像素 1:1 归一化。
- **符号别名与可点击加权 (`TapPrecisionEngine`)**：自动映射 `+↔加`、`=↔等于`、`×↔乘`、`÷↔除`、`AC↔清除`，单数字/符号防误匹配时间或算式串，原生可点击控件享有 `+30` 权重超越静态标题与 OCR。
- **磁吸防偏移校准（Magnetic Snap）**：当视觉模型输出坐标轻微偏移到按钮边缘或死缝时，自动吸附至目标按钮几何中心（实机验证计算器边缘偏点 `(0.305, 0.780)` 精准磁吸至数字 `5` 中心 `(0.389, 0.749)`）；3D 游戏场景自动静默关闭，等距歧义间隙绝不乱猜。
- **同屏极速连点 (`phone_tap_sequence`) & 控件文本指纹校验**：计算器等连续按键单轮工具调用一次完成（实机 `清除→7→8→+→2→2→=` **7/7 一次零误差命中**），通过无障碍文本/状态指纹根治微小画面变化误报未生效问题。

---

## UDF / MVVM 双端架构

```mermaid
flowchart TB
    subgraph UI["Declarative UI Layer (Obsidian Titanium)"]
        A1["Android MainActivity + ViewBinding<br/>repeatOnLifecycle(STARTED)"]
        I1["iOS ContentView + OmniTheme<br/>SwiftUI @StateObject"]
    end

    subgraph State["Unidirectional Data Flow (UDF) Core (100% Unit-Testable)"]
        SC["Android: OmniViewModel → SessionCoordinator<br/>StateFlow&lt;OmniCallUiState&gt; + SharedFlow&lt;UiEffect&gt;"]
        IS["iOS: LiveCallViewModel → CallSessionStore<br/>CallSessionState + VoiceSafetyRouteResult"]
    end

    subgraph Engines["Multimodal & Stage Engines"]
        AD["6 Live Adapters<br/>MOSS · Gemini · OpenAI · Qwen · Doubao · Custom"]
        AV["Full-Duplex Audio + Camera2/AVCapture + ScreenShare/ReplayKit"]
        ST["Stage Engine<br/>Offline KaTeX/Mermaid Board · Prompts · Lasso · HUD · Phone Agent"]
    end

    UI -->|"User Intents / Gestures"| State
    State -->|"Immutable State + One-Shot Effects"| UI
    State <-->|"Events / Tool Calls / Voice Safety Loop"| Engines
```

---

## 支持的 Live 模型厂商（内置 6 大直连适配器）

| 厂商 | 协议 / 端点 | 全双工语音 | 实时视频流 | 拍照/圈画/相册 | 动态音色 | 实时打断 |
| :--- | :--- | :---: | :---: | :---: | :---: | :---: |
| **MOSS-Live** (`moss-live-1.1` / `1.0` / 同传) | `wss://api.mosi.cn/v1/realtime` (`tagged-v1` + 精确播放回执) | 16k↑ / 48k↓ | ✅ VP8 / H.264 | ✅ | ✅ 账号实时拉取 | ✅ |
| **Google Gemini Live** | `BidiGenerateContent` v1beta | 16k↑ / 24k↓ | ✅ JPEG 1fps | ✅ | 预置 5 音色 | ✅ |
| **OpenAI Realtime** | `wss://api.openai.com/v1/realtime`（兼容 GA & Beta） | 自动重采样 24k | — | ✅ | 预置 8 音色 | ✅ |
| **通义千问 Qwen-Omni** | `wss://dashscope.aliyuncs.com/api-ws/v1/realtime` | 16k↑ / 24k↓ | ✅ JPEG 1fps | ✅ | 预置 4 音色 | ✅ |
| **豆包 Realtime** | `wss://openspeech.bytedance.com/api/v3/realtime/dialogue`（v3 二进制帧） | 16k↑ / 24k↓ | — | — | 火山音色 | ✅ |
| **自定义 Live 接入** | 任意 OpenAI Realtime 兼容 WSS（智谱 GLM / StepFun / 自建网关） | 可选采样率 | — | ✅ | 自定义 | ✅ |

---

## 安装与使用指南

### 方式一：直接下载安装包（推荐）

前往 [**GitHub Releases**](https://github.com/chensl139-ok/omnilive-app/releases/latest) 下载 `v5.0.0` 最新版本：

1. **Android 手机**：下载 `OmniLive-android-v5.0.0.apk` 直接安装。
   - 打开 App → 点击右上角设置填入你的 API Key 并一键测速（通过 Android Keystore AES-256-GCM 硬件加密存储；内置「环境检查 / 我的记忆 / 会话历史 / 协议日志」快捷入口）。
   - 如需跨 App 灵动胶囊、圈画提问与 Phone Agent 4.0 操控/杀后台，按提示开启系统无障碍中的 **「OmniLive AI 手机操控服务」**。
   - 支持从下拉控制中心添加 **「OmniLive 对话」磁贴**，或在桌面添加 **曜石玻璃快捷微件**，一键发起对话或安全清后台。
2. **iPhone（iOS 16+）**：下载 `OmniLive-ios-v5.0.0-unsigned.ipa`。
   - 使用 **Sideloadly / AltStore / 爱思助手** 签入个人 Apple ID 安装到手机，或在 macOS Xcode 中打开 `ios-app/OmniLive.xcodeproj` 真机运行。
   - 同步支持 Apple Keychain 硬件加密、长期记忆管理、历史会话一键「继续聊」、手电筒/苹果地图直调、离线 KaTeX/Mermaid 白板、实时 H.264 镜头推流、ReplayKit 全屏广播以及 **iPhone Action Button / Siri AppIntents 直达**。

### 方式二：源码编译与自动化测试

```bash
# Android 原生（Kotlin + UDF/MVVM + Phone Agent 4.0 + 90 项 JUnit/MockWS 单测）
cd android-app
./gradlew testDebugUnitTest assembleDebug

# iOS 原生 Core（Swift + KeychainVault + UserMemoryStore + 30 项自动化验证）
cd ios-app
swift run OmniLiveCoreVerify
brew install xcodegen && xcodegen generate && ./build-ipa.sh

# Web PWA + Python 异步网关（11 项 pytest 测试）
pytest -v tests/
chmod +x start.sh && ./start.sh
```

---

## 安全与隐私说明

- **零硬编码密钥 & 硬件级落盘加密**：本仓库源码以及所有公开发布的 `.apk` / `.ipa` 安装包均**不包含任何 API Key**；用户在本机填写的密钥自动经由 **Android Keystore AES-256-GCM** 或 **iOS Keychain** 硬件加密存储，旧版升级自动无感加密迁移。
- **发包全量扫描审计**：每次构建与发布均会对 Git 变更以及拆包后的 APK/IPA 二进制产物执行关键字审计，确保凭据零泄露。
- **操控硬安全红线**：内置 `PhoneSafetyGuard` 支付/充值/密码/删号硬护栏、`PasteGuard` 剪贴板防污染保护与口头「停」/悬浮「急停」秒停机制。
