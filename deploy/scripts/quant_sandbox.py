#!/usr/bin/env python3
"""Air-gapped ephemeral Python sandbox runner for quant research.

Invoked by systemd socket activation (quant-sandbox@.service) with:
- DynamicUser=yes, PrivateNetwork=yes, ProtectSystem=strict, PrivateTmp=yes
- BindReadOnlyPaths=/var/lib/quant-history15:/data/quant-history15
- MemoryMax=512M, CPUQuota=150%, TasksMax=32, RuntimeMaxSec=100
- No credentials, no LLM keys, no host sockets, no write access to production state.

Hardening guarantees:
- Incremental bounded reader threads cap stdout/stderr RAM in flight (never buffers unbounded output).
- Runaway output (> MAX_STREAM_DRAIN_BYTES) or wall-clock timeout immediately kills the whole process group.
"""

from __future__ import annotations

import hashlib
import json
import os
import resource
import signal
import subprocess
import sys
import tempfile
import threading
import time
from pathlib import Path

DATA_DIR = os.environ.get("QUANT_DATA_DIR", "/data/quant-history15")
MAX_REQUEST_BYTES = 48 * 1024
MAX_CODE_CHARS = 24_000
MAX_CAPTURE_BYTES = 16 * 1024
MAX_STREAM_DRAIN_BYTES = 2 * 1024 * 1024
MIN_TIMEOUT_SEC = 3
MAX_TIMEOUT_SEC = 85
DEFAULT_TIMEOUT_SEC = 25


def build_preexec(cpu_limit_sec: int):
    def _apply_limits() -> None:
        resource.setrlimit(resource.RLIMIT_CPU, (cpu_limit_sec, cpu_limit_sec))
        # Cap any single temp file written inside PrivateTmp to 16 MiB.
        resource.setrlimit(resource.RLIMIT_FSIZE, (16 * 1024 * 1024, 16 * 1024 * 1024))
        resource.setrlimit(resource.RLIMIT_NOFILE, (128, 128))

    return _apply_limits


def kill_process_group(pid: int) -> None:
    try:
        os.killpg(pid, signal.SIGKILL)
    except ProcessLookupError:
        pass
    except PermissionError:
        try:
            os.kill(pid, signal.SIGKILL)
        except OSError:
            pass


class BoundedStreamReader:
    """Reads a child pipe incrementally with a strict in-memory byte ceiling."""

    def __init__(self, stream, *, max_capture: int, max_drain: int, on_abuse):
        self.stream = stream
        self.max_capture = max_capture
        self.max_drain = max_drain
        self.on_abuse = on_abuse
        self.buf = bytearray()
        self.total_bytes = 0
        self.truncated = False
        self.abused = False
        self.thread = threading.Thread(target=self._run, daemon=True)

    def start(self) -> None:
        self.thread.start()

    def join(self, timeout: float = 2.0) -> None:
        self.thread.join(timeout=timeout)

    def text(self) -> str:
        decoded = self.buf.decode("utf-8", errors="replace")
        if self.truncated:
            decoded += f"\n... [truncated, captured {len(self.buf)} / {self.total_bytes} bytes]"
        return decoded

    def _run(self) -> None:
        try:
            while True:
                chunk = self.stream.read(4096)
                if not chunk:
                    break
                self.total_bytes += len(chunk)
                remaining = self.max_capture - len(self.buf)
                if remaining > 0:
                    self.buf.extend(chunk[:remaining])
                    if len(chunk) > remaining:
                        self.truncated = True
                else:
                    self.truncated = True
                if self.total_bytes > self.max_drain:
                    self.abused = True
                    self.on_abuse()
                    break
        except Exception:
            pass
        finally:
            try:
                self.stream.close()
            except Exception:
                pass


