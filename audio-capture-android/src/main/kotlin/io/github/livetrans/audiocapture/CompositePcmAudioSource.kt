package io.github.livetrans.audiocapture

import android.util.Log
import io.github.livetrans.domain.PcmAudioFrame

enum class AudioSourceKind { ANDROID_PLAYBACK, LSPOSED_HOOK }

/**
 * Selects one upstream source for the active media identity, preventing duplicate audio when both
 * Android playback capture and a hook-fed stream are available at the same time.
 *
 * Android Playback Capture is the required source. The TikTok Hook source is optional: a socket
 * bind failure must never tear down a successfully started AudioRecord capture.
 */
class CompositePcmAudioSource(
    private val playbackSource: PcmAudioSource,
    private val hookSource: PcmAudioSource,
) : PcmAudioSource, PlaybackCaptureListener {
    @Volatile private var downstream: PlaybackCaptureListener? = null
    @Volatile private var selected = AudioSourceKind.ANDROID_PLAYBACK
    @Volatile private var accepting = false
    @Volatile private var started = false
    @Volatile private var hookAvailable = false

    override fun start(listener: PlaybackCaptureListener) {
        check(!started) { "Composite audio source already started" }
        downstream = listener
        accepting = false

        // Playback capture is the primary, required input. If it cannot start, fail normally.
        Log.i(TAG, "Starting required Android playback capture source")
        try {
            playbackSource.start(this)
        } catch (t: Throwable) {
            downstream = null
            runCatching { playbackSource.close() }.onFailure(t::addSuppressed)
            runCatching { hookSource.close() }.onFailure(t::addSuppressed)
            Log.e(TAG, "Required Android playback capture source failed to start", t)
            throw t
        }

        // Hook PCM is an enhancement/failover path, never a prerequisite for Android capture.
        hookAvailable = try {
            Log.i(TAG, "Android playback capture started; attempting optional TikTok Hook source")
            hookSource.start(this)
            true
        } catch (t: Throwable) {
            Log.w(TAG, "Optional TikTok Hook source unavailable; continuing with Android playback capture", t)
            runCatching { hookSource.close() }.onFailure(t::addSuppressed)
            false
        }

        started = true
        applyGate()
        Log.i(TAG, "Composite audio capture started playbackAvailable=true hookAvailable=$hookAvailable selected=$selected")
    }

    fun selectedSourceKind(): AudioSourceKind = effectiveSelection()

    fun isHookAvailable(): Boolean = hookAvailable

    private fun effectiveSelection(): AudioSourceKind =
        if (selected == AudioSourceKind.LSPOSED_HOOK && hookAvailable) {
            AudioSourceKind.LSPOSED_HOOK
        } else {
            AudioSourceKind.ANDROID_PLAYBACK
        }

    fun selectSource(kind: AudioSourceKind) {
        val previous = effectiveSelection()
        selected = kind
        val effective = effectiveSelection()
        if (kind == AudioSourceKind.LSPOSED_HOOK && !hookAvailable) {
            Log.w(TAG, "LSPOSED_HOOK requested but unavailable; falling back to ANDROID_PLAYBACK")
        }
        Log.i(TAG, "Audio source selected requested=$kind previous=$previous current=$effective accepting=$accepting playbackTimestamp=${playbackSource.latestCaptureTimestampMs()} hookTimestamp=${safeHookTimestamp()}")
        applyGate()
    }

    override fun setAcceptingAudio(active: Boolean) {
        accepting = active
        Log.i(TAG, "Audio source gate accepting=$active selected=${effectiveSelection()} hookAvailable=$hookAvailable playbackTimestamp=${playbackSource.latestCaptureTimestampMs()} hookTimestamp=${safeHookTimestamp()}")
        applyGate()
    }

    private fun safeHookTimestamp(): Long =
        if (hookAvailable) runCatching { hookSource.latestCaptureTimestampMs() }.getOrDefault(0L) else 0L

    private fun applyGate() {
        val effective = effectiveSelection()
        val playbackEnabled = accepting && effective == AudioSourceKind.ANDROID_PLAYBACK
        val hookEnabled = accepting && effective == AudioSourceKind.LSPOSED_HOOK
        Log.d(TAG, "Audio source gate state playbackEnabled=$playbackEnabled hookEnabled=$hookEnabled hookAvailable=$hookAvailable selected=$effective")
        runCatching { playbackSource.setAcceptingAudio(playbackEnabled) }
            .onFailure { Log.e(TAG, "Unable to update Android playback capture gate", it) }
        if (hookAvailable) {
            runCatching { hookSource.setAcceptingAudio(hookEnabled) }
                .onFailure {
                    Log.w(TAG, "Unable to update optional Hook PCM gate; disabling Hook source", it)
                    hookAvailable = false
                    selected = AudioSourceKind.ANDROID_PLAYBACK
                    runCatching { hookSource.close() }
                    runCatching { playbackSource.setAcceptingAudio(accepting) }
                }
        }
    }

    override fun latestCaptureTimestampMs(): Long = when (effectiveSelection()) {
        AudioSourceKind.ANDROID_PLAYBACK -> playbackSource.latestCaptureTimestampMs()
        AudioSourceKind.LSPOSED_HOOK -> safeHookTimestamp()
    }

    override fun onFrame(frame: PcmAudioFrame) {
        downstream?.onFrame(frame)
    }

    override fun onCaptureError(message: String, cause: Throwable?) {
        Log.e(TAG, "Upstream capture error selected=${effectiveSelection()} accepting=$accepting message=$message", cause)
        downstream?.onCaptureError(message, cause)
    }

    companion object {
        private const val TAG = "LiveTransAudioSource"
    }

    override fun close() {
        Log.i(TAG, "Closing composite audio source selected=${effectiveSelection()} started=$started playbackTimestamp=${playbackSource.latestCaptureTimestampMs()} hookTimestamp=${safeHookTimestamp()}")
        accepting = false
        runCatching { playbackSource.setAcceptingAudio(false) }
        if (hookAvailable) runCatching { hookSource.setAcceptingAudio(false) }
        runCatching { playbackSource.close() }
        runCatching { hookSource.close() }
        hookAvailable = false
        started = false
        downstream = null
    }
}
