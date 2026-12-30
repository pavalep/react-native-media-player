import { NativeEventEmitter, NativeModules } from 'react-native';

/**
 * Phase 39 debug-mode flag. `__DEV__` is set by React Native (true for
 * debug builds, false for release). Use this to gate verbose
 * console.log calls so they don't ship to release builds (which
 * Metro strips + which would leak sensitive data on production
 * devices).
 */
declare const __DEV__: boolean | undefined;
const IS_DEV: boolean = typeof __DEV__ === 'boolean' ? __DEV__ : false;

/**
 * Phase 39: debug log helper. Logs only when:
 *  1. The consumer has called `setDebugLogging(true)` via the bridge
 *  2. The build is a debug build (`__DEV__ === true`)
 *  3. `console.debug` exists (it always does in RN, but TS doesn't know)
 *
 * The flag is module-scoped (not a React context) because logs
 * happen outside React's render cycle (from `useEffect` cleanups,
 * bridge callbacks, error handlers, etc.).
 */
let _debugLoggingEnabled = false;

function dlog(...args: unknown[]): void {
  if (!_debugLoggingEnabled || !IS_DEV) return;
  // eslint-disable-next-line no-console
  console.log('[SimbaPlayer]', ...args);
}

// ═══════════════════════════════════════════════════════════════════════════
// Event types (V13 Phase 50c)
// ═══════════════════════════════════════════════════════════════════════════

/** Playback state values emitted on `onPlaybackStateChanged`. */
export type MpvPlaybackState = 'idle' | 'playing' | 'paused' | 'stopped' | 'error';

/** Loop mode values used by `setLoopMode` / `getLoopMode`. */
export type MpvLoopMode = 'none' | 'file' | 'playlist';

/** mpv track metadata. */
export interface MpvTrack {
  readonly id: number;
  readonly type: 'video' | 'audio' | 'sub';
  readonly title?: string;
  readonly lang?: string;
  readonly default: boolean;
  readonly selected: boolean;
  readonly codec?: string;
}

/** mpv chapter metadata. */
export interface MpvChapter {
  readonly id: number;
  readonly title: string;
  readonly startTime: number;
  readonly endTime: number;
}

/** mpv file info (from `getFileInfo`). */
export interface MpvFileInfo {
  readonly path: string;
  readonly title: string;
  readonly duration: number;
}

/** mpv video params (from `getVideoParams`). */
export interface MpvVideoParams {
  readonly videoWidth: number;
  readonly videoHeight: number;
  readonly aspectRatio: number;
  readonly fps: number;
  readonly codec: string;
}

/** mpv audio device. */
export interface MpvAudioDevice {
  readonly name: string;
  readonly description: string;
  readonly isDefault: boolean;
}

/**
 * The payload that describes one playback launch, consumed by
 * `loadAndPlay` (directly) and by `useLaunchPlayback` (as its argument).
 */
export interface LaunchParams {
  readonly uri: string;
  readonly title: string;
  readonly type: 'video' | 'audio';
  readonly startPositionMs: number;
  /**
   * Monotonic identity of one launch request. Optional, but in practice
   * every in-window caller needs it.
   *
   * `uri` + `startPositionMs` is not a unique identity for a launch, and
   * `useLaunchPlayback` keys its load effect on the whole
   * `requestId | uri | startPositionMs` triple — the `requestId` is part
   * of the key, not decoration. When every launch started a fresh
   * `PlayerActivity`, a key without it was sound — a new React root, so
   * the hook mounted fresh and always fired.
   *
   * That world is gone. Playback now loads into an already-open window, so
   * the hook stays mounted across launches and the same key means the
   * second load is skipped: backing out of a film and tapping it again
   * produces the same key, no load happens, and the user presses play and
   * nothing occurs.
   *
   * A caller that loads in-window should therefore supply this. It matches
   * `loadFileWithRequestId`, which already exists for the same reason.
   */
  readonly requestId?: string;
  /**
   * HTTP request headers to send when fetching THIS file.
   *
   * They are per file: the native side turns them into mpv¤s per-file
   * options, so they apply to this launch and to no later one.
   */
  readonly headers?: Record<string, string>;
}

/**
 * All 26 events emitted by the Kotlin bridge.
 *
 * The HOME path is NOT one of them. The library enters Picture-in-Picture
 * itself on that path (see `pip.autoEnterOnLeave`), so there is no "the
 * user is leaving" event for a consumer to react to — the event's only
 * consumer was the JS-driven entry the library took over.
 */
export type PlayerEventName =
  | 'onFileLoaded'
  | 'onLoadRequested'
  | 'onPlaybackStateChanged'
  | 'onPositionChanged'
  | 'onDurationChanged'
  | 'onPropertyChanged'
  | 'onTracksChanged'
  | 'onChapterChanged'
  | 'onVideoParamsChanged'
  | 'onError'
  | 'onBuffering'
  | 'onCacheFill'
  | 'onCacheState'
  | 'onSeekable'
  | 'onSeeking'
  | 'onEndFile'
  | 'onPlaybackRestart'
  | 'onEndReached'
  | 'onAudioDeviceChanged'
  | 'onVolumeChanged'
  | 'onSpeedChanged'
  | 'videoReconfig'
  | 'onPipModeChanged'
  | 'onPipPlayPause'
  | 'onPipExpand'
  | 'onPipClose'
  | 'onNotificationTapped';

