package io.github.livetrans.coordinator

import io.github.livetrans.domain.MediaKey
import io.github.livetrans.domain.SegmentStatus
import io.github.livetrans.domain.SessionId
import io.github.livetrans.domain.SessionToken
import io.github.livetrans.engine.gemini.GeminiLiveEvent
import org.junit.Assert.*
import org.junit.Test

class GeminiTranscriptPairerTest {
    private fun token(epoch: Long = 1) =
        SessionToken(SessionId("session-$epoch"), epoch, MediaKey("media-$epoch"))

    @Test fun outputTranscriptPublishesImmediatelyWithoutInputTranscript() {
        val coordinator = SubtitleCoordinator()
        val pairer = GeminiTranscriptPairer(coordinator) { 100L }
        val active = token()
        pairer.activate(active)

        val effects = pairer.accept(GeminiLiveEvent.OutputTranscript("大家好", active))
        assertEquals(1, effects.size)
        val draft = coordinator.snapshot().liveSegments.single()
        assertEquals("", draft.sourceText)
        assertEquals("大家好", draft.translatedText)
        assertEquals(SegmentStatus.DRAFT, draft.status)
    }

    @Test fun outputChunkDiagnosticReceivesRawChunkAndMergeValues() {
        val coordinator = SubtitleCoordinator()
        val chunks = mutableListOf<Triple<String, String, String>>()
        val pairer = GeminiTranscriptPairer(
            coordinator = coordinator,
            onOutputChunkMerged = { raw, before, after ->
                chunks += Triple(raw, before, after)
            },
        ) { 125L }
        val active = token()
        pairer.activate(active)

        pairer.accept(GeminiLiveEvent.OutputTranscript("I'm", active))
        pairer.accept(GeminiLiveEvent.OutputTranscript(" mad.", active))

        assertEquals(2, chunks.size)
        assertEquals(Triple("I'm", "", "I'm"), chunks[0])
        assertEquals(" mad.", chunks[1].first)
        assertEquals("I'm", chunks[1].second)
        assertEquals("I'm mad.", chunks[1].third)
        assertEquals(coordinator.snapshot().liveSegments.single().translatedText, chunks[1].third)
        assertTrue(chunks.all { it.third == it.second + it.first })
    }

    @Test fun inputTranscriptNeverCreatesOrChangesSubtitle() {
        val coordinator = SubtitleCoordinator()
        val pairer = GeminiTranscriptPairer(coordinator) { 100L }
        val active = token()
        pairer.activate(active)

        assertTrue(pairer.accept(GeminiLiveEvent.InputTranscript("Hello everyone", active)).isEmpty())
        assertTrue(coordinator.snapshot().liveSegments.isEmpty())
        assertTrue(coordinator.snapshot().committedSegments.isEmpty())
    }

    @Test fun incrementalOutputChunksAppendToTheSameLiveSegment() {
        val coordinator = SubtitleCoordinator()
        val pairer = GeminiTranscriptPairer(coordinator) { 500L }
        val active = token()
        pairer.activate(active)
        pairer.accept(GeminiLiveEvent.OutputTranscript("大家好", active))
        pairer.accept(GeminiLiveEvent.OutputTranscript("，欢迎来到直播间", active))

        val state = coordinator.snapshot()
        assertEquals(1, state.liveSegments.size)
        assertEquals("大家好，欢迎来到直播间", state.liveSegments.single().translatedText)
        assertEquals(2L, state.liveSegments.single().revision)
    }

    @Test fun turnCompleteCommitsTheTrailingTranslationExactlyOnce() {
        val coordinator = SubtitleCoordinator()
        val pairer = GeminiTranscriptPairer(coordinator) { 700L }
        val active = token()
        pairer.activate(active)
        pairer.accept(GeminiLiveEvent.OutputTranscript("早上好", active))
        pairer.accept(GeminiLiveEvent.TurnCompleted(active))

        assertTrue(coordinator.snapshot().liveSegments.isEmpty())
        assertEquals(1, coordinator.snapshot().committedSegments.size)
        assertEquals("早上好", coordinator.snapshot().committedSegments.single().translatedText)
        pairer.accept(GeminiLiveEvent.TurnCompleted(active))
        assertEquals(1, coordinator.snapshot().committedSegments.size)
    }

