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


def _safe_finite(val: Any, default: float = 0.0) -> float:
    try:
        f = float(val)
        return f if math.isfinite(f) else default
    except (TypeError, ValueError):
        return default


def _effective_trial_objective(trial: dict[str, Any]) -> float | None:
    """Continuous rejection-aware objective:
    - PASSED trials use un-deflated raw_fitness_score when available (else fitness_score).
    - REJECTED_GATES trials with OOS metrics get a continuous progress score in [-0.95, -0.01].
    - Hard failures (compile/guardrail/causal leakage) return -1.0.
    """
    verdict = str(trial.get("final_verdict") or "").upper()
    reject_code = str(trial.get("reject_code") or "").upper()
    if verdict in ("FAILED_COMPILE", "REJECTED_GUARDRAIL") or reject_code == "CAUSAL_LEAKAGE_DETECTED":
        return -1.0
    if verdict == "REJECTED_GATES":
        raw_oos = trial.get("oos_metrics")
        oos_m: dict[str, Any] = raw_oos if isinstance(raw_oos, dict) else {}
        has_pf = isinstance(oos_m.get("pf"), (int, float)) and not isinstance(oos_m.get("pf"), bool) and math.isfinite(float(oos_m["pf"]))
        has_calmar = isinstance(oos_m.get("calmar"), (int, float)) and not isinstance(oos_m.get("calmar"), bool) and math.isfinite(float(oos_m["calmar"]))
        has_wfa = isinstance(oos_m.get("wfa_profitable_fold_ratio"), (int, float)) and not isinstance(oos_m.get("wfa_profitable_fold_ratio"), bool) and math.isfinite(float(oos_m["wfa_profitable_fold_ratio"]))
        if has_pf or has_calmar or has_wfa:
            oos_pf = float(oos_m["pf"]) if has_pf else 1.0
            oos_calmar = float(oos_m["calmar"]) if has_calmar else 0.0
            wfa_ratio = float(oos_m["wfa_profitable_fold_ratio"]) if has_wfa else 0.5
            raw_signal = 0.45 * (oos_pf - 1.0) + 0.25 * oos_calmar + 0.50 * (wfa_ratio - 0.50)
            base_neg = -0.41 + 0.39 * math.tanh(raw_signal)
            if reject_code in ("GATE_PLATEAU", "GATE_STRESS_COST", "GATE_CORRELATION"):
                penalty = 0.10
            elif reject_code in (
                "GATE_MIN_TRADES",
                "GATE_WFA_DECAY",
                "GATE_TRIMMED_EXPECTANCY",
                "GATE_NO_BASELINE_IMPROVEMENT",
            ):
                penalty = 0.05
            elif reject_code == "GATE_PLATEAU_SKIPPED":
                penalty = 0.02
            else:
                penalty = 0.0
            return round(max(-0.95, min(-0.01, base_neg - penalty)), 6)
        if reject_code in ("GATE_PLATEAU", "GATE_STRESS_COST", "GATE_CORRELATION"):
            return -0.25
        if reject_code in ("GATE_MIN_TRADES", "GATE_WFA_DECAY", "GATE_TRIMMED_EXPECTANCY"):
            return -0.15
        return -0.10
    raw_gv = trial.get("gates_verdict")
    if isinstance(raw_gv, dict):
        rf = raw_gv.get("raw_fitness_score")
        if isinstance(rf, (int, float)) and not isinstance(rf, bool) and math.isfinite(float(rf)) and float(rf) > 0.0:
            return float(rf)
    score = trial.get("fitness_score")
    if isinstance(score, (int, float)) and not isinstance(score, bool) and math.isfinite(float(score)):
        return float(score)
    return None


