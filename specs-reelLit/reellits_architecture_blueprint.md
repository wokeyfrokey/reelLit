# reelLits — Architecture Blueprint

> **Origin:** Handed off from `phosLit` (`com.phoslit.app`), preserving its core Camera2, OpenGL ES 3.0, color science, zero-dependency stack, and self-updater DNA—re-architected for real-time 24/30/60 fps motion-picture capture.

---

## 1. Project Identity & Tech Stack

| Attribute | Value |
| :--- | :--- |
| **Application ID** | `com.reellits.app` (installs cleanly alongside `phosLit`) |
| **Language / JVM** | 100% Kotlin, JVM 17 |
| **Build Tooling** | AGP 8.7+, Kotlin 2.0+, `viewBinding = true`, `buildConfig = true` |
| **SDK Targets** | `compileSdk = 35`, `minSdk = 31`, `targetSdk = 35` |
| **Dependencies** | `core-ktx`, `appcompat`, `material`, `constraintlayout`, `recyclerview`, `lifecycle-runtime-ktx`, `kotlinx-coroutines-android` (zero third-party networking, JSON, or media libraries) |
| **CI/CD & Updates** | `.github/workflows/build-head.yml` + `GitHubUpdater.kt` (private-repo 302 redirect safe: `instanceFollowRedirects = false`) + `FileProvider` |

---

## 2. High-Level Data Flow (Frame-to-File)

```text
[Camera2 HAL]
  │  TEMPLATE_RECORD (1080p / 4K, 16:9)
  │  EDGE_MODE_OFF, NR_MODE_OFF
  ▼
[SurfaceTexture] ──(OnFrameAvailableListener)──► [EGL14 Shared Context]
                                                        │
                     ┌──────────────────────────────────┴──────────────────────────────────┐
                     ▼                                                                     ▼
          [Passes 1–3: 1/4-Res Blur FBO]                                        (Skipped if halation,
           Ping-Pong 9-tap Gaussian                                              bloom, clarity == 0)
           (fboA ↔ fboB)
                     │
                     ▼
          [Pass 4: Full-Res Composite]
           ├─ Motion UV Transform: Gate Weave, Imperfection Shake, Rolling Shake + Overscan
           ├─ Pre-LUT: CA, Sharpen, Light/WB, 256×1 Curve, Halation/Bloom
           ├─ 3D LUT: 33³ RGB16F trilinear (uIntensity)
           ├─ Post-LUT: Vibrance, Sat, 8-Band HSL, Split Toning
           ├─ Film Finish: Animated Grain, Matte Fade, Vignette, Temporal Flicker
           └─ Aspect Gate Mask: 16:9 / 1.85:1 / 2.39:1 / 4:3
                     │
         ┌───────────┴───────────┐
         ▼                       ▼
[Viewfinder EGLSurface]   [MediaCodec Input EGLSurface]
 (w/ Zebras & Before/      (video/avc H.264, COLOR_FormatSurface)
  After Hold overlays)     (Overlays ALWAYS 0.0)
                                 │  EGLExt.eglPresentationTimeANDROID(timestamp)
                                 ▼
                           [MediaMuxer] ◄── [AudioRecord 44.1kHz PCM → 128kbps AAC]
                                 │
                   ┌─────────────┴─────────────┐
                   ▼                           ▼
         DCIM/reelLits/*.mp4         Documents/reelLits/*.json
```

---

## 3. Core Interface Seams & Module Boundaries

Strict package boundaries keep heavy modules swappable (e.g., future Rust/Vulkan migration) without rewriting the app shell:

| Package | Primary Classes | Responsibility |
| :--- | :--- | :--- |
| `core/` | `CinemaLookParams.kt`, `CubeLut.kt` | Immutable data contracts with zero Android/GL dependencies. Holds grading parameters + motion controls (`gateWeave`, `imperfectionShake`, `rollingShake`, `flicker`, `aspectGate`). |
| `camera/` | `CinemaCameraController.kt` | Physical lens enumeration (`0.6x`, `1x`, `3x`, `5x`), `CONTROL_ZOOM_RATIO`, FPS validation against `CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES`, and 180° shutter lock (`CONTROL_AE_MODE_OFF`, `SENSOR_EXPOSURE_TIME = 1/(2*fps)`). Drops `RAW_SENSOR` / `DngCreator` surfaces to prevent HAL throttling. |
| `gl/` | `CinemaRenderer.kt` | Owns the EGL14 shared context, VAO/VBO, cached uniform locations, `SurfaceTexture`, 1/4-res ping-pong blur FBOs, and single-source GLSL shaders. Runs event-driven on `RENDERMODE_WHEN_DIRTY`. |
| `video/` | `FilmVideoRecorder.kt` | Manages `MediaCodec` (H.264 `COLOR_FormatSurface`), `AudioRecord` (44.1 kHz mono PCM → 128 kbps AAC), and `MediaMuxer`. Atomic `IS_PENDING` MediaStore writes paired with `.json` recipe sidecars. |
| `lut/` | `CubeLutParser.kt`, `BuiltInFilmLuts.kt` | Asynchronous `17³` / `33³` / `65³` `.cube` parsing (`Dispatchers.Default`) + 33³ procedural trademark-free film stocks. |
| `templates/` | `TemplateStore.kt`, `PresetAdapter.kt` | Pure JSON serialization/deserialization of `CinemaLookParams` (extended from `phosLit` schema). |
| `ui/views/` | `ToneCurveView.kt`, `LiveHistogramView.kt` | Lightweight custom views for interactive curves and live telemetry without third-party UI libraries. |
| `updater/` | `GitHubUpdater.kt` | Zero-dependency `HttpURLConnection` self-updater handling private-repo 302 redirects safely without forwarding `Authorization` headers to the CDN. |

