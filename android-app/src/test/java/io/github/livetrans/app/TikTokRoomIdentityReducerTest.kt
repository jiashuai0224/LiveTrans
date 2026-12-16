package io.github.livetrans.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TikTokRoomIdentityReducerTest {
    private val owner = "com.bytedance.android.livesdk.chatroom.ui.LivePlayFragment"

    @Test fun fragmentHandoffCreatesRoomAndLatePauseCannotStopIt() {
        val first = TikTokRoomIdentityReducer.reduce(
            TikTokRoomIdentityReducer.State(), owner, "onResume", true, 101, false, 1_000L
        )
        assertTrue(first.accepted)
        assertEquals(1L, first.state.epoch)

        val second = TikTokRoomIdentityReducer.reduce(
            first.state, owner, "onResume", true, 202, false, 2_000L
        )
        assertTrue(second.roomChanged)
        assertEquals(2L, second.state.epoch)
        assertEquals(202, second.state.activeInstanceId)

        val stalePause = TikTokRoomIdentityReducer.reduce(
            second.state, owner, "onPause", false, 101, false, 2_100L
        )
        assertFalse(stalePause.accepted)
        assertEquals(2L, stalePause.state.epoch)
        assertTrue(stalePause.state.active)
        assertEquals(202, stalePause.state.activeInstanceId)
    }

    @Test fun activeFragmentPauseStopsOnlyItsOwnRoom() {
        val opened = TikTokRoomIdentityReducer.reduce(
            TikTokRoomIdentityReducer.State(), owner, "onResume", true, 303, false, 1_000L
        )
        val hidden = TikTokRoomIdentityReducer.reduce(
            opened.state, owner, "onPause", false, 303, false, 2_000L
        )
        assertTrue(hidden.accepted)
        assertFalse(hidden.state.active)

        val reopened = TikTokRoomIdentityReducer.reduce(
            hidden.state, owner, "onResume", true, 303, false, 3_000L
        )
        assertTrue(reopened.roomChanged)
        assertEquals(2L, reopened.state.epoch)
        assertTrue(reopened.state.active)
    }

    @Test fun containerAndActivityLifecycleEventsCannotOwnRoomState() {
        val initial = TikTokRoomIdentityReducer.State()
        val activity = TikTokRoomIdentityReducer.reduce(
            initial, "com.ss.android.ugc.aweme.live.LivePlayActivity",
            "activityResume", true, 0, false, 1_000L
        )
        val container = TikTokRoomIdentityReducer.reduce(
            initial, "com.bytedance.android.livesdk.LiveRoomFragment",
            "onResume", true, 404, false, 1_100L
        )
        assertFalse(activity.accepted)
        assertFalse(container.accepted)
        assertEquals(initial, activity.state)
        assertEquals(initial, container.state)
    }

    @Test fun repeatedExplicitRoomSignalsAreDebounced() {
        val opened = TikTokRoomIdentityReducer.reduce(
            TikTokRoomIdentityReducer.State(), owner, "onResume", true, 505, false, 1_000L
        )
        val firstChange = TikTokRoomIdentityReducer.reduce(
            opened.state, owner, "onRoomChanged", true, 505, true, 2_000L
        )
        val duplicate = TikTokRoomIdentityReducer.reduce(
            firstChange.state, owner, "startRoom", true, 505, true, 2_500L
        )
        assertEquals(2L, firstChange.state.epoch)
        assertEquals(2L, duplicate.state.epoch)
        assertFalse(duplicate.roomChanged)
    }

    
    @Test fun transientPauseIsDebouncedButExplicitRoomEndIsImmediate() {
        assertEquals(800L, TikTokRoomIdentityReducer.hideEventDelayMs("onPause"))
        assertEquals(0L, TikTokRoomIdentityReducer.hideEventDelayMs("endRoom"))
        assertEquals(0L, TikTokRoomIdentityReducer.hideEventDelayMs("onConceal"))
    }
}
