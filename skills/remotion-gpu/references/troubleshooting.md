# Remotion GPU Bridge — Troubleshooting Playbook

## 1. APK Unreachable / Timeout on `127.0.0.1:9797` (HyperOS / MIUI / ColorOS / OneUI)

**Symptom:** `remotion-gpu doctor` or `remotion-gpu render` connects then times out, or `remotiongpu://wake?background=1` fails to answer `/health`.

**Cause:** Aggressive Android 14–16 OEM background process freezers (especially Xiaomi HyperOS) suspend loopback socket threads seconds after an app moves to background if battery optimization is still restricted.

**Fix:**
1. Open the APK → switch to **Tab 3 (Bridge)** → tap **Request Battery Optimization Exemption** → choose **Unrestricted / No restrictions**.
2. Or wake the APK in foreground explicitly:
   ```bash
   remotion-gpu launch --foreground --wait 12
   ```
3. Note: `remotion-gpu render` (`v1.0.1+`) automatically falls back to foreground wake if background wake times out after 5s.

---

## 2. Rendered Video Is Blank Black (Tiny File Size like ~20 KB)

**Symptom:** MP4 completes cleanly with valid `h264` metadata, but all frames are solid black.

**Checklist:**
1. Verify you are using `remotion-gpu-bridge >= v1.0.1` (`packages/bridge-web/server.mjs` must inject `window.process.env.NODE_ENV = "production"` and `window.remotion_puppeteerTimeout = 30000` before `bundle.js`).
2. Verify `window.remotion_inputProps` is serialized as a JSON string (`"{}"`), not a raw JS object.
3. Verify the composition ID matches an exported `<Composition id="...">` in `src/Root.tsx` (case-sensitive).
4. Force a fresh bundle rebuild if source files changed outside `src/`:
   ```bash
   remotion-gpu render <CompId> out.mp4 --no-cache
   ```

---

## 3. Strict OEM ROM Blocks Offscreen `VirtualDisplay`

**Symptom:** Mode A (`virtual_display_gl`) times out on Frame 0 or captures black frames on a restrictive OEM ROM.

**Fix:** Mode `auto` automatically falls back to Mode B (`pixelcopy_fallback`) after 5 seconds. You can also force Mode B explicitly:
```bash
remotion-gpu render <CompId> out.mp4 --capture pixel_copy
```

---

## 4. Missing Audio or Slow Audio Extraction

- `--audio auto` runs `remotion render <CompId> audio.aac --codec=aac` in parallel while the phone GPU renders video frames.
- If your composition uses a single pre-mixed beat/music file (e.g. from `tiktok-audio` or `public/audio/track.mp3`), pass it directly to skip Remotion audio rendering completely:
  ```bash
  remotion-gpu render <CompId> out.mp4 --audio ~/remotion-studio/public/audio/track.mp3
  ```
- For silent previews/tests, pass `--audio none`.

---

## 5. `401 Unauthorized` on Loopback Requests

If you configured an optional `X-Bridge-Token` in the APK, export it in Termux or pass `--token`:
```bash
export REMOTION_GPU_TOKEN="your-secret-token"
remotion-gpu doctor
```

---

## 6. Black Flickering Tiles / Glitches in Live Preview (While Render Is Clean)

**Symptom:** Live preview in the APK shows flickering black rectangles on Adreno GPUs, while the rendered MP4 looks completely clean.

**Cause & Fix (`v1.0.4+`):**
1. Update to APK **`v1.0.4+`** (switches `previewWebView` from redundant `LAYER_TYPE_HARDWARE` double-FBO to native `LAYER_TYPE_NONE` + `offscreenPreRaster = true`).
2. Prefer **`remotion-gpu dev --project ~/remotion-studio --comp <CompId>`** (serves the lightweight `/preview-player` without heavy desktop Remotion Studio timeline/inspector overhead, and auto-reloads via SSE on every edit in Native Node.js Termux without `proot-distro`).

---

## 7. Duplicate Mute Raw Video File in `Download/Remotion_Renders/`

**Symptom:** Two MP4 files appear in `Download/Remotion_Renders/` and Android Gallery only shows the silent raw video.

**Fix (`v1.0.3+`):** Update to APK + CLI **`v1.0.3+`**. When `--audio auto` or `--audio <file>` is used, the CLI automatically sends `publishToGallery: false`, muxes audio via FFmpeg, indexes ONLY the final video+audio MP4 via `POST /render/:jobId/publish`, and removes APK's internal raw cache via `DELETE /render/:jobId/cache`.
