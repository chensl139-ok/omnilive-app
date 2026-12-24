package com.omnilive.app

import com.omnilive.app.model.ProviderSettings
import com.omnilive.app.phone.AgentLoopGuard
import com.omnilive.app.phone.AppLifecycleEngine
import com.omnilive.app.phone.AppResolver
import com.omnilive.app.phone.InstalledAppEntry
import com.omnilive.app.phone.PhoneAgentController
import com.omnilive.app.phone.PhoneSafetyGuard
import com.omnilive.app.phone.RecentTaskCard
import com.omnilive.app.providers.AgentPromptBuilder
import com.omnilive.app.providers.GeminiLiveAdapter
import com.omnilive.app.providers.LiveAdapterListener
import com.omnilive.app.providers.MossLiveAdapter
import com.omnilive.app.providers.OpenAiRealtimeAdapter
import com.omnilive.app.providers.QwenOmniAdapter
import com.omnilive.app.providers.SessionReadyInfo
import okhttp3.OkHttpClient
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Phone Agent 3.0 (v4.0.0) Comprehensive Unit & Multi-Provider WebSocket Contract Test Suite:
 * - AppResolver (aliases, OEM-aware installed priority, fuzzy match, self/system protection)
 * - PhoneSafetyGuard (AppInfo uninstall/clear-data hard guard vs safe force-stop exemptions)
 * - AppLifecycleEngine (multi-OEM Force-Stop & Clear-All matchers + Recents 2-col grid vs carousel classifier)
 * - AgentLoopGuard (stagnation, A<->B oscillation, soft step budget, idle window reset)
 * - Unified Tool Schema & AgentPromptBuilder parity across MOSS / OpenAI / Gemini / Qwen
 * - Live RFC 6455 loopback WebSocket tests proving OpenAI & Qwen tool screenshot delivery + MOSS tool serialization!
 */
class AgentLifecycleAndLoopTest {

    // ---- 1. AppResolver & Protected Process Guard ----

    @Test
    fun appResolverPrefersInstalledOemPackageOverStaticAlias() {
        val pixelApps = listOf(
            InstalledAppEntry("计算器", "com.google.android.calculator"),
            InstalledAppEntry("笔记", "com.google.android.keep"),
            InstalledAppEntry("微信", "com.tencent.mm")
        )
        val calc = AppResolver.resolvePure("计算器", pixelApps)
        assertNotNull(calc)
        assertEquals("com.google.android.calculator", calc!!.packageName)
        assertEquals("installed_exact", calc.matchSource)
    }

    @Test
    fun appResolverSupportsAliasesPackageNamesAndFuzzyChineseMatch() {
        val xiaomiApps = listOf(
            InstalledAppEntry("计算器", "com.miui.calculator"),
            InstalledAppEntry("笔记", "com.miui.notes"),
            InstalledAppEntry("王者荣耀", "com.tencent.tmgp.sgame"),
            InstalledAppEntry("哔哩哔哩", "tv.danmaku.bili")
        )
        assertEquals("tv.danmaku.bili", AppResolver.resolvePure("B站", xiaomiApps)?.packageName)
        assertEquals("com.tencent.tmgp.sgame", AppResolver.resolvePure("王者", xiaomiApps)?.packageName)
        assertEquals("com.miui.notes", AppResolver.resolvePure("小米笔记", xiaomiApps)?.packageName)
        assertEquals("com.miui.calculator", AppResolver.resolvePure("com.miui.calculator", xiaomiApps)?.packageName)
        assertNull(AppResolver.resolvePure("根本不存在的神秘软件XYZ", xiaomiApps))
    }

    @Test
    fun appResolverFiltersInstalledAppsByQueryAndLimit() {
        val apps = listOf(
            InstalledAppEntry("微信", "com.tencent.mm"),
            InstalledAppEntry("企业微信", "com.tencent.wework"),
            InstalledAppEntry("计算器", "com.miui.calculator")
        )
        val wechat = AppResolver.filterInstalledApps(apps, "微信", 10)
        assertEquals(2, wechat.size)
        val limited = AppResolver.filterInstalledApps(apps, "", 2)
        assertEquals(2, limited.size)
    }