def _trial_objectives_3d(trial: dict[str, Any]) -> tuple[float, float, float]:
    fit = _safe_finite(trial.get("fitness_score"), 0.0)
    raw_oos = trial.get("oos_metrics")
    raw_stress = trial.get("stress_metrics")
    oos_m: dict[str, Any] = raw_oos if isinstance(raw_oos, dict) else {}
    stress_m: dict[str, Any] = raw_stress if isinstance(raw_stress, dict) else {}
    wfa_raw = oos_m.get("wfa_profitable_fold_ratio")
    if wfa_raw is None:
        wfa_raw = trial.get("wfa_profitable_fold_ratio")
    spf_raw = stress_m.get("pf")
    if spf_raw is None:
        spf_raw = trial.get("stress_pf")
    wfa = _safe_finite(wfa_raw, 0.0)
    spf = _safe_finite(spf_raw, 0.0)
    return (fit, wfa, spf)


def compute_pareto_front_indices(trials: list[dict[str, Any]]) -> list[int]:
    """Return indices of non-dominated PASSED trials across (fitness, wfa_fold_ratio, stress_pf)."""
    candidates: list[tuple[int, tuple[float, float, float]]] = []
    for idx, t in enumerate(trials):
        verdict = str(t.get("final_verdict") or "").upper()
        fit = t.get("fitness_score")
        if verdict == "PASSED" and isinstance(fit, (int, float)) and math.isfinite(float(fit)) and float(fit) > 0.0:
            candidates.append((idx, _trial_objectives_3d(t)))
    if not candidates:
        return []

    front: list[int] = []
    for i_idx, obj_i in candidates:
        dominated = False
        for j_idx, obj_j in candidates:
            if i_idx == j_idx:
                continue
            if (
                obj_j[0] >= obj_i[0]
                and obj_j[1] >= obj_i[1]
                and obj_j[2] >= obj_i[2]
                and (obj_j[0] > obj_i[0] or obj_j[1] > obj_i[1] or obj_j[2] > obj_i[2])
            ):
                dominated = True
                break
        if not dominated:
            front.append(i_idx)
    front.sort(key=lambda idx: _safe_finite(trials[idx].get("fitness_score"), 0.0), reverse=True)
    return front


def _select_sensitive_keys(
    candidate_keys: list[str],
    past_trials: list[dict[str, Any]],
    max_k: int,
    rng: random.Random,
) -> list[str]:
    """Sensitivity-guided ε-greedy coordinate selection: 75% high-impact params, 25% under-explored params."""
    if len(candidate_keys) <= max_k:
        return list(candidate_keys)
    parsed_trials: list[tuple[float, dict[str, Any]]] = []
    for t in past_trials:
        obj = _effective_trial_objective(t)
        if obj is None:
            continue
        params = _extract_trial_params(t)
        if params:
            parsed_trials.append((obj, params))

    scores: list[tuple[float, int, str]] = []
    for k in candidate_keys:
        xs: list[float] = []
        ys: list[float] = []
        for obj, params in parsed_trials:
            if k not in params:
                continue
            try:
                xv = float(params[k])
            except (TypeError, ValueError):
                continue
            if math.isfinite(xv):
                xs.append(xv)
                ys.append(obj)
        n = len(xs)
        if n < 3:
            # Give unexplored keys a slight exploration bonus so every parameter gets probed
            scores.append((0.15, n, k))
            continue
        mx = sum(xs) / n
        my = sum(ys) / n
        cov = sum((x - mx) * (y - my) for x, y in zip(xs, ys))
        vx = sum((x - mx) ** 2 for x in xs)
        vy = sum((y - my) ** 2 for y in ys)
        corr = abs(cov / math.sqrt(vx * vy)) if vx > 1e-12 and vy > 1e-12 else 0.0
        scores.append((corr, n, k))

    # 25% pure exploration on least-sampled coordinates; 75% top sensitivity
    if rng.random() < 0.25:
        scores.sort(key=lambda it: (it[1], rng.random()))
    else:
        scores.sort(key=lambda it: (-it[0], it[1], it[2]))
    return [k for _, _, k in scores[:max_k]]


