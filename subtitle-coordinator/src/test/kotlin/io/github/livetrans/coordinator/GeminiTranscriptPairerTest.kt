package io.github.livetrans.coordinator

import io.github.livetrans.domain.MediaKey
import io.github.livetrans.domain.SegmentId
import io.github.livetrans.domain.SegmentStatus
import io.github.livetrans.domain.SessionId
import io.github.livetrans.domain.SessionToken
import io.github.livetrans.engine.gemini.GeminiLiveEvent
import org.junit.Assert.*
import org.junit.Test

class GeminiTranscriptPairerTest {
    private fun token(epoch: Long = 1) =
        SessionToken(SessionId("session-$epoch"), epoch, MediaKey("media-$epoch"))

    @Test fun waitsForBothTranscriptChannelsBeforePublishingDraft() {
        val coordinator = SubtitleCoordinator()
        var clock = 100L
        val pairer = GeminiTranscriptPairer(coordinator) { clock++ }
        val active = token()
        pairer.activate(active)

        assertTrue(pairer.accept(GeminiLiveEvent.InputTranscript("Hello", active)).isEmpty())
        assertEquals(1, pairer.accept(GeminiLiveEvent.OutputTranscript("你好", active)).size)
        val draft = coordinator.snapshot().liveSegments.single()
        assertEquals("Hello", draft.sourceText)
        assertEquals("你好", draft.translatedText)
        assertEquals(SegmentStatus.DRAFT, draft.status)
    }

    @Test fun cumulativeRevisionsUpdateTheSamePairedSegment() {
        val coordinator = SubtitleCoordinator()
        val pairer = GeminiTranscriptPairer(coordinator) { 500L }
        val active = token()
        pairer.activate(active)
        pairer.accept(GeminiLiveEvent.InputTranscript("Hello", active))
        pairer.accept(GeminiLiveEvent.OutputTranscript("你好", active))
        pairer.accept(GeminiLiveEvent.InputTranscript("Hello everyone", active))
        pairer.accept(GeminiLiveEvent.OutputTranscript("你好，大家好", active))

        val state = coordinator.snapshot()
        assertEquals(1, state.liveSegments.size)
        assertEquals("Hello everyone", state.liveSegments.single().sourceText)
        assertEquals("你好，大家好", state.liveSegments.single().translatedText)
        assertEquals(3L, state.liveSegments.single().revision)
    }

    @Test fun turnCompleteCommitsThePairedTranscriptExactlyOnce() {
        val coordinator = SubtitleCoordinator()
        val pairer = GeminiTranscriptPairer(coordinator) { 700L }
        val active = token()
        pairer.activate(active)
        pairer.accept(GeminiLiveEvent.InputTranscript("Good morning", active))
        pairer.accept(GeminiLiveEvent.OutputTranscript("早上好", active))
        pairer.accept(GeminiLiveEvent.TurnCompleted(active))

        assertTrue(coordinator.snapshot().liveSegments.isEmpty())
        assertEquals(1, coordinator.snapshot().committedSegments.size)
        assertEquals("早上好", coordinator.snapshot().committedSegments.single().translatedText)
        pairer.accept(GeminiLiveEvent.TurnCompleted(active))
        assertEquals(1, coordinator.snapshot().committedSegments.size)
    }

    @Test fun transportLossPreservesTheUncommittedDraftForReconnect() {
        val coordinator = SubtitleCoordinator()
        val pairer = GeminiTranscriptPairer(coordinator) { 900L }
        val active = token()
        pairer.activate(active)
        pairer.accept(GeminiLiveEvent.InputTranscript("draft", active))
        pairer.accept(GeminiLiveEvent.OutputTranscript("草稿", active))
        pairer.accept(GeminiLiveEvent.GoAway("1s", active))
        pairer.accept(GeminiLiveEvent.Closed(1006, "network lost", active))

        val state = coordinator.snapshot()
        assertEquals(1, state.liveSegments.size)
        assertEquals("draft", state.liveSegments.single().sourceText)
        assertEquals("草稿", state.liveSegments.single().translatedText)
        assertTrue(state.committedSegments.isEmpty())
    }

    @Test fun staleSessionTranscriptIsRejected() {
        val coordinator = SubtitleCoordinator()
        val pairer = GeminiTranscriptPairer(coordinator) { 1000L }
        val active = token(2)
        pairer.activate(active)
        val effects = pairer.accept(GeminiLiveEvent.InputTranscript("old", token(1)))
        assertTrue(effects.single() is io.github.livetrans.domain.CoordinatorEffect.Rejected)
    }

    @Test fun stableSentencePairIsCommittedBeforeModelTurnCompletes() {
        val coordinator = SubtitleCoordinator()
        val pairer = GeminiTranscriptPairer(coordinator) { 1200L }
        val active = token()
        pairer.activate(active)
        pairer.accept(GeminiLiveEvent.InputTranscript("Hello. Next sentence", active))
        pairer.accept(GeminiLiveEvent.OutputTranscript("你好。下一句", active))

        val state = coordinator.snapshot()
        assertEquals(1, state.committedSegments.size)
        assertEquals("Hello.", state.committedSegments.single().sourceText)
        assertEquals("你好。", state.committedSegments.single().translatedText)
        assertEquals(1, state.liveSegments.size)
        assertEquals("Next sentence", state.liveSegments.single().sourceText)
        assertEquals("下一句", state.liveSegments.single().translatedText)
    }

