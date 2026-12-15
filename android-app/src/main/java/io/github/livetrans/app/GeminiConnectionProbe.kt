package io.github.livetrans.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import okio.ByteString
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A one-shot Gemini WebSocket probe. It deliberately bypasses the media session,
 * audio capture, foreground service, translation queue and subtitle coordinator.
 */
object GeminiConnectionProbe {
    private const val ENDPOINT =
        "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
    private const val TIMEOUT_SECONDS = 15L

    fun start(context: Context, onUpdate: (String) -> Unit) {
        val apiKey = ApiKeyVault(context).read()
        if (apiKey.isNullOrBlank()) {
            onUpdate("未找到已保存的 Gemini API Key，请先在主界面保存。")
            return
        }

        val main = Handler(Looper.getMainLooper())
        fun report(message: String) {
            main.post { onUpdate(message) }
            DiagnosticLogger.info(context, "GeminiStandaloneProbe", message)
        }

        val client = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build()
        val request = Request.Builder()
            .url(ENDPOINT)
            .header("x-goog-api-key", apiKey)
            .build()
        val finished = AtomicBoolean(false)
        lateinit var socket: WebSocket

        val timeout = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "gemini-standalone-probe-timeout").apply { isDaemon = true }
        }
        val timeoutTask = timeout.schedule({
            if (finished.compareAndSet(false, true)) {
                report("probe_timeout: 已连接但 15 秒内没有收到 Gemini 服务端消息（SetupComplete / error 均未收到）。")
                socket.cancel()
                client.dispatcher.executorService.shutdown()
                timeout.shutdown()
            }
        }, TIMEOUT_SECONDS, TimeUnit.SECONDS)

        socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                report("probe_open: HTTP ${response.code} ${response.message}；开始发送最小 Setup。")
                // Match the production setup payload, except intentionally omit an empty
                // sessionResumption object (PR #23 established that blank handles must be omitted).
                val generationConfig = JSONObject()
                    .put("responseModalities", org.json.JSONArray().put("AUDIO"))
                    .put("translationConfig", JSONObject()
                        .put("targetLanguageCode", "zh-Hans")
                        .put("echoTargetLanguage", false))
                val setup = JSONObject()
                    .put("model", "models/gemini-4-live-translate")
                    .put("generationConfig", generationConfig)
                    .put("inputAudioTranscription", JSONObject())
                    .put("outputAudioTranscription", JSONObject())
                    .put("systemInstruction", JSONObject().put(
                        "parts",
                        org.json.JSONArray().put(JSONObject().put(
                            "text",
                            "Automatically identify the spoken source language and translate spoken dialogue into Simplified Chinese. Preserve names and meaning. Transcribe spoken dialogue only; ignore background music, instrumental audio, singing, and sung lyrics. If speech overlaps music, prioritize the speech. Do not add explanations."
                        ))
                    )
                val payload = JSONObject().put("setup", setup).toString()
                val accepted = webSocket.send(payload)
                report("probe_setup_sent: accepted=$accepted payloadChars=${payload.length}；本测试不发送音频。")
                if (!accepted && finished.compareAndSet(false, true)) {
                    timeoutTask.cancel(false)
                    report("probe_send_failed: OkHttp 未接受 Setup 消息。")
                    webSocket.cancel()
                    client.dispatcher.executorService.shutdown()
                    timeout.shutdown()
                }
            }

            private fun handleServerMessage(text: String) {
                val root = runCatching { JSONObject(text) }.getOrNull()
                val keys = root?.keys()?.asSequence()?.toList()?.joinToString(",") ?: "invalid_json"
                when {
                    root?.has("setupComplete") == true -> {
                        if (finished.compareAndSet(false, true)) {
                            timeoutTask.cancel(false)
                            report("probe_setup_complete: 收到 Gemini SetupComplete。独立 WebSocket 握手与 Setup 均成功。")
                            socket.close(1000, "probe complete")
                            client.dispatcher.executorService.shutdown()
                            timeout.shutdown()
                        }
                    }
                    root?.has("error") == true -> {
                        val error = root.optJSONObject("error") ?: JSONObject()
                        if (finished.compareAndSet(false, true)) {
                            timeoutTask.cancel(false)
                            report("probe_server_error: keys=$keys code=${error.optString("code")} message=${error.optString("message")}")
                            socket.close(1000, "probe server error")
                            client.dispatcher.executorService.shutdown()
                            timeout.shutdown()
                        }
                    }
                    else -> report("probe_server_message: keys=$keys chars=${text.length} prefix=${text.take(240).replace(Regex("[\\r\\n]+"), " ")}")
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) = handleServerMessage(text)
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) = handleServerMessage(bytes.utf8())

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (finished.compareAndSet(false, true)) {
                    timeoutTask.cancel(false)
                    val body = runCatching { response?.body?.string()?.take(500) }.getOrNull()
                        ?.replace(apiKey, "[REDACTED]")?.replace(Regex("[\\r\\n]+"), " ")
                    report("probe_failure: exception=${t.javaClass.simpleName} message=${(t.message ?: "").replace(apiKey, "[REDACTED]")} http=${response?.code} responseBody=${body ?: "none"}")
                    client.dispatcher.executorService.shutdown()
                    timeout.shutdown()
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                report("probe_closing: code=$code reason=${reason.replace(apiKey, "[REDACTED]")}")
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                report("probe_closed: code=$code reason=${reason.replace(apiKey, "[REDACTED]")}")
            }
        })
        report("probe_started: 已启动独立连接；不经过 LiveTrans 音频和字幕链路。")
    }
}
