#!/usr/bin/env python3
"""Comprehensive regression tests for P0-3, P0-4, P1-2, P1-3 (Codex audit items)."""

from __future__ import annotations

import concurrent.futures
import json
import os
import subprocess
import sys
import tempfile
import unittest
from datetime import date, timedelta
from pathlib import Path

SCRIPTS_DIR = Path(__file__).resolve().parent
SANDBOX_SCRIPT = SCRIPTS_DIR / "quant_sandbox.py"
SAVE_SCRIPT = SCRIPTS_DIR / "quant_research_save.py"
INSPECT_SCRIPT = SCRIPTS_DIR / "quant_inspect.py"

sys.path.insert(0, str(SCRIPTS_DIR))
import quant_research_save as saver  # noqa: E402


def make_synthetic_etf_parquet(data_dir: Path, symbol: str = "sh513100", days: int = 300) -> list[date]:
    import pandas as pd
    import pyarrow as pa
    import pyarrow.parquet as pq

    etf_dir = data_dir / "etf"
    etf_dir.mkdir(parents=True, exist_ok=True)
    dates: list[date] = []
    cur = date(2024, 1, 2)
    while len(dates) < days:
        if cur.weekday() < 5:
            dates.append(cur)
        cur += timedelta(days=1)

    rows = []
    px = 1.50
    for i, d in enumerate(dates):
        # Deterministic oscillation with clear drawdown & recovery
        if 40 <= i < 80:
            px *= 0.994
        elif 80 <= i < 160:
            px *= 1.005
        else:
            px *= 1.001
        o = round(px * 0.999, 4)
        c = round(px, 4)
        h = round(max(o, c) * 1.005, 4)
        l = round(min(o, c) * 0.995, 4)
        rows.append({"symbol": symbol, "date": d, "open": o, "high": h, "low": l, "close": c, "volume": 1000000.0})

    df = pd.DataFrame(rows)
    pq.write_table(pa.Table.from_pandas(df, preserve_index=False), etf_dir / f"{symbol}.parquet")
    (etf_dir / f"{symbol}.factors").write_text('[["1900-01-01", 1.0, 1.0, 0.0]]', encoding="utf-8")
    return dates


class CodexAuditRegressionTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.state_dir = Path(self.tmp.name) / "ideas"
        self.data_dir = Path(self.tmp.name) / "data"
        self.state_dir.mkdir()
        self.data_dir.mkdir()

    def tearDown(self):
        self.tmp.cleanup()

    def invoke_save(self, payload: dict) -> dict:
        env = dict(os.environ, STATE_DIRECTORY=str(self.state_dir), QUANT_DATA_DIR=str(self.data_dir))
        p = subprocess.run(
            [sys.executable, str(SAVE_SCRIPT)],
            input=json.dumps(payload, ensure_ascii=False),
            text=True,
            capture_output=True,
            env=env,
            check=True,
        )
        return json.loads(p.stdout)

    def _base_exploratory(self, **overrides) -> dict:
        base = {
            "strategy_id": "ndx_dual_factor",
            "name": "纳指双因子",
            "strategy_version": "v1",
            "status": "backtest",
            "result_kind": "exploratory",
            "hypothesis": "回撤+溢价率探索",
            "logic": "T-1净值过滤",
            "rules": {"drawdown_pct": -10, "premium_pct": 5},
            "params": {"ma": 60},
            "code": "import pandas as pd\nprint('ok')\n",
            "data_source": "quant-history15",
            "start": "2024-01-02",
            "end": "2025-02-20",
            "capital": 10000,
            "strategy": {"final": 12000, "gain": 20.0, "cagr": 17.5, "drawdown": -8.5, "trades": 3, "commission": 15, "slippage": 5, "costs": 20},
            "hold": {"final": 11500, "gain": 15.0, "cagr": 13.0, "drawdown": -12.0, "trades": 1, "commission": 5, "slippage": 5, "costs": 10},
            "ai_summary": "探索结果",
            "risk_warnings": "风险提示",
        }
        base.update(overrides)
        return base

    # --- P0-3: Codex contradiction & credibility regressions ---
    def test_p0_3_rejects_codex_exact_contradictory_payload(self):
        codex_bad = {
            "strategy_id": "bad_case",
            "name": "矛盾用例",
            "version": "v1",
            "status": "backtest",
            "result_kind": "exploratory",
            "hypothesis": "test",
            "logic": "test",
            "code": "",
            "data_source": "local",
            "start": "2026-12-30",
            "end": "2026-01-01",
            "capital": 10000,
            "strategy": {"final": 5000, "gain": 88, "drawdown": 15, "trades": -2, "costs": 0},
            "hold": {"final": 10000, "gain": 0, "drawdown": 0, "trades": 1, "costs": 5},
            "ai_summary": "ok",
            "risk_warnings": "risk",
        }
        r = self.invoke_save(codex_bad)
        self.assertFalse(r["ok"])
        self.assertEqual(list(self.state_dir.glob("*.json")), [])

        # Check each individual invariant fails explicitly (never silently clamped!)
        self.assertFalse(self.invoke_save(self._base_exploratory(start="2026-12-30", end="2026-01-01"))["ok"])
        self.assertFalse(self.invoke_save(self._base_exploratory(code=""))["ok"])
        self.assertFalse(self.invoke_save(self._base_exploratory(
            strategy={"final": 5000, "gain": 88, "drawdown": -5, "trades": 1, "costs": 5}))["ok"])
        self.assertFalse(self.invoke_save(self._base_exploratory(
            strategy={"final": 12000, "gain": 20, "drawdown": 15, "trades": 1, "costs": 5}))["ok"])
        self.assertFalse(self.invoke_save(self._base_exploratory(
            strategy={"final": 12000, "gain": 20, "drawdown": -5, "trades": -2, "costs": 5}))["ok"])
        self.assertFalse(self.invoke_save(self._base_exploratory(status="confirmed"))["ok"])
        self.assertFalse(self.invoke_save(self._base_exploratory(run_status="success", failure_reason="boom"))["ok"])

    def test_p0_3_scored_backtest_recomputes_independently_and_rejects_lookahead(self):
        dates = make_synthetic_etf_parquet(self.data_dir, "sh513100", days=260)
        # Missing trade_events -> cannot self-report scored_backtest!
        r_no_events = self.invoke_save(self._base_exploratory(result_kind="scored_backtest", symbol="sh513100"))
        self.assertFalse(r_no_events["ok"])

        # Future look-ahead signal_date >= exec_date on open -> REJECTED!
        r_future = self.invoke_save(self._base_exploratory(
            result_kind="scored_backtest",
            symbol="sh513100",
            start=dates[0].isoformat(),
            end=dates[-1].isoformat(),
            trade_events=[{"date": dates[50].isoformat(), "signal_date": dates[50].isoformat(), "action": "BUY", "price_type": "open", "amount": 5000}],
            strategy=None,
            hold=None,
        ))
        self.assertFalse(r_future["ok"])
        self.assertIn("未来函数", r_future["error"])

        # Valid trade_events -> trusted scorer recomputes all metrics, full curve, benchmark & IS/OOS!
        r_ok = self.invoke_save(self._base_exploratory(
            result_kind="scored_backtest",
            symbol="sh513100",
            start=dates[0].isoformat(),
            end=dates[-1].isoformat(),
            capital=10000,
            cost_config={"commission_rate": 0.0001, "min_commission": 5.0, "slippage_bps": 5.0, "lot_size": 100},
            trade_events=[
                {"date": dates[50].isoformat(), "signal_date": dates[49].isoformat(), "action": "BUY", "price_type": "open", "amount": 5000, "drawdown_pct": -10.5, "premium_pct": 1.2},
                {"date": dates[75].isoformat(), "signal_date": dates[74].isoformat(), "action": "BUY", "price_type": "open", "amount": 5000, "drawdown_pct": -18.0, "premium_pct": 2.1},
            ],
            strategy=None,
            hold=None,
        ))
        self.assertTrue(r_ok["ok"], r_ok)
        self.assertTrue(r_ok["scorable"])
        self.assertEqual(r_ok["verified_by"], saver.ENGINE_VERSION)
        self.assertEqual(r_ok["strategy"]["trades"], 2)
        self.assertLessEqual(r_ok["strategy"]["drawdown"], 0.0)
        saved = json.loads((self.state_dir / f"{r_ok['run_id']}.json").read_text())
        self.assertEqual(len(saved["equity_curve_full"]), 260)
        self.assertEqual(len(saved["equity_curve"]), 200)
        self.assertEqual(saved["equity_curve"][0]["date"], dates[0].isoformat())
        self.assertEqual(saved["equity_curve"][-1]["date"], dates[-1].isoformat())
        self.assertEqual(saved["equity_curve"][-1]["strategy"], saved["strategy"]["final"])
        self.assertIsNotNone(saved["in_sample"])
        self.assertIsNotNone(saved["out_of_sample"])

    # --- P0-4: Zero overwrite across params/code/data/rerun/concurrency + idempotent request_id ---
    def test_p0_4_no_overwrite_ma10_vs_ma60_idempotency_and_concurrency(self):
        r_ma10 = self.invoke_save(self._base_exploratory(params={"ma": 10}))
        r_ma60 = self.invoke_save(self._base_exploratory(params={"ma": 60}))
        r_code2 = self.invoke_save(self._base_exploratory(params={"ma": 60}, code="import numpy as np\nprint('v2')\n"))
        r_dv2 = self.invoke_save(self._base_exploratory(params={"ma": 60}, data_version="quant-history15-20261231"))
        r_rerun = self.invoke_save(self._base_exploratory(params={"ma": 60}))
        ids = {r_ma10["run_id"], r_ma60["run_id"], r_code2["run_id"], r_dv2["run_id"], r_rerun["run_id"]}
        self.assertEqual(len(ids), 5, "Different params/code/data_version/rerun must NEVER overwrite!")

        # Idempotent request_id replay
        r_req1 = self.invoke_save(self._base_exploratory(request_id="om_msg_123", params={"ma": 20}))
        r_req2 = self.invoke_save(self._base_exploratory(request_id="om_msg_123", params={"ma": 20}))
        self.assertEqual(r_req1["run_id"], r_req2["run_id"])
        self.assertFalse(r_req1["idempotent_replay"])
        self.assertTrue(r_req2["idempotent_replay"])

        # Concurrent writes preserve all runs
        with concurrent.futures.ThreadPoolExecutor(max_workers=8) as pool:
            futs = [pool.submit(self.invoke_save, self._base_exploratory(params={"ma": 100 + i})) for i in range(8)]
            conc_ids = {f.result()["run_id"] for f in futs}
        self.assertEqual(len(conc_ids), 8)

        # Traceable failed run
        r_fail = self.invoke_save(self._base_exploratory(run_status="failed", failure_reason="missing ^NDX index", code=""))
        self.assertTrue(r_fail["ok"])
        self.assertFalse(r_fail["scorable"])

    # --- P1-2: Equity curve sampling boundaries (0, 1, 199, 200, 201, 250, 1000) ---
    def test_p1_2_curve_sampling_preserves_endpoints_and_drawdown_for_all_boundaries(self):
        for n in (0, 1, 199, 200, 201, 250, 1000):
            base = date(2020, 1, 1)
            curve = []
            for i in range(n):
                val = 10000.0 + i * 10.0
                if n > 20 and i == n // 3:
                    val = 18000.0  # global peak
                if n > 20 and i == (2 * n) // 3:
                    val = 7500.0   # global trough / max drawdown trough
                curve.append({"date": (base + timedelta(days=i)).isoformat(), "strategy": val, "benchmark": 10000.0 + i * 5.0})
            sampled = saver.downsample_curve_for_display(curve, max_points=200)
            if n <= 200:
                self.assertEqual(len(sampled), n, f"n={n}")
            else:
                self.assertLessEqual(len(sampled), 200, f"n={n}")
                self.assertEqual(sampled[0], curve[0], f"first lost for n={n}")
                self.assertEqual(sampled[-1], curve[-1], f"TAIL LOST for n={n}")
                sampled_vals = {p["strategy"] for p in sampled}
                self.assertIn(18000.0, sampled_vals, f"peak lost for n={n}")
                self.assertIn(7500.0, sampled_vals, f"trough lost for n={n}")

    # --- P1-3: Sandbox streaming cap & child process group kill ---
    def test_p1_3_sandbox_caps_infinite_output_and_kills_children(self):
        p_bomb = subprocess.run(
            [sys.executable, str(SANDBOX_SCRIPT)],
            input=json.dumps({"code": "while True:\n    print('A' * 4096)", "timeout_sec": 10}),
            text=True,
            capture_output=True,
            timeout=15,
            check=True,
        )
        j_bomb = json.loads(p_bomb.stdout)
        self.assertFalse(j_bomb["ok"])
        self.assertTrue(j_bomb.get("output_limit_exceeded"))
        self.assertLess(len(j_bomb["stdout"]), 20_000)

        p_to = subprocess.run(
            [sys.executable, str(SANDBOX_SCRIPT)],
            input=json.dumps({"code": "import subprocess, time; subprocess.Popen(['sleep', '60']); time.sleep(60)", "timeout_sec": 3}),
            text=True,
            capture_output=True,
            timeout=15,
            check=True,
        )
        j_to = json.loads(p_to.stdout)
        self.assertFalse(j_to["ok"])
        self.assertTrue(j_to["timed_out"])


if __name__ == "__main__":
    unittest.main(verbosity=2)
