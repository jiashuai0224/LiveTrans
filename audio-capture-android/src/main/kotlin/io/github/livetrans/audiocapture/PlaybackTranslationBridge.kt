package io.github.livetrans.audiocapture

import android.util.Log
import java.util.concurrent.atomic.AtomicLong
import io.github.livetrans.domain.MediaKey
import io.github.livetrans.domain.PcmAudioFrame
import io.github.livetrans.domain.SessionToken
import io.github.livetrans.engine.gemini.GeminiLiveConfig
import io.github.livetrans.mediasession.LiveTranslationEngineFactory
import io.github.livetrans.mediasession.MediaSessionController
import io.github.livetrans.mediasession.MediaSessionListener

/**
 * Shared bridge for Android playback capture and LSPosed-fed audio.
 * The source remains running across media changes; only the logical translation session is replaced.
 */
class PlaybackTranslationBridge(
    private val audioSource: PcmAudioSource,
    engineFactory: LiveTranslationEngineFactory,
    private val onCaptureError: (String, Throwable?) -> Unit,
    private val voiceActivityObserver: VoiceActivityObserver? = null,
) : PlaybackCaptureListener, AutoCloseable {
    private val sessions = MediaSessionController(engineFactory)
    private val receivedFrames = AtomicLong(0L)
    private val suppressedFrames = AtomicLong(0L)
    private val forwardedFrames = AtomicLong(0L)

    fun startCapture() = audioSource.start(this)

    fun beginMedia(
        mediaKey: MediaKey,
        config: GeminiLiveConfig,
        listener: MediaSessionListener,
    ): SessionToken {
        runCatching { voiceActivityObserver?.onMediaSessionChanged() }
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
        runCatching { voiceActivityObserver?.onMediaSessionChanged() }
        sessions.stop(listener)
    }

    override fun onFrame(frame: PcmAudioFrame) {
        val count = receivedFrames.incrementAndGet()
        if (count == 1L) Log.i(TAG, "First PCM frame reached translation bridge")
        else if (count % 500L == 0L) Log.d(TAG, "PCM frames delivered to bridge=$count")
        // Update the asynchronous local observer first, then consult its latest conservative
        // delivery decision. The observer never mutates or delays this frame. Its decision is
        // time-limited and defaults to delivery whenever uncertain or stale.
        runCatching { voiceActivityObserver?.onPcmFrame(frame) }
            .onFailure { runCatching { onCaptureError("Local voice activity observer failed; Gemini audio delivery continues", it) } }
        val shouldDeliver = runCatching {
            voiceActivityObserver?.shouldDeliverToTranslation(frame) ?: true
        }.getOrDefault(true)
        if (shouldDeliver) {
            sessions.sendAudioFrame(frame)
            val forwarded = forwardedFrames.incrementAndGet()
            if (forwarded == 1L || forwarded % 500L == 0L) {
                Log.i(TAG, "GeminiPcmForwarded count=" + forwarded + " captureTimestampMs=" + frame.captureTimestampMs)
            }
        } else {
            val dropped = suppressedFrames.incrementAndGet()
            if (dropped == 1L || dropped % 100L == 0L) {
                Log.i(TAG, "Conservative music gate suppressed PCM frames=" + dropped + " captureTimestampMs=" + frame.captureTimestampMs + " forwardedFrames=" + forwardedFrames.get())
            }
        }
    }

    override fun onCaptureError(message: String, cause: Throwable?) {
        runCatching { onCaptureError.invoke(message, cause) }
    }

    fun activeSession(): SessionToken? = sessions.activeSession()

    fun latestCaptureTimestampMs(): Long = audioSource.latestCaptureTimestampMs()

    override fun close() {
        audioSource.setAcceptingAudio(false)
        audioSource.close()
        runCatching { voiceActivityObserver?.close() }
        sessions.close()
    }
    companion object {
        private const val TAG = "LiveTransAudioBridge"
    }
}
