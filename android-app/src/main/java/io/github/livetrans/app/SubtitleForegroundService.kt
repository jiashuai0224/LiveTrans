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
import org.json.JSONObject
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
    private var hookAutoMediaEpoch = 0L
    private var pairer: GeminiTranscriptPairer? = null
    private var monitor: MediaSessionIdentityMonitor? = null
    private var overlay: SubtitleOverlayController? = null
    @Volatile private var subtitlesPaused = false
    @Volatile private var audioRuntimeStatus = "等待"
    @Volatile private var geminiRuntimeStatus = "等待"
    private var mediaSessionStartedAtMs = 0L
    private var firstTranslationLatencyLogged = false
    private var recognitionResponseLatencyMs: Long? = null
    private var translationResponseLatencyMs: Long? = null
    private var listener: MediaSessionListener? = null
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
                    " elapsedRealtimeMs=" + SystemClock.elapsedRealtime() +
                    " monotonicMs=" + (System.nanoTime() / 1_000_000L) +
                    " clockOffsetMs=" + (SystemClock.elapsedRealtime() - System.nanoTime() / 1_000_000L) +
                    " hookFrameAgeMs=" + hookAge + " selectedSource=" + (compositeSource?.selectedSourceKind()?.name ?: "unknown"))
            diagnosticHandler.postDelayed(this, 15_000L)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                DiagnosticLogger.info(this, "Service", "Full stop action received; releasing MediaProjection")
                stopRuntime()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf(startId)
                return START_NOT_STICKY
            }
            ACTION_STOP_TRANSLATION -> {
                // A user-initiated stop must release the system MediaProjection too.
                // Retaining consent here left Android's system audio-capture session active.
                DiagnosticLogger.info(this, "Service", "Translation stop requested; releasing MediaProjection and stopping foreground service")
                stopRuntime()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf(startId)
                return START_NOT_STICKY
            }
            ACTION_START -> {
                if (!runtimeStarted) startRuntime(intent)
                return START_STICKY
            }
            ACTION_TOGGLE_PAUSE -> {
                if (runtimeStarted) {
                    subtitlesPaused = !subtitlesPaused
                    compositeSource?.setAcceptingAudio(!subtitlesPaused)
                    audioRuntimeStatus = if (subtitlesPaused) "已暂停" else "采集中"
                    getSharedPreferences(SubtitleAppearancePrefs.FILE_NAME, MODE_PRIVATE).edit()
                        .putBoolean(SubtitleAppearancePrefs.BUBBLE_PAUSED, subtitlesPaused).apply()
                    overlay?.setRuntimeStatus(audioRuntimeStatus, geminiRuntimeStatus)
                    DiagnosticLogger.info(this, "Service", "Audio forwarding toggled from app bubble paused=$subtitlesPaused")
                }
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
        if ((projection == null && data == null) || key.isNullOrBlank()) {
            DiagnosticLogger.error(this, "Service", "Startup aborted; existing projection or new consent data and API key required")
            stopSelf()
            return
        }
        // A deliberate start begins a new recording run: discard every record from
        // the previous run once here, while keeping all per-media sessions created
        // during this runtime. Never clear records from media-change callbacks.
        if (!TranscriptRecordStore.clearAllRecords(this)) {
            DiagnosticLogger.error(this, "TranscriptRecords",
                "Unable to clear previous run records; translation startup aborted to avoid mixing runs")
            stopSelf()
            return
        }
        DiagnosticLogger.info(this, "TranscriptRecords",
            "Cleared all previous-run transcript records before starting a new translation runtime")
        apiKey = key
        DiagnosticLogger.info(this, "Service", "Runtime startup sdk=" + Build.VERSION.SDK_INT + " projectionDataPresent=true apiKeyPresent=true overlayAllowed=" + OverlayPermissionCompat.hasPermission(this))
        Log.i(TAG, "Runtime startup sdk=${Build.VERSION.SDK_INT} package=$packageName projectionResultCode=$resultCode projectionDataPresent=${data != null} apiKeyPresent=${!key.isNullOrBlank()} overlaySettings=${OverlayPermissionCompat.hasPermission(this)}")
        createNotificationChannel()
        startAsForeground()
        val mediaProjection = projection ?: run {
            val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            runCatching { manager.getMediaProjection(resultCode, data!!) }.getOrNull()
        }
        if (mediaProjection == null) {
            DiagnosticLogger.error(this, "MediaProjection", "getMediaProjection returned null")
            stopSelf()
            return
        }
        if (projection == null) {
            projection = mediaProjection
            mediaProjection.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    mainHandler.post {
                        projection = null
                        projectionReady = false
                        stopSelf()
                    }
                }
            }, mainHandler)
        }
        projectionReady = true

        // Subtitle state is entirely in-memory; a fresh runtime starts empty.
        lastMediaKey = null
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
                audioRuntimeStatus = "故障"
                overlay?.setRuntimeStatus(audioRuntimeStatus, geminiRuntimeStatus, error?.javaClass?.simpleName)
                DiagnosticLogger.error(this, "AudioCapture", message, error)
            },
        )
        val activeBridge = bridge ?: return
        pairer = GeminiTranscriptPairer(
            coordinator = SubtitleCoordinator(),
            onOutputChunkMerged = { raw, before, after ->
                DiagnosticLogger.info(
                    this@SubtitleForegroundService,
                    "SubtitleChunk",
                    "channel=translation raw=${JSONObject.quote(raw)} before=${JSONObject.quote(before)} after=${JSONObject.quote(after)}"
                )
            },
        ) {
            activeBridge.latestCaptureTimestampMs()
        }
        overlay = SubtitleOverlayController(
            context = this,
            onPauseChanged = { paused ->
                subtitlesPaused = paused
                compositeSource?.setAcceptingAudio(!paused)
                audioRuntimeStatus = if (paused) "已暂停" else "采集中"
                getSharedPreferences(SubtitleAppearancePrefs.FILE_NAME, MODE_PRIVATE).edit()
                    .putBoolean(SubtitleAppearancePrefs.BUBBLE_PAUSED, paused).apply()
                overlay?.setRuntimeStatus(audioRuntimeStatus, geminiRuntimeStatus)
                DiagnosticLogger.info(this, "SubtitleOverlay", "Audio forwarding ${if (paused) "paused" else "resumed"} from floating toolbar")
            },
            onStopRequested = {
                DiagnosticLogger.info(this, "SubtitleOverlay", "Stop requested from subtitle toolbar; releasing system audio capture")
                mainHandler.post {
                    stopRuntime()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            },
        ).also { controller ->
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
            audioRuntimeStatus = "采集中"
            overlay?.setRuntimeStatus(audioRuntimeStatus, geminiRuntimeStatus)
            Log.i(TAG, "Audio capture sources started; waiting for media identity")
            DiagnosticLogger.info(this, "AudioCapture", "Capture sources started; waiting for media identity")
        } else {
            val error = captureStartResult.exceptionOrNull()
                ?: IllegalStateException("Audio capture startup failed without a cause")
            Log.e(TAG, "Unable to start audio capture sources; cleaning up service runtime", error)
            DiagnosticLogger.error(this, "AudioCapture", "Unable to start audio capture sources; runtime cleanup requested", error)
            // Tear down capture and translation resources after a source failure, but retain
            // the foreground MediaProjection session so the user is not prompted again.
            runCatching { stopRuntime(keepProjection = true) }
                .onFailure { cleanupError ->
                    error.addSuppressed(cleanupError)
                    DiagnosticLogger.error(this, "AudioCapture", "Runtime cleanup after capture startup failure also failed", cleanupError)
                }
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, buildNotification(idle = true))
            return
        }
        monitor = MediaSessionIdentityMonitor(this) { mediaKey ->
            Log.i(TAG, "Media identity changed media=${mediaKey?.value ?: "none"} hookActive=$hookMediaActive hookLastFrameAt=$lastHookAudioFrameAt playbackTimestamp=${compositeSource?.let { (it as? CompositePcmAudioSource)?.latestCaptureTimestampMs() }}")
            // A non-TikTok MediaSession proves playback has moved away from the LIVE app.
            // Clear a missed/stale LIVE hook state instead of letting it mask the new media.
            if (hookMediaActive && mediaKey != null &&
                !mediaKey.value.startsWith("$TIKTOK_PACKAGE:")
            ) {
                DiagnosticLogger.info(this, "MediaIdentity", "Leaving stale TikTok LIVE session for media=${mediaKey.value}")
                hookMediaActive = false
                activeBridge.stopMedia(listener)
            }
            if (!hookMediaActive) {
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
                            val token = activeBridge.beginMedia(mediaKey, GeminiLiveConfig(key), listener!!, acceptAudio = !subtitlesPaused)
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
                        val token = activeBridge.beginMedia(mediaKey, GeminiLiveConfig(key), listener!!, acceptAudio = !subtitlesPaused)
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
                        val token = activeBridge.beginMedia(mediaKey, GeminiLiveConfig(key), listener!!, acceptAudio = !subtitlesPaused)
                        Log.i(TAG, "Android playback media session started token=$token")
                    }
                }
            }
        }
        try {
            monitor?.start()
            runtimeStarted = true
            running = true
            getSharedPreferences(SubtitleAppearancePrefs.FILE_NAME, MODE_PRIVATE).edit()
                .putBoolean(SubtitleAppearancePrefs.BUBBLE_RUNNING, true)
                .putBoolean(SubtitleAppearancePrefs.BUBBLE_PAUSED, false)
                .apply()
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
        if (trackChanged) {
            DiagnosticLogger.info(this, "MediaIdentity", "TikTok AudioTrack replaced oldTrack=" + previousTrackId + " newTrack=" + trackId + "; starting a fresh video epoch")
        }
        if (previous == 0L || now - previous > AUTO_HOOK_IDLE_GAP_MS || trackChanged) {
            DiagnosticLogger.info(this, "HookPCM", "TikTok Hook PCM first/new-epoch frame received; timestamp=" + (hookAudioSource?.latestCaptureTimestampMs() ?: 0L) + " runtimeStarted=" + runtimeStarted + " hookMediaActive=" + hookMediaActive)
        }
        if (hookMediaActive) return
        if (previous == 0L || now - previous > AUTO_HOOK_IDLE_GAP_MS || trackChanged) {
            mainHandler.post { beginAutoHookVideoSession(now, trackId, trackChanged) }
        }
    }

    private fun beginAutoHookVideoSession(frameAt: Long, trackId: Int, forceBoundary: Boolean = false) {
        if (!runtimeStarted || hookMediaActive) return
        // Ignore delayed callbacks if another audio epoch has already superseded this one.
        if (lastHookAudioFrameAt - frameAt > AUTO_HOOK_IDLE_GAP_MS || lastHookAudioTrackId != trackId) return
        if (!forceBoundary && lastHookAudioFrameAt - frameAt > AUTO_HOOK_IDLE_GAP_MS) return
        val activeBridge = bridge ?: return
        val activeListener = listener ?: return
        hookAutoMediaEpoch += 1L
        val key = MediaKey("hook-video:$TIKTOK_PACKAGE:$hookAutoMediaEpoch")
        Log.i(TAG, "TikTok feed audio detected; starting automatic video session epoch=$hookAutoMediaEpoch hookTimestamp=${hookAudioSource?.latestCaptureTimestampMs()} playbackTimestamp=${compositeSource?.latestCaptureTimestampMs()}")
        compositeSource?.selectSource(AudioSourceKind.LSPOSED_HOOK)
        overlay?.clear()
        DiagnosticLogger.info(this, "SubtitleOverlay", "Cleared overlay before automatic TikTok video epoch switch track=" + trackId + " forceBoundary=" + forceBoundary)
        activeBridge.stopMedia(activeListener)
        val token = activeBridge.beginMedia(key, GeminiLiveConfig(apiKey ?: return), activeListener, acceptAudio = !subtitlesPaused)
        DiagnosticLogger.info(this, "MediaIdentity", "Auto TikTok video session started key=" + key.value + " token=" + token + " source=LSPOSED_HOOK")
    }

    private fun handleHookMediaEvent(intent: Intent) {
        if (!runtimeStarted) return
        val packageName = intent.getStringExtra(TikTokRoomEventReceiver.EXTRA_PACKAGE_NAME).orEmpty()
        val roomId = intent.getStringExtra(TikTokRoomEventReceiver.EXTRA_ROOM_ID).orEmpty()
        val active = intent.getBooleanExtra(TikTokRoomEventReceiver.EXTRA_ACTIVE, true)
        val activeBridge = bridge ?: return
        val activeListener = listener ?: return
        if (active && packageName.isNotBlank()) {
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
            val oldKey = previous?.mediaKey ?: lastMediaKey
            val changed = previous == null || previous.mediaKey != current.mediaKey
            if (changed) {
                mediaSessionStartedAtMs = SystemClock.elapsedRealtime()
                firstTranslationLatencyLogged = false
                recognitionResponseLatencyMs = null
                translationResponseLatencyMs = null
                overlay?.setTimingMetrics(null, null)
                geminiRuntimeStatus = "连接中"
                // beginMedia() enables forwarding for a new epoch; preserve an explicit
                // user pause across media switches rather than silently resuming audio.
                if (subtitlesPaused) compositeSource?.setAcceptingAudio(false)
                overlay?.setRuntimeStatus(audioRuntimeStatus, geminiRuntimeStatus)
            }
            // Clear the visible overlay synchronously at the media-epoch boundary. The
            // coordinator activation below invalidates the old token, so late old-media
            // transcripts cannot repopulate this blank overlay.
            if (changed) {
                overlay?.clear()
                DiagnosticLogger.info(this@SubtitleForegroundService, "SubtitleOverlay",
                    "Cleared overlay at media epoch boundary old=${oldKey?.value ?: "none"} new=${current.mediaKey.value}")
            }
            lastMediaKey = current.mediaKey
            mediaPrefs.edit().putString(PREF_LAST_MEDIA_KEY, current.mediaKey.value).apply()
            // Transcript records are materialized lazily on the first non-empty Gemini transcript.
            // Temporary media identity changes that produce no transcript therefore leave no empty record.
            applyEffects(pairer?.activate(current).orEmpty())
        }

        override fun onEngineEvent(event: GeminiLiveEvent) {
            when (event) {
                is GeminiLiveEvent.Ready -> {
                    geminiRuntimeStatus = "已连接"
                    overlay?.setRuntimeStatus(audioRuntimeStatus, geminiRuntimeStatus)
                }
                is GeminiLiveEvent.Failed -> {
                    geminiRuntimeStatus = "故障"
                    overlay?.setRuntimeStatus(audioRuntimeStatus, geminiRuntimeStatus, event.category)
                }
                is GeminiLiveEvent.Closed -> {
                    geminiRuntimeStatus = "已断开"
                    overlay?.setRuntimeStatus(audioRuntimeStatus, geminiRuntimeStatus)
                }
                is GeminiLiveEvent.GoAway -> {
                    geminiRuntimeStatus = "准备重连"
                    overlay?.setRuntimeStatus(audioRuntimeStatus, geminiRuntimeStatus)
                }
                is GeminiLiveEvent.InputTranscript -> {
                    val createdRecord = TranscriptRecordStore.appendSourceTranscript(
                        this@SubtitleForegroundService,
                        event.token.sessionId.value,
                        event.token.mediaKey.value,
                        event.text,
                    )
                    if (createdRecord) {
                        DiagnosticLogger.info(this@SubtitleForegroundService, "TranscriptRecords",
                            "Created transcript record on first source transcript sessionId=${event.token.sessionId.value} media=${event.token.mediaKey.value}")
                    }
                    val capturedAt = bridge?.latestCaptureTimestampMs() ?: 0L
                    if (capturedAt > 0L) {
                        recognitionResponseLatencyMs =
                            (audioClockNowMs() - capturedAt).coerceAtLeast(0L)
                        overlay?.setTimingMetrics(recognitionResponseLatencyMs, translationResponseLatencyMs)
                        DiagnosticLogger.info(this@SubtitleForegroundService, "TranslationTiming",
                            "Input transcription response latency from latest captured audio=${recognitionResponseLatencyMs}ms")
                    }
                }
                is GeminiLiveEvent.OutputTranscript -> {
                    val createdRecord = TranscriptRecordStore.appendTranslationTranscript(
                        this@SubtitleForegroundService,
                        event.token.sessionId.value,
                        event.token.mediaKey.value,
                        event.text,
                    )
                    if (createdRecord) {
                        DiagnosticLogger.info(this@SubtitleForegroundService, "TranscriptRecords",
                            "Created transcript record on first translation transcript sessionId=${event.token.sessionId.value} media=${event.token.mediaKey.value}")
                    }
                    val capturedAt = bridge?.latestCaptureTimestampMs() ?: 0L
                    if (capturedAt > 0L) {
                        val totalResponse = (audioClockNowMs() - capturedAt).coerceAtLeast(0L)
                        translationResponseLatencyMs = totalResponse
                        overlay?.setTimingMetrics(recognitionResponseLatencyMs, translationResponseLatencyMs)
                        if (!firstTranslationLatencyLogged && mediaSessionStartedAtMs > 0L) {
                            firstTranslationLatencyLogged = true
                            val sessionLatency = (SystemClock.elapsedRealtime() - mediaSessionStartedAtMs).coerceAtLeast(0L)
                            overlay?.setRuntimeStatus(audioRuntimeStatus, geminiRuntimeStatus, "首译响应 ${sessionLatency}ms")
                            DiagnosticLogger.info(this@SubtitleForegroundService, "TranslationTiming",
                                "First output transcript latency from media-session start=${sessionLatency}ms")
                        }
                        DiagnosticLogger.info(this@SubtitleForegroundService, "TranslationTiming",
                            "Output translation response latency=${translationResponseLatencyMs}ms totalFromLatestAudio=${totalResponse}ms")
                    }
                }
                else -> Unit
            }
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

        override fun onSessionStopped(previous: SessionToken?) {
            if (previous != null) {
                applyEffects(pairer?.stopSession(previous).orEmpty())
                // Explicitly invalidate queued overlay renders from the ended media epoch.
                overlay?.clear()
                DiagnosticLogger.info(this@SubtitleForegroundService, "SubtitleOverlay",
                    "Cleared floating subtitle overlay after session stop media=${previous.mediaKey.value}")
            }
        }
    }

    /**
     * Capture timestamps use source-specific monotonic clocks:
     * Android AudioRecord timestamps use TIMEBASE_MONOTONIC (System.nanoTime),
     * while the LSPosed producer timestamps use SystemClock.elapsedRealtime.
     */
    private fun audioClockNowMs(): Long = when (compositeSource?.selectedSourceKind()) {
        AudioSourceKind.ANDROID_PLAYBACK -> System.nanoTime() / 1_000_000L
        AudioSourceKind.LSPOSED_HOOK -> SystemClock.elapsedRealtime()
        null -> SystemClock.elapsedRealtime()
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

    private fun buildNotification(idle: Boolean = false): Notification {
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, SubtitleForegroundService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(if (idle) "LiveTrans 已授权，待命中" else "LiveTrans 正在运行")
            .setContentText(if (idle) "本次应用运行期间保留音频授权；点击悬浮球可再次开始" else "等待活动媒体会话并翻译音频")
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(android.R.drawable.ic_media_pause, "停止", stopIntent)
            .build()
    }

    private fun stopRuntime(keepProjection: Boolean = false) {
        if (!runtimeStarted && bridge == null && compositeSource == null && hookAudioSource == null &&
            (projection == null || keepProjection)
        ) return
        running = false
        getSharedPreferences(SubtitleAppearancePrefs.FILE_NAME, MODE_PRIVATE).edit()
            .putBoolean(SubtitleAppearancePrefs.BUBBLE_RUNNING, false)
            .putBoolean(SubtitleAppearancePrefs.BUBBLE_PAUSED, false)
            .apply()
        diagnosticHandler.removeCallbacks(diagnosticHeartbeat)
        DiagnosticLogger.info(this, "Service", "Runtime stopping")
        runCatching { monitor?.stop() }
            .onFailure { DiagnosticLogger.error(this, "Service", "Media session monitor stop failed", it) }
        monitor = null
        hookMediaActive = false
        runCatching { bridge?.stopMedia(listener) }
            .onFailure { DiagnosticLogger.error(this, "Service", "Translation bridge media stop failed", it) }
        val activeBridge = bridge
        if (activeBridge != null) {
            runCatching { activeBridge.close() }
                .onFailure {
                    DiagnosticLogger.error(this, "Service", "Translation bridge close failed; forcing capture source cleanup", it)
                    runCatching { compositeSource?.close() }
                        .onFailure { fallbackError -> DiagnosticLogger.error(this, "Service", "Fallback composite audio source close failed", fallbackError) }
                }
        } else {
            runCatching { compositeSource?.close() }
                .onFailure { DiagnosticLogger.error(this, "Service", "Composite audio source close failed", it) }
        }
        bridge = null
        compositeSource = null
        hookAudioSource = null
        pairer = null
        overlay?.close()
        overlay = null
        if (!keepProjection) {
            val projectionToStop = projection
            // Clear the published state before stop(); MediaProjection invokes its callback
            // asynchronously, and a stop failure must not leave a stale authorization flag.
            projection = null
            projectionReady = false
            runCatching { projectionToStop?.stop() }
                .onSuccess {
                    DiagnosticLogger.info(this, "MediaProjection", "System playback-capture projection stop requested; projectionWasPresent=" + (projectionToStop != null))
                }
                .onFailure {
                    DiagnosticLogger.error(this, "MediaProjection", "Unable to stop system playback-capture projection", it)
                }
        }
        listener = null
        runtimeStarted = false
        subtitlesPaused = false
        audioRuntimeStatus = "已停止"
        geminiRuntimeStatus = "已停止"
        mediaSessionStartedAtMs = 0L
        firstTranslationLatencyLogged = false
        recognitionResponseLatencyMs = null
        translationResponseLatencyMs = null
        DiagnosticLogger.info(this, "Service", "Runtime stopped")
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (rootIntent?.component?.className == MediaProjectionConsentActivity::class.java.name) {
            // The transparent consent task is intentionally short-lived; finishing it must not
            // release the app-session projection retained by this foreground service.
            super.onTaskRemoved(rootIntent)
            return
        }
        DiagnosticLogger.info(this, "Service", "App task removed; releasing retained MediaProjection")
        stopRuntime()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        super.onTaskRemoved(rootIntent)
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
        const val ACTION_STOP_TRANSLATION = "io.github.livetrans.app.action.STOP_TRANSLATION"
        @Volatile var projectionReady: Boolean = false
        const val ACTION_TOGGLE_PAUSE = "io.github.livetrans.app.action.TOGGLE_PAUSE"
        const val ACTION_HOOK_MEDIA_CHANGED = "io.github.livetrans.app.action.HOOK_MEDIA_CHANGED_INTERNAL"
        const val EXTRA_RESULT_CODE = "projection_result_code"
        const val EXTRA_PROJECTION_DATA = "projection_data"
        const val EXTRA_API_KEY = "gemini_api_key"
        private const val TAG = "LiveTrans"
        private const val TIKTOK_PACKAGE = "com.zhiliaoapp.musically"
        private const val CHANNEL_ID = "livetrans_translation"
        private const val NOTIFICATION_ID = 4107
        private const val AUTO_HOOK_IDLE_GAP_MS = 7_000L
        private const val HOOK_EVENT_MAX_AGE_MS = 15_000L
        private const val PREF_LAST_MEDIA_KEY = "last_media_key"
        private const val PREF_HOOK_ACTIVE = "hookLiveActive"
        private const val PREF_HOOK_ROOM_ID = "hookRoomId"
        private const val PREF_HOOK_EVENT_TIME = "hookLiveEventAt"
    }
}
