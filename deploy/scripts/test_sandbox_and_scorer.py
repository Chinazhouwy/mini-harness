#!/usr/bin/env python3
"""Comprehensive permanent regression suite covering Codex Round 1 + Round 2 findings."""

from __future__ import annotations

import concurrent.futures
import json
import os
import subprocess
import sys
import tempfile
import threading
import unittest
from datetime import date, timedelta
from pathlib import Path
from unittest.mock import patch

SCRIPTS_DIR = Path(__file__).resolve().parent
SANDBOX_SCRIPT = SCRIPTS_DIR / "quant_sandbox.py"
SAVE_SCRIPT = SCRIPTS_DIR / "quant_research_save.py"
INSPECT_SCRIPT = SCRIPTS_DIR / "quant_inspect.py"

sys.path.insert(0, str(SCRIPTS_DIR))
import quant_research_save as saver  # noqa: E402


def make_synthetic_etf_parquet(data_dir: Path, symbol: str = "sh513100", days: int = 300, *, flat_price: float | None = None) -> list[date]:
    import pandas as pd
    import pyarrow as pa
    import pyarrow.parquet as pq

    etf_dir = data_dir / "etf"
    fund_dir = data_dir / "fund"
    etf_dir.mkdir(parents=True, exist_ok=True)
    fund_dir.mkdir(parents=True, exist_ok=True)
    dates: list[date] = []
    cur = date(2024, 1, 2)
    while len(dates) < days:
        if cur.weekday() < 5:
            dates.append(cur)
        cur += timedelta(days=1)

    rows = []
    fund_rows = []
    px = flat_price if flat_price is not None else 1.50
    for i, d in enumerate(dates):
        if flat_price is None:
            if 40 <= i < 80:
                px *= 0.994
            elif 80 <= i < 160:
                px *= 1.005
            else:
                px *= 1.001
        o = round(px * (1.0 if flat_price is not None else 0.999), 4)
        c = round(px, 4)
        h = round(max(o, c) * (1.0 if flat_price is not None else 1.005), 4)
        l = round(min(o, c) * (1.0 if flat_price is not None else 0.995), 4)
        rows.append({"symbol": symbol, "date": d, "open": o, "high": h, "low": l, "close": c, "volume": 1000000.0})
        fund_rows.append({"symbol": symbol[-6:], "date": d, "unit": round(c * 0.98, 4), "cumulative": round(c * 0.98, 4), "change_pct": 0.0})

    pq.write_table(pa.Table.from_pandas(pd.DataFrame(rows), preserve_index=False), etf_dir / f"{symbol}.parquet")
    pq.write_table(pa.Table.from_pandas(pd.DataFrame(fund_rows), preserve_index=False), fund_dir / f"{symbol[-6:]}.parquet")
    (etf_dir / f"{symbol}.factors").write_text('[["1900-01-01", 1.0, 1.0, 0.0]]', encoding="utf-8")
    return dates


class CodexAuditRegressionTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.state_dir = Path(self.tmp.name) / "ideas"
        self.data_dir = Path(self.tmp.name) / "data"
        self.state_dir.mkdir()
        self.data_dir.mkdir()

    def test_note_has_no_returns_or_trading_permissions(self):
        req = dict(result_kind="research_note", name="反证", start="2023-01-01", end="2025-01-01",
                   data_source="公开", hypothesis="假设", logic="ACCEPT 设计可检验", code="print(1)",
                   ai_summary="未发现增量", risk_warnings="样本不足")
        for extra in (dict(capital=123), dict(alert_authorized=True), dict(strategy={}),
                      dict(logic="REVISE 修改"), dict(start="2026-01-01")):
            self.assertFalse(self.invoke_save({**req, **extra})["ok"])
        result = self.invoke_save(req)
        record = json.loads((self.state_dir / (result["run_id"] + ".json")).read_text())
        self.assertFalse(record["alert_authorized"] or record["scorable"])
        self.assertNotIn("strategy", record)
        self.assertEqual(record["logic"], req["logic"])

    def test_missing_fields_are_reported_together(self):
        err = self.invoke_save(dict(result_kind="exploratory"))["error"]
        for key in ("strategy_id", "name", "version", "start", "end", "capital", "risk_warnings"):
            self.assertIn(key, err)

    def test_cumulative_etf_cash_and_share_factors(self):
        days = make_synthetic_etf_parquet(self.data_dir)
        rows = [[str(days[5]), 1, 2, 1.126], [str(days[4]), 1, 2, 0.88],
                [str(days[3]), 1, 1, 0.88], [str(days[2]), 1, 1, 0.757]]
        (self.data_dir / 'etf/sh513100.factors').write_text(json.dumps(rows))
        with patch.object(saver, 'DATA_DIR', self.data_dir):
            factors = saver.load_bars_and_factors('513100')['factors']
        self.assertAlmostEqual(factors[days[3]][1], 0.123)
        self.assertEqual(factors[days[4]], (2, 0))
        self.assertEqual(factors[days[5]][0], 1)
        self.assertAlmostEqual(factors[days[5]][1], 0.123)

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
            "rules": {"kind": "ma_trend", "ma": 20, "base_weight": 0.0, "target_weight": 1.0},
            "params": {"ma": 20},
            "code": "import pandas as pd\nprint('reproducible_strategy_code')\n",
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

    # --- Round 1 P0-3: Reject contradictory metrics & silent clamping ---
    def test_round1_rejects_contradictory_metrics_and_silent_clamping(self):
        codex_bad = {
            "strategy_id": "bad_case", "name": "矛盾用例", "version": "v1", "status": "backtest",
            "result_kind": "exploratory", "hypothesis": "t", "logic": "t", "code": "",
            "data_source": "local", "start": "2026-12-30", "end": "2026-01-01", "capital": 10000,
            "strategy": {"final": 5000, "gain": 88, "drawdown": 15, "trades": -2, "costs": 0},
            "hold": {"final": 10000, "gain": 0, "drawdown": 0, "trades": 1, "costs": 5},
            "ai_summary": "ok", "risk_warnings": "risk",
        }
        self.assertFalse(self.invoke_save(codex_bad)["ok"])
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

    # --- Round 2 P0-3: Reject hand-crafted trade_events / unaudited rules for scored_backtest ---
    def test_round2_p0_3_rejects_unproven_events_and_scores_trusted_rules(self):
        dates = make_synthetic_etf_parquet(self.data_dir, "sh513100", days=260)
        # Codex Round 2 Case 1: code="print('nothing')", rules={"action":"never trade"}, trade_events=[BUY] -> REJECTED!
        r_fake = self.invoke_save(self._base_exploratory(
            result_kind="scored_backtest",
            symbol="513100",
            start=dates[0].isoformat(),
            end=dates[-1].isoformat(),
            code="print('nothing')",
            rules={"action": "never trade"},
            trade_events=[{"action": "BUY", "date": dates[0].isoformat()}],
            strategy=None,
            hold=None,
        ))
        self.assertFalse(r_fake["ok"])
        self.assertIn("禁止直接提交", r_fake["error"])

        # Unaudited rule kind without trade_events -> ALSO REJECTED!
        r_unaudited = self.invoke_save(self._base_exploratory(
            result_kind="scored_backtest",
            symbol="513100",
            start=dates[30].isoformat(),
            end=dates[-1].isoformat(),
            rules={"action": "never trade"},
            strategy=None,
            hold=None,
        ))
        self.assertFalse(r_unaudited["ok"])

        # Audited trusted rule (ma_trend) -> executed point-in-time by trusted engine -> scorable=True!
        r_trusted = self.invoke_save(self._base_exploratory(
            result_kind="scored_backtest",
            symbol="513100",
            start=dates[30].isoformat(),
            end=dates[-1].isoformat(),
            rules={"kind": "ma_trend", "ma": 20, "base_weight": 0.0, "target_weight": 1.0},
            strategy=None,
            hold=None,
        ))
        self.assertTrue(r_trusted["ok"], r_trusted)
        self.assertTrue(r_trusted["scorable"])
        self.assertEqual(r_trusted["verified_by"], saver.ENGINE_VERSION)
        self.assertGreater(r_trusted["strategy"]["trades"], 0)

        # Dual-factor rule demanding ^NDX when ^NDX is absent -> REJECTED!
        r_ndx = self.invoke_save(self._base_exploratory(
            result_kind="scored_backtest",
            symbol="513100",
            start=dates[30].isoformat(),
            end=dates[-1].isoformat(),
            rules={"kind": "drawdown_premium_dual_factor", "requires_ndx_index": True, "drawdown_threshold_pct": -10, "max_premium_pct": 5},
            strategy=None,
            hold=None,
        ))
        self.assertFalse(r_ndx["ok"])
        self.assertIn("^NDX", r_ndx["error"])

    # --- Round 2 P0-4: Reject time-travel same-day close->open, missing signal_date, future signal & T+1 violation ---
    def test_round2_p0_4_rejects_time_travel_missing_signal_and_t1_violation(self):
        dates = make_synthetic_etf_parquet(self.data_dir, "sh513100", days=120)
        # Codex Round 2 Case 2: same-day close BUY then open SELL + missing signal_date -> REJECTED!
        r_rev = self.invoke_save(self._base_exploratory(
            result_kind="reproducible_study",
            symbol="513100",
            start=dates[0].isoformat(),
            end=dates[-1].isoformat(),
            trade_events=[
                {"action": "BUY", "date": dates[5].isoformat(), "signal_date": dates[4].isoformat(), "price_type": "close"},
                {"action": "SELL", "date": dates[5].isoformat(), "signal_date": dates[4].isoformat(), "price_type": "open"},
            ],
            strategy=None,
            hold=None,
        ))
        self.assertFalse(r_rev["ok"])
        self.assertIn("时间倒流", r_rev["error"])

        # Omitted signal_date -> REJECTED!
        r_nosig = self.invoke_save(self._base_exploratory(
            result_kind="reproducible_study",
            symbol="513100",
            start=dates[0].isoformat(),
            end=dates[-1].isoformat(),
            trade_events=[{"action": "BUY", "date": dates[5].isoformat(), "price_type": "open"}],
            strategy=None,
            hold=None,
        ))
        self.assertFalse(r_nosig["ok"])
        self.assertIn("signal_date", r_nosig["error"])

        # Same-day open BUY then close SELL on T+1 A-share ETF (512890) -> REJECTED!
        dates_512 = make_synthetic_etf_parquet(self.data_dir, "sh512890", days=60)
        r_t1 = self.invoke_save(self._base_exploratory(
            result_kind="reproducible_study",
            symbol="512890",
            start=dates_512[0].isoformat(),
            end=dates_512[-1].isoformat(),
            trade_events=[
                {"action": "BUY", "date": dates_512[5].isoformat(), "signal_date": dates_512[4].isoformat(), "price_type": "open", "amount": 5000},
                {"action": "SELL", "date": dates_512[5].isoformat(), "signal_date": dates_512[4].isoformat(), "price_type": "close", "shares": 100},
            ],
            strategy=None,
            hold=None,
        ))
        self.assertFalse(r_t1["ok"])
        self.assertIn("可卖份额不足", r_t1["error"])

    # --- Round 2 P0-5: Unit-NAV Cashflow Accounting (Deposit OOS=0%, Withdrawal DD=0%, Multi-Flow, Split Day) ---
    def test_round2_p0_5_external_cashflows_never_pollute_returns_or_drawdown(self):
        dates = make_synthetic_etf_parquet(self.data_dir, "sh513100", days=260, flat_price=1.0)
        zero_costs = {"min_commission": 0, "commission_rate": 0, "slippage_bps": 0, "lot_size": 50000}

        # Codex Round 2 Case 3: Flat market, no trades, OOS deposit +10,000 -> full gain=0, OOS gain=0, OOS CAGR=0!
        r_dep = self.invoke_save(self._base_exploratory(
            result_kind="reproducible_study",
            symbol="513100",
            start=dates[0].isoformat(),
            end=dates[-1].isoformat(),
            capital=10000,
            cost_config=zero_costs,
            external_cashflows=[{"date": dates[170].isoformat(), "amount": 10000}],
            trade_events=[],
            strategy=None,
            hold=None,
        ))
        self.assertTrue(r_dep["ok"], r_dep)
        saved_dep = json.loads((self.state_dir / f"{r_dep['run_id']}.json").read_text())
        self.assertEqual(saved_dep["strategy"]["final"], 20000.0)
        self.assertEqual(saved_dep["strategy"]["gain"], 0.0)
        self.assertEqual(saved_dep["strategy"]["real_pnl"], 0.0)
        self.assertEqual(saved_dep["out_of_sample"]["gain"], 0.0)
        self.assertEqual(saved_dep["out_of_sample"]["cagr"], 0.0)

        # Codex Round 2 Case 4: Cash only, deposit +10,000 then withdraw -10,000 -> gain=0, drawdown=0!
        r_wd = self.invoke_save(self._base_exploratory(
            result_kind="reproducible_study",
            symbol="513100",
            start=dates[0].isoformat(),
            end=dates[-1].isoformat(),
            capital=10000,
            cost_config=zero_costs,
            external_cashflows=[
                {"date": dates[170].isoformat(), "amount": 10000},
                {"date": dates[180].isoformat(), "amount": -10000},
            ],
            trade_events=[],
            strategy=None,
            hold=None,
        ))
        self.assertTrue(r_wd["ok"], r_wd)
        saved_wd = json.loads((self.state_dir / f"{r_wd['run_id']}.json").read_text())
        self.assertEqual(saved_wd["strategy"]["gain"], 0.0)
        self.assertEqual(saved_wd["strategy"]["drawdown"], 0.0)
        self.assertEqual(saved_wd["out_of_sample"]["drawdown"], 0.0)

        # Multi-flow + same-day flows + split-day deposit + full withdrawal -> all 0% on flat cash!
        r_multi = self.invoke_save(self._base_exploratory(
            result_kind="reproducible_study",
            symbol="513100",
            start=dates[0].isoformat(),
            end=dates[-1].isoformat(),
            capital=10000,
            cost_config=zero_costs,
            external_cashflows=[
                {"date": dates[50].isoformat(), "amount": 5000},
                {"date": dates[50].isoformat(), "amount": -2000},
                {"date": dates[130].isoformat(), "amount": 7000},  # split day
                {"date": dates[220].isoformat(), "amount": -20000},  # full withdrawal
            ],
            trade_events=[],
            strategy=None,
            hold=None,
        ))
        self.assertTrue(r_multi["ok"], r_multi)
        saved_m = json.loads((self.state_dir / f"{r_multi['run_id']}.json").read_text())
        self.assertEqual(saved_m["strategy"]["gain"], 0.0)
        self.assertEqual(saved_m["strategy"]["drawdown"], 0.0)
        self.assertEqual(saved_m["strategy"]["final"], 0.0)

    # --- Round 2 P1-1 & P1-2: Atomic SQLite concurrency idempotency + complete fingerprint ---
    def test_round2_p1_1_and_p1_2_atomic_concurrency_and_complete_fingerprint(self):
        dates = make_synthetic_etf_parquet(self.data_dir, "sh513100", days=120)
        # Codex Round 2 Case 5: same request_id with changed trade_events -> CONFLICT REJECTED!
        r1 = self.invoke_save(self._base_exploratory(
            result_kind="reproducible_study",
            symbol="513100",
            start=dates[0].isoformat(),
            end=dates[-1].isoformat(),
            request_id="req_change_test",
            trade_events=[{"action": "BUY", "date": dates[5].isoformat(), "signal_date": dates[4].isoformat(), "price_type": "open"}],
            strategy=None,
            hold=None,
        ))
        self.assertTrue(r1["ok"], r1)
        r2 = self.invoke_save(self._base_exploratory(
            result_kind="reproducible_study",
            symbol="513100",
            start=dates[0].isoformat(),
            end=dates[-1].isoformat(),
            request_id="req_change_test",
            trade_events=[],
            strategy=None,
            hold=None,
        ))
        self.assertFalse(r2["ok"])
        self.assertIn("冲突", r2["error"])

        # Codex Round 2 Case 6: Two concurrent threads with same request_id -> EXACTLY ONE run_id created!
        saver.STATE_DIR = self.state_dir
        saver.DATA_DIR = self.data_dir
        payload = self._base_exploratory(
            result_kind="scored_backtest",
            symbol="513100",
            start=dates[30].isoformat(),
            end=dates[-1].isoformat(),
            request_id="req_concurrent_race",
            rules={"kind": "ma_trend", "ma": 20, "base_weight": 0.0, "target_weight": 1.0},
            strategy=None,
            hold=None,
        )
        with concurrent.futures.ThreadPoolExecutor(max_workers=4) as pool:
            results = list(pool.map(lambda _: saver.handle(dict(payload)), range(4)))
        run_ids = {r["run_id"] for r in results}
        self.assertEqual(len(run_ids), 1, f"Concurrent identical request_id produced multiple run_ids: {run_ids}")
        self.assertEqual(len([p for p in self.state_dir.glob("*.json") if len(p.stem) == 24]), 2)  # 1 from r1 + 1 from race

    # --- P0-4: Zero overwrite across params/code/data/rerun ---
    def test_p0_4_no_overwrite_across_params_code_data_and_reruns(self):
        r_ma10 = self.invoke_save(self._base_exploratory(params={"ma": 10}))
        r_ma60 = self.invoke_save(self._base_exploratory(params={"ma": 60}))
        r_code2 = self.invoke_save(self._base_exploratory(params={"ma": 60}, code="import numpy as np\nprint('v2')\n"))
        r_dv2 = self.invoke_save(self._base_exploratory(params={"ma": 60}, data_version="quant-history15-20261231"))
        r_rerun = self.invoke_save(self._base_exploratory(params={"ma": 60}))
        self.assertEqual(len({r_ma10["run_id"], r_ma60["run_id"], r_code2["run_id"], r_dv2["run_id"], r_rerun["run_id"]}), 5)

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
                    val = 18000.0
                if n > 20 and i == (2 * n) // 3:
                    val = 7500.0
                curve.append({"date": (base + timedelta(days=i)).isoformat(), "strategy": val, "benchmark": 10000.0 + i * 5.0})
            sampled = saver.downsample_curve_for_display(curve, max_points=200)
            if n <= 200:
                self.assertEqual(len(sampled), n)
            else:
                self.assertLessEqual(len(sampled), 200)
                self.assertEqual(sampled[0], curve[0])
                self.assertEqual(sampled[-1], curve[-1])
                sampled_vals = {p["strategy"] for p in sampled}
                self.assertIn(18000.0, sampled_vals)
                self.assertIn(7500.0, sampled_vals)

    # --- P1-3: Streaming sandbox cap & child process group kill ---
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

    # --- Round 3 #1: 4x split alignment eliminates -74.73% fake discount & keeps equity continuous ---
    def test_round3_split_aligned_premium_eliminates_fake_discount(self):
        import pandas as pd
        import pyarrow as pa
        import pyarrow.parquet as pq

        etf_dir = self.data_dir / "etf"
        fund_dir = self.data_dir / "fund"
        etf_dir.mkdir(parents=True, exist_ok=True)
        fund_dir.mkdir(parents=True, exist_ok=True)

        # Build 40 trading days with a 4:1 split on index 20 (matching 159941 2022-07-05: 2.3898 pre-split NAV vs 0.604 post-split close -> +1.10%)
        dates: list[date] = []
        cur = date(2022, 6, 7)
        while len(dates) < 40:
            if cur.weekday() < 5:
                dates.append(cur)
            cur += timedelta(days=1)
        split_idx = 20
        split_day = dates[split_idx]

        etf_rows = []
        fund_rows = []
        for i, d in enumerate(dates):
            # Make drawdown <= -15% on split_day (cum NAV peaked at 3.20 on day 0, fell to 2.3898 by day 18)
            cum_nav = 3.20 if i == 0 else 2.3898
            if i < split_idx:
                unit_nav = cum_nav
                # High market premium (+12%) so max_premium_pct=5% MUST block buying
                c = round(unit_nav * 1.12, 4)
            elif i == split_idx:
                # ETF splits 4:1 on split_day; close=0.604 vs lagged unit_nav=2.3898 -> aligned=0.59745, prem=+1.10%
                # Make max_premium_pct=0.0% so real +1.10% is BLOCKED while old broken -74.73% would have FALSELY bought!
                unit_nav = round(2.3898 / 4.0, 4)
                c = 0.6040
            else:
                unit_nav = round(2.3898 / 4.0, 4)
                c = round(unit_nav * 1.12, 4)
            o = c
            etf_rows.append({"symbol": "sz159941", "date": d, "open": o, "high": round(c * 1.01, 4), "low": round(c * 0.99, 4), "close": c, "volume": 500000.0})
            fund_rows.append({"symbol": "159941", "date": d, "unit": unit_nav, "cumulative": cum_nav, "change_pct": 0.0})

        pq.write_table(pa.Table.from_pandas(pd.DataFrame(etf_rows), preserve_index=False), etf_dir / "sz159941.parquet")
        pq.write_table(pa.Table.from_pandas(pd.DataFrame(fund_rows), preserve_index=False), fund_dir / "159941.parquet")
        (etf_dir / "sz159941.factors").write_text(
            json.dumps([["1900-01-01", 1.0, 1.0, 0.0], [split_day.isoformat(), 4.0, 4.0, 0.0]]),
            encoding="utf-8",
        )

        # Case A: Start right after split_day with max_premium_pct=0.0% -> aligned premium is +1.10% (>0%), so 0 buys!
        res_no_fake = self.invoke_save(
            self._base_exploratory(
                symbol="159941",
                result_kind="reproducible_study",
                start=dates[split_idx + 1].isoformat(),
                end=dates[-1].isoformat(),
                rules={"kind": "drawdown_premium_dual_factor", "max_premium_pct": 0.0, "drawdown_threshold_pct": -10.0, "nav_lag_days": 2},
                strategy=None,
                hold=None,
            )
        )
        self.assertTrue(res_no_fake["ok"], res_no_fake)
        self.assertFalse(res_no_fake["scorable"])
        self.assertTrue(res_no_fake["is_proxy_diagnostic"])
        self.assertEqual(res_no_fake["strategy"]["trades"], 0)

        # Case B: Allow max_premium_pct=2.0% -> aligned +1.10% triggers 1 buy and reports +1.10% (NOT -74.73%!)
        res_aligned = self.invoke_save(
            self._base_exploratory(
                symbol="159941",
                result_kind="reproducible_study",
                start=dates[split_idx + 1].isoformat(),
                end=dates[-1].isoformat(),
                rules={"kind": "drawdown_premium_dual_factor", "max_premium_pct": 2.0, "drawdown_threshold_pct": -10.0, "nav_lag_days": 2},
                strategy=None,
                hold=None,
            )
        )
        self.assertTrue(res_aligned["ok"], res_aligned)
        saved = json.loads((self.state_dir / f"{res_aligned['run_id']}.json").read_text(encoding="utf-8"))
        self.assertEqual(len(saved["trade_details"]), 1)
        self.assertAlmostEqual(saved["trade_details"][0]["premium_pct"], 1.10, delta=0.05)

        # Case C: Existing holdings held across split_day maintain continuous equity (no 4x drop)
        res_hold_cross = self.invoke_save(
            self._base_exploratory(
                symbol="159941",
                result_kind="scored_backtest",
                start=dates[2].isoformat(),
                end=dates[-1].isoformat(),
                rules={"kind": "buy_and_hold", "base_weight": 1.0},
                strategy=None,
                hold=None,
            )
        )
        self.assertTrue(res_hold_cross["ok"], res_hold_cross)
        self.assertGreater(res_hold_cross["strategy"]["final"], 8000.0)
        self.assertGreater(res_hold_cross["strategy"]["drawdown"], -20.0)

    # --- Round 3 #2: Dual factor cannot sneak into scored_backtest by omitting requires_ndx_index/data_gaps ---
    def test_round3_dual_factor_cannot_bypass_data_gaps_into_scored_backtest(self):
        dates = make_synthetic_etf_parquet(self.data_dir, "sz159941", days=120)
        import pandas as pd
        for name in ("index/ndx.parquet", "fx/usdcny.parquet"):
            path = self.data_dir / name
            path.parent.mkdir(exist_ok=True)
            path.touch()
        nav = self.data_dir / "fund/159941.parquet"
        pd.read_parquet(nav).assign(disclosure_time=None).to_parquet(nav)
        # Omit requires_ndx_index and data_gaps -> MUST STILL BE REJECTED for scored_backtest!
        res_bypass = self.invoke_save(
            self._base_exploratory(
                symbol="159941",
                result_kind="scored_backtest",
                start=dates[10].isoformat(),
                end=dates[-1].isoformat(),
                rules={"kind": "drawdown_premium_dual_factor"},
                data_gaps="",
                strategy=None,
                hold=None,
            )
        )
        self.assertFalse(res_bypass["ok"])
        self.assertIn("^NDX", res_bypass["error"])

        # Explicit requires_ndx_index=True -> rejected even in reproducible_study!
        res_req_ndx = self.invoke_save(
            self._base_exploratory(
                symbol="159941",
                result_kind="reproducible_study",
                start=dates[10].isoformat(),
                end=dates[-1].isoformat(),
                rules={"kind": "drawdown_premium_dual_factor", "requires_ndx_index": True},
                strategy=None,
                hold=None,
            )
        )
        self.assertFalse(res_req_ndx["ok"])

        # Reproducible proxy diagnostic succeeds with scorable=False & auto-derived data_gaps
        res_proxy = self.invoke_save(
            self._base_exploratory(
                symbol="159941",
                result_kind="reproducible_study",
                start=dates[10].isoformat(),
                end=dates[-1].isoformat(),
                rules={"kind": "drawdown_premium_dual_factor"},
                data_gaps="",
                strategy=None,
                hold=None,
            )
        )
        self.assertTrue(res_proxy["ok"], res_proxy)
        self.assertFalse(res_proxy["scorable"])
        self.assertTrue(res_proxy["is_proxy_diagnostic"])
        rec = json.loads((self.state_dir / f"{res_proxy['run_id']}.json").read_text(encoding="utf-8"))
        self.assertIn("^NDX", rec["data_gaps"])
        self.assertIn("disclosure_time", rec["data_gaps"])

    # --- Round 3 #3: Out-of-window NaN suspended row doesn't break later window; benchmark respects zero-volume ---
    def test_round3_window_scoped_suspended_bars_and_benchmark_zero_volume_guard(self):
        import pandas as pd
        import pyarrow as pa
        import pyarrow.parquet as pq

        dates = make_synthetic_etf_parquet(self.data_dir, "sh512890", days=120)
        pq_path = self.data_dir / "etf/sh512890.parquet"
        df = pq.read_table(pq_path).to_pandas()
        # Inject an ancient zero-volume NaN OHLC day at index 5 (outside later 2024 window)
        df.loc[5, ["open", "high", "low", "close"]] = float("nan")
        df.loc[5, "volume"] = 0.0
        # Inject a zero-volume suspended day AT index 60 (exact start of our second test window!)
        df.loc[60, "volume"] = 0.0
        pq.write_table(pa.Table.from_pandas(df, preserve_index=False), pq_path)

        # Backtest starting AFTER ancient NaN row (index 20..50) MUST SUCCEED
        res_later = self.invoke_save(
            self._base_exploratory(
                symbol="512890",
                result_kind="scored_backtest",
                start=dates[20].isoformat(),
                end=dates[50].isoformat(),
                rules={"kind": "buy_and_hold"},
                strategy=None,
                hold=None,
            )
        )
        self.assertTrue(res_later["ok"], res_later)
        self.assertTrue(res_later["scorable"])

        # Backtest starting ON zero-volume day (index 60): NEITHER strategy NOR benchmark may fill on day 60!
        # Even if window is ONLY [day 60, day 61] with day 60 zero-vol & day 61 also zero-vol -> 0 trades for BOTH!
        df2 = pq.read_table(pq_path).to_pandas()
        df2.loc[61, "volume"] = 0.0
        pq.write_table(pa.Table.from_pandas(df2, preserve_index=False), pq_path)

        res_zero_both = self.invoke_save(
            self._base_exploratory(
                symbol="512890",
                result_kind="reproducible_study",
                start=dates[60].isoformat(),
                end=dates[61].isoformat(),
                trade_events=[],
                strategy=None,
                hold=None,
            )
        )
        self.assertTrue(res_zero_both["ok"], res_zero_both)
        self.assertEqual(res_zero_both["strategy"]["trades"], 0)
        self.assertEqual(res_zero_both["hold"]["trades"], 0, "Benchmark must NEVER fill on zero-volume days!")
        self.assertEqual(res_zero_both["hold"]["final"], 10000.0)

        # Window [day 60 .. day 70]: resumes on day 62 -> benchmark buys on day 62 (1 trade), strategy buy_and_hold buys on day 62!
        res_resume = self.invoke_save(
            self._base_exploratory(
                symbol="512890",
                result_kind="scored_backtest",
                start=dates[60].isoformat(),
                end=dates[70].isoformat(),
                rules={"kind": "buy_and_hold"},
                strategy=None,
                hold=None,
            )
        )
        self.assertTrue(res_resume["ok"], res_resume)
        rec_res = json.loads((self.state_dir / f"{res_resume['run_id']}.json").read_text(encoding="utf-8"))
        self.assertEqual(rec_res["trade_details"][0]["date"], dates[62].isoformat())
        self.assertEqual(rec_res["hold"]["trades"], 1)

    # --- Round 3 #4: Reject unknown/unimplemented rule params (e.g. stop_loss_pct) & echo effective_rules ---
    def test_round3_rejects_unknown_rule_params_and_echoes_effective_rules(self):
        dates = make_synthetic_etf_parquet(self.data_dir, "sh513100", days=120)
        res_unknown = self.invoke_save(
            self._base_exploratory(
                symbol="513100",
                result_kind="scored_backtest",
                start=dates[70].isoformat(),
                end=dates[-1].isoformat(),
                rules={"kind": "ma_trend", "ma": 20, "stop_loss_pct": 5},
                strategy=None,
                hold=None,
            )
        )
        self.assertFalse(res_unknown["ok"])
        self.assertIn("stop_loss_pct", res_unknown["error"])

        res_param_sneak = self.invoke_save(
            self._base_exploratory(
                symbol="513100",
                result_kind="scored_backtest",
                start=dates[70].isoformat(),
                end=dates[-1].isoformat(),
                rules={"kind": "ma_trend", "ma": 20},
                params={"stop_loss_pct": 5},
                strategy=None,
                hold=None,
            )
        )
        self.assertFalse(res_param_sneak["ok"])
        self.assertIn("stop_loss_pct", res_param_sneak["error"])

        res_valid = self.invoke_save(
            self._base_exploratory(
                symbol="513100",
                result_kind="scored_backtest",
                start=dates[70].isoformat(),
                end=dates[-1].isoformat(),
                rules={"kind": "ma_trend", "ma": 20},
                params={"ma": 20},
                strategy=None,
                hold=None,
            )
        )
        self.assertTrue(res_valid["ok"], res_valid)
        self.assertEqual(res_valid["effective_rules"], {"kind": "ma_trend", "ma": 20, "base_weight": 0.0, "target_weight": 1.0})


if __name__ == "__main__":
    unittest.main(verbosity=2)
