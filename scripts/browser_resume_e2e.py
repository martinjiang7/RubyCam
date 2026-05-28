#!/usr/bin/env python3
"""Browser resume E2E: Playwright + adb against phone HTTPS server."""
from __future__ import annotations

import argparse
import asyncio
import json
import os
import re
import subprocess
import sys
import threading
import time
import urllib.parse
from dataclasses import dataclass, field
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path
from typing import Any, Callable, Optional

try:
    from playwright.async_api import async_playwright, Page, Route, Request
except ImportError:
    print(
        "playwright not installed — run: pip install playwright && playwright install chromium firefox",
        file=sys.stderr,
    )
    raise


ROOT = Path(__file__).resolve().parent.parent
PACKAGE = "com.example.voicecamera"
UI_DUMP = "/sdcard/vc-ui.xml"
AGENT_MIRROR_PORT = 9876


class DiskMirrorServer:
    """Local HTTP server: browser POSTs partial bytes → ~/Downloads mirror file."""

    def __init__(self, port: int = AGENT_MIRROR_PORT) -> None:
        self.port = port
        self.downloads = Path.home() / "Downloads"
        self._httpd: Optional[HTTPServer] = None
        self._thread: Optional[threading.Thread] = None
        outer = self

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, fmt: str, *args) -> None:
                print(f"[agent-mirror] {fmt % args}")

            def _cors(self) -> None:
                self.send_header("Access-Control-Allow-Origin", "*")
                self.send_header("Access-Control-Allow-Methods", "POST, OPTIONS")
                self.send_header("Access-Control-Allow-Headers", "*")

            def do_OPTIONS(self) -> None:
                self.send_response(204)
                self._cors()
                self.end_headers()

            def do_POST(self) -> None:
                if self.path.startswith("/delete"):
                    qs = urllib.parse.urlparse(self.path).query
                    name = urllib.parse.parse_qs(qs).get("name", [""])[0]
                    if not name or "/" in name or ".." in name:
                        self.send_error(400, "invalid name")
                        return
                    dest = outer.downloads / name
                    if dest.is_file():
                        dest.unlink()
                    self.send_response(204)
                    self._cors()
                    self.end_headers()
                    return
                if not self.path.startswith("/mirror"):
                    self.send_error(404)
                    return
                qs = urllib.parse.urlparse(self.path).query
                name = urllib.parse.parse_qs(qs).get("name", [""])[0]
                if not name or "/" in name or ".." in name:
                    self.send_error(400, "invalid name")
                    return
                length = int(self.headers.get("Content-Length", "0"))
                data = self.rfile.read(length)
                dest = outer.downloads / name
                dest.parent.mkdir(parents=True, exist_ok=True)
                dest.write_bytes(data)
                self.send_response(204)
                self._cors()
                self.end_headers()

        self._handler = Handler

    def start(self) -> None:
        if self._httpd is not None:
            return
        self._httpd = HTTPServer(("127.0.0.1", self.port), self._handler)
        self._thread = threading.Thread(target=self._httpd.serve_forever, daemon=True)
        self._thread.start()
        print(f"[agent-mirror] listening on http://127.0.0.1:{self.port}")

    def stop(self) -> None:
        if self._httpd is not None:
            self._httpd.shutdown()
            self._httpd = None
            self._thread = None


@dataclass
class Phone:
    serial: str
    port: int = 8443
    btn_x: int = 996
    btn_y: int = 156
    adb: str = "adb"

    def cmd(self, *args: str) -> subprocess.CompletedProcess[str]:
        return subprocess.run(
            [self.adb, "-s", self.serial, *args],
            capture_output=True,
            text=True,
            check=False,
        )

    def shell(self, script: str) -> str:
        cp = self.cmd("shell", script)
        return (cp.stdout or "") + (cp.stderr or "")

    def ip(self) -> str:
        out = self.shell("ip -4 addr show wlan0 2>/dev/null")
        for line in out.splitlines():
            line = line.strip()
            if "inet " in line:
                return line.split()[1].split("/")[0].strip()
        return ""

    def server_on_wifi(self) -> bool:
        out = self.shell(f"ss -lnt 2>/dev/null | grep -F ':{self.port}' | grep -v '127.0.0.1'")
        return bool(out.strip())

    def dismiss_dialog(self) -> None:
        self.cmd("shell", "rm", "-f", UI_DUMP)
        self.cmd("shell", "uiautomator", "dump", UI_DUMP)
        ui = self.shell(f"cat {UI_DUMP}")
        if "Download files from PC" in ui or "android:id/button1" in ui:
            print("[browser-e2e] Dismissing connection dialog ...")
            self.cmd("shell", "input", "tap", "871", "1911")
            time.sleep(1)

    def wait_server(self, want_on: bool, timeout: int = 30) -> bool:
        for _ in range(timeout):
            if self.server_on_wifi() == want_on:
                return True
            time.sleep(1)
        return self.server_on_wifi() == want_on

    def stop_server(self) -> None:
        if not self.server_on_wifi():
            return
        self.dismiss_dialog()
        print("[browser-e2e] Stopping HTTPS server ...")
        time.sleep(1)
        self.cmd("shell", "input", "tap", str(self.btn_x), str(self.btn_y))
        if not self.wait_server(False):
            self.dismiss_dialog()
            time.sleep(2)
            self.cmd("shell", "input", "tap", str(self.btn_x), str(self.btn_y))
            if not self.wait_server(False):
                raise RuntimeError("server did not stop")
        time.sleep(2)

    def start_server(self) -> None:
        if self.server_on_wifi():
            return
        self.dismiss_dialog()
        print("[browser-e2e] Starting HTTPS server ...")
        time.sleep(1)
        self.cmd("shell", "input", "tap", str(self.btn_x), str(self.btn_y))
        if not self.wait_server(True):
            raise RuntimeError("server did not start within 30s")
        time.sleep(2)

    def read_pin(self) -> str:
        self.cmd("shell", "rm", "-f", UI_DUMP)
        self.cmd("shell", "uiautomator", "dump", UI_DUMP)
        ui = self.shell(f"cat {UI_DUMP}")
        for chunk in ui.replace(">", "\n").splitlines():
            m = re.search(r'text="(\d{4})"', chunk)
            if m:
                return m.group(1)
        return ""

    def resolve_pin(self, pin_override: Optional[str] = None) -> str:
        if pin_override:
            return pin_override
        for _ in range(8):
            pin = self.read_pin()
            if pin:
                print(f"[browser-e2e] Read PIN from phone dialog")
                return pin
            time.sleep(1)
        raise RuntimeError("could not read PIN from phone UI")

    def resolve_pin_different_from(self, old: str) -> str:
        for _ in range(20):
            pin = self.read_pin()
            if pin and pin != old:
                print(f"[browser-e2e] Read new PIN from phone dialog")
                return pin
            time.sleep(1)
        raise RuntimeError(f"PIN unchanged after restart ({old})")

    def wake(self) -> None:
        self.cmd("shell", "input", "keyevent", "KEYCODE_WAKEUP")
        self.cmd("shell", "input", "keyevent", "82")
        time.sleep(0.5)

    def ensure_server(self, phone_ip: Optional[str] = None, recycle: bool = False) -> str:
        self.wake()
        ip = phone_ip or self.ip()
        if not ip:
            raise RuntimeError("could not detect phone Wi‑Fi IP (set VC_PHONE_IP)")
        self.cmd("reverse", "--remove", f"tcp:{self.port}")
        if self.server_on_wifi():
            if recycle:
                self.stop_server()
                self.start_server()
            return ip
        print("[browser-e2e] Starting VoiceCamera ...")
        self.cmd("shell", "am", "force-stop", PACKAGE)
        time.sleep(1)
        self.cmd("shell", "am", "start", "-n", f"{PACKAGE}/.MainActivity")
        time.sleep(3)
        self.cmd("logcat", "-c")
        self.start_server()
        print(f"[browser-e2e] HTTPS server listening on {ip}:{self.port}")
        return ip


def curl_post_complete(base: str, jar_path: Path, file_name: str) -> None:
    encoded = urllib.parse.quote(file_name, safe="")
    subprocess.run(
        ["curl", "-sk", "-b", str(jar_path), "-X", "POST", f"{base}/file/{encoded}/complete"],
        check=False,
        capture_output=True,
    )


def wait_phone_https_ready(base: str, pin: str, timeout_s: float = 30.0) -> None:
    """Verify phone HTTPS auth works after server restart (avoids transient Failed to fetch)."""
    jar = Path("/tmp/vc_chaos_cookies.txt")
    deadline = time.time() + timeout_s
    last_err = "unknown"
    while time.time() < deadline:
        try:
            curl_auth(base, pin, jar)
            cp = subprocess.run(
                ["curl", "-sk", "-b", str(jar), "-o", "/dev/null", "-w", "%{http_code}", base + "/"],
                capture_output=True,
                text=True,
                check=False,
            )
            if cp.stdout.strip() in ("200", "302"):
                return
            last_err = f"GET / HTTP {cp.stdout.strip()}"
        except Exception as exc:
            last_err = str(exc)
        time.sleep(1)
    raise RuntimeError(f"phone HTTPS not ready after {timeout_s}s: {last_err}")


def curl_auth(base: str, pin: str, jar_path: Path) -> None:
    cp = subprocess.run(
        [
            "curl",
            "-sk",
            "-c",
            str(jar_path),
            "-o",
            "/dev/null",
            "-w",
            "%{http_code}",
            "-X",
            "POST",
            f"{base}/auth",
            "-d",
            f"pin={pin}",
            "-H",
            "Content-Type: application/x-www-form-urlencoded",
        ],
        capture_output=True,
        text=True,
        check=True,
    )
    if cp.stdout.strip() not in ("200", "302"):
        raise RuntimeError(f"auth HTTP {cp.stdout.strip()}")


def curl_file_size(base: str, jar_path: Path, file_name: str) -> int:
    encoded = urllib.parse.quote(file_name, safe="")
    cp = subprocess.run(
        ["curl", "-skL", "-b", str(jar_path), "-I", f"{base}/file/{encoded}"],
        capture_output=True,
        text=True,
        check=True,
    )
    plain_len: Optional[int] = None
    content_len: Optional[int] = None
    for line in cp.stdout.splitlines():
        low = line.lower()
        if low.startswith("x-voicecamera-plain-length:"):
            plain_len = int(line.split(":", 1)[1].strip())
        elif low.startswith("content-length:"):
            content_len = int(line.split(":", 1)[1].strip())
    if plain_len and plain_len > 0:
        return plain_len
    if content_len and content_len > 1000:
        return content_len
    raise RuntimeError(f"could not determine file size for {file_name}")


