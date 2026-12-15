# ColorOS-FoldMotion

## What it does

By default, ColorOS / OxygenOS / realme UI System Launcher opens and closes apps with a flat, rigid rectangular window scale. **FoldMotion** transforms app launch and close transitions into fluid **suction trapezoid & curved paper physics** — dynamically warping the app window toward its home screen icon with 3D perspective tilt, edge-distance suction, and icon-synced corner/crop morphing powered by a native Rust engine (`libfoldmotion_rs.so`).

When you swipe home, launch apps from the home screen or dock, or hold the navigation pill during a gesture, FoldMotion smoothly adapts in real time while automatically suppressing warp on non-square home screen widgets, Recents launches, and Floating Window (ZoomWindow) transitions.

## Requirements

- Root (Magisk, KernelSU, KernelSU-Next, or APatch)
- LSPosed (Scope: **System Launcher** / `com.android.launcher`)
- Restart System Launcher after enabling (or tap **Restart Launcher** in the FoldMotion app).

## Tested on

- ColorOS 16
- KernelSU-Next
- LSPosed
- `arm64-v8a`

It is designed to work across ColorOS 16 / OxygenOS 16 / realme UI 7 devices of any screen resolution or DPI. Display dimensions are refreshed dynamically via `Display.getRealMetrics`, and 3D perspective camera distance, widget detection, and crop thresholds scale from live screen dimensions (`sScreenW` / `sScreenH`), so it adapts to HD+, FHD+, 1.5K, QHD+, foldables, tablets, custom Developer Options DPIs, Portrait, and Landscape without hardcoded pixel assumptions.

If a device or ROM does not expose Oplus `SurfaceControl.Transaction.setWarpEffect` or `SurfaceProperties.setMatrix4x4`, or if native symbols change on a launcher build, the hook logs `[WARN]` diagnostics in LSPosed rather than crashing System Launcher.

## How it works

1. **Rust-Accelerated Frame Engine (`libfoldmotion_rs.so`):** Computes the 3D perspective tilt 4×4 matrix, 12-point SurfaceFlinger warp mesh, radial edge-distance gain (`edge_gain`), and icon-synced crop height in a single JNI call (`FoldMath.nativeComputeFrame`), compiled with `-C opt-level=3 -C lto=thin -C panic=abort`.
2. **SurfaceFlinger 3D Tilt & Mesh Warp:** Hooks `SurfaceTransaction$SurfaceProperties.setMatrix` to apply row-major `setMatrix4x4` perspective tilt and `setWarpEffect` curved trapezoid meshes directly onto app window surfaces.
3. **Icon-Synced Crop & Corner Morphing:** Hooks `IconLayerUpdater.updateIconLayer`, `FloatingIconView.update`, `setCornerRadius`, `setWindowCrop`, and `setAlpha` so the app window's silhouette, aspect ratio, and corner radius morph seamlessly from the home screen icon.
4. **Widget, Recents & Floating Window Guards:** Detects non-square widget buffers in `IconLayerUpdater`, suppresses warp on Recents card launches (`composeRecentsLaunchAnimator`), and cleanly hands off to Floating/Mini Window (`createAnimateToFloatOrMiniWindow`) without snapping.

## Settings (in the FoldMotion app)

- **Live Motion Preview** — real-time interactive preview of suction warp, 3D tilt, uncurl completion, uncurl speed, and clean funnel geometry.
- **Enable FoldMotion** — master switch (live-synced via `ConfigProvider` without restarting).
- **Clean Funnel Pinch** — stronger inward lower-corner pinch to eliminate outward corner horns.
- **Icon-Synced Morphing** — morphs app window crop, corner radius, and icon alpha to match the launcher icon silhouette.
- **Suppress Hot Parallel Corners** — clamps lingering corner radius near full-screen settle (`sx >= 0.945`).
- **Suction Warp** (`0–350%`) — strength of the curved trapezoid suction toward the icon.
- **3D Tilt Strength** (`0–200%`) — intensity of 3D perspective tilt based on icon screen position.
- **Uncurl Completion** (`80–98%`) — progress point where the open warp finishes uncurling.
- **Uncurl Speed** (`0.15x–2.50x`) — speed of the uncurl tail from curved warp back to flat.
- **Animation Rate** (`0.25x–2.50x`) — scales both `ValueAnimator` durations and spring `doAnimationFrame` clocks.
- **Reset Defaults** & **Restart Launcher** — one-tap reset and instant System Launcher restart.

## Building from Source

Requires `rustc` (`aarch64-linux-android` / ARM64), OpenJDK 11+, `aapt2`, `d8.jar`, `apksigner.jar`, and `python3`:

```bash
bash build.sh
```

The signed APK will be generated at `build/FoldMotion_v1.0.0.apk`.

## License

See [LICENSE](LICENSE) for details.
