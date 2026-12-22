"""Dynamic causal perturbation self-check (Doc 19): assert t <= cutoff_utc_ms snapshots are invariant to t > cutoff perturbations."""
from __future__ import annotations

import math
from typing import Any

from alpharsix_rsi.domain.schemas import (
    CausalCheckRequest,
    CausalCheckResponse,
    CausalMismatch,
)

_IDENTITY_FIELDS = (
    "signal_action",
    "direction",
    "session_bucket",
    "regime_state",
)

_NUMERIC_FIELDS = (
    "atr_m1_pips",
    "atr_m5_pips",
    "atr_pct_rank_60m",
    "move_5s_atr_ratio",
    "move_30s_atr_ratio",
    "spread_atr_ratio",
    "spread_pips",
    "dist_ema20_atr",
    "tick_rate_zscore_30s",
)


def inject_future_perturbation(
    records: list[dict[str, Any]],
    cutoff_utc_ms: int,
    multiplier: float = 10.0,
) -> list[dict[str, Any]]:
    """Return a copy where records strictly after cutoff_utc_ms are perturbed with extreme values."""
    out: list[dict[str, Any]] = []
    for row in records:
        copied = dict(row)
        ts = int(copied.get("open_time_utc_ms", 0))
        if ts > cutoff_utc_ms:
            for field in _NUMERIC_FIELDS:
                val = copied.get(field)
                if isinstance(val, (int, float)) and math.isfinite(val):
                    copied[field] = val * multiplier + 100.0
        out.append(copied)
    return out


def _index_prefix(records: list[dict[str, Any]], cutoff_utc_ms: int) -> dict[str, dict[str, Any]]:
    indexed: dict[str, dict[str, Any]] = {}
    for row in records:
        ts = int(row.get("open_time_utc_ms", 0))
        if ts <= cutoff_utc_ms:
            uid = str(row.get("signal_uid") or f"ts:{ts}:{row.get('direction', '')}")
            indexed[uid] = row
    return indexed


def run_causal_perturbation_check(req: CausalCheckRequest) -> CausalCheckResponse:
    """Compare baseline vs. future-perturbed snapshots for all events at t <= cutoff_utc_ms."""
    base_map = _index_prefix(req.baseline_snapshots, req.cutoff_utc_ms)
    pert_map = _index_prefix(req.perturbed_snapshots, req.cutoff_utc_ms)
    mismatches: list[CausalMismatch] = []
    max_samples = max(1, req.max_mismatches)

    all_uids = sorted(set(base_map.keys()) | set(pert_map.keys()))
    for uid in all_uids:
        if len(mismatches) >= max_samples:
            break
        b_row = base_map.get(uid)
        p_row = pert_map.get(uid)
        if b_row is None or p_row is None:
            mismatches.append(
                CausalMismatch(
                    signal_uid=uid,
                    field="PRESENCE",
                    baseline_value="PRESENT" if b_row is not None else "MISSING",
                    perturbed_value="PRESENT" if p_row is not None else "MISSING",
                    detail="Signal presence changed at t <= cutoff after future perturbation.",
                )
            )
            continue

        for field in _IDENTITY_FIELDS:
            bv = b_row.get(field)
            pv = p_row.get(field)
            if bv != pv:
                mismatches.append(
                    CausalMismatch(
                        signal_uid=uid,
                        field=field,
                        baseline_value=str(bv),
                        perturbed_value=str(pv),
                        detail=f"Discrete field '{field}' drifted at t <= cutoff.",
                    )
                )
                break
        if len(mismatches) >= max_samples:
            break

        for field in _NUMERIC_FIELDS:
            bv = b_row.get(field)
            pv = p_row.get(field)
            if bv is None and pv is None:
                continue
            if bv is None or pv is None:
                mismatches.append(
                    CausalMismatch(
                        signal_uid=uid,
                        field=field,
                        baseline_value=str(bv),
                        perturbed_value=str(pv),
                        detail=f"Numeric field '{field}' nullability changed at t <= cutoff.",
                    )
                )
                break
            try:
                bf = float(bv)
                pf = float(pv)
            except (TypeError, ValueError):
                if str(bv) != str(pv):
                    mismatches.append(
                        CausalMismatch(
                            signal_uid=uid,
                            field=field,
                            baseline_value=str(bv),
                            perturbed_value=str(pv),
                            detail=f"Field '{field}' value changed at t <= cutoff.",
                        )
                    )
                    break
                continue
            if not (math.isfinite(bf) and math.isfinite(pf)) or abs(bf - pf) > req.abs_tol:
                mismatches.append(
                    CausalMismatch(
                        signal_uid=uid,
                        field=field,
                        baseline_value=f"{bf:.10g}",
                        perturbed_value=f"{pf:.10g}",
                        detail=f"Numeric drift {abs(bf - pf):.6g} exceeds tol {req.abs_tol}.",
                    )
                )
                break

    passed = len(mismatches) == 0
    first = mismatches[0] if mismatches else None
    return CausalCheckResponse(
        passed=passed,
        cutoff_utc_ms=req.cutoff_utc_ms,
        checked_count=len(base_map),
        reject_code=None if passed else "CAUSAL_LEAKAGE_DETECTED",
        first_mismatch_uid=first.signal_uid if first else None,
        first_mismatch_field=first.field if first else None,
        mismatches=mismatches,
    )
