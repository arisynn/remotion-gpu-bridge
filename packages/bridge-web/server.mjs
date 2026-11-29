#!/usr/bin/env node
/**
 * Remotion GPU Bridge — Local Node 20+ HTTP Bridge Server (Zero External Dependencies)
 *
 * Serves:
 * - GET /render-bridge                HTML shell with Remotion native headless globals injected BEFORE bundle.js
 * - GET /__gpu_bridge/bridge-client.js  Deterministic frame-sync browser script
 * - GET /__gpu_bridge/health          Bridge server health & metadata JSON
 * - Static Remotion bundle + /public/* assets (with HTTP Range 206 support)
 * - Optional proxy mode (--proxy http://127.0.0.1:3000) for existing Remotion Studio / Vite dev servers
 */

import http from "node:http";
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { spawn, spawnSync } from "node:child_process";
import { fileURLToPath, pathToFileURL } from "node:url";
import { DEFAULT_HOST, DEFAULT_BRIDGE_PORT } from "../protocol/index.js";

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const BRIDGE_CLIENT_PATH = path.join(__dirname, "bridge-client.js");
const TERMUX_HOME = "/data/data/com.termux/files/home";

const MIME_TYPES = Object.freeze({
  ".html": "text/html; charset=utf-8",
  ".htm": "text/html; charset=utf-8",
  ".js": "application/javascript; charset=utf-8",
  ".mjs": "application/javascript; charset=utf-8",
  ".cjs": "application/javascript; charset=utf-8",
  ".css": "text/css; charset=utf-8",
  ".json": "application/json; charset=utf-8",
  ".map": "application/json; charset=utf-8",
  ".svg": "image/svg+xml",
  ".png": "image/png",
  ".jpg": "image/jpeg",
  ".jpeg": "image/jpeg",
  ".webp": "image/webp",
  ".gif": "image/gif",
  ".avif": "image/avif",
  ".ico": "image/x-icon",
  ".woff": "font/woff",
  ".woff2": "font/woff2",
  ".ttf": "font/ttf",
  ".otf": "font/otf",
  ".mp4": "video/mp4",
  ".webm": "video/webm",
  ".mov": "video/quicktime",
  ".mp3": "audio/mpeg",
  ".wav": "audio/wav",
  ".aac": "audio/aac",
  ".m4a": "audio/mp4",
  ".ogg": "audio/ogg",
  ".wasm": "application/wasm",
  ".txt": "text/plain; charset=utf-8",
});

function getMimeType(filePath) {
  const ext = path.extname(filePath).toLowerCase();
  return MIME_TYPES[ext] || "application/octet-stream";
}

function escapeHtmlAttr(str) {
  return String(str)
    .replaceAll("&", "&amp;")
    .replaceAll('"', "&quot;")
    .replaceAll("<", "&lt;")
    .replaceAll(">", "&gt;");
}

function safeJsonForScript(value) {
  return JSON.stringify(value ?? {})
    .replaceAll("<", "\\u003c")
    .replaceAll(">", "\\u003e")
    .replaceAll("&", "\\u0026")
    .replaceAll("\u2028", "\\u2028")
    .replaceAll("\u2029", "\\u2029");
}

function hasExecutable(bin) {
  const res = spawnSync("which", [bin], { stdio: "ignore" });
  return res.status === 0;
}

/**
 * Translate a Termux host path to a proot path when invoking `remotion-run`.
 * @param {string} absPath
 * @returns {string}
 */
export function toProotPath(absPath) {
  const resolved = path.resolve(absPath);
  if (resolved === TERMUX_HOME) return "/termux-home";
  if (resolved.startsWith(`${TERMUX_HOME}/`)) {
    return `/termux-home/${resolved.slice(TERMUX_HOME.length + 1)}`;
  }
  return resolved;
}

/**
 * Detect standard Remotion entry file inside a project directory.
 * @param {string} projectDir
 * @returns {string | null}
 */
export function detectRemotionEntry(projectDir) {
  const candidates = [
    "src/index.ts",
    "src/index.tsx",
    "src/index.js",
    "src/index.jsx",
    "src/Root.tsx",
    "src/Root.ts",
    "index.ts",
    "index.tsx",
  ];
  for (const rel of candidates) {
    const full = path.join(projectDir, rel);
    if (fs.existsSync(full)) return rel;
  }
  return null;
}

/**
 * Compute a fast deterministic hash of project source files for bundle caching.
 * @param {string} projectDir
 * @param {string | null} entryRel
 * @returns {string}
 */
function computeProjectSourceHash(projectDir, entryRel) {
  const hash = crypto.createHash("sha256");
  hash.update(`entry:${entryRel || ""}\n`);

  const topFiles = [
    "package.json",
    "remotion.config.ts",
    "remotion.config.js",
    "remotion.config.mjs",
    "tsconfig.json",
  ];
  for (const f of topFiles) {
    const full = path.join(projectDir, f);
    if (fs.existsSync(full)) {
      const stat = fs.statSync(full);
      hash.update(`${f}:${stat.size}:${Math.trunc(stat.mtimeMs)}\n`);
    }
  }

  const srcDir = path.join(projectDir, "src");
  if (fs.existsSync(srcDir)) {
    const walk = (dir) => {
      const entries = fs.readdirSync(dir, { withFileTypes: true }).sort((a, b) =>
        a.name.localeCompare(b.name)
      );
      for (const entry of entries) {
        if (entry.name.startsWith(".") || entry.name === "node_modules") continue;
        const full = path.join(dir, entry.name);
        if (entry.isDirectory()) {
          walk(full);
        } else {
          const stat = fs.statSync(full);
          const rel = path.relative(projectDir, full);
          hash.update(`${rel}:${stat.size}:${Math.trunc(stat.mtimeMs)}\n`);
        }
      }
    };
    walk(srcDir);
  }

  return hash.digest("hex").slice(0, 16);
}

/**
 * Execute a Remotion CLI command via `remotion-run` (Termux proot wrapper) or `npx remotion`.
 * @param {string[]} remotionArgs
 * @param {{ projectDir: string, captureOutput?: boolean, onStderr?: (chunk: string) => void }} opts
 * @returns {Promise<{ code: number, stdout: string, stderr: string }>}
 */
