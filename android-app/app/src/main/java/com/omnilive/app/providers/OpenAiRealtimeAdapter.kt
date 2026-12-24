package com.omnilive.app.providers

import com.omnilive.app.audio.PcmResampler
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

/**
 * Supports both OpenAI Realtime (GA & Beta) and any Custom OpenAI-Realtime compatible endpoint.
 */
class OpenAiRealtimeAdapter(
    private val settings: ProviderSettings,
    private val phoneControlEnabled: Boolean,
    private val listener: LiveAdapterListener,
    httpClient: OkHttpClient? = null
) : LiveProviderAdapter {

    override val providerId: String = settings.providerId
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client = httpClient ?: OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(0, TimeUnit.MILLISECONDS).build()
    private val toolMutex = Mutex()
    @Volatile private var ws: WebSocket? = null
    private val closed = AtomicBoolean(false)
    private val apiMode = settings.apiMode.lowercase().ifBlank { "ga" }
    private val providerRate = settings.sampleRate.takeIf { it > 0 } ?: 24000
    @Volatile private var currentRunId = "oai-1"
    @Volatile private var readyEmitted = false
    @Volatile private var socketReadyForMedia = false
    @Volatile private var reconnectAttempt = 0
    @Volatile private var lastTurnRequestMs = 0L
    @Volatile private var ttfaLoggedForRun = ""

    override fun connect() {
        if (settings.apiKey.isBlank()) {
            listener.onError("missing_key", "API Key 未配置，请在设置中填写。")
            return
        }
        val base = settings.wsUrl.ifBlank { "wss://api.openai.com/v1/realtime" }.trim()
        if (base.isBlank()) {
            listener.onError("missing_url", "请先填写自定义 WebSocket URL。")
            return
        }
        reconnectAttempt = 0
        openSocket()
    }

    private fun openSocket() {
        if (closed.get()) return
        socketReadyForMedia = false
        val base = settings.wsUrl.ifBlank { "wss://api.openai.com/v1/realtime" }.trim()
        val model = settings.model.ifBlank { "gpt-realtime" }
        val params = mutableListOf<String>()
        if (model.isNotBlank() && model != "custom") {
            params.add("model=${URLEncoder.encode(model, "UTF-8")}")
        }
        if (settings.authMode == "query_key") {
            params.add("api_key=${URLEncoder.encode(settings.apiKey.trim(), "UTF-8")}")
        }
        val sep = if ('?' in base) "&" else "?"
        val url = if (params.isNotEmpty()) "$base$sep${params.joinToString("&")}" else base

        val reqBuilder = Request.Builder().url(url)
        when (settings.authMode) {
            "api_key_header" -> reqBuilder.header("api-key", settings.apiKey.trim())
            "query_key" -> {}
            else -> reqBuilder.header("Authorization", "Bearer ${settings.apiKey.trim()}")
        }
        if (apiMode == "beta") {
            reqBuilder.header("OpenAI-Beta", "realtime=v1")
        }

        listener.onStatusChanged("connecting", "正在连接 ${settings.providerId}...")
        listener.onDebugLog("sys", "ws.connect", url.substringBefore("api_key="))

        ws = client.newWebSocket(reqBuilder.build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (webSocket !== ws) return
                sendSessionUpdate(webSocket)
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
                if (readyEmitted && retryable && scheduleReconnect(t.message ?: "HTTP $code")) return
                if (!closed.get()) {
                    val msg = "连接失败: ${code ?: ""} ${t.message ?: ""}"
                    listener.onError("realtime_error", msg)
                    listener.onStatusChanged("closed", msg)
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (webSocket !== ws) return
                socketReadyForMedia = false
                if (!closed.get()) {
                    if (readyEmitted && code != 1000 && scheduleReconnect("code $code")) return
                    listener.onStatusChanged("closed", "连接已断开 ($code)")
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

    private fun sendSessionUpdate(sock: WebSocket) {
        val voice = settings.voiceId.ifBlank { if (apiMode == "ga") "marin" else "alloy" }
        val sess = if (apiMode == "ga") {
            JSONObject().apply {
                put("type", "realtime")
                put("output_modalities", JSONArray().put("audio"))
                put("audio", JSONObject()
                    .put("input", JSONObject()
                        .put("format", JSONObject().put("type", "audio/pcm").put("rate", providerRate))
                        .put("turn_detection", JSONObject().put("type", "server_vad").put("create_response", true).put("interrupt_response", true))
                    )
                    .put("output", JSONObject()
                        .put("format", JSONObject().put("type", "audio/pcm").put("rate", providerRate))
                        .put("voice", voice)
                    )
                )
            }
        } else {
            JSONObject().apply {
                put("modalities", JSONArray().put("text").put("audio"))
                put("voice", voice)
                put("input_audio_format", "pcm16")
                put("output_audio_format", "pcm16")
                put("input_audio_transcription", JSONObject().put("model", "whisper-1"))
                put("turn_detection", JSONObject().put("type", "server_vad"))
            }
        }
        val inst = AgentPromptBuilder.buildInstructions(settings.instructions, phoneControlEnabled)
        if (inst.isNotBlank()) sess.put("instructions", inst)
        sess.put("tools", PhoneAgentController.openAiToolsJson(includePhoneTools = phoneControlEnabled))
        sock.send(JSONObject().put("type", "session.update").put("session", sess).toString())
        listener.onDebugLog("out", "session.update", "mode=$apiMode voice=$voice")

        val wasReconnect = readyEmitted
        readyEmitted = true
        socketReadyForMedia = true
        reconnectAttempt = 0
        listener.onSessionReady(
            SessionReadyInfo(
                providerId = providerId,
                sessionId = "rt-${UUID.randomUUID().toString().take(8)}",
                outputSampleRate = providerRate,
                negotiatedVideo = null,
                requirePlaybackAck = false
            )
        )
        listener.onStatusChanged("ready", if (wasReconnect) "已自动重连恢复通话" else "Realtime 会话已就绪")
    }

    private fun handleEvent(raw: String) {
        val ev = runCatching { JSONObject(raw) }.getOrNull() ?: return
        val type = ev.optString("type")
        if (type != "response.audio.delta" && type != "response.output_audio.delta") {
            listener.onDebugLog("in", type, raw.take(200))
        }
        when (type) {
            "input_audio_buffer.speech_started" -> {
                listener.onAudioStop(currentRunId, currentRunId, "speech_started", false)
                listener.onStatusChanged("listening", "正在聆听...")
            }
            "input_audio_buffer.speech_stopped" -> {
                lastTurnRequestMs = System.currentTimeMillis()
                listener.onStatusChanged("thinking", "思考中...")
            }
            "conversation.item.input_audio_transcription.completed" ->
                listener.onTranscript("user", ev.optString("transcript"), "replace", true, "u:${ev.optString("item_id")}")
            "response.created" ->
                currentRunId = ev.optJSONObject("response")?.optString("id").orEmpty().ifBlank { UUID.randomUUID().toString().take(8) }
            "response.audio.delta", "response.output_audio.delta" -> {
                val delta = ev.optString("delta")
                if (delta.isNotEmpty()) {
                    if (lastTurnRequestMs > 0L && ttfaLoggedForRun != currentRunId) {
                        val ttfa = (System.currentTimeMillis() - lastTurnRequestMs).coerceIn(0L, 60000L)
                        ttfaLoggedForRun = currentRunId
                        listener.onDebugLog("sys", "ttfa", "${ttfa}ms")
                    }
                    val pcm = Base64.getDecoder().decode(delta)
                    listener.onStatusChanged("speaking", "AI 回复中...")
                    listener.onAudioChunk(pcm, providerRate, ev.optString("response_id", currentRunId), ev.optString("item_id", currentRunId), UUID.randomUUID().toString().take(8), false)
                }
            }
            "response.audio.done", "response.output_audio.done" ->
                listener.onAudioDone(ev.optString("response_id", currentRunId), ev.optString("item_id", currentRunId), false)
            "response.audio_transcript.delta", "response.output_audio_transcript.delta", "response.text.delta" -> {
                val d = ev.optString("delta")
                if (d.isNotEmpty()) listener.onTranscript("assistant", d, "delta", false, "a:${ev.optString("item_id", currentRunId)}")
            }
            "response.audio_transcript.done", "response.output_audio_transcript.done", "response.text.done" -> {
                val t = ev.optString("transcript").ifEmpty { ev.optString("text") }
                if (t.isNotEmpty()) listener.onTranscript("assistant", t, "replace", true, "a:${ev.optString("item_id", currentRunId)}")
            }
            "response.function_call_arguments.done" -> {
                val cid = ev.optString("call_id")
                val name = ev.optString("name")
                val argsStr = ev.optString("arguments", "{}")
                if (cid.isNotBlank() && name.isNotBlank()) {
                    scope.launch { runToolCall(cid, name, argsStr) }
                }
            }
            "response.done" -> listener.onStatusChanged("ready", "对话就绪")
            "error" -> {
                val e = ev.optJSONObject("error")
                listener.onError(e?.optString("code", "realtime_error") ?: "realtime_error", e?.optString("message", raw) ?: raw)
            }
        }
    }

    private suspend fun runToolCall(callId: String, name: String, argsStr: String) = toolMutex.withLock {
        val args = runCatching { JSONObject(argsStr) }.getOrDefault(JSONObject())
        val res = runCatching { listener.onExecuteTool(name, args) }
            .getOrElse { JSONObject().put("ok", false).put("error", it.message ?: "err") }
        val screenshotUrl = res.optString("screenshot_data_url")
        val screenshotCaption = res.optString("screenshot_caption").ifBlank {
            "这是刚截取的手机画面（含 #1..#N 编号与网格/放大图），请结合画面继续执行下一步。"
        }
        res.remove("screenshot_data_url")
        res.remove("screenshot_caption")
        if (closed.get()) return@withLock
        // Phone Agent 3.0 parity: attach tool screenshot as native multimodal input_image instead of dropping it!
        if (screenshotUrl.isNotBlank()) {
            ws?.send(
                JSONObject().put("type", "conversation.item.create").put(
                    "item", JSONObject()
                        .put("type", "message")
                        .put("role", "user")
                        .put("content", JSONArray()
                            .put(JSONObject().put("type", "input_text").put("text", screenshotCaption))
                            .put(JSONObject().put("type", "input_image").put("image_url", screenshotUrl))
                        )
                ).toString()
            )
            listener.onDebugLog("out", "tool.screenshot", "attached image for $name")
        }
        ws?.send(JSONObject().put("type", "conversation.item.create").put(
            "item", JSONObject().put("type", "function_call_output").put("call_id", callId).put("output", res.toString())
        ).toString())
        ws?.send(JSONObject().put("type", "response.create").toString())
    }

    override fun sendAudioPcm16(pcm16k: ByteArray) {
        if (closed.get() || !socketReadyForMedia || pcm16k.isEmpty()) return
        val up = PcmResampler.resampleMonoPcm16(pcm16k, 16000, providerRate)
        ws?.send(JSONObject().put("type", "input_audio_buffer.append").put("audio", Base64.getEncoder().encodeToString(up)).toString())
    }

    override fun sendText(text: String) {
        val clean = text.trim()
        if (closed.get() || !socketReadyForMedia || clean.isEmpty()) return
        lastTurnRequestMs = System.currentTimeMillis()
        ws?.send(JSONObject().put("type", "conversation.item.create").put(
            "item", JSONObject().put("type", "message").put("role", "user")
                .put("content", JSONArray().put(JSONObject().put("type", "input_text").put("text", clean)))
        ).toString())
        ws?.send(JSONObject().put("type", "response.create").toString())
        listener.onTranscript("user", clean, "replace", true, "u:${UUID.randomUUID().toString().take(6)}")
    }

    override fun sendImageSnapshot(dataUrl: String, prompt: String) {
        if (closed.get() || dataUrl.isBlank()) return
        val p = prompt.ifBlank { "请结合这张画面回答。" }
        ws?.send(JSONObject().put("type", "conversation.item.create").put(
            "item", JSONObject().put("type", "message").put("role", "user")
                .put("content", JSONArray()
                    .put(JSONObject().put("type", "input_text").put("text", p))
                    .put(JSONObject().put("type", "input_image").put("image_url", dataUrl))
                )
        ).toString())
        ws?.send(JSONObject().put("type", "response.create").toString())
        listener.onTranscript("user", "[画面] $p", "replace", true, "u:${UUID.randomUUID().toString().take(6)}")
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
