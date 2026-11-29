---
name: remotion-gpu
description: >-
  Official skill for Remotion GPU Bridge — hardware-accelerated Android GPU
  (Adreno/Mali WebView + Hardware MediaCodec H.264/HEVC) live preview and
  deterministic 60fps Remotion rendering from Termux, Linux proot, and AI
  coding agents via `remotion-gpu` CLI or MCP server. Use whenever previewing,
  debugging, or rendering Remotion compositions on Android/Termux to achieve
  10x–20x faster renders than CPU SwiftShader with zero root and full native
  `delayRender()` fidelity.
---

# Remotion GPU Bridge — Official Agent Skill

**Remotion GPU Bridge** turns an unrooted Android phone's real GPU (Adreno / Mali / Xclipse) and hardware `MediaCodec` H.264/HEVC silicon into a deterministic 60fps Remotion render worker and clean live-preview companion connected over loopback HTTP (`http://127.0.0.1:9797`).

Created & open-sourced by **Karisyono** ([@kryn.yon](https://instagram.com/kryn.yon) · [github.com/arisynn/remotion-gpu-bridge](https://github.com/arisynn/remotion-gpu-bridge) · MIT License).

---

## When to Activate This Skill

Activate this skill whenever the user on Android/Termux asks to:
- Render a Remotion composition to MP4 (`720x1280`, `1080x1920`, `1920x1080`, `60fps`, `h264`/`hevc`).
- Open a clean live preview of a Remotion Studio or localhost dev server directly on their phone screen.
- Check Android GPU / `MediaCodec` readiness, wake the companion APK, monitor render progress, or cancel a running GPU render job.
- Speed up slow `proot-distro` SwiftShader CPU renders by offloading to the phone's hardware GPU.

---

## Mandatory 4-Step Production Workflow

Always follow these 4 steps in order:

### Step 1: Check Bridge & Hardware GPU Readiness (`doctor`)

Verify Node.js, FFmpeg, Android `am`, APK `/health`, GPU renderer, and hardware encoders:

```bash
remotion-gpu doctor --json
```

- If `apk.reachable` is `false`, wake the APK automatically:
  ```bash
  remotion-gpu launch --wait 10
  ```
- If background wake times out (common on HyperOS / MIUI / ColorOS before battery optimization exemption is enabled), wake in foreground:
  ```bash
  remotion-gpu launch --foreground --wait 12
  ```
- If `remotion-gpu` is not installed yet, instruct the user to install the latest APK from [GitHub Releases](https://github.com/arisynn/remotion-gpu-bridge/releases) and run [scripts/install.sh](./scripts/install.sh).

### Step 2: Live Preview Before Final Render (`dev` or `preview`)

Let the user inspect layout, typography, framing, and timing on their actual phone screen before committing to a full-length render:

```bash
# Recommended (v1.2.0+): Native Termux zero-proot live-watch preview -> Frame-Gated OpenGL Native Preview Studio in APK!
remotion-gpu dev --project ~/remotion-studio --comp HelloMograph

# Or connect the APK's Native GPU Preview Engine to an already-running dev server URL:
remotion-gpu preview http://127.0.0.1:3000 --title "Live Preview"

# Non-fullscreen mode (keeps top studio bar & bottom native media dock permanently visible)
remotion-gpu preview http://127.0.0.1:3000 --no-fullscreen --title "Live Preview"
```

In the APK's **Preview** tab, the v1.3.0 composition picker opens from the top bar. The selected composition loads at frame 0 and replaces the old cache. The APK follows the Android light or dark theme. Use the [three-composition demo](../../README.md#three-composition-demo) to check switching and native audio.

The preview pipeline provides:
- **Frame-Gated OpenGL Native Canvas (`TextureView`)** backed by an offscreen `160 DPI` (`dpr = 1.0`) `VirtualDisplay` — **0% black-tile glitch** and **9x–36x lower GPU tile memory**.
- **Native Media-Player Timeline Dock**: `-1f` / `+1f` frame step, `Play/Pause` with native Android `MediaPlayer` audio sync, **`⚡ 60fps`** (one-tap Zero-Copy OpenGL Tee to a hardware `MediaCodec` H.264 cache at the composition frame rate), and **Fullscreen Media-Player OSD** (auto-hides after 3s, tap screen to toggle).
- **Dual-Mode (`Live GPU` ↔ `Hasil`)**: Automatically suspends live preview during a full GPU render and opens the finished MP4 in **Hasil** when the activity is in the foreground.

Wait for user confirmation before running a long final render unless the user explicitly asked to render immediately.

### Step 3: Execute Hardware GPU Render (`render`)

Run the full deterministic pipeline (auto-bundle/cache → `/render-bridge` → parallel audio extraction → Android `VirtualDisplay` + `EGL14` + hardware `MediaCodec` → HTTP artifact download → lossless FFmpeg stream-copy mux):

```bash
remotion-gpu render <CompositionId> <output.mp4> \
  --project ~/remotion-studio \
  --width 720 --height 1280 \
  --fps 60 --frames 300 \
  --codec h264 --bitrate 14M \
  --audio auto
```

Key options:
- `--audio auto`: extracts audio track in parallel via Remotion `--codec=aac` and muxes losslessly (`-c:v copy -c:a aac -movflags +faststart`).
- `--audio /path/to/track.mp3`: muxes an existing audio file directly (**fastest** when you already have the final beat/audio track).
- `--audio none`: video-only render (ideal for quick visual smoke tests).
- `--codec h264|hevc`: defaults to `h264` (`High` profile, BT.709) for universal social media compatibility; use `hevc` for smaller 1080p/4K files.
- `--capture auto|virtual_display|pixel_copy`: defaults to `auto` (zero-copy `VirtualDisplay` OES texture with automatic `PixelCopy` fallback on strict OEM ROMs).
- `--props '{"title":"Hello"}'` or `--props @props.json`: pass Remotion `inputProps`.
- `--no-cache`: force a fresh Remotion webpack bundle rebuild (auto-hashes `src/` and `package.json` by default).
- `--json`: stream NDJSON progress events and final machine-readable summary.

To show live GPU progress on the user's phone screen during render, optionally open the Monitor tab first:

```bash
am start -a android.intent.action.VIEW -d "remotiongpu://status" com.remotion.gpubridge/.ui.MainActivity
```

### Step 4: Mandatory Stream & Visual QA (`ffprobe` + Keyframe Strip)

Never assume a render succeeded from exit code `0` alone. Always run **both** checks:

1. **Stream metadata check (`ffprobe`)** — verify exact `width`, `height`, `60/1` CFR, `nb_frames`, `bt709`, and audio stream (if expected):
   ```bash
   ffprobe -v error \
     -show_entries stream=codec_type,codec_name,profile,width,height,r_frame_rate,nb_frames,duration,color_space \
     -of json <output.mp4>
   ```
2. **Visual QA contact strip (`ffmpeg`)** — extract 3 representative frames (start, middle, end) into a single image and visually inspect it to guarantee zero blank/black frames, zero clipping, and crisp text/graphics:
   ```bash
   ffmpeg -y -i <output.mp4> \
     -vf "select='eq(n,10)+eq(n,60)+eq(n,110)',scale=360:-1,tile=3x1" \
     -frames:v 1 /tmp/render_qa.jpg
   ```
   *(Adjust frame indices to ~10%, ~50%, ~90% of `nb_frames`.)*

---

## MCP Tools Reference

When connected to the built-in Stdio JSON-RPC 2.0 MCP server (`remotion-gpu mcp`), prefer calling structured MCP tools directly:

| MCP Tool | Purpose |
| :--- | :--- |
| `remotion_gpu_doctor` | Inspect Termux environment, APK `/health`, GPU renderer, and hardware encoders |
| `remotion_gpu_launch` | Wake the Android APK via `remotiongpu://wake` and wait until ready |
| `remotion_gpu_preview` | Open a live preview URL in the APK Hardware WebView tab |
| `remotion_gpu_render` | Run deterministic GPU render + parallel audio mux end-to-end |
| `remotion_gpu_status` | Poll active render job progress, FPS rate, avg frame ms, and ETA |
| `remotion_gpu_cancel` | Cleanly cancel an active GPU render job and release GPU/MediaCodec resources |

---

## Operational Guardrails

- **Native Termux Zero-Proot Bundler (`v1.0.4+`):** Both `remotion-gpu dev` and `remotion-gpu render` automatically bundle directly in Native Node.js Termux using `@remotion/bundler` (`~8.3s` vs `~14.7s` in `proot-distro`) with zero proot syscall overhead. Keep `proot-distro` strictly for glibc Python AI tools (`rembg`, `mediapipe`, `demucs`, `cv2`, `faster-whisper`) — never boot proot for Remotion preview or bundling!
- **Frame-Gated OpenGL Native GPU Preview Engine (`v1.2.0+`):** APK `v1.2.0+` completely eliminates onscreen WebView preview and black-tile glitches. It runs `/render-bridge` inside an offscreen `160 DPI` (`dpr = 1.0`) `VirtualDisplay`, pre-decodes static images once at boot, and performs **Frame-Gated `eglSwapBuffers()`** onto a native Android `TextureView` *only after* `onFrameReady` + `postVisualStateCallback` complete — plus one-tap **`⚡ 60fps` Zero-Copy OpenGL Tee Cache** (a per-composition MP4 in private cache), native Android `MediaPlayer` audio sync, **Media-Player Fullscreen OSD** (3s auto-hide), and automatic **Hasil Render** in-app playback (`latest_final.mp4` + `FileProvider` external Gallery support).
- **Zero duplicate mute files (`v1.0.3+`):** Whenever `--audio auto` or `--audio <file>` is active, `remotion-gpu render` sends `publishToGallery: false` so the APK keeps the raw video-only file strictly in internal cache, muxes the final MP4 with audio via FFmpeg, publishes **only** the final audio+video MP4 via `POST /render/:jobId/publish` to Android Gallery & APK History, caches `latest_final.mp4` for instant in-app playback, and deletes the raw cache via `DELETE /render/:jobId/cache`.
- **Seamless In-Place APK Updates (`v1.0.3+`):** Release APKs are signed with a persistent GitHub Actions release keystore (`CN=Karisyono`), so upgrades (`v1.0.3 -> v1.2.0+`) install in-place without uninstalling.
- **Never run `termux-media-scan`** on Termux (can hang indefinitely when Termux:API is not foregrounded). The Android APK already indexes the final published render via `MediaStore` / `MediaScannerConnection` in `Download/Remotion_Renders/`.
- **Strict loopback only:** All traffic stays on `127.0.0.1` (`9797` for APK HTTP/SSE, `3001` for local Remotion bridge). Never expose these ports on `0.0.0.0`.
- **Prefer Codec2 hardware encoders:** APK `v1.0.1+` automatically prioritizes general-purpose hardware Codec2 (`c2.qti.avc.encoder`, `c2.mtk.*`, `c2.exynos.*`) over legacy `OMX.` and specialized `.cq`/`.hdr` encoders.

---

## Detailed References (Load On Demand)

- **Protocol, REST/SSE API, Deep Links, Native Remotion Bootstrap & Verified Hardware Benchmarks:**
  [references/protocol-and-api.md](./references/protocol-and-api.md)
- **Android 8–16 / HyperOS / Blank-Frame / Audio Troubleshooting Playbook:**
  [references/troubleshooting.md](./references/troubleshooting.md)
- **1-Command Skill + CLI Installer (Antigravity, Claude Code, Codex, OpenClaw):**
  [scripts/install.sh](./scripts/install.sh)
