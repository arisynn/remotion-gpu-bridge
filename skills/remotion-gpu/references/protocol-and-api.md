# Remotion GPU Bridge — Protocol, API & Hardware Benchmarks

## 1. Localhost REST & SSE API (`http://127.0.0.1:9797`)

Configurable via `REMOTION_GPU_HOST`, `REMOTION_GPU_PORT`, and optional `REMOTION_GPU_TOKEN` (`X-Bridge-Token` header).

| Endpoint | Method | Purpose |
| :--- | :--- | :--- |
| `/health` | `GET` | Service version, `protocolVersion` (`"1.0"`), current `state`, `uptimeSec`, `authRequired`, credits (`developer: "Karisyono"`, `instagram: "@kryn.yon"`, `github: "arisynn/remotion-gpu-bridge"`) |
| `/device` | `GET` | Manufacturer, model, `androidApi`, `abi`, `gpuRenderer`, `gpuVendor`, `webviewVersion`, hardware/software `encoders[]`, `outputDir`, `freeBytes`, and the same credits as `/health` |
| `/preview` | `POST` | JSON `{ url, title, fullscreen, bringToFront }` → loads URL in Tab 1 (`Preview`) |
| `/render` | `POST` | JSON `{ url, compositionId, width, height, fps, startFrame, totalFrames, codec, bitrate, captureMode, deviceScaleFactor, timeoutPerFrameMs, outputFilename, publishToGallery, inputProps }` → `202 Accepted` `{ jobId, downloadUrl, outputPath, status }`. Pass `publishToGallery: false` when muxing audio in CLI so raw mute video stays in APK cache only. |
| `/status` | `GET` | Current active or last `JobStatus` (`state`, `frame`, `totalFrames`, `pct`, `fpsRate`, `avgFrameMs`, `elapsedSec`, `etaSec`, `captureBackend`, `outputPath`, `contentUri`, `downloadUrl`, `publishedToGallery`, `finalVideoReady`, `hasAudio`, `error`) |
| `/jobs/:jobId` | `GET` | Query status of a specific `jobId` |
| `/events` | `GET` | Server-Sent Events (`text/event-stream`): `status.snapshot`, `job.started`, `job.progress`, `job.completed`, `job.published`, `job.failed`, `job.cancelled`, `preview.updated`, `heartbeat` |
| `/cancel` | `POST` | Cancels the currently active render job (`POST /jobs/:jobId/cancel` also supported) |
| `/artifacts/:jobId` | `GET` | Streams the hardware-encoded MP4 directly over HTTP (aliases: `GET /render/:jobId/output`, `GET /jobs/:jobId/output.mp4`) |
| `/render/:jobId/publish` | `POST` | Publishes ONLY the finalized (video+audio) MP4 into Android Gallery/MediaStore & APK History. Accepts JSON `{ filePath, filename, hasAudio }` (zero-copy `MediaScannerConnection` for `/storage/emulated/0/...`) OR raw binary `Content-Type: video/mp4` stream upload (`?filename=...&hasAudio=1`). Alias: `POST /jobs/:jobId/publish`. |
| `/render/:jobId/cache` | `DELETE` | Deletes the temporary raw video-only MP4 from APK `cacheDir/renders/<jobId>.mp4` after final mux & publish. Alias: `DELETE /jobs/:jobId/cache`. |

## 2. Android Deep Links (`remotiongpu://`)

- `remotiongpu://wake?background=1` — Starts Foreground Service silently in background.
- `remotiongpu://wake` — Brings APK to foreground on Tab 3 (`Bridge`).
- `remotiongpu://preview?url=<encodedUrl>&fullscreen=1` — Opens URL directly in Tab 1 (`Preview`).
- `remotiongpu://status` — Brings APK to foreground on Tab 2 (`Monitor`).

Invoke from Termux via:
```bash
am start -a android.intent.action.VIEW -d "remotiongpu://status" com.remotion.gpubridge/.ui.MainActivity
```

## 3. Native Remotion Headless Bootstrap (`/render-bridge`) & Frame-Gated OpenGL Native Preview Engine (`v1.2.0+`)

