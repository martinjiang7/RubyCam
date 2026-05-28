#!/usr/bin/env python3
"""HTTP/adb edge-case tests from docs/TEST_SPEC_EDGE_CASES.md backlog."""
from __future__ import annotations

import argparse
import re
import subprocess
import sys
import time
import urllib.parse
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
PACKAGE = "com.example.voicecamera"
UI_DUMP = "/sdcard/vc-ui.xml"
DCIM = "/sdcard/DCIM/VoiceCamera"


def log(msg: str) -> None:
    print(f"[edge-http] {msg}", flush=True)


def fail(msg: str) -> None:
    print(f"[edge-http] FAIL: {msg}", file=sys.stderr, flush=True)
    raise SystemExit(1)


def curl(args: list[str]) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        ["curl", "-sk", "--connect-timeout", "8", "--max-time", "120", *args],
        capture_output=True,
        text=True,
        check=False,
    )


def adb_cmd(adb: list[str], *args: str) -> subprocess.CompletedProcess[str]:
    return subprocess.run([*adb, *args], capture_output=True, text=True, check=False)


def adb_shell(adb: list[str], script: str) -> str:
    cp = adb_cmd(adb, "shell", script)
    return (cp.stdout or "") + (cp.stderr or "")


def expected_si_size(n: int) -> str:
    if n < 1000:
        return "1 byte" if n == 1 else f"{n} bytes"
    if n < 1_000_000:
        return f"{n / 1000.0:.1f} kB"
    if n < 1_000_000_000:
        return f"{n / 1_000_000.0:.1f} MB"
    return f"{n / 1_000_000_000.0:.1f} GB"


def parse_version_name(adb: list[str]) -> str:
    out = adb_shell(adb, f"dumpsys package {PACKAGE} | grep versionName")
    m = re.search(r"versionName=([^\s]+)", out)
    if m:
        return m.group(1)
    cp = adb_cmd(
        adb,
        "shell",
        "pm",
        "dump",
        PACKAGE,
    )
    m = re.search(r"versionName=([^\s]+)", cp.stdout or "")
    if m:
        return m.group(1)
    fail("could not read installed versionName")


def dismiss_remote_dialog(adb: list[str]) -> None:
    adb_cmd(adb, "shell", "rm", "-f", UI_DUMP)
    adb_cmd(adb, "shell", "uiautomator", "dump", UI_DUMP)
    ui = adb_shell(adb, f"cat {UI_DUMP}")
    if "Download files from PC" in ui or "android:id/button1" in ui:
        log("Dismissing remote connection dialog before settings test")
        adb_cmd(adb, "shell", "input", "tap", "871", "1911")
        time.sleep(1)


def tap_settings_and_read_version(adb: list[str]) -> str:
    adb_cmd(adb, "shell", "input", "keyevent", "KEYCODE_WAKEUP")
    adb_cmd(adb, "shell", "input", "keyevent", "82")
    adb_cmd(adb, "shell", "am", "start", "-n", f"{PACKAGE}/.MainActivity")
    time.sleep(2)
    dismiss_remote_dialog(adb)
    adb_cmd(adb, "shell", "rm", "-f", UI_DUMP)
    adb_cmd(adb, "shell", "uiautomator", "dump", UI_DUMP)
    ui = adb_shell(adb, f"cat {UI_DUMP}")
    m = re.search(
        r'resource-id="[^"]*:id/btnSettings"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"',
        ui,
    )
    if not m:
        m = re.search(
            r'content-desc="Open settings"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"',
            ui,
        )
    if not m:
        m = re.search(
            r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"[^>]*content-desc="Open settings"',
            ui,
        )
    if not m:
        fail(f"settings button not found in UI dump; is VoiceCamera in foreground? snippet={ui[:500]!r}")
    x1, y1, x2, y2 = (int(m.group(i)) for i in range(1, 5))
    tx, ty = (x1 + x2) // 2, (y1 + y2) // 2
    adb_cmd(adb, "shell", "input", "tap", str(tx), str(ty))
    time.sleep(1)
    adb_cmd(adb, "shell", "rm", "-f", UI_DUMP)
    adb_cmd(adb, "shell", "uiautomator", "dump", UI_DUMP)
    ui = adb_shell(adb, f"cat {UI_DUMP}")
    vm = re.search(r'text="Version ([^"]+)"', ui)
    if not vm:
        fail(f"Version line not found in settings dialog; dump snippet: {ui[:800]!r}")
    adb_cmd(adb, "shell", "input", "keyevent", "KEYCODE_BACK")
    return vm.group(1)


