package io.github.livetrans.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Turns TikTok LivePlayFragment lifecycle callbacks into room epochs.
 *
 * Activity callbacks are ignored. On this TikTok build, LiveRoomFragment#onResume is the
 * observable entry signal for the visible room; its endRoom callback may close that session.
 * LivePlayFragment remains authoritative for stable room identity changes.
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

    /**
     * Fragment identity and ordinary lifecycle visibility are not room identity.
     * Only explicit room-entry signals create a new epoch; endRoom is the only
     * lifecycle callback authoritative enough to end the current room.
     */
    fun hideEventDelayMs(method: String): Long = 0L

    fun reduce(
        state: State,
        owner: String,
        method: String,
        active: Boolean,
        instanceId: Int,
        forceNewRoom: Boolean,
        now: Long,
        stableRoomIdentityChanged: Boolean = false,
    ): Decision {
        val isLivePlayFragment = owner == LIVE_PLAY_FRAGMENT
        // This TikTok build resumes the visible room through LiveRoomFragment; LivePlayFragment
        // is observed during construction/diagnostics but does not receive the visible resume.
        // Accept only the container's onResume as an entry signal, never its pause as room exit.
        val isLiveRoomContainerEntry =
            owner == LIVE_ROOM_FRAGMENT && method == "onResume" && active
        val isLiveRoomContainerExit =
            owner == LIVE_ROOM_FRAGMENT && method == "endRoom" && !active
        if ((!isLivePlayFragment && !isLiveRoomContainerEntry && !isLiveRoomContainerExit) ||
            instanceId == 0) {
            return Decision(state, false, false, "non-authoritative-source")
        }

        if (active) {
            val forceAccepted = stableRoomIdentityChanged || (forceNewRoom && (
                state.lastForceAt <= 0L ||
                    now - state.lastForceAt > FORCE_EVENT_DEDUP_MS ||
                    state.activeInstanceId != instanceId
                ))
            val nextEpoch = if (forceAccepted) state.epoch + 1L else state.epoch
            val reason = when {
                forceAccepted -> "explicit-room-change"
                state.active && state.activeInstanceId != instanceId -> "fragment-handoff-same-room"
                !state.active && state.lastInstanceId != 0 -> "resume-after-lifecycle-hide"
                state.active && state.activeInstanceId == instanceId -> "same-fragment"
                else -> "first-live-fragment"
            }
            return Decision(
                state.copy(
                    epoch = nextEpoch,
                    activeInstanceId = instanceId,
                    lastInstanceId = instanceId,
                    active = true,
                    lastForceAt = if (forceAccepted) now else state.lastForceAt,
                ),
                true,
                forceAccepted,
                reason,
            )
        }

        // onPause/onConceal describe visibility, not a confirmed room exit.
        if (method != "endRoom") {
            return Decision(state, false, false, "ignored-nonterminal-hide")
        }
        if (!state.active || state.activeInstanceId != instanceId) {
            return Decision(state, false, false, "stale-hidden-instance")
        }
        return Decision(
            state.copy(activeInstanceId = 0, lastInstanceId = instanceId, active = false),
            true,
            false,
            "explicit-room-ended",
        )
    }

    private const val LIVE_PLAY_FRAGMENT =
        "com.bytedance.android.livesdk.chatroom.ui.LivePlayFragment"
    private const val LIVE_ROOM_FRAGMENT =
        "com.bytedance.android.livesdk.LiveRoomFragment"
    private const val FORCE_EVENT_DEDUP_MS = 1_200L
}

