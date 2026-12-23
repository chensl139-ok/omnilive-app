package com.omnilive.app

import com.omnilive.app.phone.OcrToken
import com.omnilive.app.phone.OmniAccessibilityService
import com.omnilive.app.phone.PhoneAgentController
import com.omnilive.app.phone.ScreenMark
import com.omnilive.app.phone.TapCandidate
import com.omnilive.app.phone.TapPrecisionEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tap Precision 3.0 Unit Test Suite:
 * Covers symbol alias mapping (Calculator +,-,×,÷,=), clickability-weighted ranking,
 * single-digit substring guard, Magnetic Snap-to-Clickable (inside-box, dead-gap pull,
 * ambiguity refusal, 3D game auto-disable), A11y digest change verification, and
 * `phone_tap_sequence` multi-provider schema parity.
 */
class TapPrecisionEngineTest {

    @Test
    fun calculatorOperatorSymbolsExpandToChineseAccessibilityDescriptions() {
        val calcKeypad = listOf(
            TapCandidate("7", 0.14f, 0.56f, clickable = true, source = "a11y"),
            TapCandidate("8", 0.38f, 0.56f, clickable = true, source = "a11y"),
            TapCandidate("加", 0.86f, 0.74f, clickable = true, source = "a11y"),
            TapCandidate("减", 0.86f, 0.65f, clickable = true, source = "a11y"),
            TapCandidate("乘", 0.86f, 0.56f, clickable = true, source = "a11y"),
            TapCandidate("除", 0.86f, 0.47f, clickable = true, source = "a11y"),
            TapCandidate("等于", 0.86f, 0.83f, clickable = true, source = "a11y"),
            TapCandidate("清除", 0.14f, 0.47f, clickable = true, source = "a11y")
        )

        assertEquals("加", TapPrecisionEngine.selectBestTarget("+", calcKeypad).first?.text)
        assertEquals("减", TapPrecisionEngine.selectBestTarget("-", calcKeypad).first?.text)
        assertEquals("乘", TapPrecisionEngine.selectBestTarget("×", calcKeypad).first?.text)
        assertEquals("乘", TapPrecisionEngine.selectBestTarget("*", calcKeypad).first?.text)
        assertEquals("除", TapPrecisionEngine.selectBestTarget("÷", calcKeypad).first?.text)
        assertEquals("等于", TapPrecisionEngine.selectBestTarget("=", calcKeypad).first?.text)
        assertEquals("清除", TapPrecisionEngine.selectBestTarget("AC", calcKeypad).first?.text)
    }

    @Test
    fun hyperOsCalculatorEqualsButtonNeverConfusedWithClickableResultDisplay() {
        // Real Redmi K70 Pro HyperOS Calculator dump: result TextView is clickable with "= 219.433..."
        // while the orange equals button is an ImageView with content-desc="等于".
        val realCalcNodes = listOf(
            TapCandidate("1,200,000÷6,078+22", 0.50f, 0.45f, clickable = true, source = "a11y"),
            TapCandidate("= 219.4333662388943731", 0.53f, 0.50f, clickable = true, source = "a11y"),
            TapCandidate("清除", 0.17f, 0.58f, clickable = true, source = "a11y"),
            TapCandidate("7", 0.17f, 0.67f, clickable = true, source = "a11y"),
            TapCandidate("8", 0.39f, 0.67f, clickable = true, source = "a11y"),
            TapCandidate("2", 0.39f, 0.83f, clickable = true, source = "a11y"),
            TapCandidate("加", 0.83f, 0.83f, clickable = true, source = "a11y"),
            TapCandidate("等于", 0.83f, 0.91f, clickable = true, source = "a11y")
        )
        val (eqPicked, _) = TapPrecisionEngine.selectBestTarget("=", realCalcNodes)
        assertNotNull(eqPicked)
        assertEquals("等于", eqPicked!!.text)
        assertEquals(0.91f, eqPicked.ry, 0.001f)
    }

    @Test
    fun singleDigitQueryNeverFalseMatchesInsideStatusBarTimeOrDisplayResult() {
        val candidates = listOf(
            TapCandidate("17:38", 0.10f, 0.03f, clickable = false, source = "ocr"),
            TapCandidate("78", 0.85f, 0.25f, clickable = false, source = "a11y"),
            TapCandidate("7", 0.14f, 0.56f, clickable = true, source = "a11y")
        )
        val (picked, _) = TapPrecisionEngine.selectBestTarget("7", candidates)
        assertNotNull(picked)
        assertEquals("7", picked!!.text)
        assertEquals(0.56f, picked.ry, 0.001f)

        // If "9" isn't on screen, don't falsely match "19:30"
        val (missing, _) = TapPrecisionEngine.selectBestTarget("9", listOf(
            TapCandidate("19:30", 0.10f, 0.03f, clickable = false, source = "ocr")
        ))
        assertNull(missing)
    }

