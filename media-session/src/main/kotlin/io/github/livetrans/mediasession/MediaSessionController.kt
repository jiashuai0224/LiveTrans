package io.github.livetrans.mediasession

import io.github.livetrans.domain.MediaKey
import io.github.livetrans.domain.PcmAudioFrame
import io.github.livetrans.domain.SessionId
import io.github.livetrans.domain.SessionToken
import io.github.livetrans.engine.gemini.GeminiLiveConfig
import io.github.livetrans.engine.gemini.GeminiLiveEvent
import io.github.livetrans.engine.gemini.GeminiLiveListener
import io.github.livetrans.engine.gemini.LiveTranslationEngine
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

fun interface LiveTranslationEngineFactory {
    fun create(): LiveTranslationEngine
}

data class AudioQueueDiagnostics(
    val engineReady: Boolean,
    val pendingAudioChunks: Int,
    val pendingAudioBytes: Long,
    val pendingAudioDurationMs: Long,
    val oldestPendingAgeMs: Long,
    val droppedAudioFrames: Long,
    val droppedAudioBytes: Long,
    val peakPendingAudioBytes: Long,
    val reconnectPending: Boolean,
    val reconnectAttempts: Int,
    val latestAudioTimestampMs: Long,
)

private data class PendingAudioChunk(
    val pcm: ByteArray,
    val enqueuedAtNanos: Long,
)

interface MediaSessionListener {
    /** Called after the old token is invalidated and before audio is accepted for the new media. */
    fun onMediaChanged(previous: SessionToken?, current: SessionToken)
    fun onEngineEvent(event: GeminiLiveEvent)
    fun onSessionStopped(previous: SessionToken?)
}

/**
 * Unifies LIVE-room and ordinary-video lifecycle. A transport reconnect retains the logical session token,
 * while media changes increment the epoch immediately so callbacks from the previous media are rejected.
 */
