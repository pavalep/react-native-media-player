package com.simba.player

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.simba.player.mpv.MPVLib
import com.simba.player.mpv.MpvBridgeModule
import com.simba.player.mpv.MpvEngineBootstrap
import com.simba.player.mpv.MpvFileOptions
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * V20 Phase B: the foreground service that owns playback.
 *
 * ## What changed, and why
 *
 * Before V20 this service was a notification *host*: `PlayerActivity`
 * created the [MediaSessionCompat], and the Activity passed its token in
 * the start intent so the notification's `MediaStyle` could point at it.
 * The class docblock stated the design intent explicitly — *"the service
 * does NOT own the `MediaSessionCompat` … This keeps the source of truth
 * for playback state in the activity"*.
 *
 * That is the arrangement Media3's guidance puts the other way round:
 *
 * > "To enable background playback, you should contain the Player and
 * > MediaSession inside a separate Service."
 * > "onCreate() … It's the best place to build Player and MediaSession.
 * > onDestroy() … All resources including player and session need to be
 * > released."
 * > — https://developer.android.com/media/media3/session/background-playback
 *
 * The practical cost of getting it backwards was that the session died
 * with the Activity, so "hide the player" and "shut the player down"
 * were the same verb, and a mini player could not exist. The session now
 * lives here, is released here, and outlives any UI.
 *
 * (The docblock's other claim — that the mpv pointer lives "in the
 * activity" — was wrong even before V20. It lives in C++, process-global
 * as `g_mpv`, and is mirrored by [PlaybackHost].)
 *
 * ## The engine is process-global, so no IPC is needed
 *
 * Media3 separates the session server from its UI with `MediaController`
 * because they may be in different processes. Here they are always in
 * one process, and the engine is a C++ global
 * (`native_state.h:13`) reached through the [MPVLib] singleton. So this
 * service issues transport commands directly via [PlaybackHost.handle()]
 * rather than going through a controller indirection, and same-process
 * callers reach it through [instance]. Media3's own session demo has the
 * same shape: `MainActivity` + `PlayerActivity` + `PlaybackService`, with
 * the service owning the player and session.
 *
 * ## Why the notification has no hand-added buttons
 *
 * V20 Phase B replaced these handlers, which did nothing:
 *
 * ```
 * ACTION_SKIP_NEXT -> Log.d(TAG, "... (MediaSession is the source of truth)")
 * ACTION_SKIP_PREV -> Log.d(TAG, "... (MediaSession is the source of truth)")
 * ```
 *
 * with real commands - but *also* kept our own action buttons on top of a
 * session-backed MediaStyle. Device verification showed both sets rendering at
 * once: two play-looking buttons and no way to tell which one was live. That
 * is the "control that may or may not be the real one" ambiguity the whole
 * change set out to remove, reintroduced by the fix.
 *
 * The buttons are gone. A MediaStyle carrying a session token renders the
 * transport controls from the session advertised actions and routes taps to
 * the session callback, which issues the real command - so the session alone
 * is the single path. ACTION_SEEK_TO is advertised, which is what makes the
 * progress bar seekable rather than decorative.
 */
class MediaPlaybackService : Service() {

