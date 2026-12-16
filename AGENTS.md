# AGENTS.md — `@simba-dev/react-native-media-player` Operating Guide

> **Purpose:** Single source of truth for AI agents and maintainers working in `X:\Development\SIMBA\react-native-media-player` — the public Android `libmpv` React Native media player package (`@simba-dev/react-native-media-player`). Read this file first before modifying TypeScript APIs, Fabric views, TurboModules, Kotlin/JNI playback code, or publishing to npm.

> [!IMPORTANT]
> **Engineering & Coding Standards (Mandatory for Every Change)**
> 1. **International Coding Standards & Architecture Analysis:** Always analyze structure before writing code. Follow **SOLID**, **DRY**, **KISS**, and clean **JS ↔ TurboModule ↔ Kotlin ↔ libmpv** boundaries. Keep public APIs minimal, strongly typed, headless, and backward-compatible within the current major version.
> 2. **Verify via Official Docs / Internet When in Doubt:** Before changing React Native Fabric / TurboModule Codegen specs, Android `MediaSessionCompat` / Foreground Service / Picture-in-Picture APIs, or `libmpv` options, **always verify against official React Native, Android Developer, and mpv documentation** — never guess from memory.

---

## 1. Repository & Package Map

| Item | Value |
| --- | --- |
| **Package Name** | `@simba-dev/react-native-media-player` (public npm package, MIT license) |
| **Git Remote / Branch** | `https://github.com/pavalep/react-native-media-player.git` (`main`) |
| **Primary Consumer** | `../Simba_EXPO` (Expo SDK 58 + RN 0.88.1) & `../MOBILE_APP_REACT_NATIVE` (RN 0.86) |
| **Peer Dependencies** | `react >= 18.0.0`, `react-native >= 0.76.0` (New Architecture: Fabric + TurboModules) |
| **Codegen Spec** | `SimbaPlayerSpec` (`jsSrcsDir: "src"`, `type: "all"`) |
| **Maintainer** | `Paval E P` (`pavalep@varnalabs.dev`, GitHub: `pavalep`) |

### Directory Layout

```text
react-native-media-player/
├── src/
│   ├── index.ts              # Public API barrel (keep strictly curated & SemVer-safe)
│   ├── specs/                # React Native Codegen TurboModule & Fabric component specs
│   ├── bridge/               # Typed JS wrappers over MpvPlayerModule native bridge
│   ├── components/           # <PlayerProvider>, <SimbaVideo> (Fabric view), <SimbaPlayer>
│   ├── hooks/                # usePlayerActivity, useOpenWithResume, useLaunchPlayback, etc.
│   ├── stores/               # Internal Zustand state stores (state vs 4Hz progress split)
│   └── types/                # Public TypeScript types (PlayerConfig, PlayerState, PlayerProgress, etc.)
├── android/
│   ├── build.gradle          # Android library Gradle config + profile/delivery hooks
│   ├── consumer-rules.pro    # R8/ProGuard keep rules shipped to host apps
│   └── src/main/
│       ├── AndroidManifest.xml
│       └── java/.../         # Kotlin native engine:
│           # MPVLib.kt, PlaybackHost.kt, MpvBridgeModule.kt, MpvFileOptions.kt,
│           # MpvRenderView.kt, MpvRenderViewManager.kt, MpvRenderViewRegistry.kt,
│           # PipManager.kt, PipNativeEntry.kt, PipAutoEnterPolicy.kt, PipSourceRect.kt,
│           # MediaPlaybackService.kt, NotificationArtwork.kt, PlaybackState.kt,
│           # PlayerSurface.kt, ResizeMode.kt, PlayerPackage.kt
├── scripts/
│   └── download-native.js    # postinstall fetcher for prebuilt libmpv .so binaries by profile/delivery
├── assets/                   # Packaged library assets
├── CHANGELOG.md              # Per-version release notes (mandatory on every release)
└── package.json              # Strict `files` allowlist for npm tarballs
```

---

## 2. Non-Negotiable Architecture Contracts

1. **The Library Draws No Chrome (v2.0+ Contract):**
   - Never re-introduce default UI controls, overlays, or opinionated buttons into this package.
   - Consumers own 100% of player chrome via `renderControls` on `<PlayerProvider>` or their own React tree around `<SimbaVideo>`.