/** Validates TikTok lifecycle hook events and forwards room identity to the session controller. */
class TikTokRoomEventReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION) return
        if (!HookBroadcastSecurity.isTikTokSender(this)) {
            Log.w(TAG, "Rejected TikTok lifecycle broadcast: sender package mismatch")
            DiagnosticLogger.info(context, "TikTokRoomEvent",
                "Rejected Hook broadcast action=" + intent.action + " reason=sender-package-mismatch")
            return
        }
        val owner = intent.getStringExtra("owner").orEmpty()
        val method = intent.getStringExtra("method").orEmpty()
        val type = intent.getStringExtra("type").orEmpty()
        DiagnosticLogger.info(context, "TikTokRoomEvent",
            "Received Hook broadcast type=" + type + " owner=" + owner + " method=" + method +
                " instance=" + intent.getIntExtra("instance_id", 0) +
                " stableRoomId=" + intent.getStringExtra("stable_room_id").orEmpty() +
                " forceNewRoom=" + intent.getBooleanExtra("force_new_room", false))

        if (type == "TIKTOK_PROBE_STATUS") {
            val instanceId = intent.getIntExtra("instance_id", 0)
            val signal = intent.getStringExtra("room_signal").orEmpty().take(1800)
            val allowedPackage = owner.startsWith("com.ss.android.ugc.aweme.") ||
                owner.startsWith("com.bytedance.android.")
            if (allowedPackage) {
                DiagnosticLogger.info(context, "TikTokVideoProbe",
                    "PROBE_STATUS owner=$owner method=$method instance=$instanceId signal=$signal")
            } else {
                DiagnosticLogger.info(context, "TikTokVideoProbe",
                    "Dropped probe status owner=$owner method=$method reason=unexpected-package")
            }
            return
        }

        if (type == "TIKTOK_PAGE_DIAGNOSTIC") {
            val owner = intent.getStringExtra("owner").orEmpty()
            val method = intent.getStringExtra("method").orEmpty()
            val instanceId = intent.getIntExtra("instance_id", 0)
            val signal = intent.getStringExtra("room_signal").orEmpty().take(1800)
            val allowedPackage = owner.startsWith("com.ss.android.ugc.aweme.") ||
                owner.startsWith("com.bytedance.android.")
            val pageClass = owner.contains("Feed", ignoreCase = true) ||
                owner.contains("Video", ignoreCase = true) ||
                owner.contains("Player", ignoreCase = true) ||
                owner.contains("Live", ignoreCase = true)
            if (allowedPackage && pageClass) {
                DiagnosticLogger.info(context, "TikTokPageProbe",
                    "owner=$owner method=$method instance=$instanceId signal=$signal")
            } else {
                DiagnosticLogger.info(context, "TikTokPageProbe",
                    "Dropped page probe owner=$owner method=$method instance=$instanceId allowedPackage=$allowedPackage pageClass=$pageClass")
            }
            return
        }

        if (type == "TIKTOK_VIDEO_IDENTITY_CONFIRMED") {
            val confirmedAid = intent.getStringExtra("stable_room_id").orEmpty()
            val signal = intent.getStringExtra("room_signal").orEmpty().take(1200)
            if (owner != "X.06Zs" || method != "feedVideoIdentityConfirmed" ||
                !confirmedAid.matches(Regex("[0-9]{5,32}"))) {
                DiagnosticLogger.info(context, "MediaIdentity",
                    "Rejected confirmed feed identity owner=$owner method=$method aid=$confirmedAid")
                return
            }
            val prefs = context.getSharedPreferences("media_identity", Context.MODE_PRIVATE)
            if (prefs.getBoolean(PREF_HOOK_ACTIVE, false)) {
                DiagnosticLogger.info(context, "MediaIdentity",
                    "Ignored confirmed feed identity during active LIVE room aid=$confirmedAid")
                return
            }
            DiagnosticLogger.info(context, "MediaIdentity",
                "Accepted confirmed feed video identity aid=$confirmedAid signal=$signal")
            if (SubtitleForegroundService.running) {
                val service = Intent(context, SubtitleForegroundService::class.java)
                    .setAction(SubtitleForegroundService.ACTION_HOOK_MEDIA_CHANGED)
                    .putExtra(EXTRA_PACKAGE_NAME, TIKTOK_PACKAGE)
                    .putExtra(EXTRA_ROOM_ID, "video-$confirmedAid")
                    .putExtra(EXTRA_ACTIVE, true)
                runCatching { context.startService(service) }
                    .onFailure { DiagnosticLogger.error(context, "MediaIdentity",
                        "Unable to dispatch confirmed feed identity aid=$confirmedAid error=" +
                            it.javaClass.simpleName) }
            }
            return
        }

        if (type == "TIKTOK_LIVE_PREVIEW_IDENTITY_CONFIRMED") {
            val previewAid = intent.getStringExtra("stable_room_id").orEmpty()
            val signal = intent.getStringExtra("room_signal").orEmpty().take(1200)
            if (owner != "com.ss.android.ugc.aweme.feed.model.Aweme" ||
                method != "livePreviewIdentityConfirmed" ||
                !previewAid.matches(Regex("[0-9]{5,32}"))) {
                DiagnosticLogger.info(context, "MediaIdentity",
                    "Rejected inline LIVE preview identity owner=$owner method=$method aid=$previewAid")
                return
            }
            val prefs = context.getSharedPreferences("media_identity", Context.MODE_PRIVATE)
            if (prefs.getBoolean(PREF_HOOK_ACTIVE, false)) {
                DiagnosticLogger.info(context, "MediaIdentity",
                    "Ignored inline LIVE preview while actual LIVE room is active aid=$previewAid")
                return
            }
            DiagnosticLogger.info(context, "MediaIdentity",
                "Accepted inline LIVE preview identity aid=$previewAid signal=$signal")
            if (SubtitleForegroundService.running) {
                val service = Intent(context, SubtitleForegroundService::class.java)
                    .setAction(SubtitleForegroundService.ACTION_HOOK_MEDIA_CHANGED)
                    .putExtra(EXTRA_PACKAGE_NAME, TIKTOK_PACKAGE)
                    .putExtra(EXTRA_ROOM_ID, "preview-$previewAid")
                    .putExtra(EXTRA_ACTIVE, true)
                runCatching { context.startService(service) }
                    .onFailure { DiagnosticLogger.error(context, "MediaIdentity",
                        "Unable to dispatch inline LIVE preview identity aid=$previewAid error=" +
                            it.javaClass.simpleName) }
            }
            return
        }

        if (type == "TIKTOK_VIDEO_DIAGNOSTIC") {
            val instanceId = intent.getIntExtra("instance_id", 0)
            val rawSignal = intent.getStringExtra("room_signal").orEmpty()
            // Preview-owner inventory is deliberately bounded at the Hook to 5.6 KB.
            // Preserve the complete snapshot here; the old 1.8 KB receiver cap truncated
            // LiveData payloads and hid the fields needed to identify preview-only state.
            val signalLimit = if (method == "inlineLivePreviewObject") 6000 else 1800
            val signal = rawSignal.take(signalLimit)
            val allowedPackage = owner.startsWith("com.ss.android.ugc.aweme.") ||
                owner.startsWith("com.bytedance.android.") ||
                (owner == "X.06Zs" &&
                    method in setOf("fullFeedPageStateIdentity", "feedPageStateResolve",
                        "feedVideoCandidate", "livePreviewPageCandidate")) ||
                (owner == "com.ss.android.ugc.aweme.main.MainActivity" &&
                    method in setOf("abilityInventory", "pagerSelectionCallback"))
            if (allowedPackage) {
                DiagnosticLogger.info(context, "TikTokVideoProbe",
                    "owner=$owner method=$method instance=$instanceId signalChars=${rawSignal.length} signal=$signal")
            } else {
                DiagnosticLogger.info(context, "TikTokVideoProbe",
                    "Dropped video probe owner=$owner method=$method instance=$instanceId reason=unexpected-package")
            }
            return
        }

        // Callback inventory is diagnostic-only, but getRoomId is a verified stable identity
        // source. Validate it against the app process's persisted active Fragment instance.
        if (type == "LIVE_FRAGMENT_DIAGNOSTIC") {
            if (owner !in ALLOWED_OWNERS) {
                Log.w(TAG, "Ignored diagnostic hook from owner=$owner")
                return
            }
            val instanceId = intent.getIntExtra("instance_id", 0)
            val signal = intent.getStringExtra("room_signal").orEmpty().take(1800)
            val getterRoomId = intent.getStringExtra("stable_room_id").orEmpty()
            DiagnosticLogger.info(context, "TikTokRoomProbe",
                "owner=$owner method=$method instance=$instanceId signal=$signal")
            val roomIdReadAfterCallback = signal.contains("roomIdReadAfterCallback=true")
            if (owner == LIVE_PLAY_FRAGMENT &&
                (isStableRoomIdGetter(method) || roomIdReadAfterCallback) &&
                instanceId != 0 && getterRoomId.isNotBlank()) {
                val prefs = context.getSharedPreferences("media_identity", Context.MODE_PRIVATE)
                val active = prefs.getBoolean(PREF_HOOK_ACTIVE, false)
                val activeInstance = prefs.getInt(PREF_HOOK_ACTIVE_INSTANCE, 0)
                val activeOwner = prefs.getString(PREF_HOOK_ACTIVE_OWNER, "").orEmpty()
                val belongsToActiveRoom = active &&
                    (instanceId == activeInstance || activeOwner == LIVE_ROOM_FRAGMENT)
                if (!belongsToActiveRoom) {
                    DiagnosticLogger.info(context, "TikTokRoomEvent",
                        "Ignored roomId getter instance=$instanceId roomId=$getterRoomId " +
                            "active=$active activeInstance=$activeInstance activeOwner=$activeOwner reason=inactive-fragment")
                    return
                }
                val previousRoomId = prefs.getString(PREF_HOOK_STABLE_ROOM_ID, "").orEmpty()
                if (previousRoomId.isBlank()) {
                    prefs.edit().putString(PREF_HOOK_STABLE_ROOM_ID, getterRoomId).apply()
                    DiagnosticLogger.info(context, "TikTokRoomEvent",
                        "Initialized stable room identity=$getterRoomId instance=$instanceId")
                    return
                }
                if (previousRoomId == getterRoomId) return

                prefs.edit().putString(PREF_HOOK_STABLE_ROOM_ID, getterRoomId).apply()
                DiagnosticLogger.info(context, "TikTokRoomEvent",
                    "Confirmed stable room identity change $previousRoomId -> $getterRoomId " +
                        "instance=$instanceId activeInstance=$activeInstance")
                // The nested playback Fragment supplies the changed room ID, but the
                // outer LiveRoomFragment owns the active session and its endRoom callback.
                // Preserve that container instance when advancing the room epoch.
                val roomChange = Intent(intent)
                    .putExtra("owner", LIVE_ROOM_FRAGMENT)
                    .putExtra("method", "onResume")
                    .putExtra("instance_id", activeInstance)
                    .putExtra("type", "LIVE_FRAGMENT_VISIBLE")
                    .putExtra("force_new_room", true)
                    .putExtra("room_identity_changed", true)
                    .putExtra("room_signal", signal + ";identitySource=LivePlayFragment#" + method)
                processValidatedEvent(context, roomChange)
            }
            return
        }

        val dynamicRoomCallback = owner == LIVE_PLAY_FRAGMENT && isDynamicRoomCallback(method)
        val stableRoomIdGetter = owner == LIVE_PLAY_FRAGMENT && isStableRoomIdGetter(method)
        if (owner !in ALLOWED_OWNERS ||
            (method !in ALLOWED_METHODS && !dynamicRoomCallback && !stableRoomIdGetter)) {
            Log.w(TAG, "Ignored lifecycle hook owner=$owner method=$method")
            return
        }
        val active = when (type) {
            "LIVE_FRAGMENT_VISIBLE" -> true
            "LIVE_FRAGMENT_HIDDEN" -> false
            else -> return
        }

        processValidatedEvent(context, intent)
    }

    private fun processValidatedEvent(context: Context, intent: Intent) {
        val owner = intent.getStringExtra("owner").orEmpty()
        val method = intent.getStringExtra("method").orEmpty()
        val type = intent.getStringExtra("type").orEmpty()
        val active = type == "LIVE_FRAGMENT_VISIBLE"

        val prefs = context.getSharedPreferences("media_identity", Context.MODE_PRIVATE)
        val now = intent.getLongExtra("time", System.currentTimeMillis())
        val instanceId = intent.getIntExtra("instance_id", 0)
        val stableRoomId = intent.getStringExtra("stable_room_id").orEmpty()
        if (active && owner == LIVE_PLAY_FRAGMENT && stableRoomId.isNotBlank()) {
            val knownRoomId = prefs.getString(PREF_HOOK_STABLE_ROOM_ID, "").orEmpty()
            when {
                knownRoomId.isBlank() -> {
                    prefs.edit().putString(PREF_HOOK_STABLE_ROOM_ID, stableRoomId).apply()
                    DiagnosticLogger.info(context, "TikTokRoomEvent",
                        "Initialized stable room identity=$stableRoomId from $method instance=$instanceId")
                }
                knownRoomId != stableRoomId -> {
                    intent.putExtra("force_new_room", true)
                    intent.putExtra("room_identity_changed", true)
                    DiagnosticLogger.info(context, "TikTokRoomEvent",
                        "Detected stable room identity change from callback $method: " +
                            "$knownRoomId -> $stableRoomId instance=$instanceId")
                }
            }
        }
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
            stableRoomIdentityChanged = intent.getBooleanExtra("room_identity_changed", false),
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
            .apply {
                if (owner == LIVE_ROOM_FRAGMENT ||
                    (owner == LIVE_PLAY_FRAGMENT && method == "onResume")) {
                    putString(PREF_HOOK_ACTIVE_OWNER, if (active) owner else "")
                }
                if (active && owner in setOf(LIVE_PLAY_FRAGMENT, LIVE_ROOM_FRAGMENT) &&
                    stableRoomId.isNotBlank()) {
                    putString(PREF_HOOK_STABLE_ROOM_ID, stableRoomId)
                }
            }
            .putLong(PREF_HOOK_EVENT_TIME, now)
            .apply()

        val roomSignal = intent.getStringExtra("room_signal").orEmpty().take(1800)
        DiagnosticLogger.info(context, "TikTokRoomEvent",
            "type=$type owner=$owner method=$method active=$active " +
                "forceNewRoom=${intent.getBooleanExtra("force_new_room", false)} " +
                "decision=${decision.reason} roomChanged=${decision.roomChanged} " +
                "room=$roomId instance=$instanceId activeInstance=${next.activeInstanceId} " +
                "roomSignal=$roomSignal")
        Log.i(TAG, "TikTok LIVE event owner=$owner method=$method decision=${decision.reason} room=$roomId")

        // Fragment resume/handoff callbacks often repeat while the same LIVE room remains
        // active. Persist their state, but do not send a media-change command unless the room
        // epoch changed or LIVE active/inactive state actually crossed a boundary.
        val mediaBoundaryChanged = decision.roomChanged || previous.active != next.active
        if (!mediaBoundaryChanged) {
            DiagnosticLogger.info(context, "TikTokRoomEvent",
                "Suppressed redundant media command reason=${decision.reason} room=$roomId " +
                    "active=${next.active} instance=$instanceId")
            return
        }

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

    private fun isDynamicRoomCallback(method: String): Boolean {
        val name = method.lowercase()
        return name.contains("room") && listOf(
            "enter", "start", "change", "switch", "replace", "join", "create", "load"
        ).any(name::contains)
    }

    private fun isStableRoomIdGetter(method: String): Boolean =
        method == "getRoomId" || method == "getLiveRoomId" ||
            method == "get_room_id" || method == "getLive_room_id"

    companion object {
        private const val TAG = "LiveTransRoomEvent"
        private const val ACTION = "io.github.livetrans.app.action.TIKTOK_ROOM_EVENT"
        private const val LIVE_PLAY_FRAGMENT =
            "com.bytedance.android.livesdk.chatroom.ui.LivePlayFragment"
        private const val LIVE_ROOM_FRAGMENT = "com.bytedance.android.livesdk.LiveRoomFragment"
        private const val PREF_HOOK_ACTIVE_OWNER = "hookActiveFragmentOwner"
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
        private const val PREF_HOOK_STABLE_ROOM_ID = "hookStableRoomIdentity"
        private val ALLOWED_OWNERS = setOf(
            "com.ss.android.ugc.aweme.live.LivePlayActivity",
            LIVE_PLAY_FRAGMENT,
            "com.bytedance.android.livesdk.LiveRoomFragment",
        )
        private val ALLOWED_METHODS = setOf(
            "activityResume", "activityPause", "onResume", "onPause", "onReveal", "onConceal",
            "startRoom", "endRoom", "enterRoom", "onRoomEnter", "onRoomStart", "onRoomChanged",
        )
    }
}