    @Test
    fun protectedTargetHardBlocksSelfLauncherSystemUiAndActiveIme() {
        assertTrue(AppResolver.isProtectedTarget("com.omnilive.app", "OmniLive"))
        assertTrue(AppResolver.isProtectedTarget(null, "OmniLive"))
        assertTrue(AppResolver.isProtectedTarget("com.miui.home", "系统桌面", launcherPackage = "com.miui.home"))
        assertTrue(AppResolver.isProtectedTarget("com.android.systemui", "SystemUI"))
        assertTrue(AppResolver.isProtectedTarget("com.miui.securitycenter", "手机管家"))
        assertTrue(
            AppResolver.isProtectedTarget(
                "com.sohu.inputmethod.sogou.xiaomi",
                "搜狗输入法",
                activeImePackage = "com.sohu.inputmethod.sogou.xiaomi"
            )
        )
        // Safe user apps must NOT be blocked
        assertFalse(AppResolver.isProtectedTarget("com.miui.calculator", "计算器"))
        assertFalse(AppResolver.isProtectedTarget("com.miui.notes", "笔记"))
        assertFalse(AppResolver.isProtectedTarget("com.ss.android.ugc.aweme", "抖音"))
    }

    // ---- 2. PhoneSafetyGuard AppInfo & Lifecycle Rules ----

    @Test
    fun safetyGuardBlocksUninstallAndClearDataWhileAllowingForceStop() {
        assertTrue(PhoneSafetyGuard.evaluate("phone_tap_text", JSONObject().put("text", "卸载")).requiresForceConfirm)
        assertTrue(PhoneSafetyGuard.evaluate("phone_tap_text", JSONObject().put("text", "清除全部数据")).requiresForceConfirm)
        assertTrue(PhoneSafetyGuard.evaluate("phone_tap_text", JSONObject().put("text", "清除存储")).requiresForceConfirm)
        assertTrue(PhoneSafetyGuard.evaluate("phone_tap_id", JSONObject().put("id", 3), "卸载应用").requiresForceConfirm)

        // Safe force-stop & lifecycle tools must pass without false alarm
        assertFalse(PhoneSafetyGuard.evaluate("phone_tap_text", JSONObject().put("text", "结束运行")).requiresForceConfirm)
        assertFalse(PhoneSafetyGuard.evaluate("phone_tap_text", JSONObject().put("text", "强行停止")).requiresForceConfirm)
        assertFalse(PhoneSafetyGuard.evaluate("phone_kill_app", JSONObject().put("app_name", "计算器")).requiresForceConfirm)
        assertFalse(PhoneSafetyGuard.evaluate("phone_clear_background", JSONObject()).requiresForceConfirm)
        assertFalse(PhoneSafetyGuard.evaluate("phone_list_apps", JSONObject()).requiresForceConfirm)
    }

    @Test
    fun safetyGuardLifecycleEvaluationProtectsCoreProcesses() {
        val selfVerdict = PhoneSafetyGuard.evaluateAppLifecycleGuard("com.omnilive.app", "OmniLive")
        assertTrue(selfVerdict.requiresForceConfirm)
        assertTrue(selfVerdict.warningMessage.contains("保护红线"))

        val calcVerdict = PhoneSafetyGuard.evaluateAppLifecycleGuard("com.miui.calculator", "计算器")
        assertFalse(calcVerdict.requiresForceConfirm)
    }

    // ---- 3. AppLifecycleEngine Multi-OEM Matchers & Recents Layout Classifier ----

