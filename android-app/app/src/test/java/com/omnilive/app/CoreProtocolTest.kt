package com.omnilive.app

import com.omnilive.app.audio.PcmResampler
import com.omnilive.app.phone.OcrToken
import com.omnilive.app.phone.OmniAccessibilityService
import com.omnilive.app.phone.PhoneAgentController
import com.omnilive.app.providers.DoubaoRealtimeAdapter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreProtocolTest {

    @Test
    fun resample16kTo24kProducesExpectedByteLength() {
        val pcm16k = ByteArray(640) // 20ms @ 16kHz
        val up24k = PcmResampler.resampleMonoPcm16(pcm16k, 16000, 24000)
        assertEquals(960, up24k.size)
        val back16k = PcmResampler.resampleMonoPcm16(up24k, 24000, 16000)
        assertEquals(640, back16k.size)
    }

    @Test
    fun mossToolsRespectReadOnlyExecutionModeInvariant() {
        val tools = PhoneAgentController.mossToolsJson()
        val names = mutableSetOf<String>()
        assertTrue(tools.length() >= 10)
        for (i in 0 until tools.length()) {
            val t = tools.getJSONObject(i)
            names.add(t.getString("name"))
            val mode = t.getString("execution_mode")
            val ro = t.getBoolean("read_only")
            if (mode == "async_query") assertTrue(ro)
            if (mode == "async_effect") assertTrue(!ro)
        }
        assertTrue("phone_tap_id" in names)
        assertTrue("phone_zoom" in names)
        assertTrue("phone_tap_text" in names)
        assertTrue("phone_scroll_find" in names)
        assertTrue("phone_long_press" in names)
        assertTrue("phone_drag" in names)
    }

    @Test
    fun doubaoBinaryFrameHasValidHeaderAndPayload() {
        val frame = DoubaoRealtimeAdapter.encodeFrame(1, 100, "{}".toByteArray(), "sid-1", 1, true)
        assertTrue(frame.size > 16)
        assertEquals(0x11.toByte(), frame[0])
        assertEquals(0x14.toByte(), frame[1])
        assertEquals(0x11.toByte(), frame[2])
    }

    @Test
    fun aspectMatchedGridAndZoomCellResolutionArePinpoint() {
        // Landscape 16x8: A1..P8
        val a1 = PhoneAgentController.parseGridCell("A1", "center", 16, 8)
        assertNotNull(a1)
        assertEquals(0.5f / 16f, a1!!.first, 0.002f)
        assertEquals(0.5f / 8f, a1.second, 0.002f)

        // Legacy A0 clamps cleanly to row 1
        val a0 = PhoneAgentController.parseGridCell("A0", "center", 16, 8)
        assertEquals(a1, a0)

        // Portrait 8x16: H16
        val h16 = PhoneAgentController.parseGridCell("H16", "center", 8, 16)
        assertNotNull(h16)
        assertEquals(7.5f / 8f, h16!!.first, 0.002f)
        assertEquals(15.5f / 16f, h16.second, 0.002f)

        // Top-left 3x Sniper Zoom (landscape: 0..0.28 x 0..0.42, 6x6 Z1..Z36)
        val region = OmniAccessibilityService.computeZoomRegion(0.05f, 0.05f, isLandscape = true, corner = "top_left")
        assertEquals(0f, region.left, 0.001f)
        assertEquals(0f, region.top, 0.001f)
        val z8 = region.resolveZoomCell("Z8") // row 1 (idx 1), col 1 (idx 1)
        assertNotNull(z8)
        assertEquals(1.5f / 6f * 0.28f, z8!!.first, 0.002f)
        assertEquals(1.5f / 6f * 0.42f, z8.second, 0.002f)
        // Bare integer "8" resolves identically to "Z8"
        assertEquals(z8, region.resolveZoomCell("8"))
    }

    @Test
    fun multiOccurrenceTextMatcherDisambiguatesByNearAndPosition() {
        val pool = listOf(
            Triple("礼册", 0.30f, 0.30f),
            Triple("去领奖", 0.75f, 0.30f),
            Triple("战令", 0.30f, 0.55f),
            Triple("去领奖", 0.75f, 0.55f),
            Triple("商城", 0.30f, 0.80f),
            Triple("去领奖", 0.75f, 0.80f)
        )
        val (nearBattlePass, count1) = PhoneAgentController.selectBestTextCandidate("去领奖", pool, near = "战令")
        assertEquals(3, count1)
        assertNotNull(nearBattlePass)
        assertEquals(0.55f, nearBattlePass!!.ry, 0.001f)

        val (bottomBtn, count2) = PhoneAgentController.selectBestTextCandidate("去领奖", pool, position = "bottom")
        assertEquals(3, count2)
        assertEquals(0.80f, bottomBtn!!.ry, 0.001f)

        val (firstBtn, _) = PhoneAgentController.selectBestTextCandidate("去领奖", pool, index = 1)
        assertEquals(0.30f, firstBtn!!.ry, 0.001f)
    }

    @Test
    fun animated3dLobbyMissIsNotFalselyMarkedChanged() {
        val beforeHash = IntArray(512) { 0xFF102030.toInt() }
        // Simulate 55% background 3D hero pixel animation
        val afterHash = IntArray(512) { idx -> if (idx < 280) 0xFF90A0B0.toInt() else 0xFF102030.toInt() }
        val lobbyOcr = listOf(
            OcrToken("商城", 0.05f, 0.85f, 0.12f, 0.92f, 0.085f, 0.885f),
            OcrToken("英雄", 0.15f, 0.85f, 0.22f, 0.92f, 0.185f, 0.885f),
            OcrToken("对战", 0.35f, 0.65f, 0.45f, 0.75f, 0.40f, 0.70f),
            OcrToken("排位", 0.55f, 0.65f, 0.65f, 0.75f, 0.60f, 0.70f),
            OcrToken("活动", 0.85f, 0.25f, 0.92f, 0.32f, 0.885f, 0.285f),
            OcrToken("战令", 0.85f, 0.40f, 0.92f, 0.47f, 0.885f, 0.435f)
        )
        // Same OCR labels -> animated lobby miss must report changed = false!
        val miss = OmniAccessibilityService.evaluateScreenChange(
            beforeHash, afterHash, lobbyOcr, lobbyOcr, "com.tencent.tmgp.sgame", "com.tencent.tmgp.sgame"
        )
        assertFalse("Animated 3D lobby miss should NOT be flagged changed", miss.changed)
        assertTrue(miss.ocrOverlap >= 0.99f)

        // Real transition to personal profile page -> changed = true!
        val profileOcr = listOf(
            OcrToken("个人主页", 0.10f, 0.05f, 0.22f, 0.10f, 0.16f, 0.075f),
            OcrToken("历史战绩", 0.10f, 0.25f, 0.22f, 0.30f, 0.16f, 0.275f),
            OcrToken("常用英雄", 0.10f, 0.40f, 0.22f, 0.45f, 0.16f, 0.425f),
            OcrToken("皮肤图鉴", 0.10f, 0.55f, 0.22f, 0.60f, 0.16f, 0.575f)
        )
        val hit = OmniAccessibilityService.evaluateScreenChange(
            beforeHash, afterHash, lobbyOcr, profileOcr, "com.tencent.tmgp.sgame", "com.tencent.tmgp.sgame"
        )
        assertTrue("Real profile transition MUST be flagged changed", hit.changed)
    }

    @Test
    fun resolveMossEndpointsMapsPortalAndCustomHostsAccurately() {
        val official = com.omnilive.app.model.ProviderCatalog.resolveMossEndpoints("https://platform.moss.cn/")
        assertEquals("https://api.mosi.cn", official.second)
        assertEquals("wss://api.mosi.cn/v1/realtime", official.third)

        val custom = com.omnilive.app.model.ProviderCatalog.resolveMossEndpoints("http://127.0.0.1:9090/custom")
        assertEquals("http://127.0.0.1:9090", custom.second)
        assertEquals("ws://127.0.0.1:9090/custom", custom.third)
    }

    @Test
    fun gridCellSubOffsetsStayWithinCellBounds() {
        val center = PhoneAgentController.parseGridCell("E4", "center", 16, 8)!!
        val tl = PhoneAgentController.parseGridCell("E4", "tl", 16, 8)!!
        val br = PhoneAgentController.parseGridCell("E4", "br", 16, 8)!!
        assertTrue(tl.first < center.first && tl.second < center.second)
        assertTrue(br.first > center.first && br.second > center.second)
        assertEquals(null, PhoneAgentController.parseGridCell("Z99", "center", 16, 8))
    }

    @Test
    fun zoomRegionClampsAllCornersInsideUnitSquare() {
        for (corner in listOf("top_left", "top_right", "bottom_left", "bottom_right", "center")) {
            val z = OmniAccessibilityService.computeZoomRegion(0.5f, 0.5f, isLandscape = true, corner = corner)
            assertTrue(z.left >= 0f && z.top >= 0f && z.right <= 1f && z.bottom <= 1f)
            assertNotNull(z.resolveZoomCell("Z1"))
            assertNotNull(z.resolveZoomCell("Z36"))
            assertEquals(null, z.resolveZoomCell("Z37"))
        }
    }

    @Test
    fun fuzzyOcrMatcherRecoversSingleCharacterMisread() {
        val pool = listOf(Triple("战今奖励", 0.72f, 0.44f), Triple("商城", 0.10f, 0.90f))
        val (picked, _) = PhoneAgentController.selectBestTextCandidate("战令奖励", pool)
        assertNotNull(picked)
        assertEquals(0.72f, picked!!.rx, 0.001f)
    }

    @Test
    fun foregroundPackageSwitchAlwaysCountsAsScreenChange() {
        val sameHash = IntArray(512) { 0xFF112233.toInt() }
        val res = OmniAccessibilityService.evaluateScreenChange(
            sameHash, sameHash, emptyList(), emptyList(), "com.omnilive.app", "com.android.settings"
        )
        assertTrue(res.changed)
    }

    @Test
    fun pcmResamplerComputeRmsDistinguishesSilenceFromSignal() {
        val silence = ByteArray(640)
        val loud = ByteArray(640) { idx -> if (idx % 2 == 0) 0x00 else 0x40 }
        assertEquals(0f, PcmResampler.computeRms(silence), 0.001f)
        assertTrue(PcmResampler.computeRms(loud) > 0.2f)
    }
}