def temp_partial_path(file_name: str) -> Path:
    return Path.home() / "Downloads" / f"{file_name}.vcpartial"


def partial_disk_bytes(file_name: str) -> int:
    path = temp_partial_path(file_name)
    return path.stat().st_size if path.is_file() else 0


async def wait_mirror_size(file_name: str, min_bytes: int, timeout_s: float = 8.0) -> int:
    deadline = time.time() + timeout_s
    while time.time() < deadline:
        disk_bw = partial_disk_bytes(file_name)
        if disk_bw >= min_bytes - 500:
            return disk_bw
        await asyncio.sleep(0.25)
    return partial_disk_bytes(file_name)


def snapshot_downloads_listing() -> str:
    downloads = Path.home() / "Downloads"
    if not downloads.is_dir():
        return "(Downloads directory missing)\n"
    lines: list[str] = []
    for pattern in ("*.vcpartial", "*"):
        for path in sorted(downloads.glob(pattern)):
            if path.is_file():
                lines.append(f"{path.stat().st_size:>12}  {path.name}")
    return "\n".join(lines) + ("\n" if lines else "(no files)\n")


@dataclass
class DebugBundle:
    debug_dir: Path
    always_save: bool
    phase: str = "init"
    resume_phase: bool = False
    failures: list[str] = field(default_factory=list)
    console_lines: list[str] = field(default_factory=list)
    network_lines: list[str] = field(default_factory=list)
    dialog_log: list[dict[str, Any]] = field(default_factory=list)
    filechooser_log: list[dict[str, Any]] = field(default_factory=list)
    idb_snapshots: dict[str, dict] = field(default_factory=dict)
    meta: dict[str, Any] = field(default_factory=dict)
    _trace_started: bool = False
    _context: Any = None

    def __post_init__(self) -> None:
        self.debug_dir.mkdir(parents=True, exist_ok=True)
        (self.debug_dir / "screenshots").mkdir(exist_ok=True)
        (self.debug_dir / "idb").mkdir(exist_ok=True)

    def set_phase(self, phase: str, *, resume: bool = False) -> None:
        self.phase = phase
        self.resume_phase = resume

    def record_failure(self, reason: str) -> None:
        self.failures.append(reason)
        print(f"[agent-disk] FAIL ({self.phase}): {reason}", file=sys.stderr)

    async def start_trace(self, context, *, light: bool = False) -> None:
        self._context = context
        if light:
            await context.tracing.start(screenshots=True, snapshots=False, sources=False)
        else:
            await context.tracing.start(screenshots=True, snapshots=True, sources=True)
        self._trace_started = True

    async def stop_trace(self) -> None:
        if self._trace_started and self._context is not None:
            try:
                await asyncio.wait_for(
                    self._context.tracing.stop(path=str(self.debug_dir / "trace.zip")),
                    timeout=60.0,
                )
            except asyncio.TimeoutError:
                print("[agent-disk] trace stop timed out (skipped)", file=sys.stderr)
            except Exception as exc:
                print(f"[agent-disk] trace stop failed: {exc}", file=sys.stderr)

    def log_console(self, msg) -> None:
        line = f"{msg.type}:{msg.text}"
        self.console_lines.append(line)
        print(f"[agent-disk] console:{line}")

    def log_network(self, entry: dict[str, Any]) -> None:
        self.network_lines.append(json.dumps(entry, ensure_ascii=False))

    async def screenshot(self, page: Page, name: str) -> None:
        path = self.debug_dir / "screenshots" / f"{name}.png"
        await page.screenshot(path=str(path), full_page=True)

    async def save_idb(self, page: Page, href: str, name: str) -> None:
        cp = await idb_checkpoint(page, href)
        self.idb_snapshots[name] = cp
        (self.debug_dir / "idb" / f"{name}.json").write_text(
            json.dumps(cp, indent=2),
            encoding="utf-8",
        )

    def write_downloads_txt(self) -> None:
        (self.debug_dir / "downloads.txt").write_text(snapshot_downloads_listing(), encoding="utf-8")

    def finalize(self, *, success: bool, error: Optional[str] = None) -> Path:
        report = {
            "success": success,
            "error": error,
            "failures": self.failures,
            "phase": self.phase,
            "meta": self.meta,
            "dialog_log": self.dialog_log,
            "filechooser_log": self.filechooser_log,
            "idb_snapshots": self.idb_snapshots,
            "timestamp": datetime.now(timezone.utc).isoformat(),
        }
        report_path = self.debug_dir / "report.json"
        report_path.write_text(json.dumps(report, indent=2), encoding="utf-8")
        (self.debug_dir / "console.log").write_text(
            "\n".join(self.console_lines) + ("\n" if self.console_lines else ""),
            encoding="utf-8",
        )
        (self.debug_dir / "network.jsonl").write_text(
            "\n".join(self.network_lines) + ("\n" if self.network_lines else ""),
            encoding="utf-8",
        )
        self.write_downloads_txt()
        print(f"[agent-disk] debug artifacts: {self.debug_dir}")
        return report_path


def wire_agent_page_handlers(page: Page, bundle: DebugBundle, partial_path: Path) -> None:
    page.on("console", bundle.log_console)

    async def on_dialog(dialog) -> None:
        entry = {
            "phase": bundle.phase,
            "resume": bundle.resume_phase,
            "type": dialog.type,
            "message": dialog.message,
        }
        bundle.dialog_log.append(entry)
        print(f"[agent-disk] dialog ({bundle.phase}): {dialog.type}: {dialog.message}")
        if bundle.resume_phase and re.search(
            r"replace|overwrite|already exists|save as", dialog.message, re.I
        ):
            bundle.record_failure(f"replace_dialog_on_resume: {dialog.message!r}")
        if re.search(r"Download failed|could not be found|no longer on disk", dialog.message, re.I):
            bundle.record_failure(f"fatal_download_dialog: {dialog.message!r}")
        if bundle.resume_phase and dialog.type == "beforeunload":
            bundle.record_failure("unexpected_beforeunload_on_resume")
        await dialog.accept()

    page.on("dialog", on_dialog)

    async def on_filechooser(file_chooser) -> None:
        entry = {
            "phase": bundle.phase,
            "resume": bundle.resume_phase,
        }
        bundle.filechooser_log.append(entry)
        print(f"[agent-disk] filechooser ({bundle.phase}, resume={bundle.resume_phase})")
        if bundle.resume_phase:
            bundle.record_failure("unexpected_filechooser_on_resume")
        partial_path.parent.mkdir(parents=True, exist_ok=True)
        if not partial_path.exists():
            partial_path.write_bytes(b"")
        await file_chooser.set_files(str(partial_path))

    page.on("filechooser", on_filechooser)

    def on_request(request: Request) -> None:
        url = request.url
        if "/file/" not in url:
            return
        bundle.log_network(
            {
                "phase": bundle.phase,
                "method": request.method,
                "url": url,
                "headers": dict(request.headers),
            }
        )

    page.on("request", on_request)


async def dismiss_dialogs(page: Page) -> None:
    page.on("dialog", lambda d: d.accept())


async def launch_chrome(p, *, headed: bool = True):
    args = ["--ignore-certificate-errors"]
    try:
        return await p.chromium.launch(channel="chrome", headless=not headed, args=args)
    except Exception as exc:
        print(f"[browser-e2e] channel=chrome failed ({exc}), using bundled Chromium", file=sys.stderr)
        return await p.chromium.launch(headless=not headed, args=args)


async def login(
    page: Page,
    base: str,
    pin: str,
    e2e_opfs: bool = False,
    agent_disk: bool = False,
) -> None:
    entry = base
    if agent_disk:
        entry = f"{base}/?vc_agent_disk=1"
    elif e2e_opfs:
        entry = f"{base}/?vc_e2e=1"
    await page.goto(entry, wait_until="domcontentloaded")
    if e2e_opfs:
        await page.evaluate("() => { try { sessionStorage.setItem('vc_e2e','1'); } catch (e) {} }")
    if agent_disk:
        await page.evaluate(
            "() => { try { sessionStorage.setItem('vc_agent_disk','1'); } catch (e) {} }"
        )
    pin_input = page.locator("#pin")
    if await pin_input.count():
        await pin_input.fill(pin)
        await page.locator("button[type='submit']").click()
        await page.wait_for_load_state("domcontentloaded")


async def idb_checkpoint(page: Page, file_href: str) -> dict:
    return await page.evaluate(
        """async (href) => {
          const key = 'dl:' + href;
          const db = await new Promise((resolve, reject) => {
            const req = indexedDB.open('VoiceCameraTransfer', 1);
            req.onupgradeneeded = () => {
              if (!req.result.objectStoreNames.contains('partial')) {
                req.result.createObjectStore('partial');
              }
            };
            req.onsuccess = () => resolve(req.result);
            req.onerror = () => reject(req.error);
          });
          const rec = await new Promise((resolve, reject) => {
            const tx = db.transaction('partial', 'readonly');
            const r = tx.objectStore('partial').get(key);
            r.onsuccess = () => resolve(r.result || null);
            r.onerror = () => reject(r.error);
          });
          return rec ? {
            mode: rec.mode,
            bytesWritten: rec.bytesWritten || (rec.data && rec.data.byteLength) || 0,
            total: rec.total || null
          } : { mode: null, bytesWritten: 0, total: null };
        }""",
        file_href,
    )


async def idb_clear(page: Page, file_href: str) -> None:
    await page.evaluate(
        """async (href) => {
          const key = 'dl:' + href;
          const db = await new Promise((resolve, reject) => {
            const req = indexedDB.open('VoiceCameraTransfer', 1);
            req.onsuccess = () => resolve(req.result);
            req.onerror = () => reject(req.error);
          });
          await new Promise((resolve, reject) => {
            const tx = db.transaction('partial', 'readwrite');
            tx.objectStore('partial').delete(key);
            tx.oncomplete = () => resolve();
            tx.onerror = () => reject(tx.error);
          });
        }""",
        file_href,
    )


