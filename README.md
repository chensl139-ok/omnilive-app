# OmniLive — 多厂商全双工实时多模态手机 App

一个**移动优先（Mobile-First）PWA 手机 App + Python 异步网关**，通过统一的 `LiveProviderAdapter` 可插拔架构接入各家实时多模态大模型，并已预接入 **MOSS-Live**（`https://platform.moss.cn/`）。

## 支持的 Live 模型厂商（内置 6 大适配器）

| 厂商 | 协议 / 端点 | 语音 | 实时视频流 | 拍照识图 | 动态音色 | 随时打断 |
| :--- | :--- | :---: | :---: | :---: | :---: | :---: |
| **MOSS-Live** (`moss-live-1.1` / `1.0` / 同传) | `wss://api.mosi.cn/v1/realtime` (`tagged-v1` + 精确播放回执) | 16k↑ / 48k↓ | VP8 / H.264 | ✅ | ✅ 账号实时拉取 | ✅ |
| **Google Gemini Live** | `BidiGenerateContent` v1beta | 16k↑ / 24k↓ | JPEG 1fps | ✅ | 预置 5 音色 | ✅ |
| **OpenAI Realtime** | `wss://api.openai.com/v1/realtime` (兼容 GA & Beta) | 自动重采样 24k | — | ✅ | 预置 8 音色 | ✅ |
| **通义千问 Qwen-Omni** | `wss://dashscope.aliyuncs.com/api-ws/v1/realtime` | 16k↑ / 24k↓ | JPEG 1fps | ✅ | 预置 4 音色 | ✅ |
| **豆包 Realtime** | `wss://openspeech.bytedance.com/api/v3/realtime/dialogue` (v3 二进制帧) | 16k↑ / 24k↓ | — | — | 火山音色 | ✅ |
| **自定义 Live 接入** | 任意 OpenAI Realtime 兼容 WSS（如智谱 GLM-Realtime、StepFun 等） | 可选采样率 | — | ✅ | 自定义 | ✅ |

## 快速启动

```bash
cd live-hub-app
chmod +x start.sh
./start.sh
```

启动后会同时监听：
- **本机浏览器**：`http://localhost:8765`
- **手机同 Wi-Fi 访问（HTTPS，自动生成本地证书以开启麦克风/摄像头权限）**：`https://<你的局域网IP>:8443`

## 手机真机使用 & 安装到主屏幕（PWA）

1. 让手机与当前 Mac 连入**同一个 Wi-Fi**。
2. 在手机浏览器打开启动日志里的 `https://<局域网IP>:8443`（或在电脑页面右上角点「📱 手机图标」复制）。
3. 首次打开自签名证书时选择「高级 → 继续前往 / 显示详细信息 → 访问此网站」，并允许麦克风与摄像头权限。
4. **像原生 App 一样使用**：
   - iOS Safari：底部「分享 → 添加到主屏幕」
   - Android Chrome：右上角菜单「安装应用 / 添加到主屏幕」

## 共享屏幕 & AI 语音操控手机

### 1. 屏幕共享（支持画面 + 系统声音）
- **MOSS-Live 1.1 原生屏幕流**：通话中点击底部上方工具条的「**共享屏幕**」，通过 WebCodecs VP8/H.264 推送 `0x06` 屏幕视频流与 `0x07` 屏幕系统音频，并自动切换 `video.stream_focus="screen"`。
- **Android 手机实况投屏给 AI**：连接 USB/无线 ADB 后，点击「**Android 投屏**」，网关实时抓取手机屏幕并在 App 中渲染编码推送给 AI（支持 MOSS-Live / Gemini Live / Qwen-Omni）。
- **iPhone 屏幕共享**：在 Mac 上打开系统自带的「iPhone 镜像」或 QuickTime 录屏窗口，然后在 Mac 浏览器打开 `http://localhost:8765` 点击「共享屏幕」选中 iPhone 窗口即可。

### 2. 双平台 AI 语音操控手机（分级确认安全护栏）
点右上角「🖥️ 操控」图标可打开**手机操控 & 屏幕共享中心**：
- **Android（ADB 完整触控）**：安装 `brew install --cask android-platform-tools` 并开启 USB/无线调试后，支持 AI 语音点击、滑动、返回/主页/音量键、输入文字、打开 30+ 常见应用、读取屏幕截图与 UI 控件坐标。
- **iPhone（Apple 快捷指令 + URL Scheme）**：无需越狱或额外插件，支持 AI 语音打开常见 App（微信、支付宝、高德地图、抖音、小红书、备忘录等）、拨打电话/导航/打开链接、写入剪贴板，以及运行任意 **Apple 快捷指令（Shortcuts）**。
- **分级安全策略**：默认「分级确认」（查屏/滑动/返回自动执行；点击/打字/打开应用/运行快捷指令会在屏幕上弹出确认框，并在通话栏常驻红色「**急停**」按钮随时暂停）。

## 后续打包为原生 iOS / Android App（Capacitor）

项目已在 `capacitor/capacitor.config.json` 预置了 Capacitor 配置。若以后安装了 Node.js 与 Xcode / Android Studio，可直接初始化 Capacitor 将 `web/` 打包为原生 IPA / APK（连接部署好的 Python 网关）。

## 安全说明

- 你的 MOSS API Key 已保存在本地 gitignored 文件 `.env.local` 中，仅运行在本地服务端网关侧，前端浏览器 GET 接口仅返回脱敏后的掩码（`sk-9b1••••1735`）。
- 若你在分享或截图前需要更换密钥，可直接在 App 右上角「⚙️ 设置」或 `.env.local` 中更新，建议在 [platform.moss.cn](https://platform.moss.cn/) 定期轮换 API Key。
