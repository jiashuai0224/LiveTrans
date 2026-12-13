package io.github.livetrans.audiocapture

import io.github.livetrans.domain.PcmAudioFrame

/**
 * Best-effort local voice-activity side channel.
 *
 * Implementations must not mutate, delay, or gate PCM delivered to Gemini.
 */
interface VoiceActivityObserver : AutoCloseable {
    fun onPcmFrame(frame: PcmAudioFrame)
    /** Reset recurrent VAD state when the active media identity changes. */
    fun onMediaSessionChanged() {}
    override fun close()
}