def make_interrupt_handler(interrupt_at: int) -> tuple[Callable[..., object], list[int], list[bool]]:
    delivered = [0]
    blocked = [False]

    async def handler(route: Route, request: Request) -> None:
        url = request.url
        if "/file/" not in url or url.endswith("/complete") or url.endswith("/delete"):
            await route.continue_()
            return
        if request.method != "GET":
            await route.continue_()
            return
        if blocked[0]:
            await route.abort("failed")
            return

        range_hdr = request.headers.get("range", "")
        start = 0
        if range_hdr.lower().startswith("bytes="):
            part = range_hdr.split("=", 1)[1].split("-")[0]
            if part.isdigit():
                start = int(part)

        if start >= interrupt_at:
            await route.continue_()
            return

        fetch_headers = dict(request.headers)
        fetch_headers["Range"] = f"bytes={start}-{interrupt_at - 1}"
        response = await route.fetch(headers=fetch_headers)
        body = await response.body()
        delivered[0] = start + len(body)
        blocked[0] = True
        headers = {k.lower(): v for k, v in response.headers.items()}
        hdrs = dict(response.headers)
        hdrs["content-length"] = str(len(body))
        end = start + len(body) - 1
        total_str = headers.get("content-range", "").split("/")[-1]
        if not total_str or total_str == "*":
            cl = headers.get("content-length")
            pl = headers.get("x-voicecamera-plain-length")
            if pl and pl.isdigit():
                total_str = pl
            elif cl and cl.isdigit():
                total_str = cl
            else:
                total_str = str(max(end + 1, interrupt_at))
        hdrs["content-range"] = f"bytes {start}-{end}/{total_str}"
        status = response.status if response.status == 206 else 206
        await route.fulfill(status=status, headers=hdrs, body=body)

    return handler, delivered, blocked


async def click_download(page: Page, file_name: str) -> str:
    link = page.locator(f"a.file[data-filename='{file_name}']")
    if not await link.count():
        link = page.locator("a.file.vc-dl").filter(has_text=file_name)
    if not await link.count():
        raise RuntimeError(f"file link not found: {file_name}")
    href = await link.first.get_attribute("href")
    if not href:
        raise RuntimeError("missing file href")
    await link.first.wait_for(state="visible", timeout=30_000)
    await link.first.click()
    return href


async def click_download_with_save(
    page: Page,
    file_name: str,
    partial_path: Path,
    bundle: Optional[DebugBundle] = None,
) -> str:
    link = page.locator(f"a.file[data-filename='{file_name}']")
    if not await link.count():
        link = page.locator("a.file.vc-dl").filter(has_text=file_name)
    if not await link.count():
        raise RuntimeError(f"file link not found: {file_name}")
    href = await link.first.get_attribute("href")
    if not href:
        raise RuntimeError("missing file href")
    await link.first.wait_for(state="visible", timeout=30_000)
    partial_path.parent.mkdir(parents=True, exist_ok=True)
    if not partial_path.exists():
        partial_path.write_bytes(b"")
    try:
        async with page.expect_file_chooser(timeout=120_000) as fc_info:
            await link.first.click()
        fc = await fc_info.value
        if bundle:
            bundle.filechooser_log.append(
                {"phase": bundle.phase, "resume": bundle.resume_phase, "path": str(partial_path)}
            )
        await fc.set_files(str(partial_path))
    except Exception as exc:
        if bundle:
            bundle.record_failure(f"save_picker_failed: {exc}")
        raise RuntimeError(f"could not automate Save picker: {exc}") from exc
    return href


async def opfs_partial_bytes(page: Page, file_name: str) -> int:
    temp_name = f"{file_name}.vcpartial"
    try:
        return int(
            await page.evaluate(
                """async (tempName) => {
              try {
                const dir = await navigator.storage.getDirectory();
                const fh = await dir.getFileHandle(tempName, { create: false });
                return (await fh.getFile()).size;
              } catch (e) {
                return 0;
              }
            }""",
                temp_name,
            )
        )
    except Exception as exc:
        if _is_navigation_error(exc):
            return -1
        raise


async def opfs_final_bytes(page: Page, file_name: str) -> int:
    try:
        return int(
            await page.evaluate(
                """async (name) => {
              try {
                const dir = await navigator.storage.getDirectory();
                const fh = await dir.getFileHandle(name, { create: false });
                return (await fh.getFile()).size;
              } catch (e) {
                return 0;
              }
            }""",
                file_name,
            )
        )
    except Exception as exc:
        if _is_navigation_error(exc):
            return -1
        raise


def _is_navigation_error(exc: BaseException) -> bool:
    msg = str(exc)
    return (
        "Execution context was destroyed" in msg
        or "Target page, context or browser has been closed" in msg
        or "frame was detached" in msg
    )


async def recover_page_after_navigation(page: Page) -> None:
    try:
        await page.wait_for_load_state("domcontentloaded", timeout=15_000)
    except Exception:
        pass
    await page.wait_for_timeout(300)


async def wait_partial_bytes(
    page: Page,
    file_name: str,
    min_bytes: int,
    *,
    agent_disk: bool = False,
    timeout_ms: int = 180_000,
) -> int:
    deadline = time.time() + timeout_ms / 1000
    while time.time() < deadline:
        if agent_disk:
            bw = partial_disk_bytes(file_name)
        else:
            bw = await opfs_partial_bytes(page, file_name)
            if bw < 0:
                await recover_page_after_navigation(page)
                continue
        if bw >= min_bytes:
            return bw
        await page.wait_for_timeout(250)
    if agent_disk:
        return partial_disk_bytes(file_name)
    bw = await opfs_partial_bytes(page, file_name)
    return max(bw, 0)


async def wait_final_bytes(
    page: Page,
    file_name: str,
    min_bytes: int,
    *,
    agent_disk: bool = False,
    timeout_ms: int = 300_000,
) -> int:
    deadline = time.time() + timeout_ms / 1000
    while time.time() < deadline:
        if agent_disk:
            path = Path.home() / "Downloads" / file_name
            bw = path.stat().st_size if path.is_file() else 0
        else:
            bw = await opfs_final_bytes(page, file_name)
            if bw < 0:
                await recover_page_after_navigation(page)
                continue
        if bw >= min_bytes:
            return bw
        await page.wait_for_timeout(500)
    if agent_disk:
        path = Path.home() / "Downloads" / file_name
        return path.stat().st_size if path.is_file() else 0
    bw = await opfs_final_bytes(page, file_name)
    if bw < 0:
        await recover_page_after_navigation(page)
        bw = await opfs_final_bytes(page, file_name)
    return max(bw, 0)


async def wait_status(page: Page, pattern: str, timeout_ms: int = 120_000) -> str:
    status = page.locator("#vc-dl-status")
    deadline = time.time() + timeout_ms / 1000
    while time.time() < deadline:
        text = (await status.text_content()) or ""
        if re.search(pattern, text, re.I):
            return text
        await page.wait_for_timeout(250)
    text = (await status.text_content()) or ""
    raise RuntimeError(f"timeout waiting for status /{pattern}/; last={text!r}")


async def manual_pause(msg: str) -> None:
    print(f"\n[manual] {msg}")
    try:
        input("[manual] Press Enter to continue… ")
    except EOFError:
        print("[manual] (non-interactive — continuing)")


async def run_agent_disk_browser(
    phone: Phone,
    base: str,
    file_name: str,
    file_size: int,
    pin: str,
    cycles: int,
    debug_dir: Optional[Path],
) -> None:
    print("[agent-disk] === Chrome real-disk resume test ===")
    always_save = os.environ.get("VC_DEBUG", "") == "1"
    bundle_dir = debug_dir or (
        ROOT / "artifacts" / f"browser-resume-{datetime.now().strftime('%Y%m%d-%H%M%S')}"
    )
    bundle = DebugBundle(bundle_dir, always_save=always_save)
    bundle.meta.update(
        {
            "base": base,
            "file_name": file_name,
            "file_size": file_size,
            "cycles": cycles,
        }
    )
    partial_path = temp_partial_path(file_name)
    if partial_path.exists():
        partial_path.unlink()
    final_path = Path.home() / "Downloads" / file_name
    if final_path.exists():
        final_path.unlink()

    entry = base
    held = 3500
    step = 4500
    pin_current = pin
    href = ""
    error_msg: Optional[str] = None
    mirror = DiskMirrorServer()
    mirror.start()

    async with async_playwright() as p:
        browser = await launch_chrome(p, headed=True)
        context = await browser.new_context(ignore_https_errors=True)
        await bundle.start_trace(context)
        page = await context.new_page()
        wire_agent_page_handlers(page, bundle, partial_path)

        try:
            bundle.set_phase("01-login")
            await login(page, entry, pin_current, e2e_opfs=False, agent_disk=True)
            await bundle.screenshot(page, "01-login")

            bundle.set_phase("02-first-save", resume=False)
            handler, _, _ = make_interrupt_handler(held)
            await page.route("**/file/**", handler)
            href = await click_download(page, file_name)
            bw = await wait_partial_bytes(page, file_name, held, agent_disk=True)
            await page.unroute("**/file/**", handler)
            await bundle.save_idb(page, href, "02-first-save")
            await bundle.screenshot(page, "02-first-save")

            disk_bw = await wait_mirror_size(file_name, bw)
            if bw < held - 500:
                bundle.record_failure(f"partial disk size {bw} < expected ~{held}")
            if disk_bw > 0 and disk_bw < held - 500:
                bundle.record_failure(f"partial mirror size {disk_bw} < expected ~{held}")
            print(f"[agent-disk] cycle 1 partial={bw} disk={disk_bw}")

            for cycle in range(2, cycles + 1):
                phone.stop_server()
                phone.start_server()
                pin_new = phone.resolve_pin_different_from(pin_current)
                held = min(held + step, file_size - 1)
                print(
                    f"[agent-disk] cycle {cycle}/{cycles} held={held} PIN {pin_current}->{pin_new}"
                )

                bundle.set_phase(f"{cycle:02d}-resume-login", resume=True)
                await login(page, entry, pin_new, e2e_opfs=False, agent_disk=True)
                pin_current = pin_new
                prev_bw = bw
                prev_disk = partial_disk_bytes(file_name)
                choosers_before = len(bundle.filechooser_log)

                bundle.set_phase(f"{cycle:02d}-resume-download", resume=True)
                handler, _, _ = make_interrupt_handler(held)
                await page.route("**/file/**", handler)
                await click_download(page, file_name)
                bw = await wait_partial_bytes(page, file_name, held, agent_disk=True)
                await page.unroute("**/file/**", handler)
                await bundle.save_idb(page, href, f"{cycle:02d}-resume")
                await bundle.screenshot(page, f"{cycle:02d}-resume")

                if len(bundle.filechooser_log) > choosers_before:
                    bundle.record_failure("unexpected_filechooser_on_resume")

                disk_bw = await wait_mirror_size(file_name, bw)
                if bw < held - 500:
                    bundle.record_failure(f"partial disk size {bw} < expected ~{held}")
                if bw <= prev_bw:
                    bundle.record_failure(f"partial did not advance ({prev_bw}->{bw})")
                if disk_bw > 0 and disk_bw <= prev_disk:
                    bundle.record_failure(f"partial mirror did not grow ({prev_disk}->{disk_bw})")
                print(f"[agent-disk] cycle {cycle} partial={bw} disk={disk_bw}")

            phone.stop_server()
            phone.start_server()
            pin_new = phone.resolve_pin_different_from(pin_current)
            print(f"[agent-disk] final complete PIN {pin_current}->{pin_new}")
            bundle.set_phase("final-login", resume=True)
            await login(page, entry, pin_new, e2e_opfs=False, agent_disk=True)
            pin_current = pin_new

            bundle.set_phase("final-complete", resume=True)
            choosers_before = len(bundle.filechooser_log)
            await page.unroute("**/file/**")
            await click_download(page, file_name)
            try:
                await wait_final_bytes(page, file_name, file_size - 1024, agent_disk=True, timeout_ms=900_000)
            except Exception as nav_exc:
                if "Execution context was destroyed" not in str(nav_exc):
                    raise
            await asyncio.sleep(2)
            try:
                await bundle.save_idb(page, href, "final-complete")
            except Exception:
                await login(page, entry, pin_new, e2e_opfs=False, agent_disk=True)
                try:
                    await bundle.save_idb(page, href, "final-complete")
                except Exception:
                    pass
            try:
                await bundle.screenshot(page, "final-complete")
            except Exception:
                pass

            if len(bundle.filechooser_log) > choosers_before:
                bundle.record_failure("unexpected_filechooser_on_final_resume")

            if partial_path.exists():
                bundle.record_failure(f"leftover partial file: {partial_path}")
            if not final_path.is_file():
                await asyncio.sleep(2)
            if not final_path.is_file():
                bundle.record_failure(f"final file missing: {final_path}")
            elif final_path.stat().st_size < file_size - 1024:
                bundle.record_failure(
                    f"final file too small: {final_path.stat().st_size} < {file_size}"
                )

            if bundle.failures:
                raise RuntimeError("; ".join(bundle.failures))
            print(f"[agent-disk] OK — completed {file_size} bytes")
        except Exception as exc:
            error_msg = str(exc)
            bundle.set_phase(f"error-{bundle.phase}")
            try:
                await bundle.screenshot(page, "error")
            except Exception:
                pass
            raise
        finally:
            bundle.write_downloads_txt()
            await bundle.stop_trace()
            success = not bundle.failures and error_msg is None
            bundle.finalize(success=success, error=error_msg)
            await context.close()
            await browser.close()
            mirror.stop()


