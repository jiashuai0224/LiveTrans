package io.github.livetrans.mediasession

import io.github.livetrans.domain.MediaKey
import io.github.livetrans.domain.PcmAudioFrame
import io.github.livetrans.domain.SessionToken
import io.github.livetrans.engine.gemini.GeminiLiveConfig
import io.github.livetrans.engine.gemini.GeminiLiveEvent
import io.github.livetrans.engine.gemini.GeminiLiveListener
import io.github.livetrans.engine.gemini.LiveTranslationEngine
import org.junit.Assert.*
import org.junit.Test

class MediaSessionControllerTest {
    private class FakeEngine : LiveTranslationEngine {
        var token: SessionToken? = null
        var config: GeminiLiveConfig? = null
        var listener: GeminiLiveListener? = null
        var closed = false
        val sent = mutableListOf<ByteArray>()
        override fun connect(token: SessionToken, config: GeminiLiveConfig, listener: GeminiLiveListener) {
            this.token = token
            this.config = config
            this.listener = listener
        }
        override fun sendPcm16kMono(pcm: ByteArray): Boolean { if (closed || pcm.isEmpty()) return false; sent += pcm.copyOf(); return true }
        override fun close() { closed = true }
        fun emit(event: GeminiLiveEvent) { listener?.onEvent(event) }
    }

    private class Events : MediaSessionListener {
        val changed = mutableListOf<Pair<SessionToken?, SessionToken>>()
        val received = mutableListOf<GeminiLiveEvent>()
        var stopped: SessionToken? = null
        override fun onMediaChanged(previous: SessionToken?, current: SessionToken) {
            changed += previous to current
        }
        override fun onEngineEvent(event: GeminiLiveEvent) { received += event }
        override fun onSessionStopped(previous: SessionToken?) { stopped = previous }
    }

    @Test fun switchingMediaInvalidatesOldEngineCallbacksImmediately() {
        val engines = mutableListOf<FakeEngine>()
        val controller = MediaSessionController(LiveTranslationEngineFactory {
            FakeEngine().also { engines += it }
        })
        val events = Events()
        val config = GeminiLiveConfig("test-key")
        val first = controller.start(MediaKey("live-room-1"), config, events)
        val firstEngine = engines.single()
        firstEngine.emit(GeminiLiveEvent.Ready(first))
        assertEquals(1, events.received.size)

        val second = controller.start(MediaKey("video-2"), config, events)
        assertTrue(firstEngine.closed)
        assertNotEquals(first.epoch, second.epoch)
        assertEquals(first, events.changed.last().first)
        firstEngine.emit(GeminiLiveEvent.Ready(first))
        assertEquals("old event must be discarded", 1, events.received.size)

        engines.last().emit(GeminiLiveEvent.Ready(second))
        assertEquals(2, events.received.size)
        assertEquals(second, controller.activeSession())
        controller.close()
    }

    @Test fun newMediaNeverInheritsAGeminiResumptionHandle() {
        val engines = mutableListOf<FakeEngine>()
        val controller = MediaSessionController(LiveTranslationEngineFactory {
            FakeEngine().also { engines += it }
        })
        val events = Events()
        val configWithOldHandle = GeminiLiveConfig("test-key", resumptionHandle = "old-media-handle")
        controller.start(MediaKey("new-room"), configWithOldHandle, events)
        assertNull(engines.single().config?.resumptionHandle)
        controller.close()
    }

    @Test fun sameMediaIdentityDoesNotCreateAnotherSession() {
        var created = 0
        val controller = MediaSessionController(LiveTranslationEngineFactory {
            created++
            FakeEngine()
        })
        val events = Events()
        val config = GeminiLiveConfig("test-key")
        val first = controller.start(MediaKey("same-media"), config, events)
        val again = controller.start(MediaKey("same-media"), config, events)
        assertEquals(first, again)
        assertEquals(1, created)
        assertEquals(1, events.changed.size)
        controller.close()
    }

    @Test fun stopInvalidatesTheSessionBeforeClosingEngine() {
        lateinit var engine: FakeEngine
        val controller = MediaSessionController(LiveTranslationEngineFactory {
            FakeEngine().also { engine = it }
        })
        val events = Events()
        val token = controller.start(MediaKey("room"), GeminiLiveConfig("test-key"), events)
        controller.stop(events)
        engine.emit(GeminiLiveEvent.Ready(token))
        assertTrue(engine.closed)
        assertNull(controller.activeSession())
        assertEquals(token, events.stopped)
        assertTrue(events.received.isEmpty())
        controller.close()
    }

