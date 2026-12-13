package io.github.livetrans.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/** Validates TikTok lifecycle hook events and forwards room identity to the new session controller. */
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

        val prefs = context.getSharedPreferences("media_identity", Context.MODE_PRIVATE)
        val now = intent.getLongExtra("time", System.currentTimeMillis())
        val forceNewRoom = active && intent.getBooleanExtra("force_new_room", false)
        val instanceId = intent.getIntExtra("instance_id", 0)
        val roomSignal = intent.getStringExtra("room_signal").orEmpty().take(1800)
        var epoch = prefs.getLong(PREF_HOOK_ROOM_EPOCH, 0L)
        val lastForcedAt = prefs.getLong(PREF_HOOK_FORCE_TIME, 0L)
        val wasActive = prefs.getBoolean(PREF_HOOK_ACTIVE, false)
        if (epoch == 0L) epoch = 1L

        // Debounce duplicate lifecycle callbacks from one room transition using a leading-edge
        // timestamp. Do not move the timestamp for rejected duplicates: doing so creates a
        // sliding debounce window that can suppress every subsequent room switch.
        val acceptForceNewRoom = forceNewRoom &&
            (!wasActive || lastForcedAt <= 0L || now - lastForcedAt > FORCE_EVENT_DEDUP_MS)
        if (acceptForceNewRoom) epoch += 1L
        val roomId = "room-$epoch"
        prefs.edit()
            .putLong(PREF_HOOK_ROOM_EPOCH, epoch)
            .putLong(PREF_HOOK_FORCE_TIME, if (acceptForceNewRoom) now else lastForcedAt)
            .putBoolean(PREF_HOOK_ACTIVE, active)
            .putString(PREF_HOOK_ROOM_ID, roomId)
            .putLong(PREF_HOOK_EVENT_TIME, now)
            .apply()

        // Persist state even if LiveTrans is not running. The service reads it when started later.
        val decision = when {
            acceptForceNewRoom -> "new-room"
            forceNewRoom -> "duplicate-force-event"
            !active -> "room-left"
            else -> "same-room"
        }
        DiagnosticLogger.info(context, "TikTokRoomEvent",
            "type=$type owner=$owner method=$method active=$active wasActive=$wasActive " +
                "force=$forceNewRoom accepted=$acceptForceNewRoom decision=$decision room=$roomId " +
                "instance=$instanceId signal=$roomSignal")
        Log.i(TAG, "TikTok lifecycle event type=$type owner=$owner method=$method force=$forceNewRoom accepted=$acceptForceNewRoom room=$roomId")
        if (!SubtitleForegroundService.running) {
            Log.i(TAG, "Persisted TikTok lifecycle state; service is not running")
            return
        }
        val service = Intent(context, SubtitleForegroundService::class.java)
            .setAction(SubtitleForegroundService.ACTION_HOOK_MEDIA_CHANGED)
            .putExtra(EXTRA_PACKAGE_NAME, TIKTOK_PACKAGE)
            .putExtra(EXTRA_ROOM_ID, roomId)
            .putExtra(EXTRA_ACTIVE, active)
        runCatching { context.startService(service) }
    }

    companion object {
        private const val TAG = "LiveTransRoomEvent"
        private const val ACTION = "io.github.livetrans.app.action.TIKTOK_ROOM_EVENT"
        const val EXTRA_PACKAGE_NAME = "hook_package_name"
        const val EXTRA_ROOM_ID = "hook_room_id"
        const val EXTRA_ACTIVE = "hook_media_active"
        private const val TIKTOK_PACKAGE = "com.zhiliaoapp.musically"
        private const val PREF_HOOK_ACTIVE = "hookLiveActive"
        private const val PREF_HOOK_ROOM_ID = "hookRoomId"
        private const val PREF_HOOK_ROOM_EPOCH = "hookRoomEpoch"
        private const val PREF_HOOK_FORCE_TIME = "hookLastForceAt"
        private const val PREF_HOOK_EVENT_TIME = "hookLiveEventAt"
        private const val FORCE_EVENT_DEDUP_MS = 600L
        private val ALLOWED_OWNERS = setOf(
            "com.ss.android.ugc.aweme.live.LivePlayActivity",
            "com.bytedance.android.livesdk.chatroom.ui.LivePlayFragment",
            "com.bytedance.android.livesdk.LiveRoomFragment",
        )
        private val ALLOWED_METHODS = setOf(
            "activityResume", "activityPause", "onResume", "onPause", "onReveal", "onConceal",
            "startRoom", "endRoom", "enterRoom", "onRoomEnter", "onRoomStart", "onRoomChanged",
        )
    }
}
