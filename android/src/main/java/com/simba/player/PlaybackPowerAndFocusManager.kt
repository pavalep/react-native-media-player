package com.simba.player

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.simba.player.mpv.MPVLib
import java.util.concurrent.Executors

/**
 * Process-level single-responsibility coordinator for Android Audio Focus,
 * `ACTION_AUDIO_BECOMING_NOISY`, and screen-off CPU/Wi-Fi locks.
 *
 * Lives alongside [PlaybackHost] (rather than solely inside
 * [MediaPlaybackService]) so audio focus works symmetrically across **all**
 * playback entry points — JS UI `play()`/`loadFile()`, lock-screen controls,
 * video playback, and even when `POST_NOTIFICATIONS` is denied:
 *
 * - **Simba playing → Spotify/YouTube plays**: Android delivers
 *   `AUDIOFOCUS_LOSS` → immediately pauses `libmpv`, updates
 *   `MediaPlaybackService` (making the notification swipe-dismissible), and
 *   abandons focus without clearing the user's queue or position.
 * - **Spotify/YouTube playing → Simba plays**: `requestPlaybackFocus()` runs
 *   synchronously right before `MPVLib.nativePlay` / `loadFile`, so Android
 *   pauses Spotify/YouTube before Simba outputs a single sample.
 * - **Phone call / Assistant**: `setAcceptsDelayedFocusGain(true)` handles
 *   `AUDIOFOCUS_REQUEST_DELAYED` and `AUDIOFOCUS_LOSS_TRANSIENT` cleanly,
 *   auto-resuming on `AUDIOFOCUS_GAIN`.
 * - **Google Maps / short prompt**: `AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK`
 *   ducks mpv volume to 20% and restores it on `AUDIOFOCUS_GAIN`.
 * - **Headphone / Bluetooth disconnect**: dynamic
 *   `ACTION_AUDIO_BECOMING_NOISY` receiver pauses immediately.
 */
internal object PlaybackPowerAndFocusManager {
    private const val TAG = "PlaybackPowerAndFocus"
    private const val WAKE_LOCK_TAG = "SimbaPlayer:PlaybackWakeLock"
    private const val WIFI_LOCK_TAG = "SimbaPlayer:PlaybackWifiLock"
    private const val WAKE_LOCK_TIMEOUT_MS = 4L * 60L * 60L * 1000L

