# Contributing to Remotion GPU Bridge

Thank you for your interest in contributing to **Remotion GPU Bridge**! Every bug report, device benchmark, Android OEM compatibility fix, and CLI/bridge improvement helps the Remotion + Termux community render faster on mobile hardware.

## Repository Layout

```text
remotion-gpu-bridge/
├── android/               # Kotlin Android app (Gradle 8.10, API 26-35)
├── packages/
│   ├── protocol/          # Shared constants & TypeScript protocol interfaces
│   ├── bridge-web/        # Browser frame-sync client & Node 20 bridge server
│   └── cli/               # Zero-dependency Termux CLI & Stdio MCP server
├── skills/remotion-gpu/   # Drop-in AI Agent skill (Antigravity/Claude/Codex/OpenClaw)
└── .github/workflows/     # Automated Cloud APK & Node CI pipelines
```

## Design Principles

1. **Zero-Dependency JS Packages:** `packages/protocol`, `packages/bridge-web`, and `packages/cli` intentionally use only Node.js 20+ built-in APIs (`fetch`, `http`, `child_process`, `fs`, `path`, `crypto`) so `remotion-gpu` installs and runs instantly on Termux without native addon compilation or `npm install` bloat.
2. **Strict Localhost Security:** Never expose `LocalHttpServer` (`127.0.0.1:9797`) or the local bridge server (`127.0.0.1:3001`) on `0.0.0.0` by default, never add `Access-Control-Allow-Origin: *`, and never add telemetry or external analytics.
3. **Deterministic Frame Fidelity:** All frame timestamps must use exact integer math (`frame * 1_000_000_000L / fps`) with BT.709 color signaling so hardware renders match Remotion's Chrome output.

## Local Verification

Before opening a pull request:

```bash
# Verify Node ESM syntax across all packages
npm run check

# Verify CLI help & diagnostics
node packages/cli/bin/remotion-gpu.mjs --help
node packages/cli/bin/remotion-gpu.mjs doctor --json
```

For Android changes under `android/`, push to your fork and verify the GitHub Actions workflow (`build-apk.yml`) passes lint, unit tests, and APK assembly cleanly.

## Reporting Device Benchmarks & OEM Quirks

When reporting an Android device issue or sharing a benchmark, please include the output of:

```bash
remotion-gpu doctor --json
```

Along with your device model, Android / ROM version (e.g. HyperOS, OneUI, ColorOS, PixelOS), composition resolution/FPS, and whether `virtual_display` or `pixel_copy` fallback was used.

## License

By contributing, you agree that your contributions will be licensed under the [MIT License](./LICENSE).