    companion object {
        const val TAG = "MediaPlaybackService"
        const val CHANNEL_ID = "simba_player_media_playback"
        const val NOTIFICATION_ID = 1101

        /**
         * How often the service refreshes its own position cache, the
         * session state and the notification. Matches the 1Hz the
         * Activity-side ticker used to run at; the notification is the
         * coarsest consumer of the three, so going finer would spend
         * wake-ups on something no user can see move.
         */
        private const val TICK_INTERVAL_MS = 1000L

        // Intent actions
        const val ACTION_START = "com.simba.player.MEDIA_PLAYBACK_START"
        const val ACTION_START_HEADLESS = "com.simba.player.MEDIA_PLAYBACK_START_HEADLESS"
        const val ACTION_UPDATE = "com.simba.player.MEDIA_PLAYBACK_UPDATE"
        const val ACTION_STOP = "com.simba.player.MEDIA_PLAYBACK_STOP"

        // V20 Phase B originally added ACTION_PLAY_PAUSE / ACTION_SKIP_NEXT /
        // ACTION_SKIP_PREV / ACTION_SEEK_TO so the notification's own
        // action buttons had somewhere to land. Those buttons are gone -
        // see buildNotification(). A MediaStyle carrying a session token
        // renders the transport controls from the session's advertised
        // actions and routes taps to the session callback, so these
        // handlers were reachable from nowhere and were deleted rather
        // than left in place as plausible-looking dead code.

        // Intent extras (kept in sync with PlayerActivity's
        // [buildMediaPlaybackServiceIntent] helper).
        const val EXTRA_TITLE = "title"
        const val EXTRA_ARTIST = "artist"
        const val EXTRA_ALBUM = "album"
        const val EXTRA_ARTWORK_PATH = "artworkPath"
        const val EXTRA_POSITION_MS = "positionMs"
        const val EXTRA_DURATION_MS = "durationMs"
        const val EXTRA_IS_PLAYING = "isPlaying"
        const val EXTRA_STREAM_URL = "streamUrl"
        const val EXTRA_START_POSITION_MS = "startPositionMs"
        const val EXTRA_HEADERS_JSON = "headersJson"
        /**
         * Boolean extra attached to the notification's content Intent so the
         * host Activity / JS layer knows the user returned by tapping the
         * media notification (both on cold Activity recreation and on
         * `onNewIntent` while the Activity is still alive).
         */
        const val EXTRA_FROM_NOTIFICATION = "simba_from_notification"
        /**
         * Retained for wire compatibility with an already-installed
         * 1.x consumer that still puts a token in the start intent. The
         * service ignores it — it owns the session now and publishes its
         * own token to the notification.
         */
        const val EXTRA_SESSION_TOKEN = "sessionToken"

        @Volatile
        private var isRunning = false

        /**
         * The running instance, for same-process callers.
         *
         * This is a convenience handle, not an ownership mechanism: the
         * session and the notification are created and released by the
         * Service's own lifecycle regardless of who holds a reference.
         * It is the process-global the module reads across Activity
         * boundaries, which is the same shape `currentActivityIsPlayer`
         * used to have before V21 F5 deleted that flag along with the
         * second Activity it identified.
         */
        @Volatile
        private var instance: MediaPlaybackService? = null

        fun isRunning(): Boolean = isRunning

        /**
         * Starts background audio playback headlessly (without launching any
         * Activity or React Native UI). Safe to call from a Home Screen Widget
         * PendingIntent / BroadcastReceiver on Android 12+ (`mediaPlayback` FGS).
         */
        fun startHeadlessAudio(
            context: Context,
            streamUrl: String,
            title: String,
            artist: String = "",
            album: String = "",
            artworkPath: String = "",
            startPositionMs: Long = 0L,
            durationMs: Long = 0L,
            headersJson: String = "",
        ): Boolean {
            if (streamUrl.isBlank()) return false
            return try {
                val intent = Intent(context.applicationContext, MediaPlaybackService::class.java).apply {
                    action = ACTION_START_HEADLESS
                    putExtra(EXTRA_STREAM_URL, streamUrl)
                    putExtra(EXTRA_TITLE, title)
                    putExtra(EXTRA_ARTIST, artist)
                    putExtra(EXTRA_ALBUM, album)
                    putExtra(EXTRA_ARTWORK_PATH, artworkPath)
                    putExtra(EXTRA_START_POSITION_MS, startPositionMs.coerceAtLeast(0L))
                    putExtra(EXTRA_DURATION_MS, durationMs.coerceAtLeast(0L))
                    if (headersJson.isNotBlank()) {
                        putExtra(EXTRA_HEADERS_JSON, headersJson)
                    }
                }
                ContextCompat.startForegroundService(context.applicationContext, intent)
                true
            } catch (e: Exception) {
                Log.w(TAG, "startHeadlessAudio failed: ${e.message}", e)
                false
            }
        }

        /**
         * Publish a playback state to the session, if the service is up.
         *
         * Callers are UI. If the service is not running there is no
         * session to publish to and no playback to describe, so this is a
         * deliberate no-op rather than a queued write — a UI must never
         * be the thing that resurrects a torn-down session.
         */
        fun publishState(
            playing: Boolean,
            state: Int = if (playing) PlaybackStateCompat.STATE_PLAYING else PlaybackStateCompat.STATE_PAUSED,
        ) {
            val svc = instance ?: return
            svc.tickerHandler.post {
                if (instance !== svc) return@post
                svc.publishPlaybackState(playing, state)
                if (playing) {
                    svc.ensureForeground()
                    svc.startTicker()
                } else {
                    svc.detachForegroundForSwipeDismiss()
                    svc.stopTicker("state paused")
                }
            }
        }

        /** Publish metadata to the session and refresh the notification. */
        fun publishMetadata(
            title: String,
            artist: String,
            album: String,
            artworkPath: String,
            mediaUri: String = "",
            displaySubtitle: String = "",
        ) {
            instance?.applyMetadata(title, artist, album, artworkPath, mediaUri, displaySubtitle)
        }

        /**
         * Build a [PendingIntent] for a notification action targeting
         * this service. FLAG_IMMUTABLE is mandatory on API 31+ for
         * any PendingIntent not explicitly mutable.
         */
        private fun buildActionIntent(context: Context, action: String): PendingIntent {
            val intent = Intent(context, MediaPlaybackService::class.java).apply {
                this.action = action
            }
            return PendingIntent.getService(
                context,
                action.hashCode(),
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        /**
         * The intent that surfaces the player UI.
         *
         * ## Why this is resolved and not written down
         *
         * This and the session-activity [PendingIntent] used to name
         * their target as the string literal `"com.simba.player.PlayerActivity"`.
         * A hardcoded component name is the one kind of dependency that
         * survives every gate: it typechecks, it compiles, it packages, and
         * the only failure is at runtime — `ActivityNotFoundException` when
         * the user taps the notification or PiP resumes. Nothing tells you
         * at build time, which is exactly why it has to not exist.
         *
         * It also made the V21 collapse unsafe *by construction*: the
         * library was naming a class the application was about to delete,
         * so deleting it would have shipped a green build with two dead
         * notification paths in it. That class is now gone.
         *
         * The player host IS the application entry point — playback lives
         * in the single Activity the launcher already opens — so rather
         * than assert a name and keep it in sync, ask Android which
         * component the launcher icon resolves to. `CATEGORY_LAUNCHER` +
         * `setPackage` is the platform's own answer to "what does
         * launching this app do", scoped to this package so it cannot pick
         * up another app's activity.
         *
         * Returns null when the package declares no launchable activity.
         * Callers must degrade rather than invent a component — a
         * [PendingIntent] aimed at a class that may not exist is precisely
         * the bug this replaces.
         */
        private fun hostActivityIntent(context: Context): Intent? {
            val pm = context.packageManager
            val resolvedIntent = try {
                pm.getLaunchIntentForPackage(context.packageName)
            } catch (e: Exception) {
                Log.w(TAG, "getLaunchIntentForPackage(${context.packageName}) failed: ${e.message}")
                null
            }
            if (resolvedIntent != null) {
                return resolvedIntent.apply {
                    flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                    putExtra(EXTRA_FROM_NOTIFICATION, true)
                }
            }

            val launchIntent = Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER)
                .setPackage(context.packageName)
            val className = try {
                pm.resolveActivity(launchIntent, 0)
                    ?.activityInfo?.name
            } catch (e: Exception) {
                Log.w(TAG, "resolveActivity($launchIntent) failed: ${e.message}")
                null
            }

            if (className.isNullOrBlank()) {
                Log.e(
                    TAG,
                    "No launchable activity for ${context.packageName}. The notification " +
                        "body and the lock-screen widget will have no way to surface the " +
                        "player, so they are being built without a target rather than " +
                        "with one that would throw when tapped.",
                )
                return null
            }

            return Intent().apply {
                setClassName(context, className)
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                putExtra(EXTRA_FROM_NOTIFICATION, true)
            }
        }

        /**
         * Build a [PendingIntent] that surfaces the player. Used when the
         * user taps the notification body — returns them to the player if
         * its task is still alive, or launches a fresh instance otherwise.
         *
         * Null when the package declares no launchable activity; see
         * [hostActivityIntent] for why that degrades instead of
         * guessing a component.
         */
        private fun buildContentIntent(context: Context): PendingIntent? {
            val intent = hostActivityIntent(context) ?: return null
            return PendingIntent.getActivity(
                context,
                0,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
    }

    // ── Instance State ─────────────────────────────────────────────────────

    private lateinit var notificationManager: NotificationManager

    /**
     * V20 Phase B: the session is created here and released in this
     * service's `onDestroy`, not in an Activity's.
     */
    private var mediaSession: MediaSessionCompat? = null

    // Cached metadata for the latest notification rebuild.
    private var currentTitle: String = "Simba Player"
    private var currentArtist: String = ""
    private var currentAlbum: String = ""
    private var currentArtworkPath: String = ""

    /**
     * The artwork for the media notification.
     *
     * It owns the rules that keep the notification from taking the process
     * down - see `NotificationArtwork` for the measurement.
     */
    private lateinit var notificationArtwork: NotificationArtwork
    private var currentPosition: Long = 0L
    private var currentDuration: Long = 0L
    private var lastMetadataDurationMs: Long = -1L
    private var isCurrentlyPlaying: Boolean = true
    private var isInForeground: Boolean = false

    // ── Position ticker (V20 Phase C) ──────────────────────────────────────

    /**
     * This service owns its own 1Hz position ticker.
     *
     * It used to be driven by `PlayerActivity`'s
     * `progressUpdateRunnable`, which only ran between that Activity's
     * `onResume` and `onPause`. Once the window went away the tick stopped
     * and `currentPosition` froze: the session's own state kept
     * extrapolating via `speed = 1.0f`, so the system's lock-screen
     * widget looked alive, while the notification's progress bar and this
     * cache went stale. Two clocks disagreeing is worse than one frozen
     * clock, because it reads as a bug in whichever one you are watching.
     *
     * It has to live here. With V20 Phase C, audio no longer opens an
     * Activity at all, so there is frequently nothing left to drive a
     * ticker that lived on an Activity — the notification would simply
     * never move.
     *
     * Reads the engine directly each tick rather than trusting
     * [isCurrentlyPlaying], so a track that ends underneath us (EOF) is
     * noticed instead of being reported as playing forever.
     */
    private data class EngineSnapshot(
        val hasHandle: Boolean,
        val idle: Boolean,
        val paused: Boolean,
        val positionMs: Long,
        val durationMs: Long,
    )

    private val tickerHandler = Handler(Looper.getMainLooper())
    private var tickerRunning = false
    private val tickerProbeInFlight = AtomicBoolean(false)

    /**
     * Dedicated single-thread executor for all synchronous `libmpv` JNI calls
     * made by this service (`mpv_get_property`, `nativePlay`, `nativePause`,
     * `nativeStop`, `nativeSeek`, playlist skip).
     *
     * `mpv_get_property` blocks on `pthread_cond_wait` whenever `libmpv` is
     * opening or buffering a slow network stream. Running it on the Android
     * main looper triggers an ANR (>5 s blocked main thread). All JNI probes
     * now execute here and post lightweight snapshot updates back to the main
     * looper for `MediaSessionCompat` and `NotificationManager`.
     */
    private val engineExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "simba-service-engine").apply { isDaemon = true }
    }

    private val positionTicker = object : Runnable {
        override fun run() {
            if (!tickerRunning) return
            if (!tickerProbeInFlight.compareAndSet(false, true)) {
                // Previous JNI probe is still waiting on libmpv (e.g. slow HTTP open).
                // Skip this tick rather than queuing redundant probes, and check again next second.
                tickerHandler.postDelayed(this, TICK_INTERVAL_MS)
                return
            }
            try {
                engineExecutor.execute {
                    val snapshot = try {
                        if (ptr() == 0L) {
                            EngineSnapshot(
                                hasHandle = false,
                                idle = true,
                                paused = true,
                                positionMs = currentPosition,
                                durationMs = currentDuration,
                            )
                        } else {
                            val idle = engineFlag("idle-active")
                            val paused = if (idle) true else engineFlag("pause")
                            val pos = if (idle) currentPosition else enginePropertyMs("time-pos")
                            val dur = if (idle) currentDuration else enginePropertyMs("duration")
                            EngineSnapshot(
                                hasHandle = true,
                                idle = idle,
                                paused = paused,
                                positionMs = pos,
                                durationMs = dur,
                            )
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "position ticker probe failed: ${e.message}")
                        null
                    } finally {
                        tickerProbeInFlight.set(false)
                    }

                    tickerHandler.post {
                        applyTickerSnapshot(snapshot)
                    }
                }
            } catch (e: Exception) {
                tickerProbeInFlight.set(false)
                Log.w(TAG, "position ticker dispatch failed: ${e.message}")
            }
        }
    }

    private fun applyTickerSnapshot(snapshot: EngineSnapshot?) {
        if (!tickerRunning) return
        if (snapshot == null) {
            tickerHandler.postDelayed(positionTicker, TICK_INTERVAL_MS)
            return
        }
        if (!snapshot.hasHandle) {
            // Engine torn down under us. Stop instead of spinning at
            // 1Hz against a dead handle for as long as the service lives.
            Log.w(TAG, "position ticker stopping: no engine handle")
            tickerRunning = false
            return
        }
        if (snapshot.idle) {
            // Nothing is loaded or the file reached its end. Publishing
            // PLAYING here is how "the notification says it is playing
            // and nothing is audible" happens.
            Log.i(TAG, "position ticker: engine idle, publishing stopped state")
            tickerRunning = false
            publishPlaybackState(
                playing = false,
                state = PlaybackStateCompat.STATE_STOPPED,
                positionMsOverride = snapshot.positionMs,
                durationMsOverride = snapshot.durationMs,
            )
            notificationManager.notify(NOTIFICATION_ID, buildNotification())
            return
        }
        val wasPlaying = isCurrentlyPlaying
        isCurrentlyPlaying = !snapshot.paused
        publishPlaybackState(
            playing = !snapshot.paused,
            positionMsOverride = snapshot.positionMs,
            durationMsOverride = snapshot.durationMs,
        )
        if (snapshot.paused && wasPlaying) {
            detachForegroundForSwipeDismiss()
        } else if (!snapshot.paused && !isInForeground) {
            ensureForeground()
        } else {
            notificationManager.notify(NOTIFICATION_ID, buildNotification())
        }
        tickerHandler.postDelayed(positionTicker, TICK_INTERVAL_MS)
    }

    private fun startTicker() {
        if (tickerRunning) return
        tickerRunning = true
        tickerHandler.postDelayed(positionTicker, TICK_INTERVAL_MS)
        Log.i(TAG, "position ticker started (interval=${TICK_INTERVAL_MS}ms)")
    }

    private fun stopTicker(reason: String) {
        if (!tickerRunning) return
        tickerRunning = false
        tickerHandler.removeCallbacks(positionTicker)
        Log.i(TAG, "position ticker stopped ($reason)")
    }

    // ── Lifecycle ──────────────────────────────────────────────────────────

    override fun onCreate() {
        super.onCreate()
        instance = this
        notificationManager = getSystemService(NotificationManager::class.java)
        createNotificationChannel()
        notificationArtwork = NotificationArtwork(resources)
        createMediaSession()
        Log.i(TAG, "MediaPlaybackService created (session owned by service)")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_HEADLESS -> handleStartHeadless(intent)
            ACTION_UPDATE -> handleUpdate(intent)
            ACTION_STOP -> handleStop()
            else -> handleStart(intent)
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * When the user explicitly swipes the app away from Recents, always stop
     * libmpv playback, release the MediaSession, and remove the notification
     * immediately so neither ghost audio nor a lingering media card remains.
     * (Normal Home-button backgrounding does NOT trigger `onTaskRemoved`, so
     * background audio playback continues uninterrupted while minimized.)
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        Log.i(TAG, "Task removed — stopping playback, releasing session, and removing notification")
        handleStop()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        // Media3 puts player + session release in the *service's*
        // onDestroy. Doing it in an Activity's is what tied the session's
        // lifetime to a window.
        stopTicker("service destroyed")
        PlaybackPowerAndFocusManager.release()
        engineExecutor.shutdown()
        if (::notificationArtwork.isInitialized) notificationArtwork.release()
        releaseMediaSession()
        isRunning = false
        instance = null
        notificationManager.cancel(NOTIFICATION_ID)
        Log.i(TAG, "MediaPlaybackService destroyed")
        super.onDestroy()
    }

    // ── Session ownership ──────────────────────────────────────────────────

    /**
     * The full transport set, issued against the process-global engine.
     *
     * Every handler reads the handle at the moment of use via
     * [PlaybackHost] rather than caching it — a cached copy is what let
     * an Activity's controls go silently dead after a destroy/re-create.
     */
    private fun createMediaSession() {
        val callback = object : MediaSessionCompat.Callback() {
            override fun onPlay() {
                commandAsync("onPlay") { handle -> MPVLib.nativePlay(handle) }
                publishPlaybackState(playing = true)
                ensureForeground()
                startTicker()
            }

            override fun onPause() {
                commandAsync("onPause") { handle -> MPVLib.nativePause(handle) }
                publishPlaybackState(playing = false)
                detachForegroundForSwipeDismiss()
                stopTicker("paused")
            }

            override fun onStop() {
                handleStop()
            }

            override fun onSkipToNext() {
                MpvBridgeModule.emitMediaSessionAction("next")
                commandAsync("onSkipToNext") { handle ->
                    val count = MPVLib.nativeGetProperty(handle, "playlist-count")
                        .trim().trim('"').toIntOrNull() ?: 0
                    if (count > 1) {
                        MPVLib.nativePlaylistNext(handle)
                    }
                }
                publishPlaybackState(playing = true)
                startTicker()
            }

            override fun onSkipToPrevious() {
                MpvBridgeModule.emitMediaSessionAction("previous")
                commandAsync("onSkipToPrevious") { handle ->
                    val count = MPVLib.nativeGetProperty(handle, "playlist-count")
                        .trim().trim('"').toIntOrNull() ?: 0
                    if (count > 1) {
                        MPVLib.nativePlaylistPrev(handle)
                    }
                }
                publishPlaybackState(playing = true)
                startTicker()
            }

            override fun onFastForward() {
                commandAsync("onFastForward") { handle ->
                    MPVLib.nativeSeekRelative(handle, 10.0)
                }
                val nextPos = (currentPosition + 10_000L).let {
                    if (currentDuration > 0L) it.coerceAtMost(currentDuration) else it
                }
                publishPlaybackState(playing = isCurrentlyPlaying, positionMsOverride = nextPos)
            }

            override fun onRewind() {
                commandAsync("onRewind") { handle ->
                    MPVLib.nativeSeekRelative(handle, -10.0)
                }
                val nextPos = (currentPosition - 10_000L).coerceAtLeast(0L)
                publishPlaybackState(playing = isCurrentlyPlaying, positionMsOverride = nextPos)
            }

            override fun onSeekTo(pos: Long) {
                if (pos >= 0L) {
                    currentPosition = pos
                    commandAsync("onSeekTo($pos)") { handle ->
                        MPVLib.nativeSeek(handle, pos.toDouble() / 1000.0)
                    }
                    publishPlaybackState(playing = isCurrentlyPlaying, positionMsOverride = pos)
                }
            }
        }

        val session = MediaSessionCompat(this, TAG).apply {
            setFlags(
                MediaSessionCompat.FLAG_HANDLES_MEDIA_BUTTONS or
                    MediaSessionCompat.FLAG_HANDLES_TRANSPORT_CONTROLS,
            )
            setCallback(callback)
            // Tapping the lock-screen widget should surface the player.
            //
            // Resolved from the manifest rather than hardcoded — see
            // `hostActivityIntent`. `setSessionActivity(null)` is the
            // documented "this session has no UI target" value, so an
            // unresolvable host degrades to a widget that simply does not
            // offer a tap target instead of one that throws when tapped.
            hostActivityIntent(this@MediaPlaybackService)?.let { hostIntent ->
                setSessionActivity(
                    PendingIntent.getActivity(
                        this@MediaPlaybackService,
                        0,
                        hostIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                    ),
                )
            }
            isActive = true
        }
        mediaSession = session
        publishPlaybackState(playing = true)
        Log.i(TAG, "MediaSession created and owned by the service")
    }

    private fun releaseMediaSession() {
        val session = mediaSession ?: return
        try {
            session.isActive = false
            session.release()
            Log.i(TAG, "MediaSession released")
        } catch (e: Exception) {
            Log.w(TAG, "releaseMediaSession: ${e.message}", e)
        } finally {
            mediaSession = null
        }
    }

    /**
     * Dispatch a `libmpv` transport command onto [engineExecutor] so the main
     * looper never blocks on `mpv_command` / `mpv_get_property` while `libmpv`
     * is busy opening a slow network stream.
     */
    private fun commandAsync(label: String, block: (Long) -> Unit) {
        if (ptr() == 0L) {
            Log.w(TAG, "MediaSession.$label ignored: no engine handle")
            return
        }
        try {
            engineExecutor.execute {
                val handle = ptr()
                if (handle == 0L) {
                    Log.w(TAG, "MediaSession.$label skipped on worker: engine handle gone")
                    return@execute
                }
                try {
                    block(handle)
                } catch (e: Exception) {
                    Log.w(TAG, "MediaSession.$label threw ${e.message}", e)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "MediaSession.$label dispatch failed: ${e.message}")
        }
    }

    private fun ptr(): Long = PlaybackHost.handle()

    private fun enginePropertyMs(name: String): Long {
        val handle = ptr()
        if (handle == 0L) return 0L
        return try {
            MPVLib.nativeGetProperty(handle, name).trim().toDoubleOrNull()?.times(1000.0)?.toLong() ?: 0L
        } catch (_: Exception) {
            0L
        }
    }

    private fun engineProperty(name: String): String {
        val handle = ptr()
        if (handle == 0L) return ""
        return try {
            MPVLib.nativeGetProperty(handle, name).trim()
        } catch (_: Exception) {
            ""
        }
    }

    /**
     * mpv renders boolean properties as the strings `"yes"` / `"no"`.
     *
     * Anything else — empty, `"null"`, a parse error — is reported as
     * `false`, because "I could not read this" must not be mistaken for
     * "this is true". A ticker's whole job is to be trustworthy.
     */
    private fun engineFlag(name: String): Boolean {
        val raw = engineProperty(name).trim()
        return raw.equals("true", ignoreCase = true) || raw.equals("yes", ignoreCase = true)
    }

    /**
     * Push the current transport state into the session using cached or
     * worker-supplied position/duration values (never calls `mpv_get_property`
     * synchronously on the Android main thread).
     */
    private fun publishPlaybackState(
        playing: Boolean,
        state: Int = if (playing) PlaybackStateCompat.STATE_PLAYING else PlaybackStateCompat.STATE_PAUSED,
        positionMsOverride: Long? = null,
        durationMsOverride: Long? = null,
    ) {
        val session = mediaSession ?: return
        val positionMs = positionMsOverride ?: currentPosition
        val playbackSpeed = if (playing) 1.0f else 0.0f
        val builder = PlaybackStateCompat.Builder()
            .setActions(
                PlaybackStateCompat.ACTION_PLAY or
                    PlaybackStateCompat.ACTION_PAUSE or
                    PlaybackStateCompat.ACTION_PLAY_PAUSE or
                    PlaybackStateCompat.ACTION_STOP or
                    PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
                    PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or
                    PlaybackStateCompat.ACTION_FAST_FORWARD or
                    PlaybackStateCompat.ACTION_REWIND or
                    // Advertised, so the notification's progress bar is
                    // genuinely seekable rather than a decoration.
                    PlaybackStateCompat.ACTION_SEEK_TO,
            )
            .setState(state, positionMs, playbackSpeed)
        session.setPlaybackState(builder.build())

        // Keep the notification's own cache in step so its progress bar
        // and play/pause glyph reflect reality rather than optimism.
        currentPosition = positionMs
        if (durationMsOverride != null && durationMsOverride > 0L) {
            currentDuration = durationMsOverride
        }
        val wasPlaying = isCurrentlyPlaying
        isCurrentlyPlaying = playing
        if (playing && !wasPlaying) {
            PlaybackPowerAndFocusManager.requestPlaybackFocus(this)
        } else if (!playing && wasPlaying) {
            PlaybackPowerAndFocusManager.onPlaybackPaused()
        }

        // Publish METADATA_KEY_DURATION as soon as libmpv learns the real
        // duration (often 0 during initial HTTP open in handleStart).
        if (currentDuration > 0L && currentDuration != lastMetadataDurationMs) {
            publishCurrentMetadata()
        }
    }

    private fun ensureForeground() {
        if (isInForeground) {
            notificationManager.notify(NOTIFICATION_ID, buildNotification())
            return
        }
        try {
            startForeground(NOTIFICATION_ID, buildNotification())
            isInForeground = true
        } catch (e: Exception) {
            Log.w(
                TAG,
                "startForeground not allowed in current state; falling back to notify: ${e.message}",
            )
            isInForeground = false
            notificationManager.notify(NOTIFICATION_ID, buildNotification())
        }
    }

    /**
     * Detaches the foreground service lock when paused so Android allows the
     * user to swipe away the MediaStyle notification (standard in Spotify,
     * YouTube Music, and VLC). Swiping triggers `setDeleteIntent(ACTION_STOP)`.
     */
    private fun detachForegroundForSwipeDismiss() {
        if (isInForeground) {
            try {
                stopForeground(STOP_FOREGROUND_DETACH)
            } catch (e: Exception) {
                Log.w(TAG, "stopForeground(DETACH) failed: ${e.message}")
            }
            isInForeground = false
        }
        notificationManager.notify(NOTIFICATION_ID, buildNotification())
    }

    private fun publishCurrentMetadata(mediaUri: String = "", displaySubtitle: String = "") {
        val session = mediaSession ?: return
        val durationMs = currentDuration
        lastMetadataDurationMs = durationMs
        val builder = MediaMetadataCompat.Builder()
            .putString(MediaMetadataCompat.METADATA_KEY_TITLE, currentTitle)
            .putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_TITLE, currentTitle)
        if (currentArtist.isNotBlank()) {
            builder.putString(MediaMetadataCompat.METADATA_KEY_ARTIST, currentArtist)
        }
        if (currentAlbum.isNotBlank()) {
            builder.putString(MediaMetadataCompat.METADATA_KEY_ALBUM, currentAlbum)
        }
        if (displaySubtitle.isNotBlank()) {
            builder.putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_SUBTITLE, displaySubtitle)
        }
        if (mediaUri.isNotBlank()) {
            builder.putString(MediaMetadataCompat.METADATA_KEY_MEDIA_URI, mediaUri)
        }
        if (durationMs > 0L) builder.putLong(MediaMetadataCompat.METADATA_KEY_DURATION, durationMs)
        session.setMetadata(builder.build())
    }

