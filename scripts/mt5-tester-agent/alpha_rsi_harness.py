"""Phase 2 α-Rsi MT5 Headless Harness helper (portable isolation, Model=4, Core SHA-256, WFA folds)."""
from __future__ import annotations

import hashlib
import os
import time
from dataclasses import dataclass
from datetime import datetime, timezone
from pathlib import Path
from typing import Iterable


@dataclass(frozen=True)
class WfaFoldWindow:
    fold_index: int
    train_start_utc_ms: int
    train_end_utc_ms: int
    valid_start_utc_ms: int
    valid_end_utc_ms: int


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


def compute_core_manifest_sha256(ea_root: Path, core_rel_paths: Iterable[str]) -> str:
    """Compute deterministic manifest SHA-256 across immutable Core/ files with path boundary enforcement."""
    resolved_root = ea_root.resolve()
    h = hashlib.sha256()
    for rel in sorted(str(p).replace("\\", "/") for p in core_rel_paths):
        if rel.startswith("/") or ".." in rel.split("/") or (len(rel) >= 2 and rel[1] == ":"):
            raise ValueError(f"Redline violation: illegal relative Core path '{rel}'")
        full = (resolved_root / rel).resolve()
        if not full.is_relative_to(resolved_root):
            raise ValueError(f"Redline violation: Core path '{rel}' escapes EA root {resolved_root}")
        if not full.is_file():
            raise FileNotFoundError(f"Immutable Core file missing: {rel}")
        h.update(rel.encode("utf-8"))
        h.update(b":")
        h.update(sha256_file(full).encode("ascii"))
        h.update(b"\n")
    return h.hexdigest()


def assert_portable_isolated(tester_dir: Path, live_dirs: Iterable[Path]) -> None:
    """Reject any tester configuration overlapping with live MT5 terminal directories."""
    resolved_tester = tester_dir.resolve()
    for live in live_dirs:
        resolved_live = live.resolve()
        if resolved_tester == resolved_live or resolved_live in resolved_tester.parents or resolved_tester in resolved_live.parents:
            raise ValueError(
                f"Redline violation: Tester directory {resolved_tester} overlaps live MT5 directory {resolved_live}"
            )


_MS_PER_DAY = 86_400_000


