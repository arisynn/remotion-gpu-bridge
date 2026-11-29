#!/usr/bin/env node
/**
 * remotion-gpu — Zero-Dependency Termux/Linux CLI & MCP Server for Remotion GPU Bridge
 * Created by Karisyono (@kryn.yon) · MIT License
 */

import { DEFAULT_HOST, DEFAULT_PORT, PROTOCOL_VERSION } from "../../protocol/index.js";
import { RemotionGpuClient, normalizeJobStatus, sleep } from "../src/client.mjs";
import { executeDevPreview } from "../src/dev.mjs";
import { executeGpuRender } from "../src/render.mjs";
import { runDoctorCheck, startMcpServer } from "../src/mcp.mjs";

const VERSION = "1.3.0";

function printHelp() {
  console.log(`remotion-gpu v${VERSION} — Hardware Android GPU Render & Live Preview CLI for Remotion
Protocol v${PROTOCOL_VERSION} · Loopback ${DEFAULT_HOST}:${DEFAULT_PORT} · MIT License · by Karisyono (@kryn.yon)

USAGE:
  remotion-gpu <command> [options]

COMMANDS:
  doctor [--json]
      Check Node.js, FFmpeg, Android am, APK /health, GPU renderer & hardware MediaCodec encoders.

  launch [--foreground] [--wait <sec>] [--json]
      Wake the Remotion GPU Bridge Android APK via deep link and wait until /health responds.

  dev [--project <dir>] [--comp <id>] [--port 3001] [--no-fullscreen] [--no-open]
      Native Termux Node.js live-watch preview server (zero proot!). Auto-bundles natively,
      opens the glitch-free Clean Preview Player in APK, and live-reloads on every file edit.

  preview <url> [--title <text>] [--fullscreen] [--no-fullscreen] [--json]
      Auto-wake the APK if needed and open <url> inside its clean Hardware WebView Preview tab.

  render <comp> <out.mp4> [options]
      Bundle/serve /render-bridge, extract audio in parallel, render frames on Android GPU,
      download MP4, and mux audio via FFmpeg (-c:v copy -c:a aac).

      Render options:
        --url <bridgeUrl>         Use an existing /render-bridge URL (skip auto-bundle)
        --project <dir>           Remotion project directory (default: cwd or ~/remotion-studio)
        --entry <file>            Explicit Remotion entry point (default: auto-detect src/index.ts)
        --width <px>              Output width (default: composition width or 720)
        --height <px>             Output height (default: composition height or 1280)
        --fps <n>                 Frames per second (default: composition fps or 60)
        --frames <n>              Total frames to render (default: composition duration or 120)
        --codec <h264|hevc>       Hardware MediaCodec encoder (default: h264)
        --bitrate <bps|14M>       Target video bitrate (default: 14000000)
        --audio <auto|none|file>  Audio mode: auto-extract, none, or local audio file (default: auto)
        --capture <mode>          Capture backend: auto | virtual_display | pixel_copy
        --props <json|@file>      JSON inputProps string or @path/to/props.json
        --bridge-port <port>      Local bridge server port (default: 3001)
        --no-cache                Force fresh Remotion bundle rebuild
        --json                    Emit NDJSON progress and summary

  status [--job <id>] [--watch] [--json]
      Show current APK state and active render job progress (optionally live-streaming with --watch).

  cancel [--job <id>] [--json]
      Cancel the active GPU render job cleanly.

  mcp
      Run the Stdio JSON-RPC 2.0 MCP Server for Antigravity, Claude Code, Codex, and OpenClaw.

GLOBAL OPTIONS:
  --host <ip>       Loopback host (default: $REMOTION_GPU_HOST or ${DEFAULT_HOST})
  --port <port>     APK HTTP port (default: $REMOTION_GPU_PORT or ${DEFAULT_PORT})
  --token <secret>  Optional X-Bridge-Token (default: $REMOTION_GPU_TOKEN)
  -h, --help        Show this help message
  -v, --version     Show CLI version
`);
}

function parseArgs(argv) {
  const positionals = [];
  const flags = {};

  for (let i = 0; i < argv.length; i += 1) {
    const arg = argv[i];
    if (arg === "--") {
      positionals.push(...argv.slice(i + 1));
      break;
    }
    if (arg.startsWith("--")) {
      const eqIdx = arg.indexOf("=");
      if (eqIdx !== -1) {
        const key = arg.slice(2, eqIdx);
        flags[key] = arg.slice(eqIdx + 1);
      } else {
        const key = arg.slice(2);
        const booleanFlags = new Set([
          "help",
          "version",
          "json",
          "foreground",
          "fullscreen",
          "no-fullscreen",
          "no-open",
          "watch",
          "no-cache",
          "quiet",
        ]);
        if (booleanFlags.has(key)) {
          flags[key] = true;
        } else if (i + 1 < argv.length && !argv[i + 1].startsWith("--")) {
          flags[key] = argv[++i];
        } else {
          flags[key] = true;
        }
      }
    } else if (arg === "-h") {
      flags.help = true;
    } else if (arg === "-v") {
      flags.version = true;
    } else {
      positionals.push(arg);
    }
  }

  return { positionals, flags };
}