---

## 4. Threading & EGL14 Sync Rules

1. **Camera Thread (`HandlerThread`):**
   - Exclusively manages `CameraDevice`, `CameraCaptureSession`, and `CaptureRequest` updates (lenses, zoom, ISO, shutter speed, FPS).
2. **GL Render Thread:**
   - Exclusively owns the `EGLContext` and all textures/FBOs.
   - On `SurfaceTexture.OnFrameAvailableListener`, updates the external texture and runs **Passes 1–3 once per frame**.
   - Renders Pass 4 to the **Viewfinder EGLSurface** (with `uShowZebra` and `uBeforeAfter` enabled as toggled).
   - If recording is active:
     1. `eglMakeCurrent(display, codecSurface, codecSurface, context)`
     2. Render Pass 4 with viewfinder-only overlays forced to `0.0`
     3. Stamp `EGLExt.eglPresentationTimeANDROID(display, codecSurface, surfaceTexture.timestamp)`
     4. `eglSwapBuffers(display, codecSurface)`
     5. Restore `eglMakeCurrent` back to the Viewfinder surface.
3. **Audio & Muxer Thread(s):**
   - Dedicated `AudioRecord` loop feeding the AAC `MediaCodec`.
   - Dedicated drain loop that waits for both video and audio `BUFFER_FLAG_CODEC_CONFIG` before calling `MediaMuxer.start()`.
4. **Main Thread (UI):**
   - Pure state and telemetry via `viewBinding` + `StateFlow`. Zero allocations inside per-frame callbacks.

---

## 5. Motion & Imperfection Layer (Pass 4 Shader Math)

To keep motion emulation clean and free of black border artifacts:

- **UV Overscan & Transform (Pre-Sampling):**
  - Combine `gateWeave` (low-frequency organic X/Y drift, $\le 0.004$ UV amplitude), `imperfectionShake` (higher-frequency handheld micro-shake), and `rollingShake` (vertical-row phase offset driven by `vUv.y` and `uTime`).
  - Apply subtle overscan scaling: `1.0 + (uGateWeave + uImperfectionShake) * 0.012` so frame edges never leak black borders.
- **Temporal Flicker (Post-LUT / Film Finish):**
  - Modulate luminance smoothly: `1.0 + sin(uTime * 1.7) * sin(uTime * 0.63) * uFlicker * 0.045` (plus optional subtle high-frequency projector shutter flicker).
- **Aspect Gate Masks (Final Stage):**
  - Hard-letterbox/pillarbox for `16:9` (Full), `1.85:1` (Academy), `2.39:1` (Scope), and `4:3` (8mm Reel). Applied on **both** viewfinder and encoder passes for true WYSIWYG output.

---

## 6. UI & Repository Layout

- **Theme:** Apple-inspired dark OLED canvas (`#000000`), translucent dark capsules (`#1C1C1E` / `#2C2C2E`, 1dp `#26FFFFFF` hairlines), warm amber accent (`#FF9F0A`), tabular numerals (`tnum`), 44dp+ touch targets.
- **Top Telemetry Bar:** `24/30/60 FPS` pill, `1080P / 4K` pill, `180°` shutter lock pill, `ZEBRA` toggle, live ISO/shutter readout, `MM:SS` recording timer, and GitHub updater status badge.
- **Bottom Dock State Machine:** `CAMERA ↔ PRESET_EDITOR`
- **6-Tab Inline Editor:** `LUT | Light | Curve | Color | Effects | Motion` (using reusable `item_param_row` components with amber sliders, editable numeric pills, and tap-label-to-reset).

```text
reelLits/
├── .github/workflows/build-head.yml
├── app/build.gradle.kts              # Dynamic GIT_SHA, CI_VERSION_CODE, signingConfig
└── app/src/main/java/com/reellits/app/
    ├── MainActivity.kt
    ├── core/       (CinemaLookParams.kt, CubeLut.kt)
    ├── camera/     (CinemaCameraController.kt)
    ├── gl/         (CinemaRenderer.kt)
    ├── video/      (FilmVideoRecorder.kt)
    ├── lut/        (CubeLutParser.kt, BuiltInFilmLuts.kt)
    ├── templates/  (TemplateStore.kt, PresetAdapter.kt)
    ├── ui/views/   (ToneCurveView.kt, LiveHistogramView.kt)
    └── updater/    (GitHubUpdater.kt)
```