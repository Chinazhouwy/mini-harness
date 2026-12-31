#!/usr/bin/env python3
"""Trusted backtest scorer, invariant validator & immutable writer for Strategy Arena.

Security & credibility invariants (P0-3, P0-4, P1-2):
1. The untrusted Python sandbox NEVER has write permission to /var/lib/quant-research-ideas.
2. AI CANNOT self-report official scored backtest metrics:
   - result_kind == 'scored_backtest' MUST supply symbol + trade_events + reproducible code/rules;
     this trusted service reads raw market Parquet & .factors from read-only QUANT_DATA_DIR and
     independently recomputes daily cash, shares, full equity curve, CAGR, max drawdown, costs,
     benchmark, excess return, and in-sample/out-of-sample splits.
   - result_kind == 'exploratory' is explicitly marked scorable=False (never enters formal ranking)
     and STILL fails closed on any mathematical contradiction, negative trades, positive drawdown,
     invalid date order, or missing code.
3. Failed runs are recorded honestly with run_status='failed' and failure_reason; never disguised.
4. Immutable runs (O_CREAT|O_EXCL): different params, code, data version, or manual reruns ALWAYS
   produce a distinct run_id and NEVER overwrite past experiments. Same request_id + same fingerprint
   returns the existing run_id idempotently.
5. Full raw equity curve (equity_curve_full) & full trade details are persisted without loss;
   display downsampling ALWAYS preserves first point, last point (== final), global peak/trough,
   and maximum-drawdown peak/trough.
6. Research runs can NEVER auto-promote to 'confirmed' formal alerts (alert_authorized=False).
"""

from __future__ import annotations

import hashlib
import json
import math
import os
import re
import secrets
import sys
import time
from datetime import date, datetime
from pathlib import Path
from typing import Any
from zoneinfo import ZoneInfo

TZ = ZoneInfo("Asia/Shanghai")
ENGINE_VERSION = "trusted-scorer-v2"
STATE_DIR = Path(os.environ.get("STATE_DIRECTORY", "/var/lib/quant-research-ideas"))
DATA_DIR = Path(os.environ.get("QUANT_DATA_DIR", "/data/quant-history15"))

MAX_REQUEST_BYTES = 512 * 1024
MAX_CODE_CHARS = 24_000
DISPLAY_CURVE_POINTS = 200

ALLOWED_STATUSES = {"draft", "backtest", "paper", "paused", "archived"}
FORBIDDEN_STATUSES = {"confirmed", "live", "alert", "active_alert", "trading"}
ALLOWED_RESULT_KINDS = {"scored_backtest", "exploratory"}
SECRET_PATTERN = re.compile(r"(?:oc_sk_[A-Za-z0-9_-]{8,}|sk-[A-Za-z0-9_-]{16,}|BEGIN [A-Z ]*PRIVATE KEY)")
ID_PATTERN = re.compile(r"^[a-z0-9][a-z0-9_-]{1,47}$")
VER_PATTERN = re.compile(r"^[A-Za-z0-9._-]{1,24}$")
SYMBOL_PATTERN = re.compile(r"^(?:sh|sz|bj)?[0-9]{6}$")


def canonical_json(obj: Any) -> str:
    return json.dumps(obj, ensure_ascii=False, sort_keys=True, separators=(",", ":"), allow_nan=False)


def sha256_hex(text: str) -> str:
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def parse_iso_date(raw: Any, field: str) -> date:
    if not isinstance(raw, str) or not raw.strip():
        raise ValueError(f"缺少或非法日期字段: {field}")
    try:
        return date.fromisoformat(raw.strip()[:10])
    except ValueError as exc:
        raise ValueError(f"日期格式必须为 YYYY-MM-DD: {field}={raw}") from exc


def require_str(obj: dict[str, Any], key: str, max_len: int, *, allow_empty: bool = False) -> str:
    val = obj.get(key)
    if val is None:
        if allow_empty:
            return ""
        raise ValueError(f"缺少必填字段: {key}")
    if not isinstance(val, str):
        raise ValueError(f"字段 {key} 必须为字符串")
    s = val.strip()
    if not allow_empty and not s:
        raise ValueError(f"字段 {key} 不能为空")
    if len(s) > max_len:
        raise ValueError(f"字段 {key} 超出长度限制 ({len(s)} > {max_len})")
    return s


def strict_num(val: Any, name: str, *, default: float | None = None) -> float:
    if val is None:
        if default is not None:
            return default
        raise ValueError(f"缺少数值字段: {name}")
    if isinstance(val, bool):
        raise ValueError(f"字段 {name} 不能为布尔值")
    try:
        f = float(val)
    except (TypeError, ValueError) as exc:
        raise ValueError(f"字段 {name} 不是合法数字") from exc
    if not math.isfinite(f):
        raise ValueError(f"字段 {name} 不能为 NaN 或 Infinity")
    return f


def strict_non_negative_int(val: Any, name: str) -> int:
    if isinstance(val, bool) or not isinstance(val, (int, float)):
        raise ValueError(f"字段 {name} 必须为非负整数")
    if isinstance(val, float) and (not math.isfinite(val) or not val.is_integer()):
        raise ValueError(f"字段 {name} 必须为整数")
    iv = int(val)
    if iv < 0:
        raise ValueError(f"字段 {name} 不能为负数（收到 {iv}，禁止静默修正）")
    return iv


def compute_max_drawdown(values: list[float]) -> tuple[float, int, int]:
    """Returns (max_drawdown_pct <= 0.0, peak_idx, trough_idx) from full un-sampled curve."""
    if len(values) < 2:
        return 0.0, 0, 0
    peak_val = values[0]
    peak_idx = 0
    best_dd = 0.0
    best_peak = 0
    best_trough = 0
    for i, v in enumerate(values):
        if v > peak_val:
            peak_val = v
            peak_idx = i
        if peak_val > 0:
            dd = (v / peak_val - 1.0) * 100.0
            if dd < best_dd:
                best_dd = dd
                best_peak = peak_idx
                best_trough = i
    return round(best_dd, 2), best_peak, best_trough