/** Typed payload map for each event. */
export interface PlayerEventPayloads {
  onFileLoaded: { requestId?: string; resolvedPath?: string; file?: MpvFileInfo };
  /**
   * A load has been REQUESTED and the engine has not reported the file
   * yet. v1.17.0.
   *
   * This is the "the file is opening" signal, and it cannot be derived
   * by a consumer: mpv's core state is "playing" from the moment
   * `loadfile` is called until the file has been parsed, so a phase
   * derived from `isPlaying` can never tell "opening" from "playing".
   */
  onLoadRequested: { uri?: string; requestId?: string };
  onPlaybackStateChanged: { state: MpvPlaybackState };
  onPositionChanged: { position: number };
  onDurationChanged: { duration: number };
  onPropertyChanged: { property: string; value: unknown };
  onTracksChanged: { tracks: MpvTrack[] };
  onChapterChanged: { chapter: MpvChapter | null };
  onVideoParamsChanged: { params: MpvVideoParams };
  onError: {
    code: number;
    codeName?: string;
    recoverable: boolean;
    message: string;
    requestId?: string;
  };
  /**
   * The STALL signal. True exactly while playback is paused because the
   * cache underran. It carries no percentage: the property does not know
   * the fill, and an invented one destroys the real fill.
   */
  onBuffering: { isBuffering: boolean };
  /**
   * The cache FILL LEVEL, 0..100. A level, not a stall — a partially
   * filled cache is the normal state during playback.
   */
  onCacheFill: { percent: number };
  /**
   * The buffered timeline ranges, in MILLISECONDS, relative to the stream
   * start. Byte offsets are never reported here: a byte offset is not a
   * time.
   */
  onCacheState: { ranges: Array<{ start: number; end: number }> };
  onSeekable: { seekable: boolean };
  onSeeking: { seeking: boolean };
  onEndFile: { reason: number; error: number; requestId?: string };
  onPlaybackRestart: Record<string, never>;
  onEndReached: Record<string, never>;
  onAudioDeviceChanged: { device: string };
  onVolumeChanged: { volume: number };
  onSpeedChanged: { speed: number };
  videoReconfig: Record<string, never>;
  onPipModeChanged: { isInPip: boolean };
  onPipPlayPause: Record<string, never>;
  onPipExpand: Record<string, never>;
  onPipClose: Record<string, never>;
  onNotificationTapped: Record<string, never>;
}

// ═══════════════════════════════════════════════════════════════════════════
// Bridge surface (V13 Phase 50a — 78 methods)
// ═══════════════════════════════════════════════════════════════════════════

/**
 * Output geometry + JPEG quality for `captureFrame`.
 *
 * Every field is optional; an omitted field falls back to the
 * poster-sized default the native side applies (mirrored in TS as
 * `DEFAULT_FRAME_WIDTH` / `DEFAULT_FRAME_HEIGHT` /
 * `DEFAULT_FRAME_QUALITY`, exported from `hooks/useResumeThumbnail`).
 */
export interface CaptureFrameOptions {
  /**
   * Target width in pixels. `0` means "do not constrain width" —
   * the platform then keeps the source aspect ratio instead of
   * squashing the frame into the requested box.
   */
  readonly width?: number;
  /** Target height in pixels. `0` means "leave the frame unscaled". */
  readonly height?: number;
  /** JPEG quality, 0–100. Out-of-range values are clamped natively. */
  readonly quality?: number;
}

/**
 * Typed shape of the `MpvPlayerModule` native bridge as exposed by
 * `MpvBridgeModule.kt`. V13 Phase 50 expands the Phase 24 entry point
 * (9 methods) to the full 78-method surface so consumers never need to
 * reach into `NativeModules.MpvPlayerModule` directly.
 *
 * Method categories follow the Kotlin declaration order:
 *  - Lifecycle (init/destroy/getNativePtr)
 *  - Playback control (play/pause/seek/etc.)
 *  - File loading (loadFile/loadPlaylist/grantPermission/verifyUri)
 *  - Tracks + chapters
 *  - Volume + audio
 *  - Speed + loop
 *  - Property observe + get/set
 *  - Filters + playlist
 *  - State queries
 *  - Audio playback (startAudioPlayback/stopPlayback)
 *  - Video surface control (setVideoBounds/fillVideoBounds/setSurfaceVisible)
 *  - Configuration (setConfig)
 *  - PiP + screen
 *  - Orientation + immersive
 *  - Brightness
 *  - Notification
 *  - Debug
 *
 * Event subscription (`subscribePlayerEvent` / `removeAllListeners`)
 * is NOT a method on this bridge because the native module doesn't
 * expose those names directly — it has `addListener` /
 * `removeListeners` (required by React Native's `NativeEventEmitter`)
 * and the events are emitted via `RCTDeviceEventEmitter`. The module
 * wraps the emitter + adds typed event payloads; see the free
 * functions below.
 */
export interface MpvPlayerModuleBridge {
  // ── Lifecycle ──────────────────────────────────────────────────────────
  /** Initialize the mpv engine. Idempotent. Returns true on success. */
  initPlayer(): boolean;
  /** Tear down the mpv engine. */
  destroy(): void;
  /** Native pointer to the active mpv instance (used by `MpvRenderView`). */
  getNativePtr(): number;

  // ── Playback control ───────────────────────────────────────────────────
  /** Resume playback. */
  play(): void;
  /** Pause playback (mpv retains current position). */
  pause(): void;
  /** Stop playback entirely. */
  stop(): void;
  /** Toggle between play and pause. */
  togglePlayPause(): void;
  /** Seek to an absolute position in seconds. */
  seekAbsolute(positionSeconds: number): void;
  /** Skip forward N seconds. */
  seekForward(seconds: number): void;
  /** Skip backward N seconds. */
  seekBackward(seconds: number): void;
  /** Step one frame; direction 1 = forward, -1 = backward. */
  stepFrame(direction: 1 | -1): void;
  /** Capture a screenshot; returns the file path. */
  screenshot(): string;