export function runRemotionCommand(remotionArgs, opts) {
  const projectDir = path.resolve(opts.projectDir);
  const useRemotionRun =
    hasExecutable("remotion-run") &&
    (projectDir === TERMUX_HOME || projectDir.startsWith(`${TERMUX_HOME}/`));

  const cmd = useRemotionRun ? "remotion-run" : "npx";
  const args = useRemotionRun ? remotionArgs : ["remotion", ...remotionArgs];
  const env = {
    ...process.env,
    ...(useRemotionRun ? { REMOTION_PROJECT_DIR: toProotPath(projectDir) } : {}),
  };

  return new Promise((resolve, reject) => {
    const child = spawn(cmd, args, {
      cwd: projectDir,
      env,
      stdio: ["ignore", "pipe", "pipe"],
    });

    let stdout = "";
    let stderr = "";

    child.stdout.on("data", (buf) => {
      const text = buf.toString("utf8");
      stdout += text;
    });

    child.stderr.on("data", (buf) => {
      const text = buf.toString("utf8");
      stderr += text;
      if (opts.onStderr) opts.onStderr(text);
    });

    child.on("error", (err) => reject(err));
    child.on("close", (code) => {
      resolve({ code: code ?? 1, stdout, stderr });
    });
  });
}

/**
 * Bundle directly inside Native Node.js (Termux / Linux / macOS) using `@remotion/bundler`,
 * bypassing `proot-distro` completely (~2x faster bundling with zero glibc/Chromium dependency).
 * Returns `{ ok: true }` on success or `{ ok: false, reason }` so caller can fall back cleanly.
 */
async function tryNativeNodeBundle({ projectDir, entryRel, bundleDir, log }) {
  const bundlerEntry = path.join(
    projectDir,
    "node_modules",
    "@remotion",
    "bundler",
    "dist",
    "index.js"
  );
  if (!fs.existsSync(bundlerEntry)) {
    return { ok: false, reason: "@remotion/bundler not found in project node_modules" };
  }

  try {
    const mod = await import(pathToFileURL(bundlerEntry).href);
    const bundleFn = mod.bundle || mod.default?.bundle;
    if (typeof bundleFn !== "function") {
      return { ok: false, reason: "@remotion/bundler did not export bundle()" };
    }

    const entryAbs = path.resolve(projectDir, entryRel);
    const publicDir = path.join(projectDir, "public");
    const t0 = Date.now();
    log(`Bundling natively in Node.js (${entryRel}, zero proot)...`);

    await bundleFn({
      entryPoint: entryAbs,
      outDir: bundleDir,
      publicDir: fs.existsSync(publicDir) ? publicDir : null,
      onProgress: () => {},
    });

    const elapsedSec = ((Date.now() - t0) / 1000).toFixed(2);
    log(`Native Node.js bundle ready in ${elapsedSec}s`);
    return { ok: true, elapsedSec: Number(elapsedSec) };
  } catch (err) {
    return { ok: false, reason: err?.message || String(err) };
  }
}

/**
 * Bundle a Remotion project (with hash caching in `.remotion-gpu-cache/`).
 * Prefers Native Node.js `@remotion/bundler` (no `proot-distro` overhead), falling back
 * to `remotion-run` / `npx remotion bundle` only when native bundling is unavailable.
 * @param {{
 *   projectDir: string,
 *   entryPoint?: string,
 *   forceRebuild?: boolean,
 *   preferNative?: boolean,
 *   log?: (msg: string) => void
 * }} opts
 * @returns {Promise<{ bundleDir: string, cached: boolean, entryPoint: string, nativeBundled?: boolean }>}
 */
export async function ensureRemotionBundle(opts) {
  const projectDir = path.resolve(opts.projectDir);
  const log = opts.log || (() => {});
  const entryRel = opts.entryPoint || detectRemotionEntry(projectDir);
  if (!entryRel) {
    throw new Error(
      `Could not find a Remotion entry file (e.g. src/index.ts) in ${projectDir}. Pass --entry or --url.`
    );
  }

  const hash = computeProjectSourceHash(projectDir, entryRel);
  const cacheRoot = path.join(projectDir, ".remotion-gpu-cache");
  const bundleDir = path.join(cacheRoot, `bundle-${hash}`);
  const bundleMarker = path.join(bundleDir, "index.html");
  const bundleJs = path.join(bundleDir, "bundle.js");

  if (!opts.forceRebuild && (fs.existsSync(bundleMarker) || fs.existsSync(bundleJs))) {
    log(`Reusing cached Remotion bundle (${hash})`);
    return { bundleDir, cached: true, entryPoint: entryRel, nativeBundled: true };
  }

  fs.mkdirSync(bundleDir, { recursive: true });

  // 1. Try fast Native Node.js bundling first (avoids proot-distro syscall overhead completely)
  if (opts.preferNative !== false) {
    const nativeRes = await tryNativeNodeBundle({ projectDir, entryRel, bundleDir, log });
    if (nativeRes.ok) {
      return { bundleDir, cached: false, entryPoint: entryRel, nativeBundled: true };
    }
    log(`Native Node.js bundler fallback (${nativeRes.reason}); trying CLI bundle...`);
  }

  // 2. Fallback to `remotion-run` / `npx remotion bundle`
  log(`Bundling Remotion project (${entryRel}) into ${path.relative(projectDir, bundleDir)}...`);

  const useRemotionRun =
    hasExecutable("remotion-run") &&
    (projectDir === TERMUX_HOME || projectDir.startsWith(`${TERMUX_HOME}/`));
  const outArg = useRemotionRun ? toProotPath(bundleDir) : bundleDir;

  const res = await runRemotionCommand(["bundle", entryRel, "--out-dir", outArg], {
    projectDir,
  });

  if (res.code !== 0) {
    throw new Error(
      `Remotion bundle failed (exit ${res.code}):\n${res.stderr || res.stdout}`
    );
  }

  return { bundleDir, cached: false, entryPoint: entryRel, nativeBundled: false };
}

