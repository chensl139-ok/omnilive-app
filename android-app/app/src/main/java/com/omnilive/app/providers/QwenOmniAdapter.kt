package com.omnilive.app.providers

import com.omnilive.app.model.ProviderSettings
import com.omnilive.app.phone.PhoneAgentController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class QwenOmniAdapter(
    private val settings: ProviderSettings,
    private val phoneControlEnabled: Boolean,
    private val listener: LiveAdapterListener,
    httpClient: OkHttpClient? = null
) : LiveProviderAdapter {

    override val providerId: String = "qwen_omni"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client = httpClient ?: OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(0, TimeUnit.MILLISECONDS).build()
    private val toolMutex = Mutex()
    @Volatile private var ws: WebSocket? = null
    private val closed = AtomicBoolean(false)
    private val audioSent = AtomicInteger(0)
    @Volatile private var currentRunId = "qwen-1"
    @Volatile private var sessionEstablished = false
    @Volatile private var socketReadyForMedia = false
    @Volatile private var reconnectAttempt = 0

    override fun connect() {
        if (settings.apiKey.isBlank()) {
            listener.onError("missing_key", "通义千问 DashScope API Key 未配置，请在设置中填写。")
            return
        }
        reconnectAttempt = 0
        openSocket()
    }

    private fun openSocket() {
        if (closed.get()) return
        socketReadyForMedia = false
        val base = settings.wsUrl.ifBlank { "wss://dashscope.aliyuncs.com/api-ws/v1/realtime" }
        val model = settings.model.ifBlank { "qwen-omni-turbo-realtime" }
        val sep = if ('?' in base) "&" else "?"
        val url = "$base${sep}model=${URLEncoder.encode(model, "UTF-8")}"

        listener.onStatusChanged("connecting", "正在连接通义千问 ($model)...")
        val req = Request.Builder().url(url).header("Authorization", "Bearer ${settings.apiKey.trim()}").build()
        ws = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (webSocket !== ws) return
                val sess = JSONObject().apply {
                    put("modalities", JSONArray().put("text").put("audio"))
                    put("voice", settings.voiceId.ifBlank { "Chelsie" })
                    put("input_audio_format", "pcm16")
                    put("output_audio_format", "pcm16")
                    put("smooth_output", true)
                    put("turn_detection", JSONObject().put("type", "server_vad").put("threshold", 0.5).put("silence_duration_ms", 800))
                    val inst = AgentPromptBuilder.buildInstructions(settings.instructions, phoneControlEnabled)
                    if (inst.isNotBlank()) put("instructions", inst)
                    put("tools", PhoneAgentController.openAiToolsJson(includePhoneTools = phoneControlEnabled))
                }
                webSocket.send(JSONObject().put("event_id", "ev-${UUID.randomUUID().toString().take(8)}")
                    .put("type", "session.update").put("session", sess).toString())
                val wasReconnect = sessionEstablished
                sessionEstablished = true
                socketReadyForMedia = true
                reconnectAttempt = 0
                listener.onSessionReady(
                    SessionReadyInfo(
                        providerId = providerId,
                        sessionId = "qwen-${UUID.randomUUID().toString().take(8)}",
                        outputSampleRate = 24000,
                        negotiatedVideo = NegotiatedVideo(codec = null, mode = "jpeg", fps = 1),
                        requirePlaybackAck = false
                    )
                )
                listener.onStatusChanged("ready", if (wasReconnect) "已自动重连恢复通话" else "通义千问 Qwen-Omni 已就绪")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (webSocket !== ws) return
                handleEvent(text)
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (webSocket !== ws) return
                socketReadyForMedia = false
                val code = response?.code
                val retryable = code == null || code in setOf(429, 500, 502, 503, 504)
                if (sessionEstablished && retryable && scheduleReconnect(t.message ?: "HTTP $code")) return
                if (!closed.get()) {
                    val msg = "通义千问连接失败: ${code ?: ""} ${t.message ?: ""}"
                    listener.onError("qwen_error", msg)
                    listener.onStatusChanged("closed", msg)
                }
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (webSocket !== ws) return
                socketReadyForMedia = false
                if (!closed.get()) {
                    if (sessionEstablished && code != 1000 && scheduleReconnect("code $code")) return
                    listener.onStatusChanged("closed", "通义千问已断开 ($code)")
                }
            }
        })
    }

    private fun scheduleReconnect(reason: String): Boolean {
        if (reconnectAttempt >= 3 || closed.get()) return false
        reconnectAttempt++
        val waitMs = MossLiveAdapter.backoffDelayMs(reconnectAttempt)
        listener.onDebugLog("sys", "ws.reconnect", "attempt=$reconnectAttempt/3 wait=${waitMs}ms ($reason)")
        listener.onStatusChanged("reconnecting", "网络波动，正在自动重连 ($reconnectAttempt/3)...")
        scope.launch {
            delay(waitMs)
            if (!closed.get()) openSocket()
        }
        return true
    }

    private fun handleEvent(raw: String) {
        val ev = runCatching { JSONObject(raw) }.getOrNull() ?: return
        val type = ev.optString("type")
        if (type != "response.audio.delta") listener.onDebugLog("in", type, raw.take(200))
        when (type) {
            "input_audio_buffer.speech_started" -> {
                listener.onAudioStop(currentRunId, currentRunId, "speech_started", false)
                listener.onStatusChanged("listening", "正在聆听...")
            }
            "input_audio_buffer.speech_stopped" -> listener.onStatusChanged("thinking", "思考中...")
            "conversation.item.input_audio_transcription.completed" ->
                listener.onTranscript("user", ev.optString("transcript"), "replace", true, "u:${ev.optString("item_id")}")
            "response.created" ->
                currentRunId = ev.optJSONObject("response")?.optString("id").orEmpty().ifBlank { UUID.randomUUID().toString().take(8) }
            "response.audio.delta" -> {
                val d = ev.optString("delta")
                if (d.isNotEmpty()) {
                    val pcm = Base64.getDecoder().decode(d)
                    listener.onStatusChanged("speaking", "Qwen-Omni 回复中...")
                    listener.onAudioChunk(pcm, 24000, ev.optString("response_id", currentRunId), ev.optString("item_id", currentRunId), UUID.randomUUID().toString().take(8), false)
                }
            }
            "response.audio.done" -> listener.onAudioDone(ev.optString("response_id", currentRunId), ev.optString("item_id", currentRunId), false)
            "response.audio_transcript.delta", "response.text.delta" -> {
                val d = ev.optString("delta")
                if (d.isNotEmpty()) listener.onTranscript("assistant", d, "delta", false, "a:${ev.optString("item_id", currentRunId)}")
            }
            "response.audio_transcript.done", "response.text.done" -> {
                val t = ev.optString("transcript").ifEmpty { ev.optString("text") }
                if (t.isNotEmpty()) listener.onTranscript("assistant", t, "replace", true, "a:${ev.optString("item_id", currentRunId)}")
            }
            "response.function_call_arguments.done" -> {
                val cid = ev.optString("call_id")
                val name = ev.optString("name")
                val argsStr = ev.optString("arguments", "{}")
                if (cid.isNotBlank() && name.isNotBlank()) {
                    scope.launch {
                        toolMutex.withLock {
                            val res = runCatching { listener.onExecuteTool(name, runCatching { JSONObject(argsStr) }.getOrDefault(JSONObject())) }
                                .getOrElse { JSONObject().put("ok", false).put("error", it.message ?: "err") }
                            val screenshotUrl = res.optString("screenshot_data_url")
                            res.remove("screenshot_data_url")
                            res.remove("screenshot_caption")
                            if (closed.get()) return@withLock
                            // Phone Agent 3.0 parity: send tool screenshot via Qwen native input_image_buffer.append!
                            if (screenshotUrl.isNotBlank()) {
                                if (audioSent.get() == 0) sendAudioPcm16(ByteArray(640))
                                val b64 = if ("," in screenshotUrl) screenshotUrl.substringAfter(",") else screenshotUrl
                                ws?.send(
                                    JSONObject().put("event_id", "timg-${UUID.randomUUID().toString().take(8)}")
                                        .put("type", "input_image_buffer.append")
                                        .put("image", b64).toString()
                                )
                                listener.onDebugLog("out", "tool.screenshot", "appended image buffer for $name")
                            }
                            ws?.send(JSONObject().put("type", "conversation.item.create").put(
                                "item", JSONObject().put("type", "function_call_output").put("call_id", cid).put("output", res.toString())
                            ).toString())
                            ws?.send(JSONObject().put("type", "response.create").toString())
                        }
                    }
                }
            }
            "response.done" -> listener.onStatusChanged("ready", "对话就绪")
            "error" -> {
                val e = ev.optJSONObject("error")
                listener.onError(e?.optString("code", "qwen_error") ?: "qwen_error", e?.optString("message", raw) ?: raw)
            }
        }
    }

    override fun sendAudioPcm16(pcm16k: ByteArray) {
        if (closed.get() || !socketReadyForMedia || pcm16k.isEmpty()) return
        audioSent.incrementAndGet()
        ws?.send(JSONObject().put("event_id", "aud-${UUID.randomUUID().toString().take(8)}")
            .put("type", "input_audio_buffer.append")
            .put("audio", Base64.getEncoder().encodeToString(pcm16k)).toString())
    }

    override fun sendVideoJpeg(jpegBytes: ByteArray) {
        if (closed.get() || !socketReadyForMedia || jpegBytes.isEmpty() || audioSent.get() == 0) return
        ws?.send(JSONObject().put("event_id", "img-${UUID.randomUUID().toString().take(8)}")
            .put("type", "input_image_buffer.append")
            .put("image", Base64.getEncoder().encodeToString(jpegBytes)).toString())
    }

    override fun sendImageSnapshot(dataUrl: String, prompt: String) {
        if (closed.get() || dataUrl.isBlank()) return
        if (audioSent.get() == 0) sendAudioPcm16(ByteArray(640))
        val b64 = if ("," in dataUrl) dataUrl.substringAfter(",") else dataUrl
        ws?.send(JSONObject().put("event_id", "snap-${UUID.randomUUID().toString().take(8)}")
            .put("type", "input_image_buffer.append").put("image", b64).toString())
        if (prompt.isNotBlank()) sendText(prompt)
    }

    override fun sendText(text: String) {
        val clean = text.trim()
        if (closed.get() || clean.isEmpty()) return
        ws?.send(JSONObject().put("type", "conversation.item.create").put(
            "item", JSONObject().put("type", "message").put("role", "user")
                .put("content", JSONArray().put(JSONObject().put("type", "input_text").put("text", clean)))
        ).toString())
        ws?.send(JSONObject().put("type", "response.create").toString())
        listener.onTranscript("user", clean, "replace", true, "u:${UUID.randomUUID().toString().take(6)}")
    }

    override fun cancelResponse() {
        ws?.send(JSONObject().put("type", "response.cancel").toString())
    }

    override fun close() {
        if (closed.getAndSet(true)) return
        runCatching { ws?.close(1000, "hangup") }
        ws = null
        scope.cancel()
    }
}
