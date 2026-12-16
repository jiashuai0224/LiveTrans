package io.github.livetrans.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log

/**
 * Turns TikTok LivePlayFragment lifecycle callbacks into room epochs.
 *
 * Activity and LiveRoomFragment callbacks are deliberately ignored: they describe the
 * containing screen/container and can arrive late or overlap during ViewPager transitions.
 * Only the actual LivePlayFragment instance is allowed to own the active LIVE session.
 */
internal object TikTokRoomIdentityReducer {
    data class State(
        val epoch: Long = 1L,
        val activeInstanceId: Int = 0,
        val lastInstanceId: Int = 0,
        val active: Boolean = false,
        val lastForceAt: Long = 0L,
    )

    data class Decision(
        val state: State,
        val accepted: Boolean,
        val roomChanged: Boolean,
        val reason: String,
    )

    fun hideEventDelayMs(method: String): Long =
        if (method == "onPause") LIFECYCLE_PAUSE_DEBOUNCE_MS else 0L

    fun reduce(
        state: State,
        owner: String,
        method: String,
        active: Boolean,
        instanceId: Int,
        forceNewRoom: Boolean,
        now: Long,
    ): Decision {
        if (owner != LIVE_PLAY_FRAGMENT || instanceId == 0) {
            return Decision(state, false, false, "non-authoritative-source")
        }

        if (active) {
            val instanceChanged = state.active && state.activeInstanceId != instanceId
            val resumedAfterLeave = !state.active && state.lastInstanceId != 0
            val forceAccepted = forceNewRoom &&
                (state.lastForceAt <= 0L || now - state.lastForceAt > FORCE_EVENT_DEDUP_MS) &&
                !instanceChanged && !resumedAfterLeave

            val changed = instanceChanged || resumedAfterLeave || forceAccepted
            val nextEpoch = if (changed) state.epoch + 1L else state.epoch
            val nextForceAt = when {
                forceAccepted -> now
                instanceChanged || resumedAfterLeave -> now
                else -> state.lastForceAt
            }
            val reason = when {
                instanceChanged -> "fragment-instance-handoff"
                resumedAfterLeave -> "fragment-resumed-after-leave"
                forceAccepted -> "explicit-room-change"
                state.active && state.activeInstanceId == instanceId -> "same-fragment"
                else -> "first-live-fragment"
            }
            return Decision(
                state.copy(
                    epoch = nextEpoch,
                    activeInstanceId = instanceId,
                    lastInstanceId = instanceId,
                    active = true,
                    lastForceAt = nextForceAt,
                ),
                true,
                changed,
                reason,
            )
        }

        // A delayed onPause/onConceal from a previous page must never stop the new room.
        if (!state.active || state.activeInstanceId != instanceId) {
            return Decision(state, false, false, "stale-hidden-instance")
        }
        return Decision(
            state.copy(activeInstanceId = 0, lastInstanceId = instanceId, active = false),
            true,
            false,
            "active-fragment-hidden",
        )
    }

    private const val LIVE_PLAY_FRAGMENT =
        "com.bytedance.android.livesdk.chatroom.ui.LivePlayFragment"
    private const val FORCE_EVENT_DEDUP_MS = 1_200L
    private const val LIFECYCLE_PAUSE_DEBOUNCE_MS = 800L
}

