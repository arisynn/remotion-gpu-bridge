---
name: remotion-gpu
description: Fast hardware Android GPU (Adreno/Mali WebView + MediaCodec H.264/HEVC) live preview and deterministic 60fps video rendering for Remotion projects on Termux/Android via the `remotion-gpu` CLI or MCP server. Use whenever previewing or rendering Remotion compositions on Android/Termux to achieve 10x-20x speedup over CPU SwiftShader.
---

# Remotion GPU Bridge — AI Agent Skill

Use **Remotion GPU Bridge** (`remotion-gpu` CLI or `remotion_gpu_*` MCP tools) whenever you are working on a Remotion video project on Termux/Android and need:
1. **Clean 9:16 Live Preview** directly on the user's phone screen inside the Android APK.
2. **Hardware GPU + Hardware `MediaCodec` Rendering** (10x–20x faster than `proot` SwiftShader CPU rendering, with exact 60fps CFR timestamps, BT.709 color fidelity, and full native `delayRender()` support).

---

## Mandatory Production Workflow

Follow this 4-step workflow for every Remotion render task:

### Step 1: Verify Bridge & Hardware GPU (`doctor`)
Before starting a render, verify the Android companion APK (`127.0.0.1:9797`), FFmpeg, and hardware encoders:
```bash
remotion-gpu doctor
```
If the APK is asleep/offline, wake it automatically:
```bash
remotion-gpu launch
```

### Step 2: Live Preview Before Final Render (`preview`)
Always let the user inspect visual layout, typography, timing, and cutouts on their phone screen before committing to a full render:
```bash
# If Remotion Studio or a local dev server is running on port 3000:
remotion-gpu preview http://127.0.0.1:3000 --title "Live Preview"
```
Wait for user confirmation or visual approval before launching the final full-length GPU render.

### Step 3: Render on Hardware GPU (`render`)
Trigger the deterministic GPU render + parallel audio extraction + lossless FFmpeg mux pipeline:
```bash
remotion-gpu render <CompositionId> <output.mp4> \
  --project ~/remotion-studio \
  --width 720 --height 1280 \
  --fps 60 --frames 300 \
  --codec h264 --bitrate 14M \
  --audio auto
```

Key flags:
- `--audio auto`: extracts audio in parallel via Remotion `--codec=aac` and muxes losslessly (`-c:v copy -c:a aac -movflags +faststart`).
- `--audio /path/to/track.mp3`: muxes a pre-cut audio file directly (fastest!).
- `--audio none`: video-only render.
- `--codec h264|hevc`: defaults to `h264` for universal social media compatibility.
- `--capture auto|virtual_display|pixel_copy`: defaults to `auto` (zero-copy `VirtualDisplay` with automatic `PixelCopy` fallback on strict OEM ROMs).
- `--url http://127.0.0.1:3001/render-bridge`: reuse an already-running bridge server.

### Step 4: Verify Output Quality (`ffprobe`)
After rendering finishes, verify stream parameters (`width`, `height`, `60/1` CFR, audio stream, non-zero duration):
```bash
ffprobe -v error -show_entries stream=codec_type,codec_name,width,height,r_frame_rate,avg_frame_rate -show_entries format=duration,size -of default=nw=1 <output.mp4>
```

---

## MCP Tools Reference

If the agent is connected to `remotion-gpu mcp`, prefer calling the structured MCP tools directly:
- `remotion_gpu_doctor` — check Node, FFmpeg, APK `/health`, GPU renderer, and hardware encoders
- `remotion_gpu_launch` — wake the APK via deep link (`remotiongpu://wake`)
- `remotion_gpu_preview` — open live preview URL inside the APK
- `remotion_gpu_render` — run full end-to-end GPU render + audio mux
- `remotion_gpu_status` — inspect active job progress, FPS, and ETA
- `remotion_gpu_cancel` — cleanly abort an active GPU render job

---

## Troubleshooting

- **APK unreachable on `127.0.0.1:9797`:** Run `remotion-gpu launch --foreground --wait 15`. Ensure the Remotion GPU Bridge APK is installed and battery optimization is disabled for background renders.
- **Blank frames on `<Img>` or custom fonts:** Ensure you are using the default Mode A `/render-bridge` (not plain `@remotion/player`), so native `window.remotion_setFrame` and `delayRender()` waiting stay active.
- **OEM ROM throttles background VirtualDisplay:** Retry with `--capture pixel_copy` or `--foreground`.
- **No audio in output:** Verify the composition actually mounts `<Audio>` or pass `--audio /path/to/audio.mp3` explicitly.
