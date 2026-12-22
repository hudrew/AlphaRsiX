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


def build_wfa_folds(
    train_start_utc_ms: int,
    valid_end_utc_ms: int,
    folds: int,
    embargo_sec: int = 3600,
) -> list[WfaFoldWindow]:
    """Split [train_start, valid_end] into rolling WFA folds with mandatory Purge/Embargo gap."""
    if folds < 1:
        raise ValueError("folds must be >= 1")
    if embargo_sec < 0:
        raise ValueError("embargo_sec must be >= 0")
    total_span = valid_end_utc_ms - train_start_utc_ms
    embargo_ms = embargo_sec * 1000
    if total_span <= embargo_ms * (folds + 1):
        raise ValueError("Time range too narrow for requested WFA folds and embargo_sec")

    step = total_span // (folds + 1)
    windows: list[WfaFoldWindow] = []
    for i in range(folds):
        t_start = train_start_utc_ms
        t_end = train_start_utc_ms + step * (i + 1)
        v_start = t_end + embargo_ms
        v_end = valid_end_utc_ms if i == folds - 1 else (train_start_utc_ms + step * (i + 2))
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