    @Test
    fun clickableNativeControlBeatsPassiveHeaderWithIdenticalText() {
        val candidates = listOf(
            TapCandidate("蓝牙", 0.20f, 0.08f, clickable = false, source = "a11y"), // top page title
            TapCandidate("蓝牙", 0.20f, 0.08f, clickable = false, source = "ocr"),  // OCR of header
            TapCandidate("蓝牙", 0.50f, 0.42f, clickable = true, source = "a11y")   // actual clickable row!
        )
        val (picked, _) = TapPrecisionEngine.selectBestTarget("蓝牙", candidates)
        assertNotNull(picked)
        assertEquals(0.42f, picked!!.ry, 0.001f)
    }

    @Test
    fun nearAnchorAndPositionalDisambiguationPickIntendedDuplicateButton() {
        val candidates = listOf(
            TapCandidate("战令", 0.20f, 0.30f, clickable = false, source = "a11y"),
            TapCandidate("领取", 0.80f, 0.30f, clickable = true, source = "a11y"),
            TapCandidate("每日任务", 0.20f, 0.65f, clickable = false, source = "a11y"),
            TapCandidate("领取", 0.80f, 0.65f, clickable = true, source = "a11y")
        )
        val (nearTask, count) = TapPrecisionEngine.selectBestTarget("领取", candidates, near = "每日任务")
        assertEquals(2, count)
        assertEquals(0.65f, nearTask!!.ry, 0.001f)

        val (topBtn, _) = TapPrecisionEngine.selectBestTarget("领取", candidates, position = "top")
        assertEquals(0.30f, topBtn!!.ry, 0.001f)
    }

    @Test
    fun magneticSnapCentersInsideBoxHit() {
        val marks = listOf(
            ScreenMark(1, "ui", "7", 0.05f, 0.50f, 0.25f, 0.60f, 0.15f, 0.55f, "B9", clickable = true),
            ScreenMark(2, "ui", "8", 0.30f, 0.50f, 0.50f, 0.60f, 0.40f, 0.55f, "D9", clickable = true),
            ScreenMark(3, "ui", "9", 0.55f, 0.50f, 0.75f, 0.60f, 0.65f, 0.55f, "F9", clickable = true),
            ScreenMark(4, "ui", "加", 0.80f, 0.50f, 0.96f, 0.60f, 0.88f, 0.55f, "H9", clickable = true)
        )
        // Slightly off-center tap inside "8"'s box -> snaps cleanly to center (0.40, 0.55)
        val res = TapPrecisionEngine.magneticSnap(0.32f, 0.59f, marks)
        assertTrue(res.snapped)
        assertEquals("8", res.targetLabel)
        assertEquals(0.40f, res.rx, 0.001f)
        assertEquals(0.55f, res.ry, 0.001f)
    }

    @Test
    fun magneticSnapPullsDeadGapNearMissOntoUniqueNearestButton() {
        val marks = listOf(
            ScreenMark(1, "ui", "搜索", 0.10f, 0.10f, 0.90f, 0.16f, 0.50f, 0.13f, "D3", clickable = true),
            ScreenMark(2, "ui", "WLAN", 0.10f, 0.25f, 0.90f, 0.31f, 0.50f, 0.28f, "D5", clickable = true),
            ScreenMark(3, "ui", "蓝牙", 0.10f, 0.35f, 0.90f, 0.41f, 0.50f, 0.38f, "D7", clickable = true),
            ScreenMark(4, "ui", "显示", 0.10f, 0.45f, 0.90f, 0.51f, 0.50f, 0.48f, "D8", clickable = true)
        )
        // Tap 0.008 below "蓝牙" box in dead padding (far closer to 蓝牙 than 显示 at 0.45) -> unambiguous snap to "蓝牙"!
        val res = TapPrecisionEngine.magneticSnap(0.50f, 0.418f, marks)
        assertTrue(res.snapped)
        assertEquals("蓝牙", res.targetLabel)
        assertEquals(0.38f, res.ry, 0.001f)
    }