    private fun applyMetadata(
        title: String,
        artist: String,
        album: String,
        artworkPath: String,
        mediaUri: String,
        displaySubtitle: String,
    ) {
        if (title.isNotBlank()) currentTitle = title
        currentArtist = artist
        currentAlbum = album
        setArtworkPath(artworkPath)
        lastMetadataDurationMs = -1L
        publishCurrentMetadata(mediaUri, displaySubtitle)
        notificationManager.notify(NOTIFICATION_ID, buildNotification())
    }

    // ── Action Handlers ────────────────────────────────────────────────────

    private fun handleStartHeadless(intent: Intent) {
        val extras = intent.extras
        val streamUrl = extras?.getString(EXTRA_STREAM_URL)?.trim().orEmpty()
        if (streamUrl.isBlank()) {
            Log.w(TAG, "handleStartHeadless ignored: empty streamUrl")
            ensureForeground()
            handleStop()
            return
        }

        currentTitle = extras?.getString(EXTRA_TITLE)?.takeIf { it.isNotBlank() } ?: "Simba Player"
        currentArtist = extras?.getString(EXTRA_ARTIST) ?: ""
        currentAlbum = extras?.getString(EXTRA_ALBUM) ?: ""
        setArtworkPath(extras?.getString(EXTRA_ARTWORK_PATH) ?: "")
        val startPositionMs = (extras?.getLong(EXTRA_START_POSITION_MS, 0L) ?: 0L).coerceAtLeast(0L)
        currentPosition = startPositionMs
        currentDuration = (extras?.getLong(EXTRA_DURATION_MS, 0L) ?: 0L).coerceAtLeast(0L)
        val headersJson = extras?.getString(EXTRA_HEADERS_JSON) ?: ""

        isCurrentlyPlaying = true
        isRunning = true
        applyMetadata(currentTitle, currentArtist, currentAlbum, currentArtworkPath, streamUrl, "")
        // Always call startForeground() synchronously to satisfy Android 12+ FGS rules.
        ensureForeground()
        PlaybackPowerAndFocusManager.requestPlaybackFocus(this)
        publishPlaybackState(
            playing = true,
            positionMsOverride = currentPosition,
            durationMsOverride = currentDuration,
        )

        engineExecutor.execute {
            val handle = MpvEngineBootstrap.ensureInitialized(applicationContext)
            if (handle == 0L) {
                Log.e(TAG, "handleStartHeadless failed: could not initialize libmpv")
                tickerHandler.post { handleStop() }
                return@execute
            }
            try {
                // Pure audio mode: skip video track decode overhead in headless service.
                MPVLib.nativeSetProperty(handle, "vid", "no")
                val headerOpts = MpvFileOptions.buildLoadFileOptions(
                    MpvFileOptions.parseHeaders(headersJson),
                )
                val optionParts = mutableListOf<String>()
                if (!headerOpts.isNullOrBlank()) {
                    optionParts.add(headerOpts)
                }
                if (startPositionMs >= 1000L) {
                    val startSec = String.format(java.util.Locale.US, "%.2f", startPositionMs / 1000.0)
                    optionParts.add("start=$startSec")
                }
                if (optionParts.isNotEmpty()) {
                    MPVLib.nativeLoadFileWithOptions(handle, streamUrl, optionParts.joinToString(","))
                } else {
                    MPVLib.nativeLoadFile(handle, streamUrl)
                }
                MPVLib.nativePlay(handle)
                tickerHandler.post {
                    if (isRunning) startTicker()
                }
                Log.i(TAG, "Headless audio playback started: title='$currentTitle' startMs=$startPositionMs")
            } catch (e: Exception) {
                Log.e(TAG, "handleStartHeadless playback error: ${e.message}", e)
                tickerHandler.post { handleStop() }
            }
        }
    }

