import Foundation

/// Pure-Swift tool catalog & URL scheme resolver shared between iOS phone controller & adapters.
public enum IosPhoneToolCatalog {
    public static let appSchemes: [String: String] = [
        "微信": "weixin://",
        "wechat": "weixin://",
        "支付宝": "alipays://",
        "alipay": "alipays://",
        "抖音": "snssdk1128://",
        "douyin": "snssdk1128://",
        "小红书": "xhsdiscover://",
        "xiaohongshu": "xhsdiscover://",
        "淘宝": "taobao://",
        "京东": "openApp.jdMobile://",
        "美团": "imeituan://",
        "高德地图": "iosamap://",
        "高德": "iosamap://",
        "百度地图": "baidumap://",
        "苹果地图": "maps://",
        "地图": "maps://",
        "哔哩哔哩": "bilibili://",
        "b站": "bilibili://",
        "bilibili": "bilibili://",
        "网易云音乐": "orpheus://",
        "qq音乐": "qqmusic://",
        "qq": "mqq://",
        "微博": "sinaweibo://",
        "备忘录": "mobilenotes://",
        "快捷指令": "shortcuts://",
        "shortcuts": "shortcuts://",
        "设置": "App-Prefs://",
        "settings": "App-Prefs://",
        "日历": "calshow://",
        "电话": "tel://",
        "短信": "sms://",
        "邮件": "mailto:",
        "youtube": "youtube://",
        "spotify": "spotify://"
    ]

    public static func resolveIosUrlScheme(for appName: String) -> String? {
        let raw = appName.trimmingCharacters(in: .whitespacesAndNewlines)
        let low = raw.lowercased()
        if let exact = appSchemes[low] { return exact }
        if let partial = appSchemes.first(where: { low.contains($0.key) || $0.key.contains(low) })?.value {
            return partial
        }
        if raw.contains("://") { return raw }
        return nil
    }

