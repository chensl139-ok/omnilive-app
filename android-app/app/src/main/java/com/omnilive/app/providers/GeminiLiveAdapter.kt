package com.omnilive.app.providers

import com.omnilive.app.model.ProviderSettings
import com.omnilive.app.phone.PhoneAgentController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class GeminiLiveAdapter(
    private val settings: ProviderSettings,
    private val phoneControlEnabled: Boolean,
    private val listener: LiveAdapterListener,
    httpClient: OkHttpClient? = null
) : LiveProviderAdapter {

    override val providerId: String = "gemini_live"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client = httpClient ?: OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(0, TimeUnit.MILLISECONDS).build()
    @Volatile private var ws: WebSocket? = null
    private val closed = AtomicBoolean(false)
    private var turnSeq = 0
    @Volatile private var currentRunId = "gemini-1"
    @Volatile private var sessionEstablished = false
    @Volatile private var socketReadyForMedia = false
    @Volatile private var reconnectAttempt = 0
    @Volatile private var lastTurnRequestMs = 0L
    @Volatile private var ttfaLoggedForRun = ""

    override fun connect() {
        if (settings.apiKey.isBlank()) {
            listener.onError("missing_key", "Gemini API Key 未配置，请在设置中填写。")
            return
        }
        reconnectAttempt = 0
        openSocket()
    }

    private fun openSocket() {
        if (closed.get()) return
        socketReadyForMedia = false
        val base = settings.wsUrl.ifBlank {
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
        }
        val sep = if ('?' in base) "&" else "?"
        val url = "$base${sep}key=${URLEncoder.encode(settings.apiKey.trim(), "UTF-8")}"
        val rawModel = settings.model.ifBlank { "gemini-2.5-flash-native-audio-preview-12-2025" }
        val model = if (rawModel.startsWith("models/")) rawModel else "models/$rawModel"

        listener.onStatusChanged("connecting", "正在连接 Gemini Live...")
        listener.onDebugLog("sys", "ws.connect", "$base model=$model")

        ws = client.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (webSocket !== ws) return
                val setup = JSONObject().apply {
                    put("model", model)
                    put("generationConfig", JSONObject().apply {
                        put("responseModalities", JSONArray().put("AUDIO"))
                        put("speechConfig", JSONObject().put(
                            "voiceConfig",
                            JSONObject().put("prebuiltVoiceConfig", JSONObject().put("voiceName", settings.voiceId.ifBlank { "Aoede" }))
                        ))
                    })
                    put("inputAudioTranscription", JSONObject())
                    put("outputAudioTranscription", JSONObject())
                    val inst = AgentPromptBuilder.buildInstructions(settings.instructions, phoneControlEnabled)
                    if (inst.isNotBlank()) {
                        put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", inst))))
                    }
                    put("tools", PhoneAgentController.geminiToolsJson(includePhoneTools = phoneControlEnabled))
                }
                webSocket.send(JSONObject().put("setup", setup).toString())
                listener.onDebugLog("out", "setup", "model=$model")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (webSocket !== ws) return
                handleMessage(text)
            }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (webSocket !== ws) return
                handleMessage(bytes.utf8())
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (webSocket !== ws) return
                socketReadyForMedia = false
                val code = response?.code
                val retryable = code == null || code in setOf(429, 500, 502, 503, 504)
                if (sessionEstablished && retryable && scheduleReconnect(t.message ?: "HTTP $code")) return
                if (!closed.get()) {
                    val msg = "Gemini 连接失败: ${code ?: ""} ${t.message ?: ""}"
                    listener.onError("gemini_error", msg)
                    listener.onStatusChanged("closed", msg)
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (webSocket !== ws) return
                socketReadyForMedia = false
                if (!closed.get()) {
                    if (sessionEstablished && code != 1000 && scheduleReconnect("code $code")) return
                    listener.onStatusChanged("closed", "Gemini 已断开 ($code)")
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

    private fun handleMessage(raw: String) {
        val msg = runCatching { JSONObject(raw) }.getOrNull() ?: return
        if (msg.has("setupComplete")) {
            val wasReconnect = sessionEstablished
            sessionEstablished = true
            socketReadyForMedia = true
            reconnectAttempt = 0
            listener.onDebugLog("in", "setupComplete", "ready")
            listener.onSessionReady(
                SessionReadyInfo(
                    providerId = providerId,
                    sessionId = "gemini-${UUID.randomUUID().toString().take(8)}",
                    outputSampleRate = 24000,
                    negotiatedVideo = NegotiatedVideo(codec = null, mode = "jpeg", fps = 1),
                    requirePlaybackAck = false
                )
            )
            listener.onStatusChanged("ready", if (wasReconnect) "已自动重连恢复通话" else "Gemini Live 已就绪")
            return
        }

        msg.optJSONObject("toolCall")?.optJSONArray("functionCalls")?.let { calls ->
            scope.launch { handleToolCalls(calls) }
            return
        }

        val sc = msg.optJSONObject("serverContent") ?: return
        if (sc.optBoolean("interrupted", false)) {
            listener.onAudioStop(currentRunId, currentRunId, "interrupted", false)
            listener.onStatusChanged("listening", "已打断，继续聆听...")
        }
        sc.optJSONObject("inputTranscription")?.optString("text")?.takeIf { it.isNotEmpty() }?.let {
            listener.onTranscript("user", it, "delta", false, "u:$turnSeq")
        }
        sc.optJSONObject("outputTranscription")?.optString("text")?.takeIf { it.isNotEmpty() }?.let {
            listener.onTranscript("assistant", it, "delta", false, "a:$currentRunId")
        }
        sc.optJSONObject("modelTurn")?.optJSONArray("parts")?.let { parts ->
            for (i in 0 until parts.length()) {
                val p = parts.optJSONObject(i) ?: continue
                val inline = p.optJSONObject("inlineData")
                if (inline != null && inline.optString("mimeType").startsWith("audio/")) {
                    val pcm = Base64.getDecoder().decode(inline.optString("data"))
                    listener.onStatusChanged("speaking", "Gemini 回复中...")
                    listener.onAudioChunk(pcm, 24000, currentRunId, currentRunId, UUID.randomUUID().toString().take(8), false)
                }
            }
        }
        if (sc.optBoolean("turnComplete", false)) {
            listener.onAudioDone(currentRunId, currentRunId, false)
            turnSeq++
            currentRunId = "gemini-$turnSeq"
            listener.onStatusChanged("ready", "对话就绪")
        }
    }

    private suspend fun handleToolCalls(calls: JSONArray) {
        val responses = JSONArray()
        for (i in 0 until calls.length()) {
            val fc = calls.optJSONObject(i) ?: continue
            val id = fc.optString("id", UUID.randomUUID().toString().take(8))
            val name = fc.optString("name")
            val args = fc.optJSONObject("args") ?: JSONObject()
            val res = runCatching { listener.onExecuteTool(name, args) }
                .getOrElse { JSONObject().put("ok", false).put("error", it.message ?: "err") }
            val shot = res.optString("screenshot_data_url")
            res.remove("screenshot_data_url")
            res.remove("screenshot_caption")
            if (shot.contains(",")) {
                val rawB64 = shot.substringAfter(",")
                ws?.send(JSONObject().put("realtimeInput", JSONObject().put(
                    "mediaChunks", JSONArray().put(JSONObject().put("mimeType", "image/jpeg").put("data", rawB64))
                )).toString())
            }
            responses.put(JSONObject().put("id", id).put("name", name).put("response", res))
        }
        if (!closed.get() && responses.length() > 0) {
            ws?.send(JSONObject().put("toolResponse", JSONObject().put("functionResponses", responses)).toString())
        }
    }

    override fun sendAudioPcm16(pcm16k: ByteArray) {
        if (closed.get() || !socketReadyForMedia || pcm16k.isEmpty()) return
        val chunk = JSONObject()
            .put("mimeType", "audio/pcm;rate=16000")
            .put("data", Base64.getEncoder().encodeToString(pcm16k))
        ws?.send(JSONObject().put("realtimeInput", JSONObject().put("mediaChunks", JSONArray().put(chunk))).toString())
    }

    override fun sendVideoJpeg(jpegBytes: ByteArray) {
        if (closed.get() || !socketReadyForMedia || jpegBytes.isEmpty()) return
        val chunk = JSONObject()
            .put("mimeType", "image/jpeg")
            .put("data", Base64.getEncoder().encodeToString(jpegBytes))
        ws?.send(JSONObject().put("realtimeInput", JSONObject().put("mediaChunks", JSONArray().put(chunk))).toString())
    }

    override fun sendText(text: String) {
        val clean = text.trim()
        if (closed.get() || !socketReadyForMedia || clean.isEmpty()) return
        lastTurnRequestMs = System.currentTimeMillis()
        val turn = JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", clean)))
        ws?.send(JSONObject().put("clientContent", JSONObject().put("turns", JSONArray().put(turn)).put("turnComplete", true)).toString())
        listener.onTranscript("user", clean, "replace", true, "u:${UUID.randomUUID().toString().take(6)}")
    }

    override fun sendImageSnapshot(dataUrl: String, prompt: String) {
        if (closed.get() || dataUrl.isBlank()) return
        val b64 = if ("," in dataUrl) dataUrl.substringAfter(",") else dataUrl
        val parts = JSONArray()
            .put(JSONObject().put("inlineData", JSONObject().put("mimeType", "image/jpeg").put("data", b64)))
            .put(JSONObject().put("text", prompt.ifBlank { "请描述这个画面。" }))
        val turn = JSONObject().put("role", "user").put("parts", parts)
        ws?.send(JSONObject().put("clientContent", JSONObject().put("turns", JSONArray().put(turn)).put("turnComplete", true)).toString())
        listener.onTranscript("user", "[画面] ${prompt.ifBlank { "请描述这个画面" }}", "replace", true, "u:${UUID.randomUUID().toString().take(6)}")
    }

    override fun close() {
        if (closed.getAndSet(true)) return
        runCatching { ws?.close(1000, "hangup") }
        ws = null
        scope.cancel()
    }
}
