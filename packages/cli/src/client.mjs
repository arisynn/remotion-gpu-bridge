/**
 * Loopback HTTP, SSE, and Android Deep-Link client for Remotion GPU Bridge (127.0.0.1:9797).
 * Zero external dependencies — uses Node 20+ native fetch and child_process.
 */

import fs from "node:fs";
import path from "node:path";
import { pipeline } from "node:stream/promises";
import { Readable } from "node:stream";
import { spawnSync } from "node:child_process";
import {
  ANDROID_MAIN_ACTIVITY,
  BRIDGE_TOKEN_HEADER,
  DEEP_LINKS,
  ENDPOINTS,
  buildBaseUrl,
} from "../../protocol/index.js";

export function sleep(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

export class BridgeHttpError extends Error {
  constructor(message, status, body) {
    super(message);
    this.name = "BridgeHttpError";
    this.status = status;
    this.body = body;
  }
}

export class RemotionGpuClient {
  /**
   * @param {{ host?: string, port?: number, token?: string, timeoutMs?: number }} [opts]
   */
  constructor(opts = {}) {
    this.baseUrl = buildBaseUrl({ host: opts.host, port: opts.port });
    this.token = opts.token || process.env.REMOTION_GPU_TOKEN || "";
    this.timeoutMs = opts.timeoutMs || 15000;
  }

  _headers(extra = {}) {
    const headers = {
      Accept: "application/json",
      ...extra,
    };
    if (this.token) {
      headers[BRIDGE_TOKEN_HEADER] = this.token;
    }
    return headers;
  }

  async _request(method, endpoint, body, timeoutMs = this.timeoutMs) {
    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), timeoutMs);

    try {
      const headers = this._headers(
        body !== undefined ? { "Content-Type": "application/json" } : {}
      );
      const res = await fetch(`${this.baseUrl}${endpoint}`, {
        method,
        headers,
        body: body !== undefined ? JSON.stringify(body) : undefined,
        signal: controller.signal,
      });

      const text = await res.text();
      let parsed = null;
      if (text) {
        try {
          parsed = JSON.parse(text);
        } catch {
          parsed = { raw: text };
        }
      }

      if (!res.ok) {
        const msg =
          parsed?.error ||
          parsed?.message ||
          `HTTP ${res.status} ${res.statusText} from ${method} ${endpoint}`;
        throw new BridgeHttpError(msg, res.status, parsed);
      }

      return parsed ?? { ok: true };
    } finally {
      clearTimeout(timer);
    }
  }

  async health(timeoutMs = 2500) {
    return this._request("GET", ENDPOINTS.health, undefined, timeoutMs);
  }

  async isReachable(timeoutMs = 1500) {
    try {
      const data = await this.health(timeoutMs);
      return Boolean(data && (data.ok !== false));
    } catch {
      return false;
    }
  }

  async device(timeoutMs = 5000) {
    return this._request("GET", ENDPOINTS.device, undefined, timeoutMs);
  }

  async status(jobId) {
    if (jobId) {
      try {
        return await this._request("GET", ENDPOINTS.job(jobId), undefined, 5000);
      } catch (err) {
        if (err instanceof BridgeHttpError && err.status === 404) {
          return this._request("GET", ENDPOINTS.status, undefined, 5000);
        }
        throw err;
      }
    }
    return this._request("GET", ENDPOINTS.status, undefined, 5000);
  }

  async preview(payload) {
    return this._request("POST", ENDPOINTS.preview, payload, 10000);
  }

  async startRender(payload) {
    return this._request("POST", ENDPOINTS.render, payload, 20000);
  }

  async cancel(jobId) {
    if (jobId) {
      try {
        return await this._request("POST", ENDPOINTS.jobCancel(jobId), {}, 10000);
      } catch (err) {
        if (err instanceof BridgeHttpError && err.status === 404) {
          return this._request("POST", ENDPOINTS.cancel, {}, 10000);
        }
        throw err;
      }
    }
    return this._request("POST", ENDPOINTS.cancel, {}, 10000);
  }

  /**
   * Download rendered MP4 via GET /artifacts/:jobId (or explicit downloadUrl path).
   * @param {string} jobId
   * @param {string} destFile
   * @param {string | null} [downloadUrl]
   */
  async downloadArtifact(jobId, destFile, downloadUrl = null) {
    const url = downloadUrl
      ? downloadUrl.startsWith("http")
        ? downloadUrl
        : `${this.baseUrl}${downloadUrl.startsWith("/") ? "" : "/"}${downloadUrl}`
      : `${this.baseUrl}${ENDPOINTS.artifact(jobId)}`;

    const res = await fetch(url, {
      method: "GET",
      headers: this._headers({ Accept: "video/mp4, application/octet-stream, */*" }),
    });

    if (!res.ok || !res.body) {
      throw new BridgeHttpError(
        `Artifact download failed: HTTP ${res.status} from ${url}`,
        res.status,
        null
      );
    }

    fs.mkdirSync(path.dirname(path.resolve(destFile)), { recursive: true });
    const outStream = fs.createWriteStream(destFile);
    await pipeline(Readable.fromWeb(res.body), outStream);

    const stat = fs.statSync(destFile);
    if (stat.size === 0) {
      throw new Error(`Downloaded artifact is empty (0 bytes): ${destFile}`);
    }
    return stat.size;
  }

  /**
   * Ask the Android APK to index an already-written final MP4 on shared storage
   * (`/storage/emulated/0/...`) via MediaScanner without duplicating the file.
   * @param {string} jobId
   * @param {{ filePath: string, filename?: string, hasAudio?: boolean }} payload
   */
  async publishFinalFromPath(jobId, payload) {
    return this._request("POST", ENDPOINTS.renderPublish(jobId), payload, 15000);
  }

  /**
   * Stream-upload a finalized (muxed) MP4 binary to the Android APK so the APK publishes it
   * into `Download/Remotion_Renders/` via MediaStore and updates Gallery + APK UI history.
   * @param {string} jobId
   * @param {string} localFilePath
   * @param {{ filename?: string, hasAudio?: boolean }} [opts]
   */
  async publishFinalBinaryUpload(jobId, localFilePath, opts = {}) {
    const stat = fs.statSync(localFilePath);
    if (stat.size === 0) {
      throw new Error(`Cannot publish empty MP4 file: ${localFilePath}`);
    }
    const filename = opts.filename || path.basename(localFilePath);
    const hasAudio = opts.hasAudio !== undefined ? Boolean(opts.hasAudio) : true;
    const qs = new URLSearchParams({
      filename,
      hasAudio: hasAudio ? "1" : "0",
    }).toString();

    const url = `${this.baseUrl}${ENDPOINTS.renderPublish(jobId)}?${qs}`;
    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), 120000);
    try {
      const stream = Readable.toWeb(fs.createReadStream(localFilePath));
      const res = await fetch(url, {
        method: "POST",
        headers: this._headers({
          "Content-Type": "video/mp4",
          "Content-Length": String(stat.size),
        }),
        body: stream,
        duplex: "half",
        signal: controller.signal,
      });

      const text = await res.text();
      let parsed = null;
      if (text) {
        try {
          parsed = JSON.parse(text);
        } catch {
          parsed = { raw: text };
        }
      }
      if (!res.ok) {
        throw new BridgeHttpError(
          parsed?.error || `Binary publish failed: HTTP ${res.status}`,
          res.status,
          parsed
        );
      }
      return parsed ?? { ok: true };
    } finally {
      clearTimeout(timer);
    }
  }

  /**
   * Delete raw video-only staged cache file(s) for `jobId` on the Android APK.
   * @param {string} jobId
   */
  async deleteJobCache(jobId) {
    return this._request("DELETE", ENDPOINTS.renderCache(jobId), undefined, 10000);
  }

  /**
   * Subscribe to Server-Sent Events at GET /events.
   * Calls onEvent({ event, data, raw }) for each message until aborted or closed.
   * @param {{ signal?: AbortSignal, onEvent: (ev: { event: string, data: any, raw: string }) => void }} opts
   */
  async streamEvents({ signal, onEvent }) {
    const res = await fetch(`${this.baseUrl}${ENDPOINTS.events}`, {
      method: "GET",
      headers: this._headers({ Accept: "text/event-stream" }),
      signal,
    });

    if (!res.ok || !res.body) {
      throw new BridgeHttpError(
        `SSE stream failed: HTTP ${res.status}`,
        res.status,
        null
      );
    }

    const decoder = new TextDecoder();
    let buffer = "";
    let eventName = "message";
    let dataLines = [];

    const flushEvent = () => {
      if (dataLines.length === 0) return;
      const raw = dataLines.join("\n");
      let parsed = raw;
      try {
        parsed = JSON.parse(raw);
      } catch {
        // Keep string payload
      }
      onEvent({ event: eventName || "message", data: parsed, raw });
      eventName = "message";
      dataLines = [];
    };

    const reader = res.body.getReader();
    try {
      while (true) {
        const { done, value } = await reader.read();
        if (done) break;
        buffer += decoder.decode(value, { stream: true });
        const lines = buffer.split(/\r?\n/);
        buffer = lines.pop() ?? "";

        for (const line of lines) {
          if (line === "") {
            flushEvent();
          } else if (line.startsWith(":")) {
            // SSE heartbeat comment
          } else if (line.startsWith("event:")) {
            eventName = line.slice(6).trim();
          } else if (line.startsWith("data:")) {
            dataLines.push(line.slice(5).trimStart());
          }
        }
      }
      flushEvent();
    } finally {
      try {
        reader.releaseLock();
      } catch {
        // Ignore
      }
    }
  }

  /**
   * Wake the Android APK via `am start` deep link and wait until /health responds.
   * @param {{ foreground?: boolean, waitSec?: number, deepLink?: string }} [opts]
   */
  async launchAndWait(opts = {}) {
    const foreground = Boolean(opts.foreground);
    const waitSec = Number(opts.waitSec ?? 10);
    const uri =
      opts.deepLink ||
      (foreground ? DEEP_LINKS.wakeForeground : DEEP_LINKS.wakeBackground);

    // If already running and background wake requested, return immediately
    if (!foreground && !opts.deepLink) {
      try {
        const existing = await this.health(1500);
        if (existing && existing.ok !== false) {
          return { alreadyRunning: true, launched: false, health: existing };
        }
      } catch {
        // Not running yet; proceed with am start
      }
    }

    const amCheck = spawnSync("which", ["am"], { encoding: "utf8" });
    if (amCheck.status !== 0) {
      throw new Error(
        "Android `am` binary not found in PATH. Open the Remotion GPU Bridge APK manually on your phone."
      );
    }

    // Attempt explicit component first, then fallback to generic ACTION_VIEW intent
    let launchRes = spawnSync(
      "am",
      ["start", "-a", "android.intent.action.VIEW", "-d", uri, ANDROID_MAIN_ACTIVITY],
      { encoding: "utf8" }
    );

    if (launchRes.status !== 0) {
      launchRes = spawnSync(
        "am",
        ["start", "-a", "android.intent.action.VIEW", "-d", uri],
        { encoding: "utf8" }
      );
    }

    if (launchRes.status !== 0) {
      throw new Error(
        `Failed to wake Remotion GPU Bridge APK via \`am start\`: ${
          (launchRes.stderr || launchRes.stdout || "").trim()
        }`
      );
    }

    const deadline = Date.now() + Math.max(1, waitSec) * 1000;
    while (Date.now() < deadline) {
      try {
        const health = await this.health(1500);
        if (health && health.ok !== false) {
          return { alreadyRunning: false, launched: true, health };
        }
      } catch {
        // Keep waiting
      }
      await sleep(350);
    }

    throw new Error(
      `Remotion GPU Bridge APK did not respond on ${this.baseUrl}/health within ${waitSec}s. ` +
        "Make sure the APK is installed and Foreground Service notifications are permitted."
    );
  }
}

