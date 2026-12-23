package com.omnilive.app

import com.omnilive.app.model.ProviderSettings
import com.omnilive.app.providers.ConnectionTester
import com.omnilive.app.providers.LiveAdapterListener
import com.omnilive.app.providers.MossLiveAdapter
import com.omnilive.app.providers.SessionReadyInfo
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
 * Zero-external-dependency RFC 6455 Loopback WebSocket & HTTP Mock Server for deterministic
 * end-to-end OkHttp protocol verification (handshake, binary audio, barge-in, tool roundtrip,
 * mid-call auto-reconnect, and ConnectionTester HTTP 200 / 401 checks).
 */
class MossProtocolMockTest {

    private class LocalMockServer(
        private val httpHandler: ((path: String, out: OutputStream) -> Unit)? = null,
        private val wsHandler: ((conn: WsConn, msgText: String) -> Unit)? = null
    ) : AutoCloseable {
        private val server = ServerSocket(0)
        val port: Int get() = server.localPort
        @Volatile private var running = true
        val wsAcceptCount = AtomicInteger(0)
        val binaryBeforeTextCount = AtomicInteger(0)

        init {
            thread(name = "MockServer-$port", isDaemon = true) {
                while (running) {
                    val sock = runCatching { server.accept() }.getOrNull() ?: break
                    thread(isDaemon = true) { handleClient(sock) }
                }
            }
        }

        private fun handleClient(sock: Socket) {
            try {
                sock.soTimeout = 6000
                val inp = BufferedInputStream(sock.getInputStream())
                val out = sock.getOutputStream()
                val headers = readHttpHeaders(inp)
                val firstLine = headers.firstOrNull() ?: return
                val path = firstLine.split(" ").getOrNull(1) ?: "/"
                val wsKey = headers.firstOrNull { it.lowercase().startsWith("sec-websocket-key:") }
                    ?.substringAfter(":")?.trim()

                if (wsKey != null && wsHandler != null) {
                    val accept = Base64.getEncoder().encodeToString(
                        MessageDigest.getInstance("SHA-1")
                            .digest((wsKey + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray(Charsets.US_ASCII))
                    )
                    val upgrade = "HTTP/1.1 101 Switching Protocols\r\n" +
                        "Upgrade: websocket\r\n" +
                        "Connection: Upgrade\r\n" +
                        "Sec-WebSocket-Accept: $accept\r\n\r\n"
                    out.write(upgrade.toByteArray(Charsets.US_ASCII))
                    out.flush()
                    val connIndex = wsAcceptCount.incrementAndGet()
                    val conn = WsConn(sock, out, connIndex)
                    var sawTextOnConn = false
                    while (running && !sock.isClosed) {
                        val frame = readWsFrame(inp) ?: break
                        if (frame.first == 0x8) break // close frame
                        if (frame.first == 0x2 && !sawTextOnConn) {
                            binaryBeforeTextCount.incrementAndGet()
                        }
                        if (frame.first == 0x1) {
                            sawTextOnConn = true
                            wsHandler.invoke(conn, String(frame.second, Charsets.UTF_8))
                        }
                    }
                } else if (httpHandler != null) {
                    httpHandler.invoke(path, out)
                    out.flush()
                }
            } catch (_: Exception) {
            } finally {
                runCatching { sock.close() }
            }
        }

        private fun readHttpHeaders(inp: InputStream): List<String> {
            val lines = mutableListOf<String>()
            val sb = StringBuilder()
            while (true) {
                val b = inp.read()
                if (b < 0) break
                sb.append(b.toChar())
                if (sb.endsWith("\r\n")) {
                    val line = sb.substring(0, sb.length - 2)
                    sb.setLength(0)
                    if (line.isEmpty()) break
                    lines.add(line)
                }
            }
            return lines
        }

        private fun readWsFrame(inp: InputStream): Pair<Int, ByteArray>? {
            val b1 = inp.read()
            if (b1 < 0) return null
            val b2 = inp.read()
            if (b2 < 0) return null
            val opcode = b1 and 0x0F
            val masked = (b2 and 0x80) != 0
            var len = (b2 and 0x7F).toLong()
            if (len == 126L) {
                len = ((inp.read() shl 8) or inp.read()).toLong()
            } else if (len == 127L) {
                len = 0
                repeat(8) { len = (len shl 8) or (inp.read().toLong() and 0xFF) }
            }
            val mask = if (masked) ByteArray(4) { inp.read().toByte() } else null
            val payload = ByteArray(len.toInt())
            var off = 0
            while (off < payload.size) {
                val n = inp.read(payload, off, payload.size - off)
                if (n <= 0) return null
                off += n
            }
            if (mask != null) {
                for (i in payload.indices) payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
            }
            return opcode to payload
        }

        override fun close() {
            running = false
            runCatching { server.close() }
        }
    }

    private class WsConn(private val sock: Socket, private val out: OutputStream, val index: Int) {
        @Synchronized
        fun sendText(text: String) = sendFrame(0x1, text.toByteArray(Charsets.UTF_8))

        @Synchronized
        fun sendBinary(bytes: ByteArray) = sendFrame(0x2, bytes)

        @Synchronized
        fun closeAbnormal(code: Int = 1011) {
            val payload = byteArrayOf(((code shr 8) and 0xFF).toByte(), (code and 0xFF).toByte())
            sendFrame(0x8, payload)
            runCatching { sock.close() }
        }

        private fun sendFrame(opcode: Int, payload: ByteArray) {
            val baos = ByteArrayOutputStream()
            baos.write(0x80 or (opcode and 0x0F))
            when {
                payload.size < 126 -> baos.write(payload.size)
                payload.size < 65536 -> {
                    baos.write(126)
                    baos.write((payload.size shr 8) and 0xFF)
                    baos.write(payload.size and 0xFF)
                }
                else -> {
                    baos.write(127)
                    for (shift in 56 downTo 0 step 8) baos.write(((payload.size.toLong() shr shift) and 0xFF).toInt())
                }
            }
            baos.write(payload)
            out.write(baos.toByteArray())
            out.flush()
        }
    }

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .build()

    @Test
    fun fullMossHandshakeAudioBargeInAndToolCallRoundtrip() {
        val readyLatch = CountDownLatch(1)
        val audioLatch = CountDownLatch(1)
        val stopLatch = CountDownLatch(1)
        val toolOutputLatch = CountDownLatch(1)
        val receivedActions = CopyOnWriteArrayList<String>()

        LocalMockServer(wsHandler = { conn, text ->
            val j = JSONObject(text)
            val action = j.optString("action")
            receivedActions.add(action)
            when (action) {
                "attach_session" -> conn.sendText("""{"action":"session_attached","data":{"session_id":"mock-sid-1"}}""")
                "change_voice" -> conn.sendText("""{"action":"voice_changed","data":{"name":"v-1"}}""")
                "session.update" -> conn.sendText("""{"action":"session.updated","data":{"error":""}}""")
                "media.configure" -> {
                    conn.sendText("""{"action":"media.configured","data":{"error":"","output_audio":{"sample_rate":48000},"video":{"stream":{"codec":"vp8","fps":8,"bitrate_kbps":600,"max_long_side":640}}}}""")
                    conn.sendText("""{"action":"response.audio.context","data":{"run_id":"r1","turn_id":"t1","chunk_id":"c1"}}""")
                    conn.sendBinary(ByteArray(320) { 0x12 })
                    conn.sendText("""{"action":"response.audio.stop","data":{"run_id":"r1","turn_id":"t1","reason":"user_barge_in"}}""")
                    conn.sendText("""{"action":"response.function_call_arguments.done","data":{"call_id":"call-99","name":"phone_scroll_find","arguments":"{\"text\":\"关于手机\"}"}}""")
                }
                "conversation.item.create" -> {
                    val cid = j.optJSONObject("item")?.optString("call_id").orEmpty()
                    if (cid == "call-99") {
                        conn.sendText("""{"action":"conversation.item.created","data":{"item":{"call_id":"call-99"}}}""")
                        toolOutputLatch.countDown()
                    }
                }
            }
        }).use { srv ->
            val settings = ProviderSettings(
                providerId = "moss_live",
                wsUrl = "ws://127.0.0.1:${srv.port}/v1/realtime",
                apiKey = "test-mock-key",
                model = "moss-live-1.1",
                voiceId = "v-1"
            )
            var executedToolName = ""
            val adapter = MossLiveAdapter(settings, phoneControlEnabled = true, listener = object : LiveAdapterListener {
                override fun onSessionReady(info: SessionReadyInfo) {
                    assertEquals("mock-sid-1", info.sessionId)
                    assertEquals(48000, info.outputSampleRate)
                    assertEquals("vp8", info.negotiatedVideo?.codec)
                    readyLatch.countDown()
                }
                override fun onStatusChanged(state: String, detail: String) {}
                override fun onTranscript(role: String, text: String, mode: String, final: Boolean, key: String) {}
                override fun onAudioChunk(pcm: ByteArray, sampleRate: Int, runId: String, turnId: String, chunkId: String, requireAck: Boolean) {
                    assertEquals(320, pcm.size)
                    assertEquals("c1", chunkId)
                    audioLatch.countDown()
                }
                override fun onAudioDone(runId: String, turnId: String, requireAck: Boolean) {}
                override fun onAudioStop(runId: String, turnId: String, reason: String, requireAck: Boolean) {
                    assertEquals("user_barge_in", reason)
                    stopLatch.countDown()
                }
                override fun onUsageReceipt(audioMs: Long, videoMs: Long, searchCount: Int) {}
                override fun onDebugLog(dir: String, event: String, summary: String) {}
                override fun onError(code: String, message: String) {}
                override suspend fun onExecuteTool(toolName: String, args: JSONObject): JSONObject {
                    executedToolName = toolName
                    return JSONObject().put("ok", true).put("found", true).put("matched_text", args.optString("text"))
                }
            }, httpClient = httpClient)

            adapter.connect()
            assertTrue("Session ready timeout", readyLatch.await(5, TimeUnit.SECONDS))
            assertTrue("Audio chunk timeout", audioLatch.await(5, TimeUnit.SECONDS))
            assertTrue("Barge-in stop timeout", stopLatch.await(5, TimeUnit.SECONDS))
            assertTrue("Tool output timeout", toolOutputLatch.await(5, TimeUnit.SECONDS))
            assertEquals("phone_scroll_find", executedToolName)
            assertTrue("attach_session" in receivedActions)
            assertTrue("media.mode" in receivedActions)
            assertTrue("media.configure" in receivedActions)
            adapter.close()
        }
    }

    @Test
    fun midCallAbnormalDropTriggersAutomaticReconnect() {
        val readyCount = AtomicInteger(0)
        val reconnectedLatch = CountDownLatch(1)
        val sawReconnecting = CountDownLatch(1)

        LocalMockServer(wsHandler = { conn, text ->
            when (JSONObject(text).optString("action")) {
                "attach_session" -> conn.sendText("""{"action":"session_attached","data":{"session_id":"sid-rc-${conn.index}"}}""")
                "change_voice" -> conn.sendText("""{"action":"voice_changed","data":{"name":"v-1"}}""")
                "session.update" -> conn.sendText("""{"action":"session.updated","data":{"error":""}}""")
                "media.configure" -> {
                    conn.sendText("""{"action":"media.configured","data":{"error":"","output_audio":{"sample_rate":48000}}}""")
                    if (conn.index == 1) {
                        conn.closeAbnormal(1011)
                    }
                }
            }
        }).use { srv ->
            val settings = ProviderSettings(
                providerId = "moss_live",
                wsUrl = "ws://127.0.0.1:${srv.port}/v1/realtime",
                apiKey = "test-mock-key",
                model = "moss-live-1.1",
                voiceId = "v-1"
            )
            val adapter = MossLiveAdapter(settings, phoneControlEnabled = false, listener = object : LiveAdapterListener {
                override fun onSessionReady(info: SessionReadyInfo) {
                    if (readyCount.incrementAndGet() >= 2) reconnectedLatch.countDown()
                }
                override fun onStatusChanged(state: String, detail: String) {
                    if (state == "reconnecting") sawReconnecting.countDown()
                }
                override fun onTranscript(role: String, text: String, mode: String, final: Boolean, key: String) {}
                override fun onAudioChunk(pcm: ByteArray, sampleRate: Int, runId: String, turnId: String, chunkId: String, requireAck: Boolean) {}
                override fun onAudioDone(runId: String, turnId: String, requireAck: Boolean) {}
                override fun onAudioStop(runId: String, turnId: String, reason: String, requireAck: Boolean) {}
                override fun onUsageReceipt(audioMs: Long, videoMs: Long, searchCount: Int) {}
                override fun onDebugLog(dir: String, event: String, summary: String) {}
                override fun onError(code: String, message: String) {}
                override suspend fun onExecuteTool(toolName: String, args: JSONObject): JSONObject = JSONObject().put("ok", true)
            }, httpClient = httpClient)

            adapter.connect()
            // Hammer audio frames continuously across connect & reconnect to prove binary PCM
            // NEVER races ahead of attach_session (prevents MOSS code=1008 Invalid attach request).
            val audioStop = java.util.concurrent.atomic.AtomicBoolean(false)
            val audioPump = thread(isDaemon = true) {
                val frame = ByteArray(640) { 0x01 }
                while (!audioStop.get()) {
                    adapter.sendAudioPcm16(frame)
                    Thread.sleep(15)
                }
            }
            try {
                assertTrue("Expected reconnecting state", sawReconnecting.await(5, TimeUnit.SECONDS))
                assertTrue("Expected automatic reconnect to succeed", reconnectedLatch.await(6, TimeUnit.SECONDS))
                assertEquals(2, readyCount.get())
                assertEquals("Binary audio must never precede attach_session on reconnect", 0, srv.binaryBeforeTextCount.get())
            } finally {
                audioStop.set(true)
                audioPump.join(500)
                adapter.close()
            }
        }
    }

    @Test
    fun connectionTesterHandlesSuccessAndAuthFailureCleanly() = runBlocking {
        val callNum = AtomicInteger(0)
        LocalMockServer(httpHandler = { _, out ->
            val n = callNum.incrementAndGet()
            val (status, body) = if (n == 1) {
                "200 OK" to """{"data":[{"id":"voice-test-1","name":"测试清甜女声"}]}"""
            } else {
                "401 Unauthorized" to """{"error":{"message":"invalid api key"}}"""
            }
            val bodyBytes = body.toByteArray(Charsets.UTF_8)
            val resp = "HTTP/1.1 $status\r\nContent-Type: application/json\r\nContent-Length: ${bodyBytes.size}\r\nConnection: close\r\n\r\n"
            out.write(resp.toByteArray(Charsets.US_ASCII))
            out.write(bodyBytes)
        }).use { srv ->
            val baseUrl = "http://127.0.0.1:${srv.port}"
            val okRes = ConnectionTester.test(
                ProviderSettings(providerId = "moss_live", platformUrl = baseUrl, apiBaseUrl = baseUrl, apiKey = "mock-valid-key"),
                client = httpClient
            )
            assertTrue("Expected connection test OK, got: ${okRes.summary}", okRes.ok)
            assertTrue(okRes.voices!!.any { it.id == "voice-test-1" })

            val badRes = ConnectionTester.test(
                ProviderSettings(providerId = "moss_live", platformUrl = baseUrl, apiBaseUrl = baseUrl, apiKey = "mock-bad-key"),
                client = httpClient
            )
            assertFalse(badRes.ok)
            assertTrue(badRes.summary.contains("401"))
        }
    }

    @Test
    fun mossStageBoardPromptAndAnnotationToolsRoundtripOverMockWebSocket() {
        val executedTools = java.util.Collections.synchronizedList(mutableListOf<String>())
        val outputsDoneLatch = CountDownLatch(3)

        LocalMockServer(wsHandler = { conn, text ->
            val j = JSONObject(text)
            when (j.optString("action")) {
                "attach_session" -> conn.sendText("""{"action":"session_attached","data":{"session_id":"sid-stage-1"}}""")
                "change_voice" -> conn.sendText("""{"action":"voice_changed","data":{"name":"v-1"}}""")
                "session.update" -> conn.sendText("""{"action":"session.updated","data":{"error":""}}""")
                "media.configure" -> {
                    conn.sendText("""{"action":"media.configured","data":{"error":"","output_audio":{"sample_rate":48000}}}""")
                    conn.sendText("""{"action":"response.function_call_arguments.done","data":{"call_id":"st-1","name":"stage_show_board","arguments":"{\"title\":\"欧拉公式\",\"markdown\":\"Euler: e^(i*pi)+1=0\"}"}}""")
                    conn.sendText("""{"action":"response.function_call_arguments.done","data":{"call_id":"st-2","name":"stage_prompt_user","arguments":"{\"title\":\"下一步\",\"options\":[\"继续推导\",\"画流程图\"]}"}}""")
                    conn.sendText("""{"action":"response.function_call_arguments.done","data":{"call_id":"st-3","name":"screen_annotate","arguments":"{\"annotations\":[{\"kind\":\"box\",\"grid_cell\":\"C4\",\"text\":\"点这里\"}]}"}}""")
                }
                "conversation.item.create" -> {
                    val cid = j.optJSONObject("item")?.optString("call_id").orEmpty()
                    if (cid in setOf("st-1", "st-2", "st-3")) {
                        conn.sendText("""{"action":"conversation.item.created","data":{"item":{"call_id":"$cid"}}}""")
                        outputsDoneLatch.countDown()
                    }
                }
            }
        }).use { srv ->
            val settings = ProviderSettings(
                providerId = "moss_live",
                wsUrl = "ws://127.0.0.1:${srv.port}/v1/realtime",
                apiKey = "test-mock-key",
                model = "moss-live-1.1",
                voiceId = "v-1"
            )
            val adapter = MossLiveAdapter(settings, phoneControlEnabled = true, listener = object : LiveAdapterListener {
                override fun onSessionReady(info: SessionReadyInfo) {}
                override fun onStatusChanged(state: String, detail: String) {}
                override fun onTranscript(role: String, text: String, mode: String, final: Boolean, key: String) {}
                override fun onAudioChunk(pcm: ByteArray, sampleRate: Int, runId: String, turnId: String, chunkId: String, requireAck: Boolean) {}
                override fun onAudioDone(runId: String, turnId: String, requireAck: Boolean) {}
                override fun onAudioStop(runId: String, turnId: String, reason: String, requireAck: Boolean) {}
                override fun onUsageReceipt(audioMs: Long, videoMs: Long, searchCount: Int) {}
                override fun onDebugLog(dir: String, event: String, summary: String) {}
                override fun onError(code: String, message: String) {}
                override suspend fun onExecuteTool(toolName: String, args: JSONObject): JSONObject {
                    executedTools.add(toolName)
                    return when (toolName) {
                        "stage_show_board" -> JSONObject().put("ok", true).put("title", args.optString("title"))
                        "stage_prompt_user" -> JSONObject().put("ok", true).put("selected", "继续推导")
                        "screen_annotate" -> JSONObject().put("ok", true).put("count", args.optJSONArray("annotations")?.length() ?: 0)
                        else -> JSONObject().put("ok", true)
                    }
                }
            }, httpClient = httpClient)

            adapter.connect()
            assertTrue("Expected all 3 Stage tool outputs returned", outputsDoneLatch.await(6, TimeUnit.SECONDS))
            assertTrue("stage_show_board" in executedTools)
            assertTrue("stage_prompt_user" in executedTools)
            assertTrue("screen_annotate" in executedTools)
            adapter.close()
        }
    }
}
