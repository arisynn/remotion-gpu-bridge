#!/usr/bin/env bash
# Official Installer for the `remotion-gpu` AI Agent Skill & Termux CLI
# Repository: https://github.com/arisynn/remotion-gpu-bridge
# Author: Karisyono (@kryn.yon) · MIT License
set -euo pipefail

REPO_URL="${REMOTION_GPU_REPO_URL:-https://github.com/arisynn/remotion-gpu-bridge.git}"
INSTALL_DIR="${REMOTION_GPU_HOME:-$HOME/remotion-gpu-bridge}"
TARGETS=()
INSTALL_CLI=1

usage() {
  cat <<'EOF'
Install the official `remotion-gpu` Agent Skill (and optional Termux CLI).

Usage:
  install.sh [options]

Options:
  --antigravity   Install into ~/.gemini/config/skills/remotion-gpu
  --claude        Install into ~/.claude/skills/remotion-gpu
  --codex         Install into ~/.codex/skills/remotion-gpu
  --openclaw      Install into ~/.openclaw/skills/remotion-gpu
  --project DIR   Install into <DIR>/.agents/skills/remotion-gpu
  --all           Install into all detected agent skill directories (default)
  --no-cli        Skip installing the `remotion-gpu` CLI shim
  -h, --help      Show this help message
EOF
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --antigravity) TARGETS+=("$HOME/.gemini/config/skills/remotion-gpu"); shift ;;
    --claude)      TARGETS+=("$HOME/.claude/skills/remotion-gpu"); shift ;;
    --codex)       TARGETS+=("$HOME/.codex/skills/remotion-gpu"); shift ;;
    --openclaw)    TARGETS+=("$HOME/.openclaw/skills/remotion-gpu"); shift ;;
    --project)     TARGETS+=("${2:?Missing directory for --project}/.agents/skills/remotion-gpu"); shift 2 ;;
    --all)         TARGETS=(); shift ;;
    --no-cli)      INSTALL_CLI=0; shift ;;
    -h|--help)     usage; exit 0 ;;
    *)             echo "Unknown option: $1" >&2; usage; exit 1 ;;
  esac
done

# 1. Ensure repository exists locally
if [[ -f "./skills/remotion-gpu/SKILL.md" ]]; then
  INSTALL_DIR="$(pwd)"
elif [[ -d "$INSTALL_DIR/.git" ]]; then
  echo "[remotion-gpu] Updating existing checkout in $INSTALL_DIR..."
  git -C "$INSTALL_DIR" pull --ff-only || true
else
  echo "[remotion-gpu] Cloning $REPO_URL -> $INSTALL_DIR..."
  git clone --depth 1 "$REPO_URL" "$INSTALL_DIR"
fi

SRC_SKILL="$INSTALL_DIR/skills/remotion-gpu"
if [[ ! -f "$SRC_SKILL/SKILL.md" ]]; then
  echo "[remotion-gpu] Error: $SRC_SKILL/SKILL.md not found." >&2
  exit 1
fi

# 2. Auto-detect installed agent homes when no explicit target flags are passed
if [[ ${#TARGETS[@]} -eq 0 ]]; then
  [[ -d "$HOME/.gemini" ]]   && TARGETS+=("$HOME/.gemini/config/skills/remotion-gpu")
  [[ -d "$HOME/.claude" ]]   && TARGETS+=("$HOME/.claude/skills/remotion-gpu")
  [[ -d "$HOME/.codex" ]]    && TARGETS+=("$HOME/.codex/skills/remotion-gpu")
  [[ -d "$HOME/.openclaw" ]] && TARGETS+=("$HOME/.openclaw/skills/remotion-gpu")
  if [[ ${#TARGETS[@]} -eq 0 ]]; then
    TARGETS+=("$HOME/.gemini/config/skills/remotion-gpu")
  fi
fi

# 3. Install skill files (symlink if possible, else copy)
for dest in "${TARGETS[@]}"; do
  mkdir -p "$(dirname "$dest")"
  rm -rf "$dest"
  if ln -s "$SRC_SKILL" "$dest" 2>/dev/null; then
    echo "[OK] Linked skill -> $dest"
  else
    cp -R "$SRC_SKILL" "$dest"
    echo "[OK] Copied skill -> $dest"
  fi
done

# 4. Install `remotion-gpu` CLI shim if requested
if [[ "$INSTALL_CLI" -eq 1 ]]; then
  CLI_BIN="$INSTALL_DIR/packages/cli/bin/remotion-gpu.mjs"
  chmod +x "$CLI_BIN" || true
  if [[ -n "${PREFIX:-}" && -d "$PREFIX/bin" ]]; then
    SHIM="$PREFIX/bin/remotion-gpu"
    SHEBANG="#!${PREFIX}/bin/bash"
  else
    mkdir -p "$HOME/.local/bin"
    SHIM="$HOME/.local/bin/remotion-gpu"
    SHEBANG="#!/usr/bin/env bash"
  fi
  cat > "$SHIM" <<EOF
${SHEBANG}
exec node "$CLI_BIN" "\$@"
EOF
  chmod +x "$SHIM"
  echo "[OK] Installed CLI -> $SHIM"
fi

echo ""
echo "Remotion GPU Bridge skill installed! Run \`remotion-gpu doctor\` to verify your Android GPU."
