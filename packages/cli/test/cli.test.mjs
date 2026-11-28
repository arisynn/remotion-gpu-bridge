import test from "node:test";
import assert from "node:assert/strict";
import path from "node:path";
import { spawn } from "node:child_process";
import { fileURLToPath } from "node:url";
import { CAPTURE_MODES, ENDPOINTS, VIDEO_CODECS, parseBitrate } from "../../protocol/index.js";
import { normalizeJobStatus } from "../src/client.mjs";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const CLI_BIN = path.resolve(__dirname, "../bin/remotion-gpu.mjs");

test("protocol constants, endpoints, and parseBitrate", () => {
  assert.deepEqual(CAPTURE_MODES, ["auto", "virtual_display", "pixel_copy"]);
  assert.deepEqual(VIDEO_CODECS, ["h264", "hevc"]);
  assert.equal(ENDPOINTS.renderOutput("job_1"), "/render/job_1/output");
  assert.equal(ENDPOINTS.renderPublish("job_1"), "/render/job_1/publish");
  assert.equal(ENDPOINTS.renderCache("job_1"), "/render/job_1/cache");
  assert.equal(parseBitrate("14M"), 14_000_000);
  assert.equal(parseBitrate("8000k"), 8_000_000);
  assert.equal(parseBitrate(12_000_000), 12_000_000);
  assert.throws(() => parseBitrate("not-a-bitrate"));
});

test("normalizeJobStatus maps Kotlin captureBackend, elapsedSec, and publish metadata", () => {
  const norm = normalizeJobStatus({
    jobId: "job_123",
    state: "completed",
    compositionId: "HelloMograph",
    captureBackend: "virtual_display_gl",
    frame: 119,
    totalFrames: 120,
    pct: 100,
    fpsRate: 14.8,
    avgFrameMs: 67.5,
    elapsedSec: 10.21,
    etaSec: 0,
    outputPath: "Download/Remotion_Renders/HelloMograph.mp4",
    contentUri: "content://media/external/video/media/77",
    publishedToGallery: true,
    hasAudio: true,
  });

  assert.equal(norm.captureMode, "virtual_display_gl");
  assert.equal(norm.captureBackend, "virtual_display_gl");
  assert.equal(norm.elapsedSec, 10.21);
  assert.equal(norm.elapsedMs, 10210);
  assert.equal(norm.pct, 100);
  assert.equal(norm.contentUri, "content://media/external/video/media/77");
  assert.equal(norm.publishedToGallery, true);
  assert.equal(norm.hasAudio, true);
});

test("MCP stdio server responds to initialize and tools/list", async () => {
  const child = spawn(process.execPath, [CLI_BIN, "mcp"], {
    stdio: ["pipe", "pipe", "pipe"],
  });

  const responses = [];
  let stdoutBuf = "";

  const done = new Promise((resolve, reject) => {
    const timer = setTimeout(() => {
      child.kill("SIGKILL");
      reject(new Error("Timed out waiting for MCP server responses"));
    }, 5000);

    child.stdout.on("data", (chunk) => {
      stdoutBuf += chunk.toString("utf8");
      const lines = stdoutBuf.split("\n");
      stdoutBuf = lines.pop() ?? "";
      for (const line of lines) {
        if (!line.trim()) continue;
        responses.push(JSON.parse(line));
        if (responses.length >= 2) {
          clearTimeout(timer);
          child.stdin.end();
          resolve();
        }
      }
    });

    child.on("error", (err) => {
      clearTimeout(timer);
      reject(err);
    });
  });

  child.stdin.write(
    `${JSON.stringify({ jsonrpc: "2.0", id: 1, method: "initialize", params: {} })}\n`
  );
  child.stdin.write(
    `${JSON.stringify({ jsonrpc: "2.0", id: 2, method: "tools/list", params: {} })}\n`
  );

  await done;

  assert.equal(responses[0].id, 1);
  assert.equal(responses[0].result.serverInfo.name, "remotion-gpu-bridge");
  assert.equal(responses[0].result.serverInfo.version, "1.0.4");

  assert.equal(responses[1].id, 2);
  const toolNames = responses[1].result.tools.map((t) => t.name);
  assert.deepEqual(toolNames, [
    "remotion_gpu_doctor",
    "remotion_gpu_launch",
    "remotion_gpu_preview",
    "remotion_gpu_render",
    "remotion_gpu_status",
    "remotion_gpu_cancel",
  ]);
});
