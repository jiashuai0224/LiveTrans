package io.github.livetrans.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import io.github.livetrans.audiocapture.AudioSourceKind
import io.github.livetrans.audiocapture.CompositePcmAudioSource
import io.github.livetrans.audiocapture.HookAudioCaptureAdapter
import io.github.livetrans.audiocapture.HookPcmSocketServer
import io.github.livetrans.audiocapture.PcmAudioSource
import io.github.livetrans.audiocapture.PlaybackAudioCapture
import io.github.livetrans.audiocapture.PlaybackTranslationBridge
import io.github.livetrans.coordinator.GeminiTranscriptPairer
import io.github.livetrans.coordinator.SubtitleCoordinator
import io.github.livetrans.domain.CoordinatorEffect
import io.github.livetrans.domain.MediaKey
import io.github.livetrans.domain.SessionToken
import io.github.livetrans.engine.gemini.Gemini4LiveTranslationEngine
import io.github.livetrans.engine.gemini.GeminiLiveConfig
import io.github.livetrans.engine.gemini.GeminiLiveEvent
import io.github.livetrans.mediasession.LiveTranslationEngineFactory
import io.github.livetrans.mediasession.MediaSessionListener

class SubtitleForegroundService : Service() {
    private var projection: MediaProjection? = null
    private var bridge: PlaybackTranslationBridge? = null
    private var compositeSource: CompositePcmAudioSource? = null
    private var hookAudioSource: PcmAudioSource? = null
    private var hookMediaActive = false
    @Volatile private var lastHookAudioFrameAt = 0L
    @Volatile private var lastHookAudioTrackId = 0
    @Volatile private var lastAutoHookVideoTrackId = 0
    private var pendingHookTrackBoundary: Runnable? = null
    private var hookAutoMediaEpoch = 0L
    // Last non-empty TikTok MediaSession identity. A temporary null during LIVE transitions
    // must not erase this baseline; a different non-empty identity is a room-switch fallback
    // when TikTok's internal stable room ID is unavailable.
    private var lastTikTokMediaSessionIdentity: String? = null
    private var pairer: GeminiTranscriptPairer? = null
    private var monitor: MediaSessionIdentityMonitor? = null
    private var overlay: SubtitleOverlayController? = null
    private var listener: MediaSessionListener? = null
    // Serialize media-epoch changes with Gemini callbacks. Otherwise an old event can
    // capture a valid snapshot, lose the race to a room clear, then render that snapshot
    // after the new room has already become active.
    private val subtitleStateLock = Any()
    private var apiKey: String? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val mediaPrefs by lazy { getSharedPreferences("media_identity", MODE_PRIVATE) }
    private var lastMediaKey: MediaKey? = null
    private var runtimeStarted = false
    private val diagnosticHandler = Handler(Looper.getMainLooper())
    private val diagnosticHeartbeat = object : Runnable {
        override fun run() {
            if (!runtimeStarted) return
            val session = bridge?.activeSession()
            val playbackAt = compositeSource?.latestCaptureTimestampMs() ?: 0L
            val hookAt = hookAudioSource?.latestCaptureTimestampMs() ?: 0L
            val hookAge = if (lastHookAudioFrameAt > 0L) SystemClock.elapsedRealtime() - lastHookAudioFrameAt else -1L
            DiagnosticLogger.info(this@SubtitleForegroundService, "AudioHealth",
                "Heartbeat runtime=" + runtimeStarted + " sessionActive=" + (session != null) +
                    " media=" + (session?.mediaKey?.value ?: "none") + " hookMediaActive=" + hookMediaActive +
                    " playbackTimestamp=" + playbackAt + " hookTimestamp=" + hookAt +
                    " hookFrameAgeMs=" + hookAge + " selectedSource=" + (compositeSource?.selectedSourceKind()?.name ?: "unknown"))
            diagnosticHandler.postDelayed(this, 15_000L)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                DiagnosticLogger.info(this, "Service", "Stop action received")
                stopRuntime()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf(startId)
                return START_NOT_STICKY
            }
            ACTION_START -> {
                if (!runtimeStarted) startRuntime(intent)
                return START_STICKY
            }
            ACTION_HOOK_MEDIA_CHANGED -> {
                handleHookMediaEvent(intent)
                return START_STICKY
            }
            else -> return START_NOT_STICKY
        }
    }

    private fun startRuntime(intent: Intent) {
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
        @Suppress("DEPRECATION")
        val data = intent.getParcelableExtra<Intent>(EXTRA_PROJECTION_DATA)
        val key = intent.getStringExtra(EXTRA_API_KEY) ?: ApiKeyVault(this).read()
        if (data == null || key.isNullOrBlank()) {
            DiagnosticLogger.error(this, "Service", "Startup aborted; projection data or API key missing")
            stopSelf()
            return
        }
        apiKey = key
        DiagnosticLogger.info(this, "Service", "Runtime startup sdk=" + Build.VERSION.SDK_INT + " projectionDataPresent=true apiKeyPresent=true overlayAllowed=" + OverlayPermissionCompat.hasPermission(this))
        Log.i(TAG, "Runtime startup sdk=${Build.VERSION.SDK_INT} package=$packageName projectionResultCode=$resultCode projectionDataPresent=${data != null} apiKeyPresent=${!key.isNullOrBlank()} overlaySettings=${OverlayPermissionCompat.hasPermission(this)}")
        createNotificationChannel()
        startAsForeground()
        val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projection = runCatching { manager.getMediaProjection(resultCode, data) }.getOrNull()
        val mediaProjection = projection
        if (mediaProjection == null) {
            DiagnosticLogger.error(this, "MediaProjection", "getMediaProjection returned null")
            stopSelf()
            return
        }
        mediaProjection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                mainHandler.post { stopSelf() }
            }
        }, mainHandler)

        // Subtitle state is entirely in-memory; a fresh runtime starts empty.
        lastMediaKey = null
        lastTikTokMediaSessionIdentity = null
        mediaPrefs.edit().remove(PREF_LAST_MEDIA_KEY).apply()
        val hookReceiver = HookAudioCaptureAdapter()
        val hookSource: PcmAudioSource = runCatching {
            val tiktokUid = packageManager.getApplicationInfo(TIKTOK_PACKAGE, 0).uid
            HookPcmSocketServer(tiktokUid, hookReceiver, onAudioFrame = ::onTikTokAudioFrame, onDiagnostic = { message -> DiagnosticLogger.info(this, "HookPCM", message) })
        }.onFailure {
            Log.w(TAG, "TikTok package unavailable; Hook PCM socket disabled", it)
            DiagnosticLogger.error(this, "HookPCM", "Unable to resolve TikTok package UID; Hook PCM socket disabled. Check Android package visibility and TikTok installation.", it)
        }.getOrDefault(hookReceiver)
        val source = CompositePcmAudioSource(PlaybackAudioCapture(mediaProjection) { message ->
            DiagnosticLogger.info(this, "PlaybackPCM", message)
        }, hookSource)
        hookAudioSource = hookSource
        compositeSource = source
        bridge = PlaybackTranslationBridge(
            audioSource = source,
            engineFactory = LiveTranslationEngineFactory { Gemini4LiveTranslationEngine() },
            onCaptureError = { message, error ->
                Log.e(TAG, message, error)
                DiagnosticLogger.error(this, "AudioCapture", message, error)
            },
        )
        val activeBridge = bridge ?: return
        pairer = GeminiTranscriptPairer(SubtitleCoordinator()) {
            activeBridge.latestCaptureTimestampMs()
        }
        overlay = SubtitleOverlayController(this).also { controller ->
            if (OverlayPermissionCompat.hasPermission(this)) {
                runCatching { controller.show() }
                    .onSuccess { Log.i(TAG, "Subtitle overlay attached successfully") }
                    .onFailure { Log.e(TAG, "Subtitle overlay attach failed", it) }
            } else {
                Log.e(TAG, "Overlay permission missing while starting subtitle service; AppOps check also denied")
            }
        }
        listener = createSessionListener()
        val captureStartResult = runCatching { activeBridge.startCapture() }
        if (captureStartResult.isSuccess) {
            Log.i(TAG, "Audio capture sources started; waiting for media identity")
            DiagnosticLogger.info(this, "AudioCapture", "Capture sources started; waiting for media identity")
        } else {
            val error = captureStartResult.exceptionOrNull()
                ?: IllegalStateException("Audio capture startup failed without a cause")
            Log.e(TAG, "Unable to start audio capture sources; cleaning up service runtime", error)
            DiagnosticLogger.error(this, "AudioCapture", "Unable to start audio capture sources; runtime cleanup requested", error)
            // Do not leave the foreground service, MediaProjection, AudioRecord, or local socket
            // partially alive after a source fails to bind during startup.
            runCatching { stopRuntime() }
                .onFailure { cleanupError ->
                    error.addSuppressed(cleanupError)
                    DiagnosticLogger.error(this, "AudioCapture", "Runtime cleanup after capture startup failure also failed", cleanupError)
                }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        monitor = MediaSessionIdentityMonitor(this) { mediaKey ->
            val monitorNow = SystemClock.elapsedRealtime()
            val hookAgeAtIdentity = if (lastHookAudioFrameAt > 0L) monitorNow - lastHookAudioFrameAt else -1L
            DiagnosticLogger.info(this@SubtitleForegroundService, "MediaIdentity",
                "MediaSession callback media=" + (mediaKey?.value ?: "none") +
                    " previousTikTokIdentity=" + (lastTikTokMediaSessionIdentity ?: "none") +
                    " hookActive=" + hookMediaActive + " hookTrack=" + lastHookAudioTrackId +
                    " hookFrameAgeMs=" + hookAgeAtIdentity +
                    " playbackTimestamp=" + (compositeSource?.latestCaptureTimestampMs() ?: 0L) +
                    " hookTimestamp=" + (hookAudioSource?.latestCaptureTimestampMs() ?: 0L))
            val currentTikTokIdentity = mediaKey?.value?.takeIf { it.startsWith("$TIKTOK_PACKAGE:") }
            val previousTikTokIdentity = lastTikTokMediaSessionIdentity
            val tiktokRoomChanged = hookMediaActive && currentTikTokIdentity != null &&
                previousTikTokIdentity != null && previousTikTokIdentity != currentTikTokIdentity
            if (currentTikTokIdentity != null) {
                lastTikTokMediaSessionIdentity = currentTikTokIdentity
            } else if (mediaKey != null) {
                // A different app's active media session proves we left TikTok. A null identity
                // is only a transient controller gap and deliberately preserves the baseline.
                lastTikTokMediaSessionIdentity = null
            }
            if (tiktokRoomChanged) {
                val roomKey = MediaKey("hook:$TIKTOK_PACKAGE:media:${currentTikTokIdentity.hashCode()}")
                compositeSource?.selectSource(AudioSourceKind.ANDROID_PLAYBACK)
                overlay?.clear()
                DiagnosticLogger.info(this@SubtitleForegroundService, "MediaIdentity",
                    "TikTok LIVE room switch detected from MediaSession identity; previous=" +
                        previousTikTokIdentity + " current=" + currentTikTokIdentity +
                        " newRoomKey=" + roomKey.value + "; overlay cleared")
                activeBridge.stopMedia(listener)
                activeBridge.beginMedia(roomKey, GeminiLiveConfig(key), listener!!)
            } else {
            // A non-TikTok MediaSession proves playback has moved away from the LIVE app.
            // Clear a missed/stale LIVE hook state instead of letting it mask the new media.
            if (hookMediaActive && mediaKey != null &&
                !mediaKey.value.startsWith("$TIKTOK_PACKAGE:")
            ) {
                DiagnosticLogger.info(this, "MediaIdentity", "Leaving stale TikTok LIVE session for media=${mediaKey.value}")
                hookMediaActive = false
                activeBridge.stopMedia(listener)
            }
            if (!tiktokRoomChanged && !hookMediaActive) {
                val recentHookAudio = lastHookAudioFrameAt > 0L &&
                    SystemClock.elapsedRealtime() - lastHookAudioFrameAt <= AUTO_HOOK_IDLE_GAP_MS
                val isTikTokMedia = mediaKey?.value?.startsWith("$TIKTOK_PACKAGE:") == true
                when {
                    isTikTokMedia && recentHookAudio -> {
                        // When TikTok's AudioTrack Hook is actively delivering PCM, prefer that
                        // stream over Android Playback Capture. Some TikTok playback paths expose
                        // a MediaSession but do not allow Playback Capture to receive its audio.
                        // The previous unconditional Android-source selection silently masked
                        // the working Hook stream and left Gemini with no usable audio.
                        compositeSource?.selectSource(AudioSourceKind.LSPOSED_HOOK)
                        val currentKey = activeBridge.activeSession()?.mediaKey
                        if (currentKey != mediaKey) {
                            val token = activeBridge.beginMedia(mediaKey, GeminiLiveConfig(key), listener!!)
                            DiagnosticLogger.info(this@SubtitleForegroundService, "MediaIdentity",
                                "TikTok MediaSession detected with fresh Hook PCM; keeping LSPOSED_HOOK source and binding media identity key=${mediaKey.value} token=$token")
                        } else {
                            DiagnosticLogger.info(this@SubtitleForegroundService, "MediaIdentity",
                                "TikTok MediaSession refreshed; retaining active Hook PCM session key=${mediaKey.value}")
                        }
                    }
                    isTikTokMedia -> {
                        // No fresh Hook PCM is available: use Android Playback Capture as fallback.
                        compositeSource?.selectSource(AudioSourceKind.ANDROID_PLAYBACK)
                        Log.i(TAG, "TikTok media session detected; selecting Android playback PCM source: ${mediaKey.value}; hookTimestamp=${hookAudioSource?.latestCaptureTimestampMs()} playbackTimestamp=${compositeSource?.latestCaptureTimestampMs()}")
                        val token = activeBridge.beginMedia(mediaKey, GeminiLiveConfig(key), listener!!)
                        Log.i(TAG, "TikTok media session started token=$token")
                    }
                    mediaKey == null && recentHookAudio -> {
                        // A TikTok feed can play without publishing a MediaSession. Keep the
                        // session inferred from its authenticated AudioTrack PCM stream.
                        Log.d(TAG, "No Android MediaSession; retaining active TikTok Hook PCM session")
                    }
                    mediaKey == null -> {
                        activeBridge.stopMedia(listener)
                    }
                    else -> {
                        compositeSource?.selectSource(AudioSourceKind.ANDROID_PLAYBACK)
                        Log.i(TAG, "Starting Android playback translation session: ${mediaKey.value}; playbackTimestamp=${compositeSource?.latestCaptureTimestampMs()}")
                        val token = activeBridge.beginMedia(mediaKey, GeminiLiveConfig(key), listener!!)
                        Log.i(TAG, "Android playback media session started token=$token")
                    }
                }
            }
            }
        }
        try {
            monitor?.start()
            runtimeStarted = true
            running = true
            DiagnosticLogger.info(this, "Service", "Runtime started; 15-second health heartbeat enabled")
            diagnosticHandler.removeCallbacks(diagnosticHeartbeat)
            diagnosticHandler.post(diagnosticHeartbeat)
            // TikTok may already be playing while the service/socket is being initialized.
            // The first PCM callback can arrive before runtimeStarted; promote that recent stream now.
            if (!mediaPrefs.getBoolean(PREF_HOOK_ACTIVE, false)) {
                val recentHookFrame = lastHookAudioFrameAt
                if (recentHookFrame > 0L &&
                    SystemClock.elapsedRealtime() - recentHookFrame <= AUTO_HOOK_IDLE_GAP_MS
                ) {
                    beginAutoHookVideoSession(recentHookFrame, lastHookAudioTrackId, false)
                }
            }
            val hookEventAt = mediaPrefs.getLong(PREF_HOOK_EVENT_TIME, 0L)
            val hookStateFresh = hookEventAt > 0L &&
                System.currentTimeMillis() - hookEventAt in 0L..HOOK_EVENT_MAX_AGE_MS
            if (mediaPrefs.getBoolean(PREF_HOOK_ACTIVE, false) && hookStateFresh) {
                handleHookMediaEvent(
                    Intent(ACTION_HOOK_MEDIA_CHANGED)
                        .putExtra(TikTokRoomEventReceiver.EXTRA_PACKAGE_NAME, TIKTOK_PACKAGE)
                        .putExtra(TikTokRoomEventReceiver.EXTRA_ROOM_ID, mediaPrefs.getString(PREF_HOOK_ROOM_ID, "room-1"))
                        .putExtra(TikTokRoomEventReceiver.EXTRA_ACTIVE, true)
                )
            } else if (mediaPrefs.getBoolean(PREF_HOOK_ACTIVE, false)) {
                // Do not resurrect a stale LIVE room from SharedPreferences after the user has
                // left it or restarted the app much later. Let current MediaSession identity win.
                mediaPrefs.edit().putBoolean(PREF_HOOK_ACTIVE, false).apply()
                DiagnosticLogger.info(this, "MediaIdentity", "Ignored stale persisted TikTok LIVE state ageMs=" +
                    (if (hookEventAt > 0L) System.currentTimeMillis() - hookEventAt else -1L))
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Unable to monitor Android media sessions", t)
            stopRuntime()
            stopSelf()
        }
    }

    /**
     * TikTok feed videos do not always publish a MediaSession or trigger LIVE lifecycle hooks.
     * The authenticated PCM stream itself is therefore the fallback signal that playback began.
     * A long audio-write gap starts a fresh epoch, covering pause/resume and most video changes.
     */
    private fun onTikTokAudioFrame(trackId: Int) {
        val now = SystemClock.elapsedRealtime()
        val previous = lastHookAudioFrameAt
        val previousTrackId = lastHookAudioTrackId
        lastHookAudioTrackId = trackId
        lastHookAudioFrameAt = now
        val trackChanged = previousTrackId != 0 && previousTrackId != trackId
        val idleGap = previous == 0L || now - previous > AUTO_HOOK_IDLE_GAP_MS

        if (idleGap) {
            DiagnosticLogger.info(this, "HookPCM",
                "TikTok Hook PCM first/idle-resume frame timestamp=" +
                    (hookAudioSource?.latestCaptureTimestampMs() ?: 0L) +
                    " runtimeStarted=" + runtimeStarted + " hookMediaActive=" + hookMediaActive +
                    " trackId=" + trackId + " idleGapMs=" + (if (previous > 0L) now - previous else -1L))
            mainHandler.post {
                cancelPendingHookTrackBoundary()
                beginAutoHookVideoSession(now, trackId, false)
            }
            return
        }

        if (trackChanged) {
            DiagnosticLogger.info(this, "MediaIdentity",
                "TikTok AudioTrack changed oldTrack=" + previousTrackId +
                    " newTrack=" + trackId + "; candidate only, awaiting stable identity")
            mainHandler.post { scheduleHookTrackBoundary(now, trackId, previousTrackId) }
        }
    }

    /**
     * AudioTrack objects can be replaced or alternate during one TikTok video. Treat a changed
     * track as a weak candidate only; clear/start a new feed epoch only if the same ID remains
     * current for the full debounce window. LIVE room identity remains authoritative.
     */
    private fun scheduleHookTrackBoundary(frameAt: Long, trackId: Int, previousTrackId: Int) {
        if (!runtimeStarted || hookMediaActive) {
            DiagnosticLogger.info(this, "MediaIdentity",
                "AudioTrack boundary candidate rejected reason=" +
                    (if (!runtimeStarted) "runtime-not-started" else "live-media-active") +
                    " candidateTrack=" + trackId + " previousTrack=" + previousTrackId +
                    " lastAutoTrack=" + lastAutoHookVideoTrackId)
            cancelPendingHookTrackBoundary()
            return
        }
        if (trackId == lastAutoHookVideoTrackId) {
            DiagnosticLogger.info(this, "MediaIdentity",
                "AudioTrack boundary ignored reason=same-as-current-auto-track candidateTrack=" + trackId)
            cancelPendingHookTrackBoundary()
            return
        }
        DiagnosticLogger.info(this, "MediaIdentity",
            "Scheduling AudioTrack boundary candidate oldTrack=" + previousTrackId + " newTrack=" + trackId +
                " frameAt=" + frameAt + " lastFrameAt=" + lastHookAudioFrameAt +
                " lastAutoTrack=" + lastAutoHookVideoTrackId)
        cancelPendingHookTrackBoundary()
        val candidate = Runnable {
            pendingHookTrackBoundary = null
            if (!runtimeStarted || hookMediaActive ||
                lastHookAudioTrackId != trackId ||
                lastHookAudioFrameAt < frameAt ||
                SystemClock.elapsedRealtime() - lastHookAudioFrameAt > AUTO_HOOK_IDLE_GAP_MS
            ) {
                val reason = when {
                    !runtimeStarted -> "runtime-not-started"
                    hookMediaActive -> "live-media-active"
                    lastHookAudioTrackId != trackId -> "track-changed-again"
                    lastHookAudioFrameAt < frameAt -> "frame-timestamp-regressed"
                    SystemClock.elapsedRealtime() - lastHookAudioFrameAt > AUTO_HOOK_IDLE_GAP_MS -> "audio-became-idle"
                    else -> "unknown"
                }
                DiagnosticLogger.info(this, "MediaIdentity",
                    "Discarded AudioTrack boundary reason=" + reason + " candidateTrack=" + trackId +
                        " currentTrack=" + lastHookAudioTrackId + " frameAt=" + frameAt +
                        " lastFrameAt=" + lastHookAudioFrameAt + " hookMediaActive=" + hookMediaActive +
                        " idleMs=" + (SystemClock.elapsedRealtime() - lastHookAudioFrameAt))
                return@Runnable
            }
            if (trackId == lastAutoHookVideoTrackId) return@Runnable
            DiagnosticLogger.info(this, "MediaIdentity",
                "Confirmed stable AudioTrack boundary oldTrack=" + previousTrackId +
                    " newTrack=" + trackId + " stableForMs=" + HOOK_TRACK_BOUNDARY_DEBOUNCE_MS)
            beginAutoHookVideoSession(frameAt, trackId, true)
        }
        pendingHookTrackBoundary = candidate
        mainHandler.postDelayed(candidate, HOOK_TRACK_BOUNDARY_DEBOUNCE_MS)
    }

    private fun cancelPendingHookTrackBoundary() {
        pendingHookTrackBoundary?.let(mainHandler::removeCallbacks)
        pendingHookTrackBoundary = null
    }

    private fun beginAutoHookVideoSession(frameAt: Long, trackId: Int, forceBoundary: Boolean = false) {
        val rejectReason = when {
            !runtimeStarted -> "runtime-not-started"
            hookMediaActive -> "live-media-active"
            lastHookAudioFrameAt - frameAt > AUTO_HOOK_IDLE_GAP_MS -> "stale-frame-callback"
            lastHookAudioTrackId != trackId -> "track-superseded"
            !forceBoundary && lastHookAudioFrameAt - frameAt > AUTO_HOOK_IDLE_GAP_MS -> "idle-frame"
            bridge == null -> "bridge-null"
            listener == null -> "listener-null"
            apiKey.isNullOrBlank() -> "api-key-missing"
            else -> null
        }
        if (rejectReason != null) {
            DiagnosticLogger.info(this, "MediaIdentity",
                "Auto video session NOT started reason=" + rejectReason + " frameAt=" + frameAt +
                    " trackId=" + trackId + " currentTrack=" + lastHookAudioTrackId +
                    " lastFrameAt=" + lastHookAudioFrameAt +
                    " frameAgeMs=" + (SystemClock.elapsedRealtime() - frameAt) +
                    " hookMediaActive=" + hookMediaActive + " runtimeStarted=" + runtimeStarted +
                    " forceBoundary=" + forceBoundary)
            return
        }
        val activeBridge = bridge ?: return
        val activeListener = listener ?: return
        hookAutoMediaEpoch += 1L
        lastAutoHookVideoTrackId = trackId
        val key = MediaKey("hook-video:$TIKTOK_PACKAGE:$hookAutoMediaEpoch")
        Log.i(TAG, "TikTok feed audio detected; starting automatic video session epoch=$hookAutoMediaEpoch hookTimestamp=${hookAudioSource?.latestCaptureTimestampMs()} playbackTimestamp=${compositeSource?.latestCaptureTimestampMs()}")
        compositeSource?.selectSource(AudioSourceKind.LSPOSED_HOOK)
        overlay?.clear()
        DiagnosticLogger.info(this, "SubtitleOverlay", "Cleared overlay before automatic TikTok video epoch switch track=" + trackId + " forceBoundary=" + forceBoundary)
        activeBridge.stopMedia(activeListener)
        val token = activeBridge.beginMedia(key, GeminiLiveConfig(apiKey ?: return), activeListener)
        DiagnosticLogger.info(this, "MediaIdentity", "Auto TikTok video session started key=" + key.value + " token=" + token + " source=LSPOSED_HOOK")
    }

    private fun handleHookMediaEvent(intent: Intent) {
        if (!runtimeStarted) {
            DiagnosticLogger.info(this, "TikTokRoomEvent", "Ignored Hook media event because runtime is not started")
            return
        }
        val packageName = intent.getStringExtra(TikTokRoomEventReceiver.EXTRA_PACKAGE_NAME).orEmpty()
        val roomId = intent.getStringExtra(TikTokRoomEventReceiver.EXTRA_ROOM_ID).orEmpty()
        val active = intent.getBooleanExtra(TikTokRoomEventReceiver.EXTRA_ACTIVE, true)
        DiagnosticLogger.info(this, "TikTokRoomEvent",
            "Received Hook media event active=" + active + " package=" + packageName + " roomId=" + roomId +
                " previousHookActive=" + hookMediaActive +
                " previousSession=" + (bridge?.activeSession()?.mediaKey?.value ?: "none"))
        val activeBridge = bridge ?: return
        val activeListener = listener ?: return
        if (active && packageName.isNotBlank()) {
            cancelPendingHookTrackBoundary()
            hookMediaActive = true
            // Keep Android Playback Capture as the primary source for LIVE as well. The
            // authenticated Hook socket remains available for diagnosis/future failover, but
            // must not disable playback capture merely because the LIVE hook event arrived.
            compositeSource?.selectSource(AudioSourceKind.ANDROID_PLAYBACK)
            val key = MediaKey("hook:$packageName:${roomId.ifBlank { "live" }}")
            Log.i(TAG, "TikTok LIVE event active room=$roomId; selecting Android playback PCM source; hookTimestamp=${hookAudioSource?.latestCaptureTimestampMs()} playbackTimestamp=${compositeSource?.latestCaptureTimestampMs()}")
            // Close the previous transport epoch before accepting the new room's PCM. This also
            // forces the TikTok sender to reconnect and discard any queued frames from the old room.
            val previousKey = activeBridge.activeSession()?.mediaKey
            if (previousKey != key) {
                // Clear immediately, before stopping the old engine or opening the new one.
                overlay?.clear()
                DiagnosticLogger.info(this, "SubtitleOverlay",
                    "TikTok LIVE room transition old=${previousKey?.value ?: "none"} new=${key.value}; overlay cleared")
                activeBridge.stopMedia(activeListener)
                activeBridge.beginMedia(key, GeminiLiveConfig(apiKey ?: return), activeListener)
            } else {
                DiagnosticLogger.info(this, "TikTokRoomEvent",
                    "Ignored duplicate LIVE active event for unchanged media key=${key.value}")
            }
        } else {
            Log.i(TAG, "TikTok LIVE event inactive; stopping hook media session")
            hookMediaActive = false
            overlay?.clear()
            DiagnosticLogger.info(this, "SubtitleOverlay", "Cleared overlay after TikTok LIVE leave event room=$roomId")
            activeBridge.stopMedia(activeListener)
            monitor?.refresh(force = true)
        }
    }

    private fun createSessionListener() = object : MediaSessionListener {
        override fun onMediaChanged(previous: SessionToken?, current: SessionToken) {
            synchronized(subtitleStateLock) {
                val oldKey = previous?.mediaKey ?: lastMediaKey
                val changed = previous == null || previous.mediaKey != current.mediaKey
                // Serialize the clear and coordinator activation against every Gemini callback.
                // This guarantees an old snapshot is either rendered before this clear or rejected
                // after activation; it can never be applied after the new epoch's blank snapshot.
                if (changed) {
                    overlay?.clear()
                    DiagnosticLogger.info(this@SubtitleForegroundService, "SubtitleOverlay",
                        "Cleared overlay at media epoch boundary old=${oldKey?.value ?: "none"} new=${current.mediaKey.value}")
                }
                lastMediaKey = current.mediaKey
                mediaPrefs.edit().putString(PREF_LAST_MEDIA_KEY, current.mediaKey.value).apply()
                applyEffects(pairer?.activate(current).orEmpty())
            }
        }

        override fun onEngineEvent(event: GeminiLiveEvent) {
            synchronized(subtitleStateLock) {
                val payloadChars = when (event) {
                    is GeminiLiveEvent.InputTranscript -> event.text.length
                    is GeminiLiveEvent.OutputTranscript -> event.text.length
                    else -> 0
                }
                DiagnosticLogger.info(this@SubtitleForegroundService, "GeminiEvent",
                    "Engine event type=" + event.javaClass.simpleName +
                        " payloadChars=" + payloadChars +
                        " token=" + event.token.sessionId.value)
                val effects = pairer?.accept(event).orEmpty()
                DiagnosticLogger.info(this@SubtitleForegroundService, "SubtitlePipeline",
                    "Pairer result event=" + event.javaClass.simpleName +
                        " effects=" + effects.joinToString(",") { it.javaClass.simpleName })
                applyEffects(effects)
            }
        }

        override fun onSessionStopped(previous: SessionToken?) {
            synchronized(subtitleStateLock) {
                if (previous != null) {
                    applyEffects(pairer?.stopSession(previous).orEmpty())
                    // Explicitly invalidate queued overlay renders from the ended media epoch.
                    overlay?.clear()
                    DiagnosticLogger.info(this@SubtitleForegroundService, "SubtitleOverlay",
                        "Cleared floating subtitle overlay after session stop media=${previous.mediaKey.value}")
                }
            }
        }
    }

    private fun applyEffects(effects: List<CoordinatorEffect>) {
        effects.forEach { effect ->
            when (effect) {
                is CoordinatorEffect.Render -> {
                    DiagnosticLogger.info(this, "SubtitlePipeline",
                        "Render snapshot active=" + (effect.snapshot.activeToken != null) +
                            " liveSegments=" + effect.snapshot.liveSegments.size +
                            " committedSegments=" + effect.snapshot.committedSegments.size)
                    overlay?.render(effect.snapshot)
                }
                is CoordinatorEffect.Rejected -> {
                    Log.w(TAG, "Subtitle event rejected: ${effect.reason}")
                    DiagnosticLogger.error(this, "SubtitlePipeline", "Coordinator rejected subtitle event reason=" + effect.reason)
                }
            }
        }
    }

    private fun startAsForeground() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "LiveTrans 实时翻译", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    private fun buildNotification(): Notification {
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, SubtitleForegroundService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("LiveTrans 正在运行")
            .setContentText("等待活动媒体会话并翻译音频")
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(android.R.drawable.ic_media_pause, "停止", stopIntent)
            .build()
    }

    private fun stopRuntime() {
        if (!runtimeStarted && bridge == null && projection == null) return
        running = false
        diagnosticHandler.removeCallbacks(diagnosticHeartbeat)
        DiagnosticLogger.info(this, "Service", "Runtime stopping")
        monitor?.stop()
        monitor = null
        hookMediaActive = false
        lastTikTokMediaSessionIdentity = null
        bridge?.stopMedia(listener)
        bridge?.close()
        bridge = null
        compositeSource = null
        hookAudioSource = null
        pairer = null
        overlay?.close()
        overlay = null
        projection?.stop()
        projection = null
        listener = null
        runtimeStarted = false
        DiagnosticLogger.info(this, "Service", "Runtime stopped")
    }

    override fun onDestroy() {
        stopRuntime()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        @Volatile var running: Boolean = false
            private set

        const val ACTION_START = "io.github.livetrans.app.action.START"
        const val ACTION_STOP = "io.github.livetrans.app.action.STOP"
        const val ACTION_HOOK_MEDIA_CHANGED = "io.github.livetrans.app.action.HOOK_MEDIA_CHANGED_INTERNAL"
        const val EXTRA_RESULT_CODE = "projection_result_code"
        const val EXTRA_PROJECTION_DATA = "projection_data"
        const val EXTRA_API_KEY = "gemini_api_key"
        private const val TAG = "LiveTrans"
        private const val TIKTOK_PACKAGE = "com.zhiliaoapp.musically"
        private const val CHANNEL_ID = "livetrans_translation"
        private const val NOTIFICATION_ID = 4107
        private const val AUTO_HOOK_IDLE_GAP_MS = 7_000L
        private const val HOOK_TRACK_BOUNDARY_DEBOUNCE_MS = 1_800L
        private const val HOOK_EVENT_MAX_AGE_MS = 15_000L
        private const val PREF_LAST_MEDIA_KEY = "last_media_key"
        private const val PREF_HOOK_ACTIVE = "hookLiveActive"
        private const val PREF_HOOK_ROOM_ID = "hookRoomId"
        private const val PREF_HOOK_EVENT_TIME = "hookLiveEventAt"
    }
}
