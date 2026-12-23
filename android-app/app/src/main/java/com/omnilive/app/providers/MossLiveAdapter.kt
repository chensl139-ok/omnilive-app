package com.omnilive.app.providers

import com.omnilive.app.model.ProviderSettings
import com.omnilive.app.model.VoiceItem
import com.omnilive.app.phone.PhoneAgentController
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Direct native MOSS-Live 1.1 / 1.0 / Simultaneous Interpretation OkHttp WebSocket adapter.
 * Connects straight from the Android phone to wss://api.mosi.cn/v1/realtime with Bearer auth.
 */
class MossLiveAdapter(
    private val settings: ProviderSettings,
    private val phoneControlEnabled: Boolean,
    private val listener: LiveAdapterListener,
    httpClient: OkHttpClient? = null
) : LiveProviderAdapter {

    override val providerId: String = "moss_live"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client = httpClient ?: OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(25, TimeUnit.SECONDS)
        .build()

    @Volatile private var ws: WebSocket? = null
    private val closed = AtomicBoolean(false)
    @Volatile private var taggedV1 = false
    @Volatile private var sessionId = ""
    @Volatile private var outputSampleRate = 48000
    @Volatile private var negotiatedVideo: NegotiatedVideo? = null
    @Volatile private var pendingAudioCtx: JSONObject? = null
    @Volatile private var activeRunId = "run"
    @Volatile private var activeTurnId = "turn"
    private val isInterpret = settings.model.endsWith(":interpret")
    private val seenCallIds = ConcurrentHashMap.newKeySet<String>()
    private val callCreatedWaiters = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    private val toolMutex = Mutex()
    @Volatile private var closeWaiter: CompletableDeferred<Boolean>? = null
    @Volatile private var mediaInitialized = false
    @Volatile private var sessionEstablished = false
    @Volatile private var socketReadyForMedia = false
    @Volatile private var attempt = 0
    @Volatile private var reconnectAttempt = 0
    @Volatile private var lastMicEnabled = true
    @Volatile private var lastVideoSource: String? = null
    @Volatile private var lastVideoEnabled = false

    private fun buildWsUrl(): String {
        val rawModel = settings.model.ifBlank { "moss-live-1.1" }
        val base = settings.wsUrl.ifBlank { "wss://api.mosi.cn/v1/realtime" }.trimEnd('/')
        if (isInterpret) {
            val m = rawModel.substringBefore(":").ifBlank { "moss-live-1.1" }
            val root = base.replace("/v1/realtime", "")
            val sb = StringBuilder("$root/v1/realtime/interpret?model=${enc(m)}&source=zh&target=en&bidirectional=1")
            if (settings.voiceId.isNotBlank()) sb.append("&voice=${enc(settings.voiceId)}")
            return sb.toString()
        }
        val sep = if ('?' in base) "&" else "?"
        return "$base${sep}model=${enc(rawModel)}"
    }

    private fun enc(v: String) = URLEncoder.encode(v, "UTF-8")

    override fun connect() {
        if (settings.apiKey.isBlank()) {
            listener.onError("missing_key", "MOSS-Live API Key 未配置，请在设置中填写。")
            return
        }
        attempt = 0
        openSocket()
    }

    private fun openSocket() {
        if (closed.get()) return
        val url = buildWsUrl()
        socketReadyForMedia = false
        mediaInitialized = false
        taggedV1 = false
        listener.onStatusChanged("connecting", "正在连接 MOSS-Live (${settings.model})...")
        listener.onDebugLog("sys", "ws.connect", url)

        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${settings.apiKey.trim()}")
            .build()

        ws = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (webSocket !== ws) return
                sendJson(JSONObject().put("action", "attach_session").put("session_id", JSONObject.NULL))
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (webSocket !== ws) return
                handleText(text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (webSocket !== ws) return
                handleBinary(bytes.toByteArray())
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                if (webSocket !== ws) return
                socketReadyForMedia = false
                listener.onDebugLog("sys", "ws.closing", "code=$code reason=$reason")
                // Acknowledge close frame promptly so OkHttp fires onClosed() without stalling
                runCatching { webSocket.close(code, reason) }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (webSocket !== ws) return
                socketReadyForMedia = false
                closeWaiter?.complete(true)
                if (!closed.get()) {
                    if (sessionEstablished && code != 1000 && scheduleReconnect("连接异常中断 (code $code)")) {
                        return
                    }
                    listener.onStatusChanged("closed", "连接已断开 (code $code)")
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (webSocket !== ws) return
                socketReadyForMedia = false
                val code = response?.code
                val trace = response?.header("x-trace-id").orEmpty()
                val body = runCatching { response?.body?.string().orEmpty() }.getOrDefault("")
                val upstreamMsg = runCatching {
                    JSONObject(body).optJSONObject("error")?.optString("message").orEmpty()
                }.getOrDefault(body).ifBlank { t.message ?: "连接失败" }

                val retryableHttp = code in setOf(429, 500, 502, 503, 504)
                val nonAuthNetworkDrop = (code == null || retryableHttp)
                if (sessionEstablished && nonAuthNetworkDrop && !closed.get()) {
                    if (scheduleReconnect(upstreamMsg)) return
                }
                if (!sessionEstablished && retryableHttp && attempt < 2 && !closed.get()) {
                    attempt++
                    val waitMs = if (attempt == 1) 800L else 1800L
                    listener.onDebugLog("sys", "ws.retry", "HTTP $code ($upstreamMsg)，${waitMs}ms 后自动重试")
                    listener.onStatusChanged("connecting", "MOSS 服务端瞬时波动 (HTTP $code)，正在自动重试 (${attempt + 1}/3)...")
                    scope.launch {
                        delay(waitMs)
                        if (!closed.get()) openSocket()
                    }
                    return
                }

                closeWaiter?.complete(true)
                if (!closed.get()) {
                    val traceTag = if (trace.isNotBlank()) " [trace:$trace]" else ""
                    val msg = when {
                        code == 402 -> "MOSS 账号余额/额度不足 (HTTP 402: $upstreamMsg)$traceTag"
                        code == 429 -> "MOSS 限流或并发已满 (HTTP 429: $upstreamMsg)$traceTag"
                        code == 401 || code == 403 -> "MOSS API Key 鉴权失败 (HTTP $code: $upstreamMsg)$traceTag"
                        code != null && code >= 500 -> "MOSS 平台临时故障 (HTTP $code: $upstreamMsg)$traceTag"
                        else -> "连接异常: $upstreamMsg"
                    }
                    listener.onError("connect_failed", msg)
                    listener.onStatusChanged("closed", msg)
                }
            }
        })
    }

    private fun scheduleReconnect(reason: String): Boolean {
        if (reconnectAttempt >= 3 || closed.get()) return false
        reconnectAttempt++
        val delayMs = backoffDelayMs(reconnectAttempt)
        listener.onDebugLog("sys", "ws.reconnect", "attempt=$reconnectAttempt/3 wait=${delayMs}ms ($reason)")
        listener.onStatusChanged("reconnecting", "网络波动，正在自动重连 ($reconnectAttempt/3)...")
        scope.launch {
            delay(delayMs)
            if (!closed.get()) openSocket()
        }
        return true
    }

    private fun sendJson(obj: JSONObject, logSummary: String? = null) {
        val sock = ws ?: return
        val action = obj.optString("action", "json")
        sock.send(obj.toString())
        if (action != "playback.chunk.completed") {
            listener.onDebugLog("out", action, (logSummary ?: obj.toString()).take(220))
        }
    }

    private fun handleBinary(pcm: ByteArray) {
        val ctx = pendingAudioCtx
        pendingAudioCtx = null
        val runId = ctx?.optString("run_id").orEmpty().ifBlank { activeRunId }
        val turnId = ctx?.optString("turn_id").orEmpty().ifBlank { activeTurnId }
        val chunkId = ctx?.optString("chunk_id").orEmpty().ifBlank { UUID.randomUUID().toString().take(8) }
        listener.onAudioChunk(pcm, outputSampleRate, runId, turnId, chunkId, true)
    }

    private fun handleText(raw: String) {
        val msg = runCatching { JSONObject(raw) }.getOrNull() ?: return
        val action = msg.optString("action", msg.optString("type", "unknown"))
        val data = msg.optJSONObject("data") ?: JSONObject()

        if (action != "response.audio.context") {
            listener.onDebugLog("in", action, data.toString().take(240))
        }

        when (action) {
            "session_attached" -> {
                sessionId = data.optString("session_id")
                if (isInterpret) {
                    sendMediaInit()
                } else if (settings.voiceId.isNotBlank()) {
                    sendJson(JSONObject().put("action", "change_voice").put("voice_name", settings.voiceId))
                } else {
                    sendSessionUpdate()
                }
            }

            "voice_changed" -> {
                if (!mediaInitialized) {
                    sendSessionUpdate()
                }
            }

            "session.updated" -> {
                val err = data.optString("error")
                if (err.isNotBlank()) {
                    listener.onError("session_update_failed", err)
                }
                if (!mediaInitialized) {
                    sendMediaInit()
                }
            }

            "media.configured" -> {
                val err = data.optString("error")
                if (err.isBlank()) {
                    data.optJSONObject("output_audio")?.optInt("sample_rate", 48000)?.let {
                        if (it > 0) outputSampleRate = it
                    }
                    data.optJSONObject("video")?.optJSONObject("stream")?.let { vs ->
                        val codec = vs.optString("codec")
                        if (codec.isNotBlank()) {
                            negotiatedVideo = NegotiatedVideo(
                                codec = codec,
                                mode = "stream",
                                fps = vs.optInt("fps", 8),
                                bitrateKbps = vs.optInt("bitrate_kbps", 600),
                                maxLongSide = vs.optInt("max_long_side", 640)
                            )
                        }
                    }
                }
                val wasReconnect = sessionEstablished
                sessionEstablished = true
                socketReadyForMedia = true
                reconnectAttempt = 0
                sendJson(JSONObject().put("action", "mic_state").put("enabled", lastMicEnabled))
                if (wasReconnect && lastVideoEnabled && lastVideoSource != null) {
                    setVideoState(lastVideoSource!!, true)
                }
                listener.onSessionReady(
                    SessionReadyInfo(
                        providerId = providerId,
                        sessionId = sessionId,
                        outputSampleRate = outputSampleRate,
                        negotiatedVideo = negotiatedVideo,
                        requirePlaybackAck = true
                    )
                )
                listener.onStatusChanged(
                    "ready",
                    if (wasReconnect) "已自动重连恢复通话 · 继续对话" else "MOSS-Live 已连通 · 直接说话、共享屏幕或操控手机"
                )
            }

            "input.speech.started" -> listener.onStatusChanged("listening", "正在聆听...")
            "input.speech.stopped" -> listener.onStatusChanged("thinking", "思考中...")

            "input.transcript.updated" ->
                listener.onTranscript("user", data.optString("text"), "replace", false, "u:${data.optString("turn")}")
            "input.transcript.done" ->
                listener.onTranscript("user", data.optString("text"), "replace", true, "u:${data.optString("turn")}")
            "input.transcript.revised" ->
                listener.onTranscript("user", data.optString("text"), "replace", true, "u:${data.optString("turn")}")

            "response.created" -> {
                activeRunId = data.optString("run_id", activeRunId)
                activeTurnId = data.optString("turn_id", activeRunId)
                listener.onStatusChanged("thinking", "正在回复...")
            }

            "response.audio.started" -> {
                activeRunId = data.optString("run_id", activeRunId)
                activeTurnId = data.optString("turn_id", activeRunId)
                listener.onStatusChanged("speaking", "AI 回复中（随时插话打断）")
            }

            "response.audio.context" -> pendingAudioCtx = data

            "response.audio.done" -> {
                val r = data.optString("run_id", activeRunId)
                val t = data.optString("turn_id", r)
                listener.onAudioDone(r, t, true)
            }

            "response.audio.stop" -> {
                val r = data.optString("run_id", activeRunId)
                val t = data.optString("turn_id", r)
                listener.onAudioStop(r, t, data.optString("reason", "interrupted"), true)
                listener.onStatusChanged("listening", "已打断，继续聆听...")
            }

            "output.transcript.updated" -> {
                val k = "a:${data.optString("run_id", data.optString("turn_id"))}"
                listener.onTranscript("assistant", data.optString("text"), "replace", false, k)
            }

            "output.transcript.done" -> {
                val k = "a:${data.optString("run_id", data.optString("turn_id"))}"
                listener.onTranscript("assistant", data.optString("text"), "replace", true, k)
            }

            "response.interrupted" -> {
                val txt = data.optString("text")
                if (txt.isNotBlank()) {
                    val k = "a:${data.optString("run_id", data.optString("turn_id"))}"
                    listener.onTranscript("assistant", txt, "replace", true, k)
                }
                listener.onStatusChanged("ready", "对话就绪")
            }

            "response.ended" -> listener.onStatusChanged("ready", "对话就绪")

            "conversation.item.created" -> {
                val item = data.optJSONObject("item")
                val callId = item?.optString("call_id").orEmpty()
                val itemId = item?.optString("id").orEmpty()
                if (callId.isNotBlank()) {
                    callCreatedWaiters.remove(callId)?.complete(true)
                }
                if (itemId.isNotBlank()) {
                    callCreatedWaiters.remove(itemId)?.complete(true)
                }
            }

            "response.function_call_arguments.done" -> {
                val callId = data.optString("call_id")
                val name = data.optString("name")
                val argsStr = data.optString("arguments", "{}")
                if (callId.isNotBlank() && name.isNotBlank() && seenCallIds.add(callId)) {
                    scope.launch { runToolCall(callId, name, argsStr) }
                }
            }

            "session.closed" -> {
                val u = data.optJSONObject("usage")
                if (u != null) {
                    listener.onUsageReceipt(
                        u.optLong("audio_duration_ms", 0L),
                        u.optLong("video_duration_ms", 0L),
                        u.optInt("web_search_count", 0)
                    )
                }
                closeWaiter?.complete(true)
            }

            "error" -> {
                val errObj = data.optJSONObject("error")
                val code = errObj?.optString("code").orEmpty().ifBlank { "moss_error" }
                val message = errObj?.optString("message").orEmpty().ifBlank { data.toString() }
                listener.onError(code, message)
            }
        }
    }

    private fun sendSessionUpdate() {
        val sess = JSONObject()
        if (settings.personaName.isNotBlank()) {
            sess.put("persona", JSONObject().put("name", settings.personaName))
        }
        val inst = AgentPromptBuilder.buildInstructions(settings.instructions, phoneControlEnabled)
        if (inst.isNotBlank()) sess.put("instructions", inst)
        val validLangs = setOf("zh", "en", "ja", "ko", "de", "fr", "es", "ru", "it", "pt", "tr", "el", "id", "ms", "auto")
        if (settings.replyLanguage in validLangs) {
            sess.put("reply_language", settings.replyLanguage)
        }
        if (settings.scenarioPreset in setOf("eager", "normal", "cautious")) {
            sess.put("scenario", JSONObject().put("preset", settings.scenarioPreset))
        }
        sess.put("tools", PhoneAgentController.mossToolsJson(includePhoneTools = phoneControlEnabled))
        sendJson(JSONObject().put("action", "session.update").put("session", sess))
    }

    private fun sendMediaInit() {
        mediaInitialized = true
        if (!isInterpret) {
            sendJson(
                JSONObject().put("action", "client_context.update")
                    .put("context", JSONObject().put("time_zone", TimeZone.getDefault().id))
            )
        }
        sendJson(JSONObject().put("action", "media.mode").put("binary_protocol", "tagged-v1"))
        taggedV1 = true

        val cfg = JSONObject().apply {
            put("action", "media.configure")
            put("output_audio", JSONObject().put("format", "pcm16").put("sample_rate", 48000))
            put("input_audio", JSONObject().put("format", "pcm16"))
            put("playback", "client")
            if (!isInterpret) {
                put("video", JSONObject()
                    .put("stream", JSONObject()
                        .put("codecs", JSONArray().put("vp8").put("h264"))
                        .put("fps", 8)
                        .put("bitrate_kbps", 600)
                        .put("keyframe_interval_ms", 3000)
                        .put("max_long_side", 640)
                    )
                    .put("interval_ms", 1000)
                    .put("max_long_side", 512)
                    .put("jpeg_quality", 0.75)
                )
            }
        }
        sendJson(cfg)
    }

    private suspend fun runToolCall(callId: String, name: String, rawArgs: String) = toolMutex.withLock {
        val args = runCatching { JSONObject(rawArgs) }.getOrDefault(JSONObject())
        listener.onDebugLog("sys", "tool.exec", "$name(${args.toString().take(160)})")
        val result = runCatching { listener.onExecuteTool(name, args) }
            .getOrElse { JSONObject().put("ok", false).put("error", it.message ?: "tool_failed") }

        if (closed.get()) return@withLock
        val screenshotUrl = result.optString("screenshot_data_url")
        val screenshotCaption = result.optString("screenshot_caption").ifBlank {
            "这是刚截取的手机画面（已标注可点数字编号 #1..#N 与网格或 3 倍放大狙击格 Z1~Z36，红十字表示上次点击落点）。请仔细看清并精准执行下一步。"
        }
        result.remove("screenshot_data_url")
        result.remove("screenshot_caption")

        if (screenshotUrl.isNotBlank()) {
            val scrId = "scr-${UUID.randomUUID().toString().take(8)}"
            val scrWaiter = CompletableDeferred<Boolean>()
            callCreatedWaiters[scrId] = scrWaiter
            sendJson(
                JSONObject().put("action", "conversation.item.create").put(
                    "item", JSONObject()
                        .put("id", scrId)
                        .put("type", "message")
                        .put("role", "user")
                        .put("content", JSONArray()
                            .put(JSONObject().put("type", "input_text").put("text", screenshotCaption))
                            .put(JSONObject().put("type", "input_image").put("image_url", screenshotUrl))
                        )
                ),
                logSummary = "attach phone screenshot ($scrId)"
            )
            withTimeoutOrNull(2500L) { scrWaiter.await() }
            callCreatedWaiters.remove(scrId)
        }

        val waiter = CompletableDeferred<Boolean>()
        callCreatedWaiters[callId] = waiter
        sendJson(
            JSONObject().put("action", "conversation.item.create").put(
                "item", JSONObject()
                    .put("type", "function_call_output")
                    .put("call_id", callId)
                    .put("output", result.toString())
            )
        )
        withTimeoutOrNull(4000L) { waiter.await() }
        callCreatedWaiters.remove(callId)

        sendJson(
            JSONObject().put("action", "response.create")
                .put("response", JSONObject().put("call_ids", JSONArray().put(callId)))
        )
    }

    override fun sendAudioPcm16(pcm16k: ByteArray) {
        val sock = ws ?: return
        if (closed.get() || !socketReadyForMedia || pcm16k.isEmpty()) return
        val frame = if (taggedV1) {
            ByteArray(1 + pcm16k.size).apply {
                this[0] = 0x00
                System.arraycopy(pcm16k, 0, this, 1, pcm16k.size)
            }
        } else pcm16k
        sock.send(frame.toByteString())
    }

    override fun sendVideoEncoded(source: String, captureSamples: Long, keyFrame: Boolean, encoded: ByteArray) {
        val sock = ws ?: return
        if (closed.get() || !socketReadyForMedia || isInterpret || negotiatedVideo == null || encoded.isEmpty()) return
        val tag: Byte = if (source == "screen") 0x06 else 0x05
        val buf = ByteBuffer.allocate(10 + encoded.size).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(tag)
        buf.putLong(captureSamples)
        buf.put(if (keyFrame) 1.toByte() else 0.toByte())
        buf.put(encoded)
        sock.send(buf.array().toByteString())
    }

    override fun setMicState(enabled: Boolean) {
        lastMicEnabled = enabled
        if (!socketReadyForMedia) return
        sendJson(JSONObject().put("action", "mic_state").put("enabled", enabled))
    }

    override fun setVideoState(source: String, enabled: Boolean) {
        if (isInterpret || negotiatedVideo == null) return
        val src = if (source == "screen") "screen" else "camera"
        lastVideoSource = src
        lastVideoEnabled = enabled
        sendJson(JSONObject().put("action", "video.state").put("source", src).put("enabled", enabled))
        if (enabled) {
            sendJson(JSONObject().put("action", "video.stream_focus").put("source", src))
        }
    }

    override fun changeVoice(voiceId: String) {
        if (voiceId.isNotBlank() && !isInterpret) {
            sendJson(JSONObject().put("action", "change_voice").put("voice_name", voiceId))
        }
    }

    override fun sendText(text: String) {
        val clean = text.trim()
        if (clean.isEmpty() || isInterpret) return
        val itemId = "usr-${UUID.randomUUID().toString().take(10)}"
        sendJson(
            JSONObject().put("action", "conversation.item.create").put(
                "item", JSONObject()
                    .put("id", itemId)
                    .put("type", "message")
                    .put("role", "user")
                    .put("content", clean)
            )
        )
        listener.onTranscript("user", clean, "replace", true, "u:$itemId")
        sendJson(
            JSONObject().put("action", "response.create")
                .put("response", JSONObject()
                    .put("instructions", "请直接自然地回复用户刚发送的文字消息：${clean.take(2000)}")
                    .put("interrupt", true)
                )
        )
    }

    override fun sendImageSnapshot(dataUrl: String, prompt: String) {
        if (isInterpret || dataUrl.isBlank()) return
        val itemId = "img-${UUID.randomUUID().toString().take(10)}"
        val textPrompt = prompt.ifBlank { "请看我刚发给你的画面，简短回答我。" }
        sendJson(
            JSONObject().put("action", "conversation.item.create").put(
                "item", JSONObject()
                    .put("id", itemId)
                    .put("type", "message")
                    .put("role", "user")
                    .put("content", JSONArray()
                        .put(JSONObject().put("type", "input_text").put("text", textPrompt))
                        .put(JSONObject().put("type", "input_image").put("image_url", dataUrl))
                    )
            ),
            logSummary = "snapshot image + prompt"
        )
        listener.onTranscript("user", "[画面] $textPrompt", "replace", true, "u:$itemId")
        sendJson(
            JSONObject().put("action", "response.create")
                .put("response", JSONObject()
                    .put("instructions", "请结合用户刚发送的画面回答：$textPrompt")
                    .put("interrupt", true)
                )
        )
    }

    override fun reportPlaybackChunkCompleted(runId: String, turnId: String, chunkId: String) {
        if (!socketReadyForMedia) return
        val j = JSONObject().put("action", "playback.chunk.completed")
            .put("run_id", runId)
            .put("chunk_id", chunkId)
        if (!isInterpret) j.put("turn_id", turnId)
        sendJson(j)
    }

    override fun reportPlaybackCompleted(runId: String, turnId: String) {
        val j = JSONObject().put("action", "playback.completed").put("run_id", runId)
        if (!isInterpret) j.put("turn_id", turnId)
        sendJson(j)
    }

    override fun reportPlaybackStopped(runId: String, turnId: String, playedAudioMs: Int, reason: String) {
        val j = JSONObject().put("action", "playback.stopped")
            .put("run_id", runId)
            .put("played_audio_ms", playedAudioMs.coerceAtLeast(0))
            .put("reason", reason)
        if (!isInterpret) j.put("turn_id", turnId)
        sendJson(j)
    }

    override fun cancelResponse() {
        if (!isInterpret) sendJson(JSONObject().put("action", "response.cancel"))
    }

    override fun close() {
        if (closed.getAndSet(true)) return
        val sock = ws
        if (sock != null) {
            val waiter = CompletableDeferred<Boolean>()
            closeWaiter = waiter
            runCatching { sock.send(JSONObject().put("action", "session.close").toString()) }
            scope.launch {
                withTimeoutOrNull(4500L) { waiter.await() }
                runCatching { sock.close(1000, "client hangup") }
                ws = null
                scope.cancel()
            }
        } else {
            scope.cancel()
        }
    }

    companion object {
        fun backoffDelayMs(attempt: Int): Long = when (attempt) {
            1 -> 1000L
            2 -> 2500L
            else -> 5000L
        }

        fun fetchVoices(apiBaseUrl: String, apiKey: String): List<VoiceItem> {
            val defaults = mutableListOf(
                VoiceItem("6c3152b1-1d4f-4e49-ade3-09f447712fec", "暖暖（官方女声）"),
                VoiceItem("6cc93520-3207-4f7a-bca9-2d560b9c306b", "沐沐（官方男声）")
            )
            if (apiKey.isBlank()) return defaults
            val client = OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS).readTimeout(10, TimeUnit.SECONDS).build()
            val req = Request.Builder()
                .url("${apiBaseUrl.trimEnd('/')}/v1/audio/voices?limit=25")
                .header("Authorization", "Bearer ${apiKey.trim()}")
                .build()
            runCatching {
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return defaults
                    val json = JSONObject(resp.body?.string().orEmpty())
                    val arr = json.optJSONArray("data") ?: return defaults
                    val seen = defaults.map { it.id }.toMutableSet()
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val id = o.optString("id")
                        val name = o.optString("name", id)
                        if (id.isNotBlank() && seen.add(id)) {
                            defaults.add(VoiceItem(id, name))
                        }
                    }
                }
            }
            return defaults
        }
    }
}