    @Test fun transientTransportFailureReconnectsWithoutChangingMediaEpoch() {
        val engines = mutableListOf<FakeEngine>()
        val controller = MediaSessionController(LiveTranslationEngineFactory {
            FakeEngine().also { engines += it }
        })
        val events = Events()
        val token = controller.start(MediaKey("live-room"), GeminiLiveConfig("test-key"), events)
        engines.single().emit(GeminiLiveEvent.Failed("WEBSOCKET", "network lost", token))
        assertTrue(engines.single().closed)
        assertTrue(controller.sendPcm16kMono(byteArrayOf(1, 2, 3)))
        Thread.sleep(800)

        assertEquals(2, engines.size)
        assertEquals(token, engines.last().token)
        assertEquals(token, controller.activeSession())
        assertTrue("buffered audio must wait for Gemini setupComplete", engines.last().sent.isEmpty())
        engines.last().emit(GeminiLiveEvent.Ready(token))
        assertEquals(1, engines.last().sent.size)
        controller.close()
    }

    @Test fun reconnectBufferSurvivesASecondFailureBeforeSetupCompletes() {
        val engines = mutableListOf<FakeEngine>()
        // Keep the logical queue clock deterministic: real scheduler backoff must not
        // accidentally make this test's buffered audio exceed the 1.5s freshness limit.
        var nowNanos = 0L
        val controller = MediaSessionController(
            LiveTranslationEngineFactory { FakeEngine().also { engines += it } },
            nanoTime = { nowNanos },
        )
        val events = Events()
        val token = controller.start(MediaKey("unstable-room"), GeminiLiveConfig("test-key"), events)

        engines.single().emit(GeminiLiveEvent.Failed("WEBSOCKET", "first disconnect", token))
        val buffered = byteArrayOf(7, 8, 9)
        assertTrue(controller.sendPcm16kMono(buffered))
        Thread.sleep(800)

        assertEquals(2, engines.size)
        assertTrue("audio must remain in the controller until setup completes", engines[1].sent.isEmpty())
        engines[1].emit(GeminiLiveEvent.Failed("WEBSOCKET", "setup connection lost", token))
        Thread.sleep(1_200)

        assertEquals(3, engines.size)
        assertTrue("failed reconnect must not consume buffered audio", engines[2].sent.isEmpty())
        engines[2].emit(GeminiLiveEvent.Ready(token))
        assertEquals(1, engines[2].sent.size)
        assertArrayEquals(buffered, engines[2].sent.single())
        controller.close()
    }

    @Test fun reconnectReusesTheLatestGeminiSessionHandle() {
        val engines = mutableListOf<FakeEngine>()
        val controller = MediaSessionController(LiveTranslationEngineFactory {
            FakeEngine().also { engines += it }
        })
        val events = Events()
        val token = controller.start(MediaKey("live-room"), GeminiLiveConfig("test-key"), events)
        engines.single().emit(GeminiLiveEvent.ResumptionHandle("resume-token-1", token))
        engines.single().emit(GeminiLiveEvent.Failed("WEBSOCKET", "network lost", token))
        Thread.sleep(800)

        assertEquals(2, engines.size)
        assertEquals("resume-token-1", engines.last().config?.resumptionHandle)
        assertEquals(token, controller.activeSession())
        controller.close()
    }

    @Test fun invalidConfigurationFailureDoesNotLoopReconnect() {
        val engines = mutableListOf<FakeEngine>()
        val controller = MediaSessionController(LiveTranslationEngineFactory {
            FakeEngine().also { engines += it }
        })
        val events = Events()
        val token = controller.start(MediaKey("video"), GeminiLiveConfig("test-key"), events)
        engines.single().emit(GeminiLiveEvent.Failed("1007", "unsupported setup", token))
        Thread.sleep(700)
        assertEquals(1, engines.size)
        assertTrue(engines.single().closed)
        assertEquals(token, controller.activeSession())
        assertFalse("terminal setup errors must not accumulate unsendable PCM", controller.sendPcm16kMono(byteArrayOf(1, 2)))
        controller.close()
    }