    @Test fun transportLossPreservesTheUncommittedTranslationDraft() {
        val coordinator = SubtitleCoordinator()
        val pairer = GeminiTranscriptPairer(coordinator) { 900L }
        val active = token()
        pairer.activate(active)
        pairer.accept(GeminiLiveEvent.OutputTranscript("正在翻译的内容", active))
        pairer.accept(GeminiLiveEvent.GoAway("1s", active))
        pairer.accept(GeminiLiveEvent.Closed(1006, "network lost", active))

        val state = coordinator.snapshot()
        assertEquals(1, state.liveSegments.size)
        assertEquals("正在翻译的内容", state.liveSegments.single().translatedText)
        assertTrue(state.committedSegments.isEmpty())
    }

    @Test fun staleSessionOutputIsRejected() {
        val coordinator = SubtitleCoordinator()
        val pairer = GeminiTranscriptPairer(coordinator) { 1000L }
        val active = token(2)
        pairer.activate(active)
        val effects = pairer.accept(GeminiLiveEvent.OutputTranscript("old", token(1)))
        assertTrue(effects.single() is io.github.livetrans.domain.CoordinatorEffect.Rejected)
    }

    @Test fun stableTranslatedSentenceIsCommittedBeforeModelTurnCompletes() {
        val coordinator = SubtitleCoordinator()
        val pairer = GeminiTranscriptPairer(coordinator) { 1200L }
        val active = token()
        pairer.activate(active)
        pairer.accept(GeminiLiveEvent.OutputTranscript("你好。下一句", active))

        val state = coordinator.snapshot()
        assertEquals(1, state.committedSegments.size)
        assertEquals("你好。", state.committedSegments.single().translatedText)
        assertEquals(1, state.liveSegments.size)
        assertEquals("下一句", state.liveSegments.single().translatedText)
    }

    @Test fun incrementalChunksPreserveRepeatedBoundaryText() {
        val coordinator = SubtitleCoordinator()
        val pairer = GeminiTranscriptPairer(coordinator) { 1300L }
        val active = token()
        pairer.activate(active)
        pairer.accept(GeminiLiveEvent.OutputTranscript("欢迎来到", active))
        pairer.accept(GeminiLiveEvent.OutputTranscript("来到直播间", active))

        assertEquals("欢迎来到来到直播间", coordinator.snapshot().liveSegments.single().translatedText)
    }

    @Test fun repeatedChineseChunkIsAppendedToLiveSubtitle() {
        val coordinator = SubtitleCoordinator()
        val pairer = GeminiTranscriptPairer(coordinator) { 1350L }
        val active = token()
        pairer.activate(active)
        pairer.accept(GeminiLiveEvent.OutputTranscript("谢", active))
        pairer.accept(GeminiLiveEvent.OutputTranscript("谢。", active))

        assertEquals("谢谢。", coordinator.snapshot().liveSegments.single().translatedText)
    }

    @Test fun stoppingSessionClearsDraftAndRejectsLateOutput() {
        val coordinator = SubtitleCoordinator()
        val pairer = GeminiTranscriptPairer(coordinator) { 1400L }
        val active = token()
        pairer.activate(active)
        pairer.accept(GeminiLiveEvent.OutputTranscript("未完成", active))
        pairer.stopSession(active)

        assertTrue(coordinator.snapshot().liveSegments.isEmpty())
        assertTrue(coordinator.snapshot().committedSegments.isEmpty())
        assertTrue(pairer.accept(GeminiLiveEvent.OutputTranscript("late", active)).single()
            is io.github.livetrans.domain.CoordinatorEffect.Rejected)
    }

    @Test fun stoppingAfterCommittedSpeechPublishesAnEmptyOverlaySnapshot() {
        val coordinator = SubtitleCoordinator()
        val pairer = GeminiTranscriptPairer(coordinator) { 2100L }
        val active = token()
        pairer.activate(active)
        pairer.accept(GeminiLiveEvent.OutputTranscript("已完成的句子。", active))
        pairer.accept(GeminiLiveEvent.TurnCompleted(active))

        assertEquals(1, coordinator.snapshot().committedSegments.size)
        val stopEffects = pairer.stopSession(active)
        assertTrue(stopEffects.single() is io.github.livetrans.domain.CoordinatorEffect.Render)
        assertNull(coordinator.snapshot().activeToken)
        assertTrue(coordinator.snapshot().liveSegments.isEmpty())
        assertTrue(coordinator.snapshot().committedSegments.isEmpty())
    }
}