    @Test
    fun magneticSnapRefusesAmbiguousEquidistantGapBetweenTwoButtons() {
        val marks = listOf(
            ScreenMark(1, "ui", "取消", 0.05f, 0.80f, 0.44f, 0.88f, 0.245f, 0.84f, "B14", clickable = true),
            ScreenMark(2, "ui", "确定", 0.56f, 0.80f, 0.95f, 0.88f, 0.755f, 0.84f, "F14", clickable = true),
            ScreenMark(3, "ui", "标题", 0.10f, 0.10f, 0.90f, 0.16f, 0.50f, 0.13f, "D3", clickable = true),
            ScreenMark(4, "ui", "说明", 0.10f, 0.20f, 0.90f, 0.26f, 0.50f, 0.23f, "D4", clickable = true)
        )
        // Exact midpoint (0.50, 0.84) between Cancel (right=0.44) and OK (left=0.56) -> distance 0.06 > maxEdgeRadius
        // Also test closer gap (0.48..0.52): midpoint equidistant -> must NOT randomly guess!
        val tightMarks = listOf(
            ScreenMark(1, "ui", "取消", 0.10f, 0.80f, 0.47f, 0.88f, 0.285f, 0.84f, "B14", clickable = true),
            ScreenMark(2, "ui", "确定", 0.53f, 0.80f, 0.90f, 0.88f, 0.715f, 0.84f, "F14", clickable = true),
            ScreenMark(3, "ui", "A", 0.10f, 0.10f, 0.30f, 0.15f, 0.20f, 0.125f, "B2", clickable = true),
            ScreenMark(4, "ui", "B", 0.60f, 0.10f, 0.80f, 0.15f, 0.70f, 0.125f, "F2", clickable = true)
        )
        val res = TapPrecisionEngine.magneticSnap(0.50f, 0.84f, tightMarks)
        assertFalse("Should not guess when equidistant between Cancel and OK", res.snapped)
    }

    @Test
    fun magneticSnapAutoDisablesOn3dGamesWithSparseAccessibilityTree() {
        val gameMarks = listOf(
            ScreenMark(1, "ui", "SurfaceView", 0f, 0f, 1f, 1f, 0.5f, 0.5f, "H4", clickable = true),
            ScreenMark(2, "ocr", "开始游戏", 0.40f, 0.75f, 0.60f, 0.85f, 0.50f, 0.80f, "H7", clickable = true)
        )
        val res = TapPrecisionEngine.magneticSnap(0.92f, 0.08f, gameMarks)
        assertFalse(res.snapped)
        assertEquals(0.92f, res.rx, 0.001f)
        assertEquals(0.08f, res.ry, 0.001f)
    }

    @Test
    fun evaluateScreenChangeDetectsSubtleCalculatorDigitUpdateViaA11yDigest() {
        // Same pixels & identical keypad OCR tokens (would previously cause false miss -> double-tap "788"!)
        val sameHash = IntArray(512) { 0xFF101010.toInt() }
        val keypadOcr = listOf(
            OcrToken("10", 0.1f, 0.5f, 0.2f, 0.6f, 0.15f, 0.55f),
            OcrToken("20", 0.3f, 0.5f, 0.4f, 0.6f, 0.35f, 0.55f),
            OcrToken("清除", 0.1f, 0.4f, 0.2f, 0.5f, 0.15f, 0.45f),
            OcrToken("等于", 0.8f, 0.8f, 0.9f, 0.9f, 0.85f, 0.85f)
        )
        val change = OmniAccessibilityService.evaluateScreenChange(
            beforeHash = sameHash,
            afterHash = sameHash,
            beforeOcr = keypadOcr,
            afterOcr = keypadOcr,
            fgBefore = "com.miui.calculator",
            fgAfter = "com.miui.calculator",
            beforeA11yDigest = "7|清除|等于|",
            afterA11yDigest = "78|清除|等于|"
        )
        assertTrue("Calculator 7 -> 78 MUST register screen_changed=true", change.changed)
        assertTrue(change.reason.contains("控件文本/状态已更新"))
    }

    @Test
    fun tapSequenceToolRegisteredAcrossAllThreeProviderSchemas() {
        val moss = PhoneAgentController.mossToolsJson(true)
        val oai = PhoneAgentController.openAiToolsJson(true)
        val gem = PhoneAgentController.geminiToolsJson(true).getJSONObject(0).getJSONArray("functionDeclarations")

        fun hasTool(arr: org.json.JSONArray, name: String): Boolean =
            (0 until arr.length()).any { arr.getJSONObject(it).getString("name") == name }

        assertTrue(hasTool(moss, "phone_tap_sequence"))
        assertTrue(hasTool(oai, "phone_tap_sequence"))
        assertTrue(hasTool(gem, "phone_tap_sequence"))
    }
}
