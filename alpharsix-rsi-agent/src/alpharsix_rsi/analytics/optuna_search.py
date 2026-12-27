from __future__ import annotations

import logging
import math
import random
from typing import Any

logger = logging.getLogger(__name__)


def _extract_trial_params(trial: dict[str, Any]) -> dict[str, Any]:
    raw_params = trial.get("params")
    if isinstance(raw_params, dict) and raw_params:
        return raw_params
    diff_text = trial.get("mutation_diff_text")
    if not isinstance(diff_text, str) or not diff_text.strip():
        return {}
    parsed: dict[str, Any] = {}
    for line in diff_text.splitlines():
        s = line.strip()
        if s.startswith("+") and not s.startswith("+++") and "=" in s:
            k, v = s[1:].split("=", 1)
            key = k.strip()
            val_str = v.split("||", 1)[0].strip()
            if key and val_str:
                try:
                    parsed[key] = float(val_str)
                except ValueError:
                    continue
    return parsed


def suggest_l1_params_with_engine(
    param_bounds: dict[str, Any],
    past_trials: list[dict[str, Any]],
    max_mutated_params: int = 3,
    seed: int = 42,
) -> tuple[dict[str, float], str]:
    """Bounded L1 parameter suggestion using Optuna TPESampler when installed, with deterministic fallback."""
    if not param_bounds:
        return {}, "empty"

    keys = sorted(param_bounds.keys())
    max_k = max(1, min(max_mutated_params, len(keys)))

    try:
        import optuna  # type: ignore[import-not-found]

        optuna.logging.set_verbosity(optuna.logging.WARNING)
        sampler = optuna.samplers.TPESampler(seed=seed)
        study = optuna.create_study(direction="maximize", sampler=sampler)

        distributions: dict[str, Any] = {}
        for k in keys:
            b = param_bounds.get(k, {})
            if not isinstance(b, dict):
                continue
            lo = float(b.get("min", 0.0))
            hi = float(b.get("max", 1.0))
            if hi <= lo:
                continue
            is_int = bool(b.get("integer", False))
            step_val = float(b["step"]) if b.get("step") else None
            if is_int:
                distributions[k] = optuna.distributions.IntDistribution(
                    round(lo),
                    round(hi),
                    step=max(1, round(step_val)) if step_val and step_val >= 1 else 1,
                )
            else:
                distributions[k] = optuna.distributions.FloatDistribution(
                    lo, hi, step=step_val if step_val and step_val > 0 else None
                )

        if distributions:
            for t in past_trials:
                score = t.get("fitness_score")
                raw_params = _extract_trial_params(t)
                if not isinstance(score, (int, float)) or not math.isfinite(float(score)):
                    continue
                if not raw_params:
                    continue
                obs_params: dict[str, Any] = {}
                obs_dists: dict[str, Any] = {}
                for k, dist in distributions.items():
                    if k not in raw_params:
                        continue
                    try:
                        val = float(raw_params[k])
                    except (TypeError, ValueError):
                        continue
                    if isinstance(dist, optuna.distributions.IntDistribution):
                        iv = max(dist.low, min(dist.high, round(val)))
                        obs_params[k] = iv
                    else:
                        fv = max(dist.low, min(dist.high, val))
                        obs_params[k] = fv
                    obs_dists[k] = dist
                if obs_params:
                    frozen = optuna.trial.create_trial(
                        params=obs_params,
                        distributions=obs_dists,
                        value=float(score),
                    )
                    study.add_trial(frozen)

            trial = study.ask(distributions)
            rng = random.Random(seed + len(past_trials) * 31)
            chosen = rng.sample(sorted(distributions.keys()), k=min(max_k, len(distributions)))
            return {k: round(float(trial.params[k]), 6) for k in chosen}, "optuna-tpe"
    except ImportError:
        logger.debug("optuna is not installed; using deterministic local refinement fallback.")
    except (RuntimeError, ValueError, TypeError) as exc:
        logger.warning("Optuna TPE suggestion failed (%s); falling back to deterministic search.", exc)

    rng = random.Random(seed + len(past_trials) * 31)
    chosen = rng.sample(keys, k=max_k)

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
        if not isinstance(b, dict):
            continue
        lo = float(b.get("min", 0.0))
        hi = float(b.get("max", 1.0))
        if hi <= lo:
            continue
        step = float(b["step"]) if b.get("step") else None
        best_params = _extract_trial_params(best_trial) if best_trial else {}
        if k in best_params:
            center = float(best_params[k])
            span = (hi - lo) * 0.15
            val = min(hi, max(lo, center + rng.uniform(-span, span)))
        else:
            val = rng.uniform(lo, hi)
        if step and step > 0:
            val = lo + round((val - lo) / step) * step
            val = min(hi, max(lo, val))
        suggested[k] = round(val, 6)
    return suggested, "deterministic-local-fallback"


def suggest_l1_params(
    param_bounds: dict[str, Any],
    past_trials: list[dict[str, Any]],
    max_mutated_params: int = 3,
    seed: int = 42,
) -> dict[str, float]:
    """Backward-compatible wrapper returning bounded L1 parameter suggestions."""
    params, _ = suggest_l1_params_with_engine(
        param_bounds=param_bounds,
        past_trials=past_trials,
        max_mutated_params=max_mutated_params,
        seed=seed,
    )
    return params