def compute_cagr(start_val: float, end_val: float, start_d: date, end_d: date) -> float:
    days = (end_d - start_d).days
    if days <= 0 or start_val <= 0 or end_val <= 0:
        return 0.0
    years = days / 365.25
    if years < 0.05:
        return round((end_val / start_val - 1.0) * 100.0, 2)
    return round(((end_val / start_val) ** (1.0 / years) - 1.0) * 100.0, 2)


def downsample_curve_for_display(full_curve: list[dict[str, Any]], max_points: int = DISPLAY_CURVE_POINTS) -> list[dict[str, Any]]:
    """Display-only downsampler. NEVER used for metric computation.

    Guarantees:
    - Preserves full curve untouched when len <= max_points (including 0, 1, 199, 200).
    - Always includes index 0 (first) and index N-1 (last).
    - Preserves global peak, global trough, and exact max-drawdown peak/trough indices.
    """
    n = len(full_curve)
    if max_points < 2:
        raise ValueError("max_points must be >= 2")
    if n <= max_points:
        return list(full_curve)

    strat_vals = [float(pt["strategy"]) for pt in full_curve]
    _, dd_peak, dd_trough = compute_max_drawdown(strat_vals)
    global_peak = max(range(n), key=lambda i: strat_vals[i])
    global_trough = min(range(n), key=lambda i: strat_vals[i])

    pinned = {0, n - 1, dd_peak, dd_trough, global_peak, global_trough}
    remaining = max_points - len(pinned)
    chosen = set(pinned)
    if remaining > 0:
        # Evenly sample across interior [1, n-2] without losing endpoints.
        for k in range(1, remaining + 1):
            idx = round(k * (n - 1) / (remaining + 1))
            idx = max(0, min(n - 1, idx))
            chosen.add(idx)
    ordered = sorted(chosen)
    if len(ordered) > max_points:
        # Keep all pinned indices and trim evenly from non-pinned.
        non_pinned = [i for i in ordered if i not in pinned]
        keep_non = max(0, max_points - len(pinned))
        trimmed = {non_pinned[round(k * (len(non_pinned) - 1) / max(1, keep_non - 1))] for k in range(keep_non)} if keep_non else set()
        ordered = sorted(pinned | trimmed)
    return [full_curve[i] for i in ordered]


def resolve_market_files(symbol: str) -> tuple[str, Path, Path | None]:
    sym = symbol.strip().lower()
    if not SYMBOL_PATTERN.fullmatch(sym):
        raise ValueError(f"非法证券代码: {symbol}")
    candidates: list[tuple[str, str]] = []
    if sym.startswith(("sh", "sz", "bj")):
        candidates.append(("etf", sym))
        candidates.append(("stock", sym))
        candidates.append(("bj", sym))
    else:
        prefix = "sz" if sym.startswith(("0", "1", "3")) else ("bj" if sym.startswith(("4", "8", "9")) else "sh")
        candidates.append(("etf", prefix + sym))
        candidates.append(("stock", prefix + sym))
        candidates.append(("bj", prefix + sym))
    for sub, full_sym in candidates:
        p = DATA_DIR / sub / f"{full_sym}.parquet"
        if p.is_file():
            fac = DATA_DIR / sub / f"{full_sym}.factors"
            return full_sym, p, fac if fac.is_file() else None
    raise ValueError(f"本地行情仓库 {DATA_DIR} 中找不到标的 {symbol} 的 Parquet 文件")


def load_bars_and_factors(symbol: str) -> tuple[str, list[dict[str, Any]], dict[date, tuple[float, float]]]:
    import pyarrow.parquet as pq

    full_sym, pq_path, fac_path = resolve_market_files(symbol)
    df = pq.read_table(pq_path).to_pandas()
    required_cols = {"date", "open", "high", "low", "close"}
    if not required_cols.issubset(set(df.columns)):
        raise ValueError(f"{pq_path.name} 缺少必要行情列: {required_cols - set(df.columns)}")
    df = df.sort_values("date").reset_index(drop=True)
    bars: list[dict[str, Any]] = []
    prev_d: date | None = None
    for row in df.itertuples(index=False):
        d = row.date if isinstance(row.date, date) else date.fromisoformat(str(row.date)[:10])
        if prev_d is not None and d <= prev_d:
            raise ValueError(f"{pq_path.name} 日期未严格递增: {d} <= {prev_d}")
        o, h, l, c = float(row.open), float(row.high), float(row.low), float(row.close)
        if not (all(math.isfinite(x) and x > 0 for x in (o, h, l, c)) and l <= min(o, c) and max(o, c) <= h + 1e-6):
            raise ValueError(f"{pq_path.name} 在 {d} 存在异常价格 OHLC=({o},{h},{l},{c})")
        bars.append({"date": d, "open": o, "high": h, "low": l, "close": c})
        prev_d = d

    # .factors format: [[date_str, factor_mult, split_ratio, dividend_per_share], ...]
    # Note: in quant-history15 etf/*.parquet, close/open are raw exchange prices; split events multiply share count
    # when crossing split date, or dividends credit cash. We parse events conservatively.
    events_by_date: dict[date, tuple[float, float]] = {}
    if fac_path is not None:
        raw_fac = json.loads(fac_path.read_text(encoding="utf-8"))
        if isinstance(raw_fac, list):
            for entry in raw_fac:
                if isinstance(entry, list) and len(entry) >= 4:
                    ed = date.fromisoformat(str(entry[0])[:10])
                    if ed.year >= 1990:
                        split_mult = float(entry[2]) if entry[2] else 1.0
                        div_cash = float(entry[3]) if entry[3] else 0.0
                        if split_mult > 0 and math.isfinite(split_mult) and math.isfinite(div_cash):
                            events_by_date[ed] = (split_mult, div_cash)
    return full_sym, bars, events_by_date