    public static func buildShortcutUrl(name: String, inputText: String = "") -> String {
        let encName = name.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) ?? name
        if inputText.isEmpty {
            return "shortcuts://run-shortcut?name=\(encName)"
        }
        let encText = inputText.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) ?? inputText
        return "shortcuts://run-shortcut?name=\(encName)&input=text&text=\(encText)"
    }

    public struct ToolDef {
        public let name: String
        public let description: String
        public let parameters: [String: Any]
        public let mossExecMode: String
        public let readOnly: Bool
    }

    public static let canonicalTools: [ToolDef] = [
        ToolDef(
            name: "phone_status",
            description: "查询当前 iPhone 电量、系统版本、音频输出通道（蓝牙/扬声器）与操控策略。",
            parameters: ["type": "object", "properties": [:]],
            mossExecMode: "sync",
            readOnly: true
        ),
        ToolDef(
            name: "phone_open_app",
            description: "在 iPhone 上通过官方 URL Scheme 打开应用，如微信、支付宝、高德地图、苹果地图、小红书、抖音、淘宝、B站、备忘录、网易云音乐、快捷指令等。",
            parameters: [
                "type": "object",
                "properties": ["app_name": ["type": "string", "description": "应用名称"]],
                "required": ["app_name"]
            ],
            mossExecMode: "async_effect",
            readOnly: false
        ),
        ToolDef(
            name: "phone_open_url",
            description: "在 iPhone 上打开网址、导航或通信链接，例如 https://...、tel:10086、sms:、maps://?q=咖啡厅、iosamap://。",
            parameters: [
                "type": "object",
                "properties": ["url": ["type": "string", "description": "目标 URL 或 Deep Link"]],
                "required": ["url"]
            ],
            mossExecMode: "async_effect",
            readOnly: false
        ),
        ToolDef(
            name: "phone_run_shortcut",
            description: "运行 iPhone 上的 Apple 快捷指令（Shortcuts），可执行设闹钟、导航回家、控制智能家居、记备忘、发消息等系统自动化。",
            parameters: [
                "type": "object",
                "properties": [
                    "shortcut_name": ["type": "string", "description": "快捷指令名称"],
                    "input_text": ["type": "string", "description": "可选传入文本参数"]
                ],
                "required": ["shortcut_name"]
            ],
            mossExecMode: "async_effect",
            readOnly: false
        ),
        ToolDef(
            name: "phone_copy_text",
            description: "将文本复制到 iPhone 剪贴板，方便用户粘贴发送。",
            parameters: [
                "type": "object",
                "properties": ["text": ["type": "string", "description": "文本内容"]],
                "required": ["text"]
            ],
            mossExecMode: "sync",
            readOnly: false
        ),
        // === OmniLive v3.0.0 Mossdive Interactive Stage Tools ===
        ToolDef(
            name: "stage_show_board",
            description: "【离线富媒体交互白板】当需要讲题、推导数学公式（LaTeX $...$ / $$...$$）、画流程图/架构图（```mermaid 代码块）、写代码或做表格总结时，主动调用此工具弹出交互白板，边展示边用语音讲解。",
            parameters: [
                "type": "object",
                "properties": [
                    "title": ["type": "string", "description": "白板顶部标题"],
                    "markdown": ["type": "string", "description": "支持 Markdown、表格、代码块、LaTeX 公式与 ```mermaid 流程图"],
                    "mode": ["type": "string", "description": "可选：rich / math / diagram / code"]
                ],
                "required": ["title", "markdown"]
            ],
            mossExecMode: "sync",
            readOnly: true
        ),
        ToolDef(
            name: "stage_update_board",
            description: "实时更新或追加当前已打开的 AI 交互白板内容。",
            parameters: [
                "type": "object",
                "properties": [
                    "title": ["type": "string", "description": "可选新标题"],
                    "markdown": ["type": "string", "description": "新的 Markdown / LaTeX / Mermaid 内容"],
                    "append": ["type": "boolean", "description": "true 追加，false 整体替换"]
                ],
                "required": ["markdown"]
            ],
            mossExecMode: "sync",
            readOnly: true
        ),
        ToolDef(
            name: "stage_close_board",
            description: "关闭当前 AI 交互白板。",
            parameters: ["type": "object", "properties": [:]],
            mossExecMode: "sync",
            readOnly: true
        ),
        ToolDef(
            name: "stage_prompt_user",
            description: "【交互式决策卡片】当有多个明确方案需要用户决定时，弹出精美选项卡片让用户点选或直接口头选择。",
            parameters: [
                "type": "object",
                "properties": [
                    "title": ["type": "string", "description": "卡片主标题"],
                    "message": ["type": "string", "description": "可选补充说明"],
                    "options": ["type": "array", "items": ["type": "string"], "description": "2~6 个清晰选项"],
                    "allow_voice": ["type": "boolean", "description": "是否允许口头说出选项（默认 true）"]
                ],
                "required": ["title", "options"]
            ],
            mossExecMode: "async_query",
            readOnly: true
        )
    ]

    private static func filteredTools(includePhoneTools: Bool) -> [ToolDef] {
        includePhoneTools ? canonicalTools : canonicalTools.filter { $0.name.hasPrefix("stage_") }
    }

    public static func mossToolsJson(includePhoneTools: Bool = true) -> [[String: Any]] {
        filteredTools(includePhoneTools: includePhoneTools).map { t in
            [
                "type": "function",
                "name": t.name,
                "description": t.description,
                "parameters": t.parameters,
                "execution_mode": t.mossExecMode,
                "read_only": t.readOnly
            ]
        }
    }

    public static func openAiToolsJson(includePhoneTools: Bool = true) -> [[String: Any]] {
        filteredTools(includePhoneTools: includePhoneTools).map { t in
            [
                "type": "function",
                "name": t.name,
                "description": t.description,
                "parameters": t.parameters
            ]
        }
    }

    public static func geminiToolsJson(includePhoneTools: Bool = true) -> [[String: Any]] {
        let decls: [[String: Any]] = filteredTools(includePhoneTools: includePhoneTools).map { t in
            [
                "name": t.name,
                "description": t.description,
                "parameters": t.parameters
            ]
        }
        return [["functionDeclarations": decls]]
    }
}