function formatBytes(bytes) {
  if (!Number.isFinite(Number(bytes))) return "unknown";
  const gb = Number(bytes) / (1024 ** 3);
  if (gb >= 1) return `${gb.toFixed(2)} GB`;
  return `${(Number(bytes) / (1024 ** 2)).toFixed(1)} MB`;
}

function printDoctorHuman(report) {
  const icon = (ok) => (ok ? "[OK]" : "[FAIL]");
  console.log(`Remotion GPU Bridge Doctor (protocol v${report.protocolVersion})`);
  console.log(`Target APK: ${report.bridgeUrl}`);
  console.log("");
  console.log(`  ${icon(report.environment.node.ok)} Node.js        ${report.environment.node.version}`);
  console.log(
    `  ${icon(report.environment.ffmpeg.ok)} FFmpeg         ${
      report.environment.ffmpeg.version || "not found (pkg install ffmpeg)"
    }`
  );
  console.log(
    `  ${icon(report.environment.am.ok)} Android am     ${
      report.environment.am.path || "not found (non-Android host)"
    }`
  );
  console.log(
    `  ${report.environment.remotionRun.ok ? "[OK]" : "[INFO]"} remotion-run   ${
      report.environment.remotionRun.path || "not installed (will use npx remotion)"
    }`
  );
  console.log(
    `  ${icon(report.apk.reachable)} Android APK    ${
      report.apk.reachable
        ? `ONLINE (state=${report.apk.health?.state || "idle"}, protocol=${
            report.apk.health?.protocolVersion || PROTOCOL_VERSION
          })`
        : `OFFLINE (${report.apk.error || "unreachable"})`
    }`
  );

  if (report.apk.device) {
    const d = report.apk.device;
    console.log("");
    console.log("Hardware Acceleration Capabilities:");
    if (d.model || d.manufacturer) {
      const api = d.androidApi ?? d.sdkInt ?? "?";
      console.log(
        `  Device         : ${[d.manufacturer, d.model].filter(Boolean).join(" ")} (Android API ${api}${
          d.abi ? ` · ${d.abi}` : ""
        })`
      );
    }
    if (d.gpuRenderer || d.gpuVendor) {
      console.log(`  GPU            : ${[d.gpuVendor, d.gpuRenderer].filter(Boolean).join(" — ")}`);
    }
    const wv = d.webviewVersion || d.webViewVersion;
    if (wv) console.log(`  WebView        : ${wv}`);
    if (d.h264Encoder) console.log(`  H.264 Encoder  : ${d.h264Encoder}`);
    if (d.hevcEncoder) console.log(`  HEVC Encoder   : ${d.hevcEncoder}`);
    if (Array.isArray(d.encoders) && d.encoders.length > 0 && !d.h264Encoder && !d.hevcEncoder) {
      const hwNames = d.encoders
        .filter((e) => e.hardwareAccelerated)
        .map((e) => `${e.name} (${e.codec || e.mime || e.mimeType})`)
        .join(", ");
      if (hwNames) console.log(`  HW Encoders    : ${hwNames}`);
    }
    const freeBytes = d.freeBytes ?? d.freeStorageBytes;
    if (freeBytes) console.log(`  Free Storage   : ${formatBytes(freeBytes)}`);
  } else if (!report.apk.reachable) {
    console.log("");
    console.log("Tip: Run `remotion-gpu launch` to wake the Remotion GPU Bridge APK automatically.");
  }
}

async function cmdDoctor(client, flags) {
  const report = await runDoctorCheck(client);
  if (flags.json) {
    console.log(JSON.stringify(report, null, 2));
  } else {
    printDoctorHuman(report);
  }
  process.exitCode = report.ok ? 0 : 1;
}

async function cmdLaunch(client, flags) {
  const foreground = Boolean(flags.foreground);
  const waitSec = flags.wait ? Number(flags.wait) : 10;
  const result = await client.launchAndWait({ foreground, waitSec });
  if (flags.json) {
    console.log(JSON.stringify({ ok: true, ...result }, null, 2));
  } else if (result.alreadyRunning) {
    console.log(`[OK] Remotion GPU Bridge APK is already running at ${client.baseUrl}`);
  } else {
    console.log(`[OK] Remotion GPU Bridge APK launched and ready at ${client.baseUrl}`);
  }
}

async function cmdPreview(client, positionals, flags) {
  const url = positionals[0];
  if (!url) {
    throw new Error("Usage: remotion-gpu preview <url> [--title <text>] [--fullscreen]");
  }
  const fullscreen = flags["no-fullscreen"] ? false : true;
  const title = flags.title ? String(flags.title) : undefined;

  if (!(await client.isReachable(3000))) {
    await client.launchAndWait({ foreground: true, waitSec: 12 });
  }

  const res = await client.preview({ url, title, fullscreen });
  if (flags.json) {
    console.log(JSON.stringify(res, null, 2));
  } else {
    console.log(`[OK] Live preview opened in APK: ${url}${title ? ` (${title})` : ""}`);
  }
}

