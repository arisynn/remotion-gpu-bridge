import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { runInNewContext } from "node:vm";
import { startBridgeServer } from "../server.mjs";

test("bridge-web serves /render-bridge with native Remotion globals and blocks path traversal", async () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), "remotion-gpu-bridge-test-"));
  fs.writeFileSync(
    path.join(tmpDir, "index.html"),
    '<!DOCTYPE html><html><body><div id="video-container"></div><script>window.remotion_staticFiles = [{"name":"logo.png","src":"/public/logo.png"}];</script><script src="./bundle.js"></script></body></html>',
    "utf8"
  );
  fs.writeFileSync(path.join(tmpDir, "bundle.js"), "console.log('mock bundle');", "utf8");

  const started = await startBridgeServer({
    port: 0,
    bundleDir: tmpDir,
    defaults: {
      compositionId: "HelloMograph",
      width: 720,
      height: 1280,
      fps: 60,
      totalFrames: 120,
      inputProps: { title: "Test", count: 3 },
    },
  });

  try {
    // 1. Health endpoint
    const healthRes = await fetch(`${started.url}/__gpu_bridge/health`);
    assert.equal(healthRes.status, 200);
    const health = await healthRes.json();
    assert.equal(health.ok, true);
    assert.equal(health.mode, "bundle");

    // 2. Render bridge HTML bootstrap globals
    const htmlRes = await fetch(started.bridgeUrl);
    assert.equal(htmlRes.status, 200);
    const html = await htmlRes.text();
    assert.match(html, /window\.process\.env\.NODE_ENV = "production"/);
    assert.match(html, /window\.remotion_puppeteerTimeout = 30000/);
    assert.match(html, /window\.remotion_inputProps = "\{\\"title\\":\\"Test\\",\\"count\\":3\}"/);
    assert.match(html, /\/__gpu_bridge\/bridge-client\.js/);

    // 3. Bridge client script served & includes timeout failure guard
    const clientRes = await fetch(`${started.url}/__gpu_bridge/bridge-client.js`);
    assert.equal(clientRes.status, 200);
    const clientJs = await clientRes.text();
    assert.match(clientJs, /onFrameError/);
    assert.match(clientJs, /remotion_setMediaEnabled/);

    // 4. Clean Preview Player page served with live-reload SSE hook & valid inline JS
    const previewRes = await fetch(started.previewUrl);
    assert.equal(previewRes.status, 200);
    const previewHtml = await previewRes.text();
    assert.match(previewHtml, /EventSource\("\/__gpu_bridge\/live-events"\)/);
    assert.match(previewHtml, /stage-scaler/);
    const inlineScripts = [...previewHtml.matchAll(/<script>([\s\S]*?)<\/script>/g)];
    assert.ok(inlineScripts.length >= 2, "Expected bootstrap and player inline scripts");
    for (const m of inlineScripts) {
      assert.doesNotThrow(() => new Function(m[1]), "Inline script in /preview-player must parse cleanly");
    }

    // 5. Directory traversal blocked
    const travRes = await fetch(`${started.url}/..%2f..%2fetc%2fpasswd`);
    assert.equal(travRes.status, 404);
  } finally {
    await started.close();
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});

test("preview preserves all composition names captured in evaluation mode", async () => {
  const names = ["Portrait", "Landscape", "BeatGrid"];
  let mode;
  const transitions = [];
  const ready = [];
  const window = {
    location: new URL("http://127.0.0.1:3001/render-bridge?mode=preview&comp=Landscape"),
    __REMOTION_GPU_BRIDGE_CONFIG__: { mode: "preview", compositionId: "Landscape" },
    remotion_setFrame() {},
    remotion_staticFiles: [{ src: "/public/beat.mp3" }],
    remotion_getCompositionNames: () => (mode === "evaluation" ? names : ["Landscape"]),
    remotion_calculateComposition: async id => {
      assert.equal(mode, "evaluation");
      assert.equal(id, "Landscape");
      return { width: 1280, height: 720, fps: 30, durationInFrames: 45 };
    },
    remotion_setBundleMode: next => {
      mode = next.type;
      transitions.push(mode);
      if (mode === "composition") window.remotion_setFrame = () => {};
    },
    dispatchEvent() {},
    addEventListener() {},
    AndroidGpuBridge: { onBridgeReady: json => ready.push(JSON.parse(json)) },
  };
  const attrs = new Map();
  const document = {
    readyState: "loading",
    documentElement: { style: {}, getAttribute: () => null },
    body: { style: {} },
    getElementById: () => null,
    querySelector: selector => selector === 'meta[name="viewport"]'
      ? { setAttribute: (name, value) => attrs.set(name, value) }
      : null,
  };
  const source = fs.readFileSync(new URL("../bridge-client.js", import.meta.url), "utf8");
  runInNewContext(source, {
    window, document, performance, URL, CustomEvent, setTimeout, clearTimeout, console,
    requestAnimationFrame: callback => setImmediate(callback),
  });

  const bridge = window.__REMOTION_GPU_BRIDGE__;
  const first = bridge.init({ mode: "preview", compositionId: "Landscape" });
  assert.equal(bridge.init({ mode: "preview", compositionId: "Portrait" }), first);
  const meta = await first;

  assert.deepEqual(transitions, ["evaluation", "composition"]);
  assert.deepEqual([...meta.compositions], names);
  assert.deepEqual([...bridge.getState().compositions], names);
  assert.deepEqual(ready[0].compositions, names);
  assert.equal(meta.compositionId, "Landscape");
  assert.deepEqual([meta.width, meta.height, meta.fps, meta.totalFrames], [1280, 720, 30, 45]);
  assert.match(attrs.get("content"), /^width=1280,/);
  assert.equal(meta.audioUrl, null, "unused bundled audio belongs to a different composition");
});
