package com.omnilive.app.providers

import com.omnilive.app.model.ProviderSettings
import org.json.JSONObject

data class NegotiatedVideo(
    val codec: String? = null,
    val mode: String = "stream", // "stream" | "jpeg"
    val fps: Int = 8,
    val bitrateKbps: Int = 600,
    val maxLongSide: Int = 640
)

data class SessionReadyInfo(
    val providerId: String,
    val sessionId: String,
    val outputSampleRate: Int,
    val negotiatedVideo: NegotiatedVideo?,
    val requirePlaybackAck: Boolean
)

interface LiveAdapterListener {
    fun onSessionReady(info: SessionReadyInfo)
    fun onStatusChanged(state: String, detail: String)
    fun onTranscript(role: String, text: String, mode: String, final: Boolean, key: String)
    fun onAudioChunk(pcm: ByteArray, sampleRate: Int, runId: String, turnId: String, chunkId: String, requireAck: Boolean)
    fun onAudioDone(runId: String, turnId: String, requireAck: Boolean)
    fun onAudioStop(runId: String, turnId: String, reason: String, requireAck: Boolean)
    fun onUsageReceipt(audioMs: Long, videoMs: Long, searchCount: Int)
    fun onDebugLog(dir: String, event: String, summary: String)
    fun onError(code: String, message: String)
    suspend fun onExecuteTool(toolName: String, args: JSONObject): JSONObject
}

interface LiveProviderAdapter {
    val providerId: String
    fun connect()
    fun sendAudioPcm16(pcm16k: ByteArray)
    fun sendVideoEncoded(source: String, captureSamples: Long, keyFrame: Boolean, encoded: ByteArray) {}
    fun sendVideoJpeg(jpegBytes: ByteArray) {}
    fun sendText(text: String) {}
    fun sendImageSnapshot(dataUrl: String, prompt: String) {}
    fun setMicState(enabled: Boolean) {}
    fun setVideoState(source: String, enabled: Boolean) {}
    fun changeVoice(voiceId: String) {}
    fun reportPlaybackChunkCompleted(runId: String, turnId: String, chunkId: String) {}
    fun reportPlaybackCompleted(runId: String, turnId: String) {}
    fun reportPlaybackStopped(runId: String, turnId: String, playedAudioMs: Int, reason: String) {}
    fun cancelResponse() {}
    fun close()
}

object LiveProviderFactory {
    fun create(
        settings: ProviderSettings,
        phoneControlEnabled: Boolean,
        listener: LiveAdapterListener
    ): LiveProviderAdapter = when (settings.providerId) {
        "moss_live" -> MossLiveAdapter(settings, phoneControlEnabled, listener)
        "gemini_live" -> GeminiLiveAdapter(settings, phoneControlEnabled, listener)
        "openai_realtime", "custom_realtime" -> OpenAiRealtimeAdapter(settings, phoneControlEnabled, listener)
        "qwen_omni" -> QwenOmniAdapter(settings, phoneControlEnabled, listener)
        "doubao_realtime" -> DoubaoRealtimeAdapter(settings, listener)
        else -> MossLiveAdapter(settings, phoneControlEnabled, listener)
    }
}