async def run_manual_browser(
    phone: Phone,
    browser_name: str,
    base: str,
    file_name: str,
    file_size: int,
    pin: str,
    cycles: int,
    headed: bool,
) -> None:
    print(f"[manual] === {browser_name} human-visible resume test ===")
    print(f"[manual] URL: {base}")
    print(f"[manual] File: {file_name} ({file_size} bytes)")
    entry = base
    pin_current = pin

    async with async_playwright() as p:
        if browser_name == "chromium":
            browser = await launch_chrome(p, headed=headed)
        elif browser_name == "firefox":
            browser = await p.firefox.launch(headless=not headed)
        else:
            raise RuntimeError(f"unsupported browser: {browser_name}")

        context = await browser.new_context(ignore_https_errors=True)
        page = await context.new_page()
        page.on("console", lambda msg: print(f"[manual] console:{msg.type}:{msg.text}"))
        await dismiss_dialogs(page)

        print(f"[manual] URL (address bar should show): {entry}")
        await login(page, entry, pin_current, e2e_opfs=False)

        await manual_pause(
            f"CYCLE 1 — First download\n"
            f"  URL: {entry}\n"
            f"  PIN on phone: {pin_current}\n"
            f"  1. Click '{file_name}' in the browser\n"
            f"  2. Chrome: Save dialog should default to Downloads (*.vcpartial)\n"
            f"     (NO 'system files' folder error)\n"
            f"  3. Confirm save, wait until progress starts\n"
            f"  4. Interrupt: cancel download or ask operator to stop phone server\n"
            f"  5. Confirm status says 'Interrupted — click again to resume'"
        )
        link = page.locator(f"a.file[data-filename='{file_name}']")
        href = await link.first.get_attribute("href") if await link.count() else ""
        await manual_pause("After interrupt, press Enter (script will restart phone server).")

        for cycle in range(2, cycles + 1):
            phone.stop_server()
            phone.start_server()
            pin_new = phone.resolve_pin_different_from(pin_current)
            print(f"[manual] PIN changed: {pin_current} -> {pin_new}")
            await manual_pause(
                f"CYCLE {cycle}/{cycles} — Resume after server restart\n"
                f"  1. Re-login with PIN {pin_new}\n"
                f"  2. Click '{file_name}' again\n"
                f"  3. Expect: 'Resuming…' with NO save/folder dialog\n"
                f"  4. Interrupt again before complete"
            )
            await login(page, entry, pin_new, e2e_opfs=False)
            pin_current = pin_new
            await manual_pause("After interrupt, press Enter for next cycle.")

        phone.stop_server()
        phone.start_server()
        pin_new = phone.resolve_pin_different_from(pin_current)
        print(f"[manual] Final PIN: {pin_current} -> {pin_new}")
        await manual_pause(
            f"FINAL — Complete download\n"
            f"  1. Re-login with PIN {pin_new}\n"
            f"  2. Click '{file_name}' — should resume and finish\n"
            f"  3. Check ~/Downloads for final file (no .vcpartial left)\n"
            f"  4. DevTools → Application → IndexedDB: only meta:downloadsDir may remain"
        )
        await login(page, entry, pin_new, e2e_opfs=False)
        await manual_pause("Verify file in Downloads, then press Enter to close browser.")
        if href:
            cp = await idb_checkpoint(page, href)
            print(f"[manual] IDB checkpoint after complete: {cp}")
        downloads = Path.home() / "Downloads"
        partials = list(downloads.glob("*.vcpartial")) if downloads.is_dir() else []
        finals = list(downloads.glob(file_name)) if downloads.is_dir() else []
        print(f"[manual] ~/Downloads/*.vcpartial count: {len(partials)}")
        print(f"[manual] ~/Downloads/{file_name} exists: {any(p.name == file_name for p in finals)}")

        await context.close()
        await browser.close()
    print(f"[manual] {browser_name} checklist complete")


async def run_browser_matrix(
    phone: Phone,
    browser_name: str,
    base: str,
    file_name: str,
    file_size: int,
    pin: str,
    cycles: int,
    use_e2e_opfs: bool,
    headed: bool = False,
) -> None:
    print(f"[browser-e2e] === {browser_name} resume test ===")
    entry = f"{base}/?vc_e2e=1"
    held = 3500
    step = 4500
    pin_current = pin

    async with async_playwright() as p:
        if browser_name == "chromium":
            browser = await p.chromium.launch(
                headless=not headed,
                args=["--ignore-certificate-errors"],
            )
        elif browser_name == "firefox":
            browser = await p.firefox.launch(headless=not headed)
        else:
            raise RuntimeError(f"unsupported browser: {browser_name}")

        context = await browser.new_context(ignore_https_errors=True)
        page = await context.new_page()
        page.on("console", lambda msg: print(f"[browser-e2e] console:{msg.type}:{msg.text}"))
        await dismiss_dialogs(page)

        await login(page, entry, pin_current, e2e_opfs=True)

        handler, delivered, blocked = make_interrupt_handler(held)
        await page.route("**/file/**", handler)
        href = await click_download(page, file_name)
        bw = await wait_partial_bytes(page, file_name, held)
        await page.unroute("**/file/**", handler)

        if bw < held - 500:
            raise RuntimeError(f"{browser_name}: partial size {bw} < expected ~{held}")
        print(f"[browser-e2e] {browser_name} cycle 1 interrupt partial={bw}")

        for cycle in range(2, cycles + 1):
            phone.stop_server()
            phone.start_server()
            pin_new = phone.resolve_pin_different_from(pin_current)
            held = min(held + step, file_size - 1)
            print(f"[browser-e2e] {browser_name} cycle {cycle}/{cycles} held={held} PIN {pin_current}->{pin_new}")

            await login(page, entry, pin_new, e2e_opfs=True)

            pin_current = pin_new
            prev_bw = bw

            pre_restart_bw = await opfs_partial_bytes(page, file_name)
            if pre_restart_bw < prev_bw - 500:
                raise RuntimeError(
                    f"{browser_name}: partial lost after server/PIN restart "
                    f"({prev_bw}->{pre_restart_bw})"
                )

            handler, delivered, blocked = make_interrupt_handler(held)
            await page.route("**/file/**", handler)
            await click_download(page, file_name)
            bw = await wait_partial_bytes(page, file_name, held)
            await page.unroute("**/file/**", handler)

            if bw < held - 500:
                raise RuntimeError(f"{browser_name}: partial size {bw} < expected ~{held}")
            if bw <= prev_bw:
                raise RuntimeError(f"{browser_name}: partial did not advance ({prev_bw}->{bw})")
            print(f"[browser-e2e] {browser_name} cycle {cycle} partial={bw}")

        phone.stop_server()
        phone.start_server()
        pin_new = phone.resolve_pin_different_from(pin_current)
        print(f"[browser-e2e] {browser_name} final complete PIN {pin_current}->{pin_new}")
        await login(page, entry, pin_new, e2e_opfs=True)
        pin_current = pin_new

        await page.unroute("**/file/**")
        await click_download(page, file_name)
        try:
            await wait_status(page, r"Saved", timeout_ms=900_000)
        except RuntimeError:
            pass
        await recover_page_after_navigation(page)
        final_bw = await wait_final_bytes(page, file_name, file_size - 1024, timeout_ms=900_000)
        if final_bw < file_size - 1024:
            # Download may have finished during navigation before OPFS poll caught it.
            await recover_page_after_navigation(page)
            final_bw = await wait_final_bytes(page, file_name, file_size - 1024, timeout_ms=120_000)

        partial_bw = await opfs_partial_bytes(page, file_name)
        if partial_bw < 0:
            partial_bw = 0
        if partial_bw > 0:
            raise RuntimeError(f"{browser_name}: partial file not cleared after complete ({partial_bw} bytes)")
        if final_bw < file_size - 1024:
            raise RuntimeError(f"{browser_name}: final file too small ({final_bw} < {file_size})")
        print(f"[browser-e2e] {browser_name} OK — completed {final_bw} bytes")

        await context.close()
        await browser.close()


