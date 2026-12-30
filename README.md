# ColorOS-FoldMotion

![FoldMotion](banner.png)

## What it does

Stock ColorOS / OxygenOS / realme UI launcher opens and closes apps with a flat, plain rectangle scale. **FoldMotion** replaces that with a curved trapezoid suction effect and 3D tilt, pulling the app window into and out of its home screen icon.

All the heavy math (3D perspective matrix, 12-point SurfaceFlinger warp mesh, and icon-synced crop) runs in a small Rust library (`libfoldmotion_rs.so`) so frame updates stay fast. Home screen widgets, Recents launches, and Floating Window transitions are guarded so they don't get warped by mistake.

## Requirements

- Root (Magisk, KernelSU, KernelSU-Next, or APatch)
- LSPosed with **System Launcher** (`com.android.launcher`) enabled in scope
- Restart System Launcher after enabling the module (there's a **Restart Launcher** button inside the app)

## Tested on

- ColorOS 16.0.7
- KernelSU-Next
- LSPosed 2.2.2
- `arm64-v8a`

Screen size and density are read dynamically via `Display.getRealMetrics`, and camera distance / crop thresholds scale from the current screen width and height instead of hardcoded pixels. It should behave consistently across 720p, 1080p, 1.5K, 2K, foldables, tablets, portrait/landscape, and custom DPIs.

If a ROM build doesn't support `SurfaceControl.Transaction.setWarpEffect` or `SurfaceProperties.setMatrix4x4`, or if a hook target changed, it logs `[WARN]` in LSPosed instead of crashing the launcher.

## How it works

1. **Rust Direct `libgui.so` & Slab Engine (`libfoldmotion_rs.so`):** Calculates the 4x4 perspective tilt matrix, 12-point warp mesh, edge-distance gain, and synced crop height in Rust, applying transforms directly into `/system/lib64/libgui.so` (`Transaction::setTransformationMatrix4x4`, `setWarpEffect`, `setAlpha`, `setCornerRadius`, `setMatrix`, `setPosition`, `setWindowCrop`, `setLayer`, `reparent`, `show`/`hide`) wrapped in strong `ASurfaceControl_acquire`/`release` references, backed by a 96-slot `SurfaceFxSlab` (with single-call direction-resolved window/icon sync and `2s` stale-pointer guard), a 64-slot `SpringClockSlab`, pooled `ASurfaceTransaction` commits, and process-global `"oplus.surface_fx.reader"` (`ObjLongConsumer<float[]>`) + `"oplus.surface_fx.commit"` (`BiConsumer<long[], float[]>`) bridges (graceful fallback to JNI/Java if any symbol is unavailable).
2. **Lock-Free Surface Cache (`SurfStateRing`):** 64-slot lock-free `(scPtr, WeakReference<SurfaceControl>)` table + 16-slot `Qtm9` identity ring eliminating eviction thrash during >4-app parallel transitions, paired with `sPaintLock` + refcounted ColdThumb handoff (`mHandlerRemoveCallbacks` cached, pooled native cleanup).
3. **Icon-Synced Crop & Corners:** Hooks `IconLayerUpdater.updateIconLayer` (reentry-guarded), `FloatingIconView.update`, `setCornerRadius`, `setWindowCrop`, and `setAlpha` so opening/closing windows morph smoothly into/out of home icons.
4. **Zero-Latency Launch Pipeline (`LaunchLatencyBooster`):** Renders live warm `TaskSnapshot` (`HardwareBuffer` zero-copy `setBuffer` + scaled CPU fallback) into ColorOS PreStart3 when `preStartResult(false)` arrives for running warm apps (no 950ms cold-hold), restores async `ACTION_DOWN` `OplusActivityManager.startProcess` pre-wake, lowers click/PreStart debounce from `200ms` → `55ms`, enables `CustomRectFSpringAnim.setDoFirstFrameOnCurrentThread(true)` on open launches, and elevates `com.android.launcher` UI thread (`-8`), `RenderThread` (`-10`), and `hwuiTask*` (`-8`) priorities without modifying system props or ZRAM.
5. **Parallel >4-App Unlocker (`ParallelLaunchUnlocker`):** Ref-counts `LAYER_TYPE_HARDWARE` on `OplusWorkspace`, `OplusDragLayer`, `CellLayout`, and `OplusLauncherAllAppsContainerView` (with `1500 ms` watchdog expiry), applies `OplusDepthController.syncSurfaceTransaction` directly (`tx.apply()` + `tx.close()`) without `new SyncRtSurfaceTransactionApplier`, coalesces `setWallpaperZoomOut` Binder IPC onto a dedicated daemon thread (`FoldZoomOut`), skips `IconSurfaceProvider.clearSurfaceWhenHidden` EGL clears while pooling 16 icon `SurfaceControlHolder`s by dimension with Rust `nativeCommitReparent` and shielding still-animating holders via `DisplacedHolderTable`, unlocks up to 16 concurrent launches in separate `sRemoteMultiOpenGate` / `sPreStartMultiOpenGate` tables (`16` slots each) without altering `mergedTransition == null` or hidden-app safety checks, and suppresses full-tree `OplusDragLayer` relayout/invalidate storms during invisible `BlockableListenerView` attach/detach.
6. **Launcher Overhead Trimming (`OplusLauncherPerfHooks`):** Eliminates verified ColorOS telemetry, click-path statistics (`LauncherLayoutStatisticsManager`, `FolderStatisticsManager`, `OplusTracker`), disk log spam, and `Debug.getCallers` stack walks across all launcher threads (including `ClientBlurCtrl.setBlur` on `ANIM_EXECUTOR`) without altering blur or user-facing features.
7. **Guards:** Skips suction warp on non-square widget buffers and fixed-rotation / cross-orientation landscape targets, ignores Recents card launches (`composeRecentsLaunchAnimator`), and hands off cleanly to Floating/Mini Window animations.

## Settings (in the FoldMotion app)

- **Live Preview** - preview curve and trapezoid warp live while adjusting sliders.
- **Enable FoldMotion** - master toggle (updates live via `ConfigProvider`).
- **Clean Funnel Pinch** - stronger inward pinch on the lower corners to avoid outward horns.
- **Icon-Synced Morphing** - syncs window crop, corner radius, and icon alpha with the launcher icon.
- **Suppress Hot Parallel Corners** - clamps leftover corner radius right before full-screen settle.
- **Instant Cold Launch** - starts cold app openings immediately from the launcher thumbnail layer and accelerates warm app launches via `TaskSnapshot` PreStart3, touch-down process pre-wake, and zero-VSync first-frame rendering.
- **Suction Warp** (`0–350%`) - how strongly the window sucks toward the icon.
- **3D Tilt Strength** (`0–200%`) - perspective tilt intensity based on icon position.
- **Uncurl Completion** (`80–98%`) - when the open warp finishes flattening out.
- **Uncurl Speed** (`0.15x–2.50x`) - how fast the warp uncurls back to flat.
- **Animation Rate** (`0.25x–2.50x`) - scales `ValueAnimator` durations and spring frame clocks.
- **Reset Defaults** & **Restart Launcher** - reset settings or restart the launcher in one tap.

## Building from source

Needs `rustc` (`aarch64-linux-android` / ARM64), OpenJDK 11+, `aapt2`, `d8.jar`, `apksigner.jar`, and `python3`:

```bash
bash build.sh
```

Output APK: `build/FoldMotion_v1.0.5.apk`.

## License

See [LICENSE](LICENSE).
