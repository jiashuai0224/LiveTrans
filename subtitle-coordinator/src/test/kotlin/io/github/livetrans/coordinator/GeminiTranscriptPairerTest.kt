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


    @Test fun waitsForMatchingStableClauseCountsBeforeCommittingPairs() {
        val coordinator = SubtitleCoordinator()
        val pairer = GeminiTranscriptPairer(coordinator) { 2300L }
        val active = token()
        pairer.activate(active)

        pairer.accept(GeminiLiveEvent.InputTranscript("First. Second. Tail", active))
        pairer.accept(GeminiLiveEvent.OutputTranscript("第一句。第二句", active))

        val waiting = coordinator.snapshot()
        assertTrue(waiting.committedSegments.isEmpty())
        assertEquals(1, waiting.liveSegments.size)
        assertEquals("First. Second. Tail", waiting.liveSegments.single().sourceText)
        assertEquals("第一句。第二句", waiting.liveSegments.single().translatedText)

        // The translated stream catches up with its second stable boundary.
        pairer.accept(GeminiLiveEvent.OutputTranscript("。尾巴", active))
        val aligned = coordinator.snapshot()
        assertEquals(2, aligned.committedSegments.size)
        assertEquals("First.", aligned.committedSegments[0].sourceText)
        assertEquals("第一句。", aligned.committedSegments[0].translatedText)
        assertEquals("Second.", aligned.committedSegments[1].sourceText)
        assertEquals("第二句。", aligned.committedSegments[1].translatedText)
        assertEquals("Tail", aligned.liveSegments.single().sourceText)
        assertEquals("尾巴", aligned.liveSegments.single().translatedText)
    }

    @Test fun turnCompleteGroupsUnmatchedOneToManyClausesInsteadOfGuessingPairs() {
        val coordinator = SubtitleCoordinator()
        val pairer = GeminiTranscriptPairer(coordinator) { 2400L }
        val active = token()
        pairer.activate(active)

        pairer.accept(GeminiLiveEvent.InputTranscript("One sentence", active))
        pairer.accept(GeminiLiveEvent.OutputTranscript("第一句。第二句。", active))
        pairer.accept(GeminiLiveEvent.TurnCompleted(active))

        val committed = coordinator.snapshot().committedSegments
        assertEquals(1, committed.size)
        assertEquals("One sentence", committed.single().sourceText)
        assertEquals("第一句。第二句。", committed.single().translatedText)
    }

    @Test fun turnCompleteGroupsUnmatchedManyToOneClausesInsteadOfGuessingPairs() {
        val coordinator = SubtitleCoordinator()
        val pairer = GeminiTranscriptPairer(coordinator) { 2500L }
        val active = token()
        pairer.activate(active)

        pairer.accept(GeminiLiveEvent.InputTranscript("First. Second.", active))
        pairer.accept(GeminiLiveEvent.OutputTranscript("合并后的译文", active))
        pairer.accept(GeminiLiveEvent.TurnCompleted(active))

        val committed = coordinator.snapshot().committedSegments
        assertEquals(1, committed.size)
        assertEquals("First. Second.", committed.single().sourceText)
        assertEquals("合并后的译文", committed.single().translatedText)
    }

}
