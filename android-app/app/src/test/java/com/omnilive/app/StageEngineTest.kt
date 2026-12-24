package com.omnilive.app

import com.omnilive.app.phone.PhoneAgentController
import com.omnilive.app.stage.LassoBounds
import com.omnilive.app.stage.ScreenAnnotation
import com.omnilive.app.stage.StageBoardState
import com.omnilive.app.stage.VoiceIntentParser
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Comprehensive headless JVM test suite for OmniLive v3.0.0 Mossdive Stage Engine:
 * - StageBoardState lifecycle (show, streaming append, replace, minimize, close)
 * - ScreenAnnotation parsing, clamping, grid-cell resolution, and color sanitization
 * - LassoBounds Circle-to-Ask bounding box computation, tiny-tap expansion, and prompt generation
 * - VoiceIntentParser verbal confirmation, voice "停" emergency stop, and multi-option card selection
 * - Unified MOSS / OpenAI / Gemini Stage & Phone tool catalog filtering invariants
 */
class StageEngineTest {

    @Test
    fun stageBoardStateLifecycleAndStreamingAppend() {
        val empty = StageBoardState()
        assertFalse(empty.hasContent())
        assertFalse(empty.isVisible)

        val shown = empty.withShow("欧拉公式推导", "第一步：\$" + "\$e^{i\\theta} = \\cos\\theta + i\\sin\\theta\$" + "\$", "math", 1000L)
        assertTrue(shown.hasContent())
        assertTrue(shown.isVisible)
        assertFalse(shown.isMinimized)
        assertEquals("欧拉公式推导", shown.title)

        val appended = shown.withUpdate(null, "第二步：令 \$\\theta = \\pi\$ 得 \$e^{i\\pi}+1=0\$", append = true, 2000L)
        assertEquals("欧拉公式推导", appended.title)
        assertTrue(appended.markdown.contains("第一步"))
        assertTrue(appended.markdown.contains("第二步"))
        assertEquals(2000L, appended.updatedAtMs)

        val replaced = appended.withUpdate("新标题", "新内容", append = false, 3000L)
        assertEquals("新标题", replaced.title)
        assertEquals("新内容", replaced.markdown)

        val mini = replaced.withMinimized(true)
        assertTrue(mini.isVisible && mini.isMinimized)

        val closed = mini.withClosed()
        assertFalse(closed.isVisible)
        assertFalse(closed.isMinimized)
    }

    @Test
    fun screenAnnotationParsesGridCellsColorsAndClampsOutOfRange() {
        val arr = JSONArray()
            .put(JSONObject().put("kind", "box").put("grid_cell", "C4").put("text", "点击这里").put("color", "green"))
            .put(JSONObject().put("kind", "arrow").put("rx", -0.5).put("ry", 1.5).put("to_rx", 0.8).put("to_ry", 0.2).put("color", "red"))
            .put(JSONObject().put("kind", "spotlight").put("rx", 0.5).put("ry", 0.5).put("width", 0.3).put("height", 0.2).put("color", "#AABBCC"))
            .put(JSONObject().put("kind", "invalid_kind").put("rx", 0.4).put("ry", 0.6).put("color", "bad_color"))

        val parsed = ScreenAnnotation.parseList(arr, gridCols = 8, gridRows = 16)
        assertEquals(4, parsed.size)

        // C4 on 8x16 -> col 2 center = 2.5/8 = 0.3125, row 3 center = 3.5/16 = 0.21875
        assertEquals("box", parsed[0].kind)
        assertEquals(0.3125f, parsed[0].rx, 0.001f)
        assertEquals(0.21875f, parsed[0].ry, 0.001f)
        assertEquals("#34D399", parsed[0].colorHex)
        assertEquals("点击这里", parsed[0].text)

        // Out-of-range coordinates safely clamped to [0.02, 0.98]
        assertEquals("arrow", parsed[1].kind)
        assertEquals(0.02f, parsed[1].rx, 0.001f)
        assertEquals(0.98f, parsed[1].ry, 0.001f)
        assertEquals("#FB7185", parsed[1].colorHex)

        // Custom valid hex preserved
        assertEquals("#AABBCC", parsed[2].colorHex)

        // Invalid kind falls back to box, invalid color falls back to cyan
        assertEquals("box", parsed[3].kind)
        assertEquals("#38BDF8", parsed[3].colorHex)
    }

    @Test
    fun lassoBoundsNormalizesAndExpandsTinyGesture() {
        assertNull(LassoBounds.fromPixelPoints(emptyList(), 1080, 2400))

        // Standard circle gesture on 1080x2400
        val pts = listOf(216f to 480f, 540f to 480f, 540f to 960f, 216f to 960f)
        val b = LassoBounds.fromPixelPoints(pts, 1080, 2400)
        assertNotNull(b)
        assertEquals(0.2f, b!!.left, 0.001f)
        assertEquals(0.5f, b.right, 0.001f)
        assertEquals(0.2f, b.top, 0.001f)
        assertEquals(0.4f, b.bottom, 0.001f)
        assertEquals(0.35f, b.cx, 0.001f)
        assertEquals(0.30f, b.cy, 0.001f)
        val prompt = b.buildPromptInstruction("这个怎么买划算")
        assertTrue(prompt.contains("rx=0.350"))
        assertTrue(prompt.contains("ry=0.300"))
        assertTrue(prompt.contains("这个怎么买划算"))

        // Tiny single-point tap expands cleanly to >= 8% width & >= 6% height
        val tiny = LassoBounds.fromPixelPoints(listOf(540f to 1200f), 1080, 2400)!!
        assertTrue(tiny.width >= 0.079f)
        assertTrue(tiny.height >= 0.059f)
    }

