# Remotion GPU Bridge

[![License: MIT](https://img.shields.io/badge/License-MIT-22c55e.svg)](./LICENSE)
[![Android API 26-36](https://img.shields.io/badge/Android-API%2026--36%20(Android%208--16)-3ddc84.svg?logo=android&logoColor=white)](./android)
[![Build APK](https://github.com/arisynn/remotion-gpu-bridge/actions/workflows/build-apk.yml/badge.svg)](https://github.com/arisynn/remotion-gpu-bridge/actions/workflows/build-apk.yml)
[![Node.js >= 20](https://img.shields.io/badge/Node.js-%3E%3D20-339933.svg?logo=node.js&logoColor=white)](./packages/cli)
[![MCP Ready](https://img.shields.io/badge/MCP-Stdio%20JSON--RPC%202.0-8b5cf6.svg)](#ai-agent--mcp-integration)
[![Agent Skill](https://img.shields.io/badge/Agent%20Skill-SKILL.md-f59e0b.svg)](./skills/remotion-gpu/SKILL.md)

**Turn any unrooted Android phone's Adreno/Mali GPU + hardware `MediaCodec` H.264/HEVC encoder into a blazing-fast, deterministic 60fps Remotion render worker & live-preview companion — controlled directly from Termux, Linux `proot`, and AI coding agents.**

---

## Why Remotion GPU Bridge?

Running [Remotion](https://remotion.dev) inside **Termux + `proot-distro`** forces Chromium to render every frame on the **CPU via SwiftShader**, then software-encode video via `libx264`. On CSS-heavy compositions (`blur()`, `drop-shadow()`, `mix-blend-mode`, SVG filters, `@remotion/three` WebGL), a 17-second `720x1280 @ 60fps` video can take **20–25 minutes** on CPU — while the flagship **Adreno / Mali GPU** and dedicated **hardware H.264/HEVC silicon** sit completely idle on the same phone.

**Remotion GPU Bridge** unlocks your phone's real hardware pipeline with **zero root**, **zero `MediaProjection` popups**, and **zero telemetry**:

| Metric (`720x1280 @ 60fps`, ~1,000 frames, heavy CSS/blur) | Termux `proot` SwiftShader CPU | Remotion GPU Bridge (Hardware GPU + `MediaCodec`) |
| :--- | :--- | :--- |
| **Rendering Backend** | Software SwiftShader (CPU) | Native Android Hardware WebView (Adreno / Mali / Xclipse) |
| **Video Encoding** | Software `libx264` (CPU) | Hardware `MediaCodec` (`video/avc` / `video/hevc`) via Zero-Copy EGL14 |
| **Typical Render Time** | ~20–25 minutes | **~30–60 seconds (10x–20x faster)** |
| **Color & Timing Fidelity** | BT.709 CFR | Exact CFR `eglPresentationTimeANDROID` + BT.709 Limited SDR |
| **Native `delayRender()`** | Yes | **Yes** (`window.remotion_setFrame` native headless globals) |
| **Live Preview on Phone** | Browser URL / WebView tile glitches | **Frame-Gated OpenGL Native GPU Preview Studio + `⚡ 60fps` Hardware Cache + Media-Player Fullscreen OSD (`0% black glitch`)** |

> **Measured Apples-to-Apples Benchmark (POCO F7 Pro · Android 16 · Adreno 750 · `c2.qti.avc.encoder`):**
> Same composition: `HelloMograph` (`720x1280 @ 60fps`, `120` frames, 3D `rotateY` card + spring animations + SVG `<Star />`, lightweight scene with no heavy blur/video layers):
> - **Termux `proot` SwiftShader CPU (`concurrency=2`):** `32.1s` frame render+encode (`3.74 fps`), **`65.36s`** total wall time (incl. `14.7s` webpack bundle).
> - **Remotion GPU Bridge (`Adreno 750` + `c2.qti.avc.encoder`):** **`~8.1s`** GPU capture+HW encode (`14.8 fps`, **~4x faster frame rate** on a simple scene; **10x–20x** on CSS blur/blend/WebGL-heavy scenes), **`10.21s`** total end-to-end with cached bundle (**6.4x faster**, exact `60/1` CFR BT.709 H.264 High, `0` dropped frames).

---

## Architecture

```mermaid
flowchart LR
    subgraph Termux["Termux / Linux proot / AI Agent (Antigravity · Claude · Codex · OpenClaw)"]
        CLI["remotion-gpu CLI / MCP Server"]
        BUNDLER["Local Remotion Bridge Server\n127.0.0.1:3001 (/render-bridge)"]
        AUDIO["Parallel Audio Graph\nremotion render --codec=aac"]
        MUX["FFmpeg Lossless Mux\n-c:v copy -c:a aac (<0.3s)"]
    end

    subgraph APK["Android APK: Remotion GPU Bridge v1.3.0 (Adreno / Mali GPU)"]
        FGS["Foreground Service (specialUse)\nLocal HTTP 127.0.0.1:9797"]
        PREV["Tab 1: Frame-Gated OpenGL Preview Studio\n160dpi VirtualDisplay -> OES TextureView\n+ ⚡ 60fps Cache Tee + Hasil MP4 Player"]
        VD["Tab 2: Minimalist GPU Render Monitor\nVirtualDisplay (160dpi) + Presentation\n+ Expandable Activity Terminal"]
        EGL["EGL14 + GLES20 Zero-Copy OES\neglPresentationTimeANDROID (CFR 60fps)"]
        ENC["Hardware MediaCodec H.264 / HEVC\nBT.709 · 14 Mbps · MediaMuxer"]
        OUT["Downloads/Remotion_Renders\n+ HTTP /artifacts/:jobId Stream"]
    end

    CLI -- "POST /preview · POST /render · SSE /events" --> FGS
    FGS --> PREV
    FGS --> VD
    VD -- "Loads /render-bridge" --> BUNDLER
    VD -- "SurfaceTexture OES (Zero-Copy GPU)" --> EGL
    EGL --> ENC --> OUT
    OUT -- "Raw Video MP4" --> MUX
    AUDIO -- "AAC Audio" --> MUX
    CLI --> AUDIO
    CLI --> MUX
```

### Key Engineering Highlights
- **100% Native Remotion Fidelity:** Injects Remotion's headless render globals (`window.remotion_isStudio = false`, `window.remotion_isPlayer = false`, `window.remotion_setFrame`) *before* `bundle.js` loads, preserving full `delayRender()`, `<Img>`, fonts, CSS animations, SVG, Lottie, and WebGL.
- **Arbitrary Output Resolution:** App-private `VirtualDisplay` (`160 dpi` so `1 CSS px == 1 output px`) renders exact `720x1280`, `1080x1920`, `1920x1080`, or `4K` independent of the phone's screen size — with automatic `PixelCopy` fallback for strict OEM ROMs.
- **Zero-Dependency CLI & Bridge:** `packages/cli` and `packages/bridge-web` use pure Node.js 20+ built-ins (`fetch`, `http`, `child_process`, `fs`) with zero `npm install` overhead on Termux.
- **Strict Loopback Security:** Everything binds to `127.0.0.1` only, validates `Host` headers, works in Airplane Mode, and sends zero telemetry.

---

## 60-Second Quickstart

### 1. Install the Android Companion APK
Download the latest signed APK from [**GitHub Releases**](https://github.com/arisynn/remotion-gpu-bridge/releases) and tap to install on Android 8–16 (API 26–36). Open the app once and optionally disable battery optimization so background renders stay smooth.

### 2. Install the `remotion-gpu` CLI in Termux
```bash
git clone https://github.com/arisynn/remotion-gpu-bridge.git ~/remotion-gpu-bridge
chmod +x ~/remotion-gpu-bridge/packages/cli/bin/remotion-gpu.mjs

# Install global Termux executable
cat <<'EOF' > "$PREFIX/bin/remotion-gpu"
#!/data/data/com.termux/files/usr/bin/bash
exec node "$HOME/remotion-gpu-bridge/packages/cli/bin/remotion-gpu.mjs" "$@"
EOF
chmod +x "$PREFIX/bin/remotion-gpu"
```

### 3. Verify Hardware & APK Connection
```bash
remotion-gpu doctor
```
> Checks Node.js, FFmpeg, Android `am`, APK `/health` (`127.0.0.1:9797`), GPU renderer (e.g. `Adreno 750`), and hardware H.264/HEVC `MediaCodec` encoders.

### 4. Open Clean Live Preview on Your Phone
```bash
# Preview a running Remotion Studio / Vite dev server
remotion-gpu preview http://127.0.0.1:3000 --title "My Edit"

# Or auto-wake the APK service directly
remotion-gpu launch
```

### 5. Render on Hardware GPU + Lossless Audio Mux
```bash
remotion-gpu render MyComposition out.mp4 \
  --project ~/remotion-studio \
  --width 720 --height 1280 \
  --fps 60 --frames 300 \
  --codec h264 --bitrate 14M \
  --audio auto
```

> **Panduan Cepat Bahasa Indonesia:**
> 1. Unduh & instal APK **Remotion GPU Bridge** dari [GitHub Releases](https://github.com/arisynn/remotion-gpu-bridge/releases).
> 2. Clone repo ini di Termux lalu pasang perintah `remotion-gpu` ke `$PREFIX/bin/remotion-gpu` (tidak perlu `npm install`!).
> 3. Jalankan `remotion-gpu doctor` untuk memastikan koneksi ke APK (`127.0.0.1:9797`), GPU Adreno/Mali, dan encoder hardware aktif.
> 4. Gunakan `remotion-gpu preview <url>` untuk melihat live preview bersih 9:16 di HP, lalu `remotion-gpu render <NamaKomposisi> output.mp4` untuk render 10x–20x lebih cepat langsung di GPU HP!

---

## Three-composition demo

From the repository root, install the demo dependencies and start the preview:

```bash
npm ci --prefix examples/demo-suite
remotion-gpu dev --project examples/demo-suite --comp Demo1-KineticTypo --no-fullscreen
```

Tap the composition picker at the top of **Preview**. It shows all three compositions, and a switch returns the timeline to frame 0 and clears the previous preview cache. The APK follows the Android light or dark theme. The same demo opens in a desktop browser at the loopback URL printed by the CLI. Add `--no-open` when running on a machine without the Android companion.

| Composition | Frames | Duration | What it exercises |
| --- | ---: | ---: | --- |
| `Demo1-KineticTypo` | 150 | 2.5 s | Spring typography, moving badge, palette changes |
| `Demo2-Neon3DCard` | 180 | 3 s | CSS perspective and animated SVG |
| `Demo3-BeatGridCut` | 180 | 3 s | Mirrored 3×3 grid, whip cuts, original 120 BPM soundtrack |

All three are 720×1280 at 60 fps. Remotion composition IDs use hyphens because its ID validator rejects underscores.

On Android, select `Demo3-BeatGridCut` and tap **⚡ 60fps** to test cached playback with native audio. Tap **Live GPU** to return to the live preview at the same frame. Run the final render on the same phone to test automatic **Hasil** playback and **Galeri**:

```bash
remotion-gpu doctor
remotion-gpu render Demo3-BeatGridCut beat-grid.mp4 --project examples/demo-suite \
  --width 720 --height 1280 --fps 60 --frames 180 --audio examples/demo-suite/public/beat-grid.mp3
```

## CLI Command Reference

| Command | Description |
| :--- | :--- |
| `remotion-gpu doctor [--json]` | Checks Node, FFmpeg, `am`, APK `/health`, GPU renderer, and hardware encoders (`/device`). |
| `remotion-gpu launch [--foreground] [--wait 10]` | Wakes the Android APK via `remotiongpu://wake` deep link and waits until `127.0.0.1:9797/health` responds. |
| `remotion-gpu dev [--project <dir>] [--comp <id>] [--no-fullscreen]` | **Native Termux Node.js live-watch preview server (zero `proot-distro`!)** — bundles natively (~2x faster), opens the glitch-free Clean Preview Player in APK, and auto-reloads on every `.tsx` edit. |
| `remotion-gpu preview <url> [--title ...] [--fullscreen]` | Wakes the APK if needed and opens `<url>` inside the clean Hardware WebView Preview tab. |
| `remotion-gpu render <comp> <out.mp4> [options]` | Bundles/serves `/render-bridge`, extracts audio in parallel, renders frames on Android GPU (`POST /render`), downloads MP4, and muxes audio via FFmpeg. |
| `remotion-gpu status [--watch] [--json]` | Prints current bridge state and active render job progress (optionally streaming live via SSE). |
| `remotion-gpu cancel` | Cleanly cancels the active GPU render job and releases hardware resources. |
| `remotion-gpu mcp` | Starts the Stdio JSON-RPC 2.0 MCP Server for AI coding agents. |

### `render` Options
```text
--url <bridgeUrl>         Use an already-running /render-bridge URL instead of auto-bundling
--project <dir>           Remotion project directory (default: cwd or ~/remotion-studio)
--entry <path>            Explicit Remotion entry file (auto-detects src/index.ts[x])
--width <px>              Output video width (default: composition width or 720)
--height <px>             Output video height (default: composition height or 1280)
--fps <n>                 Frames per second (default: composition fps or 60)
--frames <n>              Total frames to render (default: composition durationInFrames or 120)
--codec <h264|hevc>       Hardware MediaCodec encoder (default: h264)
--bitrate <bps|14M>       Target video bitrate (default: 14000000 / 14M)
--audio <auto|none|file>  Audio source: auto-extract via Remotion, none, or local audio file
--capture <mode>          Capture backend: auto | virtual_display | pixel_copy
--props <json|@file>      JSON inputProps passed to the composition
--bridge-port <port>      Local bridge server port (default: 3001)
--no-cache                Force fresh Remotion bundle rebuild
--json                    Emit machine-readable NDJSON progress & summary
```

---

## Localhost REST & SSE API Reference (`http://127.0.0.1:9797`)

All endpoints bind strictly to `127.0.0.1:9797` (configurable via `REMOTION_GPU_PORT`). Optional auth token can be passed via `X-Bridge-Token` header (`REMOTION_GPU_TOKEN`).

| Method & Path | Description |
| :--- | :--- |
| `GET /health` | Liveness check, `protocolVersion` (`"1.0"`), current bridge state (`idle \| preparing \| rendering \| ...`), auth requirement, and credits (`developer`, `instagram`, `github`). |
| `GET /device` | Device model, Android API level, GPU renderer (`Adreno` / `Mali`), WebView version, hardware H.264/HEVC encoders, free storage, and the same credits as `/health`. |
| `POST /preview` | Body: `{ "url": "http://127.0.0.1:3000", "title": "Preview", "fullscreen": true }` — opens live preview inside the APK. |
| `POST /render` | Body: `{ "url", "compositionId", "width", "height", "fps", "totalFrames", "codec", "bitrate", "captureMode", "outputFilename", "publishToGallery", "inputProps" }` → returns `202 Accepted` with `{ "jobId", "outputPath", "downloadUrl" }`. Pass `publishToGallery: false` when muxing audio in CLI to avoid duplicate raw mute files. |
| `GET /status` | Returns current bridge state and active/last `JobStatus` (`state`, `frame`, `totalFrames`, `pct`, `fpsRate`, `avgFrameMs`, `etaSec`, `outputPath`, `contentUri`, `downloadUrl`, `publishedToGallery`, `finalVideoReady`, `hasAudio`, `error`). |
| `GET /jobs/:jobId` | Returns `JobStatus` for a specific job ID. |
| `GET /events` | Server-Sent Events (`text/event-stream`) real-time updates: `job.started`, `job.progress`, `job.completed`, `job.published`, `job.failed`, `job.cancelled`. |
| `POST /cancel` | Cancels the currently running render job (`POST /jobs/:jobId/cancel` also supported). |
| `GET /artifacts/:jobId` | Streams the raw hardware-encoded MP4 directly over localhost HTTP (aliases: `GET /render/:jobId/output`, `GET /jobs/:jobId/output.mp4`). |
| `POST /render/:jobId/publish` | Indexes an already-muxed shared-storage MP4 (`application/json`) or accepts a streamed binary `video/mp4` upload to publish ONLY the final audio+video MP4 to Android Gallery & APK History (`POST /jobs/:jobId/publish` alias). |
| `DELETE /render/:jobId/cache` | Deletes the temporary raw video-only MP4 from APK internal cache after final mux & publish (`DELETE /jobs/:jobId/cache` alias). |

### Android Deep Links
- `remotiongpu://wake?background=1` — Wakes the Foreground Service silently in the background.
- `remotiongpu://preview?url=http%3A%2F%2F127.0.0.1%3A3000` — Launches directly into the full-screen Live Preview tab.

---

## AI-Agent & MCP Integration

**Remotion GPU Bridge** includes a built-in, zero-dependency **Stdio JSON-RPC 2.0 MCP Server** (`remotion-gpu mcp`) compatible with **Antigravity**, **Claude Code**, **Codex**, and **OpenClaw**.

### MCP Configuration Example

For **Antigravity / Claude Code / OpenClaw** (`mcp_config.json`):
```json
{
  "mcpServers": {
    "remotion-gpu": {
      "command": "remotion-gpu",
      "args": ["mcp"]
    }
  }
}
```

For **OpenAI Codex CLI** (`~/.codex/config.toml`):
```toml
[mcp_servers.remotion_gpu]
command = "remotion-gpu"
args = ["mcp"]
```

### Bonus: Use Your Android Phone as a USB/Wi-Fi GPU Render Worker from a PC / Laptop
Not limited to Termux! You can drive your Android phone's Adreno/Mali GPU directly from **Windows / macOS / Linux** (Cursor, Codex CLI, Claude Code, Antigravity) over USB or Wireless ADB:
```bash
adb forward tcp:9797 tcp:9797   # PC CLI -> Android APK HTTP bridge
adb reverse tcp:3001 tcp:3001   # Android WebView -> PC /render-bridge server
remotion-gpu doctor
remotion-gpu render MyComposition out.mp4
```

### Exposed MCP Tools
- `remotion_gpu_doctor` — Inspect Termux environment, APK health, GPU renderer, and hardware codecs
- `remotion_gpu_launch` — Wake the Android companion APK via deep link and verify readiness
- `remotion_gpu_preview` — Open a live Remotion preview URL directly on the phone screen
- `remotion_gpu_render` — Run the full deterministic hardware GPU render + parallel audio mux pipeline
- `remotion_gpu_status` — Query active render job progress, FPS rate, and ETA
- `remotion_gpu_cancel` — Abort an active render job cleanly

### Official AI Agent Skill (`SKILL.md`)

Install the official [`skills/remotion-gpu/`](./skills/remotion-gpu/SKILL.md) skill for **Antigravity**, **Claude Code**, **Codex**, and **OpenClaw** so your coding agent automatically follows the **doctor → live preview → hardware GPU render → `ffprobe` + visual QA** workflow:

```bash
# Option 1: One-command installer (auto-detects Antigravity / Claude / Codex / OpenClaw + installs CLI)
curl -fsSL https://raw.githubusercontent.com/arisynn/remotion-gpu-bridge/main/skills/remotion-gpu/scripts/install.sh | bash

# Option 2: Install via open Agent Skills CLI (skills.sh)
npx skills add arisynn/remotion-gpu-bridge

# Option 3: Install for a specific agent from a local clone
bash ~/remotion-gpu-bridge/skills/remotion-gpu/scripts/install.sh --antigravity
bash ~/remotion-gpu-bridge/skills/remotion-gpu/scripts/install.sh --claude
```

Skill package contents:
- [`skills/remotion-gpu/SKILL.md`](./skills/remotion-gpu/SKILL.md) — Core 4-step workflow, CLI flags, MCP tools, and guardrails
- [`skills/remotion-gpu/references/protocol-and-api.md`](./skills/remotion-gpu/references/protocol-and-api.md) — REST/SSE API, deep links, native Remotion headless globals, and POCO F7 Pro benchmark
- [`skills/remotion-gpu/references/troubleshooting.md`](./skills/remotion-gpu/references/troubleshooting.md) — Android 8–16 / HyperOS battery freezer, blank-frame, `PixelCopy`, and audio mux fixes
- [`skills/remotion-gpu/scripts/install.sh`](./skills/remotion-gpu/scripts/install.sh) — Cross-agent installer script

---

## Cloud APK Build (Zero Local Android SDK)

You do **not** need Android Studio or Gradle installed on your phone. Pushing to GitHub triggers `.github/workflows/build-apk.yml` (Temurin JDK 17 + Gradle 8.10.2), which runs unit tests, builds Debug & Release APKs, generates SHA-256 checksums, and publishes ready-to-install APKs automatically on every `v*` release tag.

---

## Author & Credits

Created and maintained by **Karisyono**:

- **Instagram:** [@kryn.yon](https://instagram.com/kryn.yon)
- **GitHub:** [@arisynn](https://github.com/arisynn)
- **Repository:** [github.com/arisynn/remotion-gpu-bridge](https://github.com/arisynn/remotion-gpu-bridge)

Licensed under the [MIT License](./LICENSE). Contributions, device benchmarks, and stars are always welcome!