    private fun handleStart(intent: Intent?) {
        val extras = intent?.extras
        currentTitle = extras?.getString(EXTRA_TITLE) ?: "Simba Player"
        currentArtist = extras?.getString(EXTRA_ARTIST) ?: ""
        currentAlbum = extras?.getString(EXTRA_ALBUM) ?: ""
        setArtworkPath(extras?.getString(EXTRA_ARTWORK_PATH) ?: "")
        currentPosition = extras?.getLong(EXTRA_POSITION_MS, 0L) ?: 0L
        currentDuration = extras?.getLong(EXTRA_DURATION_MS, 0L) ?: 0L
        isCurrentlyPlaying = extras?.getBoolean(EXTRA_IS_PLAYING, true) ?: true
        isRunning = true
        applyMetadata(currentTitle, currentArtist, currentAlbum, currentArtworkPath, "", "")
        // Android 8+ requires calling startForeground() within 5s whenever the
        // service is started via startForegroundService(), even if autoPlay=false.
        // Promote first, then immediately detach if paused so swipe-dismiss works.
        ensureForeground()
        if (isCurrentlyPlaying) {
            PlaybackPowerAndFocusManager.requestPlaybackFocus(this)
        } else {
            detachForegroundForSwipeDismiss()
            PlaybackPowerAndFocusManager.onPlaybackPaused()
        }
        // Phase C: the engine has already been handed the file by the
        // caller before this intent was built, so the ticker starts
        // against a live engine rather than an empty one.
        if (isCurrentlyPlaying) startTicker() else stopTicker("start without autoplay")
        Log.i(
            TAG,
            "Media playback started: title='$currentTitle' artist='$currentArtist' playing=$isCurrentlyPlaying",
        )
    }