def suggest_l1_params_with_engine(
    param_bounds: dict[str, Any],
    past_trials: list[dict[str, Any]],
    max_mutated_params: int = 3,
    seed: int = 42,
) -> tuple[dict[str, float], str]:
    """Bounded L1 parameter suggestion using rejection-aware Optuna TPE + sensitivity coordinate selection."""
    if not param_bounds:
        return {}, "empty"

    keys = sorted(param_bounds.keys())
    max_k = max(1, min(max_mutated_params, len(keys)))
    rng = random.Random(seed + len(past_trials) * 31)

    try:
        import optuna  # type: ignore[import-not-found]

        optuna.logging.set_verbosity(optuna.logging.WARNING)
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

        n_startup = min(6, max(3, len(distributions) * 2)) if distributions else 5
        sampler = optuna.samplers.TPESampler(seed=seed, n_startup_trials=n_startup)
        study = optuna.create_study(direction="maximize", sampler=sampler)

        if distributions:
            for t in past_trials:
                obj = _effective_trial_objective(t)
                raw_params = _extract_trial_params(t)
                if obj is None or not raw_params:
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
                        value=obj,
                    )
                    study.add_trial(frozen)

            trial = study.ask(distributions)
            chosen = _select_sensitive_keys(sorted(distributions.keys()), past_trials, min(max_k, len(distributions)), rng)
            return {k: round(float(trial.params[k]), 6) for k in chosen}, "optuna-tpe"
    except ImportError:
        logger.debug("optuna is not installed; using deterministic Pareto + repulsion fallback.")
    except (RuntimeError, ValueError, TypeError) as exc:
        logger.warning("Optuna TPE suggestion failed (%s); falling back to deterministic search.", exc)

    chosen = _select_sensitive_keys(keys, past_trials, max_k, rng)

    pareto_indices = compute_pareto_front_indices(past_trials)
    best_trial: dict[str, Any] | None = None
    if pareto_indices:
        best_trial = past_trials[pareto_indices[len(past_trials) % len(pareto_indices)]]
    else:
        best_score = -0.95
        for t in past_trials:
            obj = _effective_trial_objective(t)
            if obj is not None and obj > best_score:
                best_score = obj
                best_trial = t

    failed_param_sets: list[dict[str, float]] = []
    for t in past_trials:
        obj = _effective_trial_objective(t)
        if obj is not None and obj < 0.0 and (best_trial is None or t is not best_trial):
            fp = _extract_trial_params(t)
            if fp:
                failed_param_sets.append({k: float(v) for k, v in fp.items() if isinstance(v, (int, float))})

    def _sample_one() -> dict[str, float]:
        cand: dict[str, float] = {}
        best_params = _extract_trial_params(best_trial) if best_trial else {}
        for k in chosen:
            b = param_bounds.get(k, {})
            if not isinstance(b, dict):
                continue
            lo = float(b.get("min", 0.0))
            hi = float(b.get("max", 1.0))
            if hi <= lo:
                continue
            step = float(b["step"]) if b.get("step") else None
            if k in best_params:
                center = float(best_params[k])
                span = (hi - lo) * 0.15
                val = min(hi, max(lo, center + rng.uniform(-span, span)))
            else:
                val = rng.uniform(lo, hi)
            if step and step > 0:
                val = lo + round((val - lo) / step) * step
                val = min(hi, max(lo, val))
            cand[k] = round(val, 6)
        return cand

    def _min_norm_dist_to_failed(cand: dict[str, float]) -> float:
        if not failed_param_sets:
            return 1.0
        min_d = 1e9
        for fp in failed_param_sets:
            sq = 0.0
            cnt = 0
            for k, val in cand.items():
                if k in fp and isinstance(param_bounds.get(k), dict):
                    lo = float(param_bounds[k].get("min", 0.0))
                    hi = float(param_bounds[k].get("max", 1.0))
                    span = max(1e-9, hi - lo)
                    sq += ((val - fp[k]) / span) ** 2
                    cnt += 1
            if cnt > 0:
                min_d = min(min_d, math.sqrt(sq / cnt))
        return min_d

    # Repulsion sampling: generate up to 8 candidates and pick the one farthest from rejected trap zones
    best_cand = _sample_one()
    best_dist = _min_norm_dist_to_failed(best_cand)
    if failed_param_sets:
        for _ in range(7):
            c = _sample_one()
            d = _min_norm_dist_to_failed(c)
            if d > best_dist:
                best_dist = d
                best_cand = c
    return best_cand, "deterministic-local-fallback"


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
