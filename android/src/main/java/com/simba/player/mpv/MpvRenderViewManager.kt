package com.simba.player.mpv

import android.util.Log
import com.facebook.react.module.annotations.ReactModule
import com.facebook.react.uimanager.SimpleViewManager
import com.facebook.react.uimanager.ThemedReactContext
import com.facebook.react.uimanager.annotations.ReactProp
import com.simba.player.PlaybackHost

/**
 * Fabric-facing ViewManager for the mpv rendering SurfaceView.
 *
 * This is what makes the video picture an ordinary child of the React tree
 * instead of a sibling of the React root. React Native then owns:
 *
 *  - **layout.** The view gets a real Yoga measure/layout pass. The previous
 *    path mutated `LayoutParams` directly from Kotlin, which
 *    `react-native-video` documents as a hazard - see its `ExoPlayerView`
 *    `requestLayout()` override: "React Native (Yoga) can sometimes defer
 *    layout passes that are required by ... surface view".
 *  - **z-order.** The surface no longer sits behind an opaque React root, so
 *    no screen has to blank itself around the player.
 *  - **lifecycle.** Mount and unmount are the same events for the surface as
 *    for any other view.
 *
 * The engine is deliberately *not* owned here. Playback control - `pause`,
 * `volume`, `seek`, PiP - belongs to `MpvBridgeModule`, which gives it exactly
 * one writer reachable from anywhere through `usePlayer().commands`. The
 * props below exist so the declarative form `<SimbaVideo paused={...} />` is
 * real rather than decorative; they write the same engine state those commands
 * do, so an app may drive the engine from props, from commands, or from both.
 */
@ReactModule(name = MpvRenderViewManager.REACT_CLASS)
class MpvRenderViewManager : SimpleViewManager<MpvRenderView>() {

  companion object {
    /** Must match `codegenNativeComponent<NativeProps>('SimbaVideoView')`. */
    const val REACT_CLASS = "SimbaVideoView"

    private const val TAG = "MpvRenderViewManager"
  }

  override fun getName(): String = REACT_CLASS

  override fun createViewInstance(reactContext: ThemedReactContext): MpvRenderView {
    val view = MpvRenderView(reactContext)
    // The picture is now a child of the React tree, so this manager is the
    // only thing that knows when one exists. It publishes the view to
    // [MpvRenderViewRegistry], which is what `isSurfaceMounted()` asks —
    // the answer is true by construction instead of by a call nobody makes.
    MpvRenderViewRegistry.register(view)
    // Bind immediately to the exact 64-bit Kotlin Long handle if the engine
    // is already alive (avoids waiting on a JS Double prop round-trip).
    val liveHandle = PlaybackHost.handle()
    if (liveHandle != 0L) {
      view.setNativePtr(liveHandle)
    }
    return view
  }

  /**
   * Bind this surface to an mpv handle.
   *
   * On Android 11+ real ARM64 devices (Scudo allocator with Top-Byte-Ignore
   * pointer tagging, e.g. `0xb400_007a_xxxx_xxxx`), a 64-bit native pointer
   * exceeds IEEE-754 `Double`'s 53-bit mantissa and loses its lower 11 bits
   * when round-tripped through JavaScript. C++'s `NativeMpvReadLease` then
   * rejects the corrupted pointer (`handle_ != g_mpv`), leaving `wid = -1`
   * and `vo = null` (black video with audio playing).
   *
   * Always resolve non-zero binds to the authoritative 64-bit Kotlin `Long`
   * owned by [PlaybackHost.handle] so the exact pointer reaches `libmpv`.
   */
  @ReactProp(name = "nativePtr")
  fun setNativePtr(view: MpvRenderView, nativePtr: Double) {
    val authoritative = PlaybackHost.handle()
    val resolved = if (nativePtr != 0.0 && authoritative != 0L) {
      authoritative
    } else if (authoritative != 0L && view.nativePtrHandle() == 0L) {
      authoritative
    } else {
      nativePtr.toLong()
    }
    view.setNativePtr(resolved)
  }

  /**
   * Declarative pause.
   *
   * Inert while no handle is bound rather than guessing: `setNativePtr` is what
   * binds, and calling mpv with a zero handle throws. A view rendered before
   * the engine exists therefore stays inert until the handle arrives, at which
   * point [MpvRenderView.setNativePtr] rebinds and re-applies the pending
   * props.
   */
  @ReactProp(name = "paused", defaultBoolean = false)
  fun setPaused(view: MpvRenderView, paused: Boolean) {
    view.pendingPaused = paused
    val ptr = view.nativePtrHandle()
    if (ptr == 0L) return
    if (paused) MPVLib.nativePause(ptr) else MPVLib.nativePlay(ptr)
  }

  @ReactProp(name = "muted", defaultBoolean = false)
  fun setMuted(view: MpvRenderView, muted: Boolean) {
    view.pendingMuted = muted
    val ptr = view.nativePtrHandle()
    if (ptr == 0L) return
    MPVLib.nativeSetMuted(ptr, muted)
  }

  /**
   * Volume in mpv's native 0..100 range - the same range
   * `PlayerCommands.setVolume` uses, so a value read from the engine is a value
   * that can be handed straight back to it with no rescaling.
   */
  @ReactProp(name = "volume", defaultFloat = 100f)
  fun setVolume(view: MpvRenderView, volume: Float) {
    view.pendingVolume = volume
    val ptr = view.nativePtrHandle()
    if (ptr == 0L) return
    MPVLib.nativeSetVolume(ptr, volume.toDouble().coerceIn(0.0, 100.0))
  }

  /**
   * How the picture fills this view, as its MODE NAME:
   * `contain` · `cover` · `stretch`.
   *
   * The name crosses the bridge from JS unchanged, because mpv has no
   * fit / fill / stretch enum to send. mpv's `video-zoom` is a **log2 scale
   * factor** (`0` unscaled, `1` twice the size, `2` four times the size), so
   * translating "cover" into it produced a 2x magnified picture — the app's
   * mini-player dock was a hugely zoomed frame.
   *
   * The mapping onto mpv's own properties (`video-zoom` + `keepaspect` +
   * `panscan`) is owned by [ResizeMode], and applied by [MpvRenderView] so a
   * value that arrives before the handle is held and re-applied on bind,
   * instead of being silently lost against an uninitialised mpv instance.
   */
  @ReactProp(name = "resizeMode")
  fun setResizeMode(view: MpvRenderView, resizeMode: String?) {
    view.applyResizeMode(resizeMode)
  }

  /**
   * Release this view's surface binding.
   *
   * Deliberately does **not** destroy the engine: the view never owned it. A
   * React tree can unmount and remount this view freely - a re-parent, a theme
   * change, memory pressure - and playback has to survive that, because the
   * handle belongs to `MpvBridgeModule` and not to this view. Only the
   * surface↔mpv binding is released here.
   */
  override fun onDropViewInstance(view: MpvRenderView) {
    super.onDropViewInstance(view)
    Log.i(TAG, "onDropViewInstance: releasing surface binding, engine untouched")
    view.detachSurfaceForViewDrop()
    // The view is going away, so there is nowhere left to put a video.
    // `isSurfaceMounted()` must go back to answering false — otherwise a
    // control would keep offering "play video" for a picture that is gone.
    MpvRenderViewRegistry.unregister(view)
  }
}