package com.omnilive.app

import com.omnilive.app.phone.PhoneSafetyGuard
import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneSafetyGuardTest {

    @Test
    fun blocksExplicitPaymentAndRechargeButtonsEvenInAutoAll() {
        val cases = listOf(
            "确认支付",
            "立即付款",
            "微信支付",
            "支付宝付款",
            "购买点券",
            "购买进阶版战令",
            "确认转账",
            "注销账号",
            "恢复出厂设置"
        )
        for (label in cases) {
            val v = PhoneSafetyGuard.evaluate("phone_tap_text", JSONObject().put("text", label), label)
            assertTrue("Expected hard guard block for '$label'", v.requiresForceConfirm)
            assertTrue(v.warningMessage.isNotBlank())
        }
    }

    @Test
    fun blocksPriceTaggedGameAndShopButtons() {
        for (price in listOf("¥68", "￥188", "6元首充", "仅需188点券")) {
            val v = PhoneSafetyGuard.evaluate("phone_tap_id", JSONObject().put("id", 7), price)
            assertTrue("Expected price guard block for '$price'", v.requiresForceConfirm)
        }
    }

    @Test
    fun blocksSensitiveCredentialInputs() {
        val v = PhoneSafetyGuard.evaluate(
            "phone_input_text",
            JSONObject().put("text", "123456").put("reason", "输入支付密码")
        )
        assertTrue(v.requiresForceConfirm)
    }

    @Test
    fun allowsNormalFreeGameAndSystemActions() {
        val safeLabels = listOf(
            "开始游戏",
            "免费领取",
            "0元领取",
            "一键领取",
            "确定",
            "收下",
            "点击继续",
            "关于手机",
            "关闭充值弹窗",
            "取消付款"
        )
        for (label in safeLabels) {
            val v = PhoneSafetyGuard.evaluate("phone_tap_text", JSONObject().put("text", label), label)
            assertFalse("Safe action '$label' should NOT be blocked", v.requiresForceConfirm)
        }
    }

    @Test
    fun readOnlyInspectionToolsAreNeverBlocked() {
        val v = PhoneSafetyGuard.evaluate("phone_get_screen", JSONObject().put("reason", "检查充值页面"), "立即支付")
        assertFalse(v.requiresForceConfirm)
    }
}
