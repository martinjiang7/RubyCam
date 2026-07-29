#!/usr/bin/env bash
# Headed Firefox resume test with server/PIN restart cycles (OPFS disk path).
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

SERIAL="${ADB_SERIAL:?Set ADB_SERIAL to your device serial (adb devices)}"
CYCLES="${RC_RESTART_CYCLES:-3}"
FILE="${RC_FILE:-}"

py="python3"
if [[ -x "$ROOT/.venv/bin/python" ]]; then
  py="$ROOT/.venv/bin/python"
fi

if ! "$py" -c "import playwright" 2>/dev/null; then
  echo "[firefox-headed] Creating venv and installing Playwright …"
  python3 -m venv "$ROOT/.venv"
  "$ROOT/.venv/bin/pip" install -q -r "$ROOT/requirements-dev.txt"
  "$ROOT/.venv/bin/python" -m playwright install firefox
  py="$ROOT/.venv/bin/python"
fi

echo "[firefox-headed] RubyCam Firefox headed resume test (server/PIN restart)"
echo "[firefox-headed] Phone serial: $SERIAL"

args=(
  "$ROOT/scripts/browser_resume_e2e.py"
  --serial "$SERIAL"
  --cycles "$CYCLES"
  --browser firefox
  --firefox-headed
)
[[ -n "$FILE" ]] && args+=(--file "$FILE")
[[ -n "${RC_PHONE_IP:-}" ]] && args+=(--phone-ip "$RC_PHONE_IP")

exec "$py" "${args[@]}"