async def clear_idb_all(page: Page) -> None:
    await page.evaluate(
        """async () => {
          const db = await new Promise((resolve, reject) => {
            const req = indexedDB.open('VoiceCameraTransfer', 1);
            req.onupgradeneeded = () => {
              if (!req.result.objectStoreNames.contains('partial')) {
                req.result.createObjectStore('partial');
              }
            };
            req.onsuccess = () => resolve(req.result);
            req.onerror = () => reject(req.error);
          });
          await new Promise((resolve, reject) => {
            const tx = db.transaction('partial', 'readwrite');
            tx.objectStore('partial').clear();
            tx.oncomplete = () => resolve();
            tx.onerror = () => reject(tx.error);
          });
        }"""
    )


async def clear_idb_partial_handles(page: Page, file_name: str) -> None:
    """Simulate stale IDB file handle (partial still on disk)."""
    temp_name = f"{file_name}.vcpartial"
    await page.evaluate(
        """async ([partialKey]) => {
          const db = await new Promise((resolve, reject) => {
            const req = indexedDB.open('VoiceCameraTransfer', 1);
            req.onupgradeneeded = () => {
              if (!req.result.objectStoreNames.contains('partial')) {
                req.result.createObjectStore('partial');
              }
            };
            req.onsuccess = () => resolve(req.result);
            req.onerror = () => reject(req.error);
          });
          await new Promise((resolve, reject) => {
            const tx = db.transaction('partial', 'readwrite');
            tx.objectStore('partial').delete(partialKey);
            tx.oncomplete = () => resolve();
            tx.onerror = () => reject(tx.error);
          });
        }""",
        [f"file:partial:{temp_name}"],
    )


async def click_resume_if_visible(page: Page, file_name: str) -> bool:
    resume_btn = page.locator(
        f"li.file-row:has(a.file[data-filename='{file_name}']) .vc-resume-btn"
    )
    if await resume_btn.count():
        await resume_btn.first.click()
        return True
    return False


async def wait_file_list_ready(page: Page, file_name: str, timeout_ms: int = 60_000) -> None:
    link = page.locator(f"a.file[data-filename='{file_name}']")
    await link.first.wait_for(state="visible", timeout=timeout_ms)


async def wait_file_rows(page: Page, min_rows: int = 1, timeout_ms: int = 60_000) -> int:
    deadline = time.time() + timeout_ms / 1000
    while time.time() < deadline:
        if await page.locator("#pin").count():
            return 0
        rows = page.locator("li.file-row")
        count = await rows.count()
        if count >= min_rows:
            return count
        await page.wait_for_timeout(250)
    return await page.locator("li.file-row").count()


async def login_file_list(
    page: Page,
    phone: Phone,
    base: str,
    pin: str,
    *,
    e2e_opfs: bool = False,
    agent_disk: bool = False,
    min_rows: int = 1,
    sample_file: str = "",
) -> str:
    """Login and wait for the file list; refresh PIN from phone UI if still on login."""
    wait_phone_https_ready(base, pin)
    await login(page, base, pin, e2e_opfs=e2e_opfs, agent_disk=agent_disk)
    if await page.locator("#pin").count():
        pin = phone.resolve_pin()
        wait_phone_https_ready(base, pin)
        await login(page, base, pin, e2e_opfs=e2e_opfs, agent_disk=agent_disk)
    if sample_file:
        await wait_file_list_ready(page, sample_file)
    else:
        await wait_file_rows(page, min_rows=min_rows)
    return pin


async def resume_after_server_restart(
    page: Page,
    base: str,
    pin: str,
    file_name: str,
    held: int,
    *,
    agent_disk: bool = True,
    max_attempts: int = 3,
) -> int:
    """Click Resume/Download with retry — server restart can cause transient Failed to fetch."""
    last_bw = partial_disk_bytes(file_name) if agent_disk else 0
    for attempt in range(max_attempts):
        wait_phone_https_ready(base, pin)
        if attempt > 0:
            await login(page, base, pin, e2e_opfs=False, agent_disk=True)
            await wait_file_list_ready(page, file_name)
        handler, _, _ = make_interrupt_handler(held)
        await page.route("**/file/**", handler)
        start_bw = partial_disk_bytes(file_name) if agent_disk else last_bw
        bw = start_bw
        for click in range(3):
            await human_resume_or_download(page, file_name)
            bw = await wait_partial_bytes(
                page, file_name, held, agent_disk=agent_disk, timeout_ms=60_000
            )
            if bw >= held - 500:
                break
            if bw > start_bw:
                break
            if click + 1 < 3:
                print(
                    f"[agent-chaos] resume click {click + 1} stalled at {bw} "
                    f"(want ~{held}), clicking again …"
                )
                await page.wait_for_timeout(1500)
        await page.unroute("**/file/**", handler)
        if bw >= held - 500:
            return bw
        if bw > last_bw:
            return bw
        if attempt + 1 < max_attempts:
            print(
                f"[agent-chaos] resume attempt {attempt + 1} stalled at {bw} "
                f"(want ~{held}), retrying …"
            )
            await page.wait_for_timeout(2000)
        last_bw = bw
    return last_bw


async def human_resume_or_download(page: Page, file_name: str) -> str:
    """Like a user: Resume button if shown, else Download link."""
    if await click_resume_if_visible(page, file_name):
        link = page.locator(f"a.file[data-filename='{file_name}']").first
        href = await link.get_attribute("href")
        return href or ""
    return await click_download(page, file_name)


async def hard_refresh_listing(page: Page, base: str, file_name: str, pin: str) -> None:
    await page.goto(f"{base}/?vc_agent_disk=1", wait_until="domcontentloaded")
    await page.evaluate(
        "() => { try { sessionStorage.setItem('vc_agent_disk','1'); } catch (e) {} }"
    )
    pin_input = page.locator("#pin")
    if await pin_input.count():
        await pin_input.fill(pin)
        await page.locator("button[type='submit']").click()
        await page.wait_for_load_state("domcontentloaded")
    await wait_file_list_ready(page, file_name)
    await page.wait_for_timeout(500)