    private fun handleUpdate(intent: Intent) {
        val extras = intent.extras ?: return
        extras.getString(EXTRA_TITLE)?.let { currentTitle = it }
        extras.getString(EXTRA_ARTIST)?.let { currentArtist = it }
        extras.getString(EXTRA_ALBUM)?.let { currentAlbum = it }
        extras.getString(EXTRA_ARTWORK_PATH)?.let { setArtworkPath(it) }
        extras.getLong(EXTRA_POSITION_MS, -1L).let { if (it >= 0L) currentPosition = it }
        extras.getLong(EXTRA_DURATION_MS, -1L).let { if (it >= 0L) currentDuration = it }
        extras.getBoolean(EXTRA_IS_PLAYING, isCurrentlyPlaying)?.also { isCurrentlyPlaying = it }
        if (isCurrentlyPlaying) {
            ensureForeground()
            PlaybackPowerAndFocusManager.requestPlaybackFocus(this)
        } else {
            detachForegroundForSwipeDismiss()
            PlaybackPowerAndFocusManager.onPlaybackPaused()
        }
        Log.d(TAG, "Media playback updated: position=$currentPosition playing=$isCurrentlyPlaying")
    }

    private fun handleStop() {
        stopTicker("stop command")
        isCurrentlyPlaying = false
        PlaybackPowerAndFocusManager.release()
        commandAsync("notification-stop") { handle ->
            MPVLib.nativeStop(handle)
        }
        publishPlaybackState(playing = false, state = PlaybackStateCompat.STATE_STOPPED)
        releaseMediaSession()
        isInForeground = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        notificationManager.cancel(NOTIFICATION_ID)
        stopSelf()
    }

