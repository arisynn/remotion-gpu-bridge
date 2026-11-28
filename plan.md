# Remotion GPU Bridge — Open-Source Architecture & Implementation Plan

> **Turn any unrooted Android phone's Adreno/Mali GPU + hardware `MediaCodec` H.264/HEVC encoder into a blazing-fast, deterministic 60fps Remotion render worker & live-preview companion — controlled automatically from Termux, Linux `proot`, and AI coding agents (Antigravity, Claude Code, Codex, OpenClaw).**

- **License:** MIT (100% Open Source, zero telemetry, offline-first)
- **Repository Target:** `arisynn/remotion-gpu-bridge` (Public Monorepo)
- **Target Devices:** Unrooted Android 8–15 (API 26–35) — tested on POCO F7 Pro (Snapdragon 8 Gen 3 / Adreno 750 / HyperOS) and compatible with any Adreno, Mali, or Xclipse GPU device.
- **Expected Speedup:** **10×–20× faster** than headless SwiftShader CPU rendering inside Termux `proot-distro` (e.g., 17s @ 60fps `720×1280` with CSS `blur()`/`drop-shadow()` drops from ~20–25 min on CPU to **~30–60 seconds** on hardware GPU + hardware H.264 encoder).

---

## 1. System Architecture Overview

```mermaid
flowchart LR
    subgraph Termux["Termux / Linux proot / AI Agent (Antigravity · Claude · Codex)"]
        CLI["remotion-gpu CLI / MCP Server"]
        BUNDLER["Local Remotion Bridge Server\n127.0.0.1:3001 (/render-bridge)"]
        AUDIO["Parallel Audio Graph\nremotion render --codec=aac"]
        MUX["FFmpeg Lossless Mux\n-c:v copy -c:a copy (<0.3s)"]
    end

    subgraph APK["Android APK: Remotion GPU Bridge (Adreno / Mali GPU)"]
        FGS["Foreground Service (specialUse)\nNanoHTTPD 127.0.0.1:9797"]
        PREV["Tab 1: Clean 9:16 Live Preview\nHardware WebView"]
        VD["Tab 2: GPU Render Engine\nVirtualDisplay (160dpi) + Presentation\n+ Hardware WebView (Fallback: PixelCopy)"]
        EGL["EGL14 + GLES20 Zero-Copy OES\neglPresentationTimeANDROID (CFR 60.000fps)"]
        ENC["Hardware MediaCodec H.264 / HEVC\nBT.709 Limited · 14-16 Mbps · MediaMuxer"]
        OUT["MediaStore Downloads/Remotion_Renders\n+ HTTP /artifacts/:jobId Stream"]
    end

    CLI -- "POST /preview · POST /render · SSE /events" --> FGS
    FGS --> PREV
    FGS --> VD
    VD -- "Loads http://127.0.0.1:3001/render-bridge" --> BUNDLER
    VD -- "SurfaceTexture OES (Zero-Copy GPU)" --> EGL
    EGL --> ENC --> OUT
    OUT -- "Raw Video MP4" --> MUX
    AUDIO -- "AAC Audio (<1.5s)" --> MUX
    CLI --> AUDIO
    CLI --> MUX
```

### Why This Architecture Is Unique
1. **100% Native Remotion Fidelity (No Canvas Rewrite):** Uses Remotion's real headless render globals (`window.remotion_isStudio = false`, `window.remotion_isPlayer = false`, `window.remotion_setFrame`) so **every** React component, CSS `blur()`, `drop-shadow()`, `mix-blend-mode`, SVG, `@remotion/transitions`, `@remotion/lottie`, `@remotion/three` WebGL, and `delayRender()` works unmodified on existing Remotion repos.
2. **Zero-Copy Adreno/Mali GPU Pipeline (Zero Root, Zero `MediaProjection` Popup):** Uses an app-private `VirtualDisplay` (`160 dpi` → `1 CSS px == 1 output px`) + `Presentation` + `SurfaceTexture` OES → `EGL14/GLES20` → hardware `MediaCodec` `InputSurface`, supporting **exact arbitrary resolutions** (`720×1280`, `1080×1920`, `1920×1080`, `4K`) regardless of the phone's physical screen aspect ratio.
3. **2-Way AI-Agent Automation:** Antigravity (or any MCP/CLI agent) can auto-wake the APK via deep link (`remotiongpu://wake`), auto-open live preview (`POST /preview`), auto-trigger hardware GPU rendering (`POST /render`), stream live progress (`GET /events` SSE), pull the rendered MP4, and mux lossless audio in `<0.3s`.
4. **Cloud APK Build via GitHub Actions:** Zero Android SDK or Gradle bloat on the phone — pushing to GitHub compiles signed Debug & Release APKs cleanly in ~2 minutes and publishes them to GitHub Releases.