    @Test fun preSwitchAudioFramesAreRejectedByCaptureTimestamp() {
        val engines = mutableListOf<FakeEngine>()
        val controller = MediaSessionController(LiveTranslationEngineFactory {
            FakeEngine().also { engines += it }
        })
        val events = Events()
        controller.start(
            MediaKey("next-room"),
            GeminiLiveConfig("test-key"),
            events,
            audioTimestampAtMediaSwitchMs = 1000L,
        )
        assertFalse(controller.sendAudioFrame(PcmAudioFrame(byteArrayOf(1, 2), 999L)))
        assertTrue(controller.sendAudioFrame(PcmAudioFrame(byteArrayOf(3, 4), 1001L)))
        assertEquals(1001L, controller.latestAudioTimestampMs())
        assertTrue("audio is buffered until Gemini setupComplete", engines.single().sent.isEmpty())
        engines.single().emit(GeminiLiveEvent.Ready(controller.activeSession()!!))
        assertEquals(1, engines.single().sent.size)
        controller.close()
    }

    @Test fun unauthorizedHttpFailureDoesNotReconnect() {
        val engines = mutableListOf<FakeEngine>()
        val controller = MediaSessionController(LiveTranslationEngineFactory {
            FakeEngine().also { engines += it }
        })
        val events = Events()
        val token = controller.start(MediaKey("protected-video"), GeminiLiveConfig("test-key"), events)
        engines.single().emit(GeminiLiveEvent.Failed("HTTP_401", "unauthorized", token))
        Thread.sleep(700)
        assertEquals(1, engines.size)
        assertTrue(engines.single().closed)
        assertFalse("unauthorized sessions must reject further PCM", controller.sendPcm16kMono(byteArrayOf(1, 2)))
        controller.close()
    }


    @Test fun startupQueueIsBoundedByBytesAndKeepsNewestAudio() {
        var nowNanos = 0L
        lateinit var engine: FakeEngine
        val controller = MediaSessionController(
            LiveTranslationEngineFactory { FakeEngine().also { engine = it } },
            nanoTime = { nowNanos },
        )
        val events = Events()
        val token = controller.start(MediaKey("startup-queue"), GeminiLiveConfig("test-key"), events)

        repeat(4) { index ->
            assertTrue(controller.sendPcm16kMono(ByteArray(16_000) { (index + 1).toByte() }))
        }

        val queued = controller.audioQueueDiagnostics()
        assertEquals(3, queued.pendingAudioChunks)
        assertEquals(48_000, queued.pendingAudioBytes)
        assertEquals(1_500L, queued.pendingAudioDurationMs)
        assertEquals(1L, queued.droppedAudioFrames)
        assertEquals(16_000L, queued.droppedAudioBytes)
        assertEquals(48_000, queued.peakPendingAudioBytes)

        engine.emit(GeminiLiveEvent.Ready(token))
        assertEquals(3, engine.sent.size)
        assertEquals(2.toByte(), engine.sent[0][0])
        assertEquals(3.toByte(), engine.sent[1][0])
        assertEquals(4.toByte(), engine.sent[2][0])
        assertEquals(0, controller.audioQueueDiagnostics().pendingAudioBytes)
        controller.close()
    }

    @Test fun startupQueueDropsAudioThatWaitedTooLongForGeminiReady() {
        var nowNanos = 0L
        lateinit var engine: FakeEngine
        val controller = MediaSessionController(
            LiveTranslationEngineFactory { FakeEngine().also { engine = it } },
            nanoTime = { nowNanos },
        )
        val events = Events()
        val token = controller.start(MediaKey("stale-startup-audio"), GeminiLiveConfig("test-key"), events)

        assertTrue(controller.sendPcm16kMono(byteArrayOf(1, 2, 3, 4)))
        nowNanos += 1_501_000_000L
        engine.emit(GeminiLiveEvent.Ready(token))

        assertTrue("expired startup audio must not be replayed", engine.sent.isEmpty())
        val diagnostics = controller.audioQueueDiagnostics()
        assertEquals(0, diagnostics.pendingAudioChunks)
        assertEquals(0, diagnostics.pendingAudioBytes)
        assertEquals(1L, diagnostics.droppedAudioFrames)
        assertEquals(4L, diagnostics.droppedAudioBytes)
        controller.close()
    }


}
