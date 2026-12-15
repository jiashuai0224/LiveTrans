package io.github.livetrans.audiocapture

import android.util.Log
import io.github.livetrans.domain.PcmAudioFrame

enum class AudioSourceKind { ANDROID_PLAYBACK, LSPOSED_HOOK }

/**
 * Selects one upstream source for the active media identity, preventing duplicate audio when both
 * Android playback capture and a hook-fed stream are available at the same time.
 */
class CompositePcmAudioSource(
    private val playbackSource: PcmAudioSource,
    private val hookSource: PcmAudioSource,
) : PcmAudioSource, PlaybackCaptureListener {
    @Volatile private var downstream: PlaybackCaptureListener? = null
    @Volatile private var selected = AudioSourceKind.ANDROID_PLAYBACK
    @Volatile private var accepting = false
    @Volatile private var started = false

    override fun start(listener: PlaybackCaptureListener) {
        check(!started) { "Composite audio source already started" }
        downstream = listener
        try {
            Log.i(TAG, "Starting Android playback capture source")
            playbackSource.start(this)
            Log.i(TAG, "Android playback capture source started; starting TikTok Hook source")
            hookSource.start(this)
            started = true
            applyGate()
            Log.i(TAG, "All composite audio sources started")
        } catch (t: Throwable) {
            accepting = false
            Log.e(TAG, "Composite source startup failed; rolling back all upstream sources", t)
            runCatching { playbackSource.close() }
                .onFailure { t.addSuppressed(it) }
            runCatching { hookSource.close() }
                .onFailure { t.addSuppressed(it) }
            started = false
            downstream = null
            throw t
        }
    }

    fun selectedSourceKind(): AudioSourceKind = selected

    fun selectSource(kind: AudioSourceKind) {
        val previous = selected
        selected = kind
        Log.i(TAG, "Audio source selected previous=$previous current=$kind accepting=$accepting playbackTimestamp=${playbackSource.latestCaptureTimestampMs()} hookTimestamp=${hookSource.latestCaptureTimestampMs()}")
        applyGate()
    }

    override fun setAcceptingAudio(active: Boolean) {
        accepting = active
        Log.i(TAG, "Audio source gate accepting=$active selected=$selected playbackTimestamp=${playbackSource.latestCaptureTimestampMs()} hookTimestamp=${hookSource.latestCaptureTimestampMs()}")
        applyGate()
    }

    private fun applyGate() {
        val playbackEnabled = accepting && selected == AudioSourceKind.ANDROID_PLAYBACK
        val hookEnabled = accepting && selected == AudioSourceKind.LSPOSED_HOOK
        Log.d(TAG, "Audio source gate state playbackEnabled=$playbackEnabled hookEnabled=$hookEnabled selected=$selected")
        playbackSource.setAcceptingAudio(playbackEnabled)
        hookSource.setAcceptingAudio(hookEnabled)
    }

    override fun latestCaptureTimestampMs(): Long = when (selected) {
        AudioSourceKind.ANDROID_PLAYBACK -> playbackSource.latestCaptureTimestampMs()
        AudioSourceKind.LSPOSED_HOOK -> hookSource.latestCaptureTimestampMs()
    }

    override fun onFrame(frame: PcmAudioFrame) {
        downstream?.onFrame(frame)
    }

    override fun onCaptureError(message: String, cause: Throwable?) {
        Log.e(TAG, "Upstream capture error selected=$selected accepting=$accepting message=$message", cause)
        downstream?.onCaptureError(message, cause)
    }

    companion object {
        private const val TAG = "LiveTransAudioSource"
    }

    override fun close() {
        Log.i(TAG, "Closing composite audio source selected=$selected started=$started playbackTimestamp=${playbackSource.latestCaptureTimestampMs()} hookTimestamp=${hookSource.latestCaptureTimestampMs()}")
        accepting = false
        runCatching { playbackSource.setAcceptingAudio(false) }
        runCatching { hookSource.setAcceptingAudio(false) }
        runCatching { playbackSource.close() }
        runCatching { hookSource.close() }
        started = false
        downstream = null
    }
}
