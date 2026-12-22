"""Phase 2 α-Rsi MT5 Headless Harness helper (portable isolation, Model=4, Core SHA-256, WFA folds)."""
from __future__ import annotations

import hashlib
import os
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
    """Compute deterministic manifest SHA-256 across immutable Core/ files."""
    h = hashlib.sha256()
    for rel in sorted(str(p).replace("\\", "/") for p in core_rel_paths):
        full = (ea_root / rel).resolve()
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
) -> list[WfaFoldWindow]:
    """Split [train_start, valid_end] into rolling WFA folds with mandatory Purge/Embargo gap.

    When align_to_mt5_day=True, enforces strict UTC calendar-day separation between train_end
    and valid_start whenever embargo_sec > 0 so MT5 INI YYYY.MM.DD dates never overlap on the same day.
    """
    if folds < 1:
        raise ValueError("folds must be >= 1")
    if embargo_sec < 0:
        raise ValueError("embargo_sec must be >= 0")
    total_span = valid_end_utc_ms - train_start_utc_ms
    embargo_ms = embargo_sec * 1000
    effective_gap_ms = max(embargo_ms, _MS_PER_DAY) if (align_to_mt5_day and embargo_sec > 0) else embargo_ms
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
            r"(?:Total Trades|总交易(?:次数)?)[^<]*</t[dh]>\s*<t[dh][^>]*>\s*<b>?([0-9][0-9\s,]*)</b>?",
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
            r"(?:Expected Payoff|预期盈利)[^<]*</t[dh]>\s*<t[dh][^>]*>\s*<b>?(-?[0-9][0-9\s,.]*)</b>?",
        ),
    )
    if exp is not None:
        out["oosExpectancy"] = exp

    net = _extract_first_number(
        text,
        (
            r"(?:Total Net Profit|总净利润)[^<]*</t[dh]>\s*<t[dh][^>]*>\s*<b>?(-?[0-9][0-9\s,.]*)</b>?",
        ),
    )
    if net is not None:
        out["netProfit"] = net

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
    if total_trades > 0:
        weighted_exp = sum(float(m.get("oosExpectancy", 0.0)) * int(m.get("oosTrades", 0)) for m in valid) / total_trades
        weighted_pf = sum(float(m.get("oosPf", 0.0)) * int(m.get("oosTrades", 0)) for m in valid) / total_trades
    else:
        weighted_exp = sum(float(m.get("oosExpectancy", 0.0)) for m in valid) / len(valid)
        weighted_pf = sum(float(m.get("oosPf", 0.0)) for m in valid) / len(valid)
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
