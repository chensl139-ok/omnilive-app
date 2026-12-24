package com.omnilive.app.phone

import org.json.JSONObject

data class SafetyGuardVerdict(
    val requiresForceConfirm: Boolean,
    val matchedKeyword: String = "",
    val warningMessage: String = ""
)

/**
 * Hard financial, payment, credential, destructive-action & protected-process guardrail (Phone Agent 3.0).
 * Even when safetyMode == "auto_all", matching high-risk target labels or tool arguments
 * forces an explicit user confirmation dialog before executing the touch/input gesture.
 */
object PhoneSafetyGuard {

    private val highRiskKeywords = listOf(
        "立即支付", "确认支付", "确认付款", "立即付款", "去付款", "马上付款",
        "微信支付", "支付宝付款", "免密支付", "指纹支付", "刷脸支付",
        "确认充值", "立即充值", "充值点券", "购买点券", "购买进阶", "购买战令",
        "立即购买", "确认购买", "提交订单", "结算付款", "开通会员", "连续包月",
        "确认转账", "立即转账", "发红包", "塞钱进红包",
        "支付密码", "交易密码", "验证码", "银行卡号",
        "注销账号", "永久删除", "恢复出厂", "格式化", "卸载应用", "卸载",
        "清除全部数据", "清除数据", "清除存储", "清空全部"
    )

    // Safe phrases that contain partial substrings (e.g. "免费领取" or "强行停止" should never trigger)
    private val safeExceptions = listOf(
        "免费", "0元", "试玩", "关闭", "取消", "返回", "跳过",
        "结束运行", "强行停止", "强制停止", "清理后台"
    )

    fun evaluate(
        toolName: String,
        args: JSONObject,
        resolvedTargetLabel: String = ""
    ): SafetyGuardVerdict {
        if (toolName in setOf(
                "phone_status", "phone_get_screen", "phone_zoom", "phone_wait",
                "phone_copy_text", "phone_list_apps", "phone_kill_app", "phone_clear_background",
                "phone_toggle_flashlight", "phone_set_alarm", "phone_set_timer", "phone_set_volume",
                "phone_navigate", "memory_save", "memory_forget", "memory_list"
            )
        ) {
            return SafetyGuardVerdict(false)
        }
        val combined = buildString {
            append(resolvedTargetLabel)
            append(' ')
            append(args.optString("text"))
            append(' ')
            append(args.optString("reason"))
            append(' ')
            append(args.optString("url"))
        }.trim()

        if (combined.isEmpty()) return SafetyGuardVerdict(false)
        val norm = combined.lowercase().replace(" ", "")

        val isFreeSafe = safeExceptions.any { norm.contains(it) }
        for (kw in highRiskKeywords) {
            if (norm.contains(kw)) {
                if (isFreeSafe && kw in setOf("立即购买", "确认购买", "开通会员")) continue
                return SafetyGuardVerdict(
                    requiresForceConfirm = true,
                    matchedKeyword = kw,
                    warningMessage = "高危支付/破坏性操作硬护栏触发（命中「$kw」），即便全自动模式也需你亲自确认！"
                )
            }
        }

        val labelOnly = (resolvedTargetLabel.ifBlank { args.optString("text") }).trim()
        if (labelOnly.isNotEmpty() && !isFreeSafe) {
            val priceRegex = Regex("""(¥\s*\d+|￥\s*\d+|\d+\s*元|\d+\s*点券)""")
            val m = priceRegex.find(labelOnly)
            if (m != null) {
                return SafetyGuardVerdict(
                    requiresForceConfirm = true,
                    matchedKeyword = m.value,
                    warningMessage = "检测到含金额/点券按钮（「${m.value}」），硬护栏已拦截，请亲自确认是否继续！"
                )
            }
        }

        return SafetyGuardVerdict(false)
    }

    /**
     * Hard protection against terminating OmniLive itself or core OS processes.
     */
    fun evaluateAppLifecycleGuard(
        packageName: String?,
        appLabel: String,
        selfPackage: String = "com.omnilive.app",
        launcherPackage: String? = null,
        activeImePackage: String? = null
    ): SafetyGuardVerdict {
        val blocked = AppResolver.isProtectedTarget(packageName, appLabel, selfPackage, launcherPackage, activeImePackage)
        return if (blocked) {
            SafetyGuardVerdict(
                requiresForceConfirm = true,
                matchedKeyword = packageName ?: appLabel,
                warningMessage = "系统核心/自身进程保护红线触发：禁止强停「${appLabel.ifBlank { packageName.orEmpty() }}」。"
            )
        } else {
            SafetyGuardVerdict(false)
        }
    }
}
