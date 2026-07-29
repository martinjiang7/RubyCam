#!/usr/bin/env bash
# Agent-driven chaos resume test: phone HTTPS server restarts, new PINs each cycle,
# hard refresh, stale IDB handles, Resume-button clicks — simulates real user behavior.
# Non-interactive — Cursor Agent runs this and reads artifacts/ on failure.
set -euo pipefail

export PYTHONUNBUFFERED=1

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

SERIAL="${ADB_SERIAL:?Set ADB_SERIAL to your device serial (adb devices)}"
PORT="${RC_PORT:-8443}"
CYCLES="${RC_CHAOS_CYCLES:-5}"
FILE="${RC_FILE:-}"
DEBUG_DIR="${RC_DEBUG_DIR:-$ROOT/artifacts/browser-chaos-$(date +%Y%m%d-%H%M%S)}"

py="python3"
if [[ -x "$ROOT/.venv/bin/python" ]]; then
  py="$ROOT/.venv/bin/python"
fi

if ! "$py" -c "import playwright" 2>/dev/null; then
  echo "[agent-chaos] Creating venv and installing Playwright …"
  python3 -m venv "$ROOT/.venv"
  "$ROOT/.venv/bin/pip" install -q -r "$ROOT/requirements-dev.txt"
  "$ROOT/.venv/bin/python" -m playwright install chromium
  py="$ROOT/.venv/bin/python"
fi

mkdir -p "$(dirname "$DEBUG_DIR")"

echo "[agent-chaos] RubyCam chaos resume test"
echo "[agent-chaos] Phone serial: $SERIAL"
echo "[agent-chaos] Cycles: $CYCLES (server stop/start + new PIN each cycle)"
echo "[agent-chaos] Debug dir: $DEBUG_DIR"
echo "[agent-chaos] See docs/MANUAL_BROWSER_RESUME.md for artifact triage."
echo ""

args=(
  "$ROOT/scripts/browser_resume_e2e.py"
  --serial "$SERIAL"
  --cycles "$CYCLES"
  --browser chromium
  --headed
  --agent-chaos
  --debug-dir "$DEBUG_DIR"
)
[[ -n "$FILE" ]] && args+=(--file "$FILE")
[[ -n "${RC_PHONE_IP:-}" ]] && args+=(--phone-ip "$RC_PHONE_IP")

exec "$py" "${args[@]}"
