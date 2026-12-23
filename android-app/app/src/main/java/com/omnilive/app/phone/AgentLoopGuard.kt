package com.omnilive.app.phone

/**
 * Pure JVM-testable Agent Loop & Stagnation Detector (Phone Agent 3.0).
 * Tracks multi-step action history per task burst and injects actionable `recovery_hint`
 * whenever the model repeats a failing gesture, oscillates A <-> B, or exceeds the soft step budget.
 */
data class AgentStepTrace(
    val toolName: String,
    val signature: String,
    val foregroundPkg: String,
    val changed: Boolean,
    val ok: Boolean,
    val timestampMs: Long
)

data class LoopGuardVerdict(
    val stepIndex: Int,
    val stagnant: Boolean,
    val oscillating: Boolean,
    val budgetWarning: Boolean,
    val recoveryHint: String = ""
)

class AgentLoopGuard(
    private val softStepBudget: Int = 15,
    private val idleResetWindowMs: Long = 35_000L,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    private val history = ArrayDeque<AgentStepTrace>()
    private var stepCounter = 0
    private var lastActivityMs = 0L

    @Synchronized
    fun reset() {
        history.clear()
        stepCounter = 0
        lastActivityMs = 0L
    }

    @Synchronized
    fun currentStepCount(): Int = stepCounter

    /**
     * Records a completed tool step and returns a structured loop/stagnation diagnosis.
     */
    @Synchronized
    fun recordStep(
        toolName: String,
        targetSignature: String,
        foregroundPkg: String,
        screenChanged: Boolean,
        ok: Boolean
    ): LoopGuardVerdict {
        val now = clockMs()
        if (lastActivityMs > 0L && (now - lastActivityMs) > idleResetWindowMs) {
            history.clear()
            stepCounter = 0
        }
        lastActivityMs = now
        stepCounter++

        val normSig = "$toolName:${targetSignature.trim().lowercase()}"
        val entry = AgentStepTrace(toolName, normSig, foregroundPkg, screenChanged, ok, now)
        history.addLast(entry)
        while (history.size > 12) history.removeFirst()

        val recent = history.toList()

        // 1. Consecutive stagnant identical/non-changing attempts (>= 2 in a row)
        val stagnantSame = recent.size >= 2 &&
            recent.takeLast(2).all { !it.changed && it.signature == normSig && it.foregroundPkg == foregroundPkg }
        val stagnantAny = recent.size >= 3 &&
            recent.takeLast(3).all { !it.changed && it.foregroundPkg == foregroundPkg && it.toolName != "phone_wait" }
        val stagnant = stagnantSame || stagnantAny

        // 2. A -> B -> A -> B oscillation check (e.g., open dialog -> back -> open same dialog -> back)
        val oscillating = recent.size >= 4 && run {
            val s = recent.takeLast(4).map { it.signature }
            s[0] == s[2] && s[1] == s[3] && s[0] != s[1]
        }

        // 3. Soft step budget exceeded
        val budgetWarning = stepCounter >= softStepBudget

        val hint = when {
            stagnantSame ->
                "⚠️ 检测到连续重复执行「$toolName」且页面未变化！请立即切换策略：改用 phone_scroll_find、phone_zoom 放大瞄准、phone_key(\"back\") 返回上一页，或调用 stage_prompt_user 询问用户。"
            stagnantAny ->
                "⚠️ 连续 3 步操作后当前界面（$foregroundPkg）均无变化，可能处于弹窗遮挡、禁用按钮或列表尽头。请先 phone_get_screen 确认状态或换用不同操作方式。"
            oscillating ->
                "⚠️ 检测到操作在两个步骤之间来回震荡（A↔B 死循环）。请停止重复跳转，重新核对目标或直接向用户汇报当前卡点。"
            budgetWarning ->
                "⚠️ 当前连续操控已执行 $stepCounter 步（达到安全步数软上限）。请立即汇总目前进度并告知用户，或通过 stage_prompt_user 确认是否继续。"
            else -> ""
        }

        return LoopGuardVerdict(
            stepIndex = stepCounter,
            stagnant = stagnant,
            oscillating = oscillating,
            budgetWarning = budgetWarning,
            recoveryHint = hint
        )
    }
}
