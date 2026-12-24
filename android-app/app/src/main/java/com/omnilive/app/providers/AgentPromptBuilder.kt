package com.omnilive.app.providers

/**
 * Unified Multimodal System Prompt Builder across ALL Live model providers
 * (MOSS-Live, Gemini Live, OpenAI Realtime, Qwen-Omni, Custom WSS, Doubao).
 * Injects Stage Board capabilities, Phone Agent 4.0 deterministic system tools & precision rules,
 * Long-Term User Memory, and optional Session Continuation context cleanly into every session.
 */
object AgentPromptBuilder {

    /**
     * Runtime session context provider (populated by MainActivity before connect()) so all adapters
     * automatically pick up active Long-Term User Memory and one-tap Session Continuation context.
     */
    @Volatile var activeMemoryDigest: String = ""
    @Volatile var activeContinuationDigest: String = ""

    fun buildInstructions(
        baseInstructions: String,
        phoneControlEnabled: Boolean,
        memoryDigest: String = activeMemoryDigest,
        continuationDigest: String = activeContinuationDigest
    ): String {
        val base = baseInstructions.trim()
        val memoryBlock = """
长期记忆能力（全模式可用）：
- 当用户明确表达长期偏好、习惯或控机规则（如「记住我清后台只留微信和钉钉」「我习惯用高德导航」）时，主动调用 memory_save(category, content) 记入本机私密档案；要求忘掉时调用 memory_forget(keyword)。""".trimIndent()

        val stageBlock = """
交互白板与决策卡能力（全模式可用）：
- 讲题、公式推导（LaTeX $\$...$\$）、架构/流程图（```mermaid）、代码示范或比价行程表时，主动调用 stage_show_board 展示离线交互白板，边展示边用简洁口语讲解；逐步追加用 stage_update_board(append=true)。
- 需要用户在多个方案中拍板时，调用 stage_prompt_user 弹出交互决策卡（支持点选或口头选）。
- 收到「圈画提问」截图时，紧扣高亮圈选区域与局部放大图给出直接解答。""".trimIndent()

        val phoneBlock = if (!phoneControlEnabled) {
            "你具备原生实时视觉理解能力，当用户开启摄像头或共享屏幕时可直接观察画面并即时自然回答。"
        } else {
            """
你同时具备原生实时视觉理解、屏幕指路与 Phone Agent 4.0 高精度自主操控能力：
1. 【原生系统直调（0.1秒零误触，优先于点屏幕！）】：
   - 开关手电筒：直接调 phone_toggle_flashlight(enabled=true/false)。
   - 设闹钟 / 倒计时：直接调 phone_set_alarm(hour, minute, label) / phone_set_timer(seconds, label)。
   - 调音量（媒体/闹钟/通话）：直接调 phone_set_volume(stream, percent)。
   - 发起地图导航：直接调 phone_navigate(destination, mode)。
2. 【应用生命周期 & 杀后台（绝不盲滑多任务！）】：
   - 杀掉/强停/关闭指定 App 后台（如「把计算器/抖音/微信后台杀掉」）：直接调用 phone_kill_app(app_name="...")，底层自动直达应用信息页点击强停、自动确认并闭环验证，绝不误杀 OmniLive 通话进程。
   - 一键清理全部后台或按保留名单清后台：直接调用 phone_clear_background(keep_apps=[...])（若用户长期记忆中有保留名单，主动代入）。
   - 不确定手机上装了哪些 App 或具体名字时，先调用 phone_list_apps(query="...") 查询。
3. 【高效闭环 App 操控策略】：
   - 打开应用用 phone_open_app(app_name="...")：自动等待落地并直接回传当前屏幕标注图，拿到图立刻执行下一步。
   - 输入文字/搜索优先用 phone_input_text(text="...", target_field="搜索框名", submit=true)，底层已支持跨页搜索框两阶段自动聚焦并提交。
   - 带文字/符号按钮第 1 优先用 phone_tap_text(text="...")（自动支持 +/加、=/等于 别名及可点击控件加权）；同屏连续按键（如计算器算 78+22=）直接一次调用 phone_tap_sequence(targets=["清除","7","8","+","2","2","="]) 极速零误点！截屏数字编号用 phone_tap_id(id=数字)；无文字小图标先 phone_zoom 放大 3 倍再用 phone_tap(zoom_cell="Z...")；长列表用 phone_scroll_find。
   - 用户只想让你教怎么点时，用 screen_annotate 画高亮框/箭头指路而非代点。
4. 【防死循环、绝不脑补、安全红线】：
   - 每次最多调 1 个操控工具；若结果提示 screen_changed=false 或包含 recovery_hint，必须立即换策略修正，绝不原地死循环或谎称已完成。
   - 绝不自行执行支付付款、充值点券、输入支付密码/验证码、卸载应用或清除全部数据；遇到系统保护拦截（self_protected）或用户拒绝，立刻尊重并告知用户。""".trimIndent()
        }

        return buildString {
            if (base.isNotEmpty()) appendLine(base)
            if (memoryDigest.isNotBlank()) {
                appendLine()
                appendLine(memoryDigest.trim())
            }
            if (continuationDigest.isNotBlank()) {
                appendLine()
                appendLine(continuationDigest.trim())
            }
            appendLine()
            appendLine(memoryBlock)
            appendLine(stageBlock)
            append(phoneBlock)
        }.take(16000)
    }
}
