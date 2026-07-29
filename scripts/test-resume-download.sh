#!/usr/bin/env bash
# End-to-end plain-byte resume download test: phone HTTPS server + HTTP Range.
# Browser: headless OPFS E2E by default. For agent-driven disk acceptance testing:
#   RC_AGENT_DISK=1 ./scripts/test-resume-download.sh
# See docs/MANUAL_BROWSER_RESUME.md (required release gate for browser JS changes).
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

ADB="${ADB:-adb}"
SERIAL="${ADB_SERIAL:?Set ADB_SERIAL to your device serial (adb devices)}"
ADB=("$ADB" -s "$SERIAL")
PORT="${RC_PORT:-8443}"
BTN_X="${RC_BTN_X:-996}"
BTN_Y="${RC_BTN_Y:-156}"
PACKAGE="com.example.rubycam"

PHONE_IP="${RC_PHONE_IP:-$("${ADB[@]}" shell ip -4 addr show wlan0 2>/dev/null | awk '/inet /{print $2; exit}' | cut -d/ -f1 | tr -d '\r')}"
COOKIE_JAR="$(mktemp)"
TMP_DIR="$(mktemp -d)"
UI_DUMP="/sdcard/rc-ui.xml"
trap 'rm -f "$COOKIE_JAR"; rm -rf "$TMP_DIR"' EXIT

curl_k=(curl -sk --connect-timeout 8 --max-time 300)
log() { echo "[vc-resume-test] $*" >&2; }
fail() { echo "[vc-resume-test] FAIL: $*" >&2; exit 1; }

server_on_wifi() {
  "${ADB[@]}" shell "ss -lnt 2>/dev/null | grep -F ':${PORT}' | grep -v '127.0.0.1'" | grep -q .
}

wait_server() {
  local i
  for i in $(seq 1 30); do
    if server_on_wifi; then return 0; fi
    sleep 1
  done
  return 1
}

wait_server_off() {
  local i
  for i in $(seq 1 30); do
    if ! server_on_wifi; then return 0; fi
    sleep 1
  done
  return 1
}

stop_server() {
  if ! server_on_wifi; then return 0; fi
  dismiss_connection_dialog
  log "Stopping HTTPS server ..."
  sleep 1
  "${ADB[@]}" shell input tap "$BTN_X" "$BTN_Y"
  if ! wait_server_off; then
    dismiss_connection_dialog
    sleep 2
    "${ADB[@]}" shell input tap "$BTN_X" "$BTN_Y"
    wait_server_off || fail "server did not stop"
  fi
  sleep 2
}

start_server() {
  if server_on_wifi; then return 0; fi
  dismiss_connection_dialog
  log "Starting HTTPS server ..."
  sleep 1
  "${ADB[@]}" shell input tap "$BTN_X" "$BTN_Y"
  wait_server || fail "server did not start within 30s"
  sleep 2
}

dismiss_connection_dialog() {
  "${ADB[@]}" shell rm -f "$UI_DUMP" >/dev/null 2>&1 || true
  "${ADB[@]}" shell uiautomator dump "$UI_DUMP" >/dev/null 2>&1 || true
  local ui
  ui="$("${ADB[@]}" shell cat "$UI_DUMP" 2>/dev/null || true)"
  if echo "$ui" | grep -q 'Download files from PC\|android:id/button1'; then
    log "Dismissing connection dialog ..."
    "${ADB[@]}" shell input tap 871 1911
    sleep 1
  fi
}

read_pin_from_ui() {
  "${ADB[@]}" shell rm -f "$UI_DUMP" >/dev/null 2>&1 || true
  "${ADB[@]}" shell uiautomator dump "$UI_DUMP" >/dev/null 2>&1 || true
  "${ADB[@]}" shell cat "$UI_DUMP" 2>/dev/null \
    | tr '>' '\n' \
    | grep 'text="' \
    | sed -n 's/.*text="\([0-9][0-9][0-9][0-9]\)".*/\1/p' \
    | head -1
}

