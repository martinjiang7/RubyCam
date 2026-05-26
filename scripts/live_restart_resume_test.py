#!/usr/bin/env python3
"""Live HTTP tests for plain-byte resume after server restart + new PIN."""
from __future__ import annotations

import json
import pickle
import subprocess
import sys
from pathlib import Path
from typing import Optional


def curl_bytes(args: list[str]) -> bytes:
    out = subprocess.check_output(["curl", "-sk", *args])
    if not out:
        raise RuntimeError(f"empty curl response: {args}")
    return out


def curl_code(args: list[str]) -> str:
    return subprocess.check_output(["curl", "-sk", "-o", "/dev/null", "-w", "%{http_code}", *args]).decode()


def auth(base: str, pin: str, jar: str) -> None:
    code = curl_code(
        [
            "-c",
            jar,
            "-X",
            "POST",
            f"{base}/auth",
            "-d",
            f"pin={pin}",
            "-H",
            "Content-Type: application/x-www-form-urlencoded",
        ]
    )
    if code not in ("200", "302"):
        raise RuntimeError(f"auth failed HTTP {code}")


def fetch_range(file_url: str, jar: str, start: int, end_inclusive: Optional[int] = None) -> bytes:
    hdr = f"Range: bytes={start}-{'' if end_inclusive is None else end_inclusive}"
    return curl_bytes(["-b", jar, "-H", hdr, file_url])


def live_interrupt_plain(
    file_url: str,
    jar: str,
    interrupt_held: int,
    start_at: int = 0,
    step: int = 777,
) -> int:
    """Download plain bytes in [start_at, interrupt_held); return bytesWritten."""
    written = start_at
    while written < interrupt_held:
        take = min(step, interrupt_held - written)
        chunk_end = written + take - 1
        data = fetch_range(file_url, jar, written, chunk_end)
        written += len(data)
    return written


def resume_plain(checkpoint_bytes: int, file_url: str, jar: str) -> bytes:
    prefix = fetch_range(file_url, jar, 0, checkpoint_bytes - 1)
    tail = fetch_range(file_url, jar, checkpoint_bytes, None)
    return prefix + tail


def checkpoint_path(cfg: dict) -> Path:
    return Path(cfg["tmp_dir"]) / "checkpoint.pkl"


def prefix_path(cfg: dict) -> Path:
    return Path(cfg["tmp_dir"]) / "prefix-before-restart.bin"


def save_checkpoint(path: Path, bytes_written: int) -> None:
    path.write_bytes(pickle.dumps({"bytesWritten": bytes_written}))


def load_checkpoint(path: Path) -> int:
    return int(pickle.loads(path.read_bytes())["bytesWritten"])


def verify_prefix_stable(cfg: dict, jar: str) -> None:
    prefix_before = prefix_path(cfg).read_bytes()
    prefix_after = fetch_range(cfg["file_url"], jar, 0, len(prefix_before) - 1)
    if prefix_before != prefix_after:
        raise RuntimeError("phone cache prefix changed after server restart")


def phase_interrupt(cfg: dict) -> int:
    auth(cfg["base"], cfg["pin"], cfg["jar"])
    held = int(cfg.get("interrupt_held", 3500))
    written = live_interrupt_plain(cfg["file_url"], cfg["jar"], held)
    save_checkpoint(checkpoint_path(cfg), written)
    prefix = fetch_range(cfg["file_url"], cfg["jar"], 0, written - 1)
    prefix_path(cfg).write_bytes(prefix)
    print(f"  interrupted bytesWritten={written} prefix={len(prefix)} bytes")
    return 0


def phase_resume_partial(cfg: dict) -> int:
    """Resume under new PIN until next interrupt_held (exclusive end)."""
    pin_old = cfg.get("pin_old", "")
    pin = cfg["pin"]
    if pin_old and pin == pin_old:
        print(f"FAIL: PIN unchanged after restart ({pin})", file=sys.stderr)
        return 1

    tmp = Path(cfg["tmp_dir"])
    bytes_written = load_checkpoint(checkpoint_path(cfg))
    target = int(cfg["interrupt_held"])

    auth(cfg["base"], pin, cfg["jar"])
    verify_prefix_stable(cfg, cfg["jar"])
    print(f"  cache prefix stable ({bytes_written} bytes)")

    written = live_interrupt_plain(
        cfg["file_url"],
        cfg["jar"],
        target,
        start_at=bytes_written,
    )
    save_checkpoint(checkpoint_path(cfg), written)
    prefix = fetch_range(cfg["file_url"], cfg["jar"], 0, written - 1)
    prefix_path(cfg).write_bytes(prefix)
    print(
        f"OK partial resume {bytes_written}->{written} bytes "
        f"(PIN {pin_old or '?'} -> {pin})"
    )
    return 0


def phase_resume(cfg: dict) -> int:
    pin_old = cfg.get("pin_old", cfg.get("pin1", ""))
    pin = cfg.get("pin", cfg.get("pin2", ""))
    if pin_old and pin == pin_old:
        print(f"FAIL: PIN unchanged after restart ({pin})", file=sys.stderr)
        return 1

    tmp = Path(cfg["tmp_dir"])
    reference = (tmp / "reference-full.bin").read_bytes()
    plain_len = int(cfg["plain_len"])
    bytes_written = load_checkpoint(checkpoint_path(cfg))

    auth(cfg["base"], pin, cfg["jar"])
    verify_prefix_stable(cfg, cfg["jar"])
    print(f"  cache prefix stable ({bytes_written} bytes)")

    got = resume_plain(bytes_written, cfg["file_url"], cfg["jar"])
    if got != reference:
        print(f"FAIL: resume mismatch expected={len(reference)} got={len(got)}", file=sys.stderr)
        return 1
    if len(got) != plain_len:
        print(f"FAIL: plain length {len(got)} != {plain_len}", file=sys.stderr)
        return 1

    print(f"OK full resume plain={len(got)} bytes (PIN {pin_old or '?'} -> {pin})")
    return 0


def main() -> int:
    if len(sys.argv) != 3:
        print(
            f"usage: {sys.argv[0]} <config.json> "
            f"<interrupt|resume-partial|resume>",
            file=sys.stderr,
        )
        return 2
    cfg = json.loads(Path(sys.argv[1]).read_text())
    phase = sys.argv[2]
    if phase == "interrupt":
        return phase_interrupt(cfg)
    if phase == "resume-partial":
        return phase_resume_partial(cfg)
    if phase == "resume":
        return phase_resume(cfg)
    print(f"unknown phase: {phase}", file=sys.stderr)
    return 2


if __name__ == "__main__":
    raise SystemExit(main())
