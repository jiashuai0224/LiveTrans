package io.github.livetrans.audiocapture

import io.github.livetrans.domain.PcmAudioFrame

/**
 * Best-effort local voice-activity side channel.
 *
 * Implementations must not mutate or delay PCM. Delivery may be conservatively suppressed
 * only when an implementation explicitly opts in through shouldDeliverToTranslation().
 */
interface VoiceActivityObserver : AutoCloseable {
    fun onPcmFrame(frame: PcmAudioFrame)

    /** Return false only while a fresh, high-confidence music decision is active. */
    fun shouldDeliverToTranslation(): Boolean = true

    /** Frame-aware decision hook for correlating gate decisions with captured PCM timestamps. */
    fun shouldDeliverToTranslation(frame: PcmAudioFrame): Boolean = shouldDeliverToTranslation()

    /** Reset recurrent VAD and any media-scoped delivery policy when identity changes. */
    fun onMediaSessionChanged() {}

    override fun close()
}