ensure_server() {
  if [[ -z "$PHONE_IP" ]]; then
    fail "could not detect phone Wi‑Fi IP (set RC_PHONE_IP)"
  fi
  "${ADB[@]}" reverse --remove "tcp:${PORT}" 2>/dev/null || true

  if server_on_wifi; then
    log "HTTPS server already listening on Wi‑Fi"
    if [[ -z "${RC_PIN:-}" ]]; then
      log "Recycling server to show PIN dialog ..."
      stop_server
      start_server
    fi
    return 0
  fi

  log "Starting RubyCam and enabling remote transfer ..."
  "${ADB[@]}" shell am force-stop "$PACKAGE" >/dev/null 2>&1 || true
  sleep 1
  "${ADB[@]}" shell am start -n "$PACKAGE/.MainActivity" >/dev/null
  sleep 3
  "${ADB[@]}" logcat -c >/dev/null 2>&1 || true
  start_server
  log "HTTPS server listening on $PHONE_IP:$PORT"
}

resolve_pin() {
  if [[ -n "${RC_PIN:-}" ]]; then
    printf '%s' "$RC_PIN"
    return
  fi
  local pin=""
  for _ in $(seq 1 8); do
    pin="$(read_pin_from_ui)"
    [[ -n "$pin" ]] && break
    sleep 1
  done
  [[ -n "$pin" ]] || fail "could not read PIN from phone UI — set RC_PIN=xxxx"
  log "Read PIN from phone dialog"
  printf '%s' "$pin"
}

resolve_pin_different_from() {
  local old_pin="$1"
  local pin=""
  for _ in $(seq 1 20); do
    pin="$(read_pin_from_ui)"
    if [[ -n "$pin" && "$pin" != "$old_pin" ]]; then
      log "Read new PIN from phone dialog"
      printf '%s' "$pin"
      return
    fi
    sleep 1
  done
  fail "PIN unchanged after restart ($old_pin) — dismiss dialog and retry, or set RC_PIN"
}

run_http_tests() {
  local base pin file file_url headers total plain_len full
  base="${RC_BASE:-https://${PHONE_IP}:${PORT}}"
  pin="$(resolve_pin)"
  export RC_PIN="$pin"

  log "Authenticating at $base ..."
  local auth_code
  auth_code="$("${curl_k[@]}" -o /dev/null -w '%{http_code}' -c "$COOKIE_JAR" \
    -X POST "$base/auth" -d "pin=$pin" -H 'Content-Type: application/x-www-form-urlencoded')"
  [[ "$auth_code" == "302" || "$auth_code" == "200" ]] || fail "auth HTTP $auth_code"

  file="${RC_FILE:-}"
  if [[ -z "$file" ]]; then
    file="$("${curl_k[@]}" -b "$COOKIE_JAR" "$base/" \
      | sed -n "s/.*href='\\/file\\/\\([^']*\\)'.*/\\1/p" \
      | python3 -c 'import sys,urllib.parse; names=[urllib.parse.unquote(l.strip()) for l in sys.stdin if l.strip()]; print(names[-1] if names else "")')"
  fi
  [[ -n "$file" ]] || fail "No file in listing; record something on the phone or set RC_FILE"

  file_url="$base/file/$(python3 -c 'import urllib.parse,sys; print(urllib.parse.quote(sys.argv[1]))' "$file")"
  log "Testing file: $file"

  log "Clearing phone transfer cache for fresh download ..."
  "${curl_k[@]}" -b "$COOKIE_JAR" -X POST "${file_url}/complete" -o /dev/null || true

  headers="$TMP_DIR/headers.txt"
  "${curl_k[@]}" -D "$headers" -o /dev/null -b "$COOKIE_JAR" -I "$file_url"
  total="$(grep -i '^Content-Length:' "$headers" | tail -1 | awk '{print $2}' | tr -d '\r')"
  plain_len="$(grep -i '^X-RubyCam-Plain-Length:' "$headers" | tail -1 | awk '{print $2}' | tr -d '\r')"
  [[ -n "$plain_len" ]] || plain_len="$total"
  [[ "$plain_len" == "$total" ]] || fail "plain length header mismatch ($plain_len vs $total)"
  log "Plain file size=$total bytes"

  full="$TMP_DIR/full.bin"
  log "Downloading full plain stream ..."
  "${curl_k[@]}" -b "$COOKIE_JAR" -o "$full" "$file_url"
  [[ "$(wc -c < "$full")" -eq "$total" ]] || fail "full download size mismatch"

  local off
  for off in 0 1000 3500 7777 15000; do
    if [[ "$off" -ge "$total" ]]; then continue; fi
    local seg expected code tail_len
    seg="$TMP_DIR/seg-$off.bin"
    expected="$TMP_DIR/expected-$off.bin"
    code="$("${curl_k[@]}" -b "$COOKIE_JAR" -o "$seg" -w '%{http_code}' \
      -H "Range: bytes=$off-" "$file_url")"
    [[ "$code" == "206" ]] || fail "Range $off returned HTTP $code"
    tail_len=$((total - off))
    [[ "$(wc -c < "$seg")" -eq "$tail_len" ]] || fail "Range $off length mismatch"
    dd if="$full" of="$expected" bs=1 skip="$off" count="$tail_len" status=none 2>/dev/null
    cmp -s "$seg" "$expected" || fail "Range $off bytes differ from full file"
    log "HTTP Range bytes=$off- OK ($tail_len bytes)"
  done

  log "Simulating browser plain-byte resume ..."
  for held in 3500 8000 12000; do
    if [[ "$held" -ge "$total" ]]; then continue; fi
    tail="$TMP_DIR/tail-$held.bin"
    "${curl_k[@]}" -b "$COOKIE_JAR" -o "$tail" -H "Range: bytes=$held-" "$file_url"
    python3 "$ROOT/scripts/resume_plain_harness.py" "$full" "$held" "$tail" \
      || fail "plain resume failed at held=$held"
  done

  log "Simulating live multi-fetch (chunked download + resume) ..."
  PYTHONPATH="$ROOT/scripts" python3 - <<PY || fail "live multi-fetch plain resume failed"