    @Test
    fun forceStopMatcherCoversAllMajorOemsAndRejectsDangerousButtons() {
        assertTrue(AppLifecycleEngine.matchesForceStopCandidate("结束运行", ""))
        assertTrue(AppLifecycleEngine.matchesForceStopCandidate("强行停止", ""))
        assertTrue(AppLifecycleEngine.matchesForceStopCandidate("Force stop", ""))
        assertTrue(AppLifecycleEngine.matchesForceStopCandidate("", "com.android.settings:id/force_stop"))

        // NEVER match Uninstall or Clear Data even if resId looked generic!
        assertFalse(AppLifecycleEngine.matchesForceStopCandidate("卸载", "com.android.settings:id/right_button"))
        assertFalse(AppLifecycleEngine.matchesForceStopCandidate("清除数据", ""))
        assertFalse(AppLifecycleEngine.matchesForceStopCandidate("Clear storage", ""))
    }

    @Test
    fun clearAllMatcherCoversHyperOsAospColorOsAndOneUi() {
        assertTrue(AppLifecycleEngine.matchesClearAllCandidate("", "com.miui.home:id/clearAnimView"))
        assertTrue(AppLifecycleEngine.matchesClearAllCandidate("一键清理", ""))
        assertTrue(AppLifecycleEngine.matchesClearAllCandidate("Clear all", ""))
        assertTrue(AppLifecycleEngine.matchesClearAllCandidate("全部清除", ""))
        assertFalse(AppLifecycleEngine.matchesClearAllCandidate("小窗应用", "com.miui.home:id/float_btn"))
    }

    @Test
    fun recentsLayoutClassifierDistinguishesHyperOsTwoColumnFromAospCarousel() {
        val hyperOsCards = listOf(
            RecentTaskCard("计算器", rx = 0.27f, ry = 0.35f, widthRatio = 0.42f, heightRatio = 0.36f),
            RecentTaskCard("笔记", rx = 0.73f, ry = 0.35f, widthRatio = 0.42f, heightRatio = 0.36f)
        )
        assertTrue(AppLifecycleEngine.isVerticalTwoColumnLayout(hyperOsCards))

        val aospCards = listOf(
            RecentTaskCard("计算器", rx = 0.50f, ry = 0.48f, widthRatio = 0.72f, heightRatio = 0.58f)
        )
        assertFalse(AppLifecycleEngine.isVerticalTwoColumnLayout(aospCards))
    }

    @Test
    fun unoccludedTouchPointProtectsHigherZOrderKeptCardInStackedCarousel() {
        // Reproduces exact HyperOS OS 3.0 stacked horizontal carousel where OmniLive covers BOSS直聘
        val boss = RecentTaskCard("BOSS直聘", rx = 0.33f, ry = 0.50f, widthRatio = 0.65f, heightRatio = 0.74f, left = 0.0f, top = 0.13f, right = 0.65f, bottom = 0.87f, zIndex = 0)
        val omni = RecentTaskCard("OmniLive", rx = 0.37f, ry = 0.50f, widthRatio = 0.70f, heightRatio = 0.74f, left = 0.02f, top = 0.13f, right = 0.72f, bottom = 0.87f, zIndex = 1)
        val calc = RecentTaskCard("计算器", rx = 0.54f, ry = 0.50f, widthRatio = 0.70f, heightRatio = 0.74f, left = 0.19f, top = 0.13f, right = 0.89f, bottom = 0.87f, zIndex = 2)

        // boss is completely occluded behind omni (higher zIndex) -> MUST NOT swipe it!
        assertNull(AppLifecycleEngine.findUnoccludedTouchPoint(boss, listOf(omni)))
        // calc has higher zIndex than omni -> safe to interact
        assertNotNull(AppLifecycleEngine.findUnoccludedTouchPoint(calc, listOf(omni)))
    }

    // ---- 4. AgentLoopGuard Stagnation, Oscillation, Soft Budget & Idle Reset ----

    @Test
    fun loopGuardAllowsNormalProgressAndDetectsIdenticalStagnation() {
        var now = 10_000L
        val guard = AgentLoopGuard(softStepBudget = 15, idleResetWindowMs = 30_000L, clockMs = { now })

        val v1 = guard.recordStep("phone_tap_text", "按钮A", "com.demo", screenChanged = false, ok = true)
        assertEquals(1, v1.stepIndex)
        assertFalse(v1.stagnant)
        assertTrue(v1.recoveryHint.isEmpty())

        now += 1500L
        val v2 = guard.recordStep("phone_tap_text", "按钮A", "com.demo", screenChanged = false, ok = true)
        assertEquals(2, v2.stepIndex)
        assertTrue(v2.stagnant)
        assertTrue(v2.recoveryHint.contains("连续重复执行"))
    }

