# Remotion GPU Bridge — Protocol, API & Hardware Benchmarks

## 1. Localhost REST & SSE API (`http://127.0.0.1:9797`)

Configurable via `REMOTION_GPU_HOST`, `REMOTION_GPU_PORT`, and optional `REMOTION_GPU_TOKEN` (`X-Bridge-Token` header).

| Endpoint | Method | Purpose |
| :--- | :--- | :--- |
| `/health` | `GET` | Service version, `protocolVersion` (`"1.0"`), current `state`, `uptimeSec`, `authRequired`, credits (`developer: "Karisyono"`, `instagram: "@kryn.yon"`) |
| `/device` | `GET` | Manufacturer, model, `androidApi`, `abi`, `gpuRenderer`, `gpuVendor`, `webviewVersion`, hardware/software `encoders[]`, `outputDir`, `freeBytes` |
| `/preview` | `POST` | JSON `{ url, title, fullscreen, bringToFront }` → loads URL in Tab 1 (`Preview`) |
| `/render` | `POST` | JSON `{ url, compositionId, width, height, fps, startFrame, totalFrames, codec, bitrate, captureMode, deviceScaleFactor, timeoutPerFrameMs, outputFilename, inputProps }` → `202 Accepted` `{ jobId, downloadUrl, outputPath, status }` |
| `/status` | `GET` | Current active or last `JobStatus` (`state`, `frame`, `totalFrames`, `pct`, `fpsRate`, `avgFrameMs`, `elapsedSec`, `etaSec`, `captureBackend`, `outputPath`, `downloadUrl`, `error`) |
| `/jobs/:jobId` | `GET` | Query status of a specific `jobId` |
| `/events` | `GET` | Server-Sent Events (`text/event-stream`): `status.snapshot`, `job.started`, `job.progress`, `job.completed`, `job.failed`, `job.cancelled`, `preview.updated`, `heartbeat` |
| `/cancel` | `POST` | Cancels the currently active render job (`POST /jobs/:jobId/cancel` also supported) |
| `/artifacts/:jobId` | `GET` | Streams the hardware-encoded MP4 directly over HTTP (works inside sandboxed `proot` without `/sdcard` access) |

## 2. Android Deep Links (`remotiongpu://`)

- `remotiongpu://wake?background=1` — Starts Foreground Service silently in background.
- `remotiongpu://wake` — Brings APK to foreground on Tab 3 (`Bridge`).
- `remotiongpu://preview?url=<encodedUrl>&fullscreen=1` — Opens URL directly in Tab 1 (`Preview`).
- `remotiongpu://status` — Brings APK to foreground on Tab 2 (`Monitor`).

Invoke from Termux via:
```bash
am start -a android.intent.action.VIEW -d "remotiongpu://status" com.remotion.gpubridge/.ui.MainActivity
```

## 3. Native Remotion Headless Bootstrap (`/render-bridge`)

To render real Remotion v4 compositions (full React DOM, `<Img>`, `<Audio>`, `delayRender()`, `spring()`, `interpolate()`, SVG, Lottie, WebGL) without Remotion Studio UI chrome:

1. Inject globals **before** `bundle.js` executes:
   - `window.process = { env: { NODE_ENV: "production" } }` *(mandatory — `getRemotionEnvironment().isRendering` requires `NODE_ENV === "production"` + `remotion_puppeteerTimeout`)*
   - `window.remotion_puppeteerTimeout = 30000`
   - `window.remotion_isStudio = false`, `window.remotion_isPlayer = false`
   - `window.remotion_inputProps = JSON.stringify(inputProps)` *(must be a JSON string, not an object)*
   - `window.remotion_staticFiles`, `window.remotion_staticBase = "/public"`, `window.remotion_publicPath = "./"`
2. Mount target composition via `bridge-client.js`:
   - `window.remotion_setBundleMode({ type: "evaluation" })`
   - `const meta = await window.remotion_calculateComposition(compId)`
   - `window.remotion_setBundleMode({ type: "composition", compositionName: compId, ...meta })`
3. Seek deterministically per frame:
   - `window.remotion_setMediaEnabled(true, isPreview)`
   - `window.remotion_setFrame(frameIndex, compId, 0)`
   - Await open `delayRender()` handles, `document.fonts.ready`, `img.decode()`, `video` readyState, CSS animations scrub, WebGL `gl.finish()`, and `requestAnimationFrame`.
   - Notify Kotlin via `window.AndroidGpuBridge.onFrameReady(frameIndex, statsJson)`.

## 4. Verified Real-Device Benchmark

Measured live on **Xiaomi POCO F7 Pro (`24117RK2CG`)**, **Android 16 (API 36)**, **Qualcomm Adreno 750**, **WebView `157.0.8103.50`**, **`Remotion GPU Bridge v1.0.1`**:

| Metric | Result |
| :--- | :--- |
| Composition | `HelloMograph` (3D perspective `rotateY` card, spring typography, spinning `@remotion/shapes` `<Star />`) |
| Resolution & FPS | `720x1280` @ `60/1 fps` CFR (`120` frames = exact `2.000000s`) |
| Capture Backend | `virtual_display_gl` (Zero-Copy `VirtualDisplay` 160dpi → `SurfaceTexture` OES → `EGL14`) |
| Hardware Encoder | `c2.qti.avc.encoder` (`H.264 High`, BT.709 Limited SDR) |
| Live GPU Capture Rate | `~14.8 fps` (`67.8 ms/frame`) |
| Total End-to-End Time | **`10.21s`** (including download + `134ms` FFmpeg `-c:v copy +faststart` mux) |
| Dropped Frames / Errors | `0` |