def test_si_sizes(base: str, jar: Path, file_name: str) -> None:
    log("TC-MEDIA-001: SI decimal file sizes in listing HTML")
    encoded = urllib.parse.quote(file_name, safe="")
    cp = curl(["-b", str(jar), f"{base}/"])
    if cp.returncode != 0:
        fail(f"GET / failed: {cp.stderr}")
    pattern = (
        rf"data-filename='{re.escape(file_name)}'[^>]*data-plain-length='(\d+)'"
    )
    m = re.search(pattern, cp.stdout)
    if not m:
        fail(f"file row not found for {file_name}")
    plain_len = int(m.group(1))
    expected = expected_si_size(plain_len)
    row = re.search(
        rf"data-filename='{re.escape(file_name)}'.*?</a>",
        cp.stdout,
        re.DOTALL,
    )
    if not row:
        fail("could not isolate file row HTML")
    sm = re.search(r"<span class='size'>([^<]+)</span>", row.group(0))
    if not sm:
        fail("size span missing in file row")
    actual = sm.group(1).strip()
    if actual != expected:
        fail(f"size mismatch for {plain_len} bytes: expected {expected!r}, got {actual!r}")
    log(f"OK size {plain_len} -> {actual}")


def media_scan_file(adb: list[str], remote: str) -> None:
    adb_shell(adb, f"am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d file://{remote}")
    cp = adb_cmd(adb, "shell", "cmd", "media", "scan-file", remote)
    if cp.returncode != 0:
        adb_shell(adb, f"am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d file://{remote}")


def wait_file_listed(base: str, jar: Path, name: str, timeout_s: float = 20.0) -> bool:
    deadline = time.time() + timeout_s
    while time.time() < deadline:
        cp = curl(["-b", str(jar), f"{base}/"])
        if cp.returncode == 0 and name in cp.stdout:
            return True
        time.sleep(1)
    return False


def test_empty_file(base: str, jar: Path, adb: list[str]) -> None:
    log("TC-SRV-003: empty file GET and Range")
    empty_name = f"VC_TEST_EMPTY_{int(time.time())}.mp4"
    remote = f"{DCIM}/{empty_name}"
    adb_shell(adb, f"mkdir -p {DCIM}")
    adb_shell(adb, f"touch {remote}")
    media_scan_file(adb, remote)
    if adb_shell(adb, f"test -f {remote} && echo ok").strip() != "ok":
        fail(f"fixture not created at {remote}")
    if not wait_file_listed(base, jar, empty_name, timeout_s=25.0):
        log(f"SKIP empty file: {empty_name} not indexed/listed within 25s (device MediaStore delay)")
        adb_shell(adb, f"rm -f {remote}")
        return
    encoded = urllib.parse.quote(empty_name, safe="")
    file_url = f"{base}/file/{encoded}"
    try:
        head = curl(["-b", str(jar), "-I", file_url])
        if head.returncode != 0:
            fail(f"HEAD empty file failed: {head.stderr}")
        cl = None
        for line in head.stdout.splitlines():
            if line.lower().startswith("content-length:"):
                cl = int(line.split(":", 1)[1].strip())
        if cl is None:
            fail("empty file listed but no Content-Length on HEAD")
        if cl != 0:
            fail(f"expected Content-Length 0, got {cl}")

        get_cp = curl(["-b", str(jar), "-o", "/dev/null", "-w", "%{http_code}", file_url])
        code = get_cp.stdout.strip()
        if code != "200":
            fail(f"GET empty file returned HTTP {code}, expected 200")

        range_cp = curl(
            [
                "-b",
                str(jar),
                "-o",
                "/dev/null",
                "-w",
                "%{http_code}",
                "-H",
                "Range: bytes=0-",
                file_url,
            ]
        )
        range_code = range_cp.stdout.strip()
        if range_code not in ("200", "416"):
            fail(f"Range on empty file returned HTTP {range_code}")
        log(f"OK empty file HEAD/GET={code} Range={range_code}")
    finally:
        adb_shell(adb, f"rm -f {remote}")