def _floor_utc_day_ms(utc_ms: int) -> int:
    return (utc_ms // _MS_PER_DAY) * _MS_PER_DAY


def _ceil_utc_day_ms(utc_ms: int) -> int:
    return ((utc_ms + _MS_PER_DAY - 1) // _MS_PER_DAY) * _MS_PER_DAY


def build_wfa_folds(
    train_start_utc_ms: int,
    valid_end_utc_ms: int,
    folds: int,
    embargo_sec: int = 3600,
    *,
    align_to_mt5_day: bool = False,
    train_end_utc_ms: int | None = None,
    valid_start_utc_ms: int | None = None,
) -> list[WfaFoldWindow]:
    """Split [train_start, valid_end] into WFA folds with mandatory Purge/Embargo gap.

    When both train_end_utc_ms and valid_start_utc_ms are provided and define a valid
    gap-separated split, anchors every fold's IS window to [train_start, train_end]
    and partitions [valid_start, valid_end] into non-overlapping OOS sub-windows.
    Otherwise falls back to equal-split rolling folds across [train_start, valid_end].

    When align_to_mt5_day=True, enforces strict UTC calendar-day separation between train_end
    and valid_start whenever embargo_sec > 0 so MT5 INI YYYY.MM.DD dates never overlap on the same day.
    """
    if folds < 1:
        raise ValueError("folds must be >= 1")
    if embargo_sec < 0:
        raise ValueError("embargo_sec must be >= 0")
    embargo_ms = embargo_sec * 1000
    effective_gap_ms = max(embargo_ms, _MS_PER_DAY) if (align_to_mt5_day and embargo_sec > 0) else embargo_ms

    if train_end_utc_ms is not None and valid_start_utc_ms is not None:
        t_start = train_start_utc_ms
        t_end = _floor_utc_day_ms(train_end_utc_ms) if align_to_mt5_day else train_end_utc_ms
        v_start_base = _ceil_utc_day_ms(valid_start_utc_ms) if align_to_mt5_day else valid_start_utc_ms
        if (
            t_start < t_end
            and v_start_base < valid_end_utc_ms
            and v_start_base >= t_end + effective_gap_ms
        ):
            oos_span = valid_end_utc_ms - v_start_base
            oos_step = oos_span // folds
            if oos_step > 0:
                anchored: list[WfaFoldWindow] = []
                valid_anchored = True
                for i in range(folds):
                    vs = v_start_base + oos_step * i
                    ve = valid_end_utc_ms if i == folds - 1 else (v_start_base + oos_step * (i + 1))
                    if align_to_mt5_day:
                        vs = _floor_utc_day_ms(vs) if i > 0 else v_start_base
                        if i < folds - 1:
                            ve = _floor_utc_day_ms(ve)
                    if ve <= vs:
                        valid_anchored = False
                        break
                    anchored.append(WfaFoldWindow(i + 1, t_start, t_end, vs, ve))
                if valid_anchored:
                    return anchored

    total_span = valid_end_utc_ms - train_start_utc_ms
    if total_span <= effective_gap_ms * (folds + 1):
        raise ValueError("Time range too narrow for requested WFA folds and embargo_sec")

    step = total_span // (folds + 1)
    windows: list[WfaFoldWindow] = []
    for i in range(folds):
        t_start = train_start_utc_ms
        t_end = train_start_utc_ms + step * (i + 1)
        if align_to_mt5_day:
            t_end = _floor_utc_day_ms(t_end)
            min_v_start = t_end + effective_gap_ms
            v_start = _ceil_utc_day_ms(min_v_start) if embargo_sec > 0 else t_end
        else:
            v_start = t_end + embargo_ms
        v_end = valid_end_utc_ms if i == folds - 1 else (train_start_utc_ms + step * (i + 2))
        if align_to_mt5_day and i < folds - 1:
            v_end = _floor_utc_day_ms(v_end)
        if v_end <= v_start:
            raise ValueError(f"Fold {i + 1} has empty validation window after embargo")
        windows.append(WfaFoldWindow(i + 1, t_start, t_end, v_start, v_end))
    return windows


def _fmt_mt5_date(utc_ms: int) -> str:
    return datetime.fromtimestamp(utc_ms / 1000.0, tz=timezone.utc).strftime("%Y.%m.%d")


def render_tester_ini(
    *,
    expert_rel_path: str,
    symbol: str,
    period: str,
    from_utc_ms: int,
    to_utc_ms: int,
    set_filename: str,
    report_name: str,
    deposit: int = 10000,
    leverage: int = 100,
    execution_mode_ms: int = 50,
) -> str:
    """Render MT5 Strategy Tester INI strictly locked to Model=4 (Every tick based on real ticks)."""
    lines = [
        "[Tester]",
        f"Expert={expert_rel_path}",
        f"ExpertParameters={set_filename}",
        f"Symbol={symbol}",
        f"Period={period}",
        "Model=4",
        f"ExecutionMode={max(0, int(execution_mode_ms))}",
        f"FromDate={_fmt_mt5_date(from_utc_ms)}",
        f"ToDate={_fmt_mt5_date(to_utc_ms)}",
        "ForwardMode=0",
        f"Deposit={deposit}",
        "Currency=USD",
        f"Leverage={leverage}",
        "Optimization=0",
        "Visual=0",
        f"Report={report_name}",
        "ReplaceReport=1",
        "ShutdownTerminal=1",
    ]
    return os.linesep.join(lines) + os.linesep


def build_artifact_receipt(
    *,
    set_path: Path,
    report_path: Path | None,
    snapshot_csv_path: Path | None,
    core_manifest_sha256: str,
) -> dict[str, str | None]:
    """Generate SHA-256 verifiable receipt for Java AlphaRsiService ingestion."""
    h = hashlib.sha256()
    set_sha = sha256_file(set_path)
    h.update(set_sha.encode("ascii"))
    report_sha = sha256_file(report_path) if report_path and report_path.is_file() else None
    if report_sha:
        h.update(report_sha.encode("ascii"))
    snap_sha = sha256_file(snapshot_csv_path) if snapshot_csv_path and snapshot_csv_path.is_file() else None
    if snap_sha:
        h.update(snap_sha.encode("ascii"))
    h.update(core_manifest_sha256.encode("ascii"))
    return {
        "artifact_sha256": h.hexdigest(),
        "set_sha256": set_sha,
        "report_sha256": report_sha,
        "snapshot_csv_sha256": snap_sha,
        "core_manifest_sha256": core_manifest_sha256,
    }


def _extract_first_number(text: str, patterns: Iterable[str]) -> float | None:
    import re

    for pat in patterns:
        m = re.search(pat, text, flags=re.IGNORECASE | re.DOTALL)
        if not m:
            continue
        raw = m.group(1).replace(" ", "").replace(",", "").replace("\u00a0", "")
        try:
            return float(raw)
        except ValueError:
            continue
    return None


def parse_mt5_html_report_metrics(report_path: Path, deposit: float = 10000.0) -> dict[str, float | int]:
    """Parse core Strategy Tester KPIs from an MT5 HTML report (UTF-16 or UTF-8, EN/ZH labels)."""
    if not report_path.is_file():
        return {}
    raw_bytes = report_path.read_bytes()
    if raw_bytes.startswith((b"\xff\xfe", b"\xfe\xff")):
        text = raw_bytes.decode("utf-16", errors="replace")
    else:
        text = raw_bytes.decode("utf-8", errors="replace")

    out: dict[str, float | int] = {}
    trades = _extract_first_number(
        text,
        (
            r"(?:Total Trades|交易总计|总交易(?:次数)?)[^<]*</t[dh]>\s*<t[dh][^>]*>\s*<b>?([0-9][0-9\s,]*)</b>?",
        ),
    )
    if trades is not None:
        out["oosTrades"] = int(trades)

    pf = _extract_first_number(
        text,
        (
            r"(?:Profit Factor|盈利因子)[^<]*</t[dh]>\s*<t[dh][^>]*>\s*<b>?(-?[0-9][0-9\s,.]*)</b>?",
        ),
    )
    if pf is not None:
        out["oosPf"] = pf

    exp = _extract_first_number(
        text,
        (
            r"(?:Expected Payoff|预期收益|预期盈利)[^<]*</t[dh]>\s*<t[dh][^>]*>\s*<b>?(-?[0-9][0-9\s,.]*)</b>?",
        ),
    )
    if exp is not None:
        out["oosExpectancy"] = exp

    net = _extract_first_number(
        text,
        (
            r"(?:Total Net Profit|总净盈利|总净利润)[^<]*</t[dh]>\s*<t[dh][^>]*>\s*<b>?(-?[0-9][0-9\s,.]*)</b>?",
        ),
    )
    if net is not None:
        out["netProfit"] = net

    gross_profit = _extract_first_number(
        text,
        (
            r"(?:Gross Profit|总盈利|毛利)[^<]*</t[dh]>\s*<t[dh][^>]*>\s*<b>?(-?[0-9][0-9\s,.]*)</b>?",
        ),
    )
    if gross_profit is not None:
        out["grossProfit"] = gross_profit

    gross_loss = _extract_first_number(
        text,
        (
            r"(?:Gross Loss|总亏损|毛损)[^<]*</t[dh]>\s*<t[dh][^>]*>\s*<b>?(-?[0-9][0-9\s,.]*)</b>?",
        ),
    )
    if gross_loss is not None:
        out["grossLoss"] = gross_loss

    rel_dd = _extract_first_number(
        text,
        (
            r"(?:Balance Drawdown Relative|Equity Drawdown Relative|相对结余亏损|相对净值亏损)[^<]*</t[dh]>\s*<t[dh][^>]*>\s*<b>?([0-9][0-9\s,.]*)\s*%",
        ),
    )
    if rel_dd is not None:
        out["maxDrawdownPct"] = rel_dd
        if net is not None and rel_dd > 1e-6 and deposit > 0.0:
            return_pct = (net / deposit) * 100.0
            out["oosCalmar"] = round(return_pct / rel_dd, 4)
    return out


def aggregate_wfa_fold_metrics(
    fold_metrics: list[dict[str, float | int]],
    deposit: float = 10000.0,
) -> dict[str, float | int]:
    """Aggregate per-fold MT5 HTML report KPIs into WFA OOS metrics without overwriting earlier folds."""
    valid = [m for m in fold_metrics if m]
    if not valid:
        return {}
    total_trades = sum(int(m.get("oosTrades", 0)) for m in valid)
    total_net = sum(float(m.get("netProfit", 0.0)) for m in valid)
    profitable_folds = sum(
        1
        for m in valid
        if float(m.get("netProfit", m.get("oosExpectancy", 0.0))) > 0.0
    )
    has_gross = all(("grossProfit" in m and "grossLoss" in m) for m in valid)
    if has_gross:
        total_gp = sum(max(0.0, float(m.get("grossProfit", 0.0))) for m in valid)
        total_gl = sum(abs(float(m.get("grossLoss", 0.0))) for m in valid)
        if total_gl > 1e-9:
            weighted_pf = total_gp / total_gl
        else:
            weighted_pf = 9.99 if total_gp > 0.0 else 0.0
    elif total_trades > 0:
        weighted_pf = sum(float(m.get("oosPf", 0.0)) * int(m.get("oosTrades", 0)) for m in valid) / total_trades
    else:
        weighted_pf = sum(float(m.get("oosPf", 0.0)) for m in valid) / len(valid)

    if total_trades > 0:
        weighted_exp = sum(float(m.get("oosExpectancy", 0.0)) * int(m.get("oosTrades", 0)) for m in valid) / total_trades
    else:
        weighted_exp = sum(float(m.get("oosExpectancy", 0.0)) for m in valid) / len(valid)
    max_dd_pct = max(float(m.get("maxDrawdownPct", 0.0)) for m in valid)
    calmar = round(((total_net / deposit) * 100.0) / max_dd_pct, 4) if (deposit > 0.0 and max_dd_pct > 1e-6) else 0.0
    return {
        "oosTrades": total_trades,
        "netProfit": round(total_net, 2),
        "oosExpectancy": round(weighted_exp, 4),
        "oosPf": round(weighted_pf, 4),
        "maxDrawdownPct": round(max_dd_pct, 4),
        "oosCalmar": calmar,
        "wfaProfitableFoldRatio": round(profitable_folds / len(valid), 4),
    }


def verify_causal_prefix_invariance(
    full_csv_path: Path,
    truncated_csv_path: Path,
    cutoff_utc_ms: int,
    *,
    abs_tol: float = 1e-6,
) -> tuple[bool, str]:
    """Verify every signal emitted at t <= cutoff_utc_ms is identical between full-window and truncated-window runs."""
    import csv
    import math

    if not full_csv_path.is_file() or not truncated_csv_path.is_file():
        return True, "Causal check skipped (snapshot CSV unavailable)"

    def _load_prefix(path: Path) -> dict[str, dict[str, str]]:
        out: dict[str, dict[str, str]] = {}
        with path.open("r", encoding="utf-8", errors="replace", newline="") as f:
            for row in csv.DictReader(f):
                try:
                    ts = int(float(row.get("open_time_utc_ms") or 0))
                except ValueError:
                    continue
                if ts <= cutoff_utc_ms:
                    uid = str(row.get("signal_uid") or f"ts:{ts}:{row.get('direction', '')}")
                    out[uid] = row
        return out

    full_map = _load_prefix(full_csv_path)
    trunc_map = _load_prefix(truncated_csv_path)
    if set(full_map.keys()) != set(trunc_map.keys()):
        missing = sorted(set(full_map.keys()) ^ set(trunc_map.keys()))[:3]
        return False, f"Causal leakage: prefix signal set diverged at t <= {cutoff_utc_ms} (diff={missing})"

    for uid in sorted(full_map.keys()):
        a, b = full_map[uid], trunc_map[uid]
        for key in ("signal_action", "direction", "session_bucket"):
            if (a.get(key) or "").strip() != (b.get(key) or "").strip():
                return False, f"Causal leakage on {uid}.{key}: '{a.get(key)}' != '{b.get(key)}'"
        for key in ("atr_pct_rank_60m", "move_5s_atr_ratio", "spread_atr_ratio", "dist_ema20_atr"):
            ra, rb = (a.get(key) or "").strip(), (b.get(key) or "").strip()
            if not ra and not rb:
                continue
            try:
                fa, fb = float(ra), float(rb)
                if not (math.isfinite(fa) and math.isfinite(fb)) or abs(fa - fb) > abs_tol:
                    return False, f"Causal numeric drift on {uid}.{key}: {fa} != {fb}"
            except ValueError:
                if ra != rb:
                    return False, f"Causal value drift on {uid}.{key}: {ra} != {rb}"
    return True, f"Causal prefix verified ({len(full_map)} signals invariant at t <= {cutoff_utc_ms})"


def parse_snapshot_csv_returns(csv_path: Path) -> list[float]:
    """Extract finite r_multiple returns for EXECUTED deals from Feature Snapshot CSV."""
    import csv
    import math

    if not csv_path.is_file():
        return []
    returns: list[float] = []
    with csv_path.open("r", encoding="utf-8", errors="replace", newline="") as f:
        reader = csv.DictReader(f)
        for row in reader:
            action = str(row.get("signal_action") or "EXECUTED").strip().upper()
            if action and action != "EXECUTED":
                continue
            raw_r = row.get("r_multiple")
            if raw_r is None or str(raw_r).strip() == "":
                continue
            try:
                val = float(raw_r)
            except ValueError:
                continue
            if math.isfinite(val):
                returns.append(val)
    return returns


def _parse_set_key_values(set_content: str) -> tuple[list[str], dict[str, tuple[int, str]]]:
    lines = set_content.splitlines()
    index: dict[str, tuple[int, str]] = {}
    for i, raw in enumerate(lines):
        stripped = raw.strip()
        if not stripped or stripped.startswith(";") or "=" not in stripped:
            continue
        k, v = stripped.split("=", 1)
        key = k.strip()
        if key:
            index[key] = (i, v.strip())
    return lines, index


def _replace_set_param(set_content: str, key: str, new_value: float, *, is_int: bool = False) -> str:
    lines, index = _parse_set_key_values(set_content)
    formatted = str(round(new_value)) if is_int else (f"{new_value:.6f}".rstrip("0").rstrip(".") or "0")
    if key in index:
        idx, old_raw = index[key]
        if "||" in old_raw:
            parts = old_raw.split("||")
            parts[0] = formatted
            lines[idx] = f"{key}={'||'.join(parts)}"
        else:
            lines[idx] = f"{key}={formatted}"
    else:
        lines.append(f"{key}={formatted}")
    return "\n".join(lines) + "\n"


def build_plateau_neighbor_sets(
    set_content: str,
    mutated_param_keys: Iterable[str],
    param_bounds: dict | None = None,
    perturb_ratio: float = 0.10,
    max_params: int = 3,
) -> list[tuple[str, str]]:
    """Build ±perturb_ratio neighbor .set variants for at most max_params mutated keys (2..6 neighbors)."""
    _, index = _parse_set_key_values(set_content)
    bounds = param_bounds or {}
    keys = [k.strip() for k in mutated_param_keys if k and k.strip()][: max(1, min(3, max_params))]
    if not keys:
        keys = [k for k in sorted(bounds.keys()) if k in index][: max(1, min(3, max_params))]

    neighbors: list[tuple[str, str]] = []
    ratio = max(0.01, min(0.50, float(perturb_ratio)))
    for key in keys:
        raw_val = index[key][1].split("||", 1)[0].strip() if key in index else None
        if raw_val is None:
            continue
        try:
            center = float(raw_val)
        except ValueError:
            continue
        b = bounds.get(key) if isinstance(bounds.get(key), dict) else {}
        lo = float(b["min"]) if "min" in b else None
        hi = float(b["max"]) if "max" in b else None
        is_int = bool(b.get("integer", False))
        delta = abs(center) * ratio if abs(center) > 1e-9 else (
            ((hi - lo) * ratio) if (lo is not None and hi is not None and hi > lo) else ratio
        )
        for sign, tag in ((-1.0, "minus"), (1.0, "plus")):
            candidate = center + sign * delta
            if lo is not None:
                candidate = max(lo, candidate)
            if hi is not None:
                candidate = min(hi, candidate)
            neighbors.append((f"{key}_{tag}", _replace_set_param(set_content, key, candidate, is_int=is_int)))
    return neighbors


def build_slot_plateau_neighbors(
    slot_source: str,
    perturb_ratio: float = 0.10,
    max_thresholds: int = 3,
) -> list[tuple[str, str]]:
    """Build ±perturb_ratio neighbor .mqh slot sources for L2/L3 threshold plateau testing."""
    import re

    if not slot_source or not slot_source.strip():
        return []
    pattern = re.compile(
        r"(\b(?:f\.[a-zA-Z_]\w*|unrealized_r|hold_duration_sec)\s*(?:<=|>=|<|>)\s*)(-?\d+(?:\.\d+)?)"
    )
    matches = list(pattern.finditer(slot_source))
    if not matches:
        return []

    ratio = max(0.01, min(0.50, float(perturb_ratio)))
    neighbors: list[tuple[str, str]] = []
    for idx, m in enumerate(matches[: max(1, min(3, max_thresholds))], start=1):
        prefix = m.group(1)
        raw_num = m.group(2)
        try:
            center = float(raw_num)
        except ValueError:
            continue
        delta = abs(center) * ratio if abs(center) > 1e-9 else ratio
        is_int_like = "." not in raw_num and abs(center) >= 10.0
        for sign, tag in ((-1.0, "minus"), (1.0, "plus")):
            cand = center + sign * delta
            fmt = str(round(cand)) if is_int_like else (f"{cand:.6g}")
            mutated = slot_source[: m.start()] + prefix + fmt + slot_source[m.end() :]
            neighbors.append((f"slot_thr{idx}_{tag}", mutated))
    return neighbors


def extract_expert_parameters_filename(ini_text: str, fallback: str) -> str:
    """Parse ExpertParameters=<filename> from MT5 Tester INI text so neighbor sets write to exact INI target."""
    for raw in (ini_text or "").splitlines():
        line = raw.strip()
        if line.lower().startswith("expertparameters="):
            val = line.split("=", 1)[1].strip()
            if val:
                return val
    return fallback


def execute_alpha_rsi_funnel(
    *,
    tester_dir: Path,
    live_dirs: Iterable[Path],
    ea_root: Path,
    core_rel_paths: Iterable[str],
    expert_rel_path: str,
    symbol: str,
    period: str,
    train_start_utc_ms: int,
    valid_end_utc_ms: int,
    wfa_folds: int,
    embargo_sec: int,
    set_content: str,
    set_filename: str,
    report_prefix: str,
    run_tester_fn,
    deposit: float = 10000.0,
    min_oos_trades: int = 100,
    base_execution_mode_ms: int = 50,
    slippage_stress_multiplier: float = 1.5,
    plateau_perturb_ratio: float = 0.10,
    mutated_param_keys: Iterable[str] = (),
    param_bounds: dict | None = None,
    require_live_dir_guards: bool = False,
    skip_plateau: bool = False,
    plateau_floor_fitness: float | None = None,
    slot_rel_path: str = "",
    slot_source: str = "",
    compile_slot_fn=None,
    run_causal_check: bool = False,
    train_end_utc_ms: int | None = None,
    valid_start_utc_ms: int | None = None,
) -> dict:
    """Execute isolated 3-stage MT5 Model=4 funnel:
    Stage A: IS + OOS WFA (with fast early-exit on insufficient trades or non-positive OOS expectancy)
    Stage B: Slippage/execution stress test (multiplier * base latency + stress spread/slippage)
    Stage C: ±plateau_perturb_ratio neighborhood plateau test across mutated_param_keys (<=3 params).
    """
    t_funnel_start = time.perf_counter()
    live_list = list(live_dirs)
    if require_live_dir_guards and not live_list:
        raise ValueError("Redline violation: liveDirs guard list must not be empty for isolated MT5 Tester runs")
    assert_portable_isolated(tester_dir, live_list)
    t_core = time.perf_counter()
    core_sha = compute_core_manifest_sha256(ea_root, core_rel_paths)
    core_check_ms = int(round((time.perf_counter() - t_core) * 1000))
    stage_timings_ms: dict[str, int] = {
        "coreCheckMs": core_check_ms,
        "isBacktestMs": 0,
        "oosBacktestMs": 0,
        "reportParseMs": 0,
        "stressBacktestMs": 0,
        "plateauBacktestMs": 0,
        "causalCheckMs": 0,
        "totalFunnelMs": 0,
    }
    folds = build_wfa_folds(
        train_start_utc_ms,
        valid_end_utc_ms,
        max(1, int(wfa_folds)),
        embargo_sec=max(0, int(embargo_sec)),
        align_to_mt5_day=True,
        train_end_utc_ms=train_end_utc_ms,
        valid_start_utc_ms=valid_start_utc_ms,
    )

    is_fold_metrics: list[dict[str, float | int]] = []
    oos_fold_metrics: list[dict[str, float | int]] = []
    oos_trade_returns: list[float] = []
    stage_report_hashes: dict[str, str] = {}
    last_report_path: Path | None = None
    last_snapshot_path: Path | None = None
    cached_is_windows: dict[tuple[int, int], tuple[str, dict[str, float | int] | None]] = {}

    # Stage A: IS + OOS WFA (deduplicate identical anchored IS windows to avoid redundant runs)
    for f in folds:
        is_window = (f.train_start_utc_ms, f.train_end_utc_ms)
        if is_window in cached_is_windows:
            cached_hash, cached_parsed_is = cached_is_windows[is_window]
            if cached_hash:
                stage_report_hashes[f"is_fold_{f.fold_index}"] = cached_hash
            if cached_parsed_is:
                is_fold_metrics.append(cached_parsed_is)
        else:
            is_report_name = f"{report_prefix}_is_fold{f.fold_index}"
            is_ini = render_tester_ini(
                expert_rel_path=expert_rel_path,
                symbol=symbol,
                period=period,
                from_utc_ms=f.train_start_utc_ms,
                to_utc_ms=f.train_end_utc_ms,
                set_filename=set_filename,
                report_name=is_report_name,
                deposit=int(deposit),
                execution_mode_ms=base_execution_mode_ms,
            )
            t_is = time.perf_counter()
            is_rep, _ = run_tester_fn(is_ini, set_content, is_report_name, f"IS_FOLD_{f.fold_index}")
            stage_timings_ms["isBacktestMs"] += int(round((time.perf_counter() - t_is) * 1000))
            is_hash = ""
            parsed_is_opt: dict[str, float | int] | None = None
            if is_rep and is_rep.is_file():
                t_parse = time.perf_counter()
                is_hash = sha256_file(is_rep)
                stage_report_hashes[f"is_fold_{f.fold_index}"] = is_hash
                parsed_is = parse_mt5_html_report_metrics(is_rep, deposit=deposit)
                stage_timings_ms["reportParseMs"] += int(round((time.perf_counter() - t_parse) * 1000))
                if parsed_is:
                    parsed_is_opt = parsed_is
                    is_fold_metrics.append(parsed_is)
            cached_is_windows[is_window] = (is_hash, parsed_is_opt)

        oos_report_name = f"{report_prefix}_oos_fold{f.fold_index}"
        oos_ini = render_tester_ini(
            expert_rel_path=expert_rel_path,
            symbol=symbol,
            period=period,
            from_utc_ms=f.valid_start_utc_ms,
            to_utc_ms=f.valid_end_utc_ms,
            set_filename=set_filename,
            report_name=oos_report_name,
            deposit=int(deposit),
            execution_mode_ms=base_execution_mode_ms,
        )
        t_oos = time.perf_counter()
        oos_rep, snap_csv = run_tester_fn(oos_ini, set_content, oos_report_name, f"OOS_FOLD_{f.fold_index}")
        stage_timings_ms["oosBacktestMs"] += int(round((time.perf_counter() - t_oos) * 1000))
        if oos_rep and oos_rep.is_file():
            last_report_path = oos_rep
            t_parse = time.perf_counter()
            stage_report_hashes[f"oos_fold_{f.fold_index}"] = sha256_file(oos_rep)
            parsed_oos = parse_mt5_html_report_metrics(oos_rep, deposit=deposit)
            stage_timings_ms["reportParseMs"] += int(round((time.perf_counter() - t_parse) * 1000))
            if parsed_oos:
                oos_fold_metrics.append(parsed_oos)
        if snap_csv and snap_csv.is_file():
            last_snapshot_path = snap_csv
            t_parse = time.perf_counter()
            oos_trade_returns.extend(parse_snapshot_csv_returns(snap_csv))
            stage_timings_ms["reportParseMs"] += int(round((time.perf_counter() - t_parse) * 1000))

    is_agg = aggregate_wfa_fold_metrics(is_fold_metrics, deposit=deposit)
    oos_agg = aggregate_wfa_fold_metrics(oos_fold_metrics, deposit=deposit)
    is_expectancy = float(is_agg.get("oosExpectancy", 0.0))
    oos_trades = int(oos_agg.get("oosTrades", 0))
    oos_expectancy = float(oos_agg.get("oosExpectancy", 0.0))
    oos_pf = float(oos_agg.get("oosPf", 0.0))
    oos_calmar = float(oos_agg.get("oosCalmar", 0.0))
    wfa_ratio = float(oos_agg.get("wfaProfitableFoldRatio", 0.0))

    result: dict = {
        "coreManifestSha256": core_sha,
        "wfaFoldCount": len(folds),
        "stageReached": "WFA_OOS",
        "earlyExited": False,
        "isExpectancy": round(is_expectancy, 4),
        "oosTrades": oos_trades,
        "oosExpectancy": round(oos_expectancy, 4),
        "oosPf": round(oos_pf, 4),
        "oosCalmar": round(oos_calmar, 4),
        "wfaProfitableFoldRatio": round(wfa_ratio, 4),
        "stressExpectancy": 0.0,
        "stressPf": 0.0,
        "centerFitness": 0.0,
        "plateauNeighborAvgFitness": 0.0,
        "plateauHasCliffLoss": False,
        "oosTradeReturns": oos_trade_returns,
        "stageReportHashes": stage_report_hashes,
        "stageTimingsMs": stage_timings_ms,
        "lastReportPath": last_report_path,
        "lastSnapshotPath": last_snapshot_path,
    }

    # Fast early exit before Stage B/C if Stage A already fails Gate 1 or non-positive OOS expectancy
    if oos_trades < max(1, int(min_oos_trades)) or oos_expectancy <= 0.0:
        result["earlyExited"] = True
        stage_timings_ms["totalFunnelMs"] = int(round((time.perf_counter() - t_funnel_start) * 1000))
        return result

    # Stage B: Slippage & latency stress test on full OOS span
    oos_span_start = folds[0].valid_start_utc_ms
    oos_span_end = folds[-1].valid_end_utc_ms
    stress_exec_ms = max(100, int(round(max(base_execution_mode_ms, 50) * max(1.0, float(slippage_stress_multiplier)))))
    stress_report_name = f"{report_prefix}_stress"
    stress_ini = render_tester_ini(
        expert_rel_path=expert_rel_path,
        symbol=symbol,
        period=period,
        from_utc_ms=oos_span_start,
        to_utc_ms=oos_span_end,
        set_filename=set_filename,
        report_name=stress_report_name,
        deposit=int(deposit),
        execution_mode_ms=stress_exec_ms,
    )
    stress_set = _replace_set_param(set_content, "AlphaStressSlippageMult", float(slippage_stress_multiplier))
    t_stress = time.perf_counter()
    stress_rep, _ = run_tester_fn(stress_ini, stress_set, stress_report_name, "STRESS")
    stage_timings_ms["stressBacktestMs"] += int(round((time.perf_counter() - t_stress) * 1000))
    result["stageReached"] = "STRESS"
    if stress_rep and stress_rep.is_file():
        last_report_path = stress_rep
        t_parse = time.perf_counter()
        stage_report_hashes["stress"] = sha256_file(stress_rep)
        parsed_stress = parse_mt5_html_report_metrics(stress_rep, deposit=deposit)
        stage_timings_ms["reportParseMs"] += int(round((time.perf_counter() - t_parse) * 1000))
        result["stressExpectancy"] = round(float(parsed_stress.get("oosExpectancy", 0.0)), 4)
        result["stressPf"] = round(float(parsed_stress.get("oosPf", 0.0)), 4)

    # Stage C: ±plateau_perturb_ratio neighborhood plateau test across mutated_param_keys
    center_fitness = round(max(0.0, oos_calmar) * min(max(0.0, oos_pf), 3.0) * max(0.0, wfa_ratio), 6)
    result["centerFitness"] = center_fitness
    below_top_k_floor = (
        plateau_floor_fitness is not None
        and float(plateau_floor_fitness) > 0.0
        and center_fitness < float(plateau_floor_fitness)
    )
    if skip_plateau or below_top_k_floor:
        result["plateauSkipped"] = True
        result["lastReportPath"] = last_report_path
        result["lastSnapshotPath"] = last_snapshot_path
        stage_timings_ms["totalFunnelMs"] = int(round((time.perf_counter() - t_funnel_start) * 1000))
        return result

    t_plateau = time.perf_counter()

    neighbors = build_plateau_neighbor_sets(
        set_content,
        mutated_param_keys=mutated_param_keys,
        param_bounds=param_bounds,
        perturb_ratio=plateau_perturb_ratio,
    )
    neighbor_fitnesses: list[float] = []
    has_cliff_loss = False

    if slot_rel_path and slot_source and compile_slot_fn is not None:
        slot_neighbors = build_slot_plateau_neighbors(
            slot_source,
            perturb_ratio=plateau_perturb_ratio,
        )
        try:
            for label, n_slot_src in slot_neighbors:
                if not compile_slot_fn(n_slot_src):
                    has_cliff_loss = True
                    continue
                n_rep_name = f"{report_prefix}_plateau_{label}"
                n_ini = render_tester_ini(
                    expert_rel_path=expert_rel_path,
                    symbol=symbol,
                    period=period,
                    from_utc_ms=oos_span_start,
                    to_utc_ms=oos_span_end,
                    set_filename=set_filename,
                    report_name=n_rep_name,
                    deposit=int(deposit),
                    execution_mode_ms=base_execution_mode_ms,
                )
                n_rep, _ = run_tester_fn(n_ini, set_content, n_rep_name, f"PLATEAU_{label}")
                if n_rep and n_rep.is_file():
                    stage_report_hashes[f"plateau_{label}"] = sha256_file(n_rep)
                    parsed_n = parse_mt5_html_report_metrics(n_rep, deposit=deposit)
                    n_exp = float(parsed_n.get("oosExpectancy", 0.0))
                    n_pf = float(parsed_n.get("oosPf", 0.0))
                    n_calmar = float(parsed_n.get("oosCalmar", 0.0))
                    if n_exp <= 0.0 or n_pf < 1.0:
                        has_cliff_loss = True
                    neighbor_fitnesses.append(max(0.0, n_calmar) * min(max(0.0, n_pf), 3.0) * max(0.0, wfa_ratio))
        finally:
            compile_slot_fn(slot_source)
    else:
        for label, n_set in neighbors:
            n_rep_name = f"{report_prefix}_plateau_{label}"
            n_ini = render_tester_ini(
                expert_rel_path=expert_rel_path,
                symbol=symbol,
                period=period,
                from_utc_ms=oos_span_start,
                to_utc_ms=oos_span_end,
                set_filename=f"n_{label}_{set_filename}",
                report_name=n_rep_name,
                deposit=int(deposit),
                execution_mode_ms=base_execution_mode_ms,
            )
            n_rep, _ = run_tester_fn(n_ini, n_set, n_rep_name, f"PLATEAU_{label}")
            if n_rep and n_rep.is_file():
                stage_report_hashes[f"plateau_{label}"] = sha256_file(n_rep)
                parsed_n = parse_mt5_html_report_metrics(n_rep, deposit=deposit)
                n_exp = float(parsed_n.get("oosExpectancy", 0.0))
                n_pf = float(parsed_n.get("oosPf", 0.0))
                n_calmar = float(parsed_n.get("oosCalmar", 0.0))
                if n_exp <= 0.0 or n_pf < 1.0:
                    has_cliff_loss = True
                neighbor_fitnesses.append(max(0.0, n_calmar) * min(max(0.0, n_pf), 3.0) * max(0.0, wfa_ratio))

    stage_timings_ms["plateauBacktestMs"] = int(round((time.perf_counter() - t_plateau) * 1000))
    result["stageReached"] = "PLATEAU"
    result["centerFitness"] = center_fitness
    result["plateauNeighborAvgFitness"] = (
        round(sum(neighbor_fitnesses) / len(neighbor_fitnesses), 6) if neighbor_fitnesses else 0.0
    )
    result["plateauHasCliffLoss"] = has_cliff_loss
    result["lastReportPath"] = last_report_path
    result["lastSnapshotPath"] = last_snapshot_path

    # Optional Stage D: Dynamic causal prefix invariance check for L2/L3 slot code
    if run_causal_check and last_snapshot_path is not None and last_snapshot_path.is_file():
        t_causal = time.perf_counter()
        cutoff_ms = oos_span_start + int((oos_span_end - oos_span_start) * 0.70)
        if cutoff_ms > oos_span_start + _MS_PER_DAY:
            # Copy full snapshot before truncated re-run overwrites the shared CSV file
            full_copy = tester_dir / f"{report_prefix}_causal_full.csv"
            full_copy.write_bytes(last_snapshot_path.read_bytes())
            c_rep_name = f"{report_prefix}_causal_trunc"
            c_ini = render_tester_ini(
                expert_rel_path=expert_rel_path,
                symbol=symbol,
                period=period,
                from_utc_ms=oos_span_start,
                to_utc_ms=cutoff_ms,
                set_filename=set_filename,
                report_name=c_rep_name,
                deposit=int(deposit),
                execution_mode_ms=base_execution_mode_ms,
            )
            _, trunc_snap = run_tester_fn(c_ini, set_content, c_rep_name, "CAUSAL_PREFIX")
            if trunc_snap and trunc_snap.is_file():
                c_ok, c_msg = verify_causal_prefix_invariance(full_copy, trunc_snap, cutoff_ms)
                result["causalCheckPassed"] = c_ok
                result["causalCheckDetail"] = c_msg
                # Restore full snapshot bytes so subsequent receipt upload keeps full OOS CSV
                last_snapshot_path.write_bytes(full_copy.read_bytes())
        stage_timings_ms["causalCheckMs"] = int(round((time.perf_counter() - t_causal) * 1000))

    stage_timings_ms["totalFunnelMs"] = int(round((time.perf_counter() - t_funnel_start) * 1000))
    return result


if __name__ == "__main__":
    import argparse

    parser = argparse.ArgumentParser(description="α-Rsi MT5 Headless Harness helper CLI")
    parser.add_argument(
        "--print-core-sha",
        action="store_true",
        help="Compute and print the canonical 64-char SHA-256 manifest digest for Core/ files",
    )
    parser.add_argument(
        "--ea-root",
        type=str,
        default=".",
        help="Path to the EA root directory containing Core/ and Slots/",
    )
    parser.add_argument(
        "--core-files",
        type=str,
        default="Core/FeatureExtractor.mqh,Core/FeatureSnapshotLogger.mqh",
        help="Comma-separated POSIX relative paths under Core/",
    )
    args = parser.parse_args()
    if args.print_core_sha:
        files = [f.strip() for f in args.core_files.split(",") if f.strip()]
        print(compute_core_manifest_sha256(Path(args.ea_root), files))
