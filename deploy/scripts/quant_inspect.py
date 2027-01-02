#!/usr/bin/env python3
"""Deterministic read-only host status and quant-history15 catalog inspector.

Invoked by systemd socket activation (quant-inspect@.service):
reads one JSON request from stdin and writes one JSON response to stdout.
Executes NO arbitrary user code and reads NO credentials or secrets.
"""

from __future__ import annotations

import json
import os
import platform
import subprocess
import sys
import time
from pathlib import Path
from typing import Any

DATA_DIR = Path(os.environ.get("QUANT_DATA_DIR", "/data/quant-history15"))
MAX_REQUEST_BYTES = 8 * 1024
MAX_MATCHES = 24
MAX_PARQUET_INSPECT = 8

ALLOWED_UNITS = [
    "miniharness-feishubot.service",
    "quant-arena-web.service",
    "quant-idea.socket",
    "quant-gemini.socket",
    "quant-study.socket",
    "quant-inspect.socket",
    "quant-sandbox.socket",
    "quant-research-save.socket",
    "quant-market.service",
    "quant-market.timer",
    "quant-factor-backfill.service",
    "quant-history15-flows.service",
    "quant-research@grid-v1.timer",
    "quant-research@hold-v1.timer",
    "quant-research@reserve-v1.timer",
    "aa-server.service",
    "aa-pg.service",
    "aa-redis.service",
    "mihomo.service",
]

SEARCH_DIRS = ["etf", "fund", "stock", "bj", "sina_flows", "extra", "valuation", "industry"]


def read_meminfo() -> dict[str, int]:
    info: dict[str, int] = {}
    try:
        for line in Path("/proc/meminfo").read_text(encoding="utf-8").splitlines():
            parts = line.split()
            if len(parts) >= 2 and parts[0].endswith(":"):
                info[parts[0][:-1]] = int(parts[1]) * 1024
    except OSError:
        pass
    return info


def read_uptime_sec() -> int | None:
    try:
        return int(float(Path("/proc/uptime").read_text(encoding="utf-8").split()[0]))
    except (OSError, ValueError, IndexError):
        return None


def read_os_pretty_name() -> str:
    try:
        for line in Path("/etc/os-release").read_text(encoding="utf-8").splitlines():
            if line.startswith("PRETTY_NAME="):
                return line.split("=", 1)[1].strip().strip('"')
    except OSError:
        pass
    return platform.platform()


def query_unit(unit: str) -> dict[str, Any]:
    cmd = [
        "/usr/bin/systemctl",
        "show",
        unit,
        "--property=LoadState,ActiveState,SubState,MemoryCurrent,NextElapseUSecRealtime",
    ]
    try:
        proc = subprocess.run(cmd, capture_output=True, text=True, timeout=3, check=False)
        props: dict[str, str] = {}
        for line in proc.stdout.splitlines():
            if "=" in line:
                k, v = line.split("=", 1)
                props[k] = v
        mem_raw = props.get("MemoryCurrent", "")
        mem_mib = None
        if mem_raw.isdigit():
            val = int(mem_raw)
            if val < (1 << 62):
                mem_mib = round(val / (1024 * 1024), 1)
        result: dict[str, Any] = {
            "unit": unit,
            "load": props.get("LoadState", "unknown"),
            "active": props.get("ActiveState", "unknown"),
            "sub": props.get("SubState", "unknown"),
        }
        if mem_mib is not None:
            result["memory_mib"] = mem_mib
        next_run = props.get("NextElapseUSecRealtime", "")
        if next_run and next_run != "n/a":
            result["next_run"] = next_run
        return result
    except Exception as exc:
        return {"unit": unit, "active": "error", "error": str(exc)}


def handle_status() -> dict[str, Any]:
    mem = read_meminfo()
    disk = os.statvfs("/")
    disk_total = disk.f_blocks * disk.f_frsize
    disk_avail = disk.f_bavail * disk.f_frsize
    load1, load5, load15 = os.getloadavg()
    units = [query_unit(u) for u in ALLOWED_UNITS]
    units = [u for u in units if u.get("load") != "not-found"]
    return {
        "ok": True,
        "op": "status",
        "timestamp": time.strftime("%Y-%m-%d %H:%M:%S %Z"),
        "host": {
            "hostname": platform.node(),
            "os": read_os_pretty_name(),
            "arch": platform.machine(),
            "cpu_cores": os.cpu_count() or 1,
            "loadavg": [round(load1, 2), round(load5, 2), round(load15, 2)],
            "uptime_sec": read_uptime_sec(),
        },
        "memory": {
            "total_mib": round(mem.get("MemTotal", 0) / (1024 * 1024), 1),
            "available_mib": round(mem.get("MemAvailable", 0) / (1024 * 1024), 1),
            "swap_total_mib": round(mem.get("SwapTotal", 0) / (1024 * 1024), 1),
            "swap_free_mib": round(mem.get("SwapFree", 0) / (1024 * 1024), 1),
        },
        "disk_root": {
            "total_gib": round(disk_total / (1024**3), 2),
            "available_gib": round(disk_avail / (1024**3), 2),
            "used_pct": round((1 - disk_avail / disk_total) * 100, 1) if disk_total else None,
        },
        "data_dir_mounted": DATA_DIR.is_dir(),
        "units": units,
    }


