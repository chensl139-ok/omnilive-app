package com.omnilive.app.providers

import com.omnilive.app.model.ProviderSettings
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * ByteDance Volcengine Doubao End-to-End Realtime Dialogue (v3 custom binary framing) adapter.
 */
class DoubaoRealtimeAdapter(
    private val settings: ProviderSettings,
    private val listener: LiveAdapterListener
) : LiveProviderAdapter {

    override val providerId: String = "doubao_realtime"
    private val client = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(0, TimeUnit.MILLISECONDS).build()
    @Volatile private var ws: WebSocket? = null
    @Volatile private var socketReadyForMedia = false
    private val closed = AtomicBoolean(false)
    private val sessionId = UUID.randomUUID().toString()
    private var turnSeq = 0
    @Volatile private var currentRunId = "doubao-1"

    override fun connect() {
        if (settings.apiKey.isBlank()) {
            listener.onError("missing_key", "豆包 Realtime API Key 未配置，请在设置中填写。")
            return
        }
        val url = settings.wsUrl.ifBlank { "wss://openspeech.bytedance.com/api/v3/realtime/dialogue" }
        val reqBuilder = Request.Builder()
            .url(url)
            .header("X-Api-Resource-Id", settings.resourceId.ifBlank { "volc.speech.dialog" })
            .header("X-Api-App-Key", settings.appKey.ifBlank { "PlgvMymc7f3tQnJ6" })
            .header("X-Api-Connect-Id", UUID.randomUUID().toString())
        if (settings.appId.isNotBlank()) {
            reqBuilder.header("X-Api-App-ID", settings.appId.trim())
            reqBuilder.header("X-Api-Access-Key", settings.apiKey.trim())
        } else {
            reqBuilder.header("X-Api-Key", settings.apiKey.trim())
        }

        listener.onStatusChanged("connecting", "正在连接豆包 Realtime...")
        ws = client.newWebSocket(reqBuilder.build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(encodeFrame(1, 1, "{}".toByteArray(), null, 1, true).toByteString())
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                handleBinary(bytes.toByteArray())
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!closed.get()) {
                    val msg = "豆包连接失败: ${response?.code ?: ""} ${t.message ?: ""}"
                    listener.onError("doubao_error", msg)
                    listener.onStatusChanged("closed", msg)
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!closed.get()) listener.onStatusChanged("closed", "豆包已断开 ($code)")
            }
        })
    }

    private fun handleBinary(data: ByteArray) {
        if (data.size < 4) return
        val headerBytes = (data[0].toInt() and 0x0F) * 4
        val msgType = (data[1].toInt() ushr 4) and 0x0F
        val flags = data[1].toInt() and 0x0F
        val serialization = (data[2].toInt() ushr 4) and 0x0F
        val compression = data[2].toInt() and 0x0F

        val buf = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN)
        buf.position(headerBytes)

        if (msgType == 15) {
            val errCode = if (buf.remaining() >= 4) buf.int else -1
            val len = if (buf.remaining() >= 4) buf.int else 0
            val raw = ByteArray(len.coerceIn(0, buf.remaining())).also { buf.get(it) }
            val body = if (compression == 1 && raw.isNotEmpty()) gunzip(raw) else raw
            listener.onError("doubao_$errCode", String(body))
            return
        }

        var eventId = -1
        if ((flags and 0x04) != 0 && buf.remaining() >= 4) {
            eventId = buf.int
            if (eventId != 50 && eventId != 51 && buf.remaining() >= 4) {
                val sidLen = buf.int.coerceIn(0, buf.remaining())
                buf.position(buf.position() + sidLen)
            }
        }
        val payloadLen = if (buf.remaining() >= 4) buf.int.coerceIn(0, buf.remaining()) else 0
        val raw = ByteArray(payloadLen).also { buf.get(it) }
        val payload = if (compression == 1 && raw.isNotEmpty()) gunzip(raw) else raw

        when {
            eventId == 50 -> { // ConnectionStarted -> send StartSession (100)
                val sysRole = AgentPromptBuilder.buildInstructions(
                    baseInstructions = settings.instructions.ifBlank { "你是自然热情的中文助手。" },
                    phoneControlEnabled = false
                )
                val startJson = JSONObject()
                    .put("asr", JSONObject().put("extra", JSONObject().put("end_smooth_window_ms", 1500)))
                    .put("tts", JSONObject()
                        .put("speaker", settings.voiceId.ifBlank { "zh_female_vv_jupiter_bigtts" })
                        .put("audio_config", JSONObject().put("channel", 1).put("format", "pcm_s16le").put("sample_rate", 24000)))
                    .put("dialog", JSONObject().put("bot_name", "豆包").put("system_role", sysRole))
                ws?.send(encodeFrame(1, 100, startJson.toString().toByteArray(), sessionId, 1, true).toByteString())
            }
            eventId == 150 -> { // SessionStarted
                socketReadyForMedia = true
                listener.onSessionReady(SessionReadyInfo(providerId, sessionId, 24000, null, false))
                listener.onStatusChanged("ready", "豆包 Realtime 已就绪")
            }
            msgType == 11 || eventId == 352 -> {
                if (payload.isNotEmpty()) {
                    listener.onStatusChanged("speaking", "豆包回复中...")
                    listener.onAudioChunk(payload, 24000, currentRunId, currentRunId, UUID.randomUUID().toString().take(8), false)
                }
            }
            eventId == 450 -> {
                listener.onAudioStop(currentRunId, currentRunId, "barge_in", false)
                listener.onStatusChanged("listening", "正在聆听...")
            }
            eventId == 451 && serialization == 1 -> {
                val j = runCatching { JSONObject(String(payload)) }.getOrNull()
                val res = j?.optJSONArray("results")?.optJSONObject(0)
                if (res != null) {
                    listener.onTranscript("user", res.optString("text"), "replace", !res.optBoolean("is_interim", false), "u:$turnSeq")
                }
            }
            eventId == 550 && serialization == 1 -> {
                val content = runCatching { JSONObject(String(payload)).optString("content") }.getOrDefault("")
                if (content.isNotEmpty()) listener.onTranscript("assistant", content, "delta", false, "a:$currentRunId")
            }
            eventId == 359 || eventId == 559 -> {
                listener.onAudioDone(currentRunId, currentRunId, false)
                turnSeq++
                currentRunId = "doubao-$turnSeq"
                listener.onStatusChanged("ready", "对话就绪")
            }
        }
    }

    override fun sendAudioPcm16(pcm16k: ByteArray) {
        if (closed.get() || !socketReadyForMedia || pcm16k.isEmpty()) return
        ws?.send(encodeFrame(2, 200, pcm16k, sessionId, 0, true).toByteString())
    }

    override fun sendText(text: String) {
        val clean = text.trim()
        if (closed.get() || !socketReadyForMedia || clean.isEmpty()) return
        val body = JSONObject().put("content", clean).toString().toByteArray()
        ws?.send(encodeFrame(1, 501, body, sessionId, 1, true).toByteString())
        listener.onTranscript("user", clean, "replace", true, "u:${UUID.randomUUID().toString().take(6)}")
    }

    override fun close() {
        if (closed.getAndSet(true)) return
        socketReadyForMedia = false
        runCatching {
            ws?.send(encodeFrame(1, 102, "{}".toByteArray(), sessionId, 1, true).toByteString())
            ws?.send(encodeFrame(1, 2, "{}".toByteArray(), null, 1, true).toByteString())
            ws?.close(1000, "hangup")
        }
        ws = null
    }

    companion object {
        fun encodeFrame(
            msgType: Int,
            eventId: Int,
            payload: ByteArray,
            sessionId: String?,
            serialization: Int,
            compress: Boolean
        ): ByteArray {
            val body = if (compress) gzip(payload) else payload
            val comp = if (compress) 1 else 0
            val sidBytes = sessionId?.toByteArray(Charsets.UTF_8)
            val total = 4 + 4 + (if (sidBytes != null) 4 + sidBytes.size else 0) + 4 + body.size
            val buf = ByteBuffer.allocate(total).order(ByteOrder.BIG_ENDIAN)
            buf.put(((1 shl 4) or 1).toByte())
            buf.put(((msgType shl 4) or 0x04).toByte())
            buf.put(((serialization shl 4) or comp).toByte())
            buf.put(0.toByte())
            buf.putInt(eventId)
            if (sidBytes != null) {
                buf.putInt(sidBytes.size)
                buf.put(sidBytes)
            }
            buf.putInt(body.size)
            buf.put(body)
            return buf.array()
        }

        private fun gzip(input: ByteArray): ByteArray {
            val baos = ByteArrayOutputStream()
            GZIPOutputStream(baos).use { it.write(input) }
            return baos.toByteArray()
        }

        private fun gunzip(input: ByteArray): ByteArray =
            GZIPInputStream(ByteArrayInputStream(input)).use { it.readBytes() }
    }
}