def main() -> int:
    raw = sys.stdin.buffer.read(MAX_REQUEST_BYTES + 1)
    if len(raw) > MAX_REQUEST_BYTES:
        print(json.dumps({"ok": False, "error": "request payload exceeds 48 KB"}, ensure_ascii=False))
        return 0
    try:
        req = json.loads(raw.decode("utf-8") or "{}")
    except Exception as exc:
        print(json.dumps({"ok": False, "error": f"invalid json: {exc}"}, ensure_ascii=False))
        return 0

    code = req.get("code")
    if not isinstance(code, str) or not code.strip():
        print(json.dumps({"ok": False, "error": "code must be a non-empty string"}, ensure_ascii=False))
        return 0
    if len(code) > MAX_CODE_CHARS:
        print(
            json.dumps(
                {"ok": False, "error": f"code too long ({len(code)} > {MAX_CODE_CHARS} chars)"},
                ensure_ascii=False,
            )
        )
        return 0

    try:
        timeout_sec = int(req.get("timeout_sec", DEFAULT_TIMEOUT_SEC))
    except (TypeError, ValueError):
        timeout_sec = DEFAULT_TIMEOUT_SEC
    timeout_sec = max(MIN_TIMEOUT_SEC, min(MAX_TIMEOUT_SEC, timeout_sec))
    code_sha256 = hashlib.sha256(code.encode("utf-8")).hexdigest()

    started = time.monotonic()
    with tempfile.TemporaryDirectory(prefix="qsb-") as tmp:
        work = Path(tmp)
        script = work / "analysis.py"
        script.write_text(code, encoding="utf-8")
        clean_env = {
            "PATH": "/usr/bin:/bin",
            "HOME": str(work),
            "TMPDIR": str(work),
            "QUANT_DATA_DIR": DATA_DIR,
            "PYTHONUTF8": "1",
            "OPENBLAS_NUM_THREADS": "1",
            "OMP_NUM_THREADS": "1",
            "NUMEXPR_NUM_THREADS": "1",
            "MKL_NUM_THREADS": "1",
        }
        proc: subprocess.Popen[bytes] | None = None
        try:
            proc = subprocess.Popen(
                [sys.executable, "-I", "-B", str(script)],
                cwd=str(work),
                env=clean_env,
                stdin=subprocess.DEVNULL,
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                start_new_session=True,
                preexec_fn=build_preexec(timeout_sec + 2),
            )
            abused_flag = threading.Event()

            def _on_abuse() -> None:
                abused_flag.set()
                if proc is not None:
                    kill_process_group(proc.pid)

            out_reader = BoundedStreamReader(
                proc.stdout, max_capture=MAX_CAPTURE_BYTES, max_drain=MAX_STREAM_DRAIN_BYTES, on_abuse=_on_abuse
            )
            err_reader = BoundedStreamReader(
                proc.stderr, max_capture=MAX_CAPTURE_BYTES, max_drain=MAX_STREAM_DRAIN_BYTES, on_abuse=_on_abuse
            )
            out_reader.start()
            err_reader.start()

            timed_out = False
            try:
                proc.wait(timeout=timeout_sec)
            except subprocess.TimeoutExpired:
                timed_out = True
                kill_process_group(proc.pid)
                try:
                    proc.wait(timeout=2)
                except subprocess.TimeoutExpired:
                    pass

            out_reader.join(timeout=2.0)
            err_reader.join(timeout=2.0)
            duration_ms = int((time.monotonic() - started) * 1000)

            if abused_flag.is_set():
                resp = {
                    "ok": False,
                    "exit_code": -1,
                    "timed_out": False,
                    "output_limit_exceeded": True,
                    "duration_ms": duration_ms,
                    "data_dir": DATA_DIR,
                    "code_sha256": code_sha256,
                    "stdout": out_reader.text(),
                    "stderr": err_reader.text(),
                    "truncated": True,
                    "error": f"sandbox output exceeded {MAX_STREAM_DRAIN_BYTES} bytes cap (process group terminated)",
                }
            elif timed_out:
                resp = {
                    "ok": False,
                    "exit_code": -1,
                    "timed_out": True,
                    "duration_ms": duration_ms,
                    "data_dir": DATA_DIR,
                    "code_sha256": code_sha256,
                    "stdout": out_reader.text(),
                    "stderr": err_reader.text(),
                    "truncated": out_reader.truncated or err_reader.truncated,
                    "error": f"sandbox execution timed out after {timeout_sec}s (process group terminated)",
                }
            else:
                resp = {
                    "ok": proc.returncode == 0,
                    "exit_code": proc.returncode,
                    "timed_out": False,
                    "duration_ms": duration_ms,
                    "data_dir": DATA_DIR,
                    "code_sha256": code_sha256,
                    "stdout": out_reader.text(),
                    "stderr": err_reader.text(),
                    "truncated": out_reader.truncated or err_reader.truncated,
                }
        except Exception as exc:
            if proc is not None and proc.poll() is None:
                kill_process_group(proc.pid)
            duration_ms = int((time.monotonic() - started) * 1000)
            resp = {
                "ok": False,
                "exit_code": -1,
                "timed_out": False,
                "duration_ms": duration_ms,
                "data_dir": DATA_DIR,
                "code_sha256": code_sha256,
                "error": str(exc),
            }

    print(json.dumps(resp, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