/**
 * Extract script and stylesheet tags from a Remotion bundle's generated index.html.
 * @param {string | null} bundleDir
 * @returns {{ styles: string[], scripts: string[], rootId: string }}
 */
function inspectBundleIndexHtml(bundleDir) {
  const fallback = {
    styles: [],
    scripts: ['<script defer src="/bundle.js"></script>'],
    staticFilesJson: "[]",
    rootId: "video-container",
  };
  if (!bundleDir) return fallback;

  const indexPath = path.join(bundleDir, "index.html");
  if (!fs.existsSync(indexPath)) return fallback;

  try {
    const html = fs.readFileSync(indexPath, "utf8");
    const styles = [...html.matchAll(/<link\b[^>]*rel=["']stylesheet["'][^>]*>/gi)].map(
      (m) => m[0]
    );
    const scripts = [...html.matchAll(/<script\b[^>]*\bsrc=["'][^"']+["'][^>]*>\s*<\/script>/gi)].map(
      (m) => m[0]
    );
    const sfMatch = /window\.remotion_staticFiles\s*=\s*(\[[\s\S]*?\]);/m.exec(html);
    const staticFilesJson = sfMatch ? sfMatch[1] : "[]";
    const hasVideoContainer = /id=["']video-container["']/i.test(html);
    const hasRoot = /id=["']root["']/i.test(html);

    return {
      styles,
      scripts: scripts.length > 0 ? scripts : fallback.scripts,
      staticFilesJson,
      rootId: hasVideoContainer ? "video-container" : hasRoot ? "root" : "video-container",
    };
  } catch {
    return fallback;
  }
}

/**
 * Build the /render-bridge HTML page injecting native Remotion headless bootstrap globals
 * BEFORE bundle.js executes.
 */
function buildRenderBridgeHtml({
  bundleDir,
  compositionId,
  width,
  height,
  fps,
  totalFrames,
  mode,
  inputProps,
  timeoutPerFrameMs,
}) {
  const { styles, scripts, staticFilesJson, rootId } = inspectBundleIndexHtml(bundleDir);
  const isPreview = mode === "preview";

  const bridgeConfig = {
    compositionId: compositionId || null,
    width: Number(width) || 720,
    height: Number(height) || 1280,
    fps: Number(fps) || 60,
    totalFrames: Number(totalFrames) || 120,
    mode: isPreview ? "preview" : "render",
    inputProps: inputProps && typeof inputProps === "object" ? inputProps : {},
    timeoutPerFrameMs: Number(timeoutPerFrameMs) || 15000,
  };

  const bootstrapScript = `
    // Native Remotion headless render bootstrap globals (MUST execute before bundle.js)
    if (window.process === undefined) window.process = {};
    if (window.process.env === undefined) window.process.env = {};
    window.process.env.NODE_ENV = "production";
    window.remotion_isMainTab = true;
    window.remotion_sampleRate = 48000;
    window.remotion_logLevel = "info";
    window.remotion_attempt = 1;
    window.remotion_isStudio = false;
    window.remotion_isPlayer = false;
    window.remotion_puppeteerTimeout = 30000;
    window.remotion_audioEnabled = ${isPreview ? "true" : "false"};
    window.remotion_videoEnabled = true;
    window.remotion_initialFrame = 0;
    window.remotion_compositionId = ${safeJsonForScript(bridgeConfig.compositionId)};
    window.remotion_inputProps = ${safeJsonForScript(JSON.stringify(bridgeConfig.inputProps))};
    window.remotion_publicPath = "./";
    window.remotion_staticBase = "/public";
    window.remotion_publicFolderExists = "/public";
    window.remotion_staticFiles = ${staticFilesJson};
    window.remotion_numberOfAudioTags = 0;
    window.__REMOTION_GPU_BRIDGE_CONFIG__ = ${safeJsonForScript(bridgeConfig)};
  `.trim();

  const extraContainer =
    rootId === "video-container"
      ? '<div id="video-container"></div>'
      : `<div id="${escapeHtmlAttr(rootId)}"></div><div id="video-container"></div>`;

  return `<!DOCTYPE html>
<html lang="en">
<head>
  <meta charset="UTF-8" />
  <meta name="viewport" content="width=${bridgeConfig.width}, initial-scale=1.0, maximum-scale=1.0, user-scalable=no" />
  <title>Remotion GPU Bridge — ${escapeHtmlAttr(bridgeConfig.compositionId || "Render")}</title>
  <style>
    html, body {
      margin: 0;
      padding: 0;
      width: ${bridgeConfig.width}px;
      height: ${bridgeConfig.height}px;
      overflow: hidden;
      background: #000000;
      -webkit-font-smoothing: antialiased;
    }
    #video-container, #root {
      position: relative;
      width: ${bridgeConfig.width}px;
      height: ${bridgeConfig.height}px;
      overflow: hidden;
    }
  </style>
  ${styles.join("\n  ")}
  <script>${bootstrapScript}</script>
  <script src="/__gpu_bridge/bridge-client.js"></script>
</head>
<body>
  ${extraContainer}
  ${scripts.join("\n  ")}
</body>
</html>`;
}

/**
 * Build the ultra-lightweight, glitch-free `/preview-player` page for `remotion-gpu dev`.
 * Scales the real Remotion composition cleanly to fit the phone viewport without desktop
 * Remotion Studio chrome, includes Play/Pause, Scrubber, Composition switcher, and
 * auto-reloads via SSE (`/__gpu_bridge/live-events`) whenever Termux files change.
 */
function buildPreviewPlayerHtml({
  bundleDir,
  compositionId,
  width,
  height,
  fps,
  totalFrames,
  inputProps,
}) {
  const { styles, scripts, staticFilesJson, rootId } = inspectBundleIndexHtml(bundleDir);
  const bridgeConfig = {
    compositionId: compositionId || null,
    width: Number(width) || 720,
    height: Number(height) || 1280,
    fps: Number(fps) || 60,
    totalFrames: Number(totalFrames) || 120,
    mode: "preview",
    inputProps: inputProps && typeof inputProps === "object" ? inputProps : {},
    timeoutPerFrameMs: 15000,
  };

  const bootstrapScript = `
    if (window.process === undefined) window.process = {};
    if (window.process.env === undefined) window.process.env = {};
    window.process.env.NODE_ENV = "production";
    window.remotion_isMainTab = true;
    window.remotion_sampleRate = 48000;
    window.remotion_logLevel = "info";
    window.remotion_attempt = 1;
    window.remotion_isStudio = false;
    window.remotion_isPlayer = false;
    window.remotion_puppeteerTimeout = 30000;
    window.remotion_audioEnabled = true;
    window.remotion_videoEnabled = true;
    window.remotion_initialFrame = 0;
    window.remotion_compositionId = ${safeJsonForScript(bridgeConfig.compositionId)};
    window.remotion_inputProps = ${safeJsonForScript(JSON.stringify(bridgeConfig.inputProps))};
    window.remotion_publicPath = "./";
    window.remotion_staticBase = "/public";
    window.remotion_publicFolderExists = "/public";
    window.remotion_staticFiles = ${staticFilesJson};
    window.remotion_numberOfAudioTags = 0;
    window.__REMOTION_GPU_BRIDGE_CONFIG__ = ${safeJsonForScript(bridgeConfig)};
  `.trim();

  const extraContainer =
    rootId === "video-container"
      ? '<div id="video-container"></div>'
      : `<div id="${escapeHtmlAttr(rootId)}"></div><div id="video-container"></div>`;

  return `<!DOCTYPE html>
<html lang="en">
<head>
  <meta charset="UTF-8" />
  <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no" />
  <title>Remotion GPU Live Preview</title>
  <style>
    :root {
      color-scheme: light dark;
      --canvas: #f6f8fa;
      --surface: #fff;
      --control: #eaf0f5;
      --line: #d3dce4;
      --ink: #172029;
      --muted: #4e5c68;
      --accent: #155b52;
      --on-accent: #fff;
    }
    @media (prefers-color-scheme: dark) {
      :root {
        --canvas: #101318;
        --surface: #181d25;
        --control: #252d38;
        --line: #3a4655;
        --ink: #f2f6fc;
        --muted: #abbac9;
        --accent: #87e6d1;
        --on-accent: #062822;
      }
    }
    * { box-sizing: border-box; }
    html, body {
      margin: 0;
      padding: 0;
      width: 100%;
      height: 100%;
      overflow: hidden;
      background: var(--canvas);
      color: var(--ink);
      font-family: system-ui, -apple-system, sans-serif;
      -webkit-font-smoothing: antialiased;
    }
    #stage-wrap {
      position: fixed;
      inset: 0 0 68px 0;
      overflow: hidden;
      background: var(--canvas);
    }
    #stage-scaler {
      position: absolute;
      left: 50%;
      top: 50%;
      flex-shrink: 0;
      transform-origin: center center;
      background: #000000;
      border-radius: 10px;
      overflow: hidden;
      box-shadow: 0 12px 36px rgba(0, 0, 0, 0.22);
    }
    #video-container, #root {
      position: relative;
      overflow: hidden;
    }
    #hud {
      position: fixed;
      left: 0;
      right: 0;
      bottom: 0;
      height: 68px;
      background: var(--surface);
      border-top: 1px solid var(--line);
      display: flex;
      flex-direction: column;
      justify-content: center;
      padding: 6px 12px;
      gap: 5px;
      z-index: 9999;
    }
    .hud-row {
      display: flex;
      align-items: center;
      gap: 7px;
    }
    .hud-btn {
      background: var(--accent);
      color: var(--on-accent);
      border: none;
      border-radius: 7px;
      font-weight: 700;
      font-size: 12px;
      padding: 5px 10px;
      cursor: pointer;
    }
    .hud-btn-secondary {
      background: var(--control);
      color: var(--ink);
      border: 1px solid var(--line);
      border-radius: 7px;
      font-weight: 700;
      font-size: 11.5px;
      padding: 4px 8px;
      cursor: pointer;
    }
    .hud-select {
      background: var(--control);
      color: var(--ink);
      border: 1px solid var(--line);
      border-radius: 7px;
      font-size: 11.5px;
      padding: 4px 6px;
      flex: 1;
      min-width: 0;
      max-width: 280px;
    }
    .hud-meta {
      font-family: ui-monospace, monospace;
      font-size: 11px;
      color: var(--muted);
      margin-left: auto;
      white-space: nowrap;
    }
    .live-dot {
      width: 7px;
      height: 7px;
      border-radius: 50%;
      background: #5CD68D;
      flex-shrink: 0;
    }
    #scrubber {
      width: 100%;
      accent-color: var(--accent);
      margin: 0;
      height: 16px;
    }
  </style>
  ${styles.join("\n  ")}
  <script>${bootstrapScript}</script>
  <script src="/__gpu_bridge/bridge-client.js"></script>
</head>
<body>
  <div id="stage-wrap">
    <div id="stage-scaler">
      ${extraContainer}
    </div>
  </div>
  <div id="hud">
    <div class="hud-row">
      <span id="live-dot" class="live-dot" title="Connected to Termux dev session"></span>
      <button id="play-btn" class="hud-btn">Play</button>
      <button id="mute-btn" class="hud-btn-secondary" title="Toggle Audio">Vol</button>
      <select id="comp-select" class="hud-select" aria-label="Composition"></select>
      <span id="frame-label" class="hud-meta">0 / 120 · 60fps</span>
    </div>
    <input id="scrubber" aria-label="Frame" type="range" min="0" max="119" value="0" />
  </div>
  ${scripts.join("\n  ")}
  <script>
    (async function bootCleanPreviewPlayer() {
      const scaler = document.getElementById("stage-scaler");
      const wrap = document.getElementById("stage-wrap");
      const vc = document.getElementById("video-container");
      const playBtn = document.getElementById("play-btn");
      const muteBtn = document.getElementById("mute-btn");
      const scrubber = document.getElementById("scrubber");
      const frameLabel = document.getElementById("frame-label");
      const compSelect = document.getElementById("comp-select");

      let playing = false;
      let muted = false;
      let currentFrame = 0;
      let fps = ${bridgeConfig.fps};
      let totalFrames = ${bridgeConfig.totalFrames};
      let compW = ${bridgeConfig.width};
      let compH = ${bridgeConfig.height};
      let rafId = 0;
      let lastTick = 0;

      // Real HTML5 audio engine synced to Remotion's registered <Audio> assets
      const audioPool = new Map();
      const latestAudioAssets = new Map();

      function syncAudioFromRemotion(frame, forceSeek) {
        if (typeof window.remotion_collectAssets === "function") {
          try {
            const collected = window.remotion_collectAssets() || [];
            latestAudioAssets.clear();
            if (collected.length > 0) {
              for (const asset of collected) {
                if (asset && asset.type === "audio" && asset.src) {
                  latestAudioAssets.set(asset.id || asset.src, asset);
                }
              }
            }
          } catch {
            // Ignore collectAssets edge cases
          }
        }

        const activeIds = new Set();
        for (const [key, asset] of latestAudioAssets.entries()) {
          activeIds.add(key);
          let el = audioPool.get(key);
          if (!el || el.dataset.origSrc !== asset.src) {
            if (el) {
              try { el.pause(); } catch {}
            }
            el = new Audio(asset.src);
            el.dataset.origSrc = asset.src;
            el.preload = "auto";
            el.crossOrigin = "anonymous";
            el.addEventListener("loadedmetadata", () => {
              const t = Math.max(0, (Number(asset.audioStartFrame ?? 0) + currentFrame * Number(asset.playbackRate || 1)) / Math.max(1, fps));
              try { el.currentTime = t; } catch {}
              if (playing && el.paused) {
                el.play().catch(() => {});
              }
            }, { once: true });
            audioPool.set(key, el);
          }

          const targetVol = muted ? 0 : Math.max(0, Math.min(1, Number(asset.volume ?? 1)));
          el.volume = targetVol;
          el.muted = muted;
          const rate = Number(asset.playbackRate || 1);
          if (Number.isFinite(rate) && rate > 0 && Math.abs(el.playbackRate - rate) > 0.01) {
            el.playbackRate = rate;
          }

          const startFrame = Number(asset.audioStartFrame ?? 0);
          const relFrame = asset.mediaFrame !== undefined && asset.frame === frame
            ? Number(asset.mediaFrame)
            : startFrame + frame * rate;
          const targetTime = Math.max(0, relFrame / Math.max(1, fps));

          if (playing) {
            if (forceSeek || Math.abs((el.currentTime || 0) - targetTime) > 0.22) {
              try {
                if (el.readyState >= 1) {
                  el.currentTime = targetTime;
                }
              } catch {}
            }
            if (el.paused) {
              el.play().catch(() => {});
            }
          } else {
            if (!el.paused) el.pause();
            if (forceSeek && el.readyState >= 1) {
              try { el.currentTime = targetTime; } catch {}
            }
          }
        }

        for (const [key, el] of audioPool.entries()) {
          if (!activeIds.has(key) && !el.paused) {
            try { el.pause(); } catch {}
          }
        }
      }

      function pauseAllAudio() {
        for (const el of audioPool.values()) {
          try { el.pause(); } catch {}
        }
      }

      // Pre-decode all static images into WebView GPU/memory cache before playback
      // so shot switches and 3x3 mirror-tile mounts never flash black waiting for img.decode()!
      const preloadedImageRefs = [];
      async function preloadStaticImages() {
        const list = Array.isArray(window.remotion_staticFiles) ? window.remotion_staticFiles : [];
        const imgExts = [".png", ".jpg", ".jpeg", ".webp", ".gif", ".avif", ".svg"];
        const imgFiles = list.filter((f) => {
          if (!f || typeof f.src !== "string") return false;
          const clean = f.src.split("?")[0].toLowerCase();
          return imgExts.some((ext) => clean.endsWith(ext));
        });
        if (imgFiles.length === 0) return;

        let done = 0;
        frameLabel.textContent = "Preloading 0/" + imgFiles.length + " assets...";
        const tasks = imgFiles.map(async (f) => {
          try {
            const img = new Image();
            img.decoding = "sync";
            img.src = f.src;
            preloadedImageRefs.push(img);
            if (!img.complete) {
              await new Promise((resolve) => {
                img.onload = resolve;
                img.onerror = resolve;
              });
            }
            if (typeof img.decode === "function") {
              await img.decode().catch(() => {});
            }
          } catch {
            // Ignore broken asset
          } finally {
            done += 1;
            frameLabel.textContent = "Preloading " + done + "/" + imgFiles.length + " assets...";
          }
        });
        await Promise.race([
          Promise.all(tasks),
          new Promise((r) => setTimeout(r, 8000)),
        ]);
      }

      function fitStage() {
        const availW = Math.max(100, wrap.clientWidth - 12);
        const availH = Math.max(100, wrap.clientHeight - 12);
        const scale = Math.min(availW / compW, availH / compH);
        scaler.style.width = compW + "px";
        scaler.style.height = compH + "px";
        vc.style.width = compW + "px";
        vc.style.height = compH + "px";
        scaler.style.transform = "translate3d(-50%, -50%, 0) scale(" + scale.toFixed(4) + ")";
      }
      window.addEventListener("resize", fitStage);

      function updateHud() {
        scrubber.max = String(Math.max(0, totalFrames - 1));
        scrubber.value = String(currentFrame);
        const sec = (currentFrame / Math.max(1, fps)).toFixed(2);
        frameLabel.textContent = currentFrame + "/" + totalFrames + " · " + sec + "s";
        playBtn.textContent = playing ? "Pause" : "Play";
        muteBtn.textContent = muted ? "Muted" : "Vol";
      }

      async function waitForBridgeInit() {
        for (let i = 0; i < 300; i++) {
          const b = window.__REMOTION_GPU_BRIDGE__;
          if (b && b.getState().initialized) return b;
          await new Promise((r) => setTimeout(r, 50));
        }
        return window.__REMOTION_GPU_BRIDGE__;
      }

      const bridge = await waitForBridgeInit();
      if (!bridge?.getState().initialized) {
        frameLabel.textContent = "Preview unavailable";
        playBtn.disabled = true;
        muteBtn.disabled = true;
        scrubber.disabled = true;
        return;
      }
      const st = bridge.getState();
      compW = st.width || compW;
      compH = st.height || compH;
      fps = st.fps || fps;
      totalFrames = st.totalFrames || totalFrames;
      fitStage();

      const names = st.compositions || (st.compositionId ? [st.compositionId] : []);
      compSelect.innerHTML = "";
      for (const name of names) {
        const opt = document.createElement("option");
        opt.value = name;
        opt.textContent = name;
        if (name === st.compositionId) opt.selected = true;
        compSelect.appendChild(opt);
      }
      compSelect.addEventListener("change", () => {
        pauseAllAudio();
        const u = new URL(location.href);
        u.searchParams.set("comp", compSelect.value);
        location.href = u.toString();
      });

      function seekImmediate(frame, forceAudioSeek = false) {
        const prev = currentFrame;
        currentFrame = Math.max(0, Math.min(totalFrames - 1, Math.floor(frame)));
        const looped = currentFrame < prev && prev > totalFrames - 15;
        const compId = st.compositionId || window.remotion_compositionId;
        if (typeof window.remotion_setFrame === "function") {
          window.remotion_setFrame(currentFrame, compId, 0);
        }
        syncAudioFromRemotion(currentFrame, forceAudioSeek || looped);
        updateHud();
      }

      function tick(now) {
        if (!playing) return;
        if (!lastTick) lastTick = now;
        const deltaMs = now - lastTick;
        const stepMs = 1000 / Math.max(1, fps);
        if (deltaMs >= stepMs) {
          const advance = Math.max(1, Math.floor(deltaMs / stepMs));
          lastTick = now - (deltaMs % stepMs);
          seekImmediate((currentFrame + advance) % Math.max(1, totalFrames), false);
        }
        rafId = requestAnimationFrame(tick);
      }

      playBtn.addEventListener("click", () => {
        playing = !playing;
        lastTick = 0;
        if (playing) {
          syncAudioFromRemotion(currentFrame, true);
          rafId = requestAnimationFrame(tick);
        } else {
          cancelAnimationFrame(rafId);
          pauseAllAudio();
        }
        updateHud();
      });

      muteBtn.addEventListener("click", () => {
        muted = !muted;
        syncAudioFromRemotion(currentFrame, false);
        updateHud();
      });

      scrubber.addEventListener("input", () => {
        playing = false;
        cancelAnimationFrame(rafId);
        pauseAllAudio();
        seekImmediate(Number(scrubber.value), true);
      });

      // Unlock audio playback on any first tap if WebView initially paused autoplay
      wrap.addEventListener("click", () => {
        if (playing) syncAudioFromRemotion(currentFrame, false);
      });

      // Set media enabled once at boot (calling it every frame spams delayRender handles!)
      if (typeof window.remotion_setMediaEnabled === "function") {
        window.remotion_setMediaEnabled(true, true);
      }
      await preloadStaticImages();

      seekImmediate(0, true);
      playing = true;
      updateHud();
      syncAudioFromRemotion(0, true);
      rafId = requestAnimationFrame(tick);

      // Connect to Termux live-reload SSE stream
      try {
        const es = new EventSource("/__gpu_bridge/live-events");
        es.addEventListener("reload", () => {
          pauseAllAudio();
          liveDot.style.background = "#E8A86B";
          location.reload();
        });
        es.onerror = () => {
          liveDot.style.background = "#E06C75";
        };
        es.onopen = () => {
          liveDot.style.background = "#5CD68D";
        };
      } catch {
        // Ignore if EventSource unavailable
      }
    })();
  </script>
</body>
</html>`;
}

/**
 * Safely resolve a URL pathname inside a root directory (preventing directory traversal).
 */
function resolveSafeFile(rootDir, pathname) {
  if (!rootDir) return null;
  let decoded;
  try {
    decoded = decodeURIComponent(pathname);
  } catch {
    return null;
  }
  const cleanRel = decoded.replace(/^\/+/, "");
  const rootResolved = path.resolve(rootDir);
  const candidate = path.resolve(rootResolved, cleanRel);
  if (candidate !== rootResolved && !candidate.startsWith(`${rootResolved}${path.sep}`)) {
    return null;
  }
  if (fs.existsSync(candidate) && fs.statSync(candidate).isFile()) {
    return candidate;
  }
  return null;
}

/**
 * Serve a static file with HTTP Range (206 Partial Content) support for video/audio playback.
 */
function serveStaticFile(req, res, filePath) {
  const stat = fs.statSync(filePath);
  const total = stat.size;
  const mime = getMimeType(filePath);
  const range = req.headers.range;

  if (range) {
    const match = /bytes=(\d*)-(\d*)/.exec(range);
    if (match) {
      const start = match[1] ? Number(match[1]) : 0;
      const end = match[2] ? Math.min(Number(match[2]), total - 1) : total - 1;
      if (start <= end && start < total) {
        res.writeHead(206, {
          "Content-Type": mime,
          "Content-Length": end - start + 1,
          "Content-Range": `bytes ${start}-${end}/${total}`,
          "Accept-Ranges": "bytes",
          "Cache-Control": "no-cache",
        });
        if (req.method === "HEAD") {
          res.end();
          return;
        }
        fs.createReadStream(filePath, { start, end }).pipe(res);
        return;
      }
    }
  }

  res.writeHead(200, {
    "Content-Type": mime,
    "Content-Length": total,
    "Accept-Ranges": "bytes",
    "Cache-Control": "no-cache",
  });
  if (req.method === "HEAD") {
    res.end();
    return;
  }
  fs.createReadStream(filePath).pipe(res);
}

/**
 * Proxy an HTTP request to an existing Remotion Studio or Vite dev server,
 * injecting bridge-client.js into HTML responses when requested.
 */
async function proxyToUpstream(req, res, proxyTarget, injectBridge) {
  const targetUrl = new URL(req.url || "/", proxyTarget);
  if (targetUrl.pathname === "/render-bridge" || targetUrl.pathname === "/render-bridge.html") {
    targetUrl.pathname = "/";
  }

  const upstreamHeaders = { ...req.headers };
  delete upstreamHeaders.host;
  if (injectBridge) {
    upstreamHeaders["accept-encoding"] = "identity";
  }

  const response = await fetch(targetUrl, {
    method: req.method,
    headers: upstreamHeaders,
  });

  const contentType = response.headers.get("content-type") || "";
  const responseHeaders = {};
  for (const [k, v] of response.headers.entries()) {
    if (k.toLowerCase() === "transfer-encoding" || k.toLowerCase() === "content-length") continue;
    responseHeaders[k] = v;
  }

  if (injectBridge && contentType.includes("text/html")) {
    let html = await response.text();
    const injection = '<script src="/__gpu_bridge/bridge-client.js"></script>';
    if (html.includes("</head>")) {
      html = html.replace("</head>", `  ${injection}\n</head>`);
    } else {
      html = `${injection}\n${html}`;
    }
    const buf = Buffer.from(html, "utf8");
    responseHeaders["content-length"] = String(buf.length);
    res.writeHead(response.status, responseHeaders);
    res.end(buf);
    return;
  }

  const body = Buffer.from(await response.arrayBuffer());
  responseHeaders["content-length"] = String(body.length);
  res.writeHead(response.status, responseHeaders);
  res.end(body);
}

/**
 * Start the local Remotion GPU Bridge HTTP server strictly on 127.0.0.1.
 *
 * @param {{
 *   host?: string,
 *   port?: number,
 *   bundleDir?: string | null,
 *   publicDir?: string | null,
 *   proxyTarget?: string | null,
 *   defaults?: {
 *     compositionId?: string,
 *     width?: number,
 *     height?: number,
 *     fps?: number,
 *     totalFrames?: number,
 *     inputProps?: Record<string, unknown>,
 *     timeoutPerFrameMs?: number
 *   }
 * }} options
 * @returns {Promise<{ server: http.Server, url: string, bridgeUrl: string, port: number, close: () => Promise<void> }>}
 */
export async function startBridgeServer(options = {}) {
  const host = options.host || DEFAULT_HOST;
  const requestedPort = options.port ?? DEFAULT_BRIDGE_PORT;
  let bundleDir = options.bundleDir ? path.resolve(options.bundleDir) : null;
  const publicDir = options.publicDir ? path.resolve(options.publicDir) : null;
  const proxyTarget = options.proxyTarget || null;
  const defaults = options.defaults || {};
  const liveClients = new Set();

  const server = http.createServer(async (req, res) => {
    try {
      const reqUrl = new URL(req.url || "/", `http://${host}:${requestedPort}`);
      const pathname = reqUrl.pathname;

      if (pathname === "/__gpu_bridge/health") {
        const payload = JSON.stringify({
          ok: true,
          mode: proxyTarget ? "proxy" : "bundle",
          bundleDir,
          publicDir,
          proxyTarget,
          liveClients: liveClients.size,
        });
        res.writeHead(200, {
          "Content-Type": "application/json; charset=utf-8",
          "Cache-Control": "no-store",
        });
        res.end(payload);
        return;
      }

      if (pathname === "/__gpu_bridge/live-events") {
        res.writeHead(200, {
          "Content-Type": "text/event-stream; charset=utf-8",
          "Cache-Control": "no-cache",
          Connection: "keep-alive",
        });
        res.write(`event: connected\ndata: ${JSON.stringify({ ok: true, ts: Date.now() })}\n\n`);
        liveClients.add(res);
        req.on("close", () => {
          liveClients.delete(res);
        });
        return;
      }

      if (pathname === "/__gpu_bridge/bridge-client.js") {
        serveStaticFile(req, res, BRIDGE_CLIENT_PATH);
        return;
      }

      if (pathname === "/preview-player" || pathname === "/preview-player.html") {
        let inputProps = defaults.inputProps || {};
        const propsParam = reqUrl.searchParams.get("props");
        if (propsParam) {
          try {
            inputProps = JSON.parse(propsParam);
          } catch {
            // Keep default inputProps
          }
        }
        const html = buildPreviewPlayerHtml({
          bundleDir,
          compositionId: reqUrl.searchParams.get("comp") || defaults.compositionId || "",
          width: Number(reqUrl.searchParams.get("width")) || defaults.width || 720,
          height: Number(reqUrl.searchParams.get("height")) || defaults.height || 1280,
          fps: Number(reqUrl.searchParams.get("fps")) || defaults.fps || 60,
          totalFrames: Number(reqUrl.searchParams.get("frames")) || defaults.totalFrames || 120,
          inputProps,
        });
        const buf = Buffer.from(html, "utf8");
        res.writeHead(200, {
          "Content-Type": "text/html; charset=utf-8",
          "Content-Length": buf.length,
          "Cache-Control": "no-store",
        });
        res.end(buf);
        return;
      }

      if (pathname === "/render-bridge" || pathname === "/render-bridge.html") {
        if (proxyTarget && !bundleDir) {
          await proxyToUpstream(req, res, proxyTarget, true);
          return;
        }

        let inputProps = defaults.inputProps || {};
        const propsParam = reqUrl.searchParams.get("props");
        if (propsParam) {
          try {
            inputProps = JSON.parse(propsParam);
          } catch {
            // Keep default inputProps on malformed query string
          }
        }

        const html = buildRenderBridgeHtml({
          bundleDir,
          compositionId: reqUrl.searchParams.get("comp") || defaults.compositionId || "",
          width: Number(reqUrl.searchParams.get("width")) || defaults.width || 720,
          height: Number(reqUrl.searchParams.get("height")) || defaults.height || 1280,
          fps: Number(reqUrl.searchParams.get("fps")) || defaults.fps || 60,
          totalFrames: Number(reqUrl.searchParams.get("frames")) || defaults.totalFrames || 120,
          mode: reqUrl.searchParams.get("mode") || "render",
          inputProps,
          timeoutPerFrameMs: defaults.timeoutPerFrameMs || 15000,
        });

        const buf = Buffer.from(html, "utf8");
        res.writeHead(200, {
          "Content-Type": "text/html; charset=utf-8",
          "Content-Length": buf.length,
          "Cache-Control": "no-store",
        });
        res.end(buf);
        return;
      }

      // Serve static files from bundleDir, then fallback to publicDir (handling both /public/* and /*)
      if (bundleDir) {
        const bundleFile = resolveSafeFile(bundleDir, pathname);
        if (bundleFile) {
          serveStaticFile(req, res, bundleFile);
          return;
        }
      }

      if (publicDir) {
        const stripped = pathname.startsWith("/public/") ? pathname.slice("/public".length) : pathname;
        const pubFile =
          resolveSafeFile(publicDir, stripped) || resolveSafeFile(publicDir, pathname);
        if (pubFile) {
          serveStaticFile(req, res, pubFile);
          return;
        }
      }

      if (proxyTarget) {
        await proxyToUpstream(req, res, proxyTarget, false);
        return;
      }

      res.writeHead(404, { "Content-Type": "text/plain; charset=utf-8" });
      res.end(`Not Found: ${pathname}`);
    } catch (err) {
      res.writeHead(500, { "Content-Type": "application/json; charset=utf-8" });
      res.end(JSON.stringify({ ok: false, error: err?.message || String(err) }));
    }
  });

  const listenOnPort = (portToTry) =>
    new Promise((resolve, reject) => {
      const onError = (err) => {
        server.removeListener("listening", onListening);
        reject(err);
      };
      const onListening = () => {
        server.removeListener("error", onError);
        resolve(server.address().port);
      };
      server.once("error", onError);
      server.once("listening", onListening);
      server.listen(portToTry, host);
    });

  let actualPort;
  try {
    actualPort = await listenOnPort(requestedPort);
  } catch (err) {
    if (err?.code === "EADDRINUSE" && requestedPort !== 0) {
      // Automatically fall back to an ephemeral loopback port if 3001 is busy
      actualPort = await listenOnPort(0);
    } else {
      throw err;
    }
  }

  const baseUrl = `http://${host}:${actualPort}`;
  const query = new URLSearchParams();
  if (defaults.compositionId) query.set("comp", defaults.compositionId);
  if (defaults.width) query.set("width", String(defaults.width));
  if (defaults.height) query.set("height", String(defaults.height));
  if (defaults.fps) query.set("fps", String(defaults.fps));
  if (defaults.totalFrames) query.set("frames", String(defaults.totalFrames));
  const qs = query.toString();

  return {
    server,
    port: actualPort,
    url: baseUrl,
    bridgeUrl: `${baseUrl}/render-bridge${qs ? `?${qs}` : ""}`,
    previewUrl: `${baseUrl}/preview-player${qs ? `?${qs}` : ""}`,
    setBundleDir: (nextDir) => {
      bundleDir = nextDir ? path.resolve(nextDir) : null;
    },
    notifyLiveReload: (payload = {}) => {
      const msg = `event: reload\ndata: ${JSON.stringify({ ...payload, ts: Date.now() })}\n\n`;
      for (const clientRes of liveClients) {
        try {
          clientRes.write(msg);
        } catch {
          liveClients.delete(clientRes);
        }
      }
    },
    close: () =>
      new Promise((resolve) => {
        for (const clientRes of liveClients) {
          try {
            clientRes.end();
          } catch {
            // Ignore
          }
        }
        liveClients.clear();
        server.close(() => resolve());
      }),
  };
}

// Allow standalone invocation: node packages/bridge-web/server.mjs --project ~/remotion-studio --port 3001
const isDirectRun =
  process.argv[1] && path.resolve(process.argv[1]) === path.resolve(__filename);

if (isDirectRun) {
  const argv = process.argv.slice(2);
  const opts = {
    projectDir: process.cwd(),
    bundleDir: null,
    proxyTarget: null,
    entryPoint: null,
    port: DEFAULT_BRIDGE_PORT,
    comp: "",
    width: 720,
    height: 1280,
    fps: 60,
    frames: 120,
    forceRebuild: false,
  };

  for (let i = 0; i < argv.length; i += 1) {
    const a = argv[i];
    if (a === "--project") opts.projectDir = argv[++i];
    else if (a === "--bundle-dir") opts.bundleDir = argv[++i];
    else if (a === "--proxy") opts.proxyTarget = argv[++i];
    else if (a === "--entry") opts.entryPoint = argv[++i];
    else if (a === "--port") opts.port = Number(argv[++i]);
    else if (a === "--comp") opts.comp = argv[++i];
    else if (a === "--width") opts.width = Number(argv[++i]);
    else if (a === "--height") opts.height = Number(argv[++i]);
    else if (a === "--fps") opts.fps = Number(argv[++i]);
    else if (a === "--frames") opts.frames = Number(argv[++i]);
    else if (a === "--no-cache") opts.forceRebuild = true;
  }

  (async () => {
    let bundleDir = opts.bundleDir;
    let publicDir = path.join(path.resolve(opts.projectDir), "public");
    if (!fs.existsSync(publicDir)) publicDir = null;

    if (!bundleDir && !opts.proxyTarget) {
      const built = await ensureRemotionBundle({
        projectDir: opts.projectDir,
        entryPoint: opts.entryPoint || undefined,
        forceRebuild: opts.forceRebuild,
        log: (m) => console.error(`[bridge-web] ${m}`),
      });
      bundleDir = built.bundleDir;
    }

    const started = await startBridgeServer({
      port: opts.port,
      bundleDir,
      publicDir,
      proxyTarget: opts.proxyTarget,
      defaults: {
        compositionId: opts.comp,
        width: opts.width,
        height: opts.height,
        fps: opts.fps,
        totalFrames: opts.frames,
      },
    });

    console.log(`[bridge-web] Serving Remotion GPU Bridge at ${started.bridgeUrl}`);
    const shutdown = async () => {
      await started.close();
      process.exit(0);
    };
    process.on("SIGINT", shutdown);
    process.on("SIGTERM", shutdown);
  })().catch((err) => {
    console.error(`[bridge-web] Error: ${err?.message || err}`);
    process.exit(1);
  });
}
