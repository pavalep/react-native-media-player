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

/**
 * Single-responsibility coordinator for Android playback hardware & OS
 * contracts owned by [MediaPlaybackService]:
 *
 * 1. **Audio Focus & Ducking** (`AUDIOFOCUS_GAIN` / `LOSS` / `LOSS_TRANSIENT`
 *    / `LOSS_TRANSIENT_CAN_DUCK`) so phone calls, voice notes, other media
 *    apps, and GPS navigation prompts pause or duck playback cleanly and
 *    resume afterward.
 * 2. **`ACTION_AUDIO_BECOMING_NOISY`** dynamic receiver (registered ONLY while
 *    actively playing) so unplugging wired headphones or disconnecting
 *    Bluetooth earbuds immediately pauses playback instead of blasting the
 *    phone speaker.
 * 3. **CPU `PARTIAL_WAKE_LOCK` + `WifiLock`** acquired ONLY while playing
 *    (with a 4-hour safety timeout) and released immediately on pause, stop,
 *    or service destruction so screen-off streaming survives Doze without
 *    ever leaking a stuck wake lock.
 */
internal class PlaybackPowerAndFocusManager(
    private val context: Context,
    private val onPauseRequested: () -> Unit,
    private val onResumeRequested: () -> Unit,
    private val onDuckRequested: (ducked: Boolean) -> Unit,
) {
    private val appContext = context.applicationContext
    private val audioManager =
        appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val powerManager =
        appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
    private val wifiManager =
        appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager

    private var hasAudioFocus = false
    private var resumeOnFocusGain = false
    private var isDucked = false
    private var noisyReceiverRegistered = false

    private var focusRequest: AudioFocusRequest? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                hasAudioFocus = false
                resumeOnFocusGain = false
                if (isDucked) {
                    isDucked = false
                    onDuckRequested(false)
                }
                onPauseRequested()
                abandonFocusOnly()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                hasAudioFocus = false
                resumeOnFocusGain = true
                onPauseRequested()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                if (!isDucked) {
                    isDucked = true
                    onDuckRequested(true)
                }
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                hasAudioFocus = true
                if (isDucked) {
                    isDucked = false
                    onDuckRequested(false)
                }
                if (resumeOnFocusGain) {
                    resumeOnFocusGain = false
                    onResumeRequested()
                }
            }
        }
    }

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                Log.i(TAG, "AUDIO_BECOMING_NOISY received — auto-pausing playback")
                resumeOnFocusGain = false
                onPauseRequested()
            }
        }
    }

    /**
     * Call when playback transitions to active playing. Requests audio focus,
     * registers the noisy-audio receiver, and acquires CPU/Wi-Fi locks.
     */
    fun onPlaybackStarted() {
        resumeOnFocusGain = false
        if (isDucked) {
            isDucked = false
            onDuckRequested(false)
        }
        requestAudioFocus()
        registerNoisyReceiver()
        acquireLocks()
    }

    /**
     * Call when playback transitions to paused. Releases CPU/Wi-Fi locks and
     * unregisters the noisy-audio receiver immediately. Keeps audio focus ONLY
     * if we paused for a transient interruption (`resumeOnFocusGain == true`).
     */
    fun onPlaybackPaused() {
        unregisterNoisyReceiver()
        releaseLocks()
        if (!resumeOnFocusGain) {
            abandonFocusOnly()
        }
    }

    /**
     * Call on stop or service teardown. Unconditionally releases all focus,
     * receivers, and power locks.
     */
    fun release() {
        resumeOnFocusGain = false
        if (isDucked) {
            isDucked = false
            onDuckRequested(false)
        }
        unregisterNoisyReceiver()
        releaseLocks()
        abandonFocusOnly()
    }

    private fun requestAudioFocus() {
        val am = audioManager ?: return
        if (hasAudioFocus) return
        try {
            val result = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(attrs)
                    .setAcceptsDelayedFocusGain(false)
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
        } catch (e: Exception) {
            Log.w(TAG, "requestAudioFocus failed: ${e.message}")
        }
    }

    private fun abandonFocusOnly() {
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

    private fun registerNoisyReceiver() {
        if (noisyReceiverRegistered) return
        try {
            val filter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
            ContextCompat.registerReceiver(
                appContext,
                noisyReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            noisyReceiverRegistered = true
        } catch (e: Exception) {
            Log.w(TAG, "registerNoisyReceiver failed: ${e.message}")
        }
    }

    private fun unregisterNoisyReceiver() {
        if (!noisyReceiverRegistered) return
        try {
            appContext.unregisterReceiver(noisyReceiver)
        } catch (e: Exception) {
            Log.w(TAG, "unregisterNoisyReceiver failed: ${e.message}")
        } finally {
            noisyReceiverRegistered = false
        }
    }

    private fun acquireLocks() {
        try {
            val pm = powerManager
            if (pm != null) {
                val wl = wakeLock ?: pm.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    WAKE_LOCK_TAG,
                ).apply { setReferenceCounted(false) }.also { wakeLock = it }
                if (!wl.isHeld) {
                    // 4-hour hard safety ceiling so a crash can never leave a stuck wake lock.
                    wl.acquire(WAKE_LOCK_TIMEOUT_MS)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "WakeLock acquire failed (missing WAKE_LOCK permission?): ${e.message}")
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
                val lock = wifiLock ?: wm.createWifiLock(mode, WIFI_LOCK_TAG)
                    .apply { setReferenceCounted(false) }
                    .also { wifiLock = it }
                if (!lock.isHeld) {
                    lock.acquire()
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "WifiLock acquire failed: ${e.message}")
        }
    }

    private fun releaseLocks() {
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

    companion object {
        private const val TAG = "PlaybackPowerAndFocus"
        private const val WAKE_LOCK_TAG = "SimbaPlayer:PlaybackWakeLock"
        private const val WIFI_LOCK_TAG = "SimbaPlayer:PlaybackWifiLock"
        private const val WAKE_LOCK_TIMEOUT_MS = 4L * 60L * 60L * 1000L
    }
}
