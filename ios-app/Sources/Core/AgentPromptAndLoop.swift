import Foundation

/// Unified Multimodal System Prompt Builder across ALL iOS Live model providers
/// (MOSS-Live, Gemini Live, OpenAI Realtime, Qwen-Omni, Custom WSS) — OmniLive v4.0.0.
public enum AgentPromptBuilder {
    public static var activeMemoryDigest: String = ""
    public static var activeContinuationDigest: String = ""

    public static func buildInstructions(
        baseInstructions: String,
        phoneControlEnabled: Bool,
        memoryDigest: String? = nil,
        continuationDigest: String? = nil
    ) -> String {
        let base = baseInstructions.trimmingCharacters(in: .whitespacesAndNewlines)
        let mem = (memoryDigest ?? activeMemoryDigest).trimmingCharacters(in: .whitespacesAndNewlines)
        let cont = (continuationDigest ?? activeContinuationDigest).trimmingCharacters(in: .whitespacesAndNewlines)
        let memoryBlock = """
        长期记忆能力（全模式可用）：
        - 当用户明确表达长期偏好、习惯或控机规则（如「记住我常用高德导航」「清后台留微信」）时，主动调用 memory_save(category, content) 记入本机私密档案；要求忘掉时调用 memory_forget(keyword)。
        """
        let stageBlock = """
        交互白板与决策卡能力（全模式可用）：
        - 遇到讲题、数学公式推导（LaTeX）、架构/流程图（```mermaid）、写代码或做表格总结时，主动调用 stage_show_board 弹出离线交互白板，边展示边用简洁口语讲解；分步追加使用 stage_update_board(append=true)。
        - 需要用户从多个方案中拍板时，调用 stage_prompt_user 弹出交互决策卡（支持点选或口头选）。
        - 收到「圈画提问」截图时，紧扣高亮圈选区域直接给出高价值解答。
        """

        var parts: [String] = []
        if !base.isEmpty { parts.append(base) }
        if !mem.isEmpty { parts.append(mem) }
        if !cont.isEmpty { parts.append(cont) }
        parts.append(memoryBlock)
        parts.append(stageBlock)

        if phoneControlEnabled {
            parts.append("""
            你同时具备实时视觉理解能力（实时摄像头 H.264 / ReplayKit 全屏共享 / 圈画提问）与 iOS Phone Agent 4.0 协同能力：
            - 原生系统工具：phone_toggle_flashlight 开关手电筒、phone_navigate 发起地图导航、phone_open_app 打开常用 App、phone_open_url 打开深链、phone_run_shortcut 运行 Apple 快捷指令自动化、phone_copy_text 复制文本、phone_status 查询电量与音频路由。
            - 触发敏感操作时先简短提示用户在屏幕上点允许或口头说「允许」；如连续操作未达预期请切换方案，绝不原地死循环或谎称成功。
            - 安全红线：绝不自行执行支付付款、充值、输入密码/验证码或删除重要数据。
            """)
        } else {
            parts.append("你具备原生实时视觉理解能力，当用户开启摄像头或 ReplayKit 全屏共享时可直接观察画面并即时自然回答。")
        }

        return String(parts.joined(separator: "\n").prefix(16000))
    }
}

public struct AgentStepTrace: Equatable {
    public let toolName: String
    public let signature: String
    public let screenChanged: Bool
    public let ok: Bool
    public let timestampMs: Int64
}

public struct LoopGuardVerdict: Equatable {
    public let stepIndex: Int
    public let stagnant: Bool
    public let oscillating: Bool
    public let budgetWarning: Bool
    public let recoveryHint: String
}

/// Pure Swift Agent Loop & Stagnation Detector mirroring Android Phone Agent 3.0.
public final class AgentLoopGuard {
    private let softStepBudget: Int
    private let idleResetWindowMs: Int64
    private let clockMs: () -> Int64
    private var history: [AgentStepTrace] = []
    private var stepCounter: Int = 0
    private var lastActivityMs: Int64 = 0

    public init(
        softStepBudget: Int = 15,
        idleResetWindowMs: Int64 = 35_000,
        clockMs: @escaping () -> Int64 = { Int64(Date().timeIntervalSince1970 * 1000) }
    ) {
        self.softStepBudget = softStepBudget
        self.idleResetWindowMs = idleResetWindowMs
        self.clockMs = clockMs
    }

    public func reset() {
        history.removeAll()
        stepCounter = 0
        lastActivityMs = 0
    }

    public func recordStep(toolName: String, targetSignature: String, screenChanged: Bool, ok: Bool) -> LoopGuardVerdict {
        let now = clockMs()
        if lastActivityMs > 0 && (now - lastActivityMs) > idleResetWindowMs {
            history.removeAll()
            stepCounter = 0
        }
        lastActivityMs = now
        stepCounter += 1

        let sig = "\(toolName):\(targetSignature.trimmingCharacters(in: .whitespacesAndNewlines).lowercased())"
        history.append(AgentStepTrace(toolName: toolName, signature: sig, screenChanged: screenChanged, ok: ok, timestampMs: now))
        if history.count > 12 { history.removeFirst(history.count - 12) }

        let stagnantSame = history.count >= 2 && history.suffix(2).allSatisfy { !$0.screenChanged && $0.signature == sig }
        let stagnantAny = history.count >= 3 && history.suffix(3).allSatisfy { !$0.screenChanged && $0.toolName != "phone_wait" }
        let stagnant = stagnantSame || stagnantAny

        let oscillating: Bool
        if history.count >= 4 {
            let s = history.suffix(4).map { $0.signature }
            oscillating = (s[0] == s[2] && s[1] == s[3] && s[0] != s[1])
        } else {
            oscillating = false
        }

        let budgetWarning = stepCounter >= softStepBudget
        let hint: String
        if stagnantSame {
            hint = "⚠️ 检测到连续重复执行「\(toolName)」且无状态变化，请立即切换操作策略或询问用户。"
        } else if stagnantAny {
            hint = "⚠️ 连续 3 步操作后均无有效进展，请先重新确认状态或换用快捷指令/决策卡。"
        } else if oscillating {
            hint = "⚠️ 检测到 A↔B 往复震荡，请停止循环并向用户说明卡点。"
        } else if budgetWarning {
            hint = "⚠️ 连续操作已达 \(stepCounter) 步安全软上限，请立即汇报进度并由用户决定是否继续。"
        } else {
            hint = ""
        }

        return LoopGuardVerdict(
            stepIndex: stepCounter,
            stagnant: stagnant,
            oscillating: oscillating,
            budgetWarning: budgetWarning,
            recoveryHint: hint
        )
    }
}