    @Test
    fun loopGuardDetectsThreeStepGeneralStagnationAcrossDifferentTools() {
        var now = 10_000L
        val guard = AgentLoopGuard(clockMs = { now })
        guard.recordStep("phone_tap_text", "甲", "com.app", screenChanged = false, ok = true)
        now += 1000L
        guard.recordStep("phone_tap_id", "#2", "com.app", screenChanged = false, ok = true)
        now += 1000L
        val v3 = guard.recordStep("phone_swipe", "up", "com.app", screenChanged = false, ok = true)
        assertTrue(v3.stagnant)
        assertTrue(v3.recoveryHint.contains("连续 3 步"))
    }

    @Test
    fun loopGuardDetectsAbAbOscillation() {
        var now = 10_000L
        val guard = AgentLoopGuard(clockMs = { now })
        guard.recordStep("phone_tap_text", "设置", "com.a", screenChanged = true, ok = true)
        now += 1000L
        guard.recordStep("phone_key", "back", "com.b", screenChanged = true, ok = true)
        now += 1000L
        guard.recordStep("phone_tap_text", "设置", "com.a", screenChanged = true, ok = true)
        now += 1000L
        val v4 = guard.recordStep("phone_key", "back", "com.b", screenChanged = true, ok = true)
        assertTrue(v4.oscillating)
        assertTrue(v4.recoveryHint.contains("震荡"))
    }

    @Test
    fun loopGuardEnforcesSoftBudgetAndAutoResetsAfterIdleWindow() {
        var now = 10_000L
        val guard = AgentLoopGuard(softStepBudget = 3, idleResetWindowMs = 5_000L, clockMs = { now })
        guard.recordStep("t1", "a", "p", true, true)
        now += 500L
        guard.recordStep("t2", "b", "p", true, true)
        now += 500L
        val v3 = guard.recordStep("t3", "c", "p", true, true)
        assertTrue(v3.budgetWarning)
        assertTrue(v3.recoveryHint.contains("软上限"))

        // Advance past idleResetWindowMs -> step counter resets cleanly to 1
        now += 10_000L
        val vNew = guard.recordStep("t4", "d", "p", true, true)
        assertEquals(1, vNew.stepIndex)
        assertFalse(vNew.budgetWarning)
    }

    // ---- 5. Tool Catalog & Unified Prompt Builder Parity ----

    @Test
    fun toolCatalogExposesPhoneAgent3LifecycleAndEnhancedSchemasAcrossAllProviders() {
        val mossAll = PhoneAgentController.mossToolsJson(includePhoneTools = true)
        val oaiAll = PhoneAgentController.openAiToolsJson(includePhoneTools = true)
        val gemDecls = PhoneAgentController.geminiToolsJson(includePhoneTools = true)
            .getJSONObject(0).getJSONArray("functionDeclarations")

        assertEquals(mossAll.length(), oaiAll.length())
        assertEquals(mossAll.length(), gemDecls.length())

        val names = (0 until mossAll.length()).map { mossAll.getJSONObject(it).getString("name") }.toSet()
        assertTrue("phone_kill_app" in names)
        assertTrue("phone_clear_background" in names)
        assertTrue("phone_list_apps" in names)
        assertTrue("stage_show_board" in names)

        // Check MOSS execution_mode / read_only invariants
        for (i in 0 until mossAll.length()) {
            val t = mossAll.getJSONObject(i)
            val mode = t.getString("execution_mode")
            val ro = t.getBoolean("read_only")
            if (mode == "async_query") assertTrue("${t.getString("name")} must be read_only", ro)
            if (mode == "async_effect") assertFalse("${t.getString("name")} must not be read_only", ro)
        }

        // Check enhanced phone_input_text parameters
        val inputSpec = (0 until mossAll.length())
            .map { mossAll.getJSONObject(it) }
            .first { it.getString("name") == "phone_input_text" }
        val inputProps = inputSpec.getJSONObject("parameters").getJSONObject("properties")
        assertTrue(inputProps.has("target_field"))
        assertTrue(inputProps.has("clear_first"))
        assertTrue(inputProps.has("submit"))

        // Check phoneControlEnabled=false keeps 4 stage_* + 3 memory_* (7 total) across all 3 formats
        assertEquals(7, PhoneAgentController.mossToolsJson(false).length())
        assertEquals(7, PhoneAgentController.openAiToolsJson(false).length())
        assertEquals(7, PhoneAgentController.geminiToolsJson(false).getJSONObject(0).getJSONArray("functionDeclarations").length())
    }

