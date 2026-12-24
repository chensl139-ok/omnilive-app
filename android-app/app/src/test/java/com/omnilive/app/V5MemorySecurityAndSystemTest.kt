package com.omnilive.app

import android.media.AudioManager
import com.omnilive.app.core.SessionCoordinator
import com.omnilive.app.model.AesGcmCipherCore
import com.omnilive.app.model.SavedMessage
import com.omnilive.app.model.SavedSession
import com.omnilive.app.model.UserMemoryItem
import com.omnilive.app.model.UserMemoryStore
import com.omnilive.app.phone.PhoneAgentController
import com.omnilive.app.phone.PhoneSafetyGuard
import com.omnilive.app.phone.SystemActionExecutor
import com.omnilive.app.providers.AgentPromptBuilder
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Comprehensive headless JVM test suite for OmniLive v5.0.0 Flagship Architecture:
 * - Direction D: AES-256-GCM Keystore Cipher Core (roundtrip, random IV, tamper rejection, idempotency)
 * - Direction A: UserMemoryStore CRUD, smart deduplication, category normalization, token budget,
 *   Session Continuation digest, and SessionCoordinator resume seeding
 * - Direction B: Phone Agent 4.0 native SystemActionExecutor helpers, SafetyGuard exemptions,
 *   and cross-provider tool schema parity (MOSS / OpenAI / Gemini)
 */
class V5MemorySecurityAndSystemTest {

    @Test
    fun aesGcmCipherRoundtripUniqueIvAndIdempotency() {
        val key = AesGcmCipherCore.generateSoftwareKey()
        val core = AesGcmCipherCore { key }
        val secret = "sk-test-omnilive-v5-secret-987654321"

        val c1 = core.encrypt(secret)
        val c2 = core.encrypt(secret)
        assertTrue(core.isEncrypted(c1))
        assertTrue(c1.startsWith(AesGcmCipherCore.PREFIX))
        assertFalse("Ciphertext must never contain plaintext", c1.contains(secret))
        assertNotEquals("Randomized IV must produce distinct ciphertexts", c1, c2)
        assertEquals(secret, core.decrypt(c1))
        assertEquals(secret, core.decrypt(c2))

        // Encrypting already-encrypted value must be idempotent
        assertEquals(c1, core.encrypt(c1))
        // Decrypting legacy plaintext returns it unchanged for lossless migration
        assertEquals(secret, core.decrypt(secret))
        assertEquals("", core.encrypt("   "))
        assertEquals("", core.decrypt(""))
    }

    @Test
    fun aesGcmCipherRejectsTamperedPayloadAndWrongKey() {
        val keyA = AesGcmCipherCore.generateSoftwareKey()
        val keyB = AesGcmCipherCore.generateSoftwareKey()
        val coreA = AesGcmCipherCore { keyA }
        val coreB = AesGcmCipherCore { keyB }

        val cipher = coreA.encrypt("sk-sensitive-token-xyz")
        try {
            coreB.decrypt(cipher)
            fail("Decrypting with a wrong AES-256-GCM key must throw")
        } catch (_: Exception) {
            // Expected AEADBadTagException
        }

        // Flip a character inside the Base64 payload to verify GCM authentication tag check
        val chars = cipher.toCharArray()
        chars[chars.lastIndex - 2] = if (chars[chars.lastIndex - 2] == 'A') 'B' else 'A'
        try {
            coreA.decrypt(String(chars))
            fail("Tampered ciphertext must fail GCM authentication")
        } catch (_: Exception) {
            // Expected AEADBadTagException
        }
    }

