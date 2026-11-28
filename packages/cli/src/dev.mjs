/**
 * Native Termux Live-Watch Preview Server (`remotion-gpu dev`) — zero `proot-distro`!
 *
 * Works like `termux-x11` for Remotion:
 * 1. Bundles your Remotion project directly in Native Termux Node.js (`@remotion/bundler`)
 * 2. Serves the ultra-lightweight `/preview-player` (no heavy desktop Studio chrome)
 * 3. Auto-wakes the Android APK and opens the clean live preview right on your phone GPU
 * 4. Watches `src/` and `public/` for edits → rebuilds natively → auto-reloads APK via SSE!
 */

import fs from "node:fs";
import path from "node:path";
import { DEFAULT_BRIDGE_PORT } from "../../protocol/index.js";
import {
  detectRemotionEntry,
  ensureRemotionBundle,
  startBridgeServer,
} from "../../bridge-web/server.mjs";

const DEFAULT_STUDIO_DIR = "/data/data/com.termux/files/home/remotion-studio";

function resolveProjectDir(explicitDir) {
  if (explicitDir) return path.resolve(explicitDir);
  const cwd = process.cwd();
  if (detectRemotionEntry(cwd) || fs.existsSync(path.join(cwd, "remotion.config.ts"))) {
    return cwd;
  }
  if (fs.existsSync(DEFAULT_STUDIO_DIR)) {
    return DEFAULT_STUDIO_DIR;
  }
  return cwd;
}

function collectWatchDirs(rootDir) {
  const dirs = [];
  if (!fs.existsSync(rootDir)) return dirs;
  const walk = (dir) => {
    dirs.push(dir);
    let entries = [];
    try {
      entries = fs.readdirSync(dir, { withFileTypes: true });
    } catch {
      return;
    }
    for (const entry of entries) {
      if (entry.name.startsWith(".") || entry.name === "node_modules") continue;
      if (entry.isDirectory()) {
        walk(path.join(dir, entry.name));
      }
    }
  };
  walk(rootDir);
  return dirs;
}

/**
 * Start Native Termux dev watch server + open Clean Live Preview in APK.
 * @param {import('./client.mjs').RemotionGpuClient} client
 * @param {{
 *   projectDir?: string,
 *   entryPoint?: string,
 *   compositionId?: string,
 *   port?: number,
 *   fullscreen?: boolean,
 *   openApk?: boolean,
 *   noCache?: boolean
 * }} opts
 */
export async function executeDevPreview(client, opts = {}) {
  const projectDir = resolveProjectDir(opts.projectDir);
  const log = (msg) => process.stderr.write(`[remotion-gpu dev] ${msg}\n`);

  log(`Project: ${projectDir} (Native Node.js ${process.version}, zero proot)`);

  const built = await ensureRemotionBundle({
    projectDir,
    entryPoint: opts.entryPoint || undefined,
    forceRebuild: Boolean(opts.noCache),
    preferNative: true,
    log,
  });

  const publicDir = path.join(projectDir, "public");
  const bridge = await startBridgeServer({
    port: opts.port ?? DEFAULT_BRIDGE_PORT,
    bundleDir: built.bundleDir,
    publicDir: fs.existsSync(publicDir) ? publicDir : null,
    defaults: {
      compositionId: opts.compositionId || "",
    },
  });

  log(`Clean Live Preview Player ready -> ${bridge.previewUrl}`);

  // Auto-wake APK and open Preview tab
  if (opts.openApk !== false) {
    try {
      if (!(await client.isReachable(2500))) {
        log("Waking Remotion GPU Bridge APK...");
        await client.launchAndWait({ foreground: true, waitSec: 12 });
      }
      await client.preview({
        url: bridge.previewUrl,
        title: opts.compositionId || path.basename(projectDir),
        fullscreen: opts.fullscreen !== false,
      });
      log("Opened Clean Live Preview inside Android APK!");
    } catch (err) {
      log(`WARN: Could not auto-open APK (${err?.message || err}). Open ${bridge.previewUrl} manually in APK.`);
    }
  }

  // Watch src/ and public/ for live reloads
  const watchers = [];
  let rebuildTimer = null;
  let rebuilding = false;
  let pendingRebuild = false;

  const triggerRebuild = async (changedRel) => {
    if (rebuilding) {
      pendingRebuild = true;
      return;
    }
    rebuilding = true;
    try {
      log(`Change detected (${changedRel}) — rebuilding natively...`);
      const next = await ensureRemotionBundle({
        projectDir,
        entryPoint: opts.entryPoint || undefined,
        forceRebuild: true,
        preferNative: true,
        log,
      });
      bridge.setBundleDir(next.bundleDir);
      bridge.notifyLiveReload({ file: changedRel });
      log("Reload signal sent to APK Preview!");
    } catch (err) {
      log(`Rebuild error: ${err?.message || err}`);
    } finally {
      rebuilding = false;
      if (pendingRebuild) {
        pendingRebuild = false;
        void triggerRebuild("queued-edit");
      }
    }
  };

  const watchRoots = [path.join(projectDir, "src"), publicDir].filter((d) => fs.existsSync(d));
  for (const root of watchRoots) {
    for (const dir of collectWatchDirs(root)) {
      try {
        const w = fs.watch(dir, (eventType, filename) => {
          if (!filename || filename.startsWith(".")) return;
          const rel = path.relative(projectDir, path.join(dir, filename));
          if (rebuildTimer) clearTimeout(rebuildTimer);
          rebuildTimer = setTimeout(() => {
            void triggerRebuild(rel);
          }, 350);
        });
        watchers.push(w);
      } catch {
        // Ignore unwatcheable subdirectories
      }
    }
  }

  log(`Watching ${watchers.length} folder(s) for live reload. Press Ctrl+C to stop.`);

  await new Promise((resolve) => {
    const shutdown = async () => {
      log("Shutting down live preview server...");
      if (rebuildTimer) clearTimeout(rebuildTimer);
      for (const w of watchers) {
        try {
          w.close();
        } catch {
          // Ignore
        }
      }
      await bridge.close().catch(() => {});
      resolve();
    };
    process.once("SIGINT", shutdown);
    process.once("SIGTERM", shutdown);
  });
}