- **Zero-Proot Native Termux Bundling (`v1.0.4+`):** `ensureRemotionBundle()` dynamically imports `<project>/node_modules/@remotion/bundler/dist/index.js` directly in Native Node.js Termux (`~8.38s` fresh bundle vs `~14.73s` via `proot-distro` — nearly 2x faster, zero glibc/Chromium needed).
- **Frame-Gated OpenGL Native GPU Preview Engine (`v1.2.0+`):**
  - Instead of rendering an onscreen `dpr = 3.0` WebView with CSS `transform: scale()` (which causes `3240x5760` composited layer VRAM spikes and black checkerboard tile evictions on mobile GPUs), `NativeGpuPreviewEngine.kt` normalizes any preview URL (`http://127.0.0.1:3000` or `/preview-player`) to `/render-bridge?mode=preview` and loads it inside an offscreen **160-DPI (`dpr = 1.0`) `VirtualDisplay`** (reducing GPU tile memory by **9x–36x**).
  - A dedicated `GlPreviewThread` with a single Master `EGLContext` performs **Frame-Gated `eglSwapBuffers()`** onto an onscreen Android `TextureView` *only after* `onFrameReady` (`img.decode()` + `delayRender()`) and `postVisualStateCallback` confirm 100% tile readiness.
  - **One-Tap `⚡ 60fps` Zero-Copy Dual-Surface OpenGL Tee:** Blits the same OES texture simultaneously to the onscreen `TextureView` and a hardware `MediaCodec` H.264 encoder (a per-composition MP4 in private cache), filling a green cache bar on the native timeline and playing back at a locked **60.0 fps** with synced native Android `MediaPlayer` audio.
  - **SSE Hot-Reload:** Listens to `/__gpu_bridge/live-events` (`event: reload`) and automatically refreshes the offscreen `VirtualDisplay` + blits the updated current frame onto the native `TextureView` whenever `.tsx` files are saved in Termux.

To render real Remotion v4 compositions (full React DOM, `<Img>`, `<Audio>`, `delayRender()`, `spring()`, `interpolate()`, SVG, Lottie, WebGL) without Remotion Studio UI chrome:

1. Inject globals **before** `bundle.js` executes:
   - `window.process = { env: { NODE_ENV: "production" } }` *(mandatory — `getRemotionEnvironment().isRendering` requires `NODE_ENV === "production"` + `remotion_puppeteerTimeout`)*
   - `window.remotion_puppeteerTimeout = 30000`
   - `window.remotion_isStudio = false`, `window.remotion_isPlayer = false`
   - `window.remotion_inputProps = JSON.stringify(inputProps)` *(must be a JSON string, not an object)*
   - `window.remotion_staticFiles`, `window.remotion_staticBase = "/public"`, `window.remotion_publicPath = "./"`
2. Mount target composition via `bridge-client.js`:
   - `window.remotion_setBundleMode({ type: "evaluation" })`
   - Read and retain `window.remotion_getCompositionNames()` after the evaluation root registers.
   - `const meta = await window.remotion_calculateComposition(compId)`
   - `window.remotion_setBundleMode({ type: "composition", compositionName: compId, ...meta })`
3. Seek deterministically per frame:
   - Configure media once with `window.remotion_setMediaEnabled(true, isPreview)`.
   - `window.remotion_setFrame(frameIndex, compId, 0)`
   - Await open `delayRender()` handles, `document.fonts.ready`, `img.decode()`, `video` readyState, CSS animations scrub, WebGL `gl.finish()`, and `requestAnimationFrame`.
   - Notify Kotlin via `window.AndroidGpuBridge.onFrameReady(frameIndex, statsJson)`.

## 4. Verified Real-Device Benchmark (Apples-to-Apples CPU vs GPU)

Measured live on **Xiaomi POCO F7 Pro (`24117RK2CG`)**, **Android 16 (API 36)**, **Qualcomm Adreno 750**, **WebView `157.0.8103.50`**, exact same `HelloMograph` composition (`720x1280 @ 60fps`, `120` frames, lightweight 3D `rotateY` card + spring + SVG `<Star />`):

| Metric | Termux `proot` SwiftShader CPU (`2x`) | Remotion GPU Bridge (`Adreno 750` + `c2.qti.avc.encoder`) |
| :--- | :--- | :--- |
| Frame Render + Encode | `32.11s` (`3.74 fps`) | **`~8.1s` (`14.8 fps` — 4.0x faster even on light scenes)** |
| Total End-to-End Time | `65.36s` (incl. `14.73s` bundle) | **`10.21s`** (cached bundle + download + `134ms` FFmpeg mux — **6.4x faster**) |
| Output Format | `H.264`, `720x1280`, `60/1` CFR | **`H.264 High`**, `720x1280`, **`60/1` CFR**, **BT.709 Limited SDR** |
| Dropped Frames / Errors | `0` | **`0`** |

*(On heavy CSS `blur()`/`filter`/`mix-blend-mode` and `@remotion/three` WebGL compositions, GPU speedup scales to **10x–20x** because SwiftShader falls back to CPU rasterization.)*