async def run_agent_chaos_resume(
    phone: Phone,
    base: str,
    file_name: str,
    file_size: int,
    pin: str,
    cycles: int,
    debug_dir: Optional[Path],
) -> None:
    """
    Agent-driven chaos test: multiple HTTPS server stops, new PINs, hard refresh,
    stale IDB handles, Resume-button clicks — simulates real user recovery.
    """
    print("[agent-chaos] === Chrome chaos resume test (server/PIN/interrupt cycles) ===")
    always_save = os.environ.get("VC_DEBUG", "") == "1"
    bundle_dir = debug_dir or (
        ROOT / "artifacts" / f"browser-chaos-{datetime.now().strftime('%Y%m%d-%H%M%S')}"
    )
    bundle = DebugBundle(bundle_dir, always_save=always_save)
    bundle.meta.update(
        {
            "test": "agent_chaos_resume",
            "base": base,
            "file_name": file_name,
            "file_size": file_size,
            "cycles": cycles,
        }
    )
    partial_path = temp_partial_path(file_name)
    if partial_path.exists():
        partial_path.unlink()
    final_path = Path.home() / "Downloads" / file_name
    if final_path.exists():
        final_path.unlink()

    entry = base
    held = 3500
    step = 4500
    pin_current = pin
    href = ""
    error_msg: Optional[str] = None
    mirror = DiskMirrorServer()
    mirror.start()

    async with async_playwright() as p:
        browser = await launch_chrome(p, headed=True)
        context = await browser.new_context(ignore_https_errors=True)
        await bundle.start_trace(context, light=True)
        page = await context.new_page()
        wire_agent_page_handlers(page, bundle, partial_path)

        try:
            bundle.set_phase("01-login")
            wait_phone_https_ready(entry, pin_current)
            await login(page, entry, pin_current, e2e_opfs=False, agent_disk=True)
            await wait_file_list_ready(page, file_name)
            await bundle.screenshot(page, "01-login")

            bundle.set_phase("02-first-save", resume=False)
            handler, _, _ = make_interrupt_handler(held)
            await page.route("**/file/**", handler)
            href = await click_download(page, file_name)
            bw = await wait_partial_bytes(page, file_name, held, agent_disk=True)
            await page.unroute("**/file/**", handler)
            await bundle.save_idb(page, href, "02-first-save")
            await bundle.screenshot(page, "02-first-save")
            print(f"[agent-chaos] first partial={bw}", flush=True)

            for cycle in range(2, cycles + 1):
                phone.stop_server()
                phone.start_server()
                pin_new = phone.resolve_pin_different_from(pin_current)
                held = min(held + step, file_size - 1)
                print(
                    f"[agent-chaos] cycle {cycle}/{cycles} held={held} PIN {pin_current}->{pin_new}"
                )

                bundle.set_phase(f"{cycle:02d}-server-restart", resume=True)
                pin_current = pin_new

                bundle.set_phase(f"{cycle:02d}-resume-login", resume=True)
                await login(page, entry, pin_current, e2e_opfs=False, agent_disk=True)
                await wait_file_list_ready(page, file_name)

                if cycle % 2 == 0:
                    bundle.set_phase(f"{cycle:02d}-hard-refresh", resume=True)
                    await page.reload(wait_until="domcontentloaded")
                    await page.evaluate(
                        "() => { try { sessionStorage.setItem('vc_agent_disk','1'); } catch (e) {} }"
                    )
                    pin_input = page.locator("#pin")
                    if await pin_input.count():
                        await pin_input.fill(pin_current)
                        await page.locator("button[type='submit']").click()
                        await page.wait_for_load_state("domcontentloaded")
                    await wait_file_list_ready(page, file_name)

                if cycle % 3 == 0:
                    bundle.set_phase(f"{cycle:02d}-stale-idb", resume=True)
                    await clear_idb_partial_handles(page, file_name)
                    print(f"[agent-chaos] cycle {cycle}: cleared IDB partial handle (disk kept)")

                await bundle.screenshot(page, f"{cycle:02d}-before-resume")
                prev_bw = bw
                prev_disk = partial_disk_bytes(file_name)
                choosers_before = len(bundle.filechooser_log)

                bundle.set_phase(f"{cycle:02d}-resume-download", resume=True)
                bw = await resume_after_server_restart(
                    page, entry, pin_current, file_name, held, agent_disk=True
                )
                if href:
                    await bundle.save_idb(page, href, f"{cycle:02d}-resume")
                await bundle.screenshot(page, f"{cycle:02d}-resume")

                if len(bundle.filechooser_log) > choosers_before:
                    bundle.record_failure("unexpected_filechooser_on_resume")

                disk_bw = await wait_mirror_size(file_name, bw)
                if bw < held - 500:
                    bundle.record_failure(f"partial disk size {bw} < expected ~{held}")
                if bw <= prev_bw:
                    bundle.record_failure(f"partial did not advance ({prev_bw}->{bw})")
                if disk_bw > 0 and disk_bw <= prev_disk:
                    bundle.record_failure(f"partial mirror did not grow ({prev_disk}->{disk_bw})")
                print(f"[agent-chaos] cycle {cycle} partial={bw} disk={disk_bw}")

            phone.stop_server()
            phone.start_server()
            pin_new = phone.resolve_pin_different_from(pin_current)
            print(f"[agent-chaos] final complete PIN {pin_current}->{pin_new}", flush=True)
            bundle.set_phase("final-login", resume=True)
            wait_phone_https_ready(entry, pin_new)
            await login(page, entry, pin_new, e2e_opfs=False, agent_disk=True)
            await wait_file_list_ready(page, file_name)
            pin_current = pin_new

            bundle.set_phase("final-complete", resume=True)
            choosers_before = len(bundle.filechooser_log)
            await page.unroute("**/file/**")
            await human_resume_or_download(page, file_name)
            try:
                await wait_final_bytes(
                    page, file_name, file_size - 1024, agent_disk=True, timeout_ms=900_000
                )
            except Exception as nav_exc:
                if "Execution context was destroyed" not in str(nav_exc):
                    raise
            # Retry once if final download interrupted (network/server race)
            if not final_path.is_file() or final_path.stat().st_size < file_size - 1024:
                print("[agent-chaos] final download incomplete, retrying once …")
                await login(page, entry, pin_current, e2e_opfs=False, agent_disk=True)
                await wait_file_list_ready(page, file_name)
                await human_resume_or_download(page, file_name)
                await wait_final_bytes(
                    page, file_name, file_size - 1024, agent_disk=True, timeout_ms=900_000
                )
            await asyncio.sleep(2)
            try:
                await bundle.screenshot(page, "final-complete")
            except Exception:
                pass

            if len(bundle.filechooser_log) > choosers_before:
                bundle.record_failure("unexpected_filechooser_on_final_resume")
            if partial_path.exists():
                bundle.record_failure(f"leftover partial file: {partial_path}")
            if not final_path.is_file():
                bundle.record_failure(f"final file missing: {final_path}")
            elif final_path.stat().st_size < file_size - 1024:
                bundle.record_failure(
                    f"final file too small: {final_path.stat().st_size} < {file_size}"
                )

            if bundle.failures:
                raise RuntimeError("; ".join(bundle.failures))
            print(f"[agent-chaos] OK — completed {file_size} bytes after {cycles} chaos cycles")
        except Exception as exc:
            error_msg = str(exc)
            bundle.set_phase(f"error-{bundle.phase}")
            try:
                await bundle.screenshot(page, "error")
            except Exception:
                pass
            raise
        finally:
            bundle.write_downloads_txt()
            await bundle.stop_trace()
            success = not bundle.failures and error_msg is None
            bundle.finalize(success=success, error=error_msg)
            await context.close()
            await browser.close()
            mirror.stop()


async def seed_opfs_final_size(page: Page, file_name: str, file_size: int) -> None:
    await page.evaluate(
        """async ([name, size]) => {
          const dir = await navigator.storage.getDirectory();
          const fh = await dir.getFileHandle(name, { create: true });
          const w = await fh.createWritable();
          if (typeof w.truncate !== 'function') {
            throw new Error('truncate not supported in this browser');
          }
          await w.truncate(size);
          await w.close();
        }""",
        [file_name, file_size],
    )



async def export_opfs_partial(page: Page, file_name: str) -> list[int]:
    temp_name = f"{file_name}.vcpartial"
    return await page.evaluate(
        """async (tempName) => {
          const dir = await navigator.storage.getDirectory();
          const fh = await dir.getFileHandle(tempName, { create: false });
          const buf = await (await fh.getFile()).arrayBuffer();
          return Array.from(new Uint8Array(buf));
        }""",
        temp_name,
    )


async def import_opfs_partial(page: Page, file_name: str, data: list[int]) -> None:
    temp_name = f"{file_name}.vcpartial"
    await page.evaluate(
        """async ([tempName, bytes]) => {
          const dir = await navigator.storage.getDirectory();
          const fh = await dir.getFileHandle(tempName, { create: true });
          const w = await fh.createWritable();
          await w.write(new Uint8Array(bytes));
          await w.close();
        }""",
        [temp_name, data],
    )


async def seed_file_mode_final_handle(page: Page, file_name: str, file_size: int) -> None:
    """Seed IDB final handle + vc_final cache (simulates Linux file mode after download)."""
    await page.evaluate(
        """async ([name, size]) => {
          const dir = await navigator.storage.getDirectory();
          const fh = await dir.getFileHandle(name, { create: true });
          const w = await fh.createWritable();
          if (typeof w.truncate === 'function') await w.truncate(size);
          await w.close();
          const db = await new Promise((resolve, reject) => {
            const req = indexedDB.open('VoiceCameraTransfer', 1);
            req.onupgradeneeded = () => {
              if (!req.result.objectStoreNames.contains('partial')) {
                req.result.createObjectStore('partial');
              }
            };
            req.onsuccess = () => resolve(req.result);
            req.onerror = () => reject(req.error);
          });
          await new Promise((resolve, reject) => {
            const tx = db.transaction('partial', 'readwrite');
            tx.objectStore('partial').put(fh, 'file:final:' + name);
            tx.oncomplete = () => resolve();
            tx.onerror = () => reject(tx.error);
          });
          localStorage.setItem('vc_final:' + name, JSON.stringify({ size, savedAt: Date.now() }));
        }""",
        [file_name, file_size],
    )


async def seed_file_mode_final_cache(page: Page, file_name: str, file_size: int) -> None:
    """Seed vc_final cache only (orphan complete — no IDB handle)."""
    await page.evaluate(
        """([name, size]) => {
          localStorage.setItem('vc_final:' + name, JSON.stringify({ size, savedAt: Date.now() }));
        }""",
        [file_name, file_size],
    )


async def run_file_mode_complete_skip_test(
    phone: Phone,
    base: str,
    file_name: str,
    file_size: int,
    pin: str,
) -> None:
    print("[disk-only] === file mode complete skip (IDB final handle + cache) ===")
    async with async_playwright() as p:
        browser = await p.chromium.launch(
            headless=True,
            args=["--ignore-certificate-errors"],
        )
        context = await browser.new_context(ignore_https_errors=True)
        page = await context.new_page()
        await dismiss_dialogs(page)
        await login(page, base, pin, e2e_opfs=False)
        await seed_file_mode_final_handle(page, file_name, file_size)
        get_count = {"n": 0}

        def on_request(request: Request) -> None:
            if request.method == "GET" and "/file/" in request.url and not request.url.endswith(
                ("/complete", "/delete")
            ):
                get_count["n"] += 1

        page.on("request", on_request)
        await click_download(page, file_name)
        status = await wait_status(page, r"Already on disk")
        if get_count["n"] > 0:
            raise RuntimeError(f"file mode skip: expected no file GET, got {get_count['n']}")
        print(f"[disk-only] file mode complete skip OK: {status.strip()}")
        await context.close()
        await browser.close()


async def run_disk_deleted_final_test(
    phone: Phone,
    base: str,
    file_name: str,
    file_size: int,
    pin: str,
) -> None:
    """Final file removed from disk → probe must not skip; download restarts."""
    print("[disk-only] === deleted final file re-download ===")
    entry = f"{base}/?vc_e2e=1"
    async with async_playwright() as p:
        browser = await p.chromium.launch(
            headless=True,
            args=["--ignore-certificate-errors"],
        )
        context = await browser.new_context(ignore_https_errors=True)
        page = await context.new_page()
        await dismiss_dialogs(page)
        await login(page, entry, pin, e2e_opfs=True)
        await seed_opfs_final_size(page, file_name, file_size)
        await page.evaluate(
            """async (name) => {
          const dir = await navigator.storage.getDirectory();
          try { await dir.removeEntry(name); } catch (e) {}
        }""",
            file_name,
        )
        get_count = {"n": 0}

        def on_request(request: Request) -> None:
            if request.method == "GET" and "/file/" in request.url and not request.url.endswith(
                ("/complete", "/delete")
            ):
                get_count["n"] += 1

        page.on("request", on_request)
        await click_download(page, file_name)
        try:
            status = await wait_status(page, r"Already on disk", timeout_ms=3000)
            raise RuntimeError(f"deleted final: should not skip, got: {status.strip()}")
        except RuntimeError as exc:
            if "should not skip" in str(exc):
                raise
        if get_count["n"] < 1:
            raise RuntimeError("deleted final: expected file GET to start download")
        print(f"[disk-only] deleted final OK: download started (GET x{get_count['n']})")
        await context.close()
        await browser.close()