    private val lock = Any()
    private val engineExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "simba-focus-engine").apply { isDaemon = true }
    }

    @Volatile
    private var appContext: Context? = null
    private var audioManager: AudioManager? = null
    private var powerManager: PowerManager? = null
    private var wifiManager: WifiManager? = null

    private var hasAudioFocus = false
    private var resumeOnFocusGain = false
    private var isDucked = false
    private var preDuckVolume: Double = 100.0
    private var noisyReceiverRegistered = false

    private var focusRequest: AudioFocusRequest? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private fun ensureInitialized(context: Context) {
        if (appContext != null) return
        val app = context.applicationContext
        appContext = app
        audioManager = app.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        powerManager = app.getSystemService(Context.POWER_SERVICE) as? PowerManager
        wifiManager = app.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    }

    private fun dispatchToEngine(label: String, block: (Long) -> Unit) {
        engineExecutor.execute {
            val handle = PlaybackHost.handle()
            if (handle == 0L) return@execute
            try {
                block(handle)
            } catch (e: Exception) {
                Log.w(TAG, "$label failed: ${e.message}")
            }
        }
    }

    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                synchronized(lock) {
                    hasAudioFocus = false
                    resumeOnFocusGain = false
                    if (isDucked) {
                        isDucked = false
                        dispatchToEngine("focus-unduck") { handle ->
                            MPVLib.nativeSetVolume(handle, preDuckVolume.coerceIn(0.0, 150.0))
                        }
                    }
                    unregisterNoisyReceiverLocked()
                    releaseLocksLocked()
                    abandonFocusLocked()
                }
                dispatchToEngine("focus-loss-pause") { handle -> MPVLib.nativePause(handle) }
                MediaPlaybackService.publishState(playing = false)
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                synchronized(lock) {
                    hasAudioFocus = false
                    resumeOnFocusGain = true
                    unregisterNoisyReceiverLocked()
                    releaseLocksLocked()
                }
                dispatchToEngine("focus-transient-pause") { handle -> MPVLib.nativePause(handle) }
                MediaPlaybackService.publishState(playing = false)
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                val shouldDuck = synchronized(lock) {
                    if (!isDucked) {
                        isDucked = true
                        true
                    } else {
                        false
                    }
                }
                if (shouldDuck) {
                    dispatchToEngine("focus-duck") { handle ->
                        val currentVol = MPVLib.nativeGetVolume(handle)
                        if (currentVol > 0.0) {
                            preDuckVolume = currentVol
                        }
                        MPVLib.nativeSetVolume(handle, (preDuckVolume * 0.2).coerceAtLeast(5.0))
                    }
                }
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                var shouldUnduck = false
                var shouldResume = false
                synchronized(lock) {
                    hasAudioFocus = true
                    if (isDucked) {
                        isDucked = false
                        shouldUnduck = true
                    }
                    if (resumeOnFocusGain) {
                        resumeOnFocusGain = false
                        shouldResume = true
                        registerNoisyReceiverLocked()
                        acquireLocksLocked()
                    }
                }
                if (shouldUnduck) {
                    dispatchToEngine("focus-unduck") { handle ->
                        MPVLib.nativeSetVolume(handle, preDuckVolume.coerceIn(0.0, 150.0))
                    }
                }
                if (shouldResume) {
                    dispatchToEngine("focus-gain-resume") { handle -> MPVLib.nativePlay(handle) }
                    MediaPlaybackService.publishState(playing = true)
                }
            }
        }
    }

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                Log.i(TAG, "AUDIO_BECOMING_NOISY received — auto-pausing playback")
                synchronized(lock) {
                    resumeOnFocusGain = false
                    unregisterNoisyReceiverLocked()
                    releaseLocksLocked()
                }
                dispatchToEngine("noisy-pause") { handle -> MPVLib.nativePause(handle) }
                MediaPlaybackService.publishState(playing = false)
            }
        }
    }

    /**
     * Synchronously requests `AUDIOFOCUS_GAIN` right before starting or
     * resuming playback so other media apps (Spotify, YouTube) pause
     * immediately before Simba emits audio.
     *
     * Returns [AudioManager.AUDIOFOCUS_REQUEST_GRANTED],
     * [AudioManager.AUDIOFOCUS_REQUEST_DELAYED] (e.g. active phone call —
     * caller should keep paused and let `AUDIOFOCUS_GAIN` auto-start), or
     * [AudioManager.AUDIOFOCUS_REQUEST_FAILED].
     */
    fun requestPlaybackFocus(context: Context): Int {
        synchronized(lock) {
            ensureInitialized(context)
            resumeOnFocusGain = false
            if (isDucked) {
                isDucked = false
                dispatchToEngine("focus-unduck") { handle ->
                    MPVLib.nativeSetVolume(handle, preDuckVolume.coerceIn(0.0, 150.0))
                }
            }
            val result = requestAudioFocusLocked()
            when (result) {
                AudioManager.AUDIOFOCUS_REQUEST_GRANTED -> {
                    registerNoisyReceiverLocked()
                    acquireLocksLocked()
                }
                AudioManager.AUDIOFOCUS_REQUEST_DELAYED -> {
                    resumeOnFocusGain = true
                }
            }
            return result
        }
    }

    /**
     * Call when playback transitions to paused. Releases CPU/Wi-Fi locks and
     * unregisters the noisy-audio receiver immediately. Retains audio focus
     * ONLY when waiting for a transient interruption (`resumeOnFocusGain`).
     */
    fun onPlaybackPaused() {
        synchronized(lock) {
            unregisterNoisyReceiverLocked()
            releaseLocksLocked()
            if (!resumeOnFocusGain) {
                abandonFocusLocked()
            }
        }
    }

    /**
     * Call on explicit stop or service teardown. Unconditionally releases all
     * audio focus, receivers, and power locks.
     */
    fun release() {
        synchronized(lock) {
            resumeOnFocusGain = false
            if (isDucked) {
                isDucked = false
                dispatchToEngine("focus-unduck") { handle ->
                    MPVLib.nativeSetVolume(handle, preDuckVolume.coerceIn(0.0, 150.0))
                }
            }
            unregisterNoisyReceiverLocked()
            releaseLocksLocked()
            abandonFocusLocked()
        }
    }

    private fun requestAudioFocusLocked(): Int {
        val am = audioManager ?: return AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        if (hasAudioFocus) return AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        return try {
            val result = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(attrs)
                    .setAcceptsDelayedFocusGain(true)
                    .setWillPauseWhenDucked(false)
                    .setOnAudioFocusChangeListener(focusChangeListener)
                    .build()
                focusRequest = req
                am.requestAudioFocus(req)
            } else {
                @Suppress("DEPRECATION")
                am.requestAudioFocus(
                    focusChangeListener,
                    AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN,
                )
            }
            hasAudioFocus = (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
            result
        } catch (e: Exception) {
            Log.w(TAG, "requestAudioFocus failed: ${e.message}")
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }
    }

    private fun abandonFocusLocked() {
        val am = audioManager ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                focusRequest?.let { am.abandonAudioFocusRequest(it) }
                focusRequest = null
            } else {
                @Suppress("DEPRECATION")
                am.abandonAudioFocus(focusChangeListener)
            }
        } catch (e: Exception) {
            Log.w(TAG, "abandonAudioFocus failed: ${e.message}")
        } finally {
            hasAudioFocus = false
        }
    }

    private fun registerNoisyReceiverLocked() {
        val ctx = appContext ?: return
        if (noisyReceiverRegistered) return
        try {
            val filter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
            ContextCompat.registerReceiver(
                ctx,
                noisyReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            noisyReceiverRegistered = true
        } catch (e: Exception) {
            Log.w(TAG, "registerNoisyReceiver failed: ${e.message}")
        }
    }

    private fun unregisterNoisyReceiverLocked() {
        val ctx = appContext ?: return
        if (!noisyReceiverRegistered) return
        try {
            ctx.unregisterReceiver(noisyReceiver)
        } catch (e: Exception) {
            Log.w(TAG, "unregisterNoisyReceiver failed: ${e.message}")
        } finally {
            noisyReceiverRegistered = false
        }
    }

    private fun acquireLocksLocked() {
        try {
            val pm = powerManager
            if (pm != null) {
                val wl = wakeLock ?: pm.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    WAKE_LOCK_TAG,
                ).apply { setReferenceCounted(false) }.also { wakeLock = it }
                if (!wl.isHeld) {
                    wl.acquire(WAKE_LOCK_TIMEOUT_MS)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "WakeLock acquire failed: ${e.message}")
        }

        try {
            val wm = wifiManager
            if (wm != null) {
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                val lockObj = wifiLock ?: wm.createWifiLock(mode, WIFI_LOCK_TAG)
                    .apply { setReferenceCounted(false) }
                    .also { wifiLock = it }
                if (!lockObj.isHeld) {
                    lockObj.acquire()
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "WifiLock acquire failed: ${e.message}")
        }
    }

    private fun releaseLocksLocked() {
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (e: Exception) {
            Log.w(TAG, "WakeLock release failed: ${e.message}")
        }
        try {
            wifiLock?.let { if (it.isHeld) it.release() }
        } catch (e: Exception) {
            Log.w(TAG, "WifiLock release failed: ${e.message}")
        }
    }
}