  // ── File loading ───────────────────────────────────────────────────────
  /** Load a media file by path / URI. */
  loadFile(path: string): void;
  /**
   * Load a media file with HTTP request headers that apply to THIS file
   * only.
   *
   * `headersJson` is a JSON object of header name to value, e.g.
   * `{"User-Agent": "...", "Referer": "..."}`. The native side turns it
   * into mpv's per-file option list, so the headers apply to this load
   * and to no other - which is the whole point: a global mpv option
   * would leak the header onto every later file.
   */
  loadFileWithHeaders(path: string, headersJson: string): void;
  /** Load a media file with an attached request ID for traceability. */
  loadFileWithRequestId(path: string, requestId: string): void;
  /** Load a playlist of paths, starting at `startIndex` (default 0). */
  loadPlaylist(paths: string[], startIndex?: number): void;
  /** Get the currently-loaded file info as a JSON string. */
  getFileInfo(): string;
  /** Get the currently-loaded video params as a JSON string. */
  getVideoParams(): string;
  /**
   * LIVE-FRAME capture — the name is misleading, read this first.
   *
   * The `uri` argument is used ONLY to derive the output filename
   * (`thumb_${hash}.png`); the pixels come from the currently
   * initialised mpv handle. It therefore needs a live player AND a
   * loaded file, and it cannot target a position.
   *
   * For a "thumbnail at position X" (resume rails, scrub previews,
   * bookmark art) use `captureFrame` instead — that one takes a
   * timestamp and needs no player at all.
   */
  captureThumbnail(uri: string): string;
  /**
   * Extract one frame at `positionMs` from `uri` — WITHOUT a player
   * instance, without playback, and without the mpv surface.
   *
   * The native implementation is
   * `MediaMetadataRetriever.getScaledFrameAtTime()`, so it accepts a
   * local path, `file://`, or an `http(s)` URL (fetched with range
   * requests).
   *
   * **Resolves `null` — never rejects — when no frame exists:**
   * live stream, unsupported container, unreachable URL, position
   * past the end. `null` is the "no thumbnail, show poster art"
   * signal, not a failure. Rejection is reserved for programmer
   * error (blank `uri`, non-finite or negative `positionMs`).
   */
  captureFrame(
    uri: string,
    positionMs: number,
    options?: CaptureFrameOptions,
  ): Promise<string | null>;
  /** Take a persistable read URI permission for a content:// URI. */
  grantPersistablePermission(uri: string): void;
  /** Returns true when the URI is still readable (content:// or file://). */
  verifyContentUri(uri: string): boolean;

  // ── Tracks ─────────────────────────────────────────────────────────────
  /** Get the mpv track list as a JSON string. */
  getTracks(): string;
  // `selectTrack(trackId)` was REMOVED — it carried no track type, and its
  // native implementation hardcoded mpv's "vid" property, so selecting a
  // subtitle retargeted the VIDEO track. Use `setTrack(type, trackId)`.
  /** Cycle to the next/previous track of the given type. */
  cycleTrack(type: 'video' | 'audio' | 'sub'): void;
  /** Set the active track for a type (trackId < 0 means "no"). */
  setTrack(type: 'video' | 'audio' | 'sub', trackId: number): void;
  /** No-op; mpv manages visibility automatically. */
  setTrackVisibility(trackType: string, visible: boolean): void;
  /**
   * Load an external subtitle file into the current file via mpv
   * `sub-add` (auto-selected). Resolves `true` on acceptance; rejects
   * E_INVALID_PATH / E_ENGINE_UNAVAILABLE / E_SUB_ADD_FAILED.
   */
  addExternalSubtitle(path: string): Promise<boolean>;

  // ── Chapters ───────────────────────────────────────────────────────────
  /** Get the chapter list as a JSON string. */
  getChapters(): string;
  /** Seek to the next (1) or previous (-1) chapter. */
  seekChapter(direction: 1 | -1): void;
  /** Get the current chapter as a JSON string. */
  getCurrentChapter(): string;

  // ── Volume / audio ─────────────────────────────────────────────────────
  /** Set the playback volume (0..100). */
  setVolume(volume: number): void;
  /** Get the current playback volume. */
  getVolume(): number;
  /** Set the muted state. */
  setMuted(muted: boolean): void;
  /** Get the muted state. */
  getMuted(): boolean;
  /** Alias for `getMuted`. */
  isMuted(): boolean;
  /** Get the list of mpv audio devices as a JSON string. */
  getAudioDevices(): string;
  /** Switch to the given mpv audio device. */
  setAudioDevice(deviceName: string): void;
  /** Toggle the muted state. */
  toggleMute(): void;

  // ── Playback speed ─────────────────────────────────────────────────────
  /** Set the playback speed (1.0 = normal). */
  setSpeed(speed: number): void;
  /** Get the current playback speed. */
  getSpeed(): number;

  // ── Loop / repeat ──────────────────────────────────────────────────────
  /** Set the loop mode (`'none' | 'file' | 'playlist'`). */
  setLoopMode(mode: MpvLoopMode): void;
  /** Get the current loop mode. */
  getLoopMode(): MpvLoopMode;
  /** Toggle playlist loop on/off. */
  setPlaylistLoop(loop: boolean): void;