async def run_partial_complete_test(
    phone: Phone,
    base: str,
    file_name: str,
    file_size: int,
    pin: str,
) -> None:
    """Full-size .vcpartial must not show Already on disk; should finalize."""
    print("[disk-only] === partial complete (full .vcpartial, no .mp4) ===")
    entry = f"{base}/?vc_e2e=1"
    temp_name = f"{file_name}.vcpartial"
    async with async_playwright() as p:
        browser = await p.chromium.launch(
            headless=True,
            args=["--ignore-certificate-errors"],
        )
        context = await browser.new_context(ignore_https_errors=True)
        page = await context.new_page()
        await dismiss_dialogs(page)
        await login(page, entry, pin, e2e_opfs=True)
        await seed_opfs_final_size(page, temp_name, file_size)
        get_count = {"n": 0}

        def on_request(request: Request) -> None:
            if request.method == "GET" and "/file/" in request.url and not request.url.endswith(
                ("/complete", "/delete")
            ):
                get_count["n"] += 1

        page.on("request", on_request)
        await click_download(page, file_name)
        try:
            status = await wait_status(page, r"Already on disk", timeout_ms=3000)
            raise RuntimeError(f"partial complete: must not skip, got: {status.strip()}")
        except RuntimeError as exc:
            if "must not skip" in str(exc):
                raise
        try:
            status = await wait_status(page, r"Saved", timeout_ms=15000)
            print(f"[disk-only] partial complete OK: {status.strip()} (GET x{get_count['n']})")
        except Exception:
            has_final = await page.evaluate(
                """async (name) => {
              try {
                const dir = await navigator.storage.getDirectory();
                await dir.getFileHandle(name, { create: false });
                return true;
              } catch (e) { return false; }
            }""",
                file_name,
            )
            if not has_final:
                raise RuntimeError("partial complete: expected Saved status or final file in OPFS")
            print(f"[disk-only] partial complete OK: final file present (GET x{get_count['n']})")
        await context.close()
        await browser.close()


async def run_empty_final_partial_resume_test(
    phone: Phone,
    base: str,
    file_name: str,
    file_size: int,
    pin: str,
) -> None:
    """Empty .mp4 + in-progress .vcpartial must resume, not wrong_final."""
    print("[disk-only] === empty final + partial resume ===")
    entry = f"{base}/?vc_e2e=1"
    held = 3500
    async with async_playwright() as p:
        browser = await p.chromium.launch(
            headless=True,
            args=["--ignore-certificate-errors"],
        )
        context = await browser.new_context(ignore_https_errors=True)
        page = await context.new_page()
        await dismiss_dialogs(page)
        await login(page, entry, pin, e2e_opfs=True)
        await seed_opfs_final_size(page, file_name, 0)
        await import_opfs_partial(page, file_name, [0] * held)
        handler, _, _ = make_interrupt_handler(min(held + 4500, file_size - 1))
        await page.route("**/file/**", handler)
        await click_download(page, file_name)
        bw = await wait_partial_bytes(page, file_name, held + 2000)
        await page.unroute("**/file/**", handler)
        if bw <= held:
            raise RuntimeError(f"empty final resume: partial did not advance ({held}->{bw})")
        print(f"[disk-only] empty final + partial resume OK: {held} -> {bw}")
        await context.close()
        await browser.close()


async def run_disk_skip_test(
    phone: Phone,
    base: str,
    file_name: str,
    file_size: int,
    pin: str,
) -> None:
    print("[disk-only] === disk skip test (final file on disk) ===")
    entry = f"{base}/?vc_e2e=1"
    async with async_playwright() as p:
        browser = await p.chromium.launch(
            headless=True,
            args=["--ignore-certificate-errors"],
        )
        context = await browser.new_context(ignore_https_errors=True)
        page = await context.new_page()
        await dismiss_dialogs(page)
        await login(page, entry, pin, e2e_opfs=True)
        await seed_opfs_final_size(page, file_name, file_size)
        get_count = {"n": 0}

        def on_request(request: Request) -> None:
            if request.method == "GET" and "/file/" in request.url and not request.url.endswith(
                ("/complete", "/delete")
            ):
                get_count["n"] += 1

        page.on("request", on_request)
        await click_download(page, file_name)
        status = await wait_status(page, r"Already on disk")
        if get_count["n"] > 0:
            raise RuntimeError(f"disk skip: expected no file GET, got {get_count['n']}")
        print(f"[disk-only] disk skip OK: {status.strip()}")
        await context.close()
        await browser.close()


async def run_orphan_partial_test(
    phone: Phone,
    base: str,
    file_name: str,
    file_size: int,
    pin: str,
) -> None:
    print("[disk-only] === orphan partial test (IDB cleared, partial on disk) ===")
    entry = f"{base}/?vc_e2e=1"
    held = 3500
    async with async_playwright() as p:
        browser = await p.chromium.launch(
            headless=True,
            args=["--ignore-certificate-errors"],
        )
        context = await browser.new_context(ignore_https_errors=True)
        page = await context.new_page()
        await dismiss_dialogs(page)
        await login(page, entry, pin, e2e_opfs=True)
        handler, _, _ = make_interrupt_handler(held)
        await page.route("**/file/**", handler)
        await click_download(page, file_name)
        bw1 = await wait_partial_bytes(page, file_name, held)
        await page.unroute("**/file/**", handler)
        await clear_idb_all(page)
        pre = await opfs_partial_bytes(page, file_name)
        if pre < held - 500:
            raise RuntimeError(f"orphan setup: partial {pre} < ~{held}")
        handler2, _, _ = make_interrupt_handler(min(held + 4500, file_size - 1))
        await page.route("**/file/**", handler2)
        await click_download(page, file_name)
        bw2 = await wait_partial_bytes(page, file_name, held + 2000)
        await page.unroute("**/file/**", handler2)
        if bw2 <= bw1:
            raise RuntimeError(f"orphan partial: did not advance ({bw1}->{bw2})")
        print(f"[disk-only] orphan partial OK: {bw1} -> {bw2}")
        await context.close()
        await browser.close()


async def run_cross_browser_disk_test(
    base: str,
    file_name: str,
    file_size: int,
    pin: str,
    jar: Path,
) -> None:
    """Simulates cross-browser resume: profile A partial copied to profile B disk."""
    print("[disk-only] === cross-session disk partial (profile A -> profile B) ===")
    entry = f"{base}/?vc_e2e=1"
    held_a = min(8000, file_size - 1)
    held_b = min(12500, file_size - 1)

    async with async_playwright() as p:
        browser = await p.chromium.launch(
            headless=True,
            args=["--ignore-certificate-errors"],
        )

        ctx_a = await browser.new_context(ignore_https_errors=True)
        page_a = await ctx_a.new_page()
        await dismiss_dialogs(page_a)
        await login(page_a, entry, pin, e2e_opfs=True)
        handler, _, _ = make_interrupt_handler(held_a)
        await page_a.route("**/file/**", handler)
        await click_download(page_a, file_name)
        bw_a = await wait_partial_bytes(page_a, file_name, held_a)
        await page_a.unroute("**/file/**", handler)
        partial_bytes = await export_opfs_partial(page_a, file_name)
        await ctx_a.close()
        print(f"[disk-only] profile A partial: {bw_a} bytes")

        ctx_b = await browser.new_context(ignore_https_errors=True)
        page_b = await ctx_b.new_page()
        await dismiss_dialogs(page_b)
        await login(page_b, entry, pin, e2e_opfs=True)
        await import_opfs_partial(page_b, file_name, partial_bytes)
        pre_b = await opfs_partial_bytes(page_b, file_name)
        if pre_b < held_a - 500:
            await ctx_b.close()
            await browser.close()
            raise RuntimeError(f"cross-session: profile B import {pre_b} < ~{held_a}")
        handler2, _, _ = make_interrupt_handler(held_b)
        await page_b.route("**/file/**", handler2)
        await click_download(page_b, file_name)
        bw_b = await wait_partial_bytes(page_b, file_name, held_b)
        await page_b.unroute("**/file/**", handler2)
        await ctx_b.close()
        await browser.close()
        if bw_b <= pre_b:
            raise RuntimeError(f"cross-session: profile B did not advance ({pre_b}->{bw_b})")
        if bw_b < held_b - 500:
            raise RuntimeError(f"cross-session: profile B partial {bw_b} < ~{held_b}")
        print(f"[disk-only] cross-session OK: profile A {bw_a} -> profile B {bw_b}")