    @Test
    fun agentPromptBuilderProducesUnifiedLifecyclePrompt() {
        val withPhone = AgentPromptBuilder.buildInstructions("你是简洁助手", phoneControlEnabled = true)
        assertTrue(withPhone.contains("phone_kill_app"))
        assertTrue(withPhone.contains("phone_clear_background"))
        assertTrue(withPhone.contains("phone_list_apps"))
        assertTrue(withPhone.contains("stage_show_board"))
        assertTrue(withPhone.contains("recovery_hint"))

        val withoutPhone = AgentPromptBuilder.buildInstructions("你是简洁助手", phoneControlEnabled = false)
        assertTrue(withoutPhone.contains("stage_show_board"))
        assertFalse(withoutPhone.contains("phone_kill_app"))
    }

    // ---- 6. Real Loopback RFC 6455 WebSocket Protocol Tests for ALL 4 Adapters ----

    @Test
    fun openAiAdapterAttachesToolScreenshotAndUnifiedPromptOverWebSocket() {
        val receivedFrames = CopyOnWriteArrayList<JSONObject>()
        val gotResponseCreate = CountDownLatch(1)

        LoopbackWsServer { conn, msg ->
            val obj = JSONObject(msg)
            receivedFrames.add(obj)
            when (obj.optString("type")) {
                "session.update" -> {
                    // Simulate model calling phone_open_app
                    conn.sendText(
                        JSONObject()
                            .put("type", "response.function_call_arguments.done")
                            .put("call_id", "call_oai_1")
                            .put("name", "phone_open_app")
                            .put("arguments", """{"app_name":"计算器"}""")
                            .toString()
                    )
                }
                "response.create" -> gotResponseCreate.countDown()
            }
        }.use { server ->
            val cfg = ProviderSettings(
                providerId = "openai_realtime",
                apiKey = "sk-test-dummy",
                wsUrl = "ws://127.0.0.1:${server.port}/realtime",
                model = "gpt-realtime"
            )
            val adapter = OpenAiRealtimeAdapter(cfg, phoneControlEnabled = true, listener = object : StubListener() {
                override suspend fun onExecuteTool(name: String, args: JSONObject): JSONObject {
                    return JSONObject()
                        .put("ok", true)
                        .put("screenshot_data_url", "data:image/jpeg;base64,/9j/4AAQSkZJRg==")
                        .put("screenshot_caption", "计算器已打开")
                }
            }, httpClient = OkHttpClient())

            adapter.connect()
            assertTrue("Expected OpenAI adapter to emit response.create after tool call", gotResponseCreate.await(5, TimeUnit.SECONDS))
            adapter.close()

            // Verify session.update had unified prompt & phone_kill_app tool
            val sessUpdate = receivedFrames.first { it.optString("type") == "session.update" }.getJSONObject("session")
            assertTrue(sessUpdate.getString("instructions").contains("phone_kill_app"))
            assertTrue(sessUpdate.getJSONArray("tools").length() >= 18)

            // Verify screenshot message was sent BEFORE function_call_output!
            val itemCreates = receivedFrames.filter { it.optString("type") == "conversation.item.create" }
            assertEquals("Expected 2 conversation.item.create frames (image + function_call_output)", 2, itemCreates.size)
            val imgItem = itemCreates[0].getJSONObject("item")
            assertEquals("message", imgItem.getString("type"))
            val content = imgItem.getJSONArray("content")
            assertEquals("input_image", content.getJSONObject(1).getString("type"))
            assertTrue(content.getJSONObject(1).getString("image_url").startsWith("data:image/jpeg;base64,"))

            val fnItem = itemCreates[1].getJSONObject("item")
            assertEquals("function_call_output", fnItem.getString("type"))
            assertFalse("Raw base64 must be stripped from JSON output", fnItem.getString("output").contains("screenshot_data_url"))
        }
    }

