package com.omnilive.app.providers

import com.omnilive.app.model.ProviderCatalog
import com.omnilive.app.model.ProviderSettings
import com.omnilive.app.model.VoiceItem
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.TimeUnit

data class ConnectionTestResult(
    val ok: Boolean,
    val latencyMs: Long,
    val summary: String,
    val voices: List<VoiceItem>? = null
)

/**
 * One-tap pre-flight connectivity and API key verifier across all 6 live providers.
 */
object ConnectionTester {

    suspend fun test(settings: ProviderSettings, client: OkHttpClient? = null): ConnectionTestResult {
        if (!settings.isConfigured()) {
            return ConnectionTestResult(false, 0L, "尚未填写 API Key 或服务地址")
        }
        val http = client ?: OkHttpClient.Builder()
            .connectTimeout(7, TimeUnit.SECONDS)
            .readTimeout(7, TimeUnit.SECONDS)
            .build()

        return when (settings.providerId) {
            "moss_live" -> testMoss(settings, http)
            else -> testWebSocketHandshake(settings, http)
        }
    }

    private fun testMoss(settings: ProviderSettings, http: OkHttpClient): ConnectionTestResult {
        val (_, apiBase, _) = ProviderCatalog.resolveMossEndpoints(settings.platformUrl.ifBlank { settings.apiBaseUrl })
        val t0 = System.currentTimeMillis()
        val req = Request.Builder()
            .url("${apiBase.trimEnd('/')}/v1/audio/voices?limit=25")
            .header("Authorization", "Bearer ${settings.apiKey.trim()}")
            .build()
        return runCatching {
            http.newCall(req).execute().use { resp ->
                val ms = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val upstream = runCatching {
                        JSONObject(body).optJSONObject("error")?.optString("message").orEmpty()
                    }.getOrDefault("").ifBlank { "HTTP ${resp.code}" }
                    val friendly = when (resp.code) {
                        401, 403 -> "鉴权失败 (HTTP ${resp.code})：请检查 API Key 是否有效"
                        402 -> "账号额度不足 (HTTP 402)：$upstream"
                        429 -> "请求限流 (HTTP 429)：请稍后再试"
                        else -> "服务异常 (HTTP ${resp.code})：$upstream"
                    }
                    return@use ConnectionTestResult(false, ms, friendly)
                }
                val defaults = ProviderCatalog.byId("moss_live").defaultVoices.toMutableList()
                val seen = defaults.map { it.id }.toMutableSet()
                val arr = runCatching { JSONObject(body).optJSONArray("data") }.getOrNull()
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val id = o.optString("id")
                        val name = o.optString("name", id)
                        if (id.isNotBlank() && seen.add(id)) {
                            defaults.add(VoiceItem(id, name))
                        }
                    }
                }
                ConnectionTestResult(
                    ok = true,
                    latencyMs = ms,
                    summary = "连通正常 (${ms}ms · 已同步 ${defaults.size} 个可用音色)",
                    voices = defaults
                )
            }
        }.getOrElse { e ->
            val ms = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
            ConnectionTestResult(false, ms, "网络不可达：${e.message ?: "连接超时"}")
        }
    }

    private suspend fun testWebSocketHandshake(settings: ProviderSettings, http: OkHttpClient): ConnectionTestResult {
        val t0 = System.currentTimeMillis()
        val req = buildProbeRequest(settings)
            ?: return ConnectionTestResult(false, 0L, "WebSocket 地址格式无效")

        val done = CompletableDeferred<ConnectionTestResult>()
        val ws = http.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val ms = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                webSocket.close(1000, "probe ok")
                done.complete(ConnectionTestResult(true, ms, "WebSocket 握手成功 (${ms}ms)"))
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val ms = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                val code = response?.code
                val msg = when (code) {
                    401, 403 -> "鉴权失败 (HTTP $code)：请检查 API Key / AppID"
                    404 -> "接口路径无效 (HTTP 404)：请检查模型 ID 或 URL"
                    null -> "连接失败：${t.message ?: "无法到达服务器"}"
                    else -> "握手失败 (HTTP $code)：${t.message ?: ""}"
                }
                done.complete(ConnectionTestResult(false, ms, msg))
            }
        })

        val res = withTimeoutOrNull(7_000L) { done.await() }
        if (res == null) {
            runCatching { ws.cancel() }
            return ConnectionTestResult(false, 7000L, "连接超时 (7s)：请检查网络或代理设置")
        }
        return res
    }

    private fun buildProbeRequest(s: ProviderSettings): Request? {
        val enc = { v: String -> URLEncoder.encode(v, "UTF-8") }
        val key = s.apiKey.trim()
        return runCatching {
            when (s.providerId) {
                "gemini_live" -> {
                    val base = s.wsUrl.ifBlank {
                        "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
                    }
                    val sep = if ('?' in base) "&" else "?"
                    Request.Builder().url("$base${sep}key=${enc(key)}").build()
                }
                "openai_realtime", "custom_realtime" -> {
                    val base = s.wsUrl.ifBlank { "wss://api.openai.com/v1/realtime" }
                    val sep = if ('?' in base) "&" else "?"
                    val withModel = if (s.model.isNotBlank() && "model=" !in base) "$base${sep}model=${enc(s.model)}" else base
                    val finalUrl = if (s.authMode == "query") {
                        val s2 = if ('?' in withModel) "&" else "?"
                        "$withModel${s2}api_key=${enc(key)}"
                    } else withModel
                    val b = Request.Builder().url(finalUrl)
                    if (s.authMode != "query") b.header("Authorization", "Bearer $key")
                    if (s.apiMode == "beta") b.header("OpenAI-Beta", "realtime=v1")
                    b.build()
                }
                "qwen_omni" -> {
                    val base = s.wsUrl.ifBlank { "wss://dashscope.aliyuncs.com/api-ws/v1/realtime" }
                    val sep = if ('?' in base) "&" else "?"
                    val model = s.model.ifBlank { "qwen-omni-turbo-realtime" }
                    Request.Builder()
                        .url("$base${sep}model=${enc(model)}")
                        .header("Authorization", "Bearer $key")
                        .build()
                }
                "doubao_realtime" -> {
                    val base = s.wsUrl.ifBlank { "wss://openspeech.bytedance.com/api/v3/realtime/dialogue" }
                    Request.Builder()
                        .url(base)
                        .header("X-Api-App-ID", s.appId.trim())
                        .header("X-Api-Access-Key", key)
                        .header("X-Api-Resource-Id", s.resourceId.ifBlank { "volc.speech.dialog" })
                        .header("X-Api-App-Key", s.appKey.ifBlank { "PlgvMymc7f3tQnJ6" })
                        .header("X-Api-Connect-Id", UUID.randomUUID().toString())
                        .build()
                }
                else -> null
            }
        }.getOrNull()
    }
}
