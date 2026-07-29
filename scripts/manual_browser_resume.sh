#!/usr/bin/env bash
# Human-visible browser resume test: phone + headed Chrome/Firefox on PC.
# You sit at both screens; script handles phone server/PIN, browser opens visibly.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

SERIAL="${ADB_SERIAL:?Set ADB_SERIAL to your device serial (adb devices)}"
PORT="${RC_PORT:-8443}"
CYCLES="${RC_RESTART_CYCLES:-3}"
BROWSER="${RC_BROWSER:-both}"
FILE="${RC_FILE:-}"

py="python3"
if [[ -x "$ROOT/.venv/bin/python" ]]; then
  py="$ROOT/.venv/bin/python"
fi

if ! "$py" -c "import playwright" 2>/dev/null; then
  echo "[manual] Creating venv and installing Playwright …"
  python3 -m venv "$ROOT/.venv"
  "$ROOT/.venv/bin/pip" install -q -r "$ROOT/requirements-dev.txt"
  "$ROOT/.venv/bin/python" -m playwright install chromium firefox
  py="$ROOT/.venv/bin/python"
fi

echo "[manual] RubyCam human-visible resume test (optional fallback)"
echo "[manual] Prefer agent-driven test: ./scripts/agent_browser_resume.sh"
echo "[manual] Phone serial: $SERIAL"
echo "[manual] See docs/MANUAL_BROWSER_RESUME.md for the full checklist."
echo "[manual] Verification helpers:"
echo "  ls -la ~/Downloads/*.vcpartial ~/Downloads/"
echo "  # In browser DevTools → Application → IndexedDB → RubyCamTransfer"
echo ""

args=(
  "$ROOT/scripts/browser_resume_e2e.py"
  --serial "$SERIAL"
  --cycles "$CYCLES"
  --browser "$BROWSER"
  --headed
  --manual
)
[[ -n "$FILE" ]] && args+=(--file "$FILE")
[[ -n "${RC_PHONE_IP:-}" ]] && args+=(--phone-ip "$RC_PHONE_IP")

exec "$py" "${args[@]}"