  // ── Properties (generic get/set for any mpv property) ─────────────────
  /** Get the value of an mpv property as a string. */
  getProperty(name: string): string;
  /**
   * Set the value of an mpv property.
   *
   * `value` is a `string` because that is what `MpvBridgeModule.kt`
   * declares, and React Native's JS→native marshalling throws on a
   * type mismatch rather than coercing. Callers with richer JS values
   * should use `commands.setProperty`, whose signature is `unknown` and
   * which encodes via `toMpvPropertyString` before it gets here.
   */
  setProperty(name: string, value: string): void;
  /** Begin observing an mpv property (emits `onPropertyChanged` events). */
  observeProperty(name: string): void;
  /** Stop observing an mpv property. */
  unobserveProperty(name: string): void;

  // ── Video / audio filters ──────────────────────────────────────────────
  /** Toggle a video filter (`filter` is an mpv `vf` string). */
  setVideoFilter(filter: string, enabled: boolean): void;
  /** Toggle an audio filter (`filter` is an mpv `af` string). */
  setAudioFilter(filter: string, enabled: boolean): void;

  // ── Playlist ───────────────────────────────────────────────────────────
  /** Get the current playlist as a JSON string. */
  getPlaylist(): string;
  /** Skip to the next entry in the playlist. */
  playlistNext(): void;
  /** Skip to the previous entry in the playlist. */
  playlistPrev(): void;
  /** Remove the entry at `index` from the playlist. */
  playlistRemove(index: number): void;
  /** Shuffle the current playlist. */
  playlistShuffle(): void;
  /** Clear the current playlist. */
  playlistClear(): void;

  // ── State queries ──────────────────────────────────────────────────────
  /** Get the current playback position in seconds. */
  getPosition(): number;
  /** Get the duration of the current file in seconds. */
  getDuration(): number;
  /** Get the current playback state. */
  getPlaybackState(): MpvPlaybackState;

  // ── Playback launch (V21 F5) ───────────────────────────────────────────
  /**
   * Start an AUDIO track in the foreground media service with no
   * window and no surface — audio has nothing to draw, so it does not
   * get one. V20 Phase C. See `NativeMpvPlayer.ts` for the full
   * reject-code contract (`E_INVALID_URI`, `E_ENGINE_UNAVAILABLE`,
   * `E_LOAD_FAILED`, `E_START_SERVICE_FAILED`).
   *
   * Video does not come through here at all. It loads into the
   * consumer's already-mounted surface via `loadAndPlay`, because a
   * `SurfaceView`'s Surface belongs to its window: a second window
   * made an in-app video player impossible to build honestly, which is
   * why the dedicated Activity is gone.
   */
  startAudioPlayback(options: {
    uri: string;
    title?: string;
    artist?: string;
    album?: string;
    artworkPath?: string;
    startPositionMs?: number;
    autoPlay?: boolean;
    headersJson?: string;
  }): Promise<boolean>;
  /** Stop playback and tear the foreground service down. Both lanes. */
  stopPlayback(): void;
  /** Whether the foreground service currently holds a live session. */
  isAudioPlaybackServiceRunning(): boolean;

  /**
   * Resize the video surface to an absolute rect, in **window** pixels.
   *
   * V21 places the player in the consumer app's single Activity, where the
   * one surface renders both fullscreen and the in-app mini player's live
   * picture. This changes layout bounds only — it never reparents or
   * remounts the view, so the Surface is not destroyed and mpv does not
   * re-attach.
   *
   * The coordinates are window-relative so a caller can pass straight
   * through what React Native's `measureInWindow` returned, with no
   * coordinate-system translation in the middle. Converting to
   * content-relative margins is the native side's job: it is the only side
   * that knows the window inset, and it is zero under edge-to-edge and
   * non-zero otherwise, so a translation done in JS would be right exactly
   * once and silently wrong after any change to the window setup.
   *
   * Resolves `false` when there is no surface, when the call arrives off the
   * main thread, or when the extents are non-positive. A caller that gets
   * `false` must not present the video as shown.
   */
  setVideoBounds(
    x: number,
    y: number,
    width: number,
    height: number,
  ): Promise<boolean>;
  /** Expand the video surface to fill its container. Resolves `false` if it did not. */
  fillVideoBounds(): Promise<boolean>;
  /** Show or hide the video surface. Hidden is correct for audio-only playback. */
  setSurfaceVisible(visible: boolean): Promise<boolean>;
  /**
   * Whether a video picture view is mounted in the React tree right now.
   *
   * The picture is a Fabric view (`SimbaVideoView`) that React Native's
   * ViewManager creates, so this answers "is there somewhere to put a
   * video?" — and it is false until a consumer mounts `<SimbaVideo />`.
   */
  isSurfaceMounted(): boolean;

  // ── Configuration (V12 Phase 21) ───────────────────────────────────────
  /**
   * Push the latest PlayerConfig JSON to the native side. Resolves
   * with the count of top-level keys parsed.
   */
  setConfig(configJson: string): Promise<number>;