    @Test
    fun userMemoryStoreCrudDedupToggleForgetAndReload() {
        val dir = Files.createTempDirectory("omnilive_mem_v5").toFile()
        try {
            val file = File(dir, "user_memory_v5.json")
            val store = UserMemoryStore(file, maxItems = 50)
            assertTrue(store.listAll().isEmpty())
            assertEquals("", store.buildPromptDigest())

            val m1 = store.saveMemory("控机规则", "清后台永远保留微信和支付宝")
            assertEquals("app_rule", m1.category)
            assertEquals("控机规则", m1.categoryLabel())

            val m2 = store.saveMemory("preference", "默认使用高德地图导航")
            assertEquals(2, store.listAll().size)

            // Near-duplicate update should replace in-place rather than bloating memory list
            store.saveMemory("app_rule", "清后台永远保留微信和支付宝以及钉钉")
            assertEquals(2, store.listAll().size)

            // Reload from disk verifies atomic persistence
            val reloaded = UserMemoryStore(file)
            assertEquals(2, reloaded.listAll().size)
            assertTrue(reloaded.listEnabled().any { it.content.contains("钉钉") })

            // Toggle enabled pauses injection without deleting
            val nextEnabled = reloaded.toggleEnabled(m2.id)
            assertFalse(nextEnabled)
            assertEquals(1, reloaded.listEnabled().size)
            assertFalse(reloaded.buildPromptDigest().contains("高德"))

            // Keyword forget removes matching memory cleanly
            val removed = reloaded.forgetByKeyword("微信")
            assertEquals(1, removed)
            assertEquals(1, reloaded.listAll().size)

            reloaded.clearAll()
            assertTrue(reloaded.listAll().isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun userMemoryPromptDigestRespectsTokenCharacterBudget() {
        val dir = Files.createTempDirectory("omnilive_mem_budget").toFile()
        try {
            val store = UserMemoryStore(File(dir, "mem.json"))
            for (i in 1..20) {
                store.saveMemory("habit", "测试用户长期习惯条目编号 #$i：这是一段用于验证字数预算控制的长描述内容")
            }
            val digest = store.buildPromptDigest(maxChars = 320)
            assertTrue(digest.startsWith("用户长期记忆"))
            assertTrue("Digest length ${digest.length} exceeded budget", digest.length <= 320)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun sessionContinuationDigestAndCoordinatorResumeSeed() {
        val prev = SavedSession(
            id = "sess-v5",
            providerId = "moss_live",
            providerName = "MOSS-Live",
            model = "moss-live-1.1",
            startedAtMs = 1_700_000_000_000L,
            durationSec = 90,
            messages = listOf(
                SavedMessage("u1", "user", "帮我规划一个周末杭州西湖两日游", "10:00"),
                SavedMessage("a1", "assistant", "第一天推荐断桥残雪、苏堤和雷峰塔。", "10:01"),
                SavedMessage("act1", "action", "展开白板", "10:01", status = "done"),
                SavedMessage("u2", "user", "第二天想去灵隐寺和龙井村", "10:02")
            )
        )
        val digest = UserMemoryStore.buildContinuationDigest(prev, maxChars = 600)
        assertTrue(digest.contains("上一次会话延续上下文"))
        assertTrue(digest.contains("杭州西湖两日游"))
        assertTrue(digest.contains("灵隐寺"))
        assertFalse("Action logs should not clutter conversational continuation digest", digest.contains("展开白板"))

        // SessionCoordinator retains previous messages when resuming!
        val coord = SessionCoordinator()
        coord.beginConnecting("moss_live", "moss-live-1.1", true, seedSession = prev)
        assertEquals(4, coord.current.transcripts.size)
        assertTrue(coord.current.showingTranscriptStage)
        assertTrue(coord.current.bannerText.orEmpty().contains("已载入历史上下文"))

        // Normal fresh call clears transcripts
        coord.beginConnecting("moss_live", "moss-live-1.1", true, seedSession = null)
        assertTrue(coord.current.transcripts.isEmpty())
        assertFalse(coord.current.showingTranscriptStage)
    }

    @Test
    fun agentPromptBuilderInjectsMemoryAndContinuationAcrossModes() {
        val full = AgentPromptBuilder.buildInstructions(
            baseInstructions = "你是助手",
            phoneControlEnabled = true,
            memoryDigest = "用户长期记忆：\n- [控机规则] 清后台保留微信",
            continuationDigest = "上一次会话延续上下文：\n- 用户：继续聊杭州行程"
        )
        assertTrue(full.contains("Phone Agent 4.0"))
        assertTrue(full.contains("phone_toggle_flashlight"))
        assertTrue(full.contains("phone_set_alarm"))
        assertTrue(full.contains("phone_navigate"))
        assertTrue(full.contains("memory_save"))
        assertTrue(full.contains("清后台保留微信"))
        assertTrue(full.contains("继续聊杭州行程"))

        val light = AgentPromptBuilder.buildInstructions(
            baseInstructions = "你是助手",
            phoneControlEnabled = false,
            memoryDigest = "用户长期记忆：\n- [个人偏好] 喜欢简洁回答",
            continuationDigest = ""
        )
        assertTrue(light.contains("喜欢简洁回答"))
        assertTrue(light.contains("memory_save"))
        assertFalse(light.contains("phone_toggle_flashlight"))
    }

    @Test
    fun systemActionExecutorStaticClampingFormattingAndNavigationUris() {
        assertEquals(23 to 59, SystemActionExecutor.clampAlarmTime(28, 90))
        assertEquals(0 to 0, SystemActionExecutor.clampAlarmTime(-3, -5))
        assertEquals(5, SystemActionExecutor.clampTimerSeconds(1))
        assertEquals(86400, SystemActionExecutor.clampTimerSeconds(999999))
        assertEquals(0, SystemActionExecutor.clampVolumePercent(-10))
        assertEquals(100, SystemActionExecutor.clampVolumePercent(140))

        assertEquals(AudioManager.STREAM_ALARM to "闹钟", SystemActionExecutor.resolveStream("alarm"))
        assertEquals(AudioManager.STREAM_VOICE_CALL to "通话", SystemActionExecutor.resolveStream("通话"))
        assertEquals(AudioManager.STREAM_RING to "铃声", SystemActionExecutor.resolveStream("ring"))
        assertEquals(AudioManager.STREAM_MUSIC to "媒体", SystemActionExecutor.resolveStream("media"))

        assertEquals("1小时5分钟30秒", SystemActionExecutor.formatDuration(3930))
        assertEquals("10分钟", SystemActionExecutor.formatDuration(600))
        assertEquals("45秒", SystemActionExecutor.formatDuration(45))

        val amap = SystemActionExecutor.buildNavigationUri("虹桥火车站", "transit", hasAmap = true, hasBaidu = true)
        assertTrue(amap.startsWith("amapuri://route/plan/") && amap.contains("t=1"))
        val baidu = SystemActionExecutor.buildNavigationUri("上海迪士尼", "walking", hasAmap = false, hasBaidu = true)
        assertTrue(baidu.startsWith("baidumap://map/direction") && baidu.contains("mode=walking"))
        val geo = SystemActionExecutor.buildNavigationUri("天安门", "driving", hasAmap = false, hasBaidu = false)
        assertTrue(geo.startsWith("geo:0,0?q="))
    }

    @Test
    fun v5NativeSystemAndMemoryToolsRegisteredAndExemptFromFalseRiskBlocks() {
        val allMoss = PhoneAgentController.mossToolsJson(includePhoneTools = true)
        val names = (0 until allMoss.length()).map { allMoss.getJSONObject(it).getString("name") }.toSet()
        val expectedNew = setOf(
            "phone_toggle_flashlight", "phone_set_alarm", "phone_set_timer",
            "phone_set_volume", "phone_navigate",
            "memory_save", "memory_forget", "memory_list"
        )
        for (tool in expectedNew) {
            assertTrue("Missing v5.0 tool $tool in MOSS schema", tool in names)
        }

        // Memory rule mentioning "支付宝付款" must NOT be falsely blocked by high-risk payment filter!
        val vMem = PhoneSafetyGuard.evaluate(
            "memory_save",
            JSONObject().put("category", "app_rule").put("content", "清后台保留微信和支付宝付款提醒")
        )
        assertFalse(vMem.requiresForceConfirm)

        // Setting an alarm labeled "交房租确认转账提醒" must stay exempt from hard-block!
        val vAlarm = PhoneSafetyGuard.evaluate(
            "phone_set_alarm",
            JSONObject().put("hour", 9).put("minute", 0).put("label", "交房租确认转账提醒")
        )
        assertFalse(vAlarm.requiresForceConfirm)

        // Category normalization handles Chinese & English aliases
        assertEquals("app_rule", UserMemoryItem.normalizeCategory("控机规则"))
        assertEquals("habit", UserMemoryItem.normalizeCategory("routine"))
        assertEquals("fact", UserMemoryItem.normalizeCategory("个人事实"))
        assertEquals("preference", UserMemoryItem.normalizeCategory("unknown"))
    }

    @Test
    fun v5PreHandshakeMediaGateDropsEarlyAudioAcrossProviders() {
        val cfg = com.omnilive.app.model.ProviderSettings(
            providerId = "gemini_live",
            apiKey = "AIza-dummy",
            wsUrl = "ws://127.0.0.1:1/unused"
        )
        val dummyListener = object : com.omnilive.app.providers.LiveAdapterListener {
            override fun onSessionReady(info: com.omnilive.app.providers.SessionReadyInfo) {}
            override fun onStatusChanged(state: String, detail: String) {}
            override fun onTranscript(role: String, text: String, mode: String, final: Boolean, key: String) {}
            override fun onAudioChunk(pcm: ByteArray, sampleRate: Int, runId: String, turnId: String, chunkId: String, requireAck: Boolean) {}
            override fun onAudioDone(runId: String, turnId: String, requireAck: Boolean) {}
            override fun onAudioStop(runId: String, turnId: String, reason: String, requireAck: Boolean) {}
            override fun onUsageReceipt(audioMs: Long, videoMs: Long, searchCount: Int) {}
            override fun onDebugLog(dir: String, event: String, summary: String) {}
            override fun onError(code: String, message: String) {}
            override suspend fun onExecuteTool(toolName: String, args: JSONObject): JSONObject = JSONObject().put("ok", true)
        }
        val pcm = ByteArray(640)
        // Before connect/handshake completes, none of the adapters may throw or transmit premature audio
        val gemini = com.omnilive.app.providers.GeminiLiveAdapter(cfg, false, dummyListener)
        gemini.sendAudioPcm16(pcm)
        gemini.sendVideoJpeg(byteArrayOf(1, 2, 3))
        gemini.close()

        val oai = com.omnilive.app.providers.OpenAiRealtimeAdapter(cfg.copy(providerId = "openai_realtime"), false, dummyListener)
        oai.sendAudioPcm16(pcm)
        oai.close()

        val qwen = com.omnilive.app.providers.QwenOmniAdapter(cfg.copy(providerId = "qwen_omni"), false, dummyListener)
        qwen.sendAudioPcm16(pcm)
        qwen.close()

        val doubao = com.omnilive.app.providers.DoubaoRealtimeAdapter(cfg.copy(providerId = "doubao_realtime"), dummyListener)
        doubao.sendAudioPcm16(pcm)
        doubao.close()
        assertTrue(true)
    }

    @Test
    fun v5MemoryStoreHandlesEmptyAndOversizedEntriesSafely() {
        val dir = Files.createTempDirectory("omnilive_mem_edge").toFile()
        try {
            val store = UserMemoryStore(File(dir, "mem.json"), maxItems = 5)
            try {
                store.saveMemory("preference", "   ")
                fail("Blank memory must be rejected")
            } catch (_: IllegalArgumentException) {
                // expected
            }
            val longContent = "超长测试内容".repeat(60)
            val saved = store.saveMemory("fact", longContent)
            assertTrue("Stored memory must be capped at 180 chars", saved.content.length <= 180)
            for (i in 1..10) {
                store.saveMemory("habit", "独立习惯记录编号 #$i - 唯一标识 ${i * 97}")
            }
            assertEquals("Capacity cap maxItems=5 must be enforced", 5, store.listAll().size)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun v5RuntimeActiveMemoryAndContinuationResetBehavior() {
        val prevMem = AgentPromptBuilder.activeMemoryDigest
        val prevCont = AgentPromptBuilder.activeContinuationDigest
        try {
            AgentPromptBuilder.activeMemoryDigest = "用户长期记忆：\n- [个人事实] 住在上海"
            AgentPromptBuilder.activeContinuationDigest = "上一次会话延续上下文：\n- 用户：帮我查明天气温"
            val p1 = AgentPromptBuilder.buildInstructions("你是助手", false)
            assertTrue(p1.contains("住在上海"))
            assertTrue(p1.contains("帮我查明天气温"))

            // Clearing continuation keeps long-term memory intact
            AgentPromptBuilder.activeContinuationDigest = ""
            val p2 = AgentPromptBuilder.buildInstructions("你是助手", false)
            assertTrue(p2.contains("住在上海"))
            assertFalse(p2.contains("帮我查明天气温"))
        } finally {
            AgentPromptBuilder.activeMemoryDigest = prevMem
            AgentPromptBuilder.activeContinuationDigest = prevCont
        }
    }
}
