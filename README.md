# FoldMotion (v1.0.0)

Suction trapezoid, 3D tilt, and curved paper transition physics LSPosed module for **ColorOS 16 System Launcher** (`com.android.launcher`).

## Features

- **Rust-Accelerated Frame Engine (`libfoldmotion_rs.so`)**: Computes 3D perspective tilt matrices (`setTransformationMatrix4x4`), 12-point SurfaceFlinger warp meshes (`setWarpEffect`), and icon-synced crop geometry in a single JNI call (`FoldMath.nativeComputeFrame`).
- **Resolution & DPI Independent**: Dynamically reads real display metrics (`Display.getRealMetrics`) and normalizes perspective camera distance and crop thresholds to screen dimensions, preventing size or distortion glitches across 720p, 1080p, 1.5K, 2K, tablets, foldables, and custom Developer Options DPI settings.
- **Icon-Synced Morphing**: Smoothly morphs corner radius, surface crop, and icon-layer alpha from the home screen icon silhouette into the app window.
- **Widget & Gesture Guards**: Automatically suppresses suction warp on non-square home screen widgets and handles navpill home gestures, Recents launches, and Floating Window (ZoomWindow) transitions cleanly.
- **Live Settings UI & Preview**: Includes a real-time interactive curve/trapezoid preview (`MotionPreviewView`), adjustable **Suction Warp** (`0%–350%`), **3D Tilt Strength** (`0%–200%`), **Uncurl Completion** (`80%–98%`), **Uncurl Speed** (`0.15x–2.50x`), **Animation Rate** (`0.25x–2.50x`), and a **Restart Launcher** shortcut.

## Requirements

- **OS**: ColorOS 16 (Android 16) with System Launcher (`com.android.launcher`) supporting `SurfaceControl.Transaction.setWarpEffect` and `setTransformationMatrix4x4`
- **Framework**: LSPosed (API 93+)
- **Architecture**: `arm64-v8a`

## Installation

1. Install `FoldMotion_v1.0.0.apk`.
2. Open **LSPosed Manager** → **Modules** → enable **FoldMotion**.
3. Ensure **System Launcher** (`com.android.launcher`) is checked in module scope.
4. Reboot or restart System Launcher (or use the **Restart Launcher** button inside FoldMotion).

## Building from Source

Requires `rustc` (with `aarch64-linux-android` / ARM64 target), OpenJDK 11+, `aapt2`, `d8.jar`, `apksigner.jar`, and `python3`.

```bash
bash build.sh
```

The signed APK will be generated at `build/FoldMotion_v1.0.0.apk`.

## Diagnostics

If hooks fail to attach on a specific ColorOS 16 build, check `/data/adb/lspd/log/modules_*.log` for `[WARN]` lines under `FoldMotion:`.
