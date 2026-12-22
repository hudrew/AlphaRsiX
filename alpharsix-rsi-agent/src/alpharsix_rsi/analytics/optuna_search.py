from __future__ import annotations

import math
import random
from typing import Any


def suggest_l1_params(
    param_bounds: dict[str, Any],
    past_trials: list[dict[str, Any]],
    max_mutated_params: int = 3,
    seed: int = 42,
) -> dict[str, float]:
    """Bounded L1 parameter suggestion using local-refinement around top trials or Sobol/random exploration."""
    if not param_bounds:
        return {}
    rng = random.Random(seed + len(past_trials) * 31)
    keys = sorted(param_bounds.keys())
    chosen = rng.sample(keys, k=min(max_mutated_params, len(keys)))

    best_trial = None
    best_score = -1e18
    for t in past_trials:
        score = t.get("fitness_score")
        if isinstance(score, (int, float)) and math.isfinite(float(score)) and float(score) > best_score:
            best_score = float(score)
            best_trial = t

    suggested: dict[str, float] = {}
    for k in chosen:
        b = param_bounds.get(k, {})
        lo = float(b.get("min", 0.0))
        hi = float(b.get("max", 1.0))
        step = float(b["step"]) if b.get("step") else None
        if best_trial and isinstance(best_trial.get("params"), dict) and k in best_trial["params"]:
            center = float(best_trial["params"][k])
            span = (hi - lo) * 0.15
            val = min(hi, max(lo, center + rng.uniform(-span, span)))
        else:
            val = rng.uniform(lo, hi)
        if step and step > 0:
            val = round(val / step) * step
            val = min(hi, max(lo, val))
        suggested[k] = round(val, 6)
    return suggested