import subprocess
full_path = "$full"
file_url = "$file_url"
cookie = "$COOKIE_JAR"
plain = open(full_path, "rb").read()
interrupt = min(3500, len(plain) - 1)
pos = 0
held = bytearray()
step = 777
while len(held) < interrupt and pos < len(plain):
    take = min(step, interrupt - len(held), len(plain) - pos)
    end = pos + take - 1
    chunk = subprocess.check_output([
        "curl", "-sk", "-b", cookie,
        "-H", f"Range: bytes={pos}-{end}",
        file_url,
    ])
    held.extend(chunk)
    pos += len(chunk)
fetch_at = len(held)
tail = subprocess.check_output([
    "curl", "-sk", "-b", cookie,
    "-H", f"Range: bytes={fetch_at}-",
    file_url,
])
got = bytes(held) + tail
if got != plain:
    raise SystemExit(f"plain mismatch: expected {len(plain)} got {len(got)} fetch_at={fetch_at}")
print(f"OK live multi-fetch resume plain={len(got)} bytes fetch_at={fetch_at}")
PY

  log "Testing multi-restart resume (plain bytes, new PIN each cycle) ..."
  local partial_off=3500
  local step=4500
  local cycles="${RC_RESTART_CYCLES:-3}"
  local pin_prev="$pin"
  local held="$partial_off"
  if [[ "$total" -gt "$((partial_off + step * (cycles - 1)))" ]]; then
    cp "$full" "$TMP_DIR/reference-full.bin"
    cat > "$TMP_DIR/restart-config.json" <<EOF
{
  "base": "$base",
  "file_url": "$file_url",
  "jar": "$COOKIE_JAR",
  "pin": "$pin_prev",
  "pin_old": "",
  "interrupt_held": $held,
  "plain_len": $plain_len,
  "tmp_dir": "$TMP_DIR"
}
EOF
    log "Cycle 1/$cycles: initial interrupt at $held bytes (PIN $pin_prev) ..."
    PYTHONPATH="$ROOT/scripts" python3 "$ROOT/scripts/live_restart_resume_test.py" \
      "$TMP_DIR/restart-config.json" interrupt \
      || fail "initial interrupt failed"

    local cycle pin_new
    for cycle in $(seq 2 "$cycles"); do
      log "Restart server before cycle $cycle/$cycles ..."
      stop_server
      start_server
      pin_new="$(resolve_pin_different_from "$pin_prev")"
      log "PIN changed: $pin_prev -> $pin_new"
      held=$((held + step))

      python3 - <<PY