    @Test
    fun qwenAdapterAttachesToolScreenshotViaImageBufferAppendOverWebSocket() {
        val receivedFrames = CopyOnWriteArrayList<JSONObject>()
        val gotResponseCreate = CountDownLatch(1)

        LoopbackWsServer { conn, msg ->
            val obj = JSONObject(msg)
            receivedFrames.add(obj)
            when (obj.optString("type")) {
                "session.update" -> {
                    conn.sendText(
                        JSONObject()
                            .put("type", "response.function_call_arguments.done")
                            .put("call_id", "call_qwen_1")
                            .put("name", "phone_get_screen")
                            .put("arguments", "{}")
                            .toString()
                    )
                }
                "response.create" -> gotResponseCreate.countDown()
            }
        }.use { server ->
            val cfg = ProviderSettings(
                providerId = "qwen_omni",
                apiKey = "sk-qwen-dummy",
                wsUrl = "ws://127.0.0.1:${server.port}/realtime",
                model = "qwen-omni-turbo-realtime"
            )
            val adapter = QwenOmniAdapter(cfg, phoneControlEnabled = true, listener = object : StubListener() {
                override suspend fun onExecuteTool(name: String, args: JSONObject): JSONObject {
                    return JSONObject()
                        .put("ok", true)
                        .put("screenshot_data_url", "data:image/jpeg;base64,AAAA")
                }
            }, httpClient = OkHttpClient())

            adapter.connect()
            assertTrue("Expected Qwen adapter to finish tool call", gotResponseCreate.await(5, TimeUnit.SECONDS))
            adapter.close()

            val types = receivedFrames.map { it.optString("type") }
            val imgIdx = types.indexOf("input_image_buffer.append")
            val fnIdx = types.indexOf("conversation.item.create")
            assertTrue("Expected input_image_buffer.append frame", imgIdx >= 0)
            assertTrue("Expected image buffer append before function_call_output", imgIdx < fnIdx)
            assertEquals("AAAA", receivedFrames[imgIdx].getString("image"))
        }
    }

    @Test
    fun geminiAdapterAlwaysInjectsUnifiedPromptAndStageToolsEvenWhenPhoneOff() {
        val setupFrame = CopyOnWriteArrayList<JSONObject>()
        val gotSetup = CountDownLatch(1)

        LoopbackWsServer { _, msg ->
            val obj = JSONObject(msg)
            if (obj.has("setup")) {
                setupFrame.add(obj.getJSONObject("setup"))
                gotSetup.countDown()
            }
        }.use { server ->
            val cfg = ProviderSettings(
                providerId = "gemini_live",
                apiKey = "AIza-dummy",
                wsUrl = "ws://127.0.0.1:${server.port}/gemini",
                model = "gemini-2.5-flash-native-audio-preview-12-2025"
            )
            val adapter = GeminiLiveAdapter(cfg, phoneControlEnabled = false, listener = StubListener(), httpClient = OkHttpClient())
            adapter.connect()
            assertTrue(gotSetup.await(5, TimeUnit.SECONDS))
            adapter.close()

            val setup = setupFrame.first()
            val sysText = setup.getJSONObject("systemInstruction").getJSONArray("parts").getJSONObject(0).getString("text")
            assertTrue(sysText.contains("stage_show_board"))
            assertFalse(sysText.contains("phone_kill_app"))
            val decls = setup.getJSONArray("tools").getJSONObject(0).getJSONArray("functionDeclarations")
            assertEquals(7, decls.length())
        }
    }