    @Test fun emitsDetailedTraceForCandidateAndCommittedPair() {
        val coordinator = SubtitleCoordinator()
        val trace = mutableListOf<String>()
        val pairer = GeminiTranscriptPairer(coordinator, onDiagnostic = trace::add) { 1300L }
        val active = token()
        pairer.activate(active)

        pairer.accept(GeminiLiveEvent.InputTranscript("Hello. Next sentence", active))
        pairer.accept(GeminiLiveEvent.OutputTranscript("你好。下一句", active))

        assertTrue(trace.any { it.contains("pair=candidate") && it.contains("source=\\"Hello.\\"") && it.contains("translation=\\"你好。\\"") })
        assertTrue(trace.any { it.contains("commit segmentId=segment-0") && it.contains("seq=0") })
    }

    @Test fun translationCanContinueUpdatingWhileSourceTranscriptIsStable() {
        val coordinator = SubtitleCoordinator()
        val pairer = GeminiTranscriptPairer(coordinator) { 650L }
        val active = token()
        pairer.activate(active)
        pairer.accept(GeminiLiveEvent.InputTranscript("Hello everyone", active))
        pairer.accept(GeminiLiveEvent.OutputTranscript("大家好", active))
        pairer.accept(GeminiLiveEvent.OutputTranscript("大家好，欢迎来到直播间", active))

        val draft = coordinator.snapshot().liveSegments.single()
        assertEquals("Hello everyone", draft.sourceText)
        assertEquals("大家好，欢迎来到直播间", draft.translatedText)
        assertEquals(2L, draft.revision)
    }


    @Test fun longClauseCommasDoNotTriggerPrematureCrossChannelCommit() {
        val coordinator = SubtitleCoordinator()
        val pairer = GeminiTranscriptPairer(coordinator) { 2400L }
        val active = token()
        pairer.activate(active)

        val longSource = "Primero, seguimos hablando, después explicamos el producto, mostramos los detalles, " +
            "comparamos los tamaños, respondemos preguntas, y continuamos con la demostración sin terminar"
        val firstTranslation = "这是一整句完整的中文翻译。下一句"

        pairer.accept(GeminiLiveEvent.InputTranscript(longSource, active))
        pairer.accept(GeminiLiveEvent.OutputTranscript(firstTranslation, active))

        // A comma in a long source buffer must not be paired with the first Chinese full stop.
        assertTrue(coordinator.snapshot().committedSegments.isEmpty())
        assertEquals(1, coordinator.snapshot().liveSegments.size)
        assertEquals(longSource, coordinator.snapshot().liveSegments.single().sourceText)
        assertEquals(firstTranslation, coordinator.snapshot().liveSegments.single().translatedText)

        val completedSourceSentence = "$longSource y finalmente terminamos."
        pairer.accept(GeminiLiveEvent.InputTranscript("$completedSourceSentence Después", active))

        val state = coordinator.snapshot()
        assertEquals(1, state.committedSegments.size)
        assertEquals(completedSourceSentence, state.committedSegments.single().sourceText)
        assertEquals("这是一整句完整的中文翻译。", state.committedSegments.single().translatedText)
        assertEquals(1, state.liveSegments.size)
        assertEquals("Después", state.liveSegments.single().sourceText)
        assertEquals("下一句", state.liveSegments.single().translatedText)
    }

    @Test fun stoppingSessionDiscardsDraftWithoutWritingHistory() {
        val coordinator = SubtitleCoordinator()
        val pairer = GeminiTranscriptPairer(coordinator) { 1400L }
        val active = token()
        pairer.activate(active)
        pairer.accept(GeminiLiveEvent.InputTranscript("unfinished", active))
        pairer.accept(GeminiLiveEvent.OutputTranscript("未完成", active))
        pairer.stopSession(active)

        assertTrue(coordinator.snapshot().liveSegments.isEmpty())
        assertTrue(coordinator.snapshot().committedSegments.isEmpty())
        assertTrue(pairer.accept(GeminiLiveEvent.InputTranscript("late", active)).single()
            is io.github.livetrans.domain.CoordinatorEffect.Rejected)
    }



    @Test fun stoppingAfterCommittedSpeechPublishesAnEmptyOverlaySnapshot() {
        val coordinator = SubtitleCoordinator()
        val pairer = GeminiTranscriptPairer(coordinator) { 2100L }
        val active = token()
        pairer.activate(active)
        pairer.accept(GeminiLiveEvent.InputTranscript("Finished sentence.", active))
        pairer.accept(GeminiLiveEvent.OutputTranscript("已完成的句子。", active))
        pairer.accept(GeminiLiveEvent.TurnCompleted(active))

        assertEquals(1, coordinator.snapshot().committedSegments.size)
        val stopEffects = pairer.stopSession(active)

        assertTrue(stopEffects.single() is io.github.livetrans.domain.CoordinatorEffect.Render)
        assertNull(coordinator.snapshot().activeToken)
        assertTrue(coordinator.snapshot().liveSegments.isEmpty())
        assertTrue(coordinator.snapshot().committedSegments.isEmpty())
        assertTrue(pairer.accept(GeminiLiveEvent.InputTranscript("late old text", active)).single()
            is io.github.livetrans.domain.CoordinatorEffect.Rejected)
    }

}
