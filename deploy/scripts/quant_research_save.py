#!/usr/bin/env python3
"""Trusted point-in-time strategy executor, cashflow-adjusted scorer & atomic immutable writer.

Security & credibility invariants (Codex Round 1 + Round 2):
- P0-3 Execution provenance:
  * 'scored_backtest' (scorable=True): NEVER accepts caller/AI hand-crafted trade_events.
    Events MUST be generated point-in-time by this trusted service from audited structured rules
    against read-only raw market Parquet + .factors files.
  * 'reproducible_study' (scorable=False): sandbox-executed code + data snapshot + replay verification,
    not eligible for formal ranking because arbitrary Python code can inspect full series.
  * 'exploratory' (scorable=False): exploratory research, still enforces strict math/date/chronology invariants.
- P0-4 Strict chronology & anti-lookahead:
  * Every trade event MUST carry explicit signal_date.
  * Intra-day monotonic order enforced: rejects same-day close->open time travel.
  * Rejects signal_date >= exec_date on open execution, future signals, and unauthorized T+0 on T+1 assets.
- P0-5 Cashflow-adjusted unit-NAV (TWRR) accounting:
  * External deposits issue units at pre-flow NAV; withdrawals redeem units at pre-flow NAV.
  * Pure deposit never creates investment gain; pure withdrawal never creates drawdown.
  * Same unit-NAV basis across full period, in-sample, out-of-sample, and benchmark.
- P1-1 & P1-2 Atomic SQLite idempotency + complete input & data-snapshot fingerprint:
  * SQLite WAL BEGIN IMMEDIATE atomically claims request_id before execution (zero race duplicates).
  * Fingerprint covers strategy/version/params/rules/code/symbol/dates/capital/cashflows/events/costs/engine
    AND actual SHA-256 digest of raw market Parquet & .factors files.
- P1-4 Full raw equity/NAV curve + full trade ledger saved losslessly; display sampling preserves
  first, last (== terminal), global peak/trough, and max-drawdown peak/trough.
"""

from __future__ import annotations

import hashlib
import json
import math
import os
import re
import secrets
import sqlite3
import sys
import time
from datetime import date, datetime
from pathlib import Path
from typing import Any
from zoneinfo import ZoneInfo

TZ = ZoneInfo("Asia/Shanghai")
ENGINE_VERSION = "trusted-scorer-v6"
STATE_DIR = Path(os.environ.get("STATE_DIRECTORY", "/var/lib/quant-research-ideas"))
DATA_DIR = Path(os.environ.get("QUANT_DATA_DIR", "/data/quant-history15"))

MAX_REQUEST_BYTES = 512 * 1024
MAX_CODE_CHARS = 24_000
DISPLAY_CURVE_POINTS = 200
IN_PROGRESS_STALE_SEC = 60.0
CONCURRENT_WAIT_SEC = 6.0

ALLOWED_STATUSES = {"draft", "backtest", "paper", "paused", "archived"}
FORBIDDEN_STATUSES = {"confirmed", "live", "alert", "active_alert", "trading"}
ALLOWED_RESULT_KINDS = {"scored_backtest", "reproducible_study", "exploratory"}
SCORED_RULE_KINDS = {"buy_and_hold", "ma_trend", "ma_cross"}
PROXY_RULE_KINDS = {"drawdown_premium_dual_factor"}
AUDITED_RULE_KINDS = SCORED_RULE_KINDS | PROXY_RULE_KINDS
RULE_ALLOWED_KEYS: dict[str, set[str]] = {
    "buy_and_hold": {"kind", "base_weight"},
    "ma_trend": {"kind", "ma", "base_weight", "target_weight"},
    "ma_cross": {"kind", "ma", "fast", "base_weight", "target_weight"},
    "drawdown_premium_dual_factor": {
        "kind",
        "requires_ndx_index",
        "drawdown_threshold_pct",
        "max_premium_pct",
        "drawdown_window",
        "cooldown_days",
        "nav_lag_days",
        "tranche_count",
    },
}
FORBIDDEN_UNIMPLEMENTED_DIRECTIVES = {
    "stop_loss_pct",
    "stop_loss",
    "take_profit_pct",
    "take_profit",
    "trailing_stop_pct",
    "trailing_stop",
    "leverage",
    "short_selling",
    "margin_rate",
}
T0_ASSET_TYPES = {"cross_border_etf", "gold_etf", "bond_etf", "money_etf"}
T0_PREFIXES = ("513", "159941", "518", "159934", "159937", "511")

SECRET_PATTERN = re.compile(r"(?:oc_sk_[A-Za-z0-9_-]{8,}|sk-[A-Za-z0-9_-]{16,}|BEGIN [A-Z ]*PRIVATE KEY)")
ID_PATTERN = re.compile(r"^[a-z0-9][a-z0-9_-]{1,47}$")
VER_PATTERN = re.compile(r"^[A-Za-z0-9._-]{1,24}$")
SYMBOL_PATTERN = re.compile(r"^(?:sh|sz|bj)?[0-9]{6}$")


def canonical_json(obj: Any) -> str:
    return json.dumps(obj, ensure_ascii=False, sort_keys=True, separators=(",", ":"), allow_nan=False)


def sha256_hex(text: str) -> str:
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        while True:
            chunk = f.read(65536)
            if not chunk:
                break
            h.update(chunk)
    return h.hexdigest()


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
    """Returns (max_drawdown_pct <= 0.0, peak_idx, trough_idx) from full un-sampled unit-NAV series."""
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


def compute_cagr(start_val: float, end_val: float, start_d: date, end_d: date) -> float | None:
    days = (end_d - start_d).days
    if days <= 0 or start_val <= 0 or end_val <= 0:
        return None
    years = days / 365.25
    if years < 0.05:
        return round((end_val / start_val - 1.0) * 100.0, 2)
    return round(((end_val / start_val) ** (1.0 / years) - 1.0) * 100.0, 2)


def compute_xirr(cashflows: list[tuple[date, float]]) -> float | None:
    """Money-weighted annualized return (XIRR) via bisection; returns None when not cleanly solvable."""
    if len(cashflows) < 2:
        return None
    if not (any(a < 0 for _, a in cashflows) and any(a > 0 for _, a in cashflows)):
        return None
    d0 = cashflows[0][0]
    if (cashflows[-1][0] - d0).days <= 14:
        return None

    def npv(rate: float) -> float:
        total = 0.0
        for d, amt in cashflows:
            t = (d - d0).days / 365.25
            total += amt / ((1.0 + rate) ** t)
        return total

    lo, hi = -0.95, 5.0
    f_lo, f_hi = npv(lo), npv(hi)
    if not (math.isfinite(f_lo) and math.isfinite(f_hi)) or f_lo * f_hi > 0:
        return None
    for _ in range(64):
        mid = (lo + hi) / 2.0
        f_mid = npv(mid)
        if abs(f_mid) < 1e-6:
            return round(mid * 100.0, 2)
        if f_lo * f_mid <= 0:
            hi, f_hi = mid, f_mid
        else:
            lo, f_lo = mid, f_mid
    return round(((lo + hi) / 2.0) * 100.0, 2)


def downsample_curve_for_display(full_curve: list[dict[str, Any]], max_points: int = DISPLAY_CURVE_POINTS) -> list[dict[str, Any]]:
    """Display-only downsampler. NEVER used for metric computation.

    Preserves index 0, index N-1, global peak/trough, and max-drawdown peak/trough.
    """
    n = len(full_curve)
    if max_points < 2:
        raise ValueError("max_points must be >= 2")
    if n <= max_points:
        return list(full_curve)

    key = "strategy_nav" if "strategy_nav" in full_curve[0] else "strategy"
    vals = [float(pt[key]) for pt in full_curve]
    _, dd_peak, dd_trough = compute_max_drawdown(vals)
    global_peak = max(range(n), key=lambda i: vals[i])
    global_trough = min(range(n), key=lambda i: vals[i])

    pinned = {0, n - 1, dd_peak, dd_trough, global_peak, global_trough}
    remaining = max_points - len(pinned)
    chosen = set(pinned)
    if remaining > 0:
        for k in range(1, remaining + 1):
            idx = round(k * (n - 1) / (remaining + 1))
            idx = max(0, min(n - 1, idx))
            chosen.add(idx)
    ordered = sorted(chosen)
    if len(ordered) > max_points:
        non_pinned = [i for i in ordered if i not in pinned]
        keep_non = max(0, max_points - len(pinned))
        trimmed = {non_pinned[round(k * (len(non_pinned) - 1) / max(1, keep_non - 1))] for k in range(keep_non)} if keep_non else set()
        ordered = sorted(pinned | trimmed)
    return [full_curve[i] for i in ordered]


