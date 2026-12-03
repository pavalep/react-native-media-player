package com.simba.player.mpv

import android.content.Context
import android.util.Log
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout

/**
 * SurfaceView-backed video renderer that hands an Android Surface to libmpv
 * for video output.
 *
 * Implementation is a deliberate clone of heritage mpv-android's BaseMPVView
 * (https://github.com/mpv-android/mpv-android/blob/master/app/src/main/java/is/xyz/mpv/BaseMPVView.kt)
 * which is the proven reference: mpvKt — a maintained Android media player
 * based on mpv-android that advertises "Smoother PiP" as a headline feature —
 * extends BaseMPVView unchanged and PiP works without any extra hooks.
 *
 * Why SurfaceView and not TextureView (tested both):
 *  - TextureView depends on the activity's view-tree draw pass. When the
 *    Activity pauses for PiP, HWUI suspends draw passes for paused activities
 *    and the TextureView's display layer becomes stale even though the
 *    SurfaceTexture keeps receiving producer buffers. PiP shows black.
 *  - SurfaceView with default z-order (BELOW the activity window) is on a
 *    separate SurfaceFlinger layer that SurfaceFlinger composites directly,
 *    independent of the activity's view-tree draw state. PiP captures it
 *    correctly even while the activity is paused.
 *
 * Why default z-order (NOT setZOrderOnTop / setZOrderMediaOverlay):
 *  - setZOrderOnTop puts the SurfaceView ABOVE the activity window on its
 *    own layer. PiP's VRI compositor samples the activity window content
 *    and does not include this overlay layer.
 *  - setZOrderMediaOverlay places the SurfaceView in the media overlay
 *    layer, also outside the VRI.
 *  - With default z-order, the SurfaceView is composited INTO the activity
 *    window's drawing output, which the VRI samples. This is what mpvKt
 *    uses and is the only configuration that works.
 *
 * Lifecycle:
 *  - surfaceCreated → attachSurface() (force-window=yes)
 *  - surfaceChanged → notify mpv of new size
 *  - surfaceDestroyed → detachSurface() (force-window=no)
 *
 * force-window is sticky-on / sticky-off matched to surface availability —
 * exactly as in BaseMPVView. The view does NOT manually toggle force-window
 * on PiP entry/exit; that is correct because PiP does NOT destroy/recreate
 * the SurfaceHolder for a SurfaceView that remains visible.
 *
 * Phase 6: Constructor widened from `ThemedReactContext` to `Context` so
 * PlayerActivity (which only has an Activity, not a ThemedReactContext) can
 * instantiate it directly. The existing MpvRenderViewManager passes a
 * ThemedReactContext which is a Context, so the change is backward-compatible.
 *
 * Phase 6: Relocated to the `@simba/react-native-media-player` module so
 * PlayerActivity (which lives in the module) can directly instantiate it
 * without crossing the module boundary. MpvRenderViewManager (which stays
 * in the consumer app) references the same FQN and uses the module's copy.
 */
