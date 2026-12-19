package io.github.livetrans.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TikTokRoomIdentityReducerTest {
    private val owner = "com.bytedance.android.livesdk.chatroom.ui.LivePlayFragment"

    @Test fun fragmentInstanceHandoffDoesNotCreateANewRoom() {
        val first = TikTokRoomIdentityReducer.reduce(
            TikTokRoomIdentityReducer.State(), owner, "onResume", true, 101, false, 1_000L
        )
        val second = TikTokRoomIdentityReducer.reduce(
            first.state, owner, "onResume", true, 202, false, 1_100L
        )

        assertTrue(first.accepted)
        assertTrue(second.accepted)
        assertFalse(second.roomChanged)
        assertEquals(1L, second.state.epoch)
        assertEquals(202, second.state.activeInstanceId)

        val stalePause = TikTokRoomIdentityReducer.reduce(
            second.state, owner, "onPause", false, 101, false, 1_200L
        )
        assertFalse(stalePause.accepted)
        assertEquals(1L, stalePause.state.epoch)
        assertTrue(stalePause.state.active)
        assertEquals(202, stalePause.state.activeInstanceId)
    }

    @Test fun pauseAndConcealDoNotEndRoomOrClearItsEpoch() {
        val opened = TikTokRoomIdentityReducer.reduce(
            TikTokRoomIdentityReducer.State(), owner, "onResume", true, 303, false, 1_000L
        )
        val paused = TikTokRoomIdentityReducer.reduce(
            opened.state, owner, "onPause", false, 303, false, 2_000L
        )
        val concealed = TikTokRoomIdentityReducer.reduce(
            paused.state, owner, "onConceal", false, 303, false, 2_100L
        )
        val reopened = TikTokRoomIdentityReducer.reduce(
            concealed.state, owner, "onResume", true, 303, false, 8_000L
        )

        assertFalse(paused.accepted)
        assertFalse(concealed.accepted)
        assertEquals(opened.state, paused.state)
        assertEquals(opened.state, concealed.state)
        assertFalse(reopened.roomChanged)
        assertEquals(1L, reopened.state.epoch)
        assertTrue(reopened.state.active)
    }

    @Test fun explicitEndRoomEndsOnlyItsOwnActiveFragment() {
        val opened = TikTokRoomIdentityReducer.reduce(
            TikTokRoomIdentityReducer.State(), owner, "onResume", true, 404, false, 1_000L
        )
        val ended = TikTokRoomIdentityReducer.reduce(
            opened.state, owner, "endRoom", false, 404, false, 2_000L
        )
        val staleEnd = TikTokRoomIdentityReducer.reduce(
            ended.state, owner, "endRoom", false, 303, false, 2_100L
        )

        assertTrue(ended.accepted)
        assertFalse(ended.state.active)
        assertFalse(staleEnd.accepted)
        assertEquals(1L, staleEnd.state.epoch)
    }

    @Test fun explicitRoomEntryCreatesEpochEvenAfterFragmentHandoff() {
        val first = TikTokRoomIdentityReducer.reduce(
            TikTokRoomIdentityReducer.State(), owner, "onResume", true, 505, false, 1_000L
        )
        val handoff = TikTokRoomIdentityReducer.reduce(
            first.state, owner, "onResume", true, 606, false, 1_100L
        )
        val roomEntry = TikTokRoomIdentityReducer.reduce(
            handoff.state, owner, "startRoom", true, 606, true, 1_200L
        )

        assertEquals(1L, handoff.state.epoch)
        assertTrue(roomEntry.roomChanged)
        assertEquals(2L, roomEntry.state.epoch)
    }

    @Test fun repeatedExplicitRoomSignalsAreDebounced() {
        val opened = TikTokRoomIdentityReducer.reduce(
            TikTokRoomIdentityReducer.State(), owner, "onResume", true, 707, false, 1_000L
        )
        val firstChange = TikTokRoomIdentityReducer.reduce(
            opened.state, owner, "onRoomChanged", true, 707, true, 2_000L
        )
        val duplicate = TikTokRoomIdentityReducer.reduce(
            firstChange.state, owner, "startRoom", true, 707, true, 2_500L
        )
        assertEquals(2L, firstChange.state.epoch)
        assertEquals(2L, duplicate.state.epoch)
        assertFalse(duplicate.roomChanged)
    }

    @Test fun stableRoomIdentityChangeBypassesDuplicateSignalWindow() {
        val opened = TikTokRoomIdentityReducer.reduce(
            TikTokRoomIdentityReducer.State(), owner, "onResume", true, 909, false, 1_000L
        )
        val firstRoomChange = TikTokRoomIdentityReducer.reduce(
            opened.state, owner, "onRoomChanged", true, 909, true, 2_000L
        )
        val confirmedIdentityChange = TikTokRoomIdentityReducer.reduce(
            firstRoomChange.state, owner, "onResume", true, 909, true, 2_500L,
            stableRoomIdentityChanged = true,
        )

        assertEquals(2L, firstRoomChange.state.epoch)
        assertTrue(confirmedIdentityChange.roomChanged)
        assertEquals(3L, confirmedIdentityChange.state.epoch)
    }

    @Test fun lifecycleHideSignalsAreNotTreatedAsRoomEnds() {
        assertEquals(0L, TikTokRoomIdentityReducer.hideEventDelayMs("onPause"))
        assertEquals(0L, TikTokRoomIdentityReducer.hideEventDelayMs("onConceal"))
        assertEquals(0L, TikTokRoomIdentityReducer.hideEventDelayMs("endRoom"))
    }

    @Test fun roomContainerResumeAndEndRoomOwnTheVisibleLiveSession() {
        val initial = TikTokRoomIdentityReducer.State()
        val activity = TikTokRoomIdentityReducer.reduce(
            initial, "com.ss.android.ugc.aweme.live.LivePlayActivity",
            "activityResume", true, 0, false, 1_000L
        )
        val containerOwner = "com.bytedance.android.livesdk.LiveRoomFragment"
        val container = TikTokRoomIdentityReducer.reduce(
            initial, containerOwner, "onResume", true, 808, false, 1_100L
        )
        val containerPause = TikTokRoomIdentityReducer.reduce(
            container.state, containerOwner, "onPause", false, 808, false, 1_200L
        )
        val containerEnd = TikTokRoomIdentityReducer.reduce(
            containerPause.state, containerOwner, "endRoom", false, 808, false, 1_300L
        )
        assertFalse(activity.accepted)
        assertTrue(container.accepted)
        assertFalse(containerPause.accepted)
        assertTrue(containerEnd.accepted)
        assertTrue(container.state.active)
        assertFalse(containerEnd.state.active)
        assertEquals(initial, activity.state)
        assertEquals(1L, containerEnd.state.epoch)
    }
    @Test fun stableRoomIdChangeAdvancesEpochWithoutReplacingContainerInstance() {
        val containerOwner = "com.bytedance.android.livesdk.LiveRoomFragment"
        val opened = TikTokRoomIdentityReducer.reduce(
            TikTokRoomIdentityReducer.State(), containerOwner, "onResume",
            true, 818, false, 1_000L
        )
        // A nested LivePlayFragment getter detects the new ID. The receiver forwards
        // the identity change using the active container instance so endRoom still matches.
        val roomChanged = TikTokRoomIdentityReducer.reduce(
            opened.state, containerOwner, "onResume",
            true, 818, true, 2_000L, stableRoomIdentityChanged = true,
        )
        val ended = TikTokRoomIdentityReducer.reduce(
            roomChanged.state, containerOwner, "endRoom",
            false, 818, false, 3_000L
        )

        assertTrue(roomChanged.roomChanged)
        assertEquals(2L, roomChanged.state.epoch)
        assertEquals(818, roomChanged.state.activeInstanceId)
        assertTrue(ended.accepted)
        assertFalse(ended.state.active)
    }

}
