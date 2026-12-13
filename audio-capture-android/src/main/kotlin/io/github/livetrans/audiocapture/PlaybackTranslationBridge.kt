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
        // Gemini always receives the original PCM first. Local VAD is an independent,
        // best-effort side channel and must never gate or mutate translation audio.
        sessions.sendAudioFrame(frame)
        runCatching { voiceActivityObserver?.onPcmFrame(frame) }
            .onFailure { runCatching { onCaptureError("Local voice activity observer failed; Gemini audio delivery continues", it) } }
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
