from __future__ import annotations

import math
import random
from typing import Any

from alpharsix_rsi.domain.schemas import (
    FunnelDecideRequest,
    FunnelDecideResponse,
    HarnessPolicy,
    PlateauNeighborSet,
)


def _parse_set_lines(content: str) -> list[str]:
    return content.splitlines()


def _replace_set_values(base_content: str, updates: dict[str, str]) -> str:
    lines = _parse_set_lines(base_content)
    seen: set[str] = set()
    out: list[str] = []
    for line in lines:
        stripped = line.strip()
        if not stripped or stripped.startswith(";") or "=" not in line:
            out.append(line)
            continue
        key, rest = line.split("=", 1)
        k = key.strip()
        if k in updates:
            seen.add(k)
            if "||" in rest:
                parts = rest.split("||")
                parts[0] = updates[k]
                out.append(f"{k}={'||'.join(parts)}")
            else:
                out.append(f"{k}={updates[k]}")
        else:
            out.append(line)
    for k, v in updates.items():
        if k not in seen:
            out.append(f"{k}={v}")
    return "\n".join(out) + ("\n" if base_content.endswith("\n") else "")


def _format_param(val: float, step: float | None, is_int: bool) -> str:
    if is_int:
        return str(int(round(val)))
    if step and step > 0:
        snapped = round(val / step) * step
        decimals = max(0, min(6, -int(math.floor(math.log10(step))))) if step < 1 else 2
        return f"{snapped:.{decimals}f}"
    return f"{val:.4f}".rstrip("0").rstrip(".")


def generate_plateau_neighbors(
    base_set_content: str,
    mutated_params: dict[str, float],
    param_bounds: dict[str, Any],
    delta_ratio: float = 0.10,
    max_points: int = 6,
    seed: int = 42,
) -> list[PlateauNeighborSet]:
    """Generate 4-6 bounded ±delta_ratio neighbor .set files for Stage-3 plateau testing."""
    if not mutated_params:
        return []
    keys = sorted(mutated_params.keys())
    rng = random.Random(seed)
    neighbors: list[PlateauNeighborSet] = []

    # Always include symmetric +delta and -delta axis shifts first
    directions: list[tuple[str, dict[str, float]]] = [
        ("all_plus", {k: +delta_ratio for k in keys}),
        ("all_minus", {k: -delta_ratio for k in keys}),
    ]
    for k in keys:
        if len(directions) >= max_points:
            break
        directions.append((f"{k}_plus", {k: +delta_ratio}))
        if len(directions) < max_points:
            directions.append((f"{k}_minus", {k: -delta_ratio}))

    # Fill remaining slots up to max_points with deterministic Latin-Hypercube random signs
    idx = 0
    while len(directions) < min(max_points, max(4, len(keys) * 2)):
        idx += 1
        vec = {k: rng.choice([-delta_ratio, +delta_ratio]) for k in keys}
        directions.append((f"lhs_{idx}", vec))

    for label, shifts in directions[:max_points]:
        updates: dict[str, str] = {}
        numeric_updates: dict[str, float] = {k: float(v) for k, v in mutated_params.items()}
        for k, shift in shifts.items():
            center = float(mutated_params[k])
            bound = param_bounds.get(k, {}) if isinstance(param_bounds, dict) else {}
            lo = float(bound.get("min", center * 0.5))
            hi = float(bound.get("max", center * 1.5))
            step = float(bound["step"]) if "step" in bound and bound["step"] else None
            is_int = bool(bound.get("type") == "int" or (step is not None and abs(step - round(step)) < 1e-9 and step >= 1))
            raw = center * (1.0 + shift) if abs(center) > 1e-9 else (center + shift * (hi - lo))
            clamped = min(hi, max(lo, raw))
            fmt = _format_param(clamped, step, is_int)
            updates[k] = fmt
            numeric_updates[k] = float(fmt)
        neighbors.append(
            PlateauNeighborSet(
                label=label,
                param_values=numeric_updates,
                set_content=_replace_set_values(base_set_content, updates),
            )
        )
    return neighbors


def decide_funnel_action(req: FunnelDecideRequest) -> FunnelDecideResponse:
    policy = req.policy or HarnessPolicy()

    if req.stage == "STAGE1_SCREEN":
        if req.oos_trades < policy.min_oos_trades:
            return FunnelDecideResponse(
                stage="STAGE1_SCREEN",
                proceed=False,
                next_stage="REJECTED",
                reason=f"Stage 1 粗筛淘汰：OOS 成交笔数 {req.oos_trades} < {policy.min_oos_trades}",
                neighbor_sets=[],
            )
        if req.oos_expectancy <= 0.0:
            return FunnelDecideResponse(
                stage="STAGE1_SCREEN",
                proceed=False,
                next_stage="REJECTED",
                reason=f"Stage 1 粗筛淘汰：OOS 净期望 {req.oos_expectancy:.4f} <= 0",
                neighbor_sets=[],
            )
        return FunnelDecideResponse(
            stage="STAGE1_SCREEN",
            proceed=True,
            next_stage="STAGE2_WFA_STRESS",
            reason="Stage 1 粗筛通过，进入 Stage 2（WFA + 滑点压力回测）。",
            neighbor_sets=[],
        )

    # STAGE2_TO_STAGE3 decision: trigger Stage 3 plateau only if Top-K or beats best_fitness_score
    is_new_best = req.best_fitness_score is None or req.candidate_fitness >= req.best_fitness_score
    in_top_k = req.top_k_floor_fitness is not None and req.candidate_fitness >= req.top_k_floor_fitness
    if not (is_new_best or in_top_k):
        return FunnelDecideResponse(
            stage="STAGE2_WFA_STRESS",
            proceed=False,
            next_stage="SKIP_PLATEAU",
            reason=(
                f"候选 Fitness ({req.candidate_fitness:.4f}) 未刷新最佳 "
                f"({req.best_fitness_score or 0.0:.4f}) 且未进 Top-K，跳过 Stage 3 邻域回测。"
            ),
            neighbor_sets=[],
        )

    neighbors = generate_plateau_neighbors(
        base_set_content=req.candidate_set_content or "",
        mutated_params=req.mutated_params,
        param_bounds=req.param_bounds,
        delta_ratio=req.delta_ratio,
        max_points=req.max_neighbor_points,
        seed=req.seed,
    )
    return FunnelDecideResponse(
        stage="STAGE2_WFA_STRESS",
        proceed=True,
        next_stage="STAGE3_PLATEAU",
        reason=f"候选进入 Top-K/刷新最佳，已生成 {len(neighbors)} 组 ±{int(req.delta_ratio * 100)}% 参数高原邻域 .set 包。",
        neighbor_sets=neighbors,
    )