2. **Single-Activity, Single-Engine Design:**
   - Playback and Picture-in-Picture belong to the **native engine** (`PlaybackHost` / `MPVLib`), NOT to a React view instance.
   - `<SimbaVideo>` (`MpvRenderView`) is an ordinary Fabric view in the consumer's tree; resizing, moving to a mini-dock, or entering/exiting PiP MUST attach/re-layout the existing engine without destroying playback or re-creating `libmpv`.
3. **State vs. Progress Hook Split (`usePlayer` vs. `usePlayerProgress`):**
   - Keep high-frequency time/buffer updates isolated in `usePlayerProgress()` (native side coalesces `time-pos` at `250ms` / `4 Hz` + one-shot mount hydration; **zero JS polling timers**).
   - Keep `usePlayer()` subscribed only to lifecycle, playback state, tracks, volume, speed, and commands so scrubbers never force-re-render controls and vice versa.
4. **Dual-Path Picture-in-Picture (PiP):**
   - Preserve both in-app PiP entry (`commands.enterPip()`) and OS HOME-gesture synchronous PiP entry (`PipNativeEntry` / `notifyUserLeaveHint` / `PipAutoEnterPolicy` / `PipSourceRect`). Never break synchronous chrome hiding before `enterPictureInPictureMode`.
5. **Foreground MediaService & Lockscreen Controls:**
   - `MediaPlaybackService.kt` + `MediaSessionCompat` + `NotificationArtwork.kt` must safely handle Android 13–16 foreground service restrictions, audio focus loss, and artwork decode failures without crashing the host app.

### Class Structure, Inheritance & Design Patterns

Keep both the TypeScript and Kotlin layers cleanly layered — never turn `MpvBridgeModule.kt` or `PlayerProvider.tsx` into a god class:

1. **TurboModule & Fabric Adapter/Bridge (`src/specs/` + `src/bridge/` + `MpvBridgeModule.kt`):**
   - `NativeMpvPlayer.Spec extends TurboModule` and `SimbaVideoViewNativeComponent.NativeProps extends ViewProps` define the strict Codegen contract.
   - `MpvPlayerModuleBridge` (TS) and `MpvBridgeModule` (Kotlin) act as thin **Adapters** — translate/validate arguments and delegate all playback/PiP/service work to native domain singletons.
2. **Singleton Engine & Registry (`PlaybackHost`, `MPVLib`, `MpvRenderViewRegistry`, `PlayerSurface`):**
   - `PlaybackHost` and `MPVLib` own the single process-wide `libmpv` lifecycle.
   - `MpvRenderView extends SurfaceView` (managed by `MpvRenderViewManager extends SimpleViewManager<MpvRenderView>`) is a pure presentation surface registered via `MpvRenderViewRegistry`.
3. **Observer & Event Coalescing (`MPVLib.MpvEventListener`):**
   - Native mpv property observers push structured events through `MpvErrorContract` / `PlaybackState` and coalesce `time-pos` at 4 Hz before crossing the RN bridge into split Zustand stores (`usePlayer` vs. `usePlayerProgress`).
4. **Pure Policy & Value Objects (Kotlin `internal object`):**
   - Isolate deterministic rules and math into stateless objects (`PipAutoEnterPolicy`, `PipSourceRect`, `ResizeMode`, `MpvFileOptions`, `MpvErrorContract`, `ArtworkPath`, `ArtworkSizing`) so they stay unit-testable and free of Android `Activity`/ReactContext coupling.
5. **Headless Provider & Hook Composition (TypeScript):**
   - Compose capabilities via focused hooks (`usePlayer`, `usePlayerProgress`, `usePlayerActivity`, `useOpenWithResume`, `useOpenPlaylist`) and thin providers (`<PlayerProvider>`, `<PlayerResumeProvider>`, `<SimbaPlayer>`) rather than monolithic wrapper components.

---

## 3. Native Android, `libmpv` & Packaging Gotchas (Already Solved — Do Not Relearn)

1. **ARM64 Real-Device Black Video (`MpvRenderView` / `SurfaceView`):**
   - Never break surface lifecycle ordering (`surfaceCreated` / `surfaceChanged` / `surfaceDestroyed`) or detach the mpv `wid` prematurely during layout/orientation/PiP transitions.
   - Keep `MpvRenderViewRegistry` clean so hot-swapping between expanded and mini surfaces never leaks a stale `Surface`.
