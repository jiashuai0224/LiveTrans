package io.github.livetrans.audiocapture

import io.github.livetrans.domain.PcmAudioFrame
import org.junit.Assert.*
import org.junit.Test

class CompositePcmAudioSourceTest {
    private class FakeSource(
        private val startFailure: Throwable? = null,
    ) : PcmAudioSource {
        var started = false
        var closed = false
        var accepting = false
        override fun start(listener: PlaybackCaptureListener) {
            startFailure?.let { throw it }
            started = true
        }
        override fun setAcceptingAudio(active: Boolean) { accepting = active }
        override fun latestCaptureTimestampMs(): Long = 0L
        override fun close() { closed = true; started = false; accepting = false }
    }

    private class Listener : PlaybackCaptureListener {
        val frames = mutableListOf<PcmAudioFrame>()
        override fun onFrame(frame: PcmAudioFrame) { frames += frame }
        override fun onCaptureError(message: String, cause: Throwable?) = Unit
    }

    @Test fun hookBindFailureDoesNotStopAndroidPlaybackCapture() {
        val playback = FakeSource()
        val hook = FakeSource(IllegalStateException("Address already in use"))
        val composite = CompositePcmAudioSource(playback, hook)

        composite.start(Listener())

        assertTrue(playback.started)
        assertFalse(playback.closed)
        assertTrue(hook.closed)
        assertFalse(composite.isHookAvailable())
        assertEquals(AudioSourceKind.ANDROID_PLAYBACK, composite.selectedSourceKind())

        composite.setAcceptingAudio(true)
        assertTrue(playback.accepting)
        composite.selectSource(AudioSourceKind.LSPOSED_HOOK)
        assertEquals(AudioSourceKind.ANDROID_PLAYBACK, composite.selectedSourceKind())
        assertTrue(playback.accepting)
        assertFalse(hook.accepting)
        composite.close()
    }

    @Test fun requiredPlaybackFailureStillFailsStartup() {
        val playback = FakeSource(IllegalStateException("AudioRecord unavailable"))
        val hook = FakeSource()
        val composite = CompositePcmAudioSource(playback, hook)

        try {
            composite.start(Listener())
            fail("Expected required playback source startup to fail")
        } catch (_: IllegalStateException) {
            // Expected: only the optional Hook source is allowed to fail independently.
        }

        assertTrue(playback.closed)
        assertTrue(hook.closed)
        assertFalse(composite.isHookAvailable())
    }

    @Test fun availableHookCanStillBeSelected() {
        val playback = FakeSource()
        val hook = FakeSource()
        val composite = CompositePcmAudioSource(playback, hook)
        composite.start(Listener())
        composite.setAcceptingAudio(true)
        composite.selectSource(AudioSourceKind.LSPOSED_HOOK)

        assertTrue(composite.isHookAvailable())
        assertEquals(AudioSourceKind.LSPOSED_HOOK, composite.selectedSourceKind())
        assertFalse(playback.accepting)
        assertTrue(hook.accepting)
        composite.close()
    }
}
