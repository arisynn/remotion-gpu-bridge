/**
 * Spec-compliant Stdio JSON-RPC 2.0 MCP Server for Remotion GPU Bridge.
 * Zero external dependencies — supports both newline-delimited JSON-RPC (MCP 2024-11-05+)
 * and LSP-style `Content-Length` framed messages for maximum client compatibility
 * (Antigravity, Claude Code, Codex, OpenClaw).
 */

import { spawnSync } from "node:child_process";
import { PROTOCOL_VERSION } from "../../protocol/index.js";
import { RemotionGpuClient, normalizeJobStatus } from "./client.mjs";
import { executeGpuRender } from "./render.mjs";

const MCP_SERVER_INFO = Object.freeze({
  name: "remotion-gpu-bridge",
  version: "1.1.0",
});

const MCP_PROTOCOL_VERSION = "2024-11-05";

const TOOLS = [
  {
    name: "remotion_gpu_doctor",
    description:
      "Inspect the local Termux/Linux environment (Node.js, FFmpeg, Android am) and verify connection to the Remotion GPU Bridge Android APK (127.0.0.1:9797), GPU renderer, and hardware MediaCodec H.264/HEVC encoders.",
    inputSchema: {
      type: "object",
      properties: {
        host: { type: "string", description: "Loopback host (default: 127.0.0.1)" },
        port: { type: "integer", description: "APK HTTP port (default: 9797)" },
      },
      additionalProperties: false,
    },
  },
  {
    name: "remotion_gpu_launch",
    description:
      "Wake the Remotion GPU Bridge Android APK via Android deep link (remotiongpu://wake) and wait until its localhost HTTP control server responds healthy.",
    inputSchema: {
      type: "object",
      properties: {
        foreground: {
          type: "boolean",
          description: "Bring the APK UI to the foreground instead of waking silently in background",
        },
        waitSec: {
          type: "number",
          description: "Max seconds to wait for /health (default: 10)",
        },
      },
      additionalProperties: false,
    },
  },
  {
    name: "remotion_gpu_preview",
    description:
      "Auto-wake the Android APK if needed and open a live localhost URL (e.g. Remotion Studio or /render-bridge) inside the APK's clean Hardware WebView Preview tab.",
    inputSchema: {
      type: "object",
      required: ["url"],
      properties: {
        url: { type: "string", description: "Localhost preview URL (e.g. http://127.0.0.1:3000)" },
        title: { type: "string", description: "Optional preview title shown in APK header" },
        fullscreen: { type: "boolean", description: "Open in clean fullscreen mode (default: true)" },
      },
      additionalProperties: false,
    },
  },
  {
    name: "remotion_gpu_render",
    description:
      "Render a Remotion composition on the Android device's Adreno/Mali GPU and hardware MediaCodec H.264/HEVC encoder, with parallel audio extraction and lossless FFmpeg muxing.",
    inputSchema: {
      type: "object",
      required: ["compositionId", "outputFile"],
      properties: {
        compositionId: { type: "string", description: "Remotion composition ID to render" },
        outputFile: { type: "string", description: "Destination path for the final muxed .mp4 file" },
        url: { type: "string", description: "Optional already-running /render-bridge URL" },
        projectDir: { type: "string", description: "Remotion project directory (default: ~/remotion-studio or cwd)" },
        entryPoint: { type: "string", description: "Optional explicit entry file (e.g. src/index.ts)" },
        width: { type: "integer", description: "Output video width in pixels (default: 720)" },
        height: { type: "integer", description: "Output video height in pixels (default: 1280)" },
        fps: { type: "integer", description: "Frames per second (default: 60)" },
        frames: { type: "integer", description: "Total frames to render" },
        codec: { type: "string", enum: ["h264", "hevc"], description: "Hardware video codec (default: h264)" },
        bitrate: { type: "string", description: "Target bitrate in bps or suffix like 14M (default: 14M)" },
        audio: {
          type: "string",
          description: "Audio source: 'auto', 'none', or absolute path to an audio file",
        },
        capture: {
          type: "string",
          enum: ["auto", "virtual_display", "pixel_copy"],
          description: "Android frame capture backend (default: auto)",
        },
        props: {
          type: "object",
          description: "Optional JSON inputProps object passed to the Remotion composition",
        },
        noCache: { type: "boolean", description: "Force fresh Remotion bundle rebuild" },
      },
      additionalProperties: false,
    },
  },
  {
    name: "remotion_gpu_status",
    description:
      "Check current Remotion GPU Bridge state and active render job progress (frame, percentage, render FPS, ETA, outputPath).",
    inputSchema: {
      type: "object",
      properties: {
        jobId: { type: "string", description: "Optional specific job ID to inspect" },
      },
      additionalProperties: false,
    },
  },
  {
    name: "remotion_gpu_cancel",
    description:
      "Cancel the currently running GPU render job cleanly and release Android VirtualDisplay & MediaCodec resources.",
    inputSchema: {
      type: "object",
      properties: {
        jobId: { type: "string", description: "Optional specific job ID to cancel" },
      },
      additionalProperties: false,
    },
  },
];