def infer_asset_type(full_sym: str, sub: str, declared: str = "") -> str:
    if declared:
        return declared.strip().lower()
    digits = re.sub(r"^(?:sh|sz|bj)", "", full_sym)
    if sub == "etf":
        if any(digits.startswith(p) for p in T0_PREFIXES):
            return "cross_border_etf" if digits.startswith(("513", "159941")) else "gold_etf"
        return "etf"
    return "a_share"


def resolve_market_files(symbol: str) -> tuple[str, str, Path, Path | None, Path | None]:
    sym = symbol.strip().lower()
    if not SYMBOL_PATTERN.fullmatch(sym):
        raise ValueError(f"非法证券代码: {symbol}")
    digits = re.sub(r"^(?:sh|sz|bj)", "", sym)
    candidates: list[tuple[str, str]] = []
    if sym.startswith(("sh", "sz", "bj")):
        candidates.extend([("etf", sym), ("stock", sym), ("bj", sym)])
    else:
        prefix = "sz" if sym.startswith(("0", "1", "3")) else ("bj" if sym.startswith(("4", "8", "9")) else "sh")
        candidates.extend([("etf", prefix + sym), ("stock", prefix + sym), ("bj", prefix + sym)])
    for sub, full_sym in candidates:
        p = DATA_DIR / sub / f"{full_sym}.parquet"
        if p.is_file():
            fac = DATA_DIR / sub / f"{full_sym}.factors"
            fund = DATA_DIR / "fund" / f"{digits}.parquet"
            return full_sym, sub, p, fac if fac.is_file() else None, fund if fund.is_file() else None
    raise ValueError(f"本地行情仓库 {DATA_DIR} 中找不到标的 {symbol} 的 Parquet 文件")


def load_bars_and_factors(symbol: str) -> dict[str, Any]:
    import pyarrow.parquet as pq

    full_sym, sub, pq_path, fac_path, fund_path = resolve_market_files(symbol)
    df = pq.read_table(pq_path).to_pandas()
    required_cols = {"date", "open", "high", "low", "close"}
    if not required_cols.issubset(set(df.columns)):
        raise ValueError(f"{pq_path.name} 缺少必要行情列: {required_cols - set(df.columns)}")
    df = df.sort_values("date").reset_index(drop=True)
    has_vol = "volume" in df.columns
    bars: list[dict[str, Any]] = []
    prev_d: date | None = None
    last_valid_close: float | None = None
    for row in df.itertuples(index=False):
        d = row.date if isinstance(row.date, date) else date.fromisoformat(str(row.date)[:10])
        if prev_d is not None and d <= prev_d:
            raise ValueError(f"{pq_path.name} 日期未严格递增: {d} <= {prev_d}")
        o, h, l, c = float(row.open), float(row.high), float(row.low), float(row.close)
        if has_vol:
            vol_raw = row.volume
            vol = float(vol_raw) if vol_raw is not None and math.isfinite(float(vol_raw)) else 0.0
        else:
            vol = 1.0
        all_missing_ohlc = all(not math.isfinite(x) for x in (o, h, l, c))
        ohlc_valid = (
            all(math.isfinite(x) and x > 0 for x in (o, h, l, c))
            and l <= min(o, c)
            and max(o, c) <= h + 1e-6
        )
        # 区分停牌/零量空价与真正损坏的行情行：零量且全空 OHLC 记为停牌/缺报价，不误杀后续区间回测；
        # 但若存在正成交量却价格非法（如 low > high 或负价），标记 corrupt 供窗口内校验拒绝。
        is_corrupt = (not ohlc_valid) and (not (all_missing_ohlc and vol <= 0.0))
        tradable = ohlc_valid and vol > 0.0
        if ohlc_valid:
            mark_price = c
            last_valid_close = c
        elif math.isfinite(c) and c > 0:
            mark_price = c
            last_valid_close = c
        else:
            mark_price = last_valid_close
        bars.append({
            "date": d,
            "open": o if ohlc_valid else float("nan"),
            "high": h if ohlc_valid else float("nan"),
            "low": l if ohlc_valid else float("nan"),
            "close": c if ohlc_valid else float("nan"),
            "volume": vol,
            "ohlc_valid": ohlc_valid,
            "tradable": tradable,
            "corrupt": is_corrupt,
            "mark_price": mark_price,
        })
        prev_d = d

    events_by_date: dict[date, tuple[float, float]] = {}
    fac_hash = "none"
    if fac_path is not None:
        fac_hash = sha256_file(fac_path)[:16]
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

    if sub == "etf":
        # 新浪后复权价格 = 原价 × 累计份额倍数 + 累计现金。只派发本次增量。
        previous_split, previous_cash = 1.0, 0.0
        for day, (split, cash) in sorted(events_by_date.items()):
            if cash < previous_cash or split < previous_split:
                raise ValueError("ETF 累计复权因子下降，无法可靠还原派息或合并份额")
            events_by_date[day] = (split / previous_split, (cash - previous_cash) / split)
            previous_split, previous_cash = split, cash

    # 按生效日独立计算 ETF 累计份额拆分倍数（跨停牌日时以上一个有效收盘价对比，避免 NaN 漏判）。
    etf_cum_splits: list[float] = []
    cum_etf = 1.0
    prev_valid_close: float | None = None
    for b in bars:
        if prev_valid_close is not None and b["date"] in events_by_date and b["ohlc_valid"]:
            decl_split, _ = events_by_date[b["date"]]
            eff = detect_parquet_split_ratio(prev_valid_close, b["open"], decl_split)
            cum_etf *= eff
            b["eff_split"] = eff
        else:
            b["eff_split"] = 1.0
        b["cum_etf_split"] = cum_etf
        etf_cum_splits.append(cum_etf)
        if b["ohlc_valid"]:
            prev_valid_close = b["close"]

    fund_navs: dict[date, tuple[float, float, float]] = {}
    fund_hash = "none"
    if fund_path is not None:
        fund_hash = sha256_file(fund_path)[:16]
        fdf = pq.read_table(fund_path).to_pandas().sort_values("date").reset_index(drop=True)
        cum_fund = 1.0
        prev_u: float | None = None
        prev_cum: float | None = None
        for row in fdf.itertuples(index=False):
            fd = row.date if isinstance(row.date, date) else date.fromisoformat(str(row.date)[:10])
            u = float(row.unit) if hasattr(row, "unit") and row.unit is not None and math.isfinite(float(row.unit)) else float("nan")
            cum = float(row.cumulative) if hasattr(row, "cumulative") and row.cumulative is not None and math.isfinite(float(row.cumulative)) else u
            if math.isfinite(u) and u > 0:
                eff_cum = cum if math.isfinite(cum) and cum > 0 else u
                # 独立追踪基金单位净值自身的份额拆分（通过 unit 骤降且 cumulative 连续识别，不依赖 ETF 生效日一致）。
                if prev_u is not None and prev_cum is not None and prev_u > 0 and prev_cum > 0:
                    unit_drop = prev_u / u
                    cum_ratio = prev_cum / eff_cum
                    pure_split_obs = unit_drop / max(cum_ratio, 1e-9)
                    if pure_split_obs >= 1.45:
                        # 优先对齐公告因子中的精确拆分倍数（允许前后 3 个自然日差）
                        matched_split: float | None = None
                        for fac_d, (decl_sp, _) in events_by_date.items():
                            if decl_sp > 1.01 and abs((fd - fac_d).days) <= 5:
                                if 0.7 * decl_sp <= pure_split_obs <= 1.4 * decl_sp:
                                    matched_split = decl_sp
                                    break
                        cum_fund *= matched_split if matched_split is not None else round(pure_split_obs, 4)
                fund_navs[fd] = (u, eff_cum, cum_fund)
                prev_u = u
                prev_cum = eff_cum

    pq_hash = sha256_file(pq_path)[:16]
    snapshot_digest = sha256_hex(f"{full_sym}|{pq_hash}|{fac_hash}|{fund_hash}")[:20]
    return {
        "full_sym": full_sym,
        "sub": sub,
        "bars": bars,
        "factors": events_by_date,
        "fund_navs": fund_navs,
        "data_snapshot_sha256": snapshot_digest,
        "data_end": bars[-1]["date"].isoformat(),
    }


