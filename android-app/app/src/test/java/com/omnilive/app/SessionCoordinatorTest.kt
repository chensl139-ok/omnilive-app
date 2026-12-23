package com.omnilive.app

import com.omnilive.app.core.CallPhase
import com.omnilive.app.core.SessionCoordinator
import com.omnilive.app.core.UiEffect
import com.omnilive.app.core.VisionSource
import com.omnilive.app.model.QuickPreset
import com.omnilive.app.model.SavedSession
import com.omnilive.app.phone.PhoneActionRecord
import com.omnilive.app.phone.PhoneConfirmRequest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for OmniLive v3.1.0 UDF SessionCoordinator:
 * Covers call lifecycle, preset dispatch queuing, Stage Board transitions,
 * transcript/action stream archiving, vision telemetry, and hands-free voice safety routing.
 */
class SessionCoordinatorTest {

    @Test
    fun callLifecycleAndPresetQueueingWorkCleanly() {
        var now = 1_000_000L
        val persisted = mutableListOf<SavedSession>()
        val coord = SessionCoordinator(clockMs = { now }, onPersistSession = { persisted.add(it) })

        val preset = QuickPreset("p1", "✦", "白板讲题", "公式", "prompt", "讲一下欧拉公式", true)
        val emitted = mutableListOf<UiEffect>()
        runBlocking {
            val job = launch { coord.effects.collect { emitted.add(it) } }

            // Dispatch preset while idle -> queues preset and requests call start
            coord.dispatchPreset(preset)
            assertEquals(CallPhase.IDLE, coord.current.callPhase)

            // Begin connecting -> fresh session ready -> dispatches queued preset once
            coord.beginConnecting("moss_live", "moss-live-1.1", true)
            assertEquals(CallPhase.CONNECTING, coord.current.callPhase)
            assertEquals("connecting", coord.current.orbState)

            now += 2_000L
            assertTrue(coord.onSessionReady())
            assertEquals(CallPhase.LIVE, coord.current.callPhase)
            assertEquals("ready", coord.current.orbState)
            // Reconnect session ready returns false so audio engine isn't restarted
            assertFalse(coord.onSessionReady())

            // Add transcripts + action + usage receipt -> archived on finish
            coord.onTranscript("user", "讲一下欧拉公式", "replace", true, "u:1")
            coord.onTranscript("assistant", "好的，", "delta", false, "a:1")
            coord.onTranscript("assistant", "欧拉公式是核心。", "delta", true, "a:1")
            assertEquals(2, coord.current.transcripts.size)
            assertEquals("好的，欧拉公式是核心。", coord.current.transcripts[1].text)
            assertTrue(coord.current.showTranscripts)

            now += 15_000L
            coord.onUsageReceipt(15_000L, 4_500L)
            assertEquals(15.0, coord.current.lastAudioUsageSec, 0.01)
            assertEquals(4.5, coord.current.lastVideoUsageSec, 0.01)
            assertTrue(persisted.isNotEmpty())
            assertEquals(2, persisted.last().messages.size)

            coord.beginClosing()
            assertEquals(CallPhase.CLOSING, coord.current.callPhase)
            coord.finishLocally("通话已结束")
            assertEquals(CallPhase.IDLE, coord.current.callPhase)
            // Keeps transcripts visible after call ends so user can read/copy without overlapping launchpad
            assertTrue(coord.current.showTranscripts)
            assertTrue(coord.current.showTranscriptTopBar)

            coord.returnToLaunchpad()
            assertFalse(coord.current.showTranscripts)
            assertNull(coord.current.bannerText)

            job.cancel()
        }
    }

    @Test
    fun stageBoardAndVisionStateUpdateDeterministically() {
        val coord = SessionCoordinator(clockMs = { 5_000L })
        coord.beginConnecting("moss_live", "moss-live-1.1", true)
        coord.onSessionReady()

        // Stage Board show -> minimize -> mini bar shown -> close -> hidden
        coord.onStageBoardShow("欧拉公式", "\$\$e^{i\\pi}+1=0\$\$", "rich")
        assertTrue(coord.current.stageBoard.hasContent())
        assertTrue(coord.current.stageBoard.isVisible)
        assertFalse(coord.current.showStageBoardMiniBar)

        coord.onStageBoardUpdate(null, "补充说明", append = true)
        assertTrue(coord.current.stageBoard.markdown.contains("补充说明"))

        coord.onStageBoardMinimized()
        assertTrue(coord.current.showStageBoardMiniBar)

        coord.requestStageBoardClose()
        assertFalse(coord.current.stageBoard.isVisible)
        assertFalse(coord.current.showStageBoardMiniBar)

        // Camera & Screen share telemetry + orb sizing
        assertEquals(172, coord.current.orbSizeDp)
        coord.setCameraState(active = true, liveStreaming = true, statsBadge = "● VP8 · 8fps")
        assertEquals(VisionSource.CAMERA, coord.current.visionSource)
        assertEquals(80, coord.current.orbSizeDp)
        assertTrue(coord.current.showTranscripts)

        coord.setCameraState(active = false, liveStreaming = false)
        coord.setScreenShareState(active = true, statsBadge = "● 屏幕 VP8 · 8fps")
        assertEquals(VisionSource.SCREEN, coord.current.visionSource)
        assertTrue(coord.current.showVisionBadge)
        assertEquals("盯屏中", coord.current.hudStatusLabel)
        assertTrue(coord.current.formatCallTelemetry(17_000L).contains("00:12"))
        assertTrue(coord.current.formatCallTelemetry(17_000L).contains("实时屏幕流"))
    }