async def run_resume_before_reconnect_test(
    phone: Phone,
    base: str,
    file_name: str,
    file_size: int,
    pin: str,
) -> str:
    """TC-RESUME-006: Resume while server down must not break later resume."""
    print("[backlog] === resume before server reconnect ===")
    held = min(3500, max(1000, file_size // 4))
    partial_path = temp_partial_path(file_name)
    final_path = Path.home() / "Downloads" / file_name
    for path in (partial_path, final_path):
        if path.is_file():
            path.unlink()

    unreachable_dialog = {"seen": False, "fatal": False}
    mirror = DiskMirrorServer()
    mirror.start()
    pin_current = pin

    async with async_playwright() as p:
        browser = await launch_chrome(p, headed=True)
        context = await browser.new_context(ignore_https_errors=True)
        page = await context.new_page()

        async def on_dialog(dialog) -> None:
            msg = dialog.message or ""
            print(f"[backlog] dialog: {msg[:120]}", flush=True)
            if re.search(r"Cannot reach|unreachable|not ready", msg, re.I):
                unreachable_dialog["seen"] = True
            if re.search(r"Download failed", msg, re.I) and not re.search(
                r"Cannot reach|unreachable|Interrupted", msg, re.I
            ):
                unreachable_dialog["fatal"] = True
            await dialog.accept()

        page.on("dialog", on_dialog)

        try:
            await login(page, base, pin, e2e_opfs=False, agent_disk=True)
            await wait_file_list_ready(page, file_name)
            handler, _, _ = make_interrupt_handler(held)
            await page.route("**/file/**", handler)
            await click_download(page, file_name)
            bw = await wait_partial_bytes(page, file_name, held, agent_disk=True)
            await page.unroute("**/file/**", handler)
            if bw < held - 500:
                raise RuntimeError(f"initial partial too small: {bw} < ~{held}")

            phone.stop_server()
            await page.wait_for_timeout(1500)
            pre_bw = partial_disk_bytes(file_name)
            await human_resume_or_download(page, file_name)
            await page.wait_for_timeout(1000)

            if not unreachable_dialog["seen"]:
                raise RuntimeError(
                    "expected unreachable-phone dialog when resuming with server down"
                )
            if unreachable_dialog["fatal"]:
                raise RuntimeError("fatal Download failed dialog while server down")
            post_bw = partial_disk_bytes(file_name)
            if post_bw < pre_bw - 64:
                raise RuntimeError(f"partial shrank after failed resume: {pre_bw}->{post_bw}")

            phone.start_server()
            pin_new = phone.resolve_pin_different_from(pin_current)
            pin_current = pin_new
            wait_phone_https_ready(base, pin_current)
            await login(page, base, pin_current, e2e_opfs=False, agent_disk=True)
            await wait_file_list_ready(page, file_name)

            handler2, _, _ = make_interrupt_handler(file_size - 1)
            await page.route("**/file/**", handler2)
            await human_resume_or_download(page, file_name)
            bw2 = await wait_partial_bytes(
                page, file_name, file_size - 1024, agent_disk=True, timeout_ms=300_000
            )
            await page.unroute("**/file/**", handler2)
            if bw2 <= post_bw:
                raise RuntimeError(
                    f"resume after reconnect did not advance partial ({post_bw}->{bw2})"
                )
            print(f"[backlog] resume-before-reconnect OK: {pre_bw} -> {post_bw} (down) -> {bw2}")
            return pin_current
        finally:
            await context.close()
            await browser.close()
            mirror.stop()
    return pin_current


async def curl_listed_file_count(base: str, pin: str) -> int:
    jar = Path("/tmp/vc-per-row-count.jar")
    try:
        curl_auth(base, pin, jar)
        cp = subprocess.run(
            ["curl", "-skL", "-b", str(jar), f"{base}/"],
            capture_output=True,
            text=True,
            check=False,
        )
        if cp.returncode != 0:
            return 0
        return len(re.findall(r"data-filename='", cp.stdout))
    finally:
        jar.unlink(missing_ok=True)


async def run_per_row_controls_test(
    phone: Phone,
    base: str,
    pin: str,
) -> None:
    """TC-LINUX-006: each file row's controls target that row's filename."""
    print("[backlog] === per-row control wiring ===")
    async with async_playwright() as p:
        browser = await p.chromium.launch(
            headless=True,
            args=["--ignore-certificate-errors"],
        )
        context = await browser.new_context(ignore_https_errors=True)
        page = await context.new_page()
        await dismiss_dialogs(page)
        pin = await login_file_list(page, phone, base, pin, min_rows=2)
        rows = page.locator("li.file-row")
        count = await rows.count()
        if count < 2:
            curl_count = await curl_listed_file_count(base, pin)
            raise RuntimeError(
                f"per-row: browser saw {count} row(s) but curl listing has {curl_count} file(s) "
                f"(PIN {pin!r}) — likely stale auth or page load race"
            )
        seen_hrefs: set[str] = set()
        for i in range(count):
            row = rows.nth(i)
            link = row.locator("a.file.vc-dl")
            dl_name = await link.get_attribute("data-filename")
            del_btn = row.locator("button.btn-delete")
            del_name = await del_btn.get_attribute("data-filename")
            href = await link.get_attribute("href")
            if not dl_name or not del_name or not href:
                raise RuntimeError(f"row {i}: missing data-filename or href")
            if dl_name != del_name:
                raise RuntimeError(
                    f"row {i}: download name {dl_name!r} != delete name {del_name!r}"
                )
            if href in seen_hrefs:
                raise RuntimeError(f"duplicate href in list: {href}")
            seen_hrefs.add(href)
        print(f"[backlog] per-row controls OK for {count} files")
        await context.close()
        await browser.close()


async def run_backlog_browser_tests(
    phone: Phone,
    base: str,
    file_name: str,
    file_size: int,
    pin: str,
) -> None:
    pin = await run_resume_before_reconnect_test(phone, base, file_name, file_size, pin)
    await run_per_row_controls_test(phone, base, pin)
    print("[backlog] All backlog browser tests passed")


async def run_disk_only_tests(
    phone: Phone,
    base: str,
    file_name: str,
    file_size: int,
    pin: str,
    jar: Path,
) -> None:
    await run_disk_skip_test(phone, base, file_name, file_size, pin)
    await run_file_mode_complete_skip_test(phone, base, file_name, file_size, pin)
    await run_disk_deleted_final_test(phone, base, file_name, file_size, pin)
    await run_partial_complete_test(phone, base, file_name, file_size, pin)
    await run_empty_final_partial_resume_test(phone, base, file_name, file_size, pin)
    await run_orphan_partial_test(phone, base, file_name, file_size, pin)
    await run_cross_browser_disk_test(base, file_name, file_size, pin, jar)
    print("[disk-only] All disk-only assertion tests passed")


def main() -> int:
    ap = argparse.ArgumentParser(description="Browser resume E2E (Playwright + adb)")
    ap.add_argument("--serial", default="3031464a50433498")
    ap.add_argument("--file", dest="file_name", default="")
    ap.add_argument("--cycles", type=int, default=3)
    ap.add_argument("--port", type=int, default=8443)
    ap.add_argument("--phone-ip", default="")
    ap.add_argument("--pin", default="")
    ap.add_argument("--browser", choices=("chromium", "firefox", "both"), default="both")
    ap.add_argument("--headed", action="store_true", help="Show browser window (required for manual UX test)")
    ap.add_argument("--manual", action="store_true", help="Human-in-the-loop: no route abort, no OPFS shim")
    ap.add_argument(
        "--agent-disk",
        action="store_true",
        help="Agent-driven headed Chrome test with real Save/resume and debug artifacts",
    )
    ap.add_argument(
        "--agent-chaos",
        action="store_true",
        help="Chaos resume test: server/PIN restarts, hard refresh, stale IDB, Resume clicks",
    )
    ap.add_argument(
        "--debug-dir",
        default="",
        help="Directory for agent-disk debug artifacts (default: artifacts/browser-resume-TIMESTAMP)",
    )
    ap.add_argument(
        "--firefox-headed",
        action="store_true",
        help="Headed Firefox resume test with server/PIN restart cycles (real OPFS path)",
    )
    ap.add_argument(
        "--disk-only-tests",
        action="store_true",
        help="Run disk skip, file-mode complete skip, orphan partial, and cross-browser Downloads resume tests",
    )
    ap.add_argument(
        "--backlog-tests",
        action="store_true",
        help="Run TEST_SPEC_EDGE_CASES backlog browser tests (resume-before-reconnect, per-row controls)",
    )
    args = ap.parse_args()

    if args.firefox_headed:
        args.browser = "firefox"
        args.headed = True

    if args.agent_disk and not args.headed:
        print("[browser-e2e] --agent-disk implies --headed", file=sys.stderr)
        args.headed = True
    if args.agent_chaos:
        args.agent_disk = True
        if args.cycles == 3:
            args.cycles = int(os.environ.get("VC_CHAOS_CYCLES", "5"))
        if not args.headed:
            args.headed = True
            print("[browser-e2e] --agent-chaos implies --headed", file=sys.stderr)
    if args.manual and not args.headed:
        print("[browser-e2e] --manual implies --headed", file=sys.stderr)
        args.headed = True

    phone = Phone(serial=args.serial, port=args.port)
    ip = phone.ensure_server(args.phone_ip or None, recycle=not args.pin)
    base = f"https://{ip}:{args.port}"

    import tempfile

    jar = Path(tempfile.mkstemp(suffix=".jar")[1])
    try:
        pin = phone.resolve_pin(args.pin or None)
        curl_auth(base, pin, jar)

        file_name = args.file_name
        if not file_name:
            cp = subprocess.run(
                ["curl", "-skL", "-b", str(jar), base + "/"],
                capture_output=True,
                text=True,
                check=True,
            )
            names = re.findall(r"data-filename='([^']+)'", cp.stdout)
            if not names:
                names = re.findall(r"href='/file/([^']+)'", cp.stdout)
            if not names:
                raise RuntimeError("no files in listing; set --file")
            file_name = names[-1] if "data-filename" in cp.stdout else urllib.parse.unquote(names[-1])

        file_size = curl_file_size(base, jar, file_name)
        print(f"[browser-e2e] file={file_name} size={file_size}")

        if args.backlog_tests and file_size <= 3500:
            print("[browser-e2e] SKIP backlog: file too small (need >3500 bytes)")
            return 0

        min_needed = 3500 + 4500 * (args.cycles - 1) + 1000
        if file_size <= min_needed:
            print(f"[browser-e2e] SKIP: file too small for {args.cycles} cycles")
            return 0

        curl_post_complete(base, jar, file_name)

        import asyncio

        if args.disk_only_tests:
            pin = phone.resolve_pin(args.pin or None)
            curl_auth(base, pin, jar)
            asyncio.run(
                run_disk_only_tests(phone, base, file_name, file_size, pin, jar)
            )
            print("[browser-e2e] All disk-only tests passed")
            return 0

        if args.backlog_tests:
            pin = phone.resolve_pin(args.pin or None)
            curl_auth(base, pin, jar)
            asyncio.run(
                run_backlog_browser_tests(phone, base, file_name, file_size, pin)
            )
            print("[browser-e2e] All backlog browser tests passed")
            return 0

        browsers = []
        if args.browser in ("chromium", "both"):
            browsers.append("chromium")
        if args.browser in ("firefox", "both"):
            browsers.append("firefox")

        for name in browsers:
            pin = phone.resolve_pin(args.pin or None)
            curl_auth(base, pin, jar)
            curl_post_complete(base, jar, file_name)
            if args.agent_chaos:
                if name != "chromium":
                    print(f"[browser-e2e] skipping {name} for --agent-chaos (Chrome only)")
                    continue
                debug_dir = Path(args.debug_dir) if args.debug_dir else None
                asyncio.run(
                    run_agent_chaos_resume(
                        phone,
                        base,
                        file_name,
                        file_size,
                        pin,
                        args.cycles,
                        debug_dir,
                    )
                )
            elif args.agent_disk:
                if name != "chromium":
                    print(f"[browser-e2e] skipping {name} for --agent-disk (Chrome only)")
                    continue
                debug_dir = Path(args.debug_dir) if args.debug_dir else None
                asyncio.run(
                    run_agent_disk_browser(
                        phone,
                        base,
                        file_name,
                        file_size,
                        pin,
                        args.cycles,
                        debug_dir,
                    )
                )
            elif args.manual:
                asyncio.run(
                    run_manual_browser(
                        phone,
                        name,
                        base,
                        file_name,
                        file_size,
                        pin,
                        args.cycles,
                        args.headed,
                    )
                )
            else:
                use_e2e = name == "chromium"
                asyncio.run(
                    run_browser_matrix(
                        phone,
                        name,
                        base,
                        file_name,
                        file_size,
                        pin,
                        args.cycles,
                        use_e2e,
                        headed=args.headed,
                    )
                )

        print("[browser-e2e] All browser resume checks passed")
        return 0
    finally:
        jar.unlink(missing_ok=True)


if __name__ == "__main__":
    raise SystemExit(main())