function checkBinary(bin, args = ["--version"]) {
  const res = spawnSync(bin, args, { encoding: "utf8" });
  if (res.error) return { ok: false, version: null };
  const firstLine = (res.stdout || res.stderr || "").split(/\r?\n/)[0]?.trim() || null;
  return { ok: res.status === 0, version: firstLine };
}

export async function runDoctorCheck(client) {
  const nodeOk = Number(process.versions.node.split(".")[0]) >= 20;
  const ffmpeg = checkBinary("ffmpeg", ["-version"]);
  const am = checkBinary("which", ["am"]);
  const remotionRun = checkBinary("which", ["remotion-run"]);

  let health = null;
  let device = null;
  let apkReachable = false;
  let apkError = null;

  try {
    health = await client.health(2500);
    apkReachable = Boolean(health && health.ok !== false);
    if (apkReachable) {
      try {
        device = await client.device(4000);
      } catch {
        device = null;
      }
    }
  } catch (err) {
    apkError = err?.message || String(err);
  }

  return {
    ok: nodeOk && ffmpeg.ok && apkReachable,
    protocolVersion: PROTOCOL_VERSION,
    bridgeUrl: client.baseUrl,
    environment: {
      node: { ok: nodeOk, version: process.version },
      ffmpeg,
      am: { ok: am.ok, path: am.version },
      remotionRun: { ok: remotionRun.ok, path: remotionRun.version },
    },
    apk: {
      reachable: apkReachable,
      error: apkError,
      health,
      device,
    },
  };
}

async function handleToolCall(name, args = {}) {
  const client = new RemotionGpuClient({
    host: args.host,
    port: args.port,
  });

  switch (name) {
    case "remotion_gpu_doctor": {
      return runDoctorCheck(client);
    }
    case "remotion_gpu_launch": {
      return client.launchAndWait({
        foreground: Boolean(args.foreground),
        waitSec: args.waitSec ?? 10,
      });
    }
    case "remotion_gpu_preview": {
      if (!args.url) throw new Error("Missing required parameter: url");
      if (!(await client.isReachable(3000))) {
        await client.launchAndWait({ foreground: true, waitSec: 12 });
      }
      return client.preview({
        url: String(args.url),
        title: args.title ? String(args.title) : undefined,
        fullscreen: args.fullscreen !== undefined ? Boolean(args.fullscreen) : true,
      });
    }
    case "remotion_gpu_render": {
      if (!args.compositionId) throw new Error("Missing required parameter: compositionId");
      if (!args.outputFile) throw new Error("Missing required parameter: outputFile");
      return executeGpuRender(client, {
        compositionId: String(args.compositionId),
        outputFile: String(args.outputFile),
        url: args.url,
        projectDir: args.projectDir,
        entryPoint: args.entryPoint,
        width: args.width,
        height: args.height,
        fps: args.fps,
        frames: args.frames,
        codec: args.codec,
        bitrate: args.bitrate,
        audio: args.audio,
        capture: args.capture,
        props: args.props,
        noCache: Boolean(args.noCache),
        quiet: true,
      });
    }
    case "remotion_gpu_status": {
      const raw = await client.status(args.jobId);
      return normalizeJobStatus(raw);
    }
    case "remotion_gpu_cancel": {
      return client.cancel(args.jobId);
    }
    default:
      throw new Error(`Unknown MCP tool: ${name}`);
  }
}