import json
from pathlib import Path
p = Path("$TMP_DIR/restart-config.json")
cfg = json.loads(p.read_text())
cfg["pin_old"] = "$pin_prev"
cfg["pin"] = "$pin_new"
cfg["jar"] = "$COOKIE_JAR"
cfg["interrupt_held"] = $held
p.write_text(json.dumps(cfg))
PY

      log "Cycle $cycle/$cycles: resume to $held bytes under PIN $pin_new ..."
      PYTHONPATH="$ROOT/scripts" python3 "$ROOT/scripts/live_restart_resume_test.py" \
        "$TMP_DIR/restart-config.json" resume-partial \
        || fail "partial resume failed at cycle $cycle"
      pin_prev="$pin_new"
    done

    log "Final restart before complete download ..."
    stop_server
    start_server
    pin_new="$(resolve_pin_different_from "$pin_prev")"
    log "PIN changed: $pin_prev -> $pin_new (final)"

    python3 - <<PY
import json
from pathlib import Path
p = Path("$TMP_DIR/restart-config.json")
cfg = json.loads(p.read_text())
cfg["pin_old"] = "$pin_prev"
cfg["pin"] = "$pin_new"
cfg["jar"] = "$COOKIE_JAR"
p.write_text(json.dumps(cfg))
PY

    log "Final resume to complete file under PIN $pin_new ..."
    PYTHONPATH="$ROOT/scripts" python3 "$ROOT/scripts/live_restart_resume_test.py" \
      "$TMP_DIR/restart-config.json" resume \
      || fail "final full resume failed after $cycles cycles"
    export RC_PIN="$pin_new"
  else
    log "Skipping multi-restart test (file too small for $cycles cycles)"
  fi
}

run_jvm_tests() {
  log "Running JVM unit tests ..."
  ./gradlew -q :app:testDebugUnitTest \
    --tests "com.example.rubycam.TransferFileCacheTest" \
    --tests "com.example.rubycam.TransferHttpRangeTest" \
    --tests "com.example.rubycam.TransferFormatTest" \
    || fail "JVM unit tests failed"
}

run_edge_case_http_tests() {
  local base pin file
  base="${RC_BASE:-https://${PHONE_IP}:${PORT}}"
  pin="$(resolve_pin)"
  file="${RC_FILE:-}"
  log "Running edge-case HTTP/adb tests (see docs/TEST_SPEC_EDGE_CASES.md) ..."
  python3 "$ROOT/scripts/edge_case_http_tests.py" \
    --base "$base" \
    --jar "$COOKIE_JAR" \
    --adb-serial "$SERIAL" \
    ${file:+--file "$file"} \
    || fail "edge-case HTTP/adb tests failed"
}

run_backlog_browser_tests() {
  local py="python3"
  if [[ -x "$ROOT/.venv/bin/python" ]]; then
    py="$ROOT/.venv/bin/python"
  elif ! python3 -c "import playwright" 2>/dev/null; then
    log "Creating venv and installing Playwright ..."
    python3 -m venv "$ROOT/.venv"
    "$ROOT/.venv/bin/pip" install -q -r "$ROOT/requirements-dev.txt"
    "$ROOT/.venv/bin/python" -m playwright install chromium
    py="$ROOT/.venv/bin/python"
  fi
  log "Running backlog browser tests (resume-before-reconnect, per-row controls) ..."
  unset RC_PIN
  "$py" "$ROOT/scripts/browser_resume_e2e.py" \
    --serial "$SERIAL" \
    --file "${RC_FILE:-}" \
    --backlog-tests \
    ${RC_PHONE_IP:+--phone-ip "$RC_PHONE_IP"} \
    || fail "backlog browser tests failed"
}