  // ── Picture-in-Picture ─────────────────────────────────────────────────
  /**
   * Enter PiP mode; optional chapter title + progress percent for notification.
   *
   * Returns whether the OS accepted the request. `false` means PiP did NOT
   * happen — the native side has the answer (`enterPictureInPictureMode`
   * returns it) and the caller needs it, because a caller that hides its
   * chrome on a refused request has no way to bring it back.
   *
   * The ORDER still matters, and the reason is REACT, not the window. While
   * the Activity is paused, the app window's UI layer stops producing frames,
   * while a SurfaceView keeps compositing. What stops is REACT, in TWO ways:
   * `FabricUIManager.onHostPause()` removes the DISPATCH_UI frame callback,
   * so mount items are never applied to native views, and
   * `JavaTimerManager.onHostPause()` freezes the timer registry, so
   * `requestAnimationFrame` never fires. The JS runtime itself keeps running.
   *
   * So the chrome has to be unmounted BEFORE the window is asked for, and the
   * consumer's own button is the only place where that is still possible:
   * `onUserLeaveHint()` is called as part of the Activity's PAUSE
   * transaction, and there is NO frame between it and the pause.
   *
   * This is the MANUAL path — the consumer's own button. The HOME path is
   * the library's own: it enters PiP from `onUserLeaveHint()` (or lets the
   * platform's own auto-enter switch do it on Android 12+), and hides the
   * consumer's chrome from `onPictureInPictureModeChanged(true)`.
   */
  enterPip(chapterTitle?: string | null, progressPct?: string | null): boolean;
  /** Exit PiP by bringing the activity to the front. */
  exitPip(): void;
  /** Exit PiP and finish the activity. */
  exitPipAndFinish(): void;

  // ── Keep screen on (V12 W2.12) ──────────────────────────────────────────
  /** Toggle `FLAG_KEEP_SCREEN_ON` on the current activity window. */
  setKeepScreenOn(enabled: boolean): void;

  // ── Orientation / immersive (v11 T8.1) ─────────────────────────────────
  /**
   * Pin the activity to a fixed orientation. `'portrait'`,
   * `'landscape'`, or `'sensor'` for free rotation. Feature-detected
   * by the consumer (older builds omit this).
   */
  setOrientation(mode: 'portrait' | 'landscape' | 'sensor'): void;
  /** Toggle system bars visibility (immersive mode). Feature-detected. */
  setImmersive(enabled: boolean): void;

  // ── Screen brightness ──────────────────────────────────────────────────
  /** Set the window screen brightness (0..1). */
  setScreenBrightness(value: number): void;
  /** Get the current window screen brightness (0..1). Returns 1.0 for default. */
  getScreenBrightness(): number;

  // ── Notification permission & foreground media service ─────────────────
  /**
   * Request the `POST_NOTIFICATIONS` permission on Android 13+.
   * No-op on lower APIs. Uses the standard `PermissionsAndroid` flow.
   */
  requestNotificationPermission(): void;
  /** Returns true when the `MediaPlaybackService` foreground notification is active. */
  isNotificationActive(): boolean;
  /**
   * One-shot check for whether the current Activity was launched/recreated
   * from the media notification (`simba_from_notification` intent extra).
   */
  consumeLaunchedFromNotification(): boolean;
  /** Start the foreground MediaPlaybackService notification for audio or video playback. */
  startNotification(
    title: string,
    artist: string,
    album: string,
    fileUri: string,
    artworkPath: string,
    mediaType: string,
    position: number,
    duration: number,
  ): void;
  /** Update metadata and playback state on the active MediaPlaybackService notification. */
  updateNotification(
    title: string,
    artist: string,
    album: string,
    fileUri: string,
    artworkPath: string,
    mediaType: string,
    position: number,
    duration: number,
    isPlaying: boolean,
  ): void;
  /** Stop the foreground MediaPlaybackService and dismiss the notification. */
  stopNotification(): void;

  // ── Debug (V12 Phase 39) ───────────────────────────────────────────────
  /** Toggle verbose native logging (`msg-level=all`). */
  setDebugLogging(enabled: boolean): void;
  /** Dump all observed mpv properties to logcat. Returns the count. */
  dumpObservedProperties(): number;

  // ── Hardware-adaptive performance tuning (v3.5.0) ──────────────────────
  /**
   * Switch the native libmpv GPU/scaler/cache tier at runtime:
   * `'auto' | 'low' | 'mid' | 'high' | 'battery-saver' | 'balanced' | 'high-quality'`.
   */
  setPerformanceProfile(
    profile:
      | 'auto'
      | 'low'
      | 'mid'
      | 'high'
      | 'battery-saver'
      | 'balanced'
      | 'high-quality',
  ): void;
  /** Return the active C++ hardware profile as a JSON string. */
  getHardwareProfile(): string;
}

// ═══════════════════════════════════════════════════════════════════════════
// No-op fallback (V13 Phase 50b)
// ═══════════════════════════════════════════════════════════════════════════

