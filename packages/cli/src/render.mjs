/**
 * End-to-end Remotion GPU Bridge render pipeline:
 * 1. Auto-wake Android APK (`127.0.0.1:9797`)
 * 2. Bundle & serve `/render-bridge` locally (unless `--url` is provided)
 * 3. Extract composition audio in parallel (`--audio auto|none|<file>`)
 * 4. Trigger `POST /render` on Android GPU + monitor progress via SSE `/events` & `/status`
 * 5. Retrieve raw hardware-encoded MP4 via `GET /artifacts/:jobId` (or MediaStore path fallback)
 * 6. Mux video + audio losslessly via FFmpeg (`-c:v copy -c:a aac -movflags +faststart`) in <0.3s
 */

import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import crypto from "node:crypto";
import { spawn } from "node:child_process";
import {
  ANDROID_RENDER_OUTPUT_DIR,
  CAPTURE_MODES,
  DEFAULT_BRIDGE_PORT,
  VIDEO_CODECS,
  parseBitrate,
} from "../../protocol/index.js";
import {
  detectRemotionEntry,
  ensureRemotionBundle,
  runRemotionCommand,
  startBridgeServer,
  toProotPath,
} from "../../bridge-web/server.mjs";
import { normalizeJobStatus, sleep } from "./client.mjs";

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

function parseInputProps(rawProps) {
  if (!rawProps) return {};
  if (typeof rawProps === "object") return rawProps;
  const text = String(rawProps).trim();
  if (!text) return {};
  if (text.startsWith("@")) {
    const filePath = path.resolve(text.slice(1));
    return JSON.parse(fs.readFileSync(filePath, "utf8"));
  }
  return JSON.parse(text);
}

/**
 * Query composition metadata from Remotion if width/height/fps/frames were not all explicitly set.
 */
async function probeCompositionMeta(projectDir, compositionId, entryPoint) {
  try {
    const args = ["compositions", ...(entryPoint ? [entryPoint] : []), "--quiet"];
    const res = await runRemotionCommand(args, { projectDir });
    if (res.code !== 0) return null;

    // Parse standard Remotion `compositions` output lines like:
    // "MyComp   60   720x1280   300 (5.00s)"
    const lines = res.stdout.split(/\r?\n/);
    for (const line of lines) {
      const trimmed = line.trim();
      if (!trimmed.startsWith(compositionId)) continue;
      const m = /^(\S+)\s+(\d+(?:\.\d+)?)\s+(\d+)x(\d+)\s+(\d+)/.exec(trimmed);
      if (m && m[1] === compositionId) {
        return {
          fps: Math.round(Number(m[2])),
          width: Number(m[3]),
          height: Number(m[4]),
          durationInFrames: Number(m[5]),
        };
      }
    }
  } catch {
    // Non-fatal; caller falls back to CLI defaults
  }
  return null;
}

function runFfmpeg(args) {
  return new Promise((resolve, reject) => {
    const child = spawn("ffmpeg", args, { stdio: ["ignore", "pipe", "pipe"] });
    let stderr = "";
    child.stderr.on("data", (buf) => {
      stderr += buf.toString("utf8");
    });
    child.on("error", (err) => reject(err));
    child.on("close", (code) => {
      if (code === 0) resolve({ ok: true, stderr });
      else reject(new Error(`ffmpeg exited with code ${code}:\n${stderr.slice(-1200)}`));
    });
  });
}

function renderProgressBar(status, width = 24) {
  const pct = Math.max(0, Math.min(100, status.pct || 0));
  const filled = Math.round((pct / 100) * width);
  const bar = "█".repeat(filled) + "░".repeat(Math.max(0, width - filled));
  const displayFrame =
    status.totalFrames > 0
      ? status.state === "completed"
        ? status.totalFrames
        : Math.min(status.totalFrames, status.frame)
      : status.frame;
  const frameStr =
    status.totalFrames > 0
      ? `${displayFrame}/${status.totalFrames}`
      : `${displayFrame}`;
  const fpsStr = status.fpsRate > 0 ? `${status.fpsRate.toFixed(1)} fps` : "...";
  const etaStr =
    status.etaSec !== null && status.etaSec !== undefined && Number.isFinite(Number(status.etaSec))
      ? `ETA ${Math.max(0, Math.round(Number(status.etaSec)))}s`
      : "";
  return `[${bar}] ${pct.toFixed(1).padStart(5)}% | ${frameStr} | ${fpsStr}${etaStr ? ` | ${etaStr}` : ""}`;
}