/**
 * Normalize status fields defensively across protocol versions.
 */
export function normalizeJobStatus(raw) {
  if (!raw || typeof raw !== "object") {
    return { state: "idle", frame: 0, totalFrames: 0, pct: 0 };
  }
  const job = raw.job && typeof raw.job === "object" ? { ...raw, ...raw.job } : raw;
  const frame = Number(job.frame ?? job.currentFrame ?? 0);
  const totalFrames = Number(job.totalFrames ?? job.frames ?? 0);
  const pct =
    job.pct !== undefined && job.pct !== null
      ? Number(job.pct)
      : totalFrames > 0
        ? Math.min(100, (frame / totalFrames) * 100)
        : 0;
  const elapsedSec =
    job.elapsedSec !== undefined && job.elapsedSec !== null
      ? Number(job.elapsedSec)
      : job.elapsedMs !== undefined && job.elapsedMs !== null
        ? Number(job.elapsedMs) / 1000
        : 0;
  const elapsedMs =
    job.elapsedMs !== undefined && job.elapsedMs !== null
      ? Number(job.elapsedMs)
      : Math.round(elapsedSec * 1000);
  const captureBackend = job.captureBackend ?? job.captureMode ?? null;
  return {
    jobId: job.jobId ?? job.id ?? null,
    state: String(job.state ?? job.status ?? "idle").toLowerCase(),
    compositionId: job.compositionId ?? null,
    captureMode: captureBackend,
    captureBackend,
    codec: job.codec ?? null,
    width: job.width ?? null,
    height: job.height ?? null,
    fps: job.fps ?? null,
    frame,
    totalFrames,
    pct,
    fpsRate: Number(job.fpsRate ?? job.renderFps ?? 0),
    avgFrameMs: Number(job.avgFrameMs ?? 0),
    elapsedSec,
    elapsedMs,
    etaSec: job.etaSec ?? job.etaSeconds ?? null,
    outputPath: job.outputPath ?? null,
    contentUri: job.contentUri ?? null,
    downloadUrl: job.downloadUrl ?? null,
    publishedToGallery: Boolean(job.publishedToGallery),
    finalVideoReady: Boolean(job.finalVideoReady ?? job.publishedToGallery),
    hasAudio: Boolean(job.hasAudio),
    error: job.error ?? null,
  };
}