const NOOP_BRIDGE: MpvPlayerModuleBridge = {
  // Lifecycle
  initPlayer: () => false,
  destroy: () => {},
  getNativePtr: () => 0,

  // Playback control
  play: () => {},
  pause: () => {},
  stop: () => {},
  togglePlayPause: () => {},
  seekAbsolute: (_positionSeconds: number) => {
    void _positionSeconds;
  },
  seekForward: (_seconds: number) => {
    void _seconds;
  },
  seekBackward: (_seconds: number) => {
    void _seconds;
  },
  stepFrame: (_direction: 1 | -1) => {
    void _direction;
  },
  screenshot: () => '',

  // File loading
  loadFile: (_path: string) => {
    void _path;
  },
  loadFileWithHeaders: (_path: string, _headersJson: string) => {
    void _path;
    void _headersJson;
  },
  loadFileWithRequestId: (_path: string, _requestId: string) => {
    void _path;
    void _requestId;
  },
  loadPlaylist: (_paths: string[], _startIndex?: number) => {
    void _paths;
    void _startIndex;
  },
  getFileInfo: () => '{}',
  getVideoParams: () => '{}',
  captureThumbnail: (_uri: string) => {
    void _uri;
    return '';
  },
  // No-op fallback resolves `null` — the same "no frame available,
  // use poster art" answer the real native path returns for a live
  // stream or an unreachable URL. It must NOT reject, or every
  // jest/Storybook/web host would see a red screen where a consumer
  // sees a placeholder image.
  captureFrame: (
    _uri: string,
    _positionMs: number,
    _options?: CaptureFrameOptions,
  ) => {
    void _uri;
    void _positionMs;
    void _options;
    return Promise.resolve(null);
  },
  grantPersistablePermission: (_uri: string) => {
    void _uri;
  },
  verifyContentUri: (_uri: string) => {
    void _uri;
    return true;
  },

  // Tracks
  getTracks: () => '[]',
  cycleTrack: (_type: 'video' | 'audio' | 'sub') => {
    void _type;
  },
  setTrack: (_type: 'video' | 'audio' | 'sub', _trackId: number) => {
    void _type;
    void _trackId;
  },
  setTrackVisibility: (_trackType: string, _visible: boolean) => {
    void _trackType;
    void _visible;
  },
  // No engine in jest/Storybook/web: report "not added" rather than
  // rejecting, so subtitle UI renders its empty state instead of a
  // red screen.
  addExternalSubtitle: (_path: string) => {
    void _path;
    return Promise.resolve(false);
  },

  // Chapters
  getChapters: () => '[]',
  seekChapter: (_direction: 1 | -1) => {
    void _direction;
  },
  getCurrentChapter: () => '{}',

  // Volume / audio
  setVolume: (_volume: number) => {
    void _volume;
  },
  getVolume: () => 100,
  setMuted: (_muted: boolean) => {
    void _muted;
  },
  getMuted: () => false,
  isMuted: () => false,
  getAudioDevices: () => '[]',
  setAudioDevice: (_deviceName: string) => {
    void _deviceName;
  },
  toggleMute: () => {},

  // Speed / loop
  setSpeed: (_speed: number) => {
    void _speed;
  },
  getSpeed: () => 1,
  setLoopMode: (_mode: MpvLoopMode) => {
    void _mode;
  },
  getLoopMode: () => 'none',
  setPlaylistLoop: (_loop: boolean) => {
    void _loop;
  },

  // Properties
  getProperty: (_name: string) => {
    void _name;
    return '';
  },
  setProperty: (_name: string, _value: string) => {
    void _name;
    void _value;
  },
  observeProperty: (_name: string) => {
    void _name;
  },
  unobserveProperty: (_name: string) => {
    void _name;
  },

  // Filters
  setVideoFilter: (_filter: string, _enabled: boolean) => {
    void _filter;
    void _enabled;
  },
  setAudioFilter: (_filter: string, _enabled: boolean) => {
    void _filter;
    void _enabled;
  },

  // Playlist
  getPlaylist: () => '[]',
  playlistNext: () => {},
  playlistPrev: () => {},
  playlistRemove: (_index: number) => {
    void _index;
  },
  playlistShuffle: () => {},
  playlistClear: () => {},

  // State queries
  getPosition: () => 0,
  getDuration: () => 0,
  getPlaybackState: () => 'idle',

  // Playback launch
  //
  // Resolves `false` because the fallback bridge is what jest and web
  // previews get, and it has no engine and no service. `false` is falsy
  // and assertable; a throw would take down a screen that only wanted to
  // know the launch did not happen.
  startAudioPlayback: (_options: {
    uri: string;
    title?: string;
    artist?: string;
    album?: string;
    artworkPath?: string;
    startPositionMs?: number;
    autoPlay?: boolean;
  }) => {
    void _options;
    return Promise.resolve(false);
  },
  stopPlayback: () => {},
  isAudioPlaybackServiceRunning: () => false,
  // V21: no surface exists in the fallback environment (jest / Storybook /
  // web), so every surface mutator must report that it did nothing.
  // Reporting `false` rather than resolving `true` is deliberate: a caller
  // that treats a resolved `true` as "the video is on screen" would render
  // chrome over a surface that was never mounted — a control that looks
  // live and is not, which is the failure mode this module exists to avoid.
  setVideoBounds: () => Promise.resolve(false),
  fillVideoBounds: () => Promise.resolve(false),
  setSurfaceVisible: () => Promise.resolve(false),
  isSurfaceMounted: () => false,

  // Config
  setConfig: (_configJson: string) => {
    void _configJson;
    return Promise.resolve(0);
  },

  // PiP
  enterPip: (_chapterTitle?: string | null, _progressPct?: string | null) => {
    void _chapterTitle;
    void _progressPct;
    // This stub does nothing, so the honest answer is `false` — PiP did
    // not happen. Returning `true` here would tell a caller to hide its
    // chrome for a PiP window that will never exist.
    return false;
  },
  exitPip: () => {},
  exitPipAndFinish: () => {},

  // Keep screen on
  setKeepScreenOn: (_enabled: boolean) => {
    void _enabled;
  },

  // Orientation / immersive
  setOrientation: (_mode: 'portrait' | 'landscape' | 'sensor') => {
    void _mode;
  },
  setImmersive: (_enabled: boolean) => {
    void _enabled;
  },

  // Brightness
  setScreenBrightness: (_value: number) => {
    void _value;
  },
  getScreenBrightness: () => 1.0,

  // Notification
  requestNotificationPermission: () => {},
  isNotificationActive: () => false,
  consumeLaunchedFromNotification: () => false,
  startNotification: () => {},
  updateNotification: () => {},
  stopNotification: () => {},

  // Debug
  setDebugLogging: (_enabled: boolean) => {
    void _enabled;
  },
  dumpObservedProperties: () => 0,

  // Hardware-adaptive performance tuning
  setPerformanceProfile: (_profile: string) => {
    void _profile;
  },
  getHardwareProfile: () =>
    '{"tier":"mid","totalRamMb":0,"cpuCores":0,"screenWidthPx":0,"screenHeightPx":0,"glEsMajor":3,"isLowRam":false}',
};