def detect_parquet_split_ratio(prev_close: float, curr_open: float, declared_split: float) -> float:
    if declared_split <= 1.01 or prev_close <= 0 or curr_open <= 0:
        return 1.0
    observed_ratio = prev_close / curr_open
    if 0.6 * declared_split <= observed_ratio <= 1.5 * declared_split:
        return declared_split
    return 1.0


def build_adjusted_close_series(bars: list[dict[str, Any]], factors: dict[date, tuple[float, float]]) -> list[float | None]:
    """Forward cumulative split-adjusted close series (point-in-time safe; None on non-OHLC suspended days)."""
    adj: list[float | None] = []
    for b in bars:
        if b["ohlc_valid"]:
            adj.append(b["close"] * b["cum_etf_split"])
        else:
            adj.append(None)
    return adj


def derive_dual_factor_data_gaps(market: dict[str, Any]) -> list[str]:
    # This executor consumes only fund NAVs. Files present on disk are not evidence of use.
    gaps = ["代理规则未使用独立 ^NDX 指数及 USDCNY 汇率序列",
            "未按真实净值披露时间 disclosure_time 校验可用性"]
    if not market.get("fund_navs"):
        gaps.append(f"缺失标的 {market['full_sym']} 对应的场外基金净值文件")
    return gaps


def validate_rule_schema(rules: dict[str, Any], params: dict[str, Any]) -> str:
    """Strictly validate rules & params against audited rule schemas; reject unknown/unimplemented keys."""
    if not isinstance(rules, dict) or not rules:
        raise ValueError("必须提供结构化 rules 对象")
    kind = str(rules.get("kind", "")).strip().lower()
    if kind not in AUDITED_RULE_KINDS:
        raise ValueError(
            f"rules.kind='{kind}' 不在已审查的可信规则白名单 {sorted(AUDITED_RULE_KINDS)} 内；"
            "自定义脚本或未审查规则不得进入正式计分(scored_backtest)，请使用 exploratory 或 reproducible_study"
        )
    allowed = RULE_ALLOWED_KEYS[kind]
    unknown_rule_keys = sorted(set(rules.keys()) - allowed)
    if unknown_rule_keys:
        raise ValueError(
            f"rules.{kind} 包含未支持或未实现的参数 {unknown_rule_keys}（禁止静默忽略；仅支持 {sorted(allowed)}）"
        )
    if isinstance(params, dict):
        forbidden_in_params = sorted(set(params.keys()) & FORBIDDEN_UNIMPLEMENTED_DIRECTIVES)
        if forbidden_in_params:
            raise ValueError(
                f"params 包含当前引擎未实现的执行条件 {forbidden_in_params}（禁止静默忽略）"
            )
        for k in allowed:
            if k != "kind" and k in params and k in rules and params[k] != rules[k]:
                raise ValueError(f"params.{k}={params[k]} 与 rules.{k}={rules[k]} 冲突，已拒绝")
    return kind