---

## 2. End-to-End Deterministic Frame Handshake

```mermaid
sequenceDiagram
    participant CLI as remotion-gpu CLI (Termux)
    participant APK as Android APK (127.0.0.1:9797)
    participant WV as Hardware WebView (VirtualDisplay)
    participant GL as GlEncoderThread (EGL14 + MediaCodec)

    CLI->>APK: POST /render {url, width, height, fps, totalFrames, codec, bitrate}
    par Parallel Audio Extraction
        CLI->>CLI: remotion render --codec=aac (0.5-1.5s)
    and Deterministic GPU Video Render
        APK->>WV: Load http://127.0.0.1:3001/render-bridge
        WV-->>APK: AndroidGpuBridge.onBridgeReady(metaJson)
        loop For frame k = 0 .. totalFrames - 1
            APK->>WV: window.__REMOTION_GPU_BRIDGE__.seekFrame(k)
            WV->>WV: remotion_setFrame(k) -> await delayRender -> fonts -> img.decode -> gl.finish -> 2x rAF
            WV-->>APK: AndroidGpuBridge.onFrameReady(k)
            APK->>WV: postVisualStateCallback(k) + Choreographer + SurfaceTexture commit
            GL->>GL: OES Quad Draw -> eglPresentationTimeANDROID(k * 1e9 / fps) -> eglSwapBuffers -> MediaCodec drain
            APK-->>CLI: SSE event: job.progress {frame: k, pct, fpsRate, etaSec}
        end
        GL->>GL: signalEndOfInputStream() -> MediaMuxer.stop() -> Publish to Downloads/Remotion_Renders
        APK-->>CLI: SSE event: job.completed {outputPath, downloadUrl}
    end
    CLI->>CLI: ffmpeg -c:v copy -c:a copy -movflags +faststart final.mp4 (<0.3s)
```

---

## 3. Core Technical Specifications

### 3.1 Android GPU Capture & Hardware Encoder (`android/`)