def detect_parquet_split_ratio(prev_close: float, curr_open: float, declared_split: float) -> float:
    """Apply split multiplier ONLY when raw prices actually drop by split factor (avoids double-counting adjusted bars)."""
    if declared_split <= 1.01 or prev_close <= 0 or curr_open <= 0:
        return 1.0
    observed_ratio = prev_close / curr_open
    if 0.6 * declared_split <= observed_ratio <= 1.5 * declared_split:
        return declared_split
    return 1.0


def score_trade_events_deterministically(
    *,
    symbol: str,
    start_d: date,
    end_d: date,
    capital: float,
    external_cashflows: list[dict[str, Any]],
    cost_config: dict[str, Any],
    trade_events: list[dict[str, Any]],
    oos_split_date: date | None,
) -> dict[str, Any]:
    """Independent deterministic replay & scoring engine backed by read-only raw Parquet data."""
    full_sym, all_bars, factor_events = load_bars_and_factors(symbol)
    bars = [b for b in all_bars if start_d <= b["date"] <= end_d]
    if len(bars) < 2:
        raise ValueError(f"标的 {full_sym} 在 {start_d} ~ {end_d} 内有效交易日不足（仅 {len(bars)} 天）")

    actual_start = bars[0]["date"]
    actual_end = bars[-1]["date"]
    data_end_global = all_bars[-1]["date"]
    bar_by_date = {b["date"]: b for b in bars}

    comm_rate = strict_num(cost_config.get("commission_rate"), "cost_config.commission_rate", default=0.0001)
    min_comm = strict_num(cost_config.get("min_commission"), "cost_config.min_commission", default=5.0)
    slip_bps = strict_num(cost_config.get("slippage_bps"), "cost_config.slippage_bps", default=5.0)
    lot_size = strict_non_negative_int(cost_config.get("lot_size", 100), "cost_config.lot_size")
    if not (0.0 <= comm_rate <= 0.05 and 0.0 <= min_comm <= 100.0 and 0.0 <= slip_bps <= 200.0 and lot_size >= 1):
        raise ValueError("cost_config 参数超出合理边界")

    # Parse external cashflows (explicitly tracked; never allowed to disguise losses).
    cf_by_date: dict[date, float] = {}
    net_external_cashflow = 0.0
    for cf in external_cashflows:
        if not isinstance(cf, dict):
            raise ValueError("external_cashflows 元素必须为对象")
        cfd = parse_iso_date(cf.get("date"), "external_cashflows.date")
        amt = strict_num(cf.get("amount"), "external_cashflows.amount")
        if not (actual_start <= cfd <= actual_end):
            raise ValueError(f"外部现金流日期 {cfd} 超出回测区间 [{actual_start}, {actual_end}]")
        cf_by_date[cfd] = cf_by_date.get(cfd, 0.0) + amt
        net_external_cashflow += amt

    # Validate & index trade_events with strict anti-lookahead checks.
    events_by_exec_date: dict[date, list[dict[str, Any]]] = {}
    for idx, ev in enumerate(trade_events):
        if not isinstance(ev, dict):
            raise ValueError(f"trade_events[{idx}] 必须为对象")
        exec_d = parse_iso_date(ev.get("date"), f"trade_events[{idx}].date")
        if exec_d not in bar_by_date:
            raise ValueError(f"trade_events[{idx}] 成交日期 {exec_d} 不在 {full_sym} 交易日历中")
        action = str(ev.get("action", "")).strip().upper()
        if action not in ("BUY", "SELL"):
            raise ValueError(f"trade_events[{idx}].action 必须为 BUY 或 SELL")
        price_type = str(ev.get("price_type", "open")).strip().lower()
        if price_type not in ("open", "close"):
            raise ValueError(f"trade_events[{idx}].price_type 必须为 open 或 close")
        sig_d_raw = ev.get("signal_date")
        if sig_d_raw is not None:
            sig_d = parse_iso_date(sig_d_raw, f"trade_events[{idx}].signal_date")
            if price_type == "open" and sig_d >= exec_d:
                raise ValueError(f"检测到未来函数：trade_events[{idx}] 开盘成交日 {exec_d} 不晚于信号日 {sig_d}")
            if price_type == "close" and sig_d > exec_d:
                raise ValueError(f"检测到未来函数：trade_events[{idx}] 信号日 {sig_d} 晚于成交日 {exec_d}")
        if ev.get("claimed_price") is not None:
            cp = strict_num(ev.get("claimed_price"), f"trade_events[{idx}].claimed_price")
            bar = bar_by_date[exec_d]
            if not (bar["low"] - 1e-6 <= cp <= bar["high"] + 1e-6):
                raise ValueError(
                    f"trade_events[{idx}] 申报价格 {cp} 不在 {exec_d} 实际可成交区间 [{bar['low']}, {bar['high']}] 内"
                )
        events_by_exec_date.setdefault(exec_d, []).append({**ev, "_action": action, "_price_type": price_type})

    # Replay strategy & buy-and-hold benchmark day by day on exact same calendar & cost model.
    cash = capital
    shares = 0
    total_comm = 0.0
    total_slip = 0.0
    executed_trades: list[dict[str, Any]] = []

    b_cash = capital
    b_shares = 0
    b_comm = 0.0
    b_slip = 0.0
    b_trades = 0

    full_curve: list[dict[str, Any]] = []
    # Track TWRR (time-weighted return) cleanly alongside capital-based return when external cashflows exist.
    twrr_factor = 1.0
    prev_strat_eq = capital

    for i, bar in enumerate(bars):
        d = bar["date"]
        o, c = bar["open"], bar["close"]

        if i > 0 and d in factor_events:
            decl_split, decl_div = factor_events[d]
            eff_split = detect_parquet_split_ratio(bars[i - 1]["close"], o, decl_split)
            if eff_split > 1.0:
                shares = int(round(shares * eff_split))
                b_shares = int(round(b_shares * eff_split))
            if decl_div > 0:
                cash += shares * decl_div
                b_cash += b_shares * decl_div

        # External cashflow applied at start of day before trading.
        day_cf = cf_by_date.get(d, 0.0)
        if day_cf != 0.0:
            if i > 0 and prev_strat_eq > 0:
                twrr_factor *= (cash + shares * o) / prev_strat_eq
            cash += day_cf
            b_cash += day_cf
            if cash < -1e-6 or b_cash < -1e-6:
                raise ValueError(f"{d} 外部流出后现金为负，不允许未经授权杠杆")
            prev_strat_eq = cash + shares * o

        # Benchmark buys on first bar open and deploys any subsequent positive inflow.
        if i == 0 or day_cf > 0:
            exec_px = o * (1.0 + slip_bps / 10000.0)
            max_lots = int(max(0.0, b_cash - min_comm) // (exec_px * lot_size))
            buy_qty = max_lots * lot_size
            while buy_qty > 0:
                notional = buy_qty * o
                comm = max(min_comm, notional * comm_rate)
                slip = notional * (slip_bps / 10000.0)
                if notional + comm + slip <= b_cash + 1e-6:
                    b_cash -= notional + comm + slip
                    b_shares += buy_qty
                    b_comm += comm
                    b_slip += slip
                    b_trades += 1
                    break
                buy_qty -= lot_size

        # Execute strategy trade intents for today.
        for ev in events_by_exec_date.get(d, []):
            action = ev["_action"]
            raw_px = o if ev["_price_type"] == "open" else c
            if action == "BUY":
                if ev.get("amount") is not None:
                    budget = strict_num(ev["amount"], "trade.amount")
                    if budget <= 0:
                        raise ValueError(f"{d} BUY amount 必须为正数")
                    budget = min(budget, cash)
                elif ev.get("target_weight") is not None:
                    w = strict_num(ev["target_weight"], "trade.target_weight")
                    if not (0.0 <= w <= 1.0):
                        raise ValueError(f"{d} target_weight 必须在 [0, 1] 内（禁止杠杆）")
                    eq_now = cash + shares * raw_px
                    budget = max(0.0, w * eq_now - shares * raw_px)
                    budget = min(budget, cash)
                elif ev.get("shares") is not None:
                    req_qty = strict_non_negative_int(ev["shares"], "trade.shares")
                    budget = min(cash, req_qty * raw_px * (1.0 + slip_bps / 10000.0) + max(min_comm, req_qty * raw_px * comm_rate))
                else:
                    budget = cash

                exec_px = raw_px * (1.0 + slip_bps / 10000.0)
                qty = int(max(0.0, budget - min_comm) // (exec_px * lot_size)) * lot_size
                while qty > 0:
                    notional = qty * raw_px
                    comm = max(min_comm, notional * comm_rate)
                    slip = notional * (slip_bps / 10000.0)
                    if notional + comm + slip <= cash + 1e-6:
                        cash -= notional + comm + slip
                        shares += qty
                        total_comm += comm
                        total_slip += slip
                        trade_row: dict[str, Any] = {
                            "date": d.isoformat(),
                            "signal_date": str(ev.get("signal_date") or ""),
                            "action": "BUY",
                            "price_type": ev["_price_type"],
                            "price": round(raw_px, 4),
                            "shares": qty,
                            "amount": round(notional, 2),
                            "commission": round(comm, 2),
                            "slippage": round(slip, 2),
                            "cost": round(comm + slip, 2),
                        }
                        if ev.get("drawdown_pct") is not None:
                            trade_row["drawdown_pct"] = round(strict_num(ev["drawdown_pct"], "drawdown_pct"), 2)
                        if ev.get("premium_pct") is not None:
                            trade_row["premium_pct"] = round(strict_num(ev["premium_pct"], "premium_pct"), 2)
                        if ev.get("note"):
                            trade_row["note"] = str(ev["note"]).strip()[:160]
                        executed_trades.append(trade_row)
                        break
                    qty -= lot_size
            else:
                # SELL
                if ev.get("shares") is not None:
                    req_qty = strict_non_negative_int(ev["shares"], "trade.shares")
                    qty = min(shares, (req_qty // lot_size) * lot_size)
                elif ev.get("target_weight") is not None:
                    w = strict_num(ev["target_weight"], "trade.target_weight")
                    if not (0.0 <= w <= 1.0):
                        raise ValueError(f"{d} target_weight 必须在 [0, 1] 内")
                    eq_now = cash + shares * raw_px
                    target_sh = int(max(0.0, w * eq_now) // (raw_px * lot_size)) * lot_size
                    qty = max(0, shares - target_sh)
                else:
                    qty = shares
                if qty > 0:
                    notional = qty * raw_px
                    comm = max(min_comm, notional * comm_rate)
                    slip = notional * (slip_bps / 10000.0)
                    proceeds = notional - comm - slip
                    if proceeds < 0:
                        raise ValueError(f"{d} 卖出净收入为负")
                    cash += proceeds
                    shares -= qty
                    total_comm += comm
                    total_slip += slip
                    executed_trades.append({
                        "date": d.isoformat(),
                        "signal_date": str(ev.get("signal_date") or ""),
                        "action": "SELL",
                        "price_type": ev["_price_type"],
                        "price": round(raw_px, 4),
                        "shares": qty,
                        "amount": round(notional, 2),
                        "commission": round(comm, 2),
                        "slippage": round(slip, 2),
                        "cost": round(comm + slip, 2),
                        "note": str(ev.get("note") or "").strip()[:160],
                    })

        if cash < -1e-6 or shares < 0:
            raise ValueError(f"{d} 资金或持仓一致性校验失败 cash={cash} shares={shares}")

        strat_eq = round(cash + shares * c, 2)
        bench_eq = round(b_cash + b_shares * c, 2)
        full_curve.append({"date": d.isoformat(), "strategy": strat_eq, "benchmark": bench_eq})

    strat_series = [pt["strategy"] for pt in full_curve]
    bench_series = [pt["benchmark"] for pt in full_curve]
    final_strat = strat_series[-1]
    final_bench = bench_series[-1]

    invested_base = capital + max(0.0, net_external_cashflow)
    strat_gain = round(((final_strat - capital - net_external_cashflow) / invested_base) * 100.0, 2)
    bench_gain = round(((final_bench - capital - net_external_cashflow) / invested_base) * 100.0, 2)
    strat_cagr = compute_cagr(invested_base, final_strat, actual_start, actual_end) if net_external_cashflow == 0 else round(((twrr_factor * (final_strat / max(prev_strat_eq, 1e-6))) ** (365.25 / max(1, (actual_end - actual_start).days)) - 1.0) * 100.0, 2)
    bench_cagr = compute_cagr(invested_base, final_bench, actual_start, actual_end)
    strat_dd, _, _ = compute_max_drawdown([capital] + strat_series)
    bench_dd, _, _ = compute_max_drawdown([capital] + bench_series)

    # Deterministic in-sample / out-of-sample split from full_curve.
    mid_idx = len(full_curve) // 2
    if oos_split_date is not None:
        for idx, pt in enumerate(full_curve):
            if date.fromisoformat(pt["date"]) >= oos_split_date:
                mid_idx = idx
                break
    in_sample = None
    out_of_sample = None
    if 2 <= mid_idx <= len(full_curve) - 2:
        is_part = full_curve[:mid_idx]
        oos_part = full_curve[mid_idx:]
        is_s = [p["strategy"] for p in is_part]
        is_b = [p["benchmark"] for p in is_part]
        oos_s = [p["strategy"] for p in oos_part]
        oos_b = [p["benchmark"] for p in oos_part]
        is_start, is_end = date.fromisoformat(is_part[0]["date"]), date.fromisoformat(is_part[-1]["date"])
        oos_start, oos_end = date.fromisoformat(oos_part[0]["date"]), date.fromisoformat(oos_part[-1]["date"])
        is_trades = sum(1 for t in executed_trades if t["date"] <= is_part[-1]["date"])
        oos_trades = len(executed_trades) - is_trades
        in_sample = {
            "start": is_start.isoformat(),
            "end": is_end.isoformat(),
            "gain": round((is_s[-1] / capital - 1.0) * 100.0, 2),
            "cagr": compute_cagr(capital, is_s[-1], is_start, is_end),
            "drawdown": compute_max_drawdown([capital] + is_s)[0],
            "benchmark_gain": round((is_b[-1] / capital - 1.0) * 100.0, 2),
            "trades": is_trades,
        }
        out_of_sample = {
            "start": oos_start.isoformat(),
            "end": oos_end.isoformat(),
            "gain": round((oos_s[-1] / is_s[-1] - 1.0) * 100.0, 2) if is_s[-1] > 0 else 0.0,
            "cagr": compute_cagr(is_s[-1], oos_s[-1], oos_start, oos_end),
            "drawdown": compute_max_drawdown(oos_s)[0],
            "benchmark_gain": round((oos_b[-1] / is_b[-1] - 1.0) * 100.0, 2) if is_b[-1] > 0 else 0.0,
            "trades": oos_trades,
        }

    today_cn = datetime.now(TZ).date()
    data_lag_days = (today_cn - data_end_global).days

    return {
        "symbol_resolved": full_sym,
        "start": actual_start.isoformat(),
        "end": actual_end.isoformat(),
        "data_end": data_end_global.isoformat(),
        "data_stale": data_lag_days > 3,
        "external_cashflow_net": round(net_external_cashflow, 2),
        "cost_config": {
            "commission_rate": comm_rate,
            "min_commission": min_comm,
            "slippage_bps": slip_bps,
            "lot_size": lot_size,
        },
        "strategy": {
            "final": round(final_strat, 2),
            "gain": strat_gain,
            "cagr": strat_cagr,
            "drawdown": strat_dd,
            "trades": len(executed_trades),
            "commission": round(total_comm, 2),
            "slippage": round(total_slip, 2),
            "costs": round(total_comm + total_slip, 2),
            "ending_cash": round(cash, 2),
            "ending_shares": shares,
        },
        "hold": {
            "final": round(final_bench, 2),
            "gain": bench_gain,
            "cagr": bench_cagr,
            "drawdown": bench_dd,
            "trades": b_trades,
            "commission": round(b_comm, 2),
            "slippage": round(b_slip, 2),
            "costs": round(b_comm + b_slip, 2),
        },
        "excess": {
            "gain_pct": round(strat_gain - bench_gain, 2),
            "amount": round(final_strat - final_bench, 2),
        },
        "equity_curve_full": full_curve,
        "equity_curve": downsample_curve_for_display(full_curve, DISPLAY_CURVE_POINTS),
        "trade_details": executed_trades,
        "in_sample": in_sample,
        "out_of_sample": out_of_sample,
    }


def validate_exploratory_metrics(
    obj: Any,
    prefix: str,
    *,
    capital: float,
    net_cashflow: float,
    start_d: date,
    end_d: date,
) -> dict[str, Any]:
    if not isinstance(obj, dict):
        raise ValueError(f"{prefix} 必须为指标对象")
    final_val = round(strict_num(obj.get("final"), f"{prefix}.final"), 2)
    if final_val < 0:
        raise ValueError(f"{prefix}.final 不能为负数: {final_val}")
    gain = round(strict_num(obj.get("gain"), f"{prefix}.gain"), 2)
    drawdown = round(strict_num(obj.get("drawdown"), f"{prefix}.drawdown"), 2)
    if drawdown > 0.0:
        raise ValueError(f"{prefix}.drawdown 必须 <= 0（回撤为非正百分比），收到 {drawdown}")
    if drawdown < -100.0:
        raise ValueError(f"{prefix}.drawdown 超出合法范围 [-100, 0]，收到 {drawdown}")
    trades = strict_non_negative_int(obj.get("trades"), f"{prefix}.trades")
    commission = round(strict_num(obj.get("commission"), f"{prefix}.commission", default=0.0), 2)
    slippage = round(strict_num(obj.get("slippage"), f"{prefix}.slippage", default=0.0), 2)
    costs = round(strict_num(obj.get("costs"), f"{prefix}.costs", default=commission + slippage), 2)
    if commission < 0 or slippage < 0 or costs < 0:
        raise ValueError(f"{prefix} 交易费用不能为负")
    if costs + 0.02 < commission + slippage:
        raise ValueError(f"{prefix}.costs({costs}) 小于 commission+slippage({commission + slippage})")

    # Basic mathematical consistency when net_cashflow == 0 (never let final=5000 claim gain=+88%!).
    if abs(net_cashflow) < 1e-6:
        expected_gain = round((final_val / capital - 1.0) * 100.0, 2)
        if abs(gain - expected_gain) > 0.5:
            raise ValueError(
                f"{prefix} 收益与资金矛盾：capital={capital}, final={final_val} 对应收益 {expected_gain}%，但提交了 {gain}%"
            )
    cagr = round(strict_num(obj.get("cagr"), f"{prefix}.cagr", default=compute_cagr(capital, final_val, start_d, end_d)), 2)
    return {
        "final": final_val,
        "gain": gain,
        "cagr": cagr,
        "drawdown": drawdown,
        "trades": trades,
        "commission": commission,
        "slippage": slippage,
        "costs": costs,
    }


def validate_exploratory_curve(raw: Any, *, expected_final: float) -> tuple[list[dict[str, Any]], list[dict[str, Any]]]:
    if raw is None:
        return [], []
    if not isinstance(raw, list):
        raise ValueError("equity_curve 必须为数组")
    full: list[dict[str, Any]] = []
    prev_d: date | None = None
    for idx, pt in enumerate(raw):
        if not isinstance(pt, dict):
            raise ValueError(f"equity_curve[{idx}] 必须为对象")
        d = parse_iso_date(pt.get("date"), f"equity_curve[{idx}].date")
        if prev_d is not None and d <= prev_d:
            raise ValueError(f"equity_curve 日期未严格递增: {d} <= {prev_d}")
        s_val = round(strict_num(pt.get("strategy"), f"equity_curve[{idx}].strategy"), 2)
        if s_val < 0:
            raise ValueError(f"equity_curve[{idx}].strategy 不能为负")
        entry: dict[str, Any] = {"date": d.isoformat(), "strategy": s_val}
        if pt.get("benchmark") is not None:
            b_val = round(strict_num(pt.get("benchmark"), f"equity_curve[{idx}].benchmark"), 2)
            if b_val < 0:
                raise ValueError(f"equity_curve[{idx}].benchmark 不能为负")
            entry["benchmark"] = b_val
        full.append(entry)
        prev_d = d
    if full and abs(full[-1]["strategy"] - expected_final) > 0.05:
        raise ValueError(
            f"资金曲线末点({full[-1]['strategy']})与期末资产({expected_final})不一致"
        )
    return full, downsample_curve_for_display(full, DISPLAY_CURVE_POINTS)


def write_immutable_json(path: Path, payload: dict[str, Any]) -> None:
    """Atomically create an immutable file using O_CREAT|O_EXCL; never overwrites an existing file."""
    data = (json.dumps(payload, ensure_ascii=False, indent=2, allow_nan=False) + "\n").encode("utf-8")
    fd = os.open(str(path), os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o444)
    try:
        view = memoryview(data)
        written = 0
        while written < len(data):
            written += os.write(fd, view[written:])
        os.fsync(fd)
    finally:
        os.close(fd)


def handle(req: dict[str, Any]) -> dict[str, Any]:
    raw_dump = json.dumps(req, ensure_ascii=False)
    if SECRET_PATTERN.search(raw_dump):
        raise ValueError("研究记录中检测到疑似密钥或私钥内容，已拒绝写入管理页面")

    strategy_id = require_str(req, "strategy_id", 48)
    if not ID_PATTERN.fullmatch(strategy_id):
        raise ValueError("strategy_id 仅允许小写字母、数字、下划线和连字符（2~48位）")
    name = require_str(req, "name", 80)
    strategy_version = require_str(req, "strategy_version" if "strategy_version" in req else "version", 24)
    if not VER_PATTERN.fullmatch(strategy_version):
        raise ValueError("strategy_version / version 仅允许字母、数字、点、下划线和连字符（如 v1）")

    status = str(req.get("status", "backtest")).strip().lower()
    if status in FORBIDDEN_STATUSES:
        raise ValueError("策略不得由研究回测自动转为已确认正式提醒，必须经本人独立授权")
    if status not in ALLOWED_STATUSES:
        raise ValueError(f"非法状态 status={status}，允许值: {sorted(ALLOWED_STATUSES)}")

    run_status = require_str(req, "run_status", 24, allow_empty=True).lower() or "success"
    if run_status not in ("success", "failed"):
        raise ValueError("run_status 仅允许 success 或 failed")
    failure_reason = require_str(req, "failure_reason", 500, allow_empty=True)
    if run_status == "failed" and not failure_reason:
        raise ValueError("失败实验记录必须提供 failure_reason")
    if run_status == "success" and failure_reason:
        raise ValueError("存在 failure_reason 时不得将实验伪装为 success")

    result_kind = str(req.get("result_kind", "scored_backtest")).strip().lower()
    if result_kind not in ALLOWED_RESULT_KINDS:
        raise ValueError(f"非法 result_kind={result_kind}，允许值: {sorted(ALLOWED_RESULT_KINDS)}")

    start_d = parse_iso_date(req.get("start"), "start")
    end_d = parse_iso_date(req.get("end"), "end")
    if start_d >= end_d:
        raise ValueError(f"开始日期({start_d})必须严格早于结束日期({end_d})")

    capital = round(strict_num(req.get("capital"), "capital"), 2)
    if capital <= 0:
        raise ValueError("capital 必须大于 0")

    hypothesis = require_str(req, "hypothesis", 1000)
    logic = require_str(req, "logic", 2000)
    code = require_str(req, "code", MAX_CODE_CHARS, allow_empty=(run_status == "failed"))
    if run_status == "success" and len(code.strip()) < 10:
        raise ValueError("成功实验必须提供可复现的策略代码或规则定义（code 不能为空）")

    rules = req.get("rules") if isinstance(req.get("rules"), dict) else {}
    params = req.get("params") if isinstance(req.get("params"), dict) else {}
    cost_config = req.get("cost_config") if isinstance(req.get("cost_config"), dict) else {}
    external_cashflows = req.get("external_cashflows") if isinstance(req.get("external_cashflows"), list) else []

    data_source = require_str(req, "data_source", 240)
    data_range = require_str(req, "data_range", 120, allow_empty=True) or f"{start_d} ~ {end_d}"
    data_version = require_str(req, "data_version", 80, allow_empty=True) or "quant-history15"
    benchmark_name = require_str(req, "benchmark_name", 80, allow_empty=True) or "同期全仓买入持有"
    model = require_str(req, "model", 80, allow_empty=True) or "deepseek-v4.1-flash-fast"
    source = require_str(req, "source", 60, allow_empty=True) or "MiniHarness 沙箱研究"
    ai_summary = require_str(req, "ai_summary", 2000)
    risk_warnings = require_str(req, "risk_warnings", 1500)
    data_gaps = require_str(req, "data_gaps", 1500, allow_empty=True)
    run_time_ms = strict_non_negative_int(req.get("run_time_ms", 0), "run_time_ms")
    request_id = require_str(req, "request_id", 96, allow_empty=True)
    sandbox_code_sha256 = require_str(req, "sandbox_code_sha256", 64, allow_empty=True)
    code_sha256 = sha256_hex(code)
    if sandbox_code_sha256 and sandbox_code_sha256.lower() != code_sha256:
        raise ValueError("保存的策略代码摘要与沙箱执行代码摘要不一致，已拒绝")

    # Compute verified or validated results depending on run_status & result_kind.
    scored_payload: dict[str, Any]
    scorable = False
    verified_by = "unverified"
    data_end_str = end_d.isoformat()
    data_stale = False

    if run_status == "failed":
        scored_payload = {
            "strategy": {"final": capital, "gain": 0.0, "cagr": 0.0, "drawdown": 0.0, "trades": 0, "commission": 0.0, "slippage": 0.0, "costs": 0.0},
            "hold": {"final": capital, "gain": 0.0, "cagr": 0.0, "drawdown": 0.0, "trades": 0, "commission": 0.0, "slippage": 0.0, "costs": 0.0},
            "excess": {"gain_pct": 0.0, "amount": 0.0},
            "equity_curve_full": [],
            "equity_curve": [],
            "trade_details": [],
            "in_sample": None,
            "out_of_sample": None,
        }
        verified_by = "failed_experiment_trace"
    elif result_kind == "scored_backtest":
        symbol = require_str(req, "symbol", 24)
        trade_events = req.get("trade_events")
        if not isinstance(trade_events, list):
            raise ValueError("正式计分回测(scored_backtest)必须提供 trade_events 交易事件序列，不允许直接提交 AI 自报收益")
        if not rules:
            raise ValueError("正式计分回测(scored_backtest)必须提供结构化 rules 执行规则定义")
        # If caller also attached claimed metrics, validate them first so contradictory payloads fail explicitly!
        if req.get("strategy") is not None:
            validate_exploratory_metrics(req.get("strategy"), "claimed_strategy", capital=capital, net_cashflow=0.0, start_d=start_d, end_d=end_d)
        oos_split = parse_iso_date(req["oos_split_date"], "oos_split_date") if req.get("oos_split_date") else None
        scored_payload = score_trade_events_deterministically(
            symbol=symbol,
            start_d=start_d,
            end_d=end_d,
            capital=capital,
            external_cashflows=external_cashflows,
            cost_config=cost_config,
            trade_events=trade_events,
            oos_split_date=oos_split,
        )
        scorable = True
        verified_by = ENGINE_VERSION
        data_end_str = scored_payload["data_end"]
        data_stale = scored_payload["data_stale"]
        cost_config = scored_payload["cost_config"]
    else:
        # Exploratory study: clearly marked scorable=False, still enforces strict mathematical & curve consistency!
        net_cf = sum(strict_num(c.get("amount"), "external_cashflows.amount") for c in external_cashflows if isinstance(c, dict))
        strat_m = validate_exploratory_metrics(req.get("strategy"), "strategy", capital=capital, net_cashflow=net_cf, start_d=start_d, end_d=end_d)
        hold_m = validate_exploratory_metrics(req.get("hold"), "hold", capital=capital, net_cashflow=net_cf, start_d=start_d, end_d=end_d)
        full_curve, display_curve = validate_exploratory_curve(req.get("equity_curve_full") or req.get("equity_curve"), expected_final=strat_m["final"])
        raw_trades = req.get("trade_details") if isinstance(req.get("trade_details"), list) else []
        scored_payload = {
            "strategy": strat_m,
            "hold": hold_m,
            "excess": {
                "gain_pct": round(strat_m["gain"] - hold_m["gain"], 2),
                "amount": round(strat_m["final"] - hold_m["final"], 2),
            },
            "equity_curve_full": full_curve,
            "equity_curve": display_curve,
            "trade_details": raw_trades,
            "in_sample": req.get("in_sample") if isinstance(req.get("in_sample"), dict) else None,
            "out_of_sample": req.get("out_of_sample") if isinstance(req.get("out_of_sample"), dict) else None,
        }
        scorable = False
        verified_by = "exploratory_validated_only"

    params_hash = sha256_hex(canonical_json(params))[:12]
    cost_hash = sha256_hex(canonical_json(cost_config))[:8]
    fingerprint = sha256_hex(
        "|".join([
            strategy_id, strategy_version, result_kind, run_status,
            params_hash, code_sha256[:12], data_version, data_end_str,
            cost_hash, ENGINE_VERSION, start_d.isoformat(), end_d.isoformat(), f"{capital:.2f}",
        ])
    )

    STATE_DIR.mkdir(parents=True, exist_ok=True)

    # Idempotency check for identical request_id (e.g., Feishu duplicate redelivery).
    req_marker: Path | None = None
    if request_id:
        req_marker = STATE_DIR / f"_req_{sha256_hex(request_id)[:24]}.json"
        if req_marker.is_file():
            existing_ref = json.loads(req_marker.read_text(encoding="utf-8"))
            if existing_ref.get("fingerprint") == fingerprint:
                return {
                    "ok": True,
                    "idempotent_replay": True,
                    "id": existing_ref["run_id"],
                    "run_id": existing_ref["run_id"],
                    "strategy_id": strategy_id,
                    "strategy_version": strategy_version,
                    "version": strategy_version,
                    "status": status,
                    "result_kind": result_kind,
                    "scorable": scorable,
                    "alert_authorized": False,
                    "verified_by": verified_by,
                }
            raise ValueError(f"request_id={request_id} 已被另一组不同参数/代码的实验占用")

    # Generate unique immutable run_id (never collides across different params/code/data/reruns).
    checked = datetime.now(TZ).isoformat(timespec="seconds")
    run_id = sha256_hex(f"{fingerprint}|{time.time_ns()}|{secrets.token_hex(8)}")[:24]
    target = STATE_DIR / f"{run_id}.json"

    record: dict[str, Any] = {
        "id": run_id,
        "run_id": run_id,
        "request_id": request_id or None,
        "strategy_id": strategy_id,
        "name": name,
        "strategy_version": strategy_version,
        "version": strategy_version,
        "title": f"{name} ({strategy_version})",
        "status": status,
        "result_kind": result_kind,
        "scorable": scorable,
        "verified_by": verified_by,
        "engine_version": ENGINE_VERSION,
        "alert_authorized": False,
        "source": source,
        "checked": checked,
        "model": model,
        "executed_fresh": True,
        "cache_reused": False,
        "hypothesis": hypothesis,
        "logic": logic,
        "rules": rules,
        "params": params,
        "params_hash": params_hash,
        "code": code,
        "code_sha256": code_sha256,
        "cost_config": cost_config,
        "data_source": data_source,
        "data_range": data_range,
        "data_version": data_version,
        "data_end": data_end_str,
        "data_stale": data_stale,
        "symbol": scored_payload.get("symbol_resolved") or req.get("symbol") or "",
        "capital": capital,
        "external_cashflows": external_cashflows,
        "start": scored_payload.get("start") or start_d.isoformat(),
        "end": scored_payload.get("end") or end_d.isoformat(),
        "benchmark_name": benchmark_name,
        "strategy": scored_payload["strategy"],
        "hold": scored_payload["hold"],
        "excess": scored_payload["excess"],
        "equity_curve": scored_payload["equity_curve"],
        "equity_curve_full": scored_payload["equity_curve_full"],
        "equity_curve_points_total": len(scored_payload["equity_curve_full"]),
        "trade_details": scored_payload["trade_details"],
        "in_sample": scored_payload["in_sample"],
        "out_of_sample": scored_payload["out_of_sample"],
        "run_time_ms": run_time_ms,
        "run_status": run_status,
        "failure_reason": failure_reason,
        "ai_summary": ai_summary,
        "risk_warnings": risk_warnings,
        "data_gaps": data_gaps,
        "fingerprint": fingerprint,
    }

    write_immutable_json(target, record)
    if req_marker is not None:
        try:
            write_immutable_json(req_marker, {"request_id": request_id, "run_id": run_id, "fingerprint": fingerprint, "checked": checked})
        except FileExistsError:
            pass

    return {
        "ok": True,
        "idempotent_replay": False,
        "id": run_id,
        "run_id": run_id,
        "strategy_id": strategy_id,
        "strategy_version": strategy_version,
        "version": strategy_version,
        "status": status,
        "result_kind": result_kind,
        "scorable": scorable,
        "verified_by": verified_by,
        "engine_version": ENGINE_VERSION,
        "alert_authorized": False,
        "executed_fresh": True,
        "cache_reused": False,
        "data_end": data_end_str,
        "data_stale": data_stale,
        "strategy": record["strategy"],
        "hold": record["hold"],
        "excess": record["excess"],
        "checked": checked,
        "path": target.name,
    }


def main() -> int:
    raw = sys.stdin.buffer.read(MAX_REQUEST_BYTES + 1)
    if len(raw) > MAX_REQUEST_BYTES:
        print(json.dumps({"ok": False, "error": "payload exceeds 512 KB"}, ensure_ascii=False))
        return 0
    try:
        req = json.loads(raw.decode("utf-8") or "{}")
        if not isinstance(req, dict):
            raise ValueError("request must be a JSON object")
        resp = handle(req)
    except Exception as exc:
        resp = {"ok": False, "error": str(exc)}
    print(json.dumps(resp, ensure_ascii=False, allow_nan=False))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