    @Test
    fun mossAdapterSerializesConcurrentToolCallsWithoutRacingResponseCreate() {
        val executionLog = CopyOnWriteArrayList<String>()
        val responseCreates = AtomicInteger(0)
        val bothDone = CountDownLatch(2)

        LoopbackWsServer { conn, msg ->
            val obj = JSONObject(msg)
            when (obj.optString("action")) {
                "attach_session" -> conn.sendText(
                    JSONObject().put("action", "session_attached").put("data", JSONObject().put("session_id", "s-serial")).toString()
                )
                "session.update" -> conn.sendText(JSONObject().put("action", "session.updated").put("data", JSONObject()).toString())
                "media.configure" -> {
                    conn.sendText(
                        JSONObject().put("action", "media.configured")
                            .put("data", JSONObject().put("output_audio", JSONObject().put("sample_rate", 48000)))
                            .toString()
                    )
                    // Emit TWO tool calls back-to-back in the same burst!
                    conn.sendText(
                        JSONObject().put("action", "response.function_call_arguments.done")
                            .put("data", JSONObject().put("call_id", "c1").put("name", "phone_list_apps").put("arguments", "{}"))
                            .toString()
                    )
                    conn.sendText(
                        JSONObject().put("action", "response.function_call_arguments.done")
                            .put("data", JSONObject().put("call_id", "c2").put("name", "phone_kill_app").put("arguments", """{"app_name":"计算器"}"""))
                            .toString()
                    )
                }
                "conversation.item.create" -> {
                    val item = obj.getJSONObject("item")
                    val cid = item.optString("call_id")
                    conn.sendText(
                        JSONObject().put("action", "conversation.item.created")
                            .put("data", JSONObject().put("item", JSONObject().put("call_id", cid)))
                            .toString()
                    )
                }
                "response.create" -> {
                    responseCreates.incrementAndGet()
                    bothDone.countDown()
                }
            }
        }.use { server ->
            val cfg = ProviderSettings(
                providerId = "moss_live",
                apiKey = "sk-moss-dummy",
                wsUrl = "ws://127.0.0.1:${server.port}/v1/realtime",
                model = "moss-live-1.1",
                voiceId = ""
            )
            val adapter = MossLiveAdapter(cfg, phoneControlEnabled = true, listener = object : StubListener() {
                override suspend fun onExecuteTool(name: String, args: JSONObject): JSONObject {
                    executionLog.add("start:$name")
                    kotlinx.coroutines.delay(120L)
                    executionLog.add("end:$name")
                    return JSONObject().put("ok", true)
                }
            }, httpClient = OkHttpClient())

            adapter.connect()
            assertTrue("Expected both serialized tool calls to finish", bothDone.await(6, TimeUnit.SECONDS))
            adapter.close()

            assertEquals(2, responseCreates.get())
            // Because toolMutex serializes execution, first call MUST end before second starts!
            assertEquals(4, executionLog.size)
            assertTrue(executionLog[0].startsWith("start:"))
            assertEquals(executionLog[0].replace("start:", "end:"), executionLog[1])
            assertTrue(executionLog[2].startsWith("start:"))
            assertEquals(executionLog[2].replace("start:", "end:"), executionLog[3])
        }
    }

    // ---- Shared Test Helpers ----

    private open class StubListener : LiveAdapterListener {
        override fun onStatusChanged(state: String, detail: String) {}
        override fun onSessionReady(info: SessionReadyInfo) {}
        override fun onTranscript(role: String, text: String, mode: String, final: Boolean, key: String) {}
        override fun onAudioChunk(pcm: ByteArray, sampleRate: Int, runId: String, turnId: String, chunkId: String, requireAck: Boolean) {}
        override fun onAudioDone(runId: String, turnId: String, requireAck: Boolean) {}
        override fun onAudioStop(runId: String, turnId: String, reason: String, requireAck: Boolean) {}
        override fun onUsageReceipt(audioDurationMs: Long, videoDurationMs: Long, webSearchCount: Int) {}
        override fun onError(code: String, message: String) {}
        override fun onDebugLog(dir: String, event: String, summary: String) {}
        override suspend fun onExecuteTool(name: String, args: JSONObject): JSONObject = JSONObject().put("ok", true)
    }