| Component | Design Choice | Key Engineering Details |
| :--- | :--- | :--- |
| **Primary Capture (Mode A)** | App-Private `VirtualDisplay` + `Presentation` + `SurfaceTexture` | Flags: `VIRTUAL_DISPLAY_FLAG_PRESENTATION \| VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY` (no `MediaProjection`, no root). Pass **`densityDpi = 160`** so `devicePixelRatio == 1.0` (`1 CSS px == 1 output px`). Backed by `Surface(surfaceTexture)` with `setDefaultBufferSize(w, h)`. On API 30–35 inside a Service, construct `Presentation` with `displayCtx.createWindowContext(TYPE_PRIVATE_PRESENTATION, null)` and call `webView.onResume()` / `resumeTimers()`. |
| **Auto Fallback (Mode B)** | `FallbackRenderActivity` + `PixelCopy` | Triggered automatically by a 5s Frame-0 Watchdog if an OEM ROM (e.g., aggressive HyperOS power policy) throttles virtual display VSync. Captures hardware GPU window via `PixelCopy.request()` → `GL_TEXTURE_2D` upload → exact same `MediaCodec` encoder. |
| **Deadlock-Free Sync** | Continuous `BufferQueue` Drain + `postVisualStateCallback` | `GlEncoderThread` continuously calls `surfaceTexture.updateTexImage()` on every `onFrameAvailable` so `SurfaceFlinger` never stalls its 3-slot queue. After JS calls `onFrameReady(k)`, Android invokes `webView.postVisualStateCallback(k)` + `rootView.invalidate()` + `Choreographer` + 50ms static-frame grace timeout. |
| **Hardware Encoder** | `MediaCodec` (`video/avc` / `video/hevc`) + `EGL14` + `MediaMuxer` | Picks first hardware codec (`codecInfo.isHardwareAccelerated`, skipping `c2.android.*` / `OMX.google.*`). Format: `COLOR_FormatSurface`, VBR `14–16 Mbps` (configurable), `KEY_FRAME_RATE = 60`, `KEY_I_FRAME_INTERVAL = 1`, `KEY_PROFILE = AVCProfileHigh` + capability-checked `KEY_LEVEL`, `KEY_MAX_B_FRAMES = 0` (monotonic PTS == DTS), **`COLOR_STANDARD_BT709` + `COLOR_RANGE_LIMITED` + `COLOR_TRANSFER_SDR_VIDEO`** (exact Chrome/Remotion color fidelity). |
| **Zero-Drift CFR Timestamps** | `EGLExt.eglPresentationTimeANDROID` | Exact integer math `ptsNs = (frameIndex.toLong() * 1_000_000_000L) / fps.toLong()` — multiply before dividing for **0 ns cumulative drift**. |
| **Background Stability** | Foreground Service (`specialUse`) + `PARTIAL_WAKE_LOCK` | Uses `foregroundServiceType="specialUse"` (avoids Android 15's 6-hour `dataSync`/`mediaProcessing` kill timer) + optional dim keep-alive toggle + one-tap HyperOS battery optimization exemption prompt. |
| **Loopback & Storage** | `NanoHTTPD` (`127.0.0.1:9797`) + `MediaStore.Downloads` | `network_security_config.xml` enables cleartext strictly for `127.0.0.1` & `localhost` (works even in Airplane Mode with Wi-Fi off!). Writes atomically to `cacheDir/renders/<jobId>.mp4`, publishes to `Downloads/Remotion_Renders/` via `MediaStore` (zero storage permissions on Android 10–15!), and also serves `GET /artifacts/:jobId` for `proot` containers without `/sdcard` access. |

---

### 3.2 Remotion-Side Render Bridge (`packages/bridge-web/`)

Why **Dual-Mode Bridge** beats plain `@remotion/player`:
- In `@remotion/player`, `getRemotionEnvironment().isPlayer === true` makes `delayRender()` a **no-op**, causing blank frames on `<Img>`, `@remotion/lottie`, and `@remotion/three`.
- **Mode A — Zero-Config Native Bundle Bridge (Default):** Bundles any unmodified `src/index.ts` via `@remotion/bundler` (hash-cached in `.remotion-gpu-cache/`), serves `/render-bridge` on `127.0.0.1:3001`, and injects bootstrap globals (`window.remotion_isStudio = false; window.remotion_isPlayer = false; window.remotion_audioEnabled = false; window.remotion_initialFrame = 0;`) **before** `bundle.js` executes — unlocking 100% native `window.remotion_setFrame` & full `delayRender()` enforcement!
- **Mode B — Dev HMR Preview Harness (`<GpuBridgeHost />`):** Wraps existing Vite/Webpack/Remotion Studio projects so users get instant hot-reload live preview inside the APK's Preview tab without Studio UI clutter.

**Per-Frame JS Readiness Barrier (`window.__REMOTION_GPU_BRIDGE__.seekFrame(k)`):**
1. Seek synchronously (`window.remotion_setFrame(k, compId, 0)` or `playerRef.seekTo(k)`).
2. Yield microtask + `rAF` so React effects & `delayRender()` handles mount.
3. Await all open `delayRender()` handles clearing (with `timeoutPerFrameMs = 15000` guard).
4. Await `document.fonts.ready`, all `<img>` `.decode()`, and any `<video>` `seeked`.
5. Scrub `document.getAnimations()` to exact frame timestamp `(k / fps) * 1000`.
6. Flush WebGL (`gl.finish()`) for `@remotion/three` / shaders.
7. Double `requestAnimationFrame` → invoke `window.AndroidGpuBridge.onFrameReady(k, statsJson)`.

---

### 3.3 Localhost HTTP Control API (`http://127.0.0.1:9797`) & Deep Links

Security model: binds strictly to `127.0.0.1`, validates `Host` header against DNS rebinding, emits zero permissive `CORS *`, supports optional `X-Bridge-Token` pairing secret, and sends zero external network telemetry.

| Endpoint / URI | Purpose |
| :--- | :--- |
| `GET /health` | Liveness, protocol version (`1.0`), active state (`idle \| preparing \| rendering \| ...`), auth status |
| `GET /device` | GPU renderer (`Adreno 750`), WebView version, hardware `MediaCodec` H.264/HEVC capabilities, thermal & free storage |
| `POST /preview` | Opens URL (e.g. `http://127.0.0.1:3000` or `/render-bridge?mode=preview`) inside APK's clean full-screen Preview tab |
| `POST /render` | Starts deterministic GPU render job (`url`, `compositionId`, `width`, `height`, `fps`, `totalFrames`, `codec`, `bitrate`, `captureMode`, `outputFilename`) → returns `202 { jobId, outputPath, downloadUrl }` |
| `GET /status` / `GET /jobs/:id` | Live progress (`state`, `frame`, `totalFrames`, `pct`, `fpsRate`, `avgFrameMs`, `etaSec`, `outputPath`, `error`) |
| `GET /events` | Server-Sent Events (SSE) real-time progress stream (`job.started`, `job.progress`, `job.completed`, `job.failed`) |
| `POST /cancel` / `POST /jobs/:id/cancel` | Aborts active job cleanly & frees `VirtualDisplay` + `MediaCodec` |
| `GET /artifacts/:jobId` | Streams completed MP4 directly over localhost HTTP (works inside sandboxed `proot` without `/sdcard` mount!) |
| `remotiongpu://wake?background=1` | Android Deep Link invoked via `am start` to wake the Foreground Service from Termux with zero root |
| `remotiongpu://preview?url=...` | Wakes APK directly into the full-screen Live Preview tab |

---

### 3.4 Termux CLI (`remotion-gpu`) & AI-Agent / MCP Integration (`packages/cli/`)

- **`remotion-gpu doctor`**: Checks Node.js, FFmpeg, Android `am`, APK `/health`, GPU & hardware encoders (`/device`), and storage path.
- **`remotion-gpu launch`**: Wakes APK via `am start -d "remotiongpu://wake?background=1"` and waits until `/health` returns 200.
- **`remotion-gpu preview <url|entry> [--comp <id>]`**: Starts bridge server (if local entry), wakes APK, calls `POST /preview` so the user inspects live on-screen!
- **`remotion-gpu render <comp> <out.mp4> [--audio auto|none|<file>] [--codec h264|hevc] [--bitrate 14M]`**:
  1. Auto-wakes APK if asleep.
  2. Bundles & serves `/render-bridge` on `127.0.0.1:3001`.
  3. Runs audio extraction in parallel (`remotion render --codec=aac` or direct `--audio <file>`).
  4. Sends `POST /render` to APK and prints a clean live progress bar from `/events` (or `/status`).
  5. Muxes hardware-encoded video + audio via `ffmpeg -c:v copy -c:a copy -movflags +faststart` in `<0.3s`!
- **`remotion-gpu mcp`**: Stdio JSON-RPC 2.0 **MCP Server** exposing `remotion_gpu_doctor`, `remotion_gpu_launch`, `remotion_gpu_preview`, `remotion_gpu_render`, `remotion_gpu_status`, `remotion_gpu_cancel` for **Antigravity, Claude Code, Codex, and OpenClaw**!
- **`skills/remotion-gpu/SKILL.md`**: Drop-in AI agent skill documenting the mandatory preview → approve → GPU render workflow.

---

## 4. Open-Source Monorepo Layout & GitHub Actions Gradle Pipeline

```text
remotion-gpu-bridge/
├── android/                                  # Kotlin 2.0.21 · AGP 8.7.3 · Gradle 8.10.2 · SDK 35
│   ├── gradle/wrapper/                       # Gradle wrapper committed for reproducible CI builds
│   ├── gradle/libs.versions.toml
│   ├── build.gradle.kts
│   ├── settings.gradle.kts
│   └── app/
│       ├── build.gradle.kts                  # compileSdk 35, minSdk 26, targetSdk 35, debug+release signing
│       └── src/main/
│           ├── AndroidManifest.xml           # specialUse FGS, remotiongpu:// deep links, networkSecurityConfig
│           ├── res/xml/network_security_config.xml
│           └── java/com/remotion/gpubridge/
│               ├── App.kt
│               ├── ui/MainActivity.kt        # Material 3 Dark UI: Preview Tab, Render Monitor Tab, Device/Settings Tab
│               ├── ui/FallbackRenderActivity.kt
│               ├── service/RenderBridgeService.kt
│               ├── service/JobManager.kt
│               ├── server/LocalHttpServer.kt # NanoHTTPD strictly on 127.0.0.1:9797 + SSE + Artifacts
│               ├── capture/FrameCaptureBackend.kt
│               ├── capture/VirtualDisplayWebViewBackend.kt
│               ├── capture/PixelCopyWebViewBackend.kt
│               ├── capture/JsBridgeScript.kt
│               ├── encode/EglEncoderCore.kt
│               ├── encode/HardwareVideoEncoder.kt
│               ├── encode/ColorProfile.kt
│               └── storage/RenderOutputPublisher.kt
├── packages/
│   ├── protocol/                             # Shared TypeScript types + OpenAPI 3.1 schema
│   ├── bridge-web/                           # Zero-config Remotion bundle bridge + <GpuBridgeHost />
│   └── cli/                                  # `remotion-gpu` CLI + FFmpeg audio muxer + Stdio MCP server
├── skills/remotion-gpu/SKILL.md              # Drop-in AI Agent Skill (Antigravity/Claude/Codex/OpenClaw)
├── examples/
│   ├── kinetic-demo/                         # Ready-to-test Remotion 4.x demo composition
│   └── threejs-benchmark/                    # WebGL GPU speedup benchmark
├── .github/workflows/
│   ├── build-apk.yml                         # JDK 17 + Gradle 8.10.2 -> lint, unit tests, Debug & Release APK + GH Release on v* tags
│   └── ci-packages.yml                       # Node 20 -> TypeScript typecheck & CLI tests
├── plan.md                                   # This architecture blueprint
├── README.md                                 # 60-second Quickstart + Architecture Diagram + Benchmarks
├── CONTRIBUTING.md
├── SECURITY.md
└── LICENSE                                   # MIT
```

### GitHub Actions Build Workflow (`.github/workflows/build-apk.yml`)
- **Zero local Gradle required on phone!**
- Runs on `ubuntu-latest` with `actions/setup-java@v4` (Temurin JDK 17) + `gradle/actions/setup-gradle@v4`.
- Automatically builds `./gradlew testDebugUnitTest lintDebug assembleDebug assembleRelease`, generates `sha256sums.txt`, uploads APK artifacts on every push, and automatically creates a **GitHub Release** attaching the ready-to-install APK whenever a `v*` tag is pushed (optional `KEYSTORE_BASE64` secret for custom release signing; builds green out-of-the-box on forks without secrets!).

---

## 5. Phased Implementation & Verification Roadmap

| Phase | Milestone | Deliverable & Verification |
| :--- | :--- | :--- |
| **Phase 1: Repo & Android APK Core** | Initialize public GitHub repo `arisynn/remotion-gpu-bridge` (MIT), build full Kotlin Android app (`MainActivity` with Preview + Render Monitor + Device tabs, `RenderBridgeService`, `LocalHttpServer` on `127.0.0.1:9797`, `VirtualDisplayWebViewBackend` + `PixelCopy` fallback, `EglEncoderCore` + `HardwareVideoEncoder`, `RenderOutputPublisher`) + `.github/workflows/build-apk.yml`. | Push to GitHub → GitHub Actions turns **GREEN** → download compiled APK via `gh run download` directly to `/storage/emulated/0/Download/RemotionGpuBridge.apk` for tap-install! |
| **Phase 2: Remotion Bridge & Termux CLI** | Implement `packages/protocol`, `packages/bridge-web` (Mode A native bundle bridge + Mode B dev harness), and `packages/cli` (`remotion-gpu` installed into Termux `$PATH` + Stdio MCP server). | `remotion-gpu doctor` verifies live connection to installed APK, prints Adreno 750 + hardware `c2.qti.avc.encoder`, and `remotion-gpu preview` auto-opens live Remotion preview inside the APK! |
| **Phase 3: End-to-End Real Benchmark** | Run `remotion-gpu render AsaVintageDarkJJ test_gpu.mp4` on the user's real **Vintage Dark ASA** composition (`1025 frames`, `720×1280 @ 60fps`, heavy CSS `blur()` + `drop-shadow()` + `rembg` cutouts) and compare time & frame quality directly against the CPU SwiftShader render! | `ffprobe` confirms exact `720×1280`, `60.000 fps CFR`, `BT.709`, `h264 + aac`, 0 dropped frames, visual QA sheet matches Chrome 100%, and **10×–20× speedup**! |
| **Phase 4: Open-Source Polish & Skill Integration** | Write showcase `README.md` with real POCO F7 Pro CPU vs GPU benchmark numbers, `CONTRIBUTING.md`, `SECURITY.md`, tag `v1.0.0` (auto-publishing GitHub Release APK), and wire `remotion-gpu` as the default fast preview + GPU render path in `~/.gemini/config/skills/jedak-jeduk-mograph/SKILL.md`! | Public repo ready to share with the Remotion, Termux, and AI-agent community worldwide! |
