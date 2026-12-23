<div align="center">

# OmniLive

**Obsidian Titanium · 全双工实时多模态 AI 手机客户端（Android 原生 · iOS 原生 · Web PWA）**

原生直连 **MOSS-Live / Gemini Live / OpenAI Realtime / 通义千问 Qwen-Omni / 豆包 Realtime / 自定义 WSS**  
「曜石钛金 · 极光玻璃」视觉体系 · UDF/MVVM 单向数据流架构 · 离线 KaTeX/Mermaid 交互白板 · 跨 App 灵动胶囊与鎏金圈画 · 高精度 AI 手机操控

[![Version](https://img.shields.io/badge/release-v3.1.0-E5C98B?style=flat-square)](https://github.com/chensl139-ok/omnilive-app/releases/latest)
[![Android](https://img.shields.io/badge/Android-Kotlin%20UDF%20APK-34D399?style=flat-square&logo=android&logoColor=white)](https://github.com/chensl139-ok/omnilive-app/releases/latest)
[![iOS](https://img.shields.io/badge/iOS-SwiftUI%20%2B%20ReplayKit%20IPA-60A5FA?style=flat-square&logo=apple&logoColor=white)](https://github.com/chensl139-ok/omnilive-app/releases/latest)
[![Tests](https://img.shields.io/badge/Tests-79%20Passed-2DD4BF?style=flat-square)](#源码编译与自动化测试)
[![Zero Key](https://img.shields.io/badge/Security-Zero%20Embedded%20API%20Keys-F59E0B?style=flat-square)](#安全与隐私说明)

[下载 v3.1.0 安装包 (Android APK / iOS IPA)](https://github.com/chensl139-ok/omnilive-app/releases/latest) · [实机视觉效果](#实机视觉与交互效果) · [v3.1 视觉与架构升级](#v310-旗舰视觉与架构升级) · [技术架构](#udf--mvvm-双端架构) · [安装指南](#安装与使用指南)

</div>

---

## 实机视觉与交互效果

### 1. 「曜石钛金 · 极光玻璃」旗舰视觉（Redmi K70 Pro · Android 16 实机截图）

<div align="center">
<table>
  <tr>
    <td align="center" width="33%">
      <img src="docs/images/v310-home-obsidian.png" alt="OmniLive v3.1 曜石钛金主界面" width="250" /><br />
      <sub><b>曜石钛金主界面 & 极光折射球 2.0</b><br/>钛金刻度轨道环、矢量 Bento 场景卡（零 Emoji 杂乱）、悬浮磨砂底部胶囊 Dock</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/images/v310-stage-board-svg.png" alt="离线 AI 交互白板 KaTeX 与 Mermaid SVG" width="250" /><br />
      <sub><b>离线 AI 交互白板（KaTeX + Mermaid SVG）</b><br/>纯离线渲染 LaTeX 公式卡片与自动引号修复深色 Mermaid 矢量流程图</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/images/v310-live-call.png" alt="实时通话字幕流与矢量操作条" width="250" /><br />
      <sub><b>全双工实时字幕流 & 矢量操作条</b><br/>实时字幕、可收起白板恢复栏、通话内音色秒切、相册识图与随时打断</sub>
    </td>
  </tr>
  <tr>
    <td align="center" width="33%">
      <img src="docs/images/v310-stage-prompt.png" alt="AI 交互决策卡" width="250" /><br />
      <sub><b>AI 交互决策卡（触控 + 口头免手选）</b><br/>01/02/03 鎏金编号卡片，支持点击或直接开口说「选第 1 个 / 取消」</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/images/v310-dynamic-hud.png" alt="跨 App 单行灵动胶囊 HUD" width="250" /><br />
      <sub><b>跨 App 曜石单行灵动胶囊 HUD</b><br/>4 柱实时音频律动条，圈画 / 清标 / 静音 / 打断 / 回App / 急停严格单行呈现</sub>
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

## v3.1.0 旗舰视觉与架构升级

### 全量视觉重构（Obsidian Titanium & Liquid Aurora）
- **曜石黑底与香槟钛金层次**：全面摒弃传统暗蓝卡片与杂乱系统 Emoji，采用纯黑曜石 OLED 景深画布（`#04060C`）、1px 顶部高光玻璃描边与香槟钛金（`#E5C98B`）主层级视觉语言。
- **极光折射声纹球 2.0（`VoiceOrbView`）**：双端统一重构为 7 层光学渲染——精密 24 刻度钛金轨道环、动态声学波纹、三层反向谐波极光流体、曜石折射内核与左上光学月牙高光。
- **矢量 Bento 启动台 & 悬浮磨砂 Dock**：所有场景卡采用定制矢量 Icon Squircle + 分类微标签（`VISION / SCREEN / BOARD / LASSO / AGENT / SYSTEM`），底部收拢为悬浮磨砂胶囊 Dock。
- **体验细节精修**：
  - 交互白板新增单趟非重叠词法 **Mermaid 自动引号预处理器（`sanitizeMermaidCode`）** 与 `suppressErrorRendering: true`，含公式/括号节点（如 `D[信号 f(t) 与每个频率做内积]`）100% 稳定渲染为深色矢量 SVG 流程图。
  - 跨 App 灵动胶囊全按钮强制单行渲染（`isSingleLine = true`），6 按钮全开时「急停」零换行。

### 双端架构升级（Clean UDF + MVVM）
- **Android 架构重构**：引入 **`core/DesignTokens.kt`**、**`core/OmniCallUiState.kt`**、**`core/SessionCoordinator.kt`**（纯 JVM 可单测 `StateFlow` / `SharedFlow` 状态机）与 **`core/OmniViewModel.kt`**，`MainActivity.kt` 从 1,276 行精简为 ~550 行纯声明式视图绑定层，配置变更不丢状态，彻底消除零散状态布尔位。
- **iOS 架构同步升级**：新增 **`Sources/Core/CallSessionStore.swift`**（纯 Foundation 可单测 UDF 状态机）与 **`Sources/iOS/OmniTheme.swift`**（与 Android 像素级一致的曜石钛金 SwiftUI 设计系统）。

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

前往 [**GitHub Releases**](https://github.com/chensl139-ok/omnilive-app/releases/latest) 下载 `v3.1.0` 最新版本：

1. **Android 手机**：下载 `OmniLive-android-v3.1.0.apk` 直接安装。
   - 打开 App → 点击顶部盾牌图标进入「4 项环境就绪检查」或点右上角设置填入你的 API Key 并一键测速。
   - 如需跨 App 灵动胶囊、圈画提问与 AI 操控，按提示开启系统无障碍中的 **「OmniLive AI 手机操控服务」**。
   - 轻点极光声纹球、绿色「通话」键或任意 Bento 场景卡即可开始实时对话、白板讲题、圈画提问或手机操控。
2. **iPhone（iOS 16+）**：下载 `OmniLive-ios-v3.1.0-unsigned.ipa`。
   - 使用 **Sideloadly / AltStore / 爱思助手** 签入个人 Apple ID 安装到手机，或在 macOS Xcode 中打开 `ios-app/OmniLive.xcodeproj` 真机运行。
   - 同步支持全双工蓝牙通话、离线 KaTeX/Mermaid 交互白板、圈画提问、历史归档、实时 H.264 镜头推流与 ReplayKit 全屏广播。

### 方式二：源码编译与自动化测试

```bash
# Android 原生（Kotlin + UDF/MVVM + 48 项 JUnit/MockWS 单测）
cd android-app
./gradlew testDebugUnitTest assembleDebug

# iOS 原生 Core（Swift + CallSessionStore + 20 项自动化验证）
cd ios-app
swift run OmniLiveCoreVerify
brew install xcodegen && xcodegen generate && ./build-ipa.sh

# Web PWA + Python 异步网关（11 项 pytest 测试）
pytest -v tests/
chmod +x start.sh && ./start.sh
```

---

## 安全与隐私说明

- **零硬编码密钥（Zero Embedded Keys）**：本仓库源码以及所有公开发布的 `.apk` / `.ipa` 安装包均**不包含任何 API Key**；所有密钥由用户在设备端自行填写，仅保存在本机 `SharedPreferences` / iOS `UserDefaults`。
- **发包全量扫描审计**：每次构建与发布均会对 Git 变更以及拆包后的 APK/IPA 二进制产物执行关键字审计，确保凭据零泄露。
- **操控硬安全红线**：内置 `PhoneSafetyGuard` 支付/充值/密码/删号硬护栏、`PasteGuard` 剪贴板防污染保护与口头「停」/悬浮「急停」秒停机制。
