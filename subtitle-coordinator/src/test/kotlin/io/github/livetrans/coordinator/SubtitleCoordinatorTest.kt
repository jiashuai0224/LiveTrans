package io.github.livetrans.coordinator

import io.github.livetrans.domain.CoordinatorEffect
import io.github.livetrans.domain.LiveTranslationEvent
import io.github.livetrans.domain.MediaKey
import io.github.livetrans.domain.RejectReason
import io.github.livetrans.domain.SegmentId
import io.github.livetrans.domain.SegmentStatus
import io.github.livetrans.domain.SessionId
import io.github.livetrans.domain.SessionToken
import io.github.livetrans.domain.SubtitleSegment
import org.junit.Assert.*
import org.junit.Test

class SubtitleCoordinatorTest {
    private fun token(epoch: Long = 1) =
        SessionToken(SessionId("s$epoch"), epoch, MediaKey("media-$epoch"))

    private fun update(token: SessionToken, revision: Long, stable: Boolean = false, text: String = "Hello") =
        LiveTranslationEvent.PairUpdate(
            token, SegmentId("seg-1"), 1, revision, text, "你好", stable, revision * 100
        )

    @Test fun partialsReviseOneSegmentInsteadOfAppending() {
        val c = SubtitleCoordinator()
        c.activate(token())
        c.accept(update(token(), 1))
        c.accept(update(token(), 2, text = "Hello everyone"))
        val state = c.snapshot()
        assertEquals(1, state.liveSegments.size)
        assertEquals("Hello everyone", state.liveSegments.single().sourceText)
        assertEquals(2L, state.liveSegments.single().revision)
    }

    @Test fun staleRevisionCannotOverwriteNewerDraft() {
        val c = SubtitleCoordinator()
        c.activate(token())
        c.accept(update(token(), 3, text = "new"))
        val result = c.accept(update(token(), 2, text = "old"))
        assertEquals(RejectReason.STALE_REVISION,
            (result.single() as CoordinatorEffect.Rejected).reason)
        assertEquals("new", c.snapshot().liveSegments.single().sourceText)
    }

    @Test fun committedSegmentCannotBeChangedByLaterPartial() {
        val c = SubtitleCoordinator()
        c.activate(token())
        c.accept(update(token(), 1, stable = true))
        val commit = LiveTranslationEvent.Commit(token(), SegmentId("seg-1"), 1, 1, 200)
        val effects = c.accept(commit)
        assertTrue(effects.single() is CoordinatorEffect.Render)
        assertEquals(SegmentStatus.COMMITTED, c.snapshot().committedSegments.single().status)
        val late = c.accept(update(token(), 2, text = "late overwrite"))
        assertEquals(RejectReason.COMMITTED_SEGMENT_IMMUTABLE,
            (late.single() as CoordinatorEffect.Rejected).reason)
    }

    @Test fun oldSessionEventsAreRejectedAfterMediaSwitch() {
        val c = SubtitleCoordinator()
        val old = token(1)
        val next = token(2)
        c.activate(old)
        c.accept(update(old, 1))
        c.activate(next)
        val result = c.accept(update(old, 2))
        assertEquals(RejectReason.STALE_SESSION,
            (result.single() as CoordinatorEffect.Rejected).reason)
        assertTrue(c.snapshot().liveSegments.isEmpty())
        assertTrue(c.snapshot().committedSegments.isEmpty())
    }

    @Test fun deactivatingSessionRendersAnEmptyOverlayAndRejectsLateEvents() {
        val c = SubtitleCoordinator()
        val active = token()
        c.activate(active)
        c.accept(update(active, 1))
        val effects = c.deactivate(active)
        val rendered = effects.single() as CoordinatorEffect.Render
        assertNull(rendered.snapshot.activeToken)
        assertTrue(rendered.snapshot.liveSegments.isEmpty())
        assertTrue(rendered.snapshot.committedSegments.isEmpty())
        val late = c.accept(update(active, 2))
        assertEquals(RejectReason.NO_ACTIVE_SESSION,
            (late.single() as CoordinatorEffect.Rejected).reason)
    }

    @Test fun reconnectDoesNotImplicitlyCommitDraft() {
        val c = SubtitleCoordinator()
        c.activate(token())
        c.accept(update(token(), 1))
        assertTrue(c.snapshot().committedSegments.isEmpty())
        assertEquals(SegmentStatus.DRAFT, c.snapshot().liveSegments.single().status)
    }


    @Test fun committedHistoryKeepsOnlyTheLatestTenSegments() {
        val c = SubtitleCoordinator()
        val active = token()
        c.activate(active)

        for (index in 1L..11L) {
            val id = SegmentId("seg-$index")
            c.accept(
                LiveTranslationEvent.PairUpdate(
                    active, id, index, 1, "", "译文$index", true, index * 100
                )
            )
            c.accept(LiveTranslationEvent.Commit(active, id, index, 1, index * 100))
        }

        val history = c.snapshot().committedSegments
        assertEquals(10, history.size)
        assertEquals("译文2", history.first().translatedText)
        assertEquals("译文11", history.last().translatedText)
    }


}