    // ── Notification Channel (Android 8+) ──────────────────────────────────

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Media Playback",
                // Low = no sound on post, shows in shade — required for
                // a media notification to be persistent without
                // interrupting the user.
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Persistent playback controls for Simba Player"
                setShowBadge(false)
                lockscreenVisibility = NotificationCompat.VISIBILITY_PUBLIC
            }
            notificationManager.createNotificationChannel(channel)
        }
    }

    // ── Notification Building ──────────────────────────────────────────────

    private fun buildNotification(): Notification {
        // Never null. `setContentText(null)` renders the literal string
        // "null" in the MediaStyle subtitle when artist and album are both
        // blank - which is every untagged file. An untagged item should
        // show nothing, not the word "null".
        val subtitle = when {
            currentArtist.isNotBlank() && currentAlbum.isNotBlank() ->
                "$currentArtist • $currentAlbum"
            currentArtist.isNotBlank() -> currentArtist
            currentAlbum.isNotBlank() -> currentAlbum
            else -> ""
        }

        // A FRESH bitmap for this build. The framework shares the icon
        // bitmap it is handed, so handing it the same instance twice is
        // what aborted the process - see `NotificationArtwork`.
        val artworkBitmap = notificationArtwork.bitmapForNotification()

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setLargeIcon(artworkBitmap)
            .setContentTitle(currentTitle)
            .setContentText(subtitle)
            .setContentIntent(buildContentIntent(this))
            .setDeleteIntent(buildActionIntent(this, ACTION_STOP))
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(isCurrentlyPlaying)
            .setShowWhen(false)
            .setSilent(true)
            .setOnlyAlertOnce(true)

        // MediaStyle points at *this service's own* session — no token
        // has to be handed in by an Activity any more.
        //
        // No manual actions are added here, deliberately.
        //
        // Once a MediaStyle carries a session token, the system renders
        // the transport controls from `session.playbackState.actions` and
        // routes taps to the session callback. Adding our own on top
        // produced TWO overlapping control sets on device - two
        // play-looking buttons and an ambiguous tap target - which is
        // exactly the "control that may or may not be the real one"
        // ambiguity this class was rewritten to remove.
        //
        // The session advertises PLAY / PAUSE / PLAY_PAUSE / STOP /
        // SKIP_TO_NEXT / SKIP_TO_PREVIOUS / SEEK_TO, so every control we
        // need is already rendered and already wired to a real command.
        // Stop additionally gets the MediaStyle cancel button below.
        val session = mediaSession
        // Do NOT call setShowActionsInCompactView(...) here: builder has 0
        // manual actions (transport buttons come from the MediaSession token),
        // and passing action indices with an empty actions list crashes
        // Android 11 and below with IllegalArgumentException (action 0 out of
        // bounds, max -1).
        val mediaStyle = androidx.media.app.NotificationCompat.MediaStyle()
            .setShowCancelButton(true)
            .setCancelButtonIntent(buildActionIntent(this, ACTION_STOP))
        if (session != null) {
            mediaStyle.setMediaSession(session.sessionToken)
        }
        builder.setStyle(mediaStyle)

        // Progress bar. Seekable now, because the session advertises
        // ACTION_SEEK_TO - which is what makes the system render this
        // seekable rather than as decoration.
        if (currentDuration > 0L) {
            builder.setProgress(
                currentDuration.toInt(),
                currentPosition.toInt(),
                false, // determinate
            )
        }

        return builder.build()
    }

    // ── Artwork ────────────────────────────────────────────────────────────

    /**
     * Point the notification at an artwork path.
     *
     * The artwork is told about the path HERE, in one place, so it can be
     * fetched OFF the notification thread. Telling it in the notification
     * builder instead would fetch the image while the notification is being
     * built - once a second.
     */
    private fun setArtworkPath(path: String) {
        currentArtworkPath = path
        notificationArtwork.request(path)
    }
}
