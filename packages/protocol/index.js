/**
 * Shared protocol constants & helpers for Remotion GPU Bridge.
 * @module @remotion-gpu-bridge/protocol
 */

export const DEFAULT_HOST = "127.0.0.1";
export const DEFAULT_PORT = 9797;
export const DEFAULT_BRIDGE_PORT = 3001;
export const PROTOCOL_VERSION = "1.0";

export const ANDROID_PACKAGE = "com.remotion.gpubridge";
export const ANDROID_MAIN_ACTIVITY = `${ANDROID_PACKAGE}/.ui.MainActivity`;
export const ANDROID_RENDER_OUTPUT_DIR = "/storage/emulated/0/Download/Remotion_Renders";

export const BRIDGE_TOKEN_HEADER = "X-Bridge-Token";

export const DEEP_LINKS = Object.freeze({
  wakeBackground: "remotiongpu://wake?background=1",
  wakeForeground: "remotiongpu://wake?background=0",
  preview: (url, title) => {
    const params = new URLSearchParams({ url });
    if (title) params.set("title", title);
    return `remotiongpu://preview?${params.toString()}`;
  },
});

export const ENDPOINTS = Object.freeze({
  health: "/health",
  device: "/device",
  preview: "/preview",
  render: "/render",
  status: "/status",
  events: "/events",
  cancel: "/cancel",
  job: (jobId) => `/jobs/${encodeURIComponent(jobId)}`,
  jobCancel: (jobId) => `/jobs/${encodeURIComponent(jobId)}/cancel`,
  jobPublish: (jobId) => `/jobs/${encodeURIComponent(jobId)}/publish`,
  jobCache: (jobId) => `/jobs/${encodeURIComponent(jobId)}/cache`,
  renderOutput: (jobId) => `/render/${encodeURIComponent(jobId)}/output`,
  renderPublish: (jobId) => `/render/${encodeURIComponent(jobId)}/publish`,
  renderCache: (jobId) => `/render/${encodeURIComponent(jobId)}/cache`,
  artifact: (jobId) => `/artifacts/${encodeURIComponent(jobId)}`,
});

export const CAPTURE_MODES = Object.freeze(["auto", "virtual_display", "pixel_copy"]);
export const VIDEO_CODECS = Object.freeze(["h264", "hevc"]);

export const JOB_STATES = Object.freeze({
  IDLE: "idle",
  PREPARING: "preparing",
  RENDERING: "rendering",
  FINALIZING: "finalizing",
  COMPLETED: "completed",
  FAILED: "failed",
  CANCELLED: "cancelled",
});

export const SSE_EVENTS = Object.freeze({
  JOB_STARTED: "job.started",
  JOB_PROGRESS: "job.progress",
  JOB_COMPLETED: "job.completed",
  JOB_PUBLISHED: "job.published",
  JOB_FAILED: "job.failed",
  JOB_CANCELLED: "job.cancelled",
});

/**
 * Build the strict loopback base URL for the Android companion HTTP server.
 * @param {{ host?: string, port?: number }} [opts]
 * @returns {string}
 */
export function buildBaseUrl(opts = {}) {
  const host = opts.host || process.env.REMOTION_GPU_HOST || DEFAULT_HOST;
  const port = Number(opts.port || process.env.REMOTION_GPU_PORT || DEFAULT_PORT);
  return `http://${host}:${port}`;
}

/**
 * Parse bitrate strings such as "14M", "14000k", or numeric bps into an integer bps value.
 * @param {string | number | undefined} value
 * @param {number} [fallback=14000000]
 * @returns {number}
 */
export function parseBitrate(value, fallback = 14_000_000) {
  if (value === undefined || value === null || value === "") return fallback;
  if (typeof value === "number" && Number.isFinite(value) && value > 0) {
    return Math.round(value);
  }
  const str = String(value).trim();
  const match = /^(\d+(?:\.\d+)?)\s*([kKmMgG])?(?:bps|b)?$/i.exec(str);
  if (!match) {
    throw new Error(`Invalid bitrate value: "${value}". Expected integer bps or suffix like 14M / 8000k.`);
  }
  const num = Number(match[1]);
  const unit = (match[2] || "").toLowerCase();
  const mult = unit === "g" ? 1_000_000_000 : unit === "m" ? 1_000_000 : unit === "k" ? 1_000 : 1;
  return Math.round(num * mult);
}
