package com.omnilive.app

import com.omnilive.app.audio.PcmResampler
import com.omnilive.app.phone.PhoneAgentController
import com.omnilive.app.providers.DoubaoRealtimeAdapter
import org.junit.Assert.assertEquals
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
        assertTrue(tools.length() >= 8)
        for (i in 0 until tools.length()) {
            val t = tools.getJSONObject(i)
            val mode = t.getString("execution_mode")
            val ro = t.getBoolean("read_only")
            if (mode == "async_query") assertTrue(ro)
            if (mode == "async_effect") assertTrue(!ro)
        }
    }

    @Test
    fun doubaoBinaryFrameHasValidHeaderAndPayload() {
        val frame = DoubaoRealtimeAdapter.encodeFrame(1, 100, "{}".toByteArray(), "sid-1", 1, true)
        assertTrue(frame.size > 16)
        assertEquals(0x11.toByte(), frame[0])
        assertEquals(0x14.toByte(), frame[1])
        assertEquals(0x11.toByte(), frame[2])
    }
}