def execute_trusted_strategy_rules(
    *,
    market: dict[str, Any],
    start_d: date,
    end_d: date,
    capital: float,
    rules: dict[str, Any],
    params: dict[str, Any] | None = None,
    result_kind: str = "scored_backtest",
) -> tuple[list[dict[str, Any]], dict[str, Any], dict[str, Any], list[str]]:
    """Audited point-in-time deterministic strategy executor (P0-3 + Round 3 fixes).

    Returns (events, execution_provenance, effective_rules, derived_data_gaps).
    Generates trade_events strictly from past/disclosed data on valid bars -> next tradable open fill.
    """
    kind = validate_rule_schema(rules, params or {})

    all_bars = market["bars"]
    factors = market["factors"]
    adj_all = build_adjusted_close_series(all_bars, factors)
    in_range_indices = [i for i, b in enumerate(all_bars) if start_d <= b["date"] <= end_d]
    if len(in_range_indices) < 2:
        raise ValueError("所选回测区间内交易日不足")
    for idx in in_range_indices:
        if all_bars[idx]["corrupt"]:
            b = all_bars[idx]
            raise ValueError(f"{market['full_sym']} 在窗口内 {b['date']} 存在异常损坏行情 OHLC")

    first_i, last_i = in_range_indices[0], in_range_indices[-1]
    events: list[dict[str, Any]] = []

    def latest_valid_bar_before(idx: int) -> int | None:
        j = idx - 1
        while j >= 0:
            if all_bars[j]["ohlc_valid"]:
                return j
            j -= 1
        return None

    if kind == "buy_and_hold":
        base_w = strict_num(rules.get("base_weight"), "rules.base_weight", default=1.0)
        if not (0.0 < base_w <= 1.0):
            raise ValueError("rules.base_weight 必须在 (0, 1] 之间")
        entry_i = next((i for i in range(first_i, last_i + 1) if all_bars[i]["tradable"]), None)
        if entry_i is None:
            raise ValueError("所选回测区间内无任何可成交交易日")
        sig_i = latest_valid_bar_before(entry_i)
        if sig_i is None:
            raise ValueError("buy_and_hold 需至少一个前序有效交易日作为信号日，避免无信号日成交")
        events.append({
            "signal_date": all_bars[sig_i]["date"].isoformat(),
            "date": all_bars[entry_i]["date"].isoformat(),
            "action": "BUY",
            "price_type": "open",
            "target_weight": base_w,
            "note": f"初始建仓 {base_w*100:.0f}%",
        })
        eff_rules = {"kind": "buy_and_hold", "base_weight": base_w}
        return events, {"executor": f"{ENGINE_VERSION}:buy_and_hold", **eff_rules}, eff_rules, []

    if kind in ("ma_trend", "ma_cross"):
        ma = strict_non_negative_int(rules.get("ma", 60), "rules.ma")
        fast = strict_non_negative_int(rules.get("fast", 10), "rules.fast") if kind == "ma_cross" else 1
        base_w = strict_num(rules.get("base_weight"), "rules.base_weight", default=0.0)
        target_w = strict_num(rules.get("target_weight"), "rules.target_weight", default=1.0)
        if ma < 2 or ma > 300 or not (0.0 <= base_w < target_w <= 1.0):
            raise ValueError("均线策略参数越界")
        if kind == "ma_cross" and (fast < 2 or fast >= ma):
            raise ValueError("双均线策略要求 2 <= fast < ma")

        # 仅统计有效收盘价做均线预热，不因窗口外远古停牌空行而误报崩溃。
        valid_adj_prefix: list[float] = []
        valid_bar_indices: list[int] = []
        for idx in range(0, first_i):
            if adj_all[idx] is not None:
                valid_adj_prefix.append(adj_all[idx])
                valid_bar_indices.append(idx)
        if len(valid_adj_prefix) < ma:
            raise ValueError(f"预热期不足：窗口前有效交易日仅 {len(valid_adj_prefix)} 天 < ma={ma}")

        prev_w: float | None = None
        for i in range(first_i, last_i + 1):
            # 信号使用 i 之前最近一个有效交易日收盘数据（严格无未来函数）；若当日停牌/零量则跳过不成交。
            if all_bars[i]["tradable"] and len(valid_adj_prefix) >= ma:
                sig_idx = valid_bar_indices[-1]
                slow_val = sum(valid_adj_prefix[-ma:]) / ma
                fast_val = valid_adj_prefix[-1] if kind == "ma_trend" else sum(valid_adj_prefix[-fast:]) / fast
                desired_w = target_w if fast_val > slow_val else base_w
                if prev_w is None or abs(desired_w - prev_w) > 1e-6:
                    action = "BUY" if (prev_w is None or desired_w > prev_w) else "SELL"
                    if not (prev_w is None and desired_w <= 0.0):
                        events.append({
                            "signal_date": all_bars[sig_idx]["date"].isoformat(),
                            "date": all_bars[i]["date"].isoformat(),
                            "action": action,
                            "price_type": "open",
                            "target_weight": desired_w,
                            "note": f"{kind} fast={fast_val:.4f} slow={slow_val:.4f} -> {desired_w*100:.0f}%",
                        })
                    prev_w = desired_w
            if adj_all[i] is not None:
                valid_adj_prefix.append(adj_all[i])
                valid_bar_indices.append(i)

        eff_rules = (
            {"kind": "ma_cross", "ma": ma, "fast": fast, "base_weight": base_w, "target_weight": target_w}
            if kind == "ma_cross"
            else {"kind": "ma_trend", "ma": ma, "base_weight": base_w, "target_weight": target_w}
        )
        return events, {"executor": f"{ENGINE_VERSION}:{kind}", **eff_rules}, eff_rules, []

    if kind == "drawdown_premium_dual_factor":
        derived_gaps = derive_dual_factor_data_gaps(market)
        if result_kind == "scored_backtest" or rules.get("requires_ndx_index"):
            raise ValueError("；".join(derived_gaps) + "。仅支持非排名代理研究 reproducible_study。")
        fund_navs: dict[date, tuple[float, float, float]] = market["fund_navs"]
        if not fund_navs:
            raise ValueError(f"缺少标的 {market['full_sym']} 对应的场外基金净值文件，无法计算溢价率")
        dd_thresh = strict_num(rules.get("drawdown_threshold_pct"), "rules.drawdown_threshold_pct", default=-10.0)
        max_prem = strict_num(rules.get("max_premium_pct"), "rules.max_premium_pct", default=5.0)
        dd_window = strict_non_negative_int(rules.get("drawdown_window", 0), "rules.drawdown_window")
        cooldown = strict_non_negative_int(rules.get("cooldown_days", 20), "rules.cooldown_days")
        nav_lag = strict_non_negative_int(rules.get("nav_lag_days", 2), "rules.nav_lag_days")
        tranche_count = strict_non_negative_int(rules.get("tranche_count", 5), "rules.tranche_count")
        if dd_thresh >= 0 or max_prem < -20 or max_prem > 50 or nav_lag < 1 or tranche_count < 1:
            raise ValueError("双因子参数越界（nav_lag_days 必须 >= 1 防 QDII 净值滞后未来函数）")

        fund_dates_sorted = sorted(fund_navs.keys())

        def disclosed_nav_for(sig_date: date) -> tuple[date, float, float, float] | None:
            lo, hi = 0, len(fund_dates_sorted)
            while lo < hi:
                mid = (lo + hi) // 2
                if fund_dates_sorted[mid] < sig_date:
                    lo = mid + 1
                else:
                    hi = mid
            idx = lo - nav_lag
            if idx < 0:
                return None
            nd = fund_dates_sorted[idx]
            u, cum, cum_fund_sp = fund_navs[nd]
            return nd, u, cum, cum_fund_sp

        last_buy_bar_idx = -10**9
        cum_nav_history: list[float] = []
        tranche_amount = round(capital / tranche_count, 2)
        buys_emitted = 0

        for i in range(0, last_i + 1):
            sig_idx = i - 1
            if sig_idx < 0:
                continue
            sig_bar = all_bars[sig_idx]
            if not sig_bar["ohlc_valid"]:
                continue
            nav_info = disclosed_nav_for(sig_bar["date"])
            if nav_info is None:
                continue
            nav_date, unit_nav, cum_nav, cum_fund_sp = nav_info
            cum_nav_history.append(cum_nav)
            if i < first_i or not all_bars[i]["tradable"]:
                continue
            window_slice = cum_nav_history[-dd_window:] if dd_window > 0 else cum_nav_history
            peak_nav = max(window_slice)
            dd_pct = (cum_nav / peak_nav - 1.0) * 100.0
            # 统一计价单位（修复 159941 2022-07-05 四倍拆分导致 -74.73% 假折价）：
            # 将滞后净值日的基金单位净值按各自生效日累计拆分倍数换算到 sig_bar 当日 ETF 份额口径，绝不重复复权。
            etf_sp_on_sig = sig_bar["cum_etf_split"]
            aligned_unit_nav = unit_nav * (cum_fund_sp / etf_sp_on_sig)
            prem_pct = (sig_bar["close"] / aligned_unit_nav - 1.0) * 100.0
            if (
                dd_pct <= dd_thresh
                and prem_pct <= max_prem
                and (i - last_buy_bar_idx) >= cooldown
                and buys_emitted < tranche_count
            ):
                events.append({
                    "signal_date": sig_bar["date"].isoformat(),
                    "date": all_bars[i]["date"].isoformat(),
                    "action": "BUY",
                    "price_type": "open",
                    "amount": tranche_amount,
                    "drawdown_pct": round(dd_pct, 2),
                    "premium_pct": round(prem_pct, 2),
                    "note": (
                        f"代理诊断(非真实^NDX): 净值回撤{dd_pct:.2f}%/单位对齐溢价{prem_pct:+.2f}%"
                        f"(滞后净值日{nav_date}, 对齐净值{aligned_unit_nav:.4f})"
                    ),
                })
                last_buy_bar_idx = i
                buys_emitted += 1

        eff_rules = {
            "kind": "drawdown_premium_dual_factor",
            "requires_ndx_index": bool(rules.get("requires_ndx_index", False)),
            "nav_lag_days": nav_lag,
            "drawdown_window": dd_window,
            "drawdown_threshold_pct": dd_thresh,
            "max_premium_pct": max_prem,
            "cooldown_days": cooldown,
            "tranche_count": tranche_count,
        }
        return (
            events,
            {
                "executor": f"{ENGINE_VERSION}:drawdown_premium_dual_factor_proxy_diagnostic",
                "is_proxy_diagnostic": True,
                "derived_data_gaps": derived_gaps,
                **eff_rules,
            },
            eff_rules,
            derived_gaps,
        )

    raise ValueError(f"未实现的规则类型: {kind}")


def validate_and_group_trade_events(
    *,
    trade_events: list[dict[str, Any]],
    bar_by_date: dict[date, dict[str, Any]],
    full_sym: str,
) -> dict[date, list[dict[str, Any]]]:
    """Strict chronological, anti-lookahead & executable-price validator (P0-4)."""
    events_by_exec_date: dict[date, list[dict[str, Any]]] = {}
    prev_order_key: tuple[date, int] | None = None

    for idx, ev in enumerate(trade_events):
        if not isinstance(ev, dict):
            raise ValueError(f"trade_events[{idx}] 必须为对象")
        exec_d = parse_iso_date(ev.get("date"), f"trade_events[{idx}].date")
        if exec_d not in bar_by_date:
            raise ValueError(f"trade_events[{idx}] 成交日期 {exec_d} 不在 {full_sym} 交易日历中")
        bar = bar_by_date[exec_d]
        if not bar["tradable"]:
            raise ValueError(f"trade_events[{idx}] 成交日 {exec_d} 成交量为 0 或停牌缺报价，不可成交")

        action = str(ev.get("action", "")).strip().upper()
        if action not in ("BUY", "SELL"):
            raise ValueError(f"trade_events[{idx}].action 必须为 BUY 或 SELL")
        price_type = str(ev.get("price_type", "open")).strip().lower()
        if price_type not in ("open", "close"):
            raise ValueError(f"trade_events[{idx}].price_type 必须为 open 或 close")

        # Mandatory signal_date (no omitted signal_date allowed!).
        if ev.get("signal_date") is None or not str(ev.get("signal_date")).strip():
            raise ValueError(f"trade_events[{idx}] 缺少必填 signal_date，无法验证信号可用时点")
        sig_d = parse_iso_date(ev.get("signal_date"), f"trade_events[{idx}].signal_date")
        if price_type == "open" and sig_d >= exec_d:
            raise ValueError(f"检测到未来函数：trade_events[{idx}] 开盘成交日 {exec_d} 必须严格晚于信号日 {sig_d}")
        if price_type == "close":
            if sig_d > exec_d:
                raise ValueError(f"检测到未来函数：trade_events[{idx}] 信号日 {sig_d} 晚于成交日 {exec_d}")
            if sig_d == exec_d and not bool(ev.get("signal_available_before_close", False)):
                raise ValueError(
                    f"检测到潜在未来函数：trade_events[{idx}] 同日收盘成交须显式声明 signal_available_before_close=true"
                )

        # Enforce monotonic execution timestamp (open=0 before close=1 on the same day).
        phase = 0 if price_type == "open" else 1
        order_key = (exec_d, phase)
        if prev_order_key is not None and order_key < prev_order_key:
            raise ValueError(
                f"检测到时间倒流交易：trade_events[{idx}]({exec_d} {price_type}) 早于前一笔({prev_order_key[0]} {'open' if prev_order_key[1]==0 else 'close'})"
            )
        prev_order_key = order_key

        if ev.get("claimed_price") is not None:
            cp = strict_num(ev.get("claimed_price"), f"trade_events[{idx}].claimed_price")
            if not (bar["low"] - 1e-6 <= cp <= bar["high"] + 1e-6):
                raise ValueError(
                    f"trade_events[{idx}] 申报价格 {cp} 不在 {exec_d} 实际可成交区间 [{bar['low']}, {bar['high']}] 内"
                )

        events_by_exec_date.setdefault(exec_d, []).append({**ev, "_action": action, "_price_type": price_type, "_phase": phase})
    return events_by_exec_date


