# Security Policy

**Remotion GPU Bridge** is designed as an **offline-first, strictly local** developer tool with **zero telemetry**.

## Security Architecture

1. **Strict Loopback Binding (`127.0.0.1`):**
   - Both the Android companion HTTP server (`127.0.0.1:9797`) and the Termux Remotion bridge server (`127.0.0.1:3001`) bind exclusively to the IPv4 loopback interface (`127.0.0.1`).
   - Neither service listens on LAN/Wi-Fi/cellular interfaces (`0.0.0.0`).
   - Works completely offline (even in Airplane Mode).
2. **DNS Rebinding & Cross-Origin Protection:**
   - The Android HTTP server validates the incoming `Host` header (allowing only `127.0.0.1` / `localhost` on the configured port).
   - No permissive `Access-Control-Allow-Origin: *` headers are emitted, preventing arbitrary websites visited in the phone's browser from controlling the render bridge.
3. **Optional Shared Pairing Token (`X-Bridge-Token`):**
   - Users can configure an optional bearer/bridge token (`REMOTION_GPU_TOKEN` or `--token`) sent via the `X-Bridge-Token` header on mutating endpoints (`POST /preview`, `POST /render`, `POST /cancel`).
4. **Scoped Android Storage & Zero Root:**
   - Requires **no root**, **no ADB over TCP**, and **no `MediaProjection` screen-recording permission**.
   - Renders are written inside app-private storage, published cleanly to `Downloads/Remotion_Renders/` via `MediaStore`, and streamed over loopback via `GET /artifacts/:jobId`.
   - `network_security_config.xml` permits cleartext HTTP **exclusively** for `127.0.0.1` and `localhost`.
5. **Path Traversal Guard:**
   - `packages/bridge-web/server.mjs` canonicalizes and enforces strict root containment on all static bundle and `/public/*` asset requests.
6. **Zero Telemetry:**
   - The APK, bridge server, CLI, and MCP server make **zero** outbound internet requests, collect **zero** analytics, and store no cloud credentials.

## Supported Versions

| Version | Supported |
| :--- | :---: |
| `1.x` | Yes |

## Reporting a Vulnerability

Please **do not** open a public GitHub issue for security vulnerabilities.

Instead, report vulnerabilities privately via **GitHub Security Advisories** at:
https://github.com/arisynn/remotion-gpu-bridge/security/advisories/new

Include reproduction steps, affected component (`android/`, `bridge-web`, `cli`, or `mcp`), and any relevant logs. We aim to acknowledge reports within 48 hours and release a patch promptly.
