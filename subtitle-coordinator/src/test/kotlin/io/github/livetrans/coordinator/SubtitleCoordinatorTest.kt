package io.github.livetrans.coordinator

import io.github.livetrans.domain.CoordinatorEffect
import io.github.livetrans.domain.LiveTranslationEvent
import io.github.livetrans.domain.MediaKey
import io.github.livetrans.domain.RejectReason
import io.github.livetrans.domain.SegmentId
import io.github.livetrans.domain.SegmentStatus
import io.github.livetrans.domain.SessionId
import io.github.livetrans.domain.SessionToken
import org.junit.Assert.*
import org.junit.Test

class SubtitleCoordinatorTest {
    private fun token(epoch: Long = 1) =
        SessionToken(SessionId("s$epoch"), epoch, MediaKey("media-$epoch"))

    private fun source(
        token: SessionToken,
        id: String,
        sequence: Long,
        revision: Long,
        stable: Boolean = false,
        text: String = "Hello",
    ) = LiveTranslationEvent.SourceUpdate(
        token, SegmentId(id), sequence, revision, text, stable, revision * 100
    )

    private fun translated(token: SessionToken, id: String, sequence: Long, revision: Long, text: String) =
        LiveTranslationEvent.TranslationCompleted(
            token, SegmentId(id), sequence, revision, text, revision * 100
        )

    @Test fun partialSourceRevisionsUpdateOneDraft() {
        val c = SubtitleCoordinator()
        c.activate(token())
        c.accept(source(token(), "seg-1", 0, 1, text = "Hello"))
        c.accept(source(token(), "seg-1", 0, 2, text = "Hello everyone"))
        val state = c.snapshot()
        assertEquals(1, state.liveSegments.size)
        assertEquals("Hello everyone", state.liveSegments.single().sourceText)
        assertEquals(SegmentStatus.DRAFT, state.liveSegments.single().status)
    }

    @Test fun stableSourceRequestsTranslationButDoesNotCommitYet() {
        val c = SubtitleCoordinator()
        val active = token()
        c.activate(active)
        val effects = c.accept(source(active, "seg-1", 0, 1, stable = true))
        assertEquals(2, effects.size)
        assertTrue(effects[0] is CoordinatorEffect.Render)
        val request = (effects[1] as CoordinatorEffect.RequestTranslation).request
        assertEquals(SegmentId("seg-1"), request.segmentId)
        assertEquals("Hello", request.sourceText)
        assertEquals(SegmentStatus.STABLE, c.snapshot().liveSegments.single().status)
        assertTrue(c.snapshot().committedSegments.isEmpty())
    }

    @Test fun translationCompletionCommitsOnlyTheMatchingSegment() {
        val c = SubtitleCoordinator()
        val active = token()
        c.activate(active)
        c.accept(source(active, "seg-1", 0, 1, stable = true))
        val effects = c.accept(translated(active, "seg-1", 0, 2, "你好"))
        assertTrue(effects.single() is CoordinatorEffect.Render)
        val committed = c.snapshot().committedSegments.single()
        assertEquals("Hello", committed.sourceText)
        assertEquals("你好", committed.translatedText)
        assertEquals(SegmentStatus.COMMITTED, committed.status)
    }

    @Test fun stableSourceCannotBeRevisedAfterTranslationWasQueued() {
        val c = SubtitleCoordinator()
        val active = token()
        c.activate(active)
        c.accept(source(active, "seg-1", 0, 1, stable = true))
        val result = c.accept(source(active, "seg-1", 0, 2, text = "late correction"))
        assertEquals(RejectReason.SEGMENT_ALREADY_STABLE,
            (result.single() as CoordinatorEffect.Rejected).reason)
    }

    @Test fun outOfOrderTranslationCompletionDoesNotReorderSubtitles() {
        val c = SubtitleCoordinator()
        val active = token()
        c.activate(active)
        c.accept(source(active, "seg-1", 0, 1, stable = true, text = "First"))
        c.accept(source(active, "seg-2", 1, 1, stable = true, text = "Second"))
        c.accept(translated(active, "seg-2", 1, 2, "第二"))
        c.accept(translated(active, "seg-1", 0, 2, "第一"))
        assertEquals(listOf("First", "Second"), c.snapshot().committedSegments.map { it.sourceText })
        assertEquals(listOf("第一", "第二"), c.snapshot().committedSegments.map { it.translatedText })
    }

    @Test fun oldSessionEventsAreRejectedAfterMediaSwitch() {
        val c = SubtitleCoordinator()
        val old = token(1)
        val next = token(2)
        c.activate(old)
        c.accept(source(old, "old", 0, 1))
        c.activate(next)
        val result = c.accept(source(old, "old", 0, 2))
        assertEquals(RejectReason.STALE_SESSION,
            (result.single() as CoordinatorEffect.Rejected).reason)
        assertTrue(c.snapshot().liveSegments.isEmpty())
        assertTrue(c.snapshot().committedSegments.isEmpty())
    }

    @Test fun translationForUnknownOrAlreadyCommittedSegmentIsRejected() {
        val c = SubtitleCoordinator()
        val active = token()
        c.activate(active)
        val missing = c.accept(translated(active, "missing", 0, 1, "无效"))
        assertEquals(RejectReason.TRANSLATION_NOT_PENDING,
            (missing.single() as CoordinatorEffect.Rejected).reason)
        c.accept(source(active, "seg-1", 0, 1, stable = true))
        c.accept(translated(active, "seg-1", 0, 2, "你好"))
        val duplicate = c.accept(translated(active, "seg-1", 0, 3, "重复"))
        assertEquals(RejectReason.TRANSLATION_NOT_PENDING,
            (duplicate.single() as CoordinatorEffect.Rejected).reason)
    }

    @Test fun deactivatingSessionRendersAnEmptyOverlayAndRejectsLateEvents() {
        val c = SubtitleCoordinator()
        val active = token()
        c.activate(active)
        c.accept(source(active, "seg-1", 0, 1))
        val effects = c.deactivate(active)
        val rendered = effects.single() as CoordinatorEffect.Render
        assertNull(rendered.snapshot.activeToken)
        assertTrue(rendered.snapshot.liveSegments.isEmpty())
        assertTrue(rendered.snapshot.committedSegments.isEmpty())
        val late = c.accept(source(active, "seg-1", 0, 2))
        assertEquals(RejectReason.NO_ACTIVE_SESSION,
            (late.single() as CoordinatorEffect.Rejected).reason)
    }

    @Test fun stableSegmentsKeepPreviousThreeCompletedTranslationsAsContext() {
        val c = SubtitleCoordinator()
        val active = token()
        c.activate(active)
        for (index in 0L..3L) {
            val id = "seg-$index"
            c.accept(source(active, id, index, 1, stable = true, text = "source-$index"))
            c.accept(translated(active, id, index, 2, "译文-$index"))
        }
        val effects = c.accept(source(active, "seg-4", 4, 1, stable = true, text = "source-4"))
        val request = (effects.last() as CoordinatorEffect.RequestTranslation).request
        assertEquals(listOf("source-1", "source-2", "source-3"), request.context.map { it.sourceText })
    }
}