def score_trade_events_deterministically(
    *,
    market: dict[str, Any],
    start_d: date,
    end_d: date,
    capital: float,
    external_cashflows: list[dict[str, Any]],
    cost_config: dict[str, Any],
    trade_events: list[dict[str, Any]],
    oos_split_date: date | None,
    asset_type: str = "",
) -> dict[str, Any]:
    """Independent deterministic replay & unit-NAV cashflow-adjusted scorer (P0-4 + P0-5)."""
    full_sym = market["full_sym"]
    all_bars = market["bars"]
    factor_events = market["factors"]
    resolved_asset_type = infer_asset_type(full_sym, market["sub"], asset_type)
    is_t0 = resolved_asset_type in T0_ASSET_TYPES

    bars = [b for b in all_bars if start_d <= b["date"] <= end_d]
    if len(bars) < 2:
        raise ValueError(f"标的 {full_sym} 在 {start_d} ~ {end_d} 内有效交易日不足（仅 {len(bars)} 天）")
    for b in bars:
        if b["corrupt"]:
            raise ValueError(f"标的 {full_sym} 在窗口内 {b['date']} 存在异常损坏行情")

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

    # External cashflows (strictly applied pre-open via unit-NAV issuance/redemption).
    cf_by_date: dict[date, float] = {}
    xirr_flows: list[tuple[date, float]] = [(actual_start, -capital)]
    net_external_cashflow = 0.0
    total_deposits = 0.0
    total_withdrawals = 0.0
    for idx, cf in enumerate(external_cashflows):
        if not isinstance(cf, dict):
            raise ValueError(f"external_cashflows[{idx}] 必须为对象")
        cfd = parse_iso_date(cf.get("date"), f"external_cashflows[{idx}].date")
        amt = strict_num(cf.get("amount"), f"external_cashflows[{idx}].amount")
        if not (actual_start <= cfd <= actual_end):
            raise ValueError(f"外部现金流日期 {cfd} 超出回测区间 [{actual_start}, {actual_end}]")
        cf_by_date[cfd] = cf_by_date.get(cfd, 0.0) + amt
        net_external_cashflow += amt
        if amt > 0:
            total_deposits += amt
        elif amt < 0:
            total_withdrawals += abs(amt)
        xirr_flows.append((cfd, -amt))

    events_by_exec_date = validate_and_group_trade_events(
        trade_events=trade_events, bar_by_date=bar_by_date, full_sym=full_sym
    )

    # Strategy portfolio state (unit-NAV accounting)
    cash = capital
    shares = 0
    bought_today = 0
    units = capital
    last_nav = 1.0
    total_comm = 0.0
    total_slip = 0.0
    total_dividends = 0.0
    executed_trades: list[dict[str, Any]] = []

    # Benchmark portfolio state (identical cashflows & cost model, unit-NAV accounting)
    b_cash = capital
    b_shares = 0
    b_units = capital
    b_last_nav = 1.0
    b_comm = 0.0
    b_slip = 0.0
    b_trades = 0
    b_pending_deploy = True

    full_curve: list[dict[str, Any]] = []

    for i, bar in enumerate(bars):
        d = bar["date"]
        tradable = bar["tradable"]
        o = bar["open"] if bar["ohlc_valid"] else None
        c = bar["close"] if bar["ohlc_valid"] else None
        mark_px = bar["mark_price"]
        if mark_px is None or not math.isfinite(mark_px) or mark_px <= 0:
            if shares > 0 or b_shares > 0:
                raise ValueError(f"{d} 缺失估值价且存在持仓")
            mark_px = 0.0
        pre_open_mark = o if o is not None else mark_px
        bought_today = 0

        if i > 0 and d in factor_events:
            decl_split, decl_div = factor_events[d]
            eff_split = bar.get("eff_split", 1.0)
            if eff_split > 1.0:
                shares = int(round(shares * eff_split))
                b_shares = int(round(b_shares * eff_split))
            if decl_div > 0:
                s_div = shares * decl_div
                cash += s_div
                total_dividends += s_div
                b_cash += b_shares * decl_div

        # Pre-open external cashflow: adjust units at pre-flow NAV so pure cashflow causes ZERO return/drawdown!
        day_cf = cf_by_date.get(d, 0.0)
        if day_cf != 0.0:
            eq_before = cash + shares * pre_open_mark
            nav_before = (eq_before / units) if units > 1e-9 else last_nav
            cash += day_cf
            if cash < -1e-6:
                raise ValueError(f"{d} 外部出金后策略现金不足（{cash:.2f}），禁止未经授权杠杆或负现金")
            units += day_cf / nav_before if nav_before > 1e-12 else 0.0
            if units < -1e-6:
                raise ValueError(f"{d} 外部出金超出策略当前资产净值")
            if units < 1e-9:
                units = 0.0
                last_nav = nav_before

            b_eq_before = b_cash + b_shares * pre_open_mark
            b_nav_before = (b_eq_before / b_units) if b_units > 1e-9 else b_last_nav
            b_cash += day_cf
            if b_cash < -1e-6:
                if not tradable or o is None:
                    raise ValueError(f"{d} 停牌/零量日基准无法卖出股份以支持外部出金")
                needed = -b_cash
                sell_lots = int(math.ceil(needed / max(o * (1.0 - slip_bps / 10000.0) * lot_size, 1e-9))) * lot_size
                sell_qty = min(b_shares, sell_lots)
                if sell_qty > 0:
                    notional = sell_qty * o
                    comm = max(min_comm, notional * comm_rate)
                    slip = notional * (slip_bps / 10000.0)
                    b_cash += notional - comm - slip
                    b_shares -= sell_qty
                    b_comm += comm
                    b_slip += slip
                    b_trades += 1
                if b_cash < -1e-6:
                    raise ValueError(f"{d} 基准组合现金不足以支持出金")
            b_units += day_cf / b_nav_before if b_nav_before > 1e-12 else 0.0
            if b_units < 1e-9:
                b_units = 0.0
                b_last_nav = b_nav_before
            if day_cf > 0:
                b_pending_deploy = True

        # 策略与基准共用零量/停牌禁成交约束：仅在 tradable 日（volume > 0 且 OHLC 有效）才允许基准建仓或追加投入。
        if b_pending_deploy and tradable and o is not None and b_cash > min_comm:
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
            b_pending_deploy = False

        # Execute strategy trade intents in strict chronological order (open first, then close)
        day_events = sorted(events_by_exec_date.get(d, []), key=lambda x: x["_phase"])
        for ev in day_events:
            action = ev["_action"]
            raw_px = o if ev["_price_type"] == "open" else c
            assert raw_px is not None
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
                        bought_today += qty
                        total_comm += comm
                        total_slip += slip
                        trade_row: dict[str, Any] = {
                            "date": d.isoformat(),
                            "signal_date": str(ev.get("signal_date")),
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
                # SELL: enforce T+1 sellable shares for non-T+0 assets!
                sellable = shares if is_t0 else max(0, shares - bought_today)
                if ev.get("shares") is not None:
                    req_qty = strict_non_negative_int(ev["shares"], "trade.shares")
                    if req_qty > sellable:
                        raise ValueError(f"{d} 可卖份额不足（尝试卖 {req_qty}，可卖 {sellable}，asset_type={resolved_asset_type}）")
                    qty = (req_qty // lot_size) * lot_size
                elif ev.get("target_weight") is not None:
                    w = strict_num(ev["target_weight"], "trade.target_weight")
                    if not (0.0 <= w <= 1.0):
                        raise ValueError(f"{d} target_weight 必须在 [0, 1] 内")
                    eq_now = cash + shares * raw_px
                    target_sh = int(max(0.0, w * eq_now) // (raw_px * lot_size)) * lot_size
                    qty = min(sellable, max(0, shares - target_sh))
                else:
                    qty = sellable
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
                        "signal_date": str(ev.get("signal_date")),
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

        close_mark = c if c is not None else mark_px
        strat_eq = round(cash + shares * close_mark, 2)
        bench_eq = round(b_cash + b_shares * close_mark, 2)
        strat_nav = round((strat_eq / units), 6) if units > 1e-9 else round(last_nav, 6)
        bench_nav = round((bench_eq / b_units), 6) if b_units > 1e-9 else round(b_last_nav, 6)
        last_nav = strat_nav
        b_last_nav = bench_nav
        full_curve.append({
            "date": d.isoformat(),
            "strategy": strat_eq,
            "benchmark": bench_eq,
            "strategy_nav": strat_nav,
            "benchmark_nav": bench_nav,
        })

    strat_navs = [pt["strategy_nav"] for pt in full_curve]
    bench_navs = [pt["benchmark_nav"] for pt in full_curve]
    final_strat = full_curve[-1]["strategy"]
    final_bench = full_curve[-1]["benchmark"]

    # Unified TWRR (unit-NAV) returns & drawdowns — 100% immune to deposit/withdrawal distortion!
    strat_gain = round((strat_navs[-1] - 1.0) * 100.0, 2)
    bench_gain = round((bench_navs[-1] - 1.0) * 100.0, 2)
    strat_cagr = compute_cagr(1.0, strat_navs[-1], actual_start, actual_end)
    bench_cagr = compute_cagr(1.0, bench_navs[-1], actual_start, actual_end)
    strat_dd, _, _ = compute_max_drawdown([1.0] + strat_navs)
    bench_dd, _, _ = compute_max_drawdown([1.0] + bench_navs)

    real_pnl = round(final_strat - capital - net_external_cashflow, 2)
    bench_real_pnl = round(final_bench - capital - net_external_cashflow, 2)
    xirr_pct = compute_xirr(xirr_flows + [(actual_end, final_strat)]) if external_cashflows else strat_cagr

    # In-sample & out-of-sample computed STRICTLY from unit-NAV series (immune to OOS deposits/withdrawals!).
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
        is_s_nav = [p["strategy_nav"] for p in is_part]
        is_b_nav = [p["benchmark_nav"] for p in is_part]
        oos_s_nav = [p["strategy_nav"] for p in oos_part]
        oos_b_nav = [p["benchmark_nav"] for p in oos_part]
        is_start, is_end = date.fromisoformat(is_part[0]["date"]), date.fromisoformat(is_part[-1]["date"])
        oos_start, oos_end = date.fromisoformat(oos_part[0]["date"]), date.fromisoformat(oos_part[-1]["date"])
        is_trades = sum(1 for t in executed_trades if t["date"] <= is_part[-1]["date"])
        oos_trades = len(executed_trades) - is_trades
        in_sample = {
            "start": is_start.isoformat(),
            "end": is_end.isoformat(),
            "gain": round((is_s_nav[-1] - 1.0) * 100.0, 2),
            "cagr": compute_cagr(1.0, is_s_nav[-1], is_start, is_end),
            "drawdown": compute_max_drawdown([1.0] + is_s_nav)[0],
            "benchmark_gain": round((is_b_nav[-1] - 1.0) * 100.0, 2),
            "trades": is_trades,
        }
        out_of_sample = {
            "start": oos_start.isoformat(),
            "end": oos_end.isoformat(),
            "gain": round((oos_s_nav[-1] / is_s_nav[-1] - 1.0) * 100.0, 2) if is_s_nav[-1] > 0 else None,
            "cagr": compute_cagr(is_s_nav[-1], oos_s_nav[-1], oos_start, oos_end),
            "drawdown": compute_max_drawdown([is_s_nav[-1]] + oos_s_nav)[0],
            "benchmark_gain": round((oos_b_nav[-1] / is_b_nav[-1] - 1.0) * 100.0, 2) if is_b_nav[-1] > 0 else None,
            "trades": oos_trades,
        }

    today_cn = datetime.now(TZ).date()
    data_lag_days = (today_cn - data_end_global).days

    return {
        "symbol_resolved": full_sym,
        "asset_type": resolved_asset_type,
        "start": actual_start.isoformat(),
        "end": actual_end.isoformat(),
        "data_end": data_end_global.isoformat(),
        "data_stale": data_lag_days > 3,
        "data_snapshot_sha256": market["data_snapshot_sha256"],
        "cashflow_summary": {
            "initial_capital": capital,
            "total_deposits": round(total_deposits, 2),
            "total_withdrawals": round(total_withdrawals, 2),
            "net_external_cashflow": round(net_external_cashflow, 2),
            "real_investment_pnl": real_pnl,
            "benchmark_real_pnl": bench_real_pnl,
            "accounting_basis": "unit_nav_twrr",
        },
        "cost_config": {
            "commission_rate": comm_rate,
            "min_commission": min_comm,
            "slippage_bps": slip_bps,
            "lot_size": lot_size,
        },
        "strategy": {
            "final": round(final_strat, 2),
            "unit_nav": strat_navs[-1],
            "real_pnl": real_pnl,
            "gain": strat_gain,
            "cagr": strat_cagr,
            "xirr": xirr_pct,
            "drawdown": strat_dd,
            "trades": len(executed_trades),
            "commission": round(total_comm, 2),
            "slippage": round(total_slip, 2),
            "dividends": round(total_dividends, 2),
            "costs": round(total_comm + total_slip, 2),
            "ending_cash": round(cash, 2),
            "ending_shares": shares,
        },
        "hold": {
            "final": round(final_bench, 2),
            "unit_nav": bench_navs[-1],
            "real_pnl": bench_real_pnl,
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
            "amount": round(real_pnl - bench_real_pnl, 2),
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
    if abs(net_cashflow) < 1e-6:
        expected_gain = round((final_val / capital - 1.0) * 100.0, 2)
        if abs(gain - expected_gain) > 0.5:
            raise ValueError(
                f"{prefix} 收益与资金矛盾：capital={capital}, final={final_val} 对应收益 {expected_gain}%，但提交了 {gain}%"
            )
    cagr = obj.get("cagr")
    cagr_val = round(strict_num(cagr, f"{prefix}.cagr"), 2) if cagr is not None else compute_cagr(capital, final_val, start_d, end_d)
    return {
        "final": final_val,
        "gain": gain,
        "cagr": cagr_val,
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
        if pt.get("strategy_nav") is not None:
            entry["strategy_nav"] = round(strict_num(pt.get("strategy_nav"), f"equity_curve[{idx}].strategy_nav"), 6)
        if pt.get("benchmark_nav") is not None:
            entry["benchmark_nav"] = round(strict_num(pt.get("benchmark_nav"), f"equity_curve[{idx}].benchmark_nav"), 6)
        full.append(entry)
        prev_d = d
    if full and abs(full[-1]["strategy"] - expected_final) > 0.05:
        raise ValueError(f"资金曲线末点({full[-1]['strategy']})与期末资产({expected_final})不一致")
    return full, downsample_curve_for_display(full, DISPLAY_CURVE_POINTS)


def open_claims_db(state_dir: Path) -> sqlite3.Connection:
    state_dir.mkdir(parents=True, exist_ok=True)
    conn = sqlite3.connect(str(state_dir / "_runs_index.sqlite"), timeout=10.0, isolation_level=None)
    conn.execute("PRAGMA journal_mode=WAL")
    conn.execute("PRAGMA synchronous=NORMAL")
    conn.execute("PRAGMA busy_timeout=10000")
    conn.execute(
        """
        CREATE TABLE IF NOT EXISTS request_claims (
            request_id  TEXT PRIMARY KEY,
            fingerprint TEXT NOT NULL,
            status      TEXT NOT NULL,
            run_id      TEXT NOT NULL,
            claimed_at  REAL NOT NULL,
            updated_at  REAL NOT NULL
        )
        """
    )
    return conn


def atomic_claim_request(conn: sqlite3.Connection, request_id: str, fingerprint: str, candidate_run_id: str, state_dir: Path) -> tuple[str, str]:
    """Atomically claims execution ownership for request_id via SQLite BEGIN IMMEDIATE (P1-1)."""
    deadline = time.monotonic() + CONCURRENT_WAIT_SEC
    while True:
        now = time.time()
        conn.execute("BEGIN IMMEDIATE")
        try:
            row = conn.execute(
                "SELECT fingerprint, status, run_id, updated_at FROM request_claims WHERE request_id = ?",
                (request_id,),
            ).fetchone()
            if row is None:
                conn.execute(
                    "INSERT INTO request_claims (request_id, fingerprint, status, run_id, claimed_at, updated_at) VALUES (?, ?, 'IN_PROGRESS', ?, ?, ?)",
                    (request_id, fingerprint, candidate_run_id, now, now),
                )
                conn.execute("COMMIT")
                return "CLAIMED", candidate_run_id

            existing_fp, existing_status, existing_run_id, updated_at = row
            if existing_fp != fingerprint:
                conn.execute("ROLLBACK")
                raise ValueError(f"request_id={request_id} 冲突：相同请求 ID 提交了不同的参数/事件/数据快照，拒绝静默复用旧结果")

            if existing_status == "DONE" and (state_dir / f"{existing_run_id}.json").is_file():
                conn.execute("COMMIT")
                return "REPLAY", existing_run_id

            if existing_status == "FAILED" or (now - float(updated_at)) >= IN_PROGRESS_STALE_SEC:
                conn.execute(
                    "UPDATE request_claims SET status = 'IN_PROGRESS', run_id = ?, updated_at = ? WHERE request_id = ?",
                    (candidate_run_id, now, request_id),
                )
                conn.execute("COMMIT")
                return "CLAIMED", candidate_run_id

            conn.execute("ROLLBACK")
        except Exception:
            if conn.in_transaction:
                conn.execute("ROLLBACK")
            raise

        if time.monotonic() >= deadline:
            raise RuntimeError(f"request_id={request_id} 正在并发处理中，等待完成超时")
        time.sleep(0.05)


def settle_claim(conn: sqlite3.Connection, request_id: str, status: str, run_id: str) -> None:
    now = time.time()
    conn.execute("BEGIN IMMEDIATE")
    try:
        conn.execute(
            "UPDATE request_claims SET status = ?, run_id = ?, updated_at = ? WHERE request_id = ?",
            (status, run_id, now, request_id),
        )
        conn.execute("COMMIT")
    except Exception:
        if conn.in_transaction:
            conn.execute("ROLLBACK")
        raise


def write_immutable_json(path: Path, payload: dict[str, Any]) -> None:
    """Write via temp file + fsync + hardlink(O_EXCL semantics) so crashes never expose half-written files."""
    data = (json.dumps(payload, ensure_ascii=False, indent=2, allow_nan=False) + "\n").encode("utf-8")
    tmp = path.parent / f".{path.name}.{os.getpid()}.{secrets.token_hex(4)}.tmp"
    fd = os.open(str(tmp), os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o444)
    try:
        view = memoryview(data)
        written = 0
        while written < len(data):
            written += os.write(fd, view[written:])
        os.fsync(fd)
    except Exception:
        os.close(fd)
        tmp.unlink(missing_ok=True)
        raise
    os.close(fd)
    try:
        os.link(str(tmp), str(path))
    finally:
        tmp.unlink(missing_ok=True)


def handle(req: dict[str, Any]) -> dict[str, Any]:
    raw_dump = json.dumps(req, ensure_ascii=False)
    if SECRET_PATTERN.search(raw_dump):
        raise ValueError("研究记录中检测到疑似密钥或私钥内容，已拒绝写入管理页面")

    if req.get("result_kind") == "research_note":
        fields = {"name": 80, "hypothesis": 3000, "logic": 16000, "code": MAX_CODE_CHARS,
                  "data_source": 240, "ai_summary": 2000, "risk_warnings": 1500, "start": 10, "end": 10}
        if set(req) - fields.keys() - {"result_kind"}:
            raise ValueError("研究笔记不接收额外指标、交易或授权字段")
        record = {k: require_str(req, k, limit) for k, limit in fields.items()}
        if not record["logic"].startswith(("ACCEPT ", "ACCEPT\n", "ACCEPT\r\n")):
            raise ValueError("缺少通过的设计审核意见")
        if parse_iso_date(record["start"], "start") >= parse_iso_date(record["end"], "end"):
            raise ValueError("研究区间必须满足 start < end")
        run_id = secrets.token_hex(12)
        record.update(id=run_id, run_id=run_id, title=record["name"], checked=datetime.now(TZ).isoformat(),
                      result_kind="research_note", verified_by="note_schema_only", status="draft",
                      scorable=False, alert_authorized=False, code_sha256=sha256_hex(record["code"]))
        STATE_DIR.mkdir(parents=True, exist_ok=True)
        write_immutable_json(STATE_DIR / f"{run_id}.json", record)
        return {"ok": True, "run_id": run_id, "scorable": False, "alert_authorized": False}

    if req.get("run_status", "success") == "success" and req.get("status", "backtest") == "backtest":
        required = ["strategy_id", "name", "start", "end", "capital", "hypothesis", "logic",
                    "code", "data_source", "ai_summary", "risk_warnings"]
        if "strategy_version" not in req:
            required.append("version")
        if req.get("result_kind", "scored_backtest") != "exploratory":
            required.append("symbol")
        missing = [key for key in required if key not in req]
        if missing:
            raise ValueError("缺少必填字段: " + ", ".join(missing) + "。无交易曲线的因子研究请用 quant_save_note")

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
    caller_trade_events = req.get("trade_events")
    oos_split = parse_iso_date(req["oos_split_date"], "oos_split_date") if req.get("oos_split_date") else None
    asset_type = require_str(req, "asset_type", 32, allow_empty=True)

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

    # Pre-load market data & real file snapshot digest whenever symbol is provided (for complete P1-2 fingerprint).
    symbol_raw = require_str(req, "symbol", 24, allow_empty=(result_kind == "exploratory" or run_status == "failed"))
    market: dict[str, Any] | None = None
    data_snapshot_sha256 = "none"
    data_end_str = end_d.isoformat()
    if symbol_raw and run_status == "success":
        market = load_bars_and_factors(symbol_raw)
        data_snapshot_sha256 = market["data_snapshot_sha256"]
        data_end_str = market["data_end"]

    # P0-3 Provenance gate BEFORE claiming request_id:
    # 'scored_backtest' NEVER accepts hand-crafted caller trade_events; events MUST come from trusted rule execution!
    if run_status == "success" and result_kind == "scored_backtest":
        if caller_trade_events is not None:
            raise ValueError(
                "正式计分回测(scored_backtest)禁止直接提交调用方自报的 trade_events（无法证明由所声明策略生成）；"
                "请提供已审查的结构化 rules 由可信逐时点引擎现场生成事件，或将 result_kind 降级为 reproducible_study / exploratory"
            )
        if not rules:
            raise ValueError("正式计分回测(scored_backtest)必须提供已审查的结构化 rules")

    # Complete canonical input fingerprint (P1-2): covers EVERY input + real market file snapshot!
    params_hash = sha256_hex(canonical_json(params))[:12]
    rules_hash = sha256_hex(canonical_json(rules))[:12]
    cost_hash = sha256_hex(canonical_json(cost_config))[:8]
    fingerprint = sha256_hex(
        canonical_json({
            "strategy_id": strategy_id,
            "strategy_version": strategy_version,
            "result_kind": result_kind,
            "run_status": run_status,
            "symbol": market["full_sym"] if market else symbol_raw,
            "asset_type": asset_type,
            "params": params,
            "rules": rules,
            "code_sha256": code_sha256,
            "start": start_d.isoformat(),
            "end": end_d.isoformat(),
            "capital": capital,
            "external_cashflows": external_cashflows,
            "trade_events": caller_trade_events,
            "cost_config": cost_config,
            "oos_split_date": oos_split.isoformat() if oos_split else None,
            "benchmark_name": benchmark_name,
            "data_version": data_version,
            "data_snapshot_sha256": data_snapshot_sha256,
            "engine_version": ENGINE_VERSION,
        })
    )

    candidate_run_id = sha256_hex(f"{fingerprint}|{time.time_ns()}|{secrets.token_hex(8)}")[:24]
    claims_conn: sqlite3.Connection | None = None
    claimed_run_id = candidate_run_id
    if request_id:
        claims_conn = open_claims_db(STATE_DIR)
        state, existing_or_new = atomic_claim_request(claims_conn, request_id, fingerprint, candidate_run_id, STATE_DIR)
        if state == "REPLAY":
            existing_rec = json.loads((STATE_DIR / f"{existing_or_new}.json").read_text(encoding="utf-8"))
            claims_conn.close()
            return {
                "ok": True,
                "idempotent_replay": True,
                "id": existing_or_new,
                "run_id": existing_or_new,
                "strategy_id": existing_rec["strategy_id"],
                "strategy_version": existing_rec["strategy_version"],
                "version": existing_rec["strategy_version"],
                "status": existing_rec["status"],
                "result_kind": existing_rec["result_kind"],
                "scorable": existing_rec["scorable"],
                "alert_authorized": False,
                "verified_by": existing_rec["verified_by"],
                "strategy": existing_rec["strategy"],
                "hold": existing_rec["hold"],
                "excess": existing_rec.get("excess"),
                "data_end": existing_rec.get("data_end"),
                "data_stale": existing_rec.get("data_stale"),
            }
        claimed_run_id = existing_or_new

    try:
        scorable = False
        is_proxy_diagnostic = False
        verified_by = "unverified"
        execution_provenance: dict[str, Any] = {}
        effective_rules: dict[str, Any] = {}
        derived_gaps: list[str] = []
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
                "cashflow_summary": {"initial_capital": capital, "total_deposits": 0.0, "total_withdrawals": 0.0, "net_external_cashflow": 0.0, "real_investment_pnl": 0.0, "accounting_basis": "unit_nav_twrr"},
            }
            verified_by = "failed_experiment_trace"
        elif result_kind == "scored_backtest":
            assert market is not None
            trusted_events, execution_provenance, effective_rules, derived_gaps = execute_trusted_strategy_rules(
                market=market, start_d=start_d, end_d=end_d, capital=capital, rules=rules, params=params, result_kind="scored_backtest"
            )
            scored_payload = score_trade_events_deterministically(
                market=market,
                start_d=start_d,
                end_d=end_d,
                capital=capital,
                external_cashflows=external_cashflows,
                cost_config=cost_config,
                trade_events=trusted_events,
                oos_split_date=oos_split,
                asset_type=asset_type,
            )
            scorable = not (req.get("is_smoke_test") or source == "联调")
            verified_by = ENGINE_VERSION
            data_end_str = scored_payload["data_end"]
            data_stale = scored_payload["data_stale"]
            cost_config = scored_payload["cost_config"]
        elif result_kind == "reproducible_study":
            assert market is not None
            rule_kind = str(rules.get("kind", "")).strip().lower() if isinstance(rules, dict) else ""
            if caller_trade_events is None and rule_kind in AUDITED_RULE_KINDS:
                trusted_events, execution_provenance, effective_rules, derived_gaps = execute_trusted_strategy_rules(
                    market=market, start_d=start_d, end_d=end_d, capital=capital, rules=rules, params=params, result_kind="reproducible_study"
                )
                scored_payload = score_trade_events_deterministically(
                    market=market,
                    start_d=start_d,
                    end_d=end_d,
                    capital=capital,
                    external_cashflows=external_cashflows,
                    cost_config=cost_config,
                    trade_events=trusted_events,
                    oos_split_date=oos_split,
                    asset_type=asset_type,
                )
                scorable = False
                is_proxy_diagnostic = bool(execution_provenance.get("is_proxy_diagnostic", False))
                verified_by = (
                    f"{ENGINE_VERSION}:proxy_diagnostic_not_ranked"
                    if is_proxy_diagnostic
                    else f"{ENGINE_VERSION}:reproducible_rule_not_ranked"
                )
            elif isinstance(caller_trade_events, list):
                scored_payload = score_trade_events_deterministically(
                    market=market,
                    start_d=start_d,
                    end_d=end_d,
                    capital=capital,
                    external_cashflows=external_cashflows,
                    cost_config=cost_config,
                    trade_events=caller_trade_events,
                    oos_split_date=oos_split,
                    asset_type=asset_type,
                )
                scorable = False
                verified_by = f"{ENGINE_VERSION}:reproducible_replay_not_ranked"
                execution_provenance = {"mode": "sandbox_events_independently_replayed", "code_sha256": code_sha256}
            else:
                raise ValueError("可复现研究(reproducible_study)须提供受信任代理规则 rules 或带 signal_date 的 trade_events")
            data_end_str = scored_payload["data_end"]
            data_stale = scored_payload["data_stale"]
            cost_config = scored_payload["cost_config"]
        else:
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
                "cashflow_summary": {"initial_capital": capital, "net_external_cashflow": round(net_cf, 2), "accounting_basis": "exploratory_reported"},
            }
            scorable = False
            verified_by = "exploratory_validated_only"

        if derived_gaps:
            auto_gap_text = "【执行器推导数据缺口】" + "；".join(derived_gaps)
            data_gaps = f"{auto_gap_text}\n{data_gaps}".strip() if data_gaps else auto_gap_text

        checked = datetime.now(TZ).isoformat(timespec="seconds")
        STATE_DIR.mkdir(parents=True, exist_ok=True)
        target = STATE_DIR / f"{claimed_run_id}.json"

        record: dict[str, Any] = {
            "id": claimed_run_id,
            "run_id": claimed_run_id,
            "request_id": request_id or None,
            "strategy_id": strategy_id,
            "name": name,
            "strategy_version": strategy_version,
            "version": strategy_version,
            "title": f"{name} ({strategy_version})",
            "status": status,
            "result_kind": result_kind,
            "scorable": scorable,
            "is_proxy_diagnostic": is_proxy_diagnostic,
            "is_smoke_test": bool(req.get("is_smoke_test", False)) or source == "联调",
            "verified_by": verified_by,
            "execution_provenance": execution_provenance,
            "effective_rules": effective_rules,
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
            "rules_hash": rules_hash,
            "params": params,
            "params_hash": params_hash,
            "code": code,
            "code_sha256": code_sha256,
            "cost_config": cost_config,
            "cost_hash": cost_hash,
            "data_source": data_source,
            "data_range": data_range,
            "data_version": data_version,
            "data_snapshot_sha256": data_snapshot_sha256,
            "data_end": data_end_str,
            "data_stale": data_stale,
            "symbol": scored_payload.get("symbol_resolved") or symbol_raw,
            "asset_type": scored_payload.get("asset_type") or asset_type,
            "capital": capital,
            "external_cashflows": external_cashflows,
            "cashflow_summary": scored_payload.get("cashflow_summary"),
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
        if claims_conn is not None and request_id:
            settle_claim(claims_conn, request_id, "DONE", claimed_run_id)

        return {
            "ok": True,
            "idempotent_replay": False,
            "id": claimed_run_id,
            "run_id": claimed_run_id,
            "strategy_id": strategy_id,
            "strategy_version": strategy_version,
            "version": strategy_version,
            "status": status,
            "result_kind": result_kind,
            "scorable": scorable,
            "is_proxy_diagnostic": is_proxy_diagnostic,
            "verified_by": verified_by,
            "effective_rules": effective_rules,
            "engine_version": ENGINE_VERSION,
            "alert_authorized": False,
            "executed_fresh": True,
            "cache_reused": False,
            "data_end": data_end_str,
            "data_stale": data_stale,
            "data_snapshot_sha256": data_snapshot_sha256,
            "strategy": record["strategy"],
            "hold": record["hold"],
            "excess": record["excess"],
            "checked": checked,
            "path": target.name,
        }
    except Exception:
        if claims_conn is not None and request_id:
            try:
                settle_claim(claims_conn, request_id, "FAILED", claimed_run_id)
            except Exception:
                pass
        raise
    finally:
        if claims_conn is not None:
            claims_conn.close()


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
