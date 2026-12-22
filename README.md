<div align="center">

# 🌌 OmniLive

**全双工实时多模态 AI 手机客户端（Android 原生 · iOS 原生 · Web PWA）**

支持原生直连 **MOSS-Live / Gemini Live / OpenAI Realtime / 通义千问 Qwen-Omni / 豆包 Realtime / 自定义 WSS**  
全双工蓝牙随时打断 · 实时镜头 / 跨屏 VP8 & H.264 视觉理解 · 离线中文 OCR + Set-of-Mark + 3 倍狙击镜 + 支付硬护栏手机操控

[![Version](https://img.shields.io/badge/release-v2.0.0-38BDF8?style=flat-square)](https://github.com/chensl139-ok/omnilive-app/releases/latest)
[![Android](https://img.shields.io/badge/Android-Kotlin%20Native%20APK-10B981?style=flat-square&logo=android&logoColor=white)](https://github.com/chensl139-ok/omnilive-app/releases/latest)
[![iOS](https://img.shields.io/badge/iOS-SwiftUI%20%2B%20ReplayKit%20IPA-818CF8?style=flat-square&logo=apple&logoColor=white)](https://github.com/chensl139-ok/omnilive-app/releases/latest)
[![Zero Key](https://img.shields.io/badge/Security-Zero%20Embedded%20API%20Keys-F59E0B?style=flat-square)](#安全与隐私说明)
[![iOS CI](https://img.shields.io/badge/iOS%20CI-GitHub%20Actions-22C55E?style=flat-square&logo=githubactions&logoColor=white)](https://github.com/chensl139-ok/omnilive-app/actions/workflows/build-ios-ipa.yml)

[⬇️ 下载 v2.0.0 安装包 (Android APK / iOS IPA)](https://github.com/chensl139-ok/omnilive-app/releases/latest) · [📱 v2.0 页面 Demo](#-页面-demo-与实机效果) · [🚀 v2.0 重磅升级](#-v200-大版本升级亮点) · [🎯 操控引擎](#-高精度-ai-手机操控引擎android) · [🛠️ 安装指南](#-安装与使用指南)

</div>

---

## 📱 页面 Demo 与实机效果

### 1. OmniLive v2.0.0 旗舰界面（Redmi K70 Pro · Android 16 实机截图）

<div align="center">
<table>
  <tr>
    <td align="center" width="33%">
      <img src="docs/images/demo-home.png" alt="OmniLive v2.0 主界面" width="250" /><br />
      <sub><b>主界面 · 声纹球 & 快捷场景启动台</b><br/>互斥双舞台零重叠、6 张可自定义/长按编辑快捷场景卡</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/images/demo-settings-test.png" alt="多厂商完整设置与一键测速" width="250" /><br />
      <sub><b>多厂商完整配置 · 一键连通测速</b><br/>支持语种/灵敏度/豆包/自定义参数，一键测速同步 27 音色</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/images/demo-phone-agent.png" alt="手机操控与支付硬护栏" width="250" /><br />
      <sub><b>Phone Agent 2.0 & 支付硬护栏</b><br/>支持滚动查找/长按/拖拽，支付与删号强制弹窗拦截</sub>
    </td>
  </tr>
  <tr>
    <td align="center" width="33%">
      <img src="docs/images/demo-screenshare.png" alt="实时屏幕共享 VP8 8fps" width="250" /><br />
      <sub><b>全屏实时共享 · 横竖屏热切换</b><br/>适配 Android 14–16 单 VirtualDisplay resize，稳定 8fps</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/images/demo-live-voice.png" alt="通话中秒切音色" width="250" /><br />
      <sub><b>通话中秒切音色（27+ 动态声线）</b><br/>边聊边切音色无需重连，支持自定义人设与克隆声线</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/images/demo-history.png" alt="会话历史归档与 Markdown 导出" width="250" /><br />
      <sub><b>本机会话历史归档 & 回看</b><br/>自动保存最近 50 场对话与操控步骤，支持检索与导出 Markdown</sub>
    </td>
  </tr>
</table>
</div>

### 2. 高精度 AI 手机操控实测（3D 游戏复杂界面）

<div align="center">
<table>
  <tr>
    <td align="center" width="52%">
      <img src="docs/images/demo-som-precision.jpg" alt="Set-of-Mark 全屏精准标注" width="100%" /><br />
      <sub><b>Set-of-Mark（#1..#N）+ 非遮挡等比网格（A1~P8）</b><br/>本地中文拆词 OCR + 无障碍图标控件 + 视觉红点/叉号融合标注，外置编号绝不遮挡按钮文字</sub>
    </td>
    <td align="center" width="48%">
      <img src="docs/images/demo-sniper-zoom.jpg" alt="3倍原生高清放大狙击镜" width="100%" /><br />
      <sub><b>3 倍原生高清放大狙击镜（Z1~Z36）</b><br/>针对左上角头像、关闭 X、红点等无文字小图标原图裁剪放大 3 倍，配合红十字纠偏实现 ±20px 一次命中</sub>
    </td>
  </tr>
</table>
</div>

---

## 🚀 v2.0.0 大版本升级亮点

- **🧭 互斥双舞台旗舰交互（彻底根治重叠）**：主界面采用互斥「快捷场景启动台 / 实时对话与操控步骤流」切换架构，挂断后保留完整对话并支持一键「← 返回快捷场景」与「复制对话」；通话中提供横向扩展操作条（音频路由 · 共享屏幕 · 相册识图 · 换音色 · 急停）。
- **🗂️ 本机会话历史归档 & 自定义快捷场景**：自动将每场通话（含消息、AI 操控步数与用量统计）原子落盘（保留 50 场），支持关键词搜索、一键回看、复制 Markdown；快捷场景卡支持「+ 自定义」与长按编辑/删除/恢复默认。
- **⚡ 多厂商设置补齐 + 一键连通性测试**：完整补齐 MOSS-Live（称呼/语种/打断灵敏度）、豆包 Realtime（AppID/AppKey/ResourceID）、OpenAI（GA/Beta）与自定义 WSS（鉴权/采样率）配置；提供一键测速并在 MOSS-Live 下实时同步账号全部音色。
- **🛡️ Phone Agent 2.0 + 支付/充值硬护栏**：
  - 新增 `phone_scroll_find`（自动翻页查找并点击）、`phone_long_press`（长按菜单）、`phone_drag`（拖拽/滑块）。
  - **硬安全护栏（`PhoneSafetyGuard`）**：即便开启「全自动免确认」，遇到支付、点券充值、转账、密码/验证码、注销/删号等高危目标仍强制弹窗由用户确认。
  - **动态岛悬浮控制条 & 内联操控卡片**：跨 App 操控时顶部悬浮 `静音 / 打断 / 回App / 急停` 控制条，对话流内实时渲染可追踪的 AI 操控步骤卡片。
- **📺 稳定性与实时视觉大修**：
  - **Android 14–16 屏幕共享热旋转**：采用单 `VirtualDisplay.resize()` + `Surface` 切换方案，竖屏 ↔ 横屏游戏（如王者荣耀）无缝热切换不崩溃，严格锁定 ~8fps 不抢占语音带宽。
  - **断网自动重连 & 音频焦点**：通话中断线自动指数退避重连（`1s → 2.5s → 5s`）；引入 `AudioFocusRequest`，来电自动静音暂停、挂断自动恢复。
  - **多模态相册识图**：Android（`PickVisualMedia`）与 iOS（`PhotosPicker`）均支持通话中直接从相册选图发给 AI 实时问答。

---

## 🔌 支持的 Live 模型厂商（内置 6 大直连适配器）

| 厂商 | 协议 / 端点 | 全双工语音 | 实时视频流 | 拍照/相册识图 | 动态音色 | 实时打断 |
| :--- | :--- | :---: | :---: | :---: | :---: | :---: |
| **MOSS-Live** (`moss-live-1.1` / `1.0` / 同传) | `wss://api.mosi.cn/v1/realtime` (`tagged-v1` + 精确播放回执) | 16k↑ / 48k↓ | ✅ VP8 / H.264 | ✅ | ✅ 账号实时拉取 | ✅ |
| **Google Gemini Live** | `BidiGenerateContent` v1beta | 16k↑ / 24k↓ | ✅ JPEG 1fps | ✅ | 预置 5 音色 | ✅ |
| **OpenAI Realtime** | `wss://api.openai.com/v1/realtime`（兼容 GA & Beta） | 自动重采样 24k | — | ✅ | 预置 8 音色 | ✅ |
| **通义千问 Qwen-Omni** | `wss://dashscope.aliyuncs.com/api-ws/v1/realtime` | 16k↑ / 24k↓ | ✅ JPEG 1fps | ✅ | 预置 4 音色 | ✅ |
| **豆包 Realtime** | `wss://openspeech.bytedance.com/api/v3/realtime/dialogue`（v3 二进制帧） | 16k↑ / 24k↓ | — | — | 火山音色 | ✅ |
| **自定义 Live 接入** | 任意 OpenAI Realtime 兼容 WSS（智谱 GLM / StepFun / 自建网关） | 可选采样率 | — | ✅ | 自定义 | ✅ |

---

## 🎯 高精度 AI 手机操控引擎（Android）

```mermaid
flowchart LR
    U["语音/文字/快捷场景"] --> M["Live 多模态大模型"]
    M -->|"列表翻找"| T0["phone_scroll_find<br/>自动翻页查找并直达点击"]
    M -->|"带文字按钮"| T1["phone_tap_text<br/>本地 ML Kit 拆词 OCR + 无障碍树"]
    M -->|"已标号图标"| T2["phone_tap_id<br/>Set-of-Mark #1..#N"]
    M -->|"小图标/头像/叉号"| T3["phone_zoom → Z1~Z36<br/>3倍原生放大狙击"]
    T0 & T1 & T2 & T3 --> G{"PhoneSafetyGuard<br/>支付/充值/删号硬护栏"}
    G -->|"命中高危"| C["强制弹窗人工确认"]
    G -->|"安全放行"| V["智能变化校验 + 点偏自动 3倍放大纠偏"]
    V --> M
```

---

## 🛠️ 安装与使用指南

### 方式一：直接下载安装包（推荐）

前往 [**GitHub Releases**](https://github.com/chensl139-ok/omnilive-app/releases/latest) 下载 `v2.0.0` 最新版本：

1. **Android 手机**：下载 `OmniLive-android-v2.0.0.apk` 直接安装。
   - 打开 App → 点击右上角「⚙️ 设置」填入你自己的 API Key，并点「⚡ 一键测试连通性」验证。
   - 如需 AI 语音操控手机，点右上角「操控」前往系统无障碍设置开启 **「OmniLive AI 手机操控服务」**。
   - 点击声纹球、绿色「通话」键或任意快捷场景卡即可开始全双工实时对话、视觉理解或手机操控。
2. **iPhone（iOS 16+）**：下载 `OmniLive-ios-v2.0.0-unsigned.ipa`。
   - 使用 **Sideloadly / AltStore / 爱思助手** 签入个人 Apple ID 安装到手机，或在 macOS Xcode 中打开 `ios-app/OmniLive.xcodeproj` 真机运行。
   - 同步支持全双工蓝牙通话、历史会话归档、自定义场景卡、一键测速、通话中秒切音色、相册识图、实时摄像头 H.264 推流及 ReplayKit 全屏广播。

### 方式二：从源码本地编译与运行测试

#### Android 原生 App（Kotlin）
```bash
cd android-app
./gradlew testDebugUnitTest assembleDebug   # 含 25 项 JUnit + 本地 MockWebSocket 协议测试
# 输出：android-app/app/build/outputs/apk/debug/app-debug.apk
```

#### iOS 原生 App（SwiftUI + Broadcast Extension）
```bash
cd ios-app
swift run OmniLiveCoreVerify                # 10 项 Swift Core 协议/安全/归档自动化测试
brew install xcodegen && xcodegen generate && ./build-ipa.sh
# 或推送代码到 GitHub 自动触发 .github/workflows/build-ios-ipa.yml 云端编译
```

#### Web PWA + Python 异步网关（电脑 / 局域网体验）
```bash
pytest -v tests/                            # 11 项后端网关自动化测试
chmod +x start.sh && ./start.sh
```

---

## 📁 仓库结构

```text
.
├── android-app/              # 原生 Android 客户端（Kotlin + MediaCodec + ML Kit OCR + Phone Agent 2.0）
├── ios-app/                  # 原生 iOS 客户端（SwiftUI + VideoToolbox H.264 + ReplayKit + Swift Core Tests）
├── backend/ & web/ & tests/  # 跨平台 Web PWA、Python 异步网关与 pytest 测试集
├── docs/images/              # README 实机 Demo 截图
└── .github/workflows/        # GitHub Actions 云端自动构建 iOS IPA
```

---

## 🔒 安全与隐私说明

- **零硬编码密钥（Zero Embedded Keys）**：本仓库源码以及所有公开发布的 `.apk` / `.ipa` 安装包均**不包含任何 API Key**；所有密钥由用户在自己设备端「设置」中填入，仅保存在本机 `SharedPreferences` / iOS `UserDefaults`（网关版保存在 `.env.local` 中且已 gitignore，界面仅显示脱敏掩码）。
- **发包与提交审计**：每次发布与构建前均会对 Git 源码及拆包后的二进制产物进行全量关键字扫描，确保敏感凭据零泄露。
- **操控硬安全红线**：内置 `PhoneSafetyGuard` 支付/充值/密码/删号硬护栏，常驻悬浮「急停」控制条，即便处于全自动模式也不会自动触发任何扣费或破坏性操作。