/**
 * Start the Stdio JSON-RPC 2.0 MCP Server loop.
 */
export function startMcpServer() {
  let useContentLengthFraming = false;
  let buffer = Buffer.alloc(0);

  function sendMessage(obj) {
    const json = JSON.stringify(obj);
    if (useContentLengthFraming) {
      const byteLen = Buffer.byteLength(json, "utf8");
      process.stdout.write(`Content-Length: ${byteLen}\r\n\r\n${json}`);
    } else {
      process.stdout.write(`${json}\n`);
    }
  }

  function sendResult(id, result) {
    sendMessage({ jsonrpc: "2.0", id, result });
  }

  function sendError(id, code, message, data) {
    sendMessage({
      jsonrpc: "2.0",
      id,
      error: { code, message, ...(data !== undefined ? { data } : {}) },
    });
  }

  async function dispatchRequest(msg) {
    if (!msg || typeof msg !== "object") return;
    const { id, method, params } = msg;

    // Notifications (no id) require no response
    if (id === undefined || id === null) {
      return;
    }

    try {
      if (method === "initialize") {
        sendResult(id, {
          protocolVersion: params?.protocolVersion || MCP_PROTOCOL_VERSION,
          capabilities: {
            tools: { listChanged: false },
          },
          serverInfo: MCP_SERVER_INFO,
        });
        return;
      }

      if (method === "ping") {
        sendResult(id, {});
        return;
      }

      if (method === "tools/list") {
        sendResult(id, { tools: TOOLS });
        return;
      }

      if (method === "tools/call") {
        const toolName = params?.name;
        const toolArgs = params?.arguments || {};
        try {
          const data = await handleToolCall(toolName, toolArgs);
          sendResult(id, {
            content: [{ type: "text", text: JSON.stringify(data, null, 2) }],
            isError: false,
          });
        } catch (err) {
          sendResult(id, {
            content: [
              {
                type: "text",
                text: JSON.stringify(
                  { ok: false, error: err?.message || String(err) },
                  null,
                  2
                ),
              },
            ],
            isError: true,
          });
        }
        return;
      }

      sendError(id, -32601, `Method not found: ${method}`);
    } catch (err) {
      sendError(id, -32603, err?.message || "Internal MCP server error");
    }
  }

  function tryDrainBuffer() {
    while (buffer.length > 0) {
      // Detect LSP / Content-Length header framing
      const headerProbe = buffer.subarray(0, Math.min(buffer.length, 64)).toString("ascii");
      if (/^Content-Length:/i.test(headerProbe)) {
        useContentLengthFraming = true;
        const sepIdx = buffer.indexOf("\r\n\r\n");
        if (sepIdx === -1) return;
        const headerBlock = buffer.subarray(0, sepIdx).toString("ascii");
        const lenMatch = /Content-Length:\s*(\d+)/i.exec(headerBlock);
        if (!lenMatch) {
          buffer = buffer.subarray(sepIdx + 4);
          continue;
        }
        const contentLen = Number(lenMatch[1]);
        const bodyStart = sepIdx + 4;
        if (buffer.length < bodyStart + contentLen) return;
        const payload = buffer.subarray(bodyStart, bodyStart + contentLen).toString("utf8");
        buffer = buffer.subarray(bodyStart + contentLen);
        try {
          void dispatchRequest(JSON.parse(payload));
        } catch {
          sendError(null, -32700, "Parse error");
        }
        continue;
      }

      // Standard newline-delimited JSON-RPC
      const nlIdx = buffer.indexOf(0x0a);
      if (nlIdx === -1) return;
      const line = buffer.subarray(0, nlIdx).toString("utf8").trim();
      buffer = buffer.subarray(nlIdx + 1);
      if (!line) continue;
      try {
        void dispatchRequest(JSON.parse(line));
      } catch {
        sendError(null, -32700, "Parse error");
      }
    }
  }

  process.stdin.on("data", (chunk) => {
    buffer = Buffer.concat([buffer, chunk]);
    tryDrainBuffer();
  });

  process.stdin.on("end", () => {
    process.exit(0);
  });
}