/** Validates TikTok lifecycle hook events and forwards room identity to the session controller. */
class TikTokRoomEventReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION) return
        if (!HookBroadcastSecurity.isTikTokSender(this)) {
            Log.w(TAG, "Rejected TikTok lifecycle broadcast: sender package mismatch")
            return
        }
        val owner = intent.getStringExtra("owner").orEmpty()
        val method = intent.getStringExtra("method").orEmpty()
        val type = intent.getStringExtra("type").orEmpty()
        if (owner !in ALLOWED_OWNERS || method !in ALLOWED_METHODS) {
            Log.w(TAG, "Ignored lifecycle hook owner=$owner method=$method")
            return
        }
        val active = when (type) {
            "LIVE_FRAGMENT_VISIBLE" -> true
            "LIVE_FRAGMENT_HIDDEN" -> false
            else -> return
        }

        if (active && owner == LIVE_PLAY_FRAGMENT && intent.getIntExtra("instance_id", 0) != 0) {
            cancelPendingPause(context, "new visible LIVE fragment event")
        } else if (!active) {
            val delayMs = TikTokRoomIdentityReducer.hideEventDelayMs(method)
            if (delayMs > 0L && owner == LIVE_PLAY_FRAGMENT) {
                deferPause(context, Intent(intent), delayMs)
                return
            }
        }
        processValidatedEvent(context, intent)
    }

    private fun deferPause(context: Context, intent: Intent, delayMs: Long) {
        pendingPause?.let(mainHandler::removeCallbacks)
        val appContext = context.applicationContext
        val task = object : Runnable {
            override fun run() {
                if (pendingPause !== this) return
                pendingPause = null
                DiagnosticLogger.info(appContext, "TikTokRoomEvent",
                    "Lifecycle onPause debounce expired after ${delayMs}ms; confirming LIVE leave")
                processValidatedEvent(appContext, intent)
            }
        }
        pendingPause = task
        mainHandler.postDelayed(task, delayMs)
        DiagnosticLogger.info(context, "TikTokRoomEvent",
            "Deferred LIVE onPause for ${delayMs}ms to allow Fragment handoff; instance=${intent.getIntExtra("instance_id", 0)}")
    }

    private fun cancelPendingPause(context: Context, reason: String) {
        val task = pendingPause ?: return
        mainHandler.removeCallbacks(task)
        pendingPause = null
        DiagnosticLogger.info(context, "TikTokRoomEvent",
            "Cancelled pending LIVE onPause because of $reason")
    }

    private fun processValidatedEvent(context: Context, intent: Intent) {
        val owner = intent.getStringExtra("owner").orEmpty()
        val method = intent.getStringExtra("method").orEmpty()
        val type = intent.getStringExtra("type").orEmpty()
        val active = type == "LIVE_FRAGMENT_VISIBLE"

        val prefs = context.getSharedPreferences("media_identity", Context.MODE_PRIVATE)
        val now = intent.getLongExtra("time", System.currentTimeMillis())
        val instanceId = intent.getIntExtra("instance_id", 0)
        val previous = TikTokRoomIdentityReducer.State(
            epoch = prefs.getLong(PREF_HOOK_ROOM_EPOCH, 1L).coerceAtLeast(1L),
            activeInstanceId = prefs.getInt(PREF_HOOK_ACTIVE_INSTANCE, 0),
            lastInstanceId = prefs.getInt(PREF_HOOK_LAST_INSTANCE, 0),
            active = prefs.getBoolean(PREF_HOOK_ACTIVE, false),
            lastForceAt = prefs.getLong(PREF_HOOK_FORCE_TIME, 0L),
        )
        val decision = TikTokRoomIdentityReducer.reduce(
            state = previous,
            owner = owner,
            method = method,
            active = active,
            instanceId = instanceId,
            forceNewRoom = intent.getBooleanExtra("force_new_room", false),
            now = now,
        )
        if (!decision.accepted) {
            DiagnosticLogger.info(context, "TikTokRoomEvent",
                "Ignored lifecycle event owner=$owner method=$method active=$active " +
                    "instance=$instanceId reason=${decision.reason} " +
                    "currentInstance=${previous.activeInstanceId} room=room-${previous.epoch}")
            return
        }

        val next = decision.state
        val roomId = "room-${next.epoch}"
        prefs.edit()
            .putLong(PREF_HOOK_ROOM_EPOCH, next.epoch)
            .putInt(PREF_HOOK_ACTIVE_INSTANCE, next.activeInstanceId)
            .putInt(PREF_HOOK_LAST_INSTANCE, next.lastInstanceId)
            .putLong(PREF_HOOK_FORCE_TIME, next.lastForceAt)
            .putBoolean(PREF_HOOK_ACTIVE, next.active)
            .putString(PREF_HOOK_ROOM_ID, roomId)
            .putLong(PREF_HOOK_EVENT_TIME, now)
            .apply()

        DiagnosticLogger.info(context, "TikTokRoomEvent",
            "type=$type owner=$owner method=$method active=$active " +
                "decision=${decision.reason} roomChanged=${decision.roomChanged} " +
                "room=$roomId instance=$instanceId activeInstance=${next.activeInstanceId}")
        Log.i(TAG, "TikTok LIVE event owner=$owner method=$method decision=${decision.reason} room=$roomId")

        // Persist the identity even if LiveTrans is not running. The service reads it on startup.
        if (!SubtitleForegroundService.running) {
            Log.i(TAG, "Persisted TikTok LIVE state; service is not running")
            return
        }
        val service = Intent(context, SubtitleForegroundService::class.java)
            .setAction(SubtitleForegroundService.ACTION_HOOK_MEDIA_CHANGED)
            .putExtra(EXTRA_PACKAGE_NAME, TIKTOK_PACKAGE)
            .putExtra(EXTRA_ROOM_ID, roomId)
            .putExtra(EXTRA_ACTIVE, next.active)
        runCatching { context.startService(service) }
    }

    companion object {
        private const val TAG = "LiveTransRoomEvent"
        private const val ACTION = "io.github.livetrans.app.action.TIKTOK_ROOM_EVENT"
        private const val LIVE_PLAY_FRAGMENT =
            "com.bytedance.android.livesdk.chatroom.ui.LivePlayFragment"
        private const val TIKTOK_PACKAGE = "com.zhiliaoapp.musically"
        const val EXTRA_PACKAGE_NAME = "hook_package_name"
        const val EXTRA_ROOM_ID = "hook_room_id"
        const val EXTRA_ACTIVE = "hook_media_active"
        private const val PREF_HOOK_ACTIVE = "hookLiveActive"
        private const val PREF_HOOK_ROOM_ID = "hookRoomId"
        private const val PREF_HOOK_ROOM_EPOCH = "hookRoomEpoch"
        private const val PREF_HOOK_ACTIVE_INSTANCE = "hookActiveFragmentInstance"
        private const val PREF_HOOK_LAST_INSTANCE = "hookLastFragmentInstance"
        private const val PREF_HOOK_FORCE_TIME = "hookLastForceAt"
        private const val PREF_HOOK_EVENT_TIME = "hookLiveEventAt"
        private val ALLOWED_OWNERS = setOf(
            "com.ss.android.ugc.aweme.live.LivePlayActivity",
            LIVE_PLAY_FRAGMENT,
            "com.bytedance.android.livesdk.LiveRoomFragment",
        )
        private val ALLOWED_METHODS = setOf(
            "activityResume", "activityPause", "onResume", "onPause", "onReveal", "onConceal",
            "startRoom", "endRoom", "enterRoom", "onRoomEnter", "onRoomStart", "onRoomChanged",
        )
        private val mainHandler = Handler(Looper.getMainLooper())
        private var pendingPause: Runnable? = null
    }
}