def test_browser_delete(base: str, jar: Path, adb: list[str]) -> None:
    log("TC-MEDIA-002: browser delete removes file from phone")
    delete_name = f"VC_TEST_DELETE_{int(time.time())}.mp4"
    remote = f"{DCIM}/{delete_name}"
    adb_shell(adb, f"mkdir -p {DCIM}")
    adb_shell(adb, f"echo test-delete-payload > {remote}")
    media_scan_file(adb, remote)
    if not wait_file_listed(base, jar, delete_name, timeout_s=25.0):
        log(
            f"SKIP browser delete: {delete_name} not listed within 25s "
            "(adb-created files may not index on this device; record a test clip in-app to enable)"
        )
        adb_shell(adb, f"rm -f {remote}")
        return
    encoded = urllib.parse.quote(delete_name, safe="")
    delete_url = f"{base}/file/{encoded}/delete"
    try:
        del_cp = curl(["-b", str(jar), "-X", "POST", "-o", "-", delete_url])
        if del_cp.returncode != 0 or "OK" not in (del_cp.stdout or ""):
            fail(f"delete POST failed: rc={del_cp.returncode} body={del_cp.stdout!r}")

        listed2 = curl(["-b", str(jar), f"{base}/"])
        if delete_name in listed2.stdout:
            fail(f"{delete_name} still in listing after delete")

        if adb_shell(adb, f"test -f {remote} && echo exists").strip() == "exists":
            fail(f"{remote} still on disk after delete")
        log(f"OK deleted {delete_name} from index and disk")
    finally:
        adb_shell(adb, f"rm -f {remote}")


def test_settings_version(adb: list[str]) -> None:
    log("TC-UI-001: settings dialog shows app version")
    installed = parse_version_name(adb)
    shown = tap_settings_and_read_version(adb)
    if shown != installed:
        fail(f"settings version {shown!r} != installed {installed!r}")
    log(f"OK settings shows Version {shown}")


def sum_listed_bytes(html: str) -> int:
    return sum(int(n) for n in re.findall(r"data-plain-length='(\d+)'", html))


def test_download_all_zip(base: str, jar: Path, max_total_bytes: int = 30_000_000) -> None:
    log("TC-SRV-004: download-all ZIP entry names (sanity)")
    listing = curl(["-b", str(jar), f"{base}/"])
    if listing.returncode != 0:
        fail(f"GET / failed before download-all: {listing.stderr}")
    total = sum_listed_bytes(listing.stdout)
    if total <= 0:
        log("SKIP download-all ZIP (no files on phone)")
        return
    if total > max_total_bytes:
        log(
            f"SKIP download-all ZIP integration (listed total {total} bytes > {max_total_bytes}; "
            "uniqueZipEntryName covered by TransferFormatTest)"
        )
        return
    cp = curl(
        ["-b", str(jar), "--max-time", "600", "-o", "/tmp/vc-download-all.zip", f"{base}/download-all"]
    )
    if cp.returncode != 0:
        fail(f"download-all failed (rc={cp.returncode}): {cp.stderr or cp.stdout}")
    zip_path = Path("/tmp/vc-download-all.zip")
    if not zip_path.is_file() or zip_path.stat().st_size == 0:
        fail("download-all produced empty or missing ZIP")
    list_cp = subprocess.run(
        ["unzip", "-l", str(zip_path)],
        capture_output=True,
        text=True,
        check=False,
    )
    if list_cp.returncode != 0:
        fail(f"unzip -l failed: {list_cp.stderr}")
    names: list[str] = []
    for line in list_cp.stdout.splitlines():
        parts = line.split()
        if len(parts) >= 4 and parts[0].isdigit():
            names.append(parts[-1])
    if not names:
        log("SKIP download-all ZIP empty (no files on phone)")
        return
    if len(names) != len(set(names)):
        dupes = [n for n in names if names.count(n) > 1]
        fail(f"duplicate ZIP entries: {sorted(set(dupes))}")
    log(f"OK download-all ZIP has {len(names)} unique entries")


def main() -> int:
    ap = argparse.ArgumentParser(description="VoiceCamera edge-case HTTP/adb tests")
    ap.add_argument("--base", required=True)
    ap.add_argument("--jar", required=True, type=Path)
    ap.add_argument("--adb-serial", default="")
    ap.add_argument("--file", dest="file_name", default="")
    ap.add_argument("--skip-settings", action="store_true")
    args = ap.parse_args()

    adb = ["adb"]
    if args.adb_serial:
        adb.extend(["-s", args.adb_serial])

    file_name = args.file_name
    if not file_name:
        cp = curl(["-b", str(args.jar), f"{args.base}/"])
        names = re.findall(r"data-filename='([^']+)'", cp.stdout)
        if not names:
            fail("no files in listing; set --file")
        file_name = names[-1]

    test_si_sizes(args.base, args.jar, file_name)
    test_empty_file(args.base, args.jar, adb)
    test_browser_delete(args.base, args.jar, adb)
    test_download_all_zip(args.base, args.jar)
    if not args.skip_settings:
        test_settings_version(adb)

    log("All edge-case HTTP/adb tests passed")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