def inspect_parquet(path: Path) -> dict[str, Any]:
    info: dict[str, Any] = {
        "rel_path": str(path.relative_to(DATA_DIR)),
        "size_bytes": path.stat().st_size,
    }
    try:
        import pyarrow.parquet as pq

        pf = pq.ParquetFile(path)
        cols = pf.schema_arrow.names
        info["rows"] = pf.metadata.num_rows
        info["columns"] = cols
        if "date" in cols and pf.metadata.num_rows > 0:
            tbl = pq.read_table(path, columns=["date"])
            col = tbl.column("date")
            non_null = [v.as_py() for v in col if v.as_py() is not None]
            if non_null:
                info["date_start"] = str(min(non_null))
                info["date_end"] = str(max(non_null))
    except Exception as exc:
        info["inspect_error"] = str(exc)
    return info


def handle_catalog(query: str) -> dict[str, Any]:
    if not DATA_DIR.is_dir():
        return {"ok": False, "error": f"数据目录未挂载: {DATA_DIR}"}

    summary: dict[str, Any] = {}
    h15 = DATA_DIR / "history15.json"
    if h15.is_file():
        try:
            raw = json.loads(h15.read_text(encoding="utf-8"))
            summary["as_of"] = raw.get("as_of")
            summary["datasets"] = [
                {
                    "kind": r.get("kind"),
                    "saved": r.get("saved"),
                    "expected": r.get("expected"),
                    "start": r.get("start"),
                    "end": r.get("end"),
                    "updated": r.get("updated"),
                }
                for r in raw.get("rows", [])[:25]
            ]
        except Exception as exc:
            summary["summary_error"] = str(exc)

    extra_dir = DATA_DIR / "extra"
    extra_kinds = sorted(p.name for p in extra_dir.iterdir() if p.is_dir()) if extra_dir.is_dir() else []

    tokens = [t.strip().lower() for t in query.replace(",", " ").split() if t.strip()][:6]
    matches: list[dict[str, Any]] = []
    parquet_inspected = 0

    if tokens:
        for top in SEARCH_DIRS:
            base = DATA_DIR / top
            if not base.is_dir():
                continue
            for root, _dirs, files in os.walk(base):
                root_path = Path(root)
                for name in sorted(files):
                    if name.endswith(".error") or name.endswith(".rejected"):
                        continue
                    rel = str((root_path / name).relative_to(DATA_DIR))
                    rel_low = rel.lower()
                    if any(tok in rel_low for tok in tokens):
                        full = root_path / name
                        if name.endswith(".parquet") and parquet_inspected < MAX_PARQUET_INSPECT:
                            matches.append(inspect_parquet(full))
                            parquet_inspected += 1
                        else:
                            matches.append({"rel_path": rel, "size_bytes": full.stat().st_size})
                        if len(matches) >= MAX_MATCHES:
                            break
                if len(matches) >= MAX_MATCHES:
                    break
            if len(matches) >= MAX_MATCHES:
                break

    return {
        "ok": True,
        "op": "catalog",
        "data_dir": str(DATA_DIR),
        "summary": summary,
        "extra_subdirs": extra_kinds,
        "query": query,
        "match_count": len(matches),
        "matches": matches,
    }


def main() -> int:
    raw = sys.stdin.buffer.read(MAX_REQUEST_BYTES + 1)
    if len(raw) > MAX_REQUEST_BYTES:
        print(json.dumps({"ok": False, "error": "request too large"}, ensure_ascii=False))
        return 0
    try:
        req = json.loads(raw.decode("utf-8") or "{}")
    except Exception as exc:
        print(json.dumps({"ok": False, "error": f"invalid json: {exc}"}, ensure_ascii=False))
        return 0

    op = str(req.get("op", "status")).strip().lower()
    if op == "status":
        resp = handle_status()
    elif op == "catalog":
        query = str(req.get("query", "")).strip()[:64]
        resp = handle_catalog(query)
    else:
        resp = {"ok": False, "error": f"unsupported op: {op}"}
    print(json.dumps(resp, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