// ═══════════════════════════════════════════════════════════════════════════
// Resolution + singleton
// ═══════════════════════════════════════════════════════════════════════════

/**
 * Cached `NativeEventEmitter` instance, lazily created once we know
 * the native module is wired. Laziness avoids the warning React
 * Native emits when you construct an emitter against an absent
 * module.
 */
let _emitter: NativeEventEmitter | null = null;

/**
 * Resolve the typed bridge module lazily. Returns `null` (caller
 * falls back to no-op bridge) when:
 *  - `NativeModules.MpvPlayerModule` is absent (web / Storybook /
 *    unit tests without the native module installed),
 *  - the module is present but missing the core methods (Phase 50
 *    stub in jest tests).
 *
 * We deliberately swallow errors here and return null — a missing
 * bridge is a routine state during development (running jest with
 * the module installed but the native side not yet wired). Logging
 * once per call would spam the console.
 *
 * V13 Phase 50: the bridge-presence check now also requires
 * `loadFile` (the cheapest method that doesn't depend on
 * `initPlayer()` having been called) — older V12 stubs only had
 * the 9 methods the control bundle needed.
 */
function resolveBridge(): MpvPlayerModuleBridge | null {
  const mod = (NativeModules as Record<string, unknown>).MpvPlayerModule;
  if (mod == null || typeof mod !== 'object') return null;
  const m = mod as Partial<MpvPlayerModuleBridge>;
  if (
    typeof m.play !== 'function' ||
    typeof m.pause !== 'function' ||
    typeof m.seekAbsolute !== 'function' ||
    typeof m.loadFile !== 'function'
  ) {
    return null;
  }
  return mod as MpvPlayerModuleBridge;
}

/**
 * Resolve the event emitter lazily. Returns `null` when the bridge
 * is absent (so `subscribePlayerEvent` becomes a no-op).
 */
function resolveEmitter(): NativeEventEmitter | null {
  if (_emitter !== null) return _emitter;
  const mod = (NativeModules as Record<string, unknown>).MpvPlayerModule;
  if (mod == null || typeof mod !== 'object') return null;
  _emitter = new NativeEventEmitter(mod as any);
  return _emitter;
}

// ═══════════════════════════════════════════════════════════════════════════
// Public API
// ═══════════════════════════════════════════════════════════════════════════

/**
 * Phase 39: enable verbose logging from the TypeScript layer.
 * Sets the module-scoped flag that the internal `dlog` helper
 * checks. Calls into the native bridge to set `msg-level=all` on
 * mpv so all log messages (including debug/trace) are forwarded.
 *
 * Returns the effective flag after the call (so callers can confirm).
 * Side effect: subsequent calls to any bridge method will log
 * their arguments + return values to `console.log` with the
 * `[SimbaPlayer]` prefix.
 *
 * This function is safe to call multiple times — the flag is
 * idempotent. Calling with `false` resets the module-scoped
 * flag AND the native flag.
 */
export function setDebugLogging(enabled: boolean): boolean {
  _debugLoggingEnabled = enabled;
  const bridge = getMpvPlayerModule();
  try {
    bridge.setDebugLogging(enabled);
  } catch (e) {
    dlog('setDebugLogging: bridge threw', e);
  }
  return _debugLoggingEnabled;
}

/**
 * Phase 39: dump all observed mpv properties to logcat. Returns
 * the property count (for test verification). No-op fallback in
 * jest returns 0.
 */
export function dumpObservedProperties(): number {
  const bridge = getMpvPlayerModule();
  try {
    return bridge.dumpObservedProperties();
  } catch (e) {
    dlog('dumpObservedProperties: bridge threw', e);
    return 0;
  }
}

/** Phase 39: expose `dlog` so other modules can use the same gate. */
export { dlog };

/**
 * V13 Phase 50: live bridge (or no-op fallback). Consumers should
 * always import this getter rather than reach into `NativeModules`
 * directly — the no-op fallback is what keeps consumer code
 * renderable in jest tests + Storybook + web previews.
 */
export function getMpvPlayerModule(): MpvPlayerModuleBridge {
  const live = resolveBridge();
  const bridge = live ?? NOOP_BRIDGE;
  dlog('getMpvPlayerModule: resolved', live ? 'live bridge' : 'no-op fallback');
  return bridge;
}

/**
 * v1.9.3 — override the media title mpv will report, BEFORE the file is
 * loaded.
 *
 * mpv derives `media-title` from the container's metadata tags, falling
 * back to the URL's last path segment. Neither is usable for a streaming
 * catalogue: a signed CDN URL ends in something like
 * `abc123?sig=…&exp=…`, so an un-overridden player header shows that
 * token. `force-media-title` is mpv's own option for replacing it.
 *
 * Two things are load-bearing here:
 *
 * 1. **Ordering.** The option is read at load time, so this must run
 *    before `loadFile`. Callers that put it after would leave the
 *    already-loaded file with mpv's derived title.
 * 2. **Not throwing.** A rejected property write must never abort the
 *    load — the video matters more than its title, and mpv falls back
 *    to deriving one. It is warned about instead, because a silent
 *    failure here is a wrong title that nobody can explain.
 *
 * Shared by `loadAndPlay` and `commands.loadFile`, which are two
 * genuinely different entry points (a launch payload versus a direct
 * programmatic load) and would otherwise each re-implement the
 * set-then-load ordering.
 */
