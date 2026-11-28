/**
 * Remotion GPU Bridge — Zero-Dependency Browser Sync Client
 *
 * Exposes `window.__REMOTION_GPU_BRIDGE__` for deterministic frame-by-frame
 * rendering inside Android Hardware WebView (`VirtualDisplay` or `PixelCopy`).
 *
 * Supports:
 * - Mode A: Native Remotion headless globals (`window.remotion_setFrame` + `delayRender()`)
 * - Mode B: Registered `@remotion/player` ref via `registerPlayer(playerRef)`
 * - CustomEvent fallback (`remotion-gpu-seek`) for custom HTML/Canvas/WebGL scenes
 */
(function initRemotionGpuBridgeGlobal() {
  "use strict";

  if (typeof window === "undefined") return;
  if (window.__REMOTION_GPU_BRIDGE__ && window.__REMOTION_GPU_BRIDGE__.__installed) return;

  const BRIDGE_VERSION = "1.0";
  const trackedWebGlContexts = new Set();
  const customDelayHandles = new Set();

  // Track WebGL/WebGL2 contexts as they are created so we can call gl.finish()
  // without accidentally creating a context on a 2D canvas later.
  try {
    const origGetContext = HTMLCanvasElement.prototype.getContext;
    if (typeof origGetContext === "function" && !origGetContext.__remotionGpuWrapped) {
      const wrappedGetContext = function wrappedGetContext(type, attrs) {
        const ctx = origGetContext.apply(this, arguments);
        if (
          ctx &&
          (type === "webgl" ||
            type === "webgl2" ||
            type === "experimental-webgl")
        ) {
          trackedWebGlContexts.add(ctx);
        }
        return ctx;
      };
      wrappedGetContext.__remotionGpuWrapped = true;
      HTMLCanvasElement.prototype.getContext = wrappedGetContext;
    }
  } catch {
    // Ignore non-configurable environments
  }

  // Optional custom delayRender hook if scene code calls bridge delay helpers directly.
  function countPendingDelayHandles() {
    let count = customDelayHandles.size;

    // Remotion 3.x / 4.x internal window handle registries
    const handles =
      window.remotion_delayRenderHandles ||
      window.__remotion_delayRenderHandles;
    if (handles) {
      if (Array.isArray(handles)) {
        count += handles.length;
      } else if (handles instanceof Set || handles instanceof Map) {
        count += handles.size;
      } else if (typeof handles === "object") {
        count += Object.keys(handles).length;
      }
    }

    // Remotion global counter variants
    if (typeof window.remotion_numberOfDelayRenders === "number" && window.remotion_numberOfDelayRenders > 0) {
      count = Math.max(count, window.remotion_numberOfDelayRenders);
    }

    // Explicit DOM attribute convention for custom scenes
    const attr = document.documentElement?.getAttribute("data-remotion-delay-pending");
    if (attr && Number(attr) > 0) {
      count = Math.max(count, Number(attr));
    }

    return count;
  }

  function nextRaf() {
    return new Promise((resolve) => {
      requestAnimationFrame(() => resolve());
    });
  }

  function doubleRaf() {
    return nextRaf().then(() => nextRaf());
  }

  function sleep(ms) {
    return new Promise((resolve) => setTimeout(resolve, ms));
  }

  function withTimeout(promise, ms) {
    if (!ms || ms <= 0) return promise;
    return new Promise((resolve) => {
      let settled = false;
      const timer = setTimeout(() => {
        if (!settled) {
          settled = true;
          resolve({ timedOut: true });
        }
      }, ms);
      Promise.resolve(promise)
        .then((value) => {
          if (!settled) {
            settled = true;
            clearTimeout(timer);
            resolve({ timedOut: false, value });
          }
        })
        .catch(() => {
          if (!settled) {
            settled = true;
            clearTimeout(timer);
            resolve({ timedOut: false });
          }
        });
    });
  }

  const state = {
    initialized: false,
    disposed: false,
    mode: "render",
    compositionId: null,
    width: 720,
    height: 1280,
    fps: 60,
    totalFrames: 120,
    timeoutPerFrameMs: 15000,
    inputProps: {},
    currentFrame: 0,
    seekSeq: 0,
    playerRef: null,
    inputPropsListeners: new Set(),
    bridgeReadyNotified: false,
  };

  function getNativeBridge() {
    return window.AndroidGpuBridge || null;
  }

  function safeAndroidCall(method, ...args) {
    try {
      const nativeBridge = getNativeBridge();
      if (nativeBridge && typeof nativeBridge[method] === "function") {
        nativeBridge[method](...args);
        return true;
      }
    } catch (err) {
      console.error(`[RemotionGpuBridge] AndroidGpuBridge.${method} failed:`, err);
    }
    return false;
  }

  function applyViewportSizing(width, height) {
    if (!width || !height) return;
    try {
      const root = document.documentElement;
      if (root) {
        root.style.margin = "0";
        root.style.padding = "0";
        root.style.overflow = "hidden";
        root.style.width = `${width}px`;
        root.style.height = `${height}px`;
      }
      if (document.body) {
        document.body.style.margin = "0";
        document.body.style.padding = "0";
        document.body.style.overflow = "hidden";
        document.body.style.width = `${width}px`;
        document.body.style.height = `${height}px`;
      }
    } catch {
      // Ignore before body exists
    }
  }

  async function mountNativeCompositionIfNeeded(timeoutMs = 15000) {
    if (typeof window.remotion_setFrame === "function" || state.playerRef) {
      return true;
    }

    // Wait for bundle.js to register Remotion's setBundleMode + calculateComposition
    const start = performance.now();
    while (performance.now() - start < timeoutMs) {
      if (state.disposed) return false;
      if (
        typeof window.remotion_setFrame === "function" ||
        state.playerRef ||
        (typeof window.remotion_setBundleMode === "function" &&
          typeof window.remotion_calculateComposition === "function")
      ) {
        break;
      }
      await sleep(15);
    }

    if (
      typeof window.remotion_setBundleMode === "function" &&
      typeof window.remotion_calculateComposition === "function" &&
      typeof window.remotion_setFrame !== "function"
    ) {
      // Step 1: Mount <Root /> in evaluation mode so CompositionManager collects <Composition>s
      window.remotion_setBundleMode({ type: "evaluation" });
      await waitForDelayRenderHandles(performance.now() + 8000);
      await nextRaf();

      const names =
        typeof window.remotion_getCompositionNames === "function"
          ? window.remotion_getCompositionNames()
          : [];
      const targetCompId =
        state.compositionId ||
        window.remotion_compositionId ||
        (names.length > 0 ? names[0] : null);

      if (targetCompId) {
        state.compositionId = targetCompId;
        window.remotion_compositionId = targetCompId;
        const meta = await window.remotion_calculateComposition(targetCompId);
        if (meta) {
          state.width = Number(meta.width) || state.width;
          state.height = Number(meta.height) || state.height;
          state.fps = Number(meta.fps) || state.fps;
          state.totalFrames = Number(meta.durationInFrames) || state.totalFrames;

          // Step 2: Mount the target composition cleanly in native render mode!
          window.remotion_setBundleMode({
            type: "composition",
            compositionName: targetCompId,
            compositionDurationInFrames: meta.durationInFrames,
            compositionFps: meta.fps,
            compositionHeight: meta.height,
            compositionWidth: meta.width,
            compositionDefaultCodec: meta.defaultCodec ?? null,
            compositionDefaultOutName: meta.defaultOutName ?? null,
            compositionDefaultVideoImageFormat: meta.defaultVideoImageFormat ?? null,
            compositionDefaultPixelFormat: meta.defaultPixelFormat ?? null,
            compositionDefaultProResProfile: meta.defaultProResProfile ?? null,
            compositionDefaultSampleRate: meta.defaultSampleRate ?? null,
            serializedResolvedPropsWithSchema:
              meta.serializedResolvedPropsWithCustomSchema || "{}",
          });
          await waitForDelayRenderHandles(performance.now() + 8000);
          await nextRaf();
        }
      }
    }

    return true;
  }

  async function waitForRemotionRuntime(timeoutMs = 15000) {
    await mountNativeCompositionIfNeeded(timeoutMs);
    const start = performance.now();
    while (performance.now() - start < timeoutMs) {
      if (state.disposed) return false;
      if (typeof window.remotion_setFrame === "function" || state.playerRef) {
        return true;
      }
      await sleep(15);
    }
    return typeof window.remotion_setFrame === "function" || Boolean(state.playerRef);
  }

  async function waitForDelayRenderHandles(deadlineMs) {
    const start = performance.now();
    // Wait until pending handles drop to 0 and stay 0 across one microtask + rAF check
    while (performance.now() < deadlineMs) {
      if (state.disposed) return { waitMs: performance.now() - start, timedOut: false };
      if (countPendingDelayHandles() === 0) {
        await Promise.resolve();
        if (countPendingDelayHandles() === 0) {
          return { waitMs: performance.now() - start, timedOut: false };
        }
      }
      await sleep(8);
    }
    return { waitMs: performance.now() - start, timedOut: countPendingDelayHandles() > 0 };
  }

  async function waitForFonts(remainingMs) {
    if (!document.fonts || !document.fonts.ready) return;
    await withTimeout(document.fonts.ready, Math.max(100, remainingMs));
  }

  async function waitForImages(remainingMs) {
    const imgs = Array.from(document.querySelectorAll("img"));
    if (imgs.length === 0) return 0;

    let decoded = 0;
    const tasks = imgs.map(async (img) => {
      if (!img.src && !img.currentSrc) return;
      if (!img.complete) {
        await new Promise((resolve) => {
          const done = () => {
            img.removeEventListener("load", done);
            img.removeEventListener("error", done);
            resolve();
          };
          img.addEventListener("load", done, { once: true });
          img.addEventListener("error", done, { once: true });
        });
      }
      if (typeof img.decode === "function") {
        try {
          await img.decode();
        } catch {
          // Broken or SVG data URI decode rejection is non-fatal
        }
      }
      decoded += 1;
    });

    await withTimeout(Promise.all(tasks), Math.max(250, remainingMs));
    return decoded;
  }

  async function waitForVideos(remainingMs) {
    const videos = Array.from(document.querySelectorAll("video"));
    if (videos.length === 0) return 0;

    let readyCount = 0;
    const tasks = videos.map(async (video) => {
      if (video.readyState >= 2 && !video.seeking) {
        readyCount += 1;
        return;
      }
      await new Promise((resolve) => {
        const done = () => {
          video.removeEventListener("seeked", done);
          video.removeEventListener("loadeddata", done);
          video.removeEventListener("canplay", done);
          video.removeEventListener("error", done);
          resolve();
        };
        video.addEventListener("seeked", done, { once: true });
        video.addEventListener("loadeddata", done, { once: true });
        video.addEventListener("canplay", done, { once: true });
        video.addEventListener("error", done, { once: true });
      });
      readyCount += 1;
    });

    await withTimeout(Promise.all(tasks), Math.max(250, remainingMs));
    return readyCount;
  }

  function scrubCssAnimations(frameIndex) {
    if (typeof document.getAnimations !== "function") return 0;
    let scrubbed = 0;
    const timeMs = (frameIndex / Math.max(1, state.fps)) * 1000;
    try {
      const anims = document.getAnimations();
      for (const anim of anims) {
        try {
          if (anim.playState === "running") {
            anim.pause();
          }
          anim.currentTime = timeMs;
          scrubbed += 1;
        } catch {
          // Ignore non-scrubbable or finished animations
        }
      }
    } catch {
      // Ignore unsupported Web Animations API edge cases
    }
    return scrubbed;
  }

  function flushWebGl() {
    let flushed = 0;
    for (const ctx of trackedWebGlContexts) {
      try {
        if (ctx && typeof ctx.finish === "function") {
          if (typeof ctx.isContextLost === "function" && ctx.isContextLost()) {
            trackedWebGlContexts.delete(ctx);
            continue;
          }
          ctx.finish();
          flushed += 1;
        }
      } catch {
        // Ignore lost contexts
      }
    }
    return flushed;
  }

  function invokeSeek(frameIndex) {
    const compId = state.compositionId || window.remotion_compositionId || undefined;

    if (typeof window.remotion_setFrame === "function") {
      if (typeof window.remotion_setMediaEnabled === "function") {
        window.remotion_setMediaEnabled(true, state.mode === "preview");
      }
      // Remotion headless accepts (frame, compositionId, ...); extra args are ignored by 1-arg versions
      window.remotion_setFrame(frameIndex, compId, 0);
      return "native";
    }

    if (state.playerRef && typeof state.playerRef.seekTo === "function") {
      state.playerRef.seekTo(frameIndex);
      return "player";
    }

    window.dispatchEvent(
      new CustomEvent("remotion-gpu-seek", {
        detail: {
          frame: frameIndex,
          fps: state.fps,
          compositionId: compId,
          timeMs: (frameIndex / Math.max(1, state.fps)) * 1000,
        },
      })
    );
    return "event";
  }

  async function init(config = {}) {
    state.disposed = false;

    const merged = {
      ...(window.__REMOTION_GPU_BRIDGE_CONFIG__ || {}),
      ...(config || {}),
    };

    if (merged.compositionId !== undefined) state.compositionId = merged.compositionId || null;
    if (merged.width) state.width = Number(merged.width);
    if (merged.height) state.height = Number(merged.height);
    if (merged.fps) state.fps = Number(merged.fps);
    if (merged.totalFrames) state.totalFrames = Number(merged.totalFrames);
    if (merged.mode === "preview" || merged.mode === "render") state.mode = merged.mode;
    if (merged.timeoutPerFrameMs) state.timeoutPerFrameMs = Number(merged.timeoutPerFrameMs);
    if (merged.inputProps && typeof merged.inputProps === "object") {
      setInputProps(merged.inputProps);
    }

    if (state.mode === "render") {
      applyViewportSizing(state.width, state.height);
    }

    await waitForRemotionRuntime(Math.min(state.timeoutPerFrameMs, 15000));
    await waitForFonts(3000);
    await doubleRaf();

    state.initialized = true;

    const result = {
      ok: true,
      version: BRIDGE_VERSION,
      mode: state.mode,
      compositionId: state.compositionId || window.remotion_compositionId || null,
      width: state.width,
      height: state.height,
      fps: state.fps,
      totalFrames: state.totalFrames,
      hasNativeRemotion: typeof window.remotion_setFrame === "function",
      hasPlayerRef: Boolean(state.playerRef),
      readyAt: Date.now(),
    };

    if (!state.bridgeReadyNotified) {
      state.bridgeReadyNotified = true;
      safeAndroidCall("onBridgeReady", JSON.stringify(result));
    }

    return result;
  }

  function setInputProps(props) {
    const next = props && typeof props === "object" ? props : {};
    state.inputProps = next;
    try {
      const serialized = JSON.stringify(next);
      window.remotion_inputProps = serialized;
      window.remotion_inputPropsSerialized = serialized;
    } catch {
      window.remotion_inputProps = "{}";
    }
    for (const listener of state.inputPropsListeners) {
      try {
        listener(next);
      } catch {
        // Ignore listener error
      }
    }
    window.dispatchEvent(new CustomEvent("remotion-gpu-props", { detail: next }));
    return next;
  }

  async function seekFrame(frameIndex, options = {}) {
    const targetFrame = Math.max(0, Math.floor(Number(frameIndex) || 0));
    const seq = ++state.seekSeq;
    const t0 = performance.now();
    const timeoutMs = Number(options.timeoutPerFrameMs || state.timeoutPerFrameMs || 15000);
    const deadline = t0 + timeoutMs;

    state.currentFrame = targetFrame;

    // 1. Synchronous seek via Remotion native global or player ref
    const method = invokeSeek(targetFrame);

    // 2. Yield microtask + 1 rAF so React commits DOM & registers any delayRender() handles
    await Promise.resolve();
    await nextRaf();

    // 3. Await open delayRender() handles
    const delayResult = await waitForDelayRenderHandles(deadline);

    // 4. Await fonts, image decode(), and video seeked readiness
    await waitForFonts(Math.max(100, deadline - performance.now()));
    const decodedImages = await waitForImages(Math.max(250, deadline - performance.now()));
    const readyVideos = await waitForVideos(Math.max(250, deadline - performance.now()));

    // 5. Scrub Web/CSS animations to exact deterministic frame timestamp
    const scrubbedAnimations = scrubCssAnimations(targetFrame);

    // 6. Flush WebGL pipelines for @remotion/three and custom shaders
    const webglFlushed = flushWebGl();

    // 7. Commit frame via rAF (Android VirtualDisplay postVisualStateCallback + Choreographer handles final swap)
    await nextRaf();

    const stats = {
      frame: targetFrame,
      elapsedMs: Number((performance.now() - t0).toFixed(2)),
      delayRenderWaitMs: Number(delayResult.waitMs.toFixed(2)),
      decodedImages,
      readyVideos,
      scrubbedAnimations,
      webglFlushed,
      timedOut: Boolean(delayResult.timedOut || performance.now() >= deadline),
      method,
    };

    // Only emit Android callback if this seek was not superseded by a newer seek.
    // Fail loudly via onFrameError on delayRender/asset timeout instead of encoding a half-rendered frame.
    if (!state.disposed && seq === state.seekSeq) {
      if (stats.timedOut) {
        const errPayload = JSON.stringify({
          ...stats,
          error: `Frame ${targetFrame} timed out after ${timeoutMs}ms waiting for delayRender/assets`,
        });
        if (!safeAndroidCall("onFrameError", targetFrame, errPayload)) {
          safeAndroidCall("onError", `Frame ${targetFrame} timed out after ${timeoutMs}ms`);
        }
      } else {
        safeAndroidCall("onFrameReady", targetFrame, JSON.stringify(stats));
      }
    }

    return stats;
  }

  function registerPlayer(playerRef) {
    state.playerRef = playerRef || null;
    if (playerRef && !state.bridgeReadyNotified) {
      void init();
    }
  }

  function delayRenderHandle(label) {
    const id = Symbol(label || "remotion-gpu-delay");
    customDelayHandles.add(id);
    return id;
  }

  function continueRenderHandle(id) {
    customDelayHandles.delete(id);
  }

  function onInputPropsChange(listener) {
    if (typeof listener !== "function") return () => {};
    state.inputPropsListeners.add(listener);
    return () => state.inputPropsListeners.delete(listener);
  }

  function getState() {
    return {
      version: BRIDGE_VERSION,
      initialized: state.initialized,
      disposed: state.disposed,
      mode: state.mode,
      compositionId: state.compositionId,
      width: state.width,
      height: state.height,
      fps: state.fps,
      totalFrames: state.totalFrames,
      currentFrame: state.currentFrame,
      hasNativeRemotion: typeof window.remotion_setFrame === "function",
      hasPlayerRef: Boolean(state.playerRef),
      pendingDelayHandles: countPendingDelayHandles(),
      trackedWebGlContexts: trackedWebGlContexts.size,
    };
  }

  function dispose() {
    state.disposed = true;
    state.playerRef = null;
    state.inputPropsListeners.clear();
    customDelayHandles.clear();
    trackedWebGlContexts.clear();
  }

  window.__REMOTION_GPU_BRIDGE__ = {
    __installed: true,
    version: BRIDGE_VERSION,
    init,
    seekFrame,
    setInputProps,
    registerPlayer,
    delayRender: delayRenderHandle,
    continueRender: continueRenderHandle,
    onInputPropsChange,
    getState,
    dispose,
  };

  // Auto-initialize once the page loads when served via /render-bridge
  const autoStart = () => {
    if (state.initialized || state.disposed) return;
    if (window.__REMOTION_GPU_BRIDGE_CONFIG__ || getNativeBridge()) {
      void init(window.__REMOTION_GPU_BRIDGE_CONFIG__ || {});
    }
  };

  if (document.readyState === "complete" || document.readyState === "interactive") {
    setTimeout(autoStart, 0);
  } else {
    window.addEventListener("DOMContentLoaded", autoStart, { once: true });
  }
})();
