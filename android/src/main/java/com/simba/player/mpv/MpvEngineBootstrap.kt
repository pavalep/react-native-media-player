package com.simba.player.mpv

import android.app.ActivityManager
import android.content.Context
import android.util.Log
import com.simba.player.PlaybackHost
import java.io.File

/**
 * Process-wide, thread-safe libmpv engine bootstrapper shared by both
 * [MpvBridgeModule] (UI-driven playback) and [com.simba.player.MediaPlaybackService]
 * (headless cold-start audio playback from Home Screen Widgets / MediaSession).
 *
 * Ensures CA certificates (`mpv/cacert.pem`) and Android hardware metrics are
 * initialized identically regardless of whether the UI or background Service
 * starts playback first.
 */
object MpvEngineBootstrap {
    private const val TAG = "MpvEngineBootstrap"
    private val lock = Any()

    fun prepareCaBundle(context: Context): String {
        val appCtx = context.applicationContext
        val target = File(appCtx.filesDir, "mpv/cacert.pem")
        return try {
            if (!target.exists() || target.length() < 1024L) {
                target.parentFile?.mkdirs()
                appCtx.assets.open("mpv/cacert.pem").use { input ->
                    target.outputStream().use { output -> input.copyTo(output) }
                }
            }
            Log.i(TAG, "[PlaybackTrace][Bootstrap][tls] caFile=${target.absolutePath} bytes=${target.length()}")
            target.absolutePath
        } catch (error: Exception) {
            Log.e(TAG, "[PlaybackTrace][Bootstrap][tls] failed to prepare CA bundle: ${error.message}", error)
            ""
        }
    }

    /**
     * Returns the existing live libmpv handle from [PlaybackHost] if already
     * initialized, or initializes a new process-global instance and publishes
     * it to [PlaybackHost].
     */
    fun ensureInitialized(context: Context): Long {
        val existing = PlaybackHost.handle()
        if (existing != 0L) {
            return existing
        }
        synchronized(lock) {
            val rechecked = PlaybackHost.handle()
            if (rechecked != 0L) {
                return rechecked
            }
            val appCtx = context.applicationContext
            val caFilePath = prepareCaBundle(appCtx)
            val am = appCtx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val memInfo = ActivityManager.MemoryInfo()
            val totalRamMb = try {
                if (am != null) {
                    am.getMemoryInfo(memInfo)
                    memInfo.totalMem / (1024L * 1024L)
                } else {
                    0L
                }
            } catch (_: Exception) {
                0L
            }
            val isLowRam = try {
                am?.isLowRamDevice == true
            } catch (_: Exception) {
                false
            }
            val glEsMajor = try {
                val req = am?.deviceConfigurationInfo?.reqGlEsVersion ?: 0x30000
                (req ushr 16).coerceAtLeast(2)
            } catch (_: Exception) {
                3
            }
            val cpuCores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
            val dm = appCtx.resources?.displayMetrics
            val screenWidthPx = dm?.widthPixels ?: 0
            val screenHeightPx = dm?.heightPixels ?: 0

            val ptr = MPVLib.nativeCreateWithHardwareInfo(
                caFilePath,
                totalRamMb,
                cpuCores,
                screenWidthPx,
                screenHeightPx,
                glEsMajor,
                isLowRam,
            )
            Log.i(
                TAG,
                "[PlaybackTrace][Bootstrap] nativeCreateWithHardwareInfo ptr=$ptr ramMb=$totalRamMb cores=$cpuCores screen=${screenWidthPx}x${screenHeightPx} gles=$glEsMajor lowRam=$isLowRam",
            )
            if (ptr != 0L) {
                PlaybackHost.publishHandle(ptr)
            }
            return ptr
        }
    }
}