export function applyForceMediaTitle(bridge: MpvPlayerModuleBridge, title?: string): void {
  const trimmed = title?.trim();
  if (!trimmed) return;
  try {
    bridge.setProperty('force-media-title', trimmed);
  } catch (e) {
    // eslint-disable-next-line no-console
    console.warn('[simba-player] force-media-title rejected:', e);
  }
}

/**
 * Tell mpv where the next file must START, BEFORE the file is loaded.
 *
 * ## Why an option and not a `seek` command
 *
 * A `seek` issued right after `loadFile` is **refused by mpv**: `cmd_seek`
 * bails out with `cmd->success = false` while `!mpctx->playback_initialized`
 * (mpv `player/command.c`), and `playback_initialized` is only set once the
 * file has actually opened (mpv `player/loadfile.c`, immediately before
 * `MPV_EVENT_FILE_LOADED`). So `loadfile` + `seek` in the same tick meant
 * the seek never happened — and because the native side discarded mpv's
 * return code, **nothing at all happened**: a resume silently played the
 * file from 0:00 and the transport bar showed a truthful 0:00 for a video
 * the user had asked to resume 20 minutes in.
 *
 * `start` is mpv's own option for "begin this file at this position", and
 * mpv applies it while the file opens (mpv `player/loadfile.c` reads
 * `opts->play_start` and queues the seek there). Writing it before the load
 * makes the start position part of the load: no race, no dropped command,
 * and the first frame is already the resumed frame.
 *
 * `options/start` is mpv's documented property path for an option by name
 * (`mp_property_options` → `access_option_list` → `m_config_set_option_raw`).
 *
 * ## The value is ALWAYS written
 *
 * `start` is a persistent option. Writing it only when there is a resume
 * would leak the last resume position into the NEXT file, so a plain load
 * writes `0` and a resumed load writes the position. There is no "leave it
 * alone" case.
 *
 * ## Not throwing
 *
 * A rejected option write must never abort the load — the video matters more
 * than where it starts, and mpv would play the file from the beginning. It
 * is warned about instead, because a silent failure here is a resume that
 * quietly did not happen.
 */
export function applyStartPosition(
  bridge: MpvPlayerModuleBridge,
  startPositionSec: number,
): void {
  const seconds =
    Number.isFinite(startPositionSec) && startPositionSec > 0 ? startPositionSec : 0;
  try {
    bridge.setProperty('options/start', seconds.toFixed(3));
  } catch (e) {
    // eslint-disable-next-line no-console
    console.warn('[simba-player] options/start rejected:', e);
  }
}

/**
 * V13 Phase 50c: subscribe to a native event. Returns an
 * unsubscribe function that callers should invoke from
 * `useEffect` cleanup. When the bridge is absent (jest, web
 * preview), returns a no-op unsubscribe so cleanup is safe.
 */
export function subscribePlayerEvent<E extends PlayerEventName>(
  event: E,
  handler: (payload: PlayerEventPayloads[E]) => void,
): () => void {
  const emitter = resolveEmitter();
  if (emitter === null) {
    dlog('subscribePlayerEvent: no emitter for', event);
    return () => {
      // no-op unsubscribe (bridge absent)
    };
  }
  dlog('subscribePlayerEvent: subscribing to', event);
  // eslint-disable-next-line @typescript-eslint/no-explicit-any
  const subscription = emitter.addListener(event, handler as (...args: any[]) => void);
  return () => {
    dlog('subscribePlayerEvent: unsubscribing from', event);
    subscription.remove();
  };
}

/**
 * V13 Phase 50c: remove all listeners for a single event, or
 * every event when no argument is passed. Mirrors the consumer's
 * old `MpvPlayer.removeAllListeners(event?)` API.
 */
export function removeAllListeners(event?: PlayerEventName): void {
  const emitter = resolveEmitter();
  if (emitter === null) return;
  dlog('removeAllListeners: event=', event ?? '(all)');
  // RN's NativeEventEmitter.removeAllListeners requires an event name;
  // there is no no-arg overload. When called without an argument we
  // iterate every known event and remove each one.
  if (event === undefined) {
    for (const name of ALL_PLAYER_EVENTS) {
      emitter.removeAllListeners(name);
    }
  } else {
    emitter.removeAllListeners(event);
  }
}

/**
 * All 26 player event names — the ONE owner of this list.
 *
 * `<PlayerProvider>` imports it to subscribe to every event on mount,
 * `removeAllListeners()` iterates it when no event is named, and the
 * test suite derives its expectation from it. A second hand-written
 * copy of this list is how the count drifted in the first place.
 */
export const ALL_PLAYER_EVENTS: readonly PlayerEventName[] = [
  'onFileLoaded',
  'onLoadRequested',
  'onPlaybackStateChanged',
  'onPositionChanged',
  'onDurationChanged',
  'onPropertyChanged',
  'onTracksChanged',
  'onChapterChanged',
  'onVideoParamsChanged',
  'onError',
  'onBuffering',
  'onCacheFill',
  'onCacheState',
  'onSeekable',
  'onSeeking',
  'onEndFile',
  'onPlaybackRestart',
  'onEndReached',
  'onAudioDeviceChanged',
  'onVolumeChanged',
  'onSpeedChanged',
  'videoReconfig',
  'onPipModeChanged',
  'onPipPlayPause',
  'onPipExpand',
  'onPipClose',
];
