package io.github.livetrans.coordinator

import io.github.livetrans.domain.CoordinatorEffect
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

    private fun requests(effects: List<CoordinatorEffect>) =
        effects.filterIsInstance<CoordinatorEffect.RequestTranslation>().map { it.request }

    @Test fun interimSourceAppearsImmediatelyWithoutWaitingForTranslation() {
        val coordinator = SubtitleCoordinator()
        val pairer = GeminiTranscriptPairer(coordinator) { 100L }
        val active = token()
        pairer.activate(active)

        pairer.accept(GeminiLiveEvent.InterimInputTranscript("Hello everyone", active))
        val draft = coordinator.snapshot().liveSegments.single()
        assertEquals("Hello everyone", draft.sourceText)
        assertEquals("", draft.translatedText)
        assertEquals(SegmentStatus.DRAFT, draft.status)
    }

    @Test fun confirmedSentenceCreatesItsOwnTranslationRequestAndStableSubtitle() {
        val coordinator = SubtitleCoordinator()
        val pairer = GeminiTranscriptPairer(coordinator) { 200L }
        val active = token()
        pairer.activate(active)

        val effects = pairer.accept(GeminiLiveEvent.InputTranscript("Hello everyone.", active, finished = true))
        val request = requests(effects).single()
        val pending = coordinator.snapshot().liveSegments.single()
        assertEquals("Hello everyone.", request.sourceText)
        assertEquals(pending.id, request.segmentId)
        assertEquals(SegmentStatus.STABLE, pending.status)
        assertEquals("", pending.translatedText)
        assertTrue(coordinator.snapshot().committedSegments.isEmpty())
    }

    @Test fun twoSentencesKeepTheirIdsWhenTranslationResponsesReturnOutOfOrder() {
        val coordinator = SubtitleCoordinator()
        val pairer = GeminiTranscriptPairer(coordinator) { 300L }
        val active = token()
        pairer.activate(active)

        val effects = pairer.accept(GeminiLiveEvent.InputTranscript("Hello. How are you?", active, finished = true))
        val requests = requests(effects)
        assertEquals(2, requests.size)
        assertNotEquals(requests[0].segmentId, requests[1].segmentId)
        assertEquals(listOf(0L, 1L), requests.map { it.sequence })

        pairer.completeTranslation(active, requests[1].segmentId, requests[1].sequence, "你好吗？")
        pairer.completeTranslation(active, requests[0].segmentId, requests[0].sequence, "你好。")

        val committed = coordinator.snapshot().committedSegments
        assertEquals(2, committed.size)
        assertEquals(listOf("Hello.", "How are you?"), committed.map { it.sourceText })
        assertEquals(listOf("你好。", "你好吗？"), committed.map { it.translatedText })
        assertTrue(coordinator.snapshot().liveSegments.isEmpty())
    }

    @Test fun unfinishedTailRemainsAsDraftAfterEarlierSentenceIsSubmitted() {
        val coordinator = SubtitleCoordinator()
        val pairer = GeminiTranscriptPairer(coordinator) { 400L }
        val active = token()
        pairer.activate(active)

        val effects = pairer.accept(GeminiLiveEvent.InputTranscript("First sentence. Second part is still being spoken", active))
        assertEquals(1, requests(effects).size)
        val state = coordinator.snapshot()
        assertEquals(2, state.liveSegments.size)
        val draft = state.liveSegments.single { it.status == SegmentStatus.DRAFT }
        val stable = state.liveSegments.single { it.status == SegmentStatus.STABLE }
        assertEquals("First sentence.", stable.sourceText)
        assertEquals("Second part is still being spoken", draft.sourceText)
    }

    @Test fun inputFinishedFlushesTheRemainingSourceAsItsOwnSegment() {
        val coordinator = SubtitleCoordinator()
        val pairer = GeminiTranscriptPairer(coordinator) { 500L }
        val active = token()
        pairer.activate(active)

        val effects = pairer.accept(GeminiLiveEvent.InputTranscript("A final phrase without punctuation", active, finished = true))
        val request = requests(effects).single()
        assertEquals("A final phrase without punctuation", request.sourceText)
        assertEquals(SegmentStatus.STABLE, coordinator.snapshot().liveSegments.single().status)
    }

    @Test fun longContinuousSourceIsSplitWithoutUsingTranslationText() {
        val coordinator = SubtitleCoordinator()
        val pairer = GeminiTranscriptPairer(coordinator) { 600L }
        val active = token()
        pairer.activate(active)
        val longText = "x".repeat(220)

        val effects = pairer.accept(GeminiLiveEvent.InputTranscript(longText, active))
        val request = requests(effects).single()
        assertEquals(180, request.sourceText.length)
        val liveSegments = coordinator.snapshot().liveSegments
        assertEquals(2, liveSegments.size)
        assertEquals(180, liveSegments.single { it.status == SegmentStatus.STABLE }.sourceText.length)
        assertEquals(40, liveSegments.single { it.status == SegmentStatus.DRAFT }.sourceText.length)
        assertTrue(coordinator.snapshot().committedSegments.isEmpty())
    }

    @Test fun liveTranslateOutputTranscriptIsIgnoredAndCannotCreateMismatchedPairs() {
        val coordinator = SubtitleCoordinator()
        val pairer = GeminiTranscriptPairer(coordinator) { 700L }
        val active = token()
        pairer.activate(active)

        pairer.accept(GeminiLiveEvent.InputTranscript("Source sentence", active))
        pairer.accept(GeminiLiveEvent.OutputTranscript("An unrelated translation", active))
        val draft = coordinator.snapshot().liveSegments.single()
        assertEquals("Source sentence", draft.sourceText)
        assertEquals("", draft.translatedText)
    }

    @Test fun interimAndFinalCumulativeTranscriptDoNotDuplicateSource() {
        val coordinator = SubtitleCoordinator()
        val pairer = GeminiTranscriptPairer(coordinator) { 800L }
        val active = token()
        pairer.activate(active)

        pairer.accept(GeminiLiveEvent.InterimInputTranscript("Hello world", active))
        val effects = pairer.accept(GeminiLiveEvent.InputTranscript("Hello world", active, finished = true))
        assertEquals(1, requests(effects).size)
        assertEquals("Hello world", requests(effects).single().sourceText)
    }

    @Test fun oldSessionTranslationCallbackCannotRepopulateNewMedia() {
        val coordinator = SubtitleCoordinator()
        val pairer = GeminiTranscriptPairer(coordinator) { 900L }
        val old = token(1)
        val next = token(2)
        pairer.activate(old)
        val request = requests(pairer.accept(GeminiLiveEvent.InputTranscript("Old sentence.", old))).single()
        pairer.activate(next)

        val effects = pairer.completeTranslation(old, request.segmentId, request.sequence, "旧句子。")
        assertTrue(effects.single() is CoordinatorEffect.Rejected)
        assertTrue(coordinator.snapshot().liveSegments.isEmpty())
        assertTrue(coordinator.snapshot().committedSegments.isEmpty())
    }

    @Test fun translationCompletionForUnknownSegmentIsRejected() {
        val coordinator = SubtitleCoordinator()
        val pairer = GeminiTranscriptPairer(coordinator) { 1000L }
        val active = token()
        pairer.activate(active)
        val result = pairer.completeTranslation(active,
            io.github.livetrans.domain.SegmentId("missing"), 0, "不应出现")
        assertTrue(result.single() is CoordinatorEffect.Rejected)
    }

    @Test fun diagnosticStateNeverIncludesTranscriptText() {
        val coordinator = SubtitleCoordinator()
        val pairer = GeminiTranscriptPairer(coordinator) { 1100L }
        val active = token()
        pairer.activate(active)
        pairer.accept(GeminiLiveEvent.InputTranscript("private source phrase", active))
        val diagnostic = pairer.diagnosticState()
        assertTrue(diagnostic.contains("sourcePendingChars="))
        assertFalse(diagnostic.contains("private source phrase"))
    }
}