class MpvRenderView(context: Context) : SurfaceView(context),
    SurfaceHolder.Callback {

    private var nativePtr: Long = 0L
    // Surface identity guard — only re-attach if the Surface is new.
    // SurfaceView reuses the same Surface across config changes and PiP
    // transitions, so this is normally a no-op after first attach.
    private var attachedSurface: android.view.Surface? = null

    // ── Props held until a handle exists ─────────────────────────────────
    //
    // React Native sets props as soon as the view is created, which can be
    // before `MpvBridgeModule.initPlayer()` has produced a handle. Writing
    // these straight into mpv at that moment would either throw or be dropped
    // by an uninitialised instance, and the prop would then never take effect
    // — a view that renders before the engine and silently ignores
    // `paused`/`volume` afterwards.
    //
    // So props are recorded here unconditionally and pushed into mpv on the
    // next line that has a handle: either `setNativePtr` or any setter
    // arriving after the handle exists. Both paths re-apply the full set, so
    // ordering between prop arrival and handle arrival stops mattering.
    /** @see MpvRenderViewManager.setPaused */
    var pendingPaused: Boolean = false

    /** @see MpvRenderViewManager.setMuted */
    var pendingMuted: Boolean = false

    /** @see MpvRenderViewManager.setVolume */
    var pendingVolume: Float = 100f

    /**
     * The resize mode, as its NAME, held until a handle exists.
     *
     * The name is what crosses the bridge from JS (`contain` / `cover` /
     * `stretch`); the mpv properties it means are derived by [ResizeMode],
     * which is the only owner of that mapping. Nothing is translated into a
     * zoom here — mpv's `video-zoom` is a log2 scale factor, and "cover" as
     * a zoom factor is a 2x magnification, not a cover.
     */
    private var pendingResizeMode: String = ResizeMode.CONTAIN

    /**
     * The view's rect in **window** coordinates, as of the last layout pass.
     *
     * This is the geometry the PiP source-rect hint is built from. It is
     * cached rather than read on demand because
     * `View.getLocationInWindow()` is a UI-thread API and the PiP code that
     * needs the rect runs on the bridge thread — so the UI thread publishes
     * it here and the bridge thread reads it.
     *
     * A plain field would not do. The writer is the UI thread and the reader
     * is the bridge thread, and without `@Volatile` the reader could see a
     * stale rect — or a half-written one — with nothing in the logs to say
     * so. `@Volatile` makes the publication safe.
     *
     * `null` means "no rect to point at": the view has not been laid out
     * yet, or it has no area. The caller degrades to the platform's no-hint
     * behaviour rather than pointing at a region that does not exist.
     */
    @Volatile
    var cachedWindowBounds: PictureFrame? = null
        private set

    /**
     * The resize mode the engine is ACTUALLY rendering with **right now**.
     *
     * Not the pending one. A `resizeMode` that arrives before the mpv handle
     * exists is recorded and applied later, so publishing the pending value
     * would let the PiP source rect be computed against a mode the engine
     * has never rendered with.
     *
     * `contain` until a mode is applied, because that is the app's default
     * `resizeMode` and the mode this module starts in.
     */
    @Volatile
    var currentResizeMode: String = ResizeMode.CONTAIN
        private set

    /**
     * Whether the picture the engine is rendering with **fills its view**.
     *
     * This is the fact the PiP source rect needs, and it is NOT the zoom: a
     * picture that is magnified still covers every pixel of the view it is
     * drawn in, while a picture that is fitted inside the view leaves
     * letterbox / pillarbox bars that the hint has to describe.
     *
     * `false` (contain — fitted inside the view) until a mode is applied.
     */
    @Volatile
    var currentFillsView: Boolean = false
        private set

    fun nativePtrHandle(): Long = nativePtr

    companion object {
        private const val TAG = "MpvRenderView"
    }

    init {
        holder.addCallback(this)
        layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        )
        // Default z-order (BELOW the activity window) is intentional and
        // required for PiP. Do NOT call setZOrderOnTop or setZOrderMediaOverlay.
        isFocusable = false
        isClickable = false
    }

    // ── Window geometry (the PiP source rect's raw material) ─────────────

    /**
     * Publish the view's rect in window coordinates.
     *
     * Always called from a layout callback, so it runs on the UI thread —
     * which is the only thread allowed to ask a `View` where it is.
     */
    private fun refreshWindowBounds() {
        // `getLocationInWindow()` answers (0, 0) for a view that is not
        // attached to a window yet. That is a lie, and believing it would
        // put the PiP hint in the top-left corner of the screen. No
        // attachment, no rect.
        if (!isAttachedToWindow || width <= 0 || height <= 0) {
            cachedWindowBounds = null
            return
        }
        val location = IntArray(2)
        getLocationInWindow(location)
        val next = PictureFrame(
            location[0],
            location[1],
            location[0] + width,
            location[1] + height,
        )
        val previous = cachedWindowBounds
        cachedWindowBounds = next
        if (previous != null &&
            previous.left == next.left &&
            previous.top == next.top &&
            previous.right == next.right &&
            previous.bottom == next.bottom
        ) {
            // The rect did not move, so the committed PiP params are still
            // current. Layout passes are frequent, and re-committing the
            // params on every one of them would be a binder call per frame.
            return
        }
        // The rect moved, so the PiP params — which carry this rect as the
        // source rect hint the PiP window ANIMATES FROM — are stale. The
        // bridge re-commits them.
        MpvBridgeModule.onPictureBoundsChanged()
    }

    /**
     * Refresh the cached window rect after every layout pass.
     *
     * `super.onLayout(...)` first: the view's own position is only final
     * once the layout pass has run, so the rect is read afterwards.
     */
    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        refreshWindowBounds()
    }

    /** Refresh the cached window rect when the view's size changes. */
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        refreshWindowBounds()
    }

    // ── Bounds (V21) ──────────────────────────────────────────────────────
    //
    // V21 moves the player into the consumer app's single Activity, where
    // the same MpvRenderView must render both fullscreen and as the
    // in-app mini player's live picture.
    //
    // These mutate `LayoutParams` and nothing else. That distinction is
    // the whole point: `removeView`/`addView` would destroy and recreate
    // the Surface, forcing mpv to re-attach and flashing black, whereas a
    // LayoutParams change re-lays-out the existing SurfaceView in place.
    // Because the surface composites BELOW the window, shrinking it to a
    // small rect leaves the React tree drawing normally everywhere else.
    //
    // This is the same mechanism the audio mini bar already relies on.

    /**
     * Place the surface at an absolute rect, in **window** pixels, inside the
     * host window. Used by the in-app mini player.
     *
     * The coordinates are window-relative on purpose. The only thing that
     * knows a view's window rect is the platform, and RN's
     * `measureInWindow` is the JS-side equivalent of the same space — so
     * accepting window pixels makes "measure a view, hand the result over"
     * a straight pass-through with no coordinate-system translation in the
     * middle. The alternative (content-relative margins) looks simpler but
     * silently disagrees with JS by the window inset, which is zero under
     * edge-to-edge and non-zero the moment that is not — a video that lands
     * offset inside its dock, with nothing in the logs.
     *
     * The conversion to content-relative margins happens here, where the
     * container's own window offset is available and exact.
     *
     * Refuses non-positive extents rather than clamping: a zero-sized
     * SurfaceView is an invalid target for libmpv, and silently substituting
     * a default here would hide a real layout bug behind a plausible-looking
     * black frame.
     */
    fun setVideoBounds(x: Int, y: Int, width: Int, height: Int) {
        if (width <= 0 || height <= 0) {
            Log.w(TAG, "setVideoBounds refused ${width}x$height at ($x,$y): extents must be > 0")
            return
        }
        val parent = parent as? ViewGroup
        if (parent == null) {
            Log.w(TAG, "setVideoBounds refused: the surface has no container to position within")
            return
        }
        // Where the container itself starts in window coordinates. Subtracting
        // it turns the caller's window rect into the margin the container
        // expects.
        val containerOffset = IntArray(2)
        parent.getLocationInWindow(containerOffset)
        val left = x - containerOffset[0]
        val top = y - containerOffset[1]

        val lp = frameParams()
        lp.width = width
        lp.height = height
        lp.gravity = Gravity.TOP or Gravity.START
        lp.leftMargin = left
        lp.topMargin = top
        layoutParams = lp
        Log.i(TAG, "setVideoBounds -> ${width}x$height at window($x,$y) = margin($left,$top)")
    }

    /** Expand the surface to fill the host container. */
    fun fillBounds() {
        val lp = frameParams()
        lp.width = FrameLayout.LayoutParams.MATCH_PARENT
        lp.height = FrameLayout.LayoutParams.MATCH_PARENT
        lp.gravity = Gravity.TOP or Gravity.START
        lp.leftMargin = 0
        lp.topMargin = 0
        layoutParams = lp
        Log.i(TAG, "fillBounds -> MATCH_PARENT")
    }

    private fun frameParams(): FrameLayout.LayoutParams =
        (layoutParams as? FrameLayout.LayoutParams)
            ?: FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )

    // ── Surface attachment ─────────────────────────────────────────────────

    override fun surfaceCreated(holder: SurfaceHolder) {
        Log.d(TAG, "surfaceCreated")
        attachSurfaceLocked(holder.surface)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        Log.d(TAG, "surfaceChanged: ${width}x$height")
        if (nativePtr != 0L) {
            MPVLib.setPropertyString(nativePtr, "android-surface-size", "${width}x$height")
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        Log.d(TAG, "surfaceDestroyed")
        detachSurfaceLocked()
    }

    // ── Public API ─────────────────────────────────────────────────────────

    /**
     * Call when the native mpv handle is available.
     */
    fun setNativePtr(ptr: Long) {
        if (nativePtr == ptr && ptr != 0L && attachedSurface != null) {
            return
        }
        nativePtr = ptr
        // New handle — any previously attached surface must be rebound
        // (mpv's wid still points at the previous handle's surface).
        attachedSurface = null
        // Props that arrived before the handle existed were recorded, not
        // applied. Push them now, or the view would render while silently
        // ignoring `paused` / `volume` / `resizeMode`.
        reapplyPendingProps()
        ensureSurfaceAttached("setNativePtr")
    }

    /**
     * Re-push every recorded prop into the now-current mpv instance.
     *
     * Safe to call on each prop change once a handle exists: these are
     * idempotent property writes, not one-shot commands.
     */
    private fun reapplyPendingProps() {
        if (nativePtr == 0L) return
        if (pendingPaused) MPVLib.nativePause(nativePtr) else MPVLib.nativePlay(nativePtr)
        MPVLib.nativeSetMuted(nativePtr, pendingMuted)
        MPVLib.nativeSetVolume(nativePtr, pendingVolume.toDouble().coerceIn(0.0, 100.0))
        applyResizeSettings(ResizeMode.settingsFor(pendingResizeMode))
    }

    /**
     * Record and apply a resize mode.
     *
     * Routed through the pending field so a `resizeMode` prop that lands
     * before the handle exists is not silently lost against an uninitialised
     * instance.
     *
     * The mode's NAME is what arrives here. [ResizeMode] turns it into the
     * mpv properties that mean it.
     */
    fun applyResizeMode(mode: String?) {
        val settings = ResizeMode.settingsFor(mode)
        pendingResizeMode = settings.mode
        if (nativePtr == 0L) return
        applyResizeSettings(settings)
    }

    /**
     * Write the mpv properties a mode means, and publish the state the
     * engine is now rendering with.
     *
     * ALL THREE properties are written every time, because mpv's properties
     * **persist**. Switching from `cover` back to `contain` has to put
     * `panscan` back to `0`, and switching from `stretch` back to `contain`
     * has to put `keepaspect` back to `yes`. Writing only what the new mode
     * "uses" would leave the previous mode's property behind.
     */
    private fun applyResizeSettings(settings: ResizeMode.MpvSettings) {
        if (nativePtr == 0L) return
        MPVLib.setPropertyString(nativePtr, ResizeMode.PROP_VIDEO_ZOOM, settings.videoZoom)
        MPVLib.setPropertyString(nativePtr, ResizeMode.PROP_KEEP_ASPECT, settings.keepAspect)
        MPVLib.setPropertyString(nativePtr, ResizeMode.PROP_PANSCAN, settings.panScan)
        // Applied, so it is current. A mode recorded WITHOUT a handle is
        // not published here — it is published by `reapplyPendingProps`, at
        // the moment it actually reaches the engine.
        currentResizeMode = settings.mode
        currentFillsView = settings.fillsView
    }

    /**
     * Release this view's surface binding without touching the engine.
     *
     * Called when React unmounts the view. The engine outlives the view by
     * design — it belongs to `MpvBridgeModule` — so a React re-parent, theme
     * change or memory-pressure remount must not interrupt playback. Only the
     * surface↔mpv edge is released, and `ensureSurfaceAttached` re-establishes
     * it on the next bind.
     *
     * Distinct from [cleanup], which additionally clears the handle and is
     * reserved for the engine being destroyed.
     */
    fun detachSurfaceForViewDrop() {
        detachSurfaceLocked()
    }

    /**
     * React Native's layout pass can leave a `SurfaceView`'s Surface at a stale
     * size, because Yoga and the Surface lifecycle are driven independently.
     * `react-native-video` hits the same problem and fixes it the same way -
     * see its `ExoPlayerView.requestLayout()`, which posts a second
     * measure/layout so "the internal views receive the final size".
     *
     * Without this, `surfaceChanged` can report the previous geometry and mpv
     * renders at the wrong size - or at 0x0 - which looks exactly like the
     * black-video bug and produces no error anywhere.
     */
    private val layoutSync = Runnable {
        measure(
            MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY)
        )
        layout(left, top, right, bottom)
    }

    override fun requestLayout() {
        super.requestLayout()
        post(layoutSync)
    }

    /**
     * Show or hide the surface.
     *
     * [View.GONE] for audio-only playback: mpv keeps running audio with no
     * render target, which is the correct configuration.
     *
     * Flipping back to [View.VISIBLE] re-evaluates the surface binding, so a
     * GONE → VISIBLE transition (audio mini player → video mini player) does
     * not need the caller to know anything about Surface lifetimes.
     */
    fun setSurfaceVisible(visible: Boolean) {
        val target = if (visible) View.VISIBLE else View.GONE
        if (visibility == target) return
        Log.i(TAG, "setSurfaceVisible(visible=$visible)")
        visibility = target
        if (visible) ensureSurfaceAttached("setSurfaceVisible")
    }

    /**
     * Re-attempt the mpv ↔ Surface binding if it is not currently established.
     *
     * The binding has three independent preconditions — a live mpv handle, a
     * valid Surface, and this view being attached to a window — and any of
     * them can become true after any other. Hooking the two lifecycle
     * callbacks that can flip them means callers never have to re-assert
     * the binding by hand.
     */
    fun ensureSurfaceAttached(reason: String) {
        if (attachedSurface != null) return
        if (nativePtr == 0L) return
        if (!isAttachedToWindow) return
        val surface = holder.surface ?: return
        if (!surface.isValid) return
        Log.i(TAG, "ensureSurfaceAttached($reason): binding surface to mpv")
        attachSurfaceLocked(surface)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        ensureSurfaceAttached("onAttachedToWindow")
        // The view may have been laid out before it was attached, in which
        // case the cached rect is missing; refresh it now that the window
        // is there to be located in.
        refreshWindowBounds()
    }

    override fun onDetachedFromWindow() {
        // The cached rect describes a position in a window this view is no
        // longer in. Leaving it published would point the PiP hint at
        // somewhere the picture is not.
        cachedWindowBounds = null
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == View.VISIBLE) ensureSurfaceAttached("onVisibilityChanged")
    }

    private fun attachSurfaceLocked(surface: android.view.Surface?) {
        // Defensive guards. Each precondition can be false independently and
        // legitimately — there is no error to report, only a binding that is
        // not yet possible. `ensureSurfaceAttached` re-runs once the missing
        // precondition becomes true.
        if (nativePtr == 0L) return
        if (surface == null) return
        if (!surface.isValid) return
        // A SurfaceView that is not attached to a window has no Surface
        // Flinger layer to composite, so handing it to mpv produces a render
        // target that can never be seen.
        //
        // Note this is NOT the same condition as `visibility == GONE`: a
        // GONE view is still attached to its window. An earlier revision of
        // this comment claimed they were equivalent and blamed audio mode,
        // which is why audio→video had no reliable path back to a bound
        // surface.
        if (!isAttachedToWindow) {
            Log.d(TAG, "attachSurfaceLocked: not attached to a window, deferring")
            return
        }
        if (attachedSurface === surface) return // same Surface → no-op
        Log.d(TAG, "Attaching Surface to mpv")
        MPVLib.nativeAttachSurface(nativePtr, surface)
        // Sticky: keep force-window=yes whenever the surface is available.
        // Do NOT toggle on PiP entry — PiP does not destroy the surface for
        // a visible SurfaceView, and toggling force-window can interfere
        // with mpv's render decision mid-frame.
        MPVLib.setPropertyString(nativePtr, "force-window", "yes")
        MPVLib.setPropertyString(nativePtr, "vo", "gpu")
        attachedSurface = surface
    }

    private fun detachSurfaceLocked() {
        if (nativePtr == 0L) return
        if (attachedSurface == null) return
        Log.d(TAG, "Detaching Surface from mpv")
        // Disable the gpu VO first so any in-flight render command does
        // not access the ANativeWindow after we release the global ref.
        // Match BaseMPVView: turn off force-window here so that an mpv
        // instance with no surface does not try to render.
        MPVLib.setPropertyString(nativePtr, "vo", "null")
        MPVLib.setPropertyString(nativePtr, "force-window", "no")
        MPVLib.nativeAttachSurface(nativePtr, null)
        attachedSurface = null
    }

    /**
     * Must be called when the mpv instance is destroyed.
     */
    fun cleanup() {
        detachSurfaceLocked()
        nativePtr = 0L
    }
}