async function extractAudioParallel({
  audioMode,
  projectDir,
  compositionId,
  entryPoint,
  inputProps,
  tempDir,
  log,
}) {
  if (!audioMode || audioMode === "none") {
    return { audioFile: null, mode: "none" };
  }

  if (audioMode !== "auto") {
    const resolved = path.resolve(audioMode);
    if (!fs.existsSync(resolved)) {
      throw new Error(`Audio file not found: ${resolved}`);
    }
    return { audioFile: resolved, mode: "file" };
  }

  // Auto audio extraction via Remotion CLI (forwarding inputProps so audio matches GPU video)
  const rawAudioPath = path.join(tempDir, "audio.aac");
  const isUnderTermuxHome = rawAudioPath.startsWith("/data/data/com.termux/files/home/");
  const outArg = isUnderTermuxHome ? toProotPath(rawAudioPath) : rawAudioPath;

  const extraPropsArgs = [];
  if (inputProps && typeof inputProps === "object" && Object.keys(inputProps).length > 0) {
    const propsFilePath = path.join(tempDir, "audio_input_props.json");
    fs.writeFileSync(propsFilePath, JSON.stringify(inputProps), "utf8");
    const propsArg = isUnderTermuxHome ? toProotPath(propsFilePath) : propsFilePath;
    extraPropsArgs.push(`--props=${propsArg}`);
  }

  log("Extracting composition audio track in parallel (--codec=aac)...");
  const args = [
    "render",
    ...(entryPoint ? [entryPoint] : []),
    compositionId,
    outArg,
    "--codec=aac",
    "--audio-codec=aac",
    ...extraPropsArgs,
    "--overwrite",
  ];

  try {
    const res = await runRemotionCommand(args, { projectDir });
    if (res.code === 0 && fs.existsSync(rawAudioPath) && fs.statSync(rawAudioPath).size > 256) {
      log(`Audio extracted (${(fs.statSync(rawAudioPath).size / 1024).toFixed(1)} KB)`);
      return { audioFile: rawAudioPath, mode: "auto" };
    }
    log("No audio track produced by composition (continuing video-only).");
    return { audioFile: null, mode: "auto-empty" };
  } catch (err) {
    log(`Audio auto-extraction skipped (${err?.message || err}); continuing video-only.`);
    return { audioFile: null, mode: "auto-skipped" };
  }
}

/**
 * Monitor an active APK render job using SSE `/events` with automatic `/status` polling fallback.
 */
async function monitorJobUntilDone(client, jobId, onProgress) {
  const abortController = new AbortController();
  let finalStatus = null;
  let lastProgress = null;
  let seenNonIdle = false;
  let idleResetCount = 0;

  const isTerminal = (st) =>
    st && (st.state === "completed" || st.state === "failed" || st.state === "cancelled");

  const handleUpdate = (raw) => {
    const norm = normalizeJobStatus(raw);
    if (jobId && norm.jobId && norm.jobId !== jobId) return;
    if (norm.state && norm.state !== "idle") {
      seenNonIdle = true;
      idleResetCount = 0;
    } else if (seenNonIdle && norm.state === "idle") {
      idleResetCount += 1;
      if (idleResetCount >= 3) {
        finalStatus = {
          ...norm,
          state: "failed",
          error: "APK render state reset to idle unexpectedly (service restarted or frozen by OS).",
        };
        abortController.abort();
        return;
      }
    }
    lastProgress = norm;
    onProgress(norm);
    if (isTerminal(norm)) {
      finalStatus = norm;
      abortController.abort();
    }
  };

  // Run SSE listener in background while also polling as a safety net for dropped streams
  const ssePromise = client
    .streamEvents({
      signal: abortController.signal,
      onEvent: ({ event, data }) => {
        if (!data || typeof data !== "object") return;
        const enriched = { ...data };
        if (event === "job.completed" && !enriched.state) enriched.state = "completed";
        if (event === "job.failed" && !enriched.state) enriched.state = "failed";
        if (event === "job.cancelled" && !enriched.state) enriched.state = "cancelled";
        handleUpdate(enriched);
      },
    })
    .catch(() => {
      // Fallback poller below will seamlessly handle progress until completion
    });

  while (!finalStatus) {
    try {
      const polled = await client.status(jobId);
      handleUpdate(polled);
      if (finalStatus) break;
    } catch {
      // Transient HTTP blip while encoder initializes; retry next tick
    }
    await sleep(600);
  }

  abortController.abort();
  await ssePromise;
  return finalStatus || lastProgress;
}

/**
 * Run the complete GPU render + optional audio mux workflow.
 *
 * @param {import('./client.mjs').RemotionGpuClient} client
 * @param {{
 *   compositionId: string,
 *   outputFile: string,
 *   url?: string,
 *   projectDir?: string,
 *   entryPoint?: string,
 *   width?: number,
 *   height?: number,
 *   fps?: number,
 *   frames?: number,
 *   codec?: string,
 *   bitrate?: string | number,
 *   audio?: string,
 *   capture?: string,
 *   props?: string | Record<string, unknown>,
 *   bridgePort?: number,
 *   noCache?: boolean,
 *   json?: boolean,
 *   quiet?: boolean,
 *   onProgress?: (status: any) => void
 * }} opts
 */
export async function executeGpuRender(client, opts) {
  const startedAt = Date.now();
  const compositionId = opts.compositionId;
  const outputFile = path.resolve(opts.outputFile);
  const codec = (opts.codec || "h264").toLowerCase();
  const captureMode = (opts.capture || "auto").toLowerCase();
  const bitrate = parseBitrate(opts.bitrate, 14_000_000);
  const audioMode = opts.audio ?? "auto";
  const inputProps = parseInputProps(opts.props);
  const isTty = Boolean(process.stderr.isTTY) && !opts.json && !opts.quiet;

  if (!VIDEO_CODECS.includes(codec)) {
    throw new Error(`Unsupported codec "${codec}". Supported: ${VIDEO_CODECS.join(", ")}`);
  }
  if (!CAPTURE_MODES.includes(captureMode)) {
    throw new Error(`Unsupported capture mode "${captureMode}". Supported: ${CAPTURE_MODES.join(", ")}`);
  }

  const log = (msg) => {
    if (opts.quiet) return;
    if (opts.json) {
      process.stdout.write(`${JSON.stringify({ type: "log", message: msg })}\n`);
    } else {
      process.stderr.write(`[remotion-gpu] ${msg}\n`);
    }
  };

  // 1. Ensure APK is awake & healthy (auto-fallback to foreground wake if OEM freezer blocks background)
  const reachable = await client.isReachable(3000);
  if (!reachable) {
    log("Android APK not reachable on loopback; waking via deep link...");
    try {
      await client.launchAndWait({ foreground: false, waitSec: 5 });
    } catch {
      log("Background wake timed out (likely OEM battery restriction); waking APK in foreground...");
      await client.launchAndWait({ foreground: true, waitSec: 12 });
    }
  }
  log(`Connected to Remotion GPU Bridge (${client.baseUrl})`);

  // Prepare temp directory inside project or home so proot can also write audio files to it
  const projectDir = resolveProjectDir(opts.projectDir);
  const tempBase = fs.existsSync(projectDir)
    ? path.join(projectDir, ".remotion-gpu-cache")
    : os.tmpdir();
  fs.mkdirSync(tempBase, { recursive: true });
  const tempDir = fs.mkdtempSync(path.join(tempBase, "job-"));

  let bridgeServer = null;
  let activeJobId = null;

  const cleanup = async () => {
    if (bridgeServer) {
      await bridgeServer.close().catch(() => {});
      bridgeServer = null;
    }
    try {
      fs.rmSync(tempDir, { recursive: true, force: true });
    } catch {
      // Ignore temp cleanup failure
    }
  };

  const onSignal = async (sig) => {
    log(`Received ${sig}; cancelling active GPU render job...`);
    if (activeJobId) {
      await client.cancel(activeJobId).catch(() => {});
    }
    await cleanup();
    process.exit(130);
  };
  process.once("SIGINT", onSignal);
  process.once("SIGTERM", onSignal);

  try {
    let width = opts.width ? Number(opts.width) : null;
    let height = opts.height ? Number(opts.height) : null;
    let fps = opts.fps ? Number(opts.fps) : null;
    let totalFrames = opts.frames ? Number(opts.frames) : null;

    let renderUrl = opts.url || null;
    let entryPoint = opts.entryPoint || null;

    // 2. Auto-bundle and start local bridge server when --url is not supplied
    if (!renderUrl) {
      if (!width || !height || !fps || !totalFrames) {
        const meta = await probeCompositionMeta(projectDir, compositionId, entryPoint);
        if (meta) {
          width = width ?? meta.width;
          height = height ?? meta.height;
          fps = fps ?? meta.fps;
          totalFrames = totalFrames ?? meta.durationInFrames;
        }
      }
      width = width || 720;
      height = height || 1280;
      fps = fps || 60;
      totalFrames = totalFrames || 120;

      const bundled = await ensureRemotionBundle({
        projectDir,
        entryPoint: entryPoint || undefined,
        forceRebuild: Boolean(opts.noCache),
        log,
      });
      entryPoint = bundled.entryPoint;

      const publicDir = path.join(projectDir, "public");
      bridgeServer = await startBridgeServer({
        port: opts.bridgePort ?? DEFAULT_BRIDGE_PORT,
        bundleDir: bundled.bundleDir,
        publicDir: fs.existsSync(publicDir) ? publicDir : null,
        defaults: {
          compositionId,
          width,
          height,
          fps,
          totalFrames,
          inputProps,
        },
      });
      renderUrl = bridgeServer.bridgeUrl;
      log(`Local bridge server ready at ${renderUrl}`);
    } else {
      width = width || 720;
      height = height || 1280;
      fps = fps || 60;
      totalFrames = totalFrames || 120;
    }

    // 3. Kick off parallel audio extraction (if enabled)
    const shouldExtractAudio =
      audioMode !== "none" &&
      (audioMode !== "auto" || !opts.url || fs.existsSync(path.join(projectDir, "package.json")));

    const audioPromise = shouldExtractAudio
      ? extractAudioParallel({
          audioMode,
          projectDir,
          compositionId,
          entryPoint,
          inputProps,
          tempDir,
          log,
        })
      : Promise.resolve({ audioFile: null, mode: "none" });

    // 4. Submit GPU render job to Android APK
    // When audio muxing is enabled (--audio auto|<file>), tell APK NOT to publish the raw mute MP4
    // to MediaStore/Gallery; CLI will publish ONLY the finalized muxed MP4 and delete APK raw cache.
    const publishRawToGallery = audioMode === "none";
    const desiredFinalName = path.basename(outputFile).endsWith(".mp4")
      ? path.basename(outputFile)
      : `${compositionId.replace(/[^a-zA-Z0-9._-]+/g, "_")}_${crypto.randomBytes(3).toString("hex")}.mp4`;

    log(
      `Submitting GPU render: ${compositionId} (${width}x${height} @ ${fps}fps, ${totalFrames} frames, ${codec.toUpperCase()} ${(
        bitrate / 1_000_000
      ).toFixed(1)} Mbps, publishRawToGallery=${publishRawToGallery})`
    );

    const accepted = await client.startRender({
      url: renderUrl,
      compositionId,
      width,
      height,
      fps,
      totalFrames,
      codec,
      bitrate,
      captureMode,
      outputFilename: desiredFinalName,
      publishToGallery: publishRawToGallery,
      inputProps,
    });

    activeJobId = accepted.jobId || accepted.id || null;
    if (!activeJobId) {
      throw new Error(`APK /render response did not return a jobId: ${JSON.stringify(accepted)}`);
    }
    log(`GPU job started: ${activeJobId}`);

    // 5. Stream progress until terminal state
    const finalStatus = await monitorJobUntilDone(client, activeJobId, (st) => {
      if (opts.onProgress) opts.onProgress(st);
      if (opts.json && !opts.quiet) {
        process.stdout.write(`${JSON.stringify({ type: "progress", ...st })}\n`);
      } else if (isTty) {
        process.stderr.write(`\r${renderProgressBar(st)}   `);
      }
    });

    if (isTty) process.stderr.write("\n");

    if (!finalStatus || finalStatus.state !== "completed") {
      throw new Error(
        `GPU render ${finalStatus?.state || "failed"}: ${
          finalStatus?.error || "Unknown APK encoder error"
        }`
      );
    }

    // 6. Retrieve raw video MP4 via HTTP artifact stream (or local Android Downloads fallback)
    const rawVideoPath = path.join(tempDir, "raw_video.mp4");
    const downloadUrl = finalStatus.downloadUrl || accepted.downloadUrl || null;
    try {
      const bytes = await client.downloadArtifact(activeJobId, rawVideoPath, downloadUrl);
      log(`Downloaded raw GPU MP4 (${(bytes / (1024 * 1024)).toFixed(2)} MB)`);
    } catch (downloadErr) {
      const candidatePaths = [
        finalStatus.outputPath,
        accepted.outputPath,
        path.join(ANDROID_RENDER_OUTPUT_DIR, desiredFinalName),
      ].filter(Boolean);

      const fallbackSrc = candidatePaths.find((p) => fs.existsSync(p));
      if (!fallbackSrc) {
        throw new Error(
          `Could not retrieve rendered MP4 via HTTP (${downloadErr.message}) or local storage.`
        );
      }
      fs.copyFileSync(fallbackSrc, rawVideoPath);
      log(`Copied raw GPU MP4 from ${fallbackSrc}`);
    }

    // 7. Await parallel audio extraction & mux via FFmpeg (<0.3s stream copy)
    const audioResult = await audioPromise;
    fs.mkdirSync(path.dirname(outputFile), { recursive: true });

    const muxStart = Date.now();
    if (audioResult.audioFile) {
      log("Muxing hardware video + audio via FFmpeg (-c:v copy -c:a aac)...");
      await runFfmpeg([
        "-y",
        "-i",
        rawVideoPath,
        "-i",
        audioResult.audioFile,
        "-map",
        "0:v:0",
        "-map",
        "1:a:0",
        "-c:v",
        "copy",
        "-c:a",
        "aac",
        "-b:a",
        "192k",
        "-af",
        "apad",
        "-movflags",
        "+faststart",
        "-shortest",
        outputFile,
      ]);
    } else {
      log("Finalizing MP4 container with faststart (-c:v copy)...");
      await runFfmpeg([
        "-y",
        "-i",
        rawVideoPath,
        "-c:v",
        "copy",
        "-movflags",
        "+faststart",
        outputFile,
      ]);
    }

    const muxMs = Date.now() - muxStart;

    // 8. Publish ONLY the final muxed MP4 into Android Gallery / APK History (no raw mute duplicates!)
    //    and purge the APK's temporary raw video-only cache file.
    let publishedInfo = null;
    if (!publishRawToGallery) {
      const normalizedOut = outputFile.startsWith("/sdcard/")
        ? `/storage/emulated/0/${outputFile.slice("/sdcard/".length)}`
        : outputFile;
      const isSharedStorage = normalizedOut.startsWith("/storage/emulated/0/");
      const isInRemotionRendersDir =
        path.resolve(path.dirname(normalizedOut)) === path.resolve(ANDROID_RENDER_OUTPUT_DIR);

      try {
        if (isSharedStorage) {
          const scanRes = await client.publishFinalFromPath(activeJobId, {
            filePath: normalizedOut,
            filename: desiredFinalName,
            hasAudio: Boolean(audioResult.audioFile),
          });
          if (scanRes?.ok && scanRes.publishedToGallery) {
            publishedInfo = scanRes;
            log(`Indexed final MP4 in Android Gallery -> ${scanRes.outputPath}`);
          } else if (scanRes?.fallbackToUpload) {
            if (isInRemotionRendersDir) {
              // Stage next to the output so the rename also works across Termux's storage mounts.
              const stageDir = fs.mkdtempSync(path.join(path.dirname(outputFile), ".remotion-gpu-"));
              const stagedUpload = path.join(stageDir, "final.mp4");
              try {
                fs.renameSync(outputFile, stagedUpload);
                publishedInfo = await client.publishFinalBinaryUpload(activeJobId, stagedUpload, {
                  filename: desiredFinalName,
                  hasAudio: Boolean(audioResult.audioFile),
                });
                if (!publishedInfo?.publishedToGallery) {
                  throw new Error("MediaStore did not publish the final MP4");
                }
                fs.unlinkSync(stagedUpload);
                log(`Published final MP4 via MediaStore -> ${publishedInfo.outputPath}`);
              } catch (uploadErr) {
                if (fs.existsSync(stagedUpload) && !fs.existsSync(outputFile)) {
                  fs.renameSync(stagedUpload, outputFile);
                }
                throw uploadErr;
              } finally {
                // If restoring failed, leave the staged copy available for recovery.
                if (!fs.existsSync(stagedUpload)) fs.rmdirSync(stageDir);
              }
            } else {
              publishedInfo = await client.publishFinalBinaryUpload(activeJobId, outputFile, {
                filename: desiredFinalName,
                hasAudio: Boolean(audioResult.audioFile),
              });
              log(`Published final MP4 to Gallery -> ${publishedInfo.outputPath}`);
            }
          }
        } else {
          // Output is inside Termux private storage; stream final muxed MP4 to APK MediaStore
          publishedInfo = await client.publishFinalBinaryUpload(activeJobId, outputFile, {
            filename: desiredFinalName,
            hasAudio: Boolean(audioResult.audioFile),
          });
          log(`Published final MP4 to Gallery -> ${publishedInfo.outputPath}`);
        }
      } catch (pubErr) {
        log(`WARN: Gallery publish skipped (${pubErr?.message || pubErr}); final file saved at ${outputFile}`);
      }
    }

    // 9. Clean up APK internal raw video cache so storage isn't wasted
    try {
      await client.deleteJobCache(activeJobId);
    } catch {
      // Non-fatal on older APKs without DELETE /render/:jobId/cache
    }

    const totalSec = Number(((Date.now() - startedAt) / 1000).toFixed(2));
    const sizeBytes = fs.existsSync(outputFile)
      ? fs.statSync(outputFile).size
      : Number(publishedInfo?.bytesWritten || 0);

    const summary = {
      ok: true,
      jobId: activeJobId,
      compositionId,
      outputFile,
      galleryPath: publishedInfo?.outputPath || finalStatus.outputPath || null,
      contentUri: publishedInfo?.contentUri || finalStatus.contentUri || null,
      publishedToGallery: Boolean(publishedInfo?.publishedToGallery || finalStatus.publishedToGallery),
      sizeBytes,
      width,
      height,
      fps,
      totalFrames,
      codec,
      bitrate,
      captureMode: finalStatus.captureMode || captureMode,
      hasAudio: Boolean(audioResult.audioFile),
      audioMode: audioResult.mode,
      muxMs,
      totalSec,
      avgFps: totalSec > 0 ? Number((totalFrames / totalSec).toFixed(2)) : null,
    };

    log(
      `Render complete -> ${outputFile} (${(sizeBytes / (1024 * 1024)).toFixed(2)} MB in ${totalSec}s, mux ${muxMs}ms)`
    );
    return summary;
  } finally {
    process.removeListener("SIGINT", onSignal);
    process.removeListener("SIGTERM", onSignal);
    await cleanup();
  }
}
