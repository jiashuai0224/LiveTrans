package io.github.livetrans.audiocapture

import android.util.Log
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import io.github.livetrans.domain.MediaKey
import io.github.livetrans.domain.PcmAudioFrame
import io.github.livetrans.domain.SessionToken
import io.github.livetrans.engine.gemini.GeminiLiveConfig
import io.github.livetrans.mediasession.LiveTranslationEngineFactory
import io.github.livetrans.mediasession.MediaSessionController
import io.github.livetrans.mediasession.AudioQueueDiagnostics
import io.github.livetrans.mediasession.MediaSessionListener

/**
 * Shared bridge for Android playback capture and LSPosed-fed audio.
 * The source remains running across media changes; only the logical translation session is replaced.
 */
class PlaybackTranslationBridge(
    private val audioSource: PcmAudioSource,
    engineFactory: LiveTranslationEngineFactory,
    private val onCaptureError: (String, Throwable?) -> Unit,
    private val onDiagnostic: (String) -> Unit = {},
) : PlaybackCaptureListener, AutoCloseable {
    private val sessions = MediaSessionController(engineFactory)
    private val receivedFrames = AtomicLong(0L)
    private val firstFrameLoggedForSession = AtomicBoolean(false)
    private val windowFrames = AtomicLong(0L)
    private val windowBytes = AtomicLong(0L)
    private val windowRejected = AtomicLong(0L)
    private val windowMaxCaptureAgeMs = AtomicLong(0L)
    private val lastWindowReportAtMs = AtomicLong(0L)
    private val lastCaptureTimestampMs = AtomicLong(0L)

    fun startCapture() = audioSource.start(this)

    fun beginMedia(
        mediaKey: MediaKey,
        config: GeminiLiveConfig,
        listener: MediaSessionListener,
    ): SessionToken {
        firstFrameLoggedForSession.set(false)
        val token = sessions.start(
            mediaKey = mediaKey,
            config = config,
            listener = listener,
            audioTimestampAtMediaSwitchMs = audioSource.latestCaptureTimestampMs(),
        )
        audioSource.setAcceptingAudio(true)
        return token
    }

    fun stopMedia(listener: MediaSessionListener? = null) {
        audioSource.setAcceptingAudio(false)
        sessions.stop(listener)
    }

    override fun onFrame(frame: PcmAudioFrame) {
        val count = receivedFrames.incrementAndGet()
        val nowMs = SystemClock.elapsedRealtime()
        val captureAgeMs = nowMs - frame.captureTimestampMs
        lastCaptureTimestampMs.set(frame.captureTimestampMs)
        windowFrames.incrementAndGet()
        windowBytes.addAndGet(frame.pcm16kMono.size.toLong())
        if (captureAgeMs >= 0L) updateMax(windowMaxCaptureAgeMs, captureAgeMs)
        if (firstFrameLoggedForSession.compareAndSet(false, true)) {
            val firstFrameMessage = "First PCM frame reached translation bridge sequence=$count bytes=${frame.pcm16kMono.size} captureAgeMs=$captureAgeMs"
            Log.i(TAG, firstFrameMessage)
            runCatching { onDiagnostic(firstFrameMessage) }
        }
        else if (count % 500L == 0L) Log.d(TAG, "PCM frames delivered to bridge=$count")
        // Forward the original captured PCM directly to Gemini without local audio analysis.
        val accepted = sessions.sendAudioFrame(frame)
        if (!accepted) windowRejected.incrementAndGet()
        reportWindowIfDue(nowMs)
    }

    private fun reportWindowIfDue(nowMs: Long) {
        val previous = lastWindowReportAtMs.get()
        if (previous != 0L && nowMs - previous < DIAGNOSTIC_WINDOW_MS) return
        if (!lastWindowReportAtMs.compareAndSet(previous, nowMs)) return
        val elapsed = if (previous == 0L) DIAGNOSTIC_WINDOW_MS else (nowMs - previous).coerceAtLeast(1L)
        val stats = sessions.audioDiagnostics()
        val message = "AudioBridge windowMs=$elapsed frames=${windowFrames.getAndSet(0L)} bytes=${windowBytes.getAndSet(0L)} " +
            "rejected=${windowRejected.getAndSet(0L)} maxCaptureAgeMs=${windowMaxCaptureAgeMs.getAndSet(0L)} " +
            "lastCaptureTimestampMs=${lastCaptureTimestampMs.get()} queueChunks=${stats.pendingAudioChunks} " +
            "queueBytes=${stats.pendingAudioBytes} droppedFrames=${stats.droppedAudioFrames} " +
            "engineReady=${stats.engineReady} reconnectPending=${stats.reconnectPending} reconnectAttempts=${stats.reconnectAttempts}"
        Log.i(TAG, message)
        runCatching { onDiagnostic(message) }
    }

    private fun updateMax(target: AtomicLong, value: Long) {
        while (true) {
            val current = target.get()
            if (value <= current || target.compareAndSet(current, value)) return
        }
    }

    fun audioDiagnostics(): AudioQueueDiagnostics = sessions.audioDiagnostics()

    override fun onCaptureError(message: String, cause: Throwable?) {
        runCatching { onCaptureError.invoke(message, cause) }
    }

    fun activeSession(): SessionToken? = sessions.activeSession()

    fun latestCaptureTimestampMs(): Long = audioSource.latestCaptureTimestampMs()

    override fun close() {
        audioSource.setAcceptingAudio(false)
        audioSource.close()
        sessions.close()
    }
    companion object {
        private const val TAG = "LiveTransAudioBridge"
        private const val DIAGNOSTIC_WINDOW_MS = 1_000L
    }
}
