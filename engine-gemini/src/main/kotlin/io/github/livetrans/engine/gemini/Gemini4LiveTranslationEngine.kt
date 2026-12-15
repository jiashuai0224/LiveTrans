package io.github.livetrans.engine.gemini

import io.github.livetrans.domain.SessionToken
import okhttp3.OkHttpClient
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.util.ArrayDeque
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Raw WebSocket transport for Gemini 4 Live Translate.
 * Reconnect and semantic finalization are intentionally owned by higher layers.
 */
class Gemini4LiveTranslationEngine : LiveTranslationEngine {
    private enum class State { IDLE, CONNECTING, AWAITING_SETUP, READY, CLOSED }

    @Volatile private var state = State.IDLE
    @Volatile private var socket: WebSocket? = null
    @Volatile private var activeToken: SessionToken? = null
    @Volatile private var activeConfig: GeminiLiveConfig? = null
    @Volatile private var eventListener: GeminiLiveListener? = null
    @Volatile private var client: OkHttpClient? = null
    private val audioLock = Any()
    private val pendingAudio = ArrayDeque<ByteArray>()
    private val audioChunksOffered = AtomicLong(0L)
    private val audioChunksSent = AtomicLong(0L)
    private val audioBytesSent = AtomicLong(0L)
    @Volatile private var connectStartedAtMs = 0L
    private val setupWatchdogExecutor = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "gemini-setup-watchdog").apply { isDaemon = true }
    }
    @Volatile private var setupWatchdog: ScheduledFuture<*>? = null

    @Synchronized
    override fun connect(token: SessionToken, config: GeminiLiveConfig, listener: GeminiLiveListener) {
        close()
        activeToken = token
        activeConfig = config
        eventListener = listener
        state = State.CONNECTING
        connectStartedAtMs = System.nanoTime() / 1_000_000L
        audioChunksOffered.set(0L)
        audioChunksSent.set(0L)
        audioBytesSent.set(0L)
        emitDiagnostic("connect_start", "model=${GeminiLiveProtocol.MODEL} endpoint=${GeminiLiveProtocol.ENDPOINT.substringBefore('?')} timeoutMs=${config.connectTimeoutMillis} resumptionHandlePresent=${!config.resumptionHandle.isNullOrBlank()}", token)
        val http = OkHttpClient.Builder()
            .connectTimeout(config.connectTimeoutMillis, TimeUnit.MILLISECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            // Do not send client-initiated WebSocket pings during setup diagnostics.
            // The prior logs showed a Ping timeout before Gemini ever acknowledged Setup.
            .build()
        client = http
        // Gemini Developer API WebSocket authentication uses the API key query
        // parameter. Keep the key out of diagnostics and never log the full URL.
        // OkHttp represents WebSocket requests with an HTTPS URL; newWebSocket()
        // performs the protocol upgrade. Convert only the scheme for URL building.
        val httpEndpoint = GeminiLiveProtocol.ENDPOINT.replaceFirst("wss://", "https://")
        val webSocketUrl = httpEndpoint.toHttpUrl()
            .newBuilder()
            .addQueryParameter("key", config.apiKey)
            .build()
        val request = Request.Builder()
            .url(webSocketUrl)
            .build()
        socket = http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (webSocket !== socket || state == State.CLOSED) {
                    webSocket.cancel()
                    return
                }
                state = State.AWAITING_SETUP
                emitDiagnostic("websocket_open", "httpCode=${response.code} protocol=${response.protocol} message=${response.message} handshakeHeaderNames=${response.headers.names().joinToString(",")} elapsedMs=${elapsedMs()}", token)
                val setupPayload = GeminiLiveProtocol.setup(config)
                val setupJson = org.json.JSONObject(setupPayload).getJSONObject("setup")
                val generationConfig = setupJson.optJSONObject("generationConfig") ?: org.json.JSONObject()
                val translationConfig = generationConfig.optJSONObject("translationConfig") ?: org.json.JSONObject()
                emitDiagnostic(
                    "setup_payload",
                    "model=${setupJson.optString("model")} targetLanguageCode=${translationConfig.optString("targetLanguageCode")} " +
                        "responseModalities=${generationConfig.optJSONArray("responseModalities")?.toString() ?: "none"} " +
                        "echoTargetLanguage=${translationConfig.optBoolean("echoTargetLanguage", false)} " +
                        "inputAudioTranscription=${setupJson.has("inputAudioTranscription")} " +
                        "outputAudioTranscription=${setupJson.has("outputAudioTranscription")} " +
                        "systemInstructionChars=${setupJson.optJSONObject("systemInstruction")?.toString()?.length ?: 0} " +
                        "resumptionHandlePresent=${!config.resumptionHandle.isNullOrBlank()}",
                    token
                )
                val setupSent = webSocket.send(setupPayload)
                emitDiagnostic("setup_send", "accepted=$setupSent payloadChars=${setupPayload.length} state=$state", token)
                if (setupSent) {
                    setupWatchdog?.cancel(false)
                    setupWatchdog = setupWatchdogExecutor.schedule({
                        if (activeToken == token && state == State.AWAITING_SETUP) {
                            emitDiagnostic(
                                "setup_timeout",
                                "timeoutMs=$SETUP_ACK_TIMEOUT_MS state=$state elapsedMs=${elapsedMs()} " +
                                    "pendingAudio=${pendingAudio.size}; no server message received before SetupComplete",
                                token
                            )
                        }
                    }, SETUP_ACK_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                }
                if (!setupSent) {
                    emit(GeminiLiveEvent.Failed("SEND_SETUP", "Unable to send Gemini setup message", token))
                    close()
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (webSocket !== socket || activeToken != token) return
                emitDiagnostic("websocket_message", "transport=text chars=${text.length} state=$state", token)
                handleMessage(text, token)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (webSocket !== socket || activeToken != token) return
                emitDiagnostic("websocket_message", "transport=binary bytes=${bytes.size} state=$state", token)
                handleMessage(bytes.utf8(), token)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (webSocket !== socket || activeToken != token) return
                setupWatchdog?.cancel(false)
                setupWatchdog = null
                val previousState = state
                state = State.CLOSED
                val safeMessage = (t.message ?: "Gemini WebSocket failed").replace(config.apiKey, "[REDACTED]")
                val responseBody = runCatching { response?.body?.string()?.take(1000) }.getOrNull()
                    ?.replace(config.apiKey, "[REDACTED]")?.replace(Regex("[\\r\\n]+"), " ")
                emitDiagnostic("websocket_failure", "exception=${t.javaClass.name} message=$safeMessage responseCode=${response?.code} responseMessage=${response?.message} protocol=${response?.protocol} responseHeaderNames=${response?.headers?.names()?.joinToString(",")} responseBody=${responseBody ?: "none"} previousState=$previousState elapsedMs=${elapsedMs()} pendingAudio=${pendingAudio.size} audioOffered=${audioChunksOffered.get()} audioSent=${audioChunksSent.get()} audioBytesSent=${audioBytesSent.get()}", token)
                emit(GeminiLiveEvent.Failed(
                    response?.code?.let { "HTTP_${it}" } ?: "WEBSOCKET",
                    "${t.javaClass.simpleName}: $safeMessage; responseCode=${response?.code}; previousState=$previousState; elapsedMs=${elapsedMs()}",
                    token
                ))
                releaseTransport()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (webSocket !== socket || activeToken != token) return
                setupWatchdog?.cancel(false)
                setupWatchdog = null
                val previousState = state
                state = State.CLOSED
                val safeReason = reason.replace(config.apiKey, "[REDACTED]")
                emitDiagnostic("websocket_closed", "code=$code reason=$safeReason previousState=$previousState elapsedMs=${elapsedMs()} pendingAudio=${pendingAudio.size} audioOffered=${audioChunksOffered.get()} audioSent=${audioChunksSent.get()} audioBytesSent=${audioBytesSent.get()}", token)
                emit(GeminiLiveEvent.Closed(code, safeReason, token))
                releaseTransport()
            }
        })
    }

    override fun sendPcm16kMono(pcm: ByteArray): Boolean {
        if (pcm.isEmpty()) return false
        val offered = audioChunksOffered.incrementAndGet()
        synchronized(audioLock) {
            val accepted = when (state) {
                State.READY -> sendNow(socket, pcm)
                State.CONNECTING, State.AWAITING_SETUP -> {
                    if (pendingAudio.size >= MAX_PENDING_AUDIO_CHUNKS) false
                    else {
                        pendingAudio.addLast(pcm.copyOf())
                        true
                    }
                }
                State.IDLE, State.CLOSED -> false
            }
            if (offered == 1L || offered % 100L == 0L || !accepted) {
                emitDiagnostic("audio_chunk", "offered=$offered accepted=$accepted bytes=${pcm.size} state=$state pendingAudio=${pendingAudio.size} sent=${audioChunksSent.get()} sentBytes=${audioBytesSent.get()}", activeToken ?: return accepted)
            }
            return accepted
        }
    }

    private fun sendNow(ws: WebSocket?, pcm: ByteArray): Boolean {
        if (ws == null) return false
        return try {
            val accepted = ws.send(GeminiLiveProtocol.audio(pcm))
            if (accepted) {
                audioChunksSent.incrementAndGet()
                audioBytesSent.addAndGet(pcm.size.toLong())
            } else {
                activeToken?.let { emitDiagnostic("audio_send_rejected", "bytes=${pcm.size} state=$state", it) }
            }
            accepted
        } catch (t: Throwable) {
            activeToken?.let { emitDiagnostic("audio_send_exception", "exception=${t.javaClass.name} message=${t.message}", it) }
            false
        }
    }

    private fun flushPendingAudio(ws: WebSocket, token: SessionToken) {
        synchronized(audioLock) {
            val bufferedAtStart = pendingAudio.size
            emitDiagnostic("audio_flush_start", "bufferedChunks=$bufferedAtStart state=$state", token)
            while (pendingAudio.isNotEmpty()) {
                if (!sendNow(ws, pendingAudio.first())) {
                    pendingAudio.clear()
                    state = State.CLOSED
                    emit(GeminiLiveEvent.Failed("AUDIO_SEND", "Unable to flush buffered PCM audio", token))
                    ws.close(1011, "audio buffer flush failed")
                    return
                }
                pendingAudio.removeFirst()
            }
            emitDiagnostic("audio_flush_complete", "flushedChunks=$bufferedAtStart sent=${audioChunksSent.get()} sentBytes=${audioBytesSent.get()} state=$state", token)
        }
    }

    private fun handleMessage(text: String, token: SessionToken) {
        val parsed = try {
            GeminiLiveProtocol.parse(text)
        } catch (t: Throwable) {
            emitDiagnostic("protocol_parse_failure", "exception=${t.javaClass.name} message=${t.message} messageChars=${text.length} prefix=${text.take(120).replace(Regex("[\\r\\n]+"), " ")}", token)
            emit(GeminiLiveEvent.Failed("PROTOCOL_PARSE", "${t.javaClass.simpleName}: ${t.message ?: "Invalid Gemini message"}", token))
            return
        }
        when (parsed) {
            ParsedMessage.SetupComplete -> {
                setupWatchdog?.cancel(false)
                setupWatchdog = null
                emitDiagnostic("setup_complete", "previousState=$state elapsedMs=${elapsedMs()} pendingAudio=${pendingAudio.size}", token)
                state = State.READY
                flushPendingAudio(socket ?: return, token)
                if (state == State.READY) emit(GeminiLiveEvent.Ready(token))
            }
            is ParsedMessage.Content -> {
                parsed.inputTranscript?.let { emit(GeminiLiveEvent.InputTranscript(it, token)) }
                parsed.outputTranscript?.let { emit(GeminiLiveEvent.OutputTranscript(it, token)) }
                if (parsed.turnComplete) emit(GeminiLiveEvent.TurnCompleted(token))
            }
            is ParsedMessage.GoAway -> emit(GeminiLiveEvent.GoAway(parsed.timeLeft, token))
            is ParsedMessage.Resumption -> emit(GeminiLiveEvent.ResumptionHandle(parsed.handle, token))
            is ParsedMessage.Error -> {
                emitDiagnostic("server_error", "code=${parsed.code} message=${parsed.message} previousState=$state elapsedMs=${elapsedMs()}", token)
                state = State.CLOSED
                emit(GeminiLiveEvent.Failed(parsed.code, parsed.message, token))
                synchronized(audioLock) { pendingAudio.clear() }
            }
            ParsedMessage.Ignored -> emitDiagnostic("unclassified_server_message", "messageChars=${text.length} topLevelKeys=${runCatching { org.json.JSONObject(text).keys().asSequence().toList().joinToString(",") }.getOrDefault("unavailable")}", token)
        }
    }

    private fun elapsedMs(): Long = if (connectStartedAtMs == 0L) -1L else (System.nanoTime() / 1_000_000L) - connectStartedAtMs

    private fun emitDiagnostic(stage: String, details: String, token: SessionToken) {
        emit(GeminiLiveEvent.TransportDiagnostic(stage, details.replace(activeConfig?.apiKey.orEmpty(), "[REDACTED]"), token))
    }

    private fun emit(event: GeminiLiveEvent) {
        try {
            eventListener?.onEvent(event)
        } catch (_: Throwable) {
            // Consumer failures must not escape OkHttp's callback thread.
        }
    }

    @Synchronized
    override fun close() {
        setupWatchdog?.cancel(false)
        setupWatchdog = null
        state = State.CLOSED
        socket?.close(1000, "client close")
        socket = null
        synchronized(audioLock) { pendingAudio.clear() }
        releaseTransport()
        activeToken = null
        activeConfig = null
        eventListener = null
        state = State.IDLE
    }

    private fun releaseTransport() {
        synchronized(audioLock) { pendingAudio.clear() }
        socket = null
        client?.dispatcher?.executorService?.shutdown()
        client?.connectionPool?.evictAll()
        client = null
    }

    companion object {
        private const val MAX_PENDING_AUDIO_CHUNKS = 50
        private const val SETUP_ACK_TIMEOUT_MS = 15_000L
    }
}