    private class LoopbackWsServer(
        private val wsHandler: (conn: Conn, text: String) -> Unit
    ) : AutoCloseable {
        private val server = ServerSocket(0)
        val port: Int get() = server.localPort
        @Volatile private var running = true

        init {
            thread(isDaemon = true) {
                while (running) {
                    val sock = runCatching { server.accept() }.getOrNull() ?: break
                    thread(isDaemon = true) { handle(sock) }
                }
            }
        }

        private fun handle(sock: Socket) {
            try {
                sock.soTimeout = 6000
                val inp = BufferedInputStream(sock.getInputStream())
                val out = sock.getOutputStream()
                val headers = mutableListOf<String>()
                val sb = StringBuilder()
                while (true) {
                    val b = inp.read()
                    if (b < 0) break
                    sb.append(b.toChar())
                    if (sb.endsWith("\r\n")) {
                        val line = sb.substring(0, sb.length - 2)
                        sb.setLength(0)
                        if (line.isEmpty()) break
                        headers.add(line)
                    }
                }
                val wsKey = headers.firstOrNull { it.lowercase().startsWith("sec-websocket-key:") }
                    ?.substringAfter(":")?.trim() ?: return
                val accept = Base64.getEncoder().encodeToString(
                    MessageDigest.getInstance("SHA-1")
                        .digest((wsKey + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray(Charsets.US_ASCII))
                )
                out.write(
                    ("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $accept\r\n\r\n")
                        .toByteArray(Charsets.US_ASCII)
                )
                out.flush()
                val conn = Conn(out)
                while (running && !sock.isClosed) {
                    val frame = readFrame(inp) ?: break
                    if (frame.first == 0x8) break
                    if (frame.first == 0x1) wsHandler(conn, String(frame.second, Charsets.UTF_8))
                }
            } catch (_: Exception) {
            } finally {
                runCatching { sock.close() }
            }
        }

        private fun readFrame(inp: InputStream): Pair<Int, ByteArray>? {
            val b1 = inp.read(); if (b1 < 0) return null
            val b2 = inp.read(); if (b2 < 0) return null
            val op = b1 and 0x0F
            val masked = (b2 and 0x80) != 0
            var len = (b2 and 0x7F).toLong()
            if (len == 126L) {
                len = (((inp.read() and 0xFF) shl 8) or (inp.read() and 0xFF)).toLong()
            } else if (len == 127L) {
                len = 0L; repeat(8) { len = (len shl 8) or (inp.read() and 0xFF).toLong() }
            }
            val mask = if (masked) ByteArray(4) { inp.read().toByte() } else null
            val data = ByteArray(len.toInt())
            var off = 0
            while (off < data.size) {
                val n = inp.read(data, off, data.size - off)
                if (n < 0) return null
                off += n
            }
            if (mask != null) for (i in data.indices) data[i] = (data[i].toInt() xor mask[i % 4].toInt()).toByte()
            return op to data
        }

        class Conn(private val out: OutputStream) {
            @Synchronized
            fun sendText(text: String) {
                val bytes = text.toByteArray(Charsets.UTF_8)
                val baos = ByteArrayOutputStream()
                baos.write(0x81)
                when {
                    bytes.size <= 125 -> baos.write(bytes.size)
                    bytes.size <= 65535 -> {
                        baos.write(126)
                        baos.write((bytes.size shr 8) and 0xFF)
                        baos.write(bytes.size and 0xFF)
                    }
                    else -> {
                        baos.write(127)
                        val l = bytes.size.toLong()
                        for (i in 7 downTo 0) baos.write(((l shr (i * 8)) and 0xFF).toInt())
                    }
                }
                baos.write(bytes)
                out.write(baos.toByteArray())
                out.flush()
            }
        }

        override fun close() {
            running = false
            runCatching { server.close() }
        }
    }
}