    @Test
    fun phoneActionLoggingAndReplayGuardWork() {
        val coord = SessionCoordinator(clockMs = { 10_000L })
        coord.beginConnecting("moss_live", "moss-live-1.1", true)
        coord.onSessionReady()

        val recRunning = PhoneActionRecord(toolName = "phone_kill_app", summary = "强行停止后台：计算器", status = "running", detail = "执行中", actionId = "act1")
        coord.onPhoneActionLogged(recRunning)
        assertEquals(1, coord.current.transcripts.size)
        assertTrue(coord.current.activeAgentRunning)
        assertTrue(coord.current.showAgentLiveBar)
        assertEquals(1, coord.current.activeAgentStepCount)

        val rec = PhoneActionRecord(toolName = "phone_kill_app", summary = "强行停止后台：计算器", status = "done", detail = "已验证停止", actionId = "act1")
        coord.onPhoneActionLogged(rec)
        assertEquals(1, coord.current.transcripts.size) // updated in-place!
        assertFalse(coord.current.activeAgentRunning)
        assertEquals(1, coord.current.activeAgentStepCount)
        assertEquals("action", coord.current.transcripts[0].role)
        assertTrue(coord.current.bannerText!!.contains("强行停止后台：计算器"))

        // Replay blocked while live
        val dummySession = SavedSession("s1", "moss_live", "MOSS-Live", "moss-live-1.1", 1000L, 10, 10.0, 0.0, emptyList())
        assertFalse(coord.replaySession(dummySession))

        // Allowed once idle
        coord.finishLocally("已结束")
        assertTrue(coord.replaySession(dummySession))
        assertTrue(coord.current.showingTranscriptStage)
    }

    @Test
    fun voiceSafetyLoopRoutesConfirmPromptAndEmergencyStop() {
        val coord = SessionCoordinator()
        coord.showConfirmCard(PhoneConfirmRequest("r1", "tap", "点击支付按钮", "{}"))
        assertNotNull(coord.current.activeConfirm)

        // 1. Verbal approve clears confirm card
        val res1 = coord.routeVoiceSafetyLoop(
            userText = "确认执行",
            hasPendingConfirm = true,
            tryResolveConfirm = { true },
            hasPendingPrompt = false,
            tryResolvePrompt = { null },
            isControllingPhone = true
        )
        assertEquals("已口头允许执行", res1)
        assertNull(coord.current.activeConfirm)

        // 2. Verbal Stage Prompt pick
        val res2 = coord.routeVoiceSafetyLoop(
            userText = "选第二个",
            hasPendingConfirm = false,
            tryResolveConfirm = { null },
            hasPendingPrompt = true,
            tryResolvePrompt = { "公园散步" },
            isControllingPhone = false
        )
        assertEquals("已口头选择：公园散步", res2)

        // 3. Verbal emergency stop while controlling phone
        val res3 = coord.routeVoiceSafetyLoop(
            userText = "停！别动了",
            hasPendingConfirm = false,
            tryResolveConfirm = { null },
            hasPendingPrompt = false,
            tryResolvePrompt = { null },
            isControllingPhone = true
        )
        assertNotNull(res3)
        assertTrue(res3!!.contains("急停"))

        // Non-stop speech ignored
        val res4 = coord.routeVoiceSafetyLoop(
            userText = "今天天气真好",
            hasPendingConfirm = false,
            tryResolveConfirm = { null },
            hasPendingPrompt = false,
            tryResolvePrompt = { null },
            isControllingPhone = true
        )
        assertNull(res4)
    }

    @Test
    fun statusChangeSyncsOrbAndHudEffect() = runBlocking {
        val coord = SessionCoordinator()
        coord.beginConnecting("moss_live", "moss-live-1.1", true)
        coord.onSessionReady()

        coord.onAdapterStatusChanged("speaking", "AI 正在回复...")
        assertEquals("speaking", coord.current.orbState)
        assertEquals("回复中", coord.current.hudStatusLabel)

        coord.onAdapterStatusChanged("reconnecting", "第 1 次重连中")
        assertEquals("connecting", coord.current.orbState)
        assertTrue(coord.current.bannerText!!.contains("第 1 次重连中"))
    }
}