2. **ABI Symbol Preservation & Native Binary Distribution:**
   - Prebuilt `libmpv` `.so` files are **NOT committed or packed into the npm tarball** (`!android/src/main/jniLibs/` in `package.json#files`). They are fetched at `postinstall` by `scripts/download-native.js` based on the consumer's `package.json#reactNativeMediaPlayer` (`profile`: `medium` / `full`, `delivery`: `bundled` / `on-demand` Play Feature Delivery `mpv_engine`).
   - Any changes to `android/build.gradle` or `scripts/download-native.js` must preserve both `bundled` and `on-demand` delivery modes.
3. **R8 / ProGuard (`android/consumer-rules.pro`):**
   - Any new Kotlin class/method called from JNI (`MPVLib`, native callbacks) or React Native reflection MUST have an explicit `-keep` rule in `android/consumer-rules.pro` so release AAB builds with R8 enabled never crash with `NoSuchMethodError`.
4. **Codegen Spec Stability (`src/specs/`):**
   - Changes to TurboModule or Fabric spec method signatures affect native Android codegen interfaces. Update the Kotlin implementation (`MpvBridgeModule.kt` / `MpvRenderViewManager.kt`) in the exact same commit and verify a full consumer Android build (`Simba_EXPO`).
5. **Clean npm Tarball (`package.json#files`):**
   - Never ship `__tests__/`, `__mocks__/`, `example/`, `md/`, `.env`, `delete_me/`, or `android/build/` to npm. Verify with `npm pack --dry-run` before publishing.

---

## 4. Public Package & SemVer Discipline

Because `@simba-dev/react-native-media-player` is a **public npm package**:
- **Patch (`x.y.Z`):** Native/JS bug fixes, crash guards, buffering/PiP fixes, R8 rules — zero breaking API changes.
- **Minor (`x.Y.0`):** Backward-compatible new commands, props, hooks, config options, or native capabilities.
- **Major (`X.0.0`):** Breaking public API or native integration changes (must include migration notes in `CHANGELOG.md` and `README.md`).
- **Mandatory on every release:** Update `package.json` version and `CHANGELOG.md`, run `npm run prepack` (`typecheck && test`), and test in `../Simba_EXPO` before running `npm publish`.

---

## 5. Commands & Verification

```bash
npm run typecheck         # tsc --noEmit (zero TS errors)
npm test                  # Jest unit test suite
npm run test:coverage     # Coverage report
npm run prepack           # Full pre-publish gate: typecheck && test
npm pack --dry-run        # Inspect exact files included in npm tarball
```

For Kotlin / JNI / Fabric / PiP changes, also verify by building and running in `../Simba_EXPO` on an Android emulator or physical ARM64 device.

---

## 6. Supporting Docs & Secret Hygiene

- Keep the repo root clean (`README.md`, `CHANGELOG.md`, `AGENTS.md`). Put any new architecture/benchmark/design notes inside `md/UPPER_SNAKE_CASE.md` (already excluded from npm via `!md/` in `package.json#files`).
- Never commit `.env`, npm auth tokens (`.npmrc` secrets), or local scratch artifacts (`delete_me/`).

---

## 7. Git Hygiene, Dated Branching & Definition of Done (DoD)

- **Dated Branch Naming (Mandatory):** Use `<type>/YYYY-MM-DD-<short-kebab-slug>` for all new branches (e.g., `fix/2026-12-16-pip-surface-reattach`, `feat/2026-12-16-audio-boost-filter`, `refactor/2026-12-16-mpv-event-bridge`, `chore/2026-12-16-release-3.6.5`).
- **Proactive Branch & PR Flow:** Never push directly to `main`. Create a dated branch, commit cleanly, push to `origin`, open a **GitHub Pull Request** into `main` with a clear summary and verification results, merge via PR, delete the branch, and sync `main`.
- **Commits:** Small, focused **Conventional Commits** (`feat:`, `fix:`, `refactor:`, `perf:`, `test:`, `chore:`, `docs:`).
- **Mandatory Definition of Done:**
  1. `npm run typecheck` and `npm test` pass with `0` failures.
  2. Native Kotlin/JNI/Codegen changes compile and pass smoke verification in `../Simba_EXPO`.
  3. `CHANGELOG.md` updated if preparing a package release, and `npm pack --dry-run` verified clean.
  4. `AGENTS.md` updated if any public contract, native gotcha, or build rule changed.
