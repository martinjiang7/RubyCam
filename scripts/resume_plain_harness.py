#!/usr/bin/env python3
"""Plain-byte resume simulation (browser IDB bytesWritten + HTTP Range)."""

from __future__ import annotations

import sys
from pathlib import Path


def resume_from_prefix(full: bytes, prefix_len: int, tail: bytes) -> bytes:
    if prefix_len < 0 or prefix_len > len(full):
        raise ValueError(f"prefix_len out of range: {prefix_len}")
    return full[:prefix_len] + tail


def assert_resume(full: bytes, interrupt_at: int, tail: bytes) -> None:
    got = resume_from_prefix(full, interrupt_at, tail)
    if got != full:
        raise SystemExit(
            f"plain resume mismatch at interrupt={interrupt_at}: "
            f"expected {len(full)} bytes got {len(got)}"
        )


def main() -> None:
    if len(sys.argv) != 4:
        print(
            f"usage: {sys.argv[0]} <plain-file> <interrupt-held-bytes> <tail-file>",
            file=sys.stderr,
        )
        raise SystemExit(2)
    full = Path(sys.argv[1]).read_bytes()
    held = int(sys.argv[2])
    tail = Path(sys.argv[3]).read_bytes()
    expected_tail = full[held:]
    if tail != expected_tail:
        raise SystemExit(
            f"tail mismatch: expected {len(expected_tail)} bytes got {len(tail)}"
        )
    assert_resume(full, held, tail)
    print(f"OK plain resume held={held} total={len(full)}")


if __name__ == "__main__":
    main()