    @Test
    fun voiceIntentParserHandlesVerbalConfirmDenyAndIgnoresChatter() {
        assertEquals(true, VoiceIntentParser.parseConfirmIntent("允许"))
        assertEquals(true, VoiceIntentParser.parseConfirmIntent("好的，确认执行！"))
        assertEquals(true, VoiceIntentParser.parseConfirmIntent("Yes, confirm"))
        assertEquals(false, VoiceIntentParser.parseConfirmIntent("拒绝"))
        assertEquals(false, VoiceIntentParser.parseConfirmIntent("取消，别点！"))
        assertEquals(false, VoiceIntentParser.parseConfirmIntent("cancel"))
        // Long unrelated chatter must NOT accidentally trigger approval
        assertNull(VoiceIntentParser.parseConfirmIntent("今天天气真好啊我们待会儿去吃火锅顺便看场电影吧"))
        assertNull(VoiceIntentParser.parseConfirmIntent("请问这个价格包含运费吗"))
    }

    @Test
    fun voiceIntentParserDetectsUrgentEmergencyStopOnly() {
        assertTrue(VoiceIntentParser.parseEmergencyStopIntent("停"))
        assertTrue(VoiceIntentParser.parseEmergencyStopIntent("停一下！"))
        assertTrue(VoiceIntentParser.parseEmergencyStopIntent("别动"))
        assertTrue(VoiceIntentParser.parseEmergencyStopIntent("急停"))
        assertTrue(VoiceIntentParser.parseEmergencyStopIntent("stop"))
        assertFalse(VoiceIntentParser.parseEmergencyStopIntent("帮我查一下前面那个停车场怎么走"))
        assertFalse(VoiceIntentParser.parseEmergencyStopIntent("继续往下滑"))
    }

    @Test
    fun voiceIntentParserMatchesStagePromptOptionsByOrdinalAndKeyword() {
        val opts = listOf("高铁二等座", "飞机经济舱", "自驾出发")
        assertEquals("高铁二等座", VoiceIntentParser.matchPromptOption("选第一个", opts))
        assertEquals("飞机经济舱", VoiceIntentParser.matchPromptOption("选2", opts))
        assertEquals("自驾出发", VoiceIntentParser.matchPromptOption("3", opts))
        assertEquals("飞机经济舱", VoiceIntentParser.matchPromptOption("我要飞机经济舱", opts))
        assertEquals("自驾出发", VoiceIntentParser.matchPromptOption("自驾", opts))
        assertEquals("__CANCEL__", VoiceIntentParser.matchPromptOption("算了，取消", opts))
        assertNull(VoiceIntentParser.matchPromptOption("明天北京会不会下雨", opts))
    }

    @Test
    fun stageToolsRegisteredAndAvailableEvenWhenPhoneControlDisabled() {
        val allTools = PhoneAgentController.mossToolsJson(includePhoneTools = true)
        val stageOnlyTools = PhoneAgentController.mossToolsJson(includePhoneTools = false)

        val allNames = (0 until allTools.length()).map { allTools.getJSONObject(it).getString("name") }.toSet()
        val stageOnlyNames = (0 until stageOnlyTools.length()).map { stageOnlyTools.getJSONObject(it).getString("name") }.toSet()

        // Full set contains Phone Agent 2.0 + all 6 Mossdive v3.0 Stage & Screen Annotation tools
        assertTrue("stage_show_board" in allNames)
        assertTrue("stage_update_board" in allNames)
        assertTrue("stage_close_board" in allNames)
        assertTrue("stage_prompt_user" in allNames)
        assertTrue("screen_annotate" in allNames)
        assertTrue("screen_clear_annotations" in allNames)
        assertTrue("phone_scroll_find" in allNames)

        // When phone control is disabled, Stage Board + Decision Prompts + Long-Term Memory remain active while physical click tools are excluded!
        assertEquals(
            setOf(
                "stage_show_board", "stage_update_board", "stage_close_board", "stage_prompt_user",
                "memory_save", "memory_forget", "memory_list"
            ),
            stageOnlyNames
        )

        // Verify MOSS execution_mode / read_only invariant holds across ALL tools
        for (i in 0 until allTools.length()) {
            val t = allTools.getJSONObject(i)
            val mode = t.getString("execution_mode")
            val ro = t.getBoolean("read_only")
            if (mode == "async_query") assertTrue("Tool ${t.getString("name")} async_query must be read_only", ro)
            if (mode == "async_effect") assertFalse("Tool ${t.getString("name")} async_effect must not be read_only", ro)
        }
    }