async function cmdRender(client, positionals, flags) {
  const compositionId = positionals[0];
  const outputFile = positionals[1];
  if (!compositionId || !outputFile) {
    throw new Error(
      "Usage: remotion-gpu render <compositionId> <out.mp4> [--url <bridgeUrl>] [--project <dir>] [--width 720] [--height 1280] [--fps 60] [--frames 120] [--codec h264|hevc] [--bitrate 14000000] [--audio auto|none|<file>] [--capture auto|virtual_display|pixel_copy]"
    );
  }

  const summary = await executeGpuRender(client, {
    compositionId,
    outputFile,
    url: flags.url,
    projectDir: flags.project,
    entryPoint: flags.entry,
    width: flags.width ? Number(flags.width) : undefined,
    height: flags.height ? Number(flags.height) : undefined,
    fps: flags.fps ? Number(flags.fps) : undefined,
    frames: flags.frames ? Number(flags.frames) : undefined,
    codec: flags.codec,
    bitrate: flags.bitrate,
    audio: flags.audio,
    capture: flags.capture,
    props: flags.props,
    bridgePort: flags["bridge-port"] ? Number(flags["bridge-port"]) : undefined,
    noCache: Boolean(flags["no-cache"]),
    json: Boolean(flags.json),
    quiet: Boolean(flags.quiet),
  });

  if (flags.json) {
    console.log(JSON.stringify({ type: "summary", ...summary }));
  }
}

async function cmdStatus(client, flags) {
  const printOne = (st) => {
    if (flags.json) {
      console.log(JSON.stringify(st));
    } else {
      const frameInfo =
        st.totalFrames > 0 ? `frame ${st.frame}/${st.totalFrames} (${st.pct.toFixed(1)}%)` : `frame ${st.frame}`;
      console.log(
        `state=${st.state} jobId=${st.jobId || "-"} ${frameInfo} fps=${st.fpsRate.toFixed(1)}${
          st.etaSec !== null && st.etaSec !== undefined ? ` eta=${Math.round(Number(st.etaSec))}s` : ""
        }${st.error ? ` error="${st.error}"` : ""}`
      );
    }
  };

  const initial = normalizeJobStatus(await client.status(flags.job));
  printOne(initial);

  if (!flags.watch) return;

  const controller = new AbortController();
  process.once("SIGINT", () => {
    controller.abort();
    process.exit(0);
  });

  try {
    await client.streamEvents({
      signal: controller.signal,
      onEvent: ({ data }) => {
        if (data && typeof data === "object") {
          printOne(normalizeJobStatus(data));
        }
      },
    });
  } catch {
    // Fallback polling loop if SSE is unavailable
    while (!controller.signal.aborted) {
      await sleep(750);
      try {
        printOne(normalizeJobStatus(await client.status(flags.job)));
      } catch {
        // Keep watching
      }
    }
  }
}

async function cmdCancel(client, flags) {
  const res = await client.cancel(flags.job);
  if (flags.json) {
    console.log(JSON.stringify(res, null, 2));
  } else {
    console.log(`[OK] Render job cancel requested${flags.job ? ` (${flags.job})` : ""}.`);
  }
}

async function main() {
  const { positionals, flags } = parseArgs(process.argv.slice(2));
  const command = positionals[0];

  if (flags.version && !command) {
    console.log(`remotion-gpu v${VERSION}`);
    return;
  }

  if (!command || flags.help || command === "help") {
    printHelp();
    return;
  }

  if (command === "mcp") {
    startMcpServer();
    return;
  }

  const client = new RemotionGpuClient({
    host: flags.host,
    port: flags.port ? Number(flags.port) : undefined,
    token: flags.token,
  });

  switch (command) {
    case "doctor":
      await cmdDoctor(client, flags);
      break;
    case "launch":
      await cmdLaunch(client, flags);
      break;
    case "dev":
      await executeDevPreview(client, {
        projectDir: flags.project,
        entryPoint: flags.entry,
        compositionId: flags.comp || positionals[1],
        port: flags.port ? Number(flags.port) : undefined,
        fullscreen: flags["no-fullscreen"] ? false : true,
        openApk: flags["no-open"] ? false : true,
        noCache: Boolean(flags["no-cache"]),
      });
      break;
    case "preview":
      await cmdPreview(client, positionals.slice(1), flags);
      break;
    case "render":
      await cmdRender(client, positionals.slice(1), flags);
      break;
    case "status":
      await cmdStatus(client, flags);
      break;
    case "cancel":
      await cmdCancel(client, flags);
      break;
    default:
      throw new Error(`Unknown command: "${command}". Run \`remotion-gpu --help\` for usage.`);
  }
}

main().catch((err) => {
  const isJson = process.argv.includes("--json");
  if (isJson) {
    console.error(JSON.stringify({ ok: false, error: err?.message || String(err) }));
  } else {
    console.error(`[remotion-gpu] Error: ${err?.message || err}`);
  }
  process.exit(1);
});
