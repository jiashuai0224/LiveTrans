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

    @Test fun diagnosticStateReportsOffsetsAndLengthsWithoutTranscriptContent() {
        val coordinator = SubtitleCoordinator()
        val pairer = GeminiTranscriptPairer(coordinator) { 100L }
        val active = token()
        pairer.activate(active)
        pairer.accept(GeminiLiveEvent.InputTranscript("private source phrase", active))
        pairer.accept(GeminiLiveEvent.OutputTranscript("私密译文", active))

        val diagnostic = pairer.diagnosticState()
        assertTrue(diagnostic.contains("sourceChars=21"))
        assertTrue(diagnostic.contains("sourceConsumed=0"))
        assertTrue(diagnostic.contains("sourcePendingChars=21"))
        assertTrue(diagnostic.contains("translationChars=4"))
        assertFalse(diagnostic.contains("private source phrase"))
        assertFalse(diagnostic.contains("私密译文"))
    }

    @Test fun sourceTranscriptRendersImmediatelyAndTranslationUpdatesTheSameDraft() {
        val coordinator = SubtitleCoordinator()
        var clock = 100L
        val pairer = GeminiTranscriptPairer(coordinator) { clock++ }
        val active = token()
        pairer.activate(active)

        assertEquals(1, pairer.accept(GeminiLiveEvent.InputTranscript("Hello", active)).size)
        assertEquals(1, pairer.accept(GeminiLiveEvent.OutputTranscript("你好", active)).size)
        val draft = coordinator.snapshot().liveSegments.single()
        assertEquals("Hello", draft.sourceText)
        assertEquals("你好", draft.translatedText)
        assertEquals(SegmentStatus.DRAFT, draft.status)
    }

    @Test fun continuousSpeechKeepsUpdatingVisibleSourceBeforeDelayedTranslation() {
        val coordinator = SubtitleCoordinator()
        val pairer = GeminiTranscriptPairer(coordinator) { 475L }
        val active = token()
        pairer.activate(active)

        pairer.accept(GeminiLiveEvent.InputTranscript("This is a long sentence without punctuation", active))
        val first = coordinator.snapshot().liveSegments.single()
        assertEquals("", first.translatedText)

        pairer.accept(GeminiLiveEvent.InputTranscript("and the speaker keeps talking", active))
        val updated = coordinator.snapshot().liveSegments.single()
        assertEquals(first.id, updated.id)
        assertEquals("This is a long sentence without punctuation and the speaker keeps talking", updated.sourceText)
        assertEquals("", updated.translatedText)

        pairer.accept(GeminiLiveEvent.OutputTranscript("这是一句很长的话，说话者还在继续", active))
        val translated = coordinator.snapshot().liveSegments.single()
        assertEquals(first.id, translated.id)
        assertEquals("这是一句很长的话，说话者还在继续", translated.translatedText)
    }

    @Test fun interimInputUpdatesTheExistingDraftAndFinalInputDoesNotDuplicateIt() {
        val coordinator = SubtitleCoordinator()
        val pairer = GeminiTranscriptPairer(coordinator) { 450L }
        val active = token()
        pairer.activate(active)

        pairer.accept(GeminiLiveEvent.InterimInputTranscript("Hello wor", active))
        pairer.accept(GeminiLiveEvent.OutputTranscript("你好", active))
        pairer.accept(GeminiLiveEvent.InputTranscript("Hello world", active, finished = true))

        val state = coordinator.snapshot()
        assertEquals(1, state.liveSegments.size)
        assertEquals("Hello world", state.liveSegments.single().sourceText)
        assertEquals("你好", state.liveSegments.single().translatedText)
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
        assertEquals(4L, state.liveSegments.single().revision)
    }

    @Test fun independentFinishedFlagsCommitOnlyAfterBothTranscriptChannelsFinish() {
        val coordinator = SubtitleCoordinator()
        val pairer = GeminiTranscriptPairer(coordinator) { 690L }
        val active = token()
        pairer.activate(active)

        pairer.accept(GeminiLiveEvent.InputTranscript("The speaker has finished", active, finished = true))
        assertEquals(1, coordinator.snapshot().liveSegments.size)
        assertTrue(coordinator.snapshot().committedSegments.isEmpty())

        pairer.accept(GeminiLiveEvent.OutputTranscript("主播已经说完了", active, finished = true))
        val state = coordinator.snapshot()
        assertTrue(state.liveSegments.isEmpty())
        assertEquals(1, state.committedSegments.size)
        assertEquals("The speaker has finished", state.committedSegments.single().sourceText)
        assertEquals("主播已经说完了", state.committedSegments.single().translatedText)
    }

    @Test fun oneFinishedChannelDoesNotCommitAgainstAnUnfinishedTranslation() {
        val coordinator = SubtitleCoordinator()
        val pairer = GeminiTranscriptPairer(coordinator) { 695L }
        val active = token()
        pairer.activate(active)

        pairer.accept(GeminiLiveEvent.InputTranscript("A longer spoken sentence", active, finished = true))
        pairer.accept(GeminiLiveEvent.OutputTranscript("一段较长的口语", active, finished = false))
        assertEquals(1, coordinator.snapshot().liveSegments.size)
        assertTrue(coordinator.snapshot().committedSegments.isEmpty())

        pairer.accept(GeminiLiveEvent.OutputTranscript("一段较长的口语内容", active, finished = true))
        assertTrue(coordinator.snapshot().liveSegments.isEmpty())
        assertEquals(1, coordinator.snapshot().committedSegments.size)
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
        assertEquals(3L, draft.revision)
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
