<div align="center">

# 🌌 OmniLive

**全双工实时多模态 AI 手机客户端（Android 原生 · iOS 原生 · Web PWA）**

支持原生直连 **MOSS-Live / Gemini Live / OpenAI Realtime / 通义千问 Qwen-Omni / 豆包 Realtime / 自定义 WSS**  
蓝牙全双工随时打断 · 实时摄像头 & 全屏流视觉理解 · 离线中文 OCR + Set-of-Mark + 3 倍高清狙击镜手机操控

[![Version](https://img.shields.io/badge/release-v1.1.1-38BDF8?style=flat-square)](https://github.com/chensl139-ok/omnilive-app/releases/latest)
[![Android](https://img.shields.io/badge/Android-Kotlin%20Native%20APK-10B981?style=flat-square&logo=android&logoColor=white)](https://github.com/chensl139-ok/omnilive-app/releases/latest)
[![iOS](https://img.shields.io/badge/iOS-SwiftUI%20%2B%20ReplayKit%20IPA-818CF8?style=flat-square&logo=apple&logoColor=white)](https://github.com/chensl139-ok/omnilive-app/releases/latest)
[![Zero Key](https://img.shields.io/badge/Security-Zero%20Embedded%20API%20Keys-F59E0B?style=flat-square)](#安全与隐私说明)
[![iOS CI](https://github.com/chensl139-ok/omnilive-app/actions/workflows/build-ios-ipa.yml/badge.svg)](https://github.com/chensl139-ok/omnilive-app/actions/workflows/build-ios-ipa.yml)

[⬇️ 下载最新安装包 (Android APK / iOS IPA)](https://github.com/chensl139-ok/omnilive-app/releases/latest) · [📱 页面 Demo 展示](#-页面-demo-与实机效果) · [🎯 高精度手机操控原理](#-高精度-ai-手机操控引擎android) · [🚀 快速上手](#-安装与使用指南)

</div>

---

## 📱 页面 Demo 与实机效果

### 1. 原生手机端界面（Android 实机截图）

<div align="center">
<table>
  <tr>
    <td align="center" width="33%">
      <img src="docs/images/demo-home.png" alt="OmniLive 主界面" width="260" /><br />
      <sub><b>主界面 · 实时语音声波球</b><br/>2×2 快捷启动卡、实时对话流、用量回执与一键打断</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/images/demo-providers.png" alt="多厂商 Live 模型切换" width="260" /><br />
      <sub><b>多厂商 Live 模型直连切换</b><br/>内置 6 大实时多模态协议适配器，零中转直连</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/images/demo-phone-agent.png" alt="手机操控与安全中心" width="260" /><br />
      <sub><b>AI 手机操控 & 分级安全中心</b><br/>无障碍状态、三级安全确认策略与实时操作审计</sub>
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

## ✨ 核心特性

- **🗣️ 全双工低延迟语音 + 随时插话打断**：
  - 底层采用 `VOICE_COMMUNICATION` / `AVAudioSession(.voiceChat)` + 硬件回声消除（AEC / NS / AGC），完美支持 **AirPods / Shokz 骨传导 / 蓝牙耳机** 全双工双向通话。
  - **自动语音打断 + 手动一键打断**：AI 播报中直接开口说话或点击「打断」/ 声波球，毫秒级清空播放缓冲并上报已播时长回执（MOSS-Live `playback.stopped`）。
- **👁️ 原生硬件编码实时视觉理解**：
  - **实时摄像头视频流（`0x05`）**：Android `Camera2 + MediaCodec`（VP8 / H.264）与 iOS `AVCaptureSession + VideoToolbox`（H.264）直推实时视频流，支持前后摄切换与补光手电筒。
  - **全屏实时共享（`0x06`）**：Android `MediaProjection` 自动感知物理横竖屏旋转（游戏横屏无缝切换）并按目标帧率（8fps）平滑推流；iOS 通过 `ReplayKit Broadcast Upload Extension` 支持跨 App 全局共享。
- **🤖 多引擎高精度 AI 手机操控（Android 原生无障碍）**：
  - **三级精准点击阶梯**：① 拆词中文 OCR 文字点击（`phone_tap_text`，支持 `near` / `position` / `index` 区分同名按钮）→ ② Set-of-Mark 编号点击（`phone_tap_id`，涵盖无文字原生图标）→ ③ 3 倍高清狙击镜（`phone_zoom` + `Z1~Z36`）。
  - **抗 3D 动画误报校验 + 点偏自动放大纠偏**：联合前台包名、OCR 文字位置重合度与像素差，彻底杜绝游戏背景动画触发的假“已打开”误报；点偏时零额外延迟自动弹出 3 倍放大狙击图。
  - **悬浮急停护栏**：操控其他 App/游戏时顶部常驻可拖拽悬浮条，随时点击「回App」或红色「急停」，并在系统指令层严格拦截付费/充值/密码输入。

---

## 🔌 支持的 Live 模型厂商（内置 6 大直连适配器）

| 厂商 | 协议 / 端点 | 全双工语音 | 实时视频流 | 拍照识图 | 动态音色 | 实时打断 |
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
    U["语音/文字指令"] --> M["Live 多模态大模型"]
    M -->|"带文字按钮"| T1["phone_tap_text<br/>本地 ML Kit 拆词 OCR + 无障碍树<br/>支持 near / position / index"]
    M -->|"已标号控件/图标"| T2["phone_tap_id<br/>Set-of-Mark #1..#N<br/>零误差命中框中心"]
    M -->|"小图标/头像/叉号"| T3["phone_zoom → Z1~Z36<br/>3倍原生分辨率放大狙击<br/>±20px 精准命中"]
    T1 & T2 & T3 --> V["智能变化校验<br/>前台包名 + OCR 重合度 + 像素差"]
    V -->|"点偏 / 未变化"| Z["自动裁剪 3倍放大狙击图<br/>标注红十字落点立即修正"]
    V -->|"界面已切换"| M
    Z --> M
```

---

## 🚀 安装与使用指南

### 方式一：直接下载安装包（推荐）

前往 [**GitHub Releases**](https://github.com/chensl139-ok/omnilive-app/releases/latest) 下载最新版本：

1. **Android 手机**：下载 `OmniLive-android-v1.1.1.apk` 直接安装。
   - 打开 App → 点击右上角「⚙️ 设置」填入你自己的 API Key（支持 MOSS-Live 等 6 家厂商）。
   - 如需 AI 语音操控手机，点右上角「操控」前往系统无障碍设置开启 **「OmniLive AI 手机操控服务」**。
   - 点击底部中间绿色「通话」按钮即可开始全双工实时对话、视觉理解或手机操控。
2. **iPhone（iOS 16+）**：下载 `OmniLive-ios-v1.1.1-unsigned.ipa`。
   - 使用 **Sideloadly / AltStore / 爱思助手** 签入个人 Apple ID 安装到手机，或在 macOS Xcode 中打开 `ios-app/OmniLive.xcodeproj` 真机运行。
   - 支持全双工蓝牙通话、实时摄像头 H.264 推流、ReplayKit 全屏广播以及 iOS URL Scheme / 快捷指令联动。

### 方式二：从源码本地编译

#### Android 原生 App（Kotlin）
```bash
cd android-app
./gradlew testDebugUnitTest assembleDebug
# 输出：android-app/app/build/outputs/apk/debug/app-debug.apk
```

#### iOS 原生 App（SwiftUI + Broadcast Extension）
```bash
cd ios-app
brew install xcodegen
xcodegen generate
./build-ipa.sh
# 或推送代码到 GitHub 自动触发 .github/workflows/build-ios-ipa.yml 云端编译
```

#### Web PWA + Python 异步网关（电脑 / 局域网体验）
```bash
chmod +x start.sh
./start.sh
# 本机访问：http://localhost:8765
# 同 Wi-Fi 手机访问：https://<局域网IP>:8443（支持添加到主屏幕）
```

---

## 📁 仓库结构

```text
.
├── android-app/              # 原生 Android 客户端（Kotlin + MediaCodec + ML Kit OCR + 无障碍操控）
├── ios-app/                  # 原生 iOS 客户端（SwiftUI + VideoToolbox H.264 + ReplayKit 屏幕广播）
├── backend/ & web/           # 跨平台 Web PWA 与 Python 异步网关
├── docs/images/              # README 实机 Demo 截图
└── .github/workflows/        # GitHub Actions 云端自动构建 iOS IPA
```

---

## 🔒 安全与隐私说明

- **零硬编码密钥（Zero Embedded Keys）**：本仓库源码以及所有公开发布的 `.apk` / `.ipa` 安装包均**不包含任何 API Key**；所有密钥由用户在自己设备端「设置」中填入，仅保存在本机 `SharedPreferences` / iOS `UserDefaults`（网关版保存在 `.env.local` 中且已 gitignore，界面仅显示脱敏掩码 `sk-xxxx••••xxxx`）。
- **发包与提交审计**：每次发布与构建前均会对源码及拆包后的二进制产物进行全量关键字扫描，确保敏感凭据零泄露。
- **操控安全红线**：手机操控默认支持「分级确认」，常驻悬浮「急停」按钮，并在系统指令层禁止自动执行付费充值、输入密码/验证码或删除关键数据。