class MediaSessionController(
    private val engineFactory: LiveTranslationEngineFactory,
    private val nanoTime: () -> Long = System::nanoTime,
) : AutoCloseable {
    private val lock = Any()
    private val scheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "livetrans-media-reconnect").apply { isDaemon = true }
    }
    private val pendingAudio = ArrayDeque<PendingAudioChunk>()
    private var pendingAudioBytes = 0L
    private var droppedAudioBytes = 0L
    private var peakPendingAudioBytes = 0L
    private var epoch = 0L
    private var activeToken: SessionToken? = null
    private var activeEngine: LiveTranslationEngine? = null
    private var engineReady = false
    private var terminalFailure = false
    private var activeConfig: GeminiLiveConfig? = null
    private var activeListener: MediaSessionListener? = null
    private var reconnectFuture: ScheduledFuture<*>? = null
    private var reconnectAttempts = 0
    private var droppedAudioFrames = 0L
    private var minimumAudioTimestampMs = Long.MIN_VALUE
    private var latestAudioTimestampMs = 0L

    fun start(
        mediaKey: MediaKey,
        config: GeminiLiveConfig,
        listener: MediaSessionListener,
        audioTimestampAtMediaSwitchMs: Long = Long.MIN_VALUE,
    ): SessionToken {
        val previous: SessionToken?
        val token: SessionToken
        val oldEngine: LiveTranslationEngine?
        val newEngine: LiveTranslationEngine
        synchronized(lock) {
            val current = activeToken
            if (current != null && current.mediaKey == mediaKey) return current
            previous = current
            oldEngine = activeEngine
            reconnectFuture?.cancel(false)
            reconnectFuture = null
            reconnectAttempts = 0
            clearPendingAudioLocked()
            epoch += 1
            token = SessionToken(SessionId(UUID.randomUUID().toString()), epoch, mediaKey)
            newEngine = engineFactory.create()
            activeToken = token
            activeEngine = newEngine
            engineReady = false
            terminalFailure = false
            // A different media identity must never inherit the previous media's Gemini handle.
            activeConfig = config.copy(resumptionHandle = null)
            activeListener = listener
            minimumAudioTimestampMs = audioTimestampAtMediaSwitchMs
        }
        runCatching { oldEngine?.close() }
        synchronized(lock) {
            if (activeToken != token || activeEngine !== newEngine) {
                runCatching { newEngine.close() }
                return token
            }
            runCatching { listener.onMediaChanged(previous, token) }
            connectLocked(token, newEngine, activeConfig ?: config, listener)
        }
        return token
    }

    fun sendAudioFrame(frame: PcmAudioFrame): Boolean = synchronized(lock) {
        if (activeToken == null || !frame.isGeminiReady()) return@synchronized false
        if (frame.captureTimestampMs <= minimumAudioTimestampMs) return@synchronized false
        latestAudioTimestampMs = maxOf(latestAudioTimestampMs, frame.captureTimestampMs)
        sendPcmLocked(frame.pcm16kMono)
    }

    fun sendPcm16kMono(pcm: ByteArray): Boolean = synchronized(lock) {
        if (activeToken == null || pcm.isEmpty()) return@synchronized false
        sendPcmLocked(pcm)
    }

    private fun sendPcmLocked(pcm: ByteArray): Boolean {
        if (terminalFailure) return false
        val engine = activeEngine
        if (engine == null || !engineReady || reconnectFuture != null) return enqueueAudio(pcm)
        val accepted = engine.sendPcm16kMono(pcm)
        return if (!accepted && reconnectFuture != null) enqueueAudio(pcm) else accepted
    }

    fun latestAudioTimestampMs(): Long = synchronized(lock) { latestAudioTimestampMs }

    /** Snapshot of controller-side buffering; contains no audio payload. */
    fun audioDiagnostics(): AudioQueueDiagnostics = synchronized(lock) {
        val now = nanoTime()
        val oldestAge = pendingAudio.firstOrNull()?.let {
            ((now - it.enqueuedAtNanos).coerceAtLeast(0L) / NANOS_PER_MILLI)
        } ?: 0L
        AudioQueueDiagnostics(
            engineReady = engineReady,
            pendingAudioChunks = pendingAudio.size,
            pendingAudioBytes = pendingAudioBytes,
            pendingAudioDurationMs = pendingAudioBytes * 1_000L / PCM_BYTES_PER_SECOND,
            oldestPendingAgeMs = oldestAge,
            droppedAudioFrames = droppedAudioFrames,
            droppedAudioBytes = droppedAudioBytes,
            peakPendingAudioBytes = peakPendingAudioBytes,
            reconnectPending = reconnectFuture != null,
            reconnectAttempts = reconnectAttempts,
            latestAudioTimestampMs = latestAudioTimestampMs,
        )
    }

    private fun connectLocked(
        token: SessionToken,
        engine: LiveTranslationEngine,
        config: GeminiLiveConfig,
        listener: MediaSessionListener,
    ) {
        try {
            engineReady = false
            // Keep controller-owned audio buffered until Ready. Sending during CONNECTING
            // would transfer ownership to the engine's volatile queue; a failed handshake
            // would then discard those frames before the next reconnect can replay them.
            engine.connect(token, config, GeminiLiveListener { event -> handleEngineEvent(engine, token, event) })
        } catch (t: Throwable) {
            safeNotify(listener, GeminiLiveEvent.Failed(
                "CONNECT",
                (t.message ?: "Unable to connect Gemini Live").replace(config.apiKey, "[REDACTED]"),
                token
            ))
            scheduleReconnectLocked(engine, token)
        }
    }

    private fun handleEngineEvent(
        engine: LiveTranslationEngine,
        token: SessionToken,
        event: GeminiLiveEvent,
    ) {
        synchronized(lock) {
            if (activeToken != token || activeEngine !== engine) return
            val listener = activeListener ?: return
            safeNotify(listener, event)
            when (event) {
                is GeminiLiveEvent.Ready -> {
                    engineReady = true
                    reconnectAttempts = 0
                    drainPendingAudioLocked(engine)
                }
                is GeminiLiveEvent.GoAway -> scheduleReconnectLocked(engine, token)
                is GeminiLiveEvent.Closed -> {
                    if (isRetryableClose(event)) scheduleReconnectLocked(engine, token)
                    else {
                        activeEngine = null
                        engineReady = false
                        terminalFailure = true
                        runCatching { engine.close() }
                        pendingAudio.clear()
                    }
                }
                is GeminiLiveEvent.Failed -> {
                    if (isRetryable(event)) scheduleReconnectLocked(engine, token)
                    else {
                        activeEngine = null
                        engineReady = false
                        terminalFailure = true
                        runCatching { engine.close() }
                        pendingAudio.clear()
                    }
                }
                is GeminiLiveEvent.ResumptionHandle -> {
                    // Gemini periodically rotates resumable handles. Keep only the latest valid one.
                    activeConfig = activeConfig?.copy(resumptionHandle = event.handle)
                }
                is GeminiLiveEvent.InputTranscript,
                is GeminiLiveEvent.OutputTranscript,
                is GeminiLiveEvent.TurnCompleted -> Unit
            }
        }
    }

    private fun isRetryable(event: GeminiLiveEvent.Failed): Boolean {
        val code = event.category.removePrefix("HTTP_").toIntOrNull()
        return event.category in setOf("WEBSOCKET", "AUDIO_SEND", "CONNECT") ||
            code == 429 || (code != null && code in 500..599)
    }

    private fun isRetryableClose(event: GeminiLiveEvent.Closed): Boolean =
        event.code in setOf(1001, 1006, 1011, 1012, 1013)

    private fun scheduleReconnectLocked(engine: LiveTranslationEngine, token: SessionToken) {
        if (activeToken != token || activeEngine !== engine || reconnectFuture != null) return
        activeEngine = null
        engineReady = false
        runCatching { engine.close() }
        val delay = (500L shl reconnectAttempts.coerceAtMost(4)).coerceAtMost(8_000L)
        reconnectAttempts += 1
        reconnectFuture = scheduler.schedule({
            synchronized(lock) {
                reconnectFuture = null
                if (activeToken != token) return@synchronized
                val config = activeConfig ?: return@synchronized
                val listener = activeListener ?: return@synchronized
                val replacement = engineFactory.create()
                activeEngine = replacement
                connectLocked(token, replacement, config, listener)
            }
        }, delay, TimeUnit.MILLISECONDS)
    }

    private fun enqueueAudio(pcm: ByteArray): Boolean {
        val now = nanoTime()
        pruneExpiredPendingAudioLocked(now)

        // Keep only the newest tail if one producer frame exceeds the complete queue budget.
        val start = ((pcm.size - MAX_PENDING_AUDIO_BYTES).coerceAtLeast(0) + 1) and -2
        val boundedPcm = if (start > 0) pcm.copyOfRange(start, pcm.size) else pcm.copyOf()
        pendingAudio.addLast(PendingAudioChunk(boundedPcm, now))
        pendingAudioBytes += boundedPcm.size

        while (pendingAudio.size > MAX_PENDING_AUDIO_CHUNKS ||
            pendingAudioBytes > MAX_PENDING_AUDIO_BYTES
        ) {
            dropOldestPendingAudioLocked()
        }
        peakPendingAudioBytes = maxOf(peakPendingAudioBytes, pendingAudioBytes)
        return true
    }

    private fun drainPendingAudioLocked(engine: LiveTranslationEngine) {
        while (pendingAudio.isNotEmpty()) {
            pruneExpiredPendingAudioLocked(nanoTime())
            val next = pendingAudio.firstOrNull() ?: return
            if (!engine.sendPcm16kMono(next.pcm)) return
            pendingAudio.removeFirst()
            pendingAudioBytes -= next.pcm.size
        }
    }

    private fun pruneExpiredPendingAudioLocked(nowNanos: Long) {
        while (pendingAudio.isNotEmpty()) {
            val oldest = pendingAudio.first()
            val ageMs = ((nowNanos - oldest.enqueuedAtNanos).coerceAtLeast(0L) / NANOS_PER_MILLI)
            if (ageMs <= MAX_PENDING_AUDIO_AGE_MS) return
            dropOldestPendingAudioLocked()
        }
    }

    private fun dropOldestPendingAudioLocked() {
        val dropped = pendingAudio.removeFirst()
        pendingAudioBytes -= dropped.pcm.size
        droppedAudioFrames += 1
        droppedAudioBytes += dropped.pcm.size
    }

    private fun clearPendingAudioLocked() {
        pendingAudio.clear()
        pendingAudioBytes = 0L
    }

    private fun safeNotify(listener: MediaSessionListener, event: GeminiLiveEvent) {
        runCatching { listener.onEngineEvent(event) }
    }

    fun stop(listener: MediaSessionListener? = null) {
        val previous: SessionToken?
        val oldEngine: LiveTranslationEngine?
        synchronized(lock) {
            previous = activeToken
            if (previous == null) return
            activeToken = null
            epoch += 1
            reconnectFuture?.cancel(false)
            reconnectFuture = null
            reconnectAttempts = 0
            oldEngine = activeEngine
            activeEngine = null
            engineReady = false
            terminalFailure = false
            activeConfig = null
            activeListener = null
            minimumAudioTimestampMs = Long.MIN_VALUE
            pendingAudio.clear()
        }
        runCatching { oldEngine?.close() }
        listener?.let { runCatching { it.onSessionStopped(previous) } }
    }

    fun activeSession(): SessionToken? = synchronized(lock) { activeToken }

    fun droppedAudioFrameCount(): Long = synchronized(lock) { droppedAudioFrames }

    override fun close() {
        stop()
        scheduler.shutdownNow()
    }

    companion object {
        private const val MAX_PENDING_AUDIO_CHUNKS = 50
        private const val PCM_BYTES_PER_SECOND = 16_000L * 2L
        private const val MAX_PENDING_AUDIO_DURATION_MS = 1_500L
        private const val MAX_PENDING_AUDIO_BYTES =
            (PCM_BYTES_PER_SECOND * MAX_PENDING_AUDIO_DURATION_MS / 1_000L).toInt()
        private const val MAX_PENDING_AUDIO_AGE_MS = 1_500L
        private const val NANOS_PER_MILLI = 1_000_000L
    }
}