    @Test
    fun openAiAndGeminiToolSchemasAlsoExposeStageTools() {
        val oaStageOnly = PhoneAgentController.openAiToolsJson(includePhoneTools = false)
        assertEquals(7, oaStageOnly.length())
        val gmFull = PhoneAgentController.geminiToolsJson(includePhoneTools = true)
        val decls = gmFull.getJSONObject(0).getJSONArray("functionDeclarations")
        assertTrue("Gemini declarations should include all phone + stage + memory tools", decls.length() >= 28)
    }

    @Test
    fun stageBoardDefaultsBlankTitleCleanly() {
        val st = StageBoardState().withShow("   ", "# Hello", "", 500L)
        assertEquals("AI 实时交互白板", st.title)
        assertEquals("rich", st.mode)
        assertTrue(st.hasContent())
    }

    @Test
    fun screenAnnotationResolvesLandscapeGridAndRejectsInvalidCells() {
        val pt = ScreenAnnotation.resolveGridCellCenter("P8", cols = 16, rows = 8)
        assertNotNull(pt)
        assertEquals(15.5f / 16f, pt!!.first, 0.001f)
        assertEquals(7.5f / 8f, pt.second, 0.001f)
        assertNull(ScreenAnnotation.resolveGridCellCenter("Z99", cols = 8, rows = 16))
        assertNull(ScreenAnnotation.resolveGridCellCenter("", cols = 8, rows = 16))
    }

    @Test
    fun lassoBoundsClampsNearScreenBorders() {
        val topLeft = LassoBounds.fromPixelPoints(listOf(0f to 0f, 5f to 5f), 1080, 2400)!!
        assertEquals(0f, topLeft.left, 0.001f)
        assertEquals(0f, topLeft.top, 0.001f)
        assertTrue(topLeft.right >= 0.08f)
        assertTrue(topLeft.bottom >= 0.06f)

        val bottomRight = LassoBounds.fromPixelPoints(listOf(1078f to 2398f), 1080, 2400)!!
        assertTrue(bottomRight.left <= 0.921f)
        assertEquals(1f, bottomRight.right, 0.001f)
        assertTrue(bottomRight.top <= 0.941f)
        assertEquals(1f, bottomRight.bottom, 0.001f)
    }

    @Test
    fun voiceIntentParserHandlesEnglishOrdinalsAndPunctuation() {
        val opts = listOf("Standard", "Premium", "Express")
        assertEquals("Standard", VoiceIntentParser.matchPromptOption("Option 1!", opts))
        assertEquals("Premium", VoiceIntentParser.matchPromptOption("second", opts))
        assertEquals("Express", VoiceIntentParser.matchPromptOption("express please", opts))
        assertEquals("__CANCEL__", VoiceIntentParser.matchPromptOption("Cancel.", opts))
    }

    @Test
    fun v3DefaultPresetsExposeStageBoardAndLassoCards() {
        val defs = com.omnilive.app.model.QuickPresetStore.defaultPresets()
        assertTrue(defs.size >= 6)
        assertTrue(defs.any { it.id == "preset_clear_bg" })
        assertTrue(defs.any { it.id == "preset_board_demo" && it.promptText.contains("stage_show_board") })
        assertTrue(defs.any { it.id == "preset_lasso" && it.actionType == "lasso" })
    }

    @Test
    fun stageBoardClearAndReopenStateTransitions() {
        val s1 = StageBoardState().withShow("推导", "A", "math", 10L)
        val s2 = s1.withMinimized(true)
        assertTrue(s2.isVisible && s2.isMinimized)
        val s3 = s2.withUpdate("推导2", "B", append = true, nowMs = 20L)
        assertFalse(s3.isMinimized)
        assertTrue(s3.markdown.contains("A") && s3.markdown.contains("B"))
    }

    @Test
    fun screenAnnotationCapsMaxCountAtTwelve() {
        val arr = JSONArray()
        for (i in 0 until 20) {
            arr.put(JSONObject().put("kind", "box").put("rx", 0.5).put("ry", 0.5))
        }
        val parsed = ScreenAnnotation.parseList(arr)
        assertEquals(12, parsed.size)
    }

    @Test
    fun voiceIntentRejectsEmptyAndWhitespaceStrings() {
        assertNull(VoiceIntentParser.parseConfirmIntent("   "))
        assertFalse(VoiceIntentParser.parseEmergencyStopIntent("   "))
        assertNull(VoiceIntentParser.matchPromptOption("   ", listOf("A", "B")))
    }

    @Test
    fun voiceIntentPrioritizesDenyWhenMixedWithStopWords() {
        assertEquals(false, VoiceIntentParser.parseConfirmIntent("别执行"))
        assertEquals(false, VoiceIntentParser.parseConfirmIntent("不要点"))
        assertEquals(true, VoiceIntentParser.parseConfirmIntent("允许本次"))
    }
}
