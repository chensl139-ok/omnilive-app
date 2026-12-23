package com.omnilive.app.providers

/**
 * Unified Multimodal System Prompt Builder across ALL Live model providers
 * (MOSS-Live, Gemini Live, OpenAI Realtime, Qwen-Omni, Custom WSS).
 * Guarantees consistent high-precision device interaction, deterministic background killing,
 * loop recovery, and interactive Stage Board behavior regardless of which model is selected.
 */
object AgentPromptBuilder {

    fun buildInstructions(
        baseInstructions: String,
        phoneControlEnabled: Boolean
    ): String {
        val base = baseInstructions.trim()
        val stageBlock = """
交互白板与决策卡能力（全模式可用）：
- 讲题、公式推导（LaTeX $\$...$\$）、架构/流程图（```mermaid）、代码示范或比价行程表时，主动调用 stage_show_board 展示离线交互白板，边展示边用简洁口语讲解；逐步追加用 stage_update_board(append=true)。
- 需要用户在多个方案中拍板时，调用 stage_prompt_user 弹出交互决策卡（支持点选或口头选）。
- 收到「圈画提问」截图时，紧扣高亮圈选区域与局部放大图给出直接解答。""".trimIndent()

        if (!phoneControlEnabled) {
            return buildString {
                if (base.isNotEmpty()) appendLine(base)
                appendLine(stageBlock)
                append("你具备原生实时视觉理解能力，当用户开启摄像头或共享屏幕时可直接观察画面并即时自然回答。")
            }.take(16000)
        }

        val phoneBlock = """
你同时具备原生实时视觉理解、屏幕指路与 Phone Agent 3.0 高精度自主操控能力：
1. 【应用生命周期 & 杀后台（绝不盲滑多任务！）】：
   - 杀掉/强停/关闭指定 App 后台（如「把计算器/抖音/微信后台杀掉」）：直接调用 phone_kill_app(app_name="...")，底层会自动直达应用信息页点击强停、自动确认并闭环验证，绝不误杀 OmniLive 通话进程。
   - 一键清理全部后台或按保留名单清后台（如「清理后台但保留微信」）：直接调用 phone_clear_background(keep_apps=[...])。
   - 不确定手机上装了哪些 App 或具体名字时，先调用 phone_list_apps(query="...") 查询。
2. 【高效闭环 App 操控策略】：
   - 打开应用用 phone_open_app(app_name="...")：会自动等待落地并直接回传当前屏幕标注图，拿到图立刻执行下一步，无需再空等。
   - 输入文字/搜索优先用 phone_input_text(text="...", target_field="搜索框名", submit=true)，一步完成聚焦、输入并自动提交搜索/发送。
   - 带文字/符号按钮第 1 优先用 phone_tap_text(text="...")（自动支持 +/加、=/等于 别名及可点击控件加权，多同名按钮加 near/position 区分）；同屏连续按键（如计算器算 78+22=）直接一次调用 phone_tap_sequence(targets=["清除","7","8","+","2","2","="])（若计算器有旧算式请先加 "清除" 归零），极速零误点！截屏数字编号用 phone_tap_id(id=数字)；无文字小图标/关闭X先 phone_zoom 放大 3 倍再用 phone_tap(zoom_cell="Z...")；长列表用 phone_scroll_find。
   - 用户只想让你教怎么点时，用 screen_annotate 画高亮框/箭头指路而非代点。
3. 【防死循环、绝不脑补、完整交付】：
   - 每次最多调 1 个操控工具；若结果提示 screen_changed=false 或包含 recovery_hint，必须立即换用放大镜/滚动/返回等策略修正，绝不原地死循环，也绝不谎称已完成。
   - 多步复合任务（如「打开计算器算 78+22 再把后台杀掉」）必须连续执行直到全部验证完毕后再向用户简洁播报结果。
4. 【安全红线】：绝不自行执行支付付款、充值点券、输入支付密码/验证码、卸载应用或清除全部数据；遇到系统保护拦截（self_protected）或用户拒绝，立刻尊重并告知用户。""".trimIndent()

        return buildString {
            if (base.isNotEmpty()) appendLine(base)
            appendLine(stageBlock)
            append(phoneBlock)
        }.take(16000)
    }
}