run_agent_disk_browser_tests() {
  log "Running agent-driven disk resume test (see docs/MANUAL_BROWSER_RESUME.md) ..."
  RC_BROWSER="${RC_BROWSER:-chromium}" RC_RESTART_CYCLES="${RC_RESTART_CYCLES:-3}" \
    "$ROOT/scripts/agent_browser_resume.sh" \
    || fail "agent disk browser resume test failed"
}

run_agent_chaos_browser_tests() {
  log "Running agent chaos resume test (server/PIN cycles, stale IDB, Resume clicks) ..."
  RC_CHAOS_CYCLES="${RC_CHAOS_CYCLES:-5}" \
    "$ROOT/scripts/agent_chaos_resume.sh" \
    || fail "agent chaos browser resume test failed"
}

run_manual_browser_tests() {
  log "DEPRECATED: use RC_AGENT_DISK=1 instead (see docs/MANUAL_BROWSER_RESUME.md) ..."
  RC_BROWSER="${RC_BROWSER:-both}" RC_RESTART_CYCLES="${RC_RESTART_CYCLES:-3}" \
    "$ROOT/scripts/manual_browser_resume.sh" \
    || fail "manual browser resume test failed"
}

run_browser_e2e_tests() {
  local py="python3"
  if [[ -x "$ROOT/.venv/bin/python" ]]; then
    py="$ROOT/.venv/bin/python"
  elif ! python3 -c "import playwright" 2>/dev/null; then
    log "Creating venv and installing Playwright ..."
    python3 -m venv "$ROOT/.venv"
    "$ROOT/.venv/bin/pip" install -q -r "$ROOT/requirements-dev.txt"
    "$ROOT/.venv/bin/python" -m playwright install chromium firefox
    py="$ROOT/.venv/bin/python"
  fi
  log "Running browser resume E2E (Chrome + Firefox) ..."
  # Read fresh PIN — RC_PIN may be stale after multi-restart HTTP tests.
  unset RC_PIN
  "$py" "$ROOT/scripts/browser_resume_e2e.py" \
    --serial "$SERIAL" \
    --file "${RC_FILE:-}" \
    --cycles "${RC_RESTART_CYCLES:-3}" \
    ${RC_PHONE_IP:+--phone-ip "$RC_PHONE_IP"} \
    || fail "browser resume E2E failed"
}

run_disk_only_e2e_tests() {
  local py="python3"
  if [[ -x "$ROOT/.venv/bin/python" ]]; then
    py="$ROOT/.venv/bin/python"
  elif ! python3 -c "import playwright" 2>/dev/null; then
    log "Creating venv and installing Playwright ..."
    python3 -m venv "$ROOT/.venv"
    "$ROOT/.venv/bin/pip" install -q -r "$ROOT/requirements-dev.txt"
    "$ROOT/.venv/bin/python" -m playwright install chromium
    py="$ROOT/.venv/bin/python"
  fi
  log "Running disk-only browser tests (skip/resume assertions) ..."
  unset RC_PIN
  "$py" "$ROOT/scripts/browser_resume_e2e.py" \
    --serial "$SERIAL" \
    --file "${RC_FILE:-}" \
    --disk-only-tests \
    ${RC_PHONE_IP:+--phone-ip "$RC_PHONE_IP"} \
    || fail "disk-only browser tests failed"
}

main() {
  ensure_server
  run_jvm_tests
  run_http_tests
  run_edge_case_http_tests
  if [[ "${RC_AGENT_CHAOS:-}" == "1" ]]; then
    run_agent_chaos_browser_tests
  elif [[ "${RC_AGENT_DISK:-}" == "1" ]]; then
    run_agent_disk_browser_tests
  elif [[ "${RC_MANUAL_BROWSER:-}" == "1" ]]; then
    run_manual_browser_tests
  else
    run_browser_e2e_tests
    run_disk_only_e2e_tests
    run_backlog_browser_tests
  fi
  log "All resume checks passed"
}

main "$@"
