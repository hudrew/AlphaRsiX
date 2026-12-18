"""Fixed offline evaluation for DSL direction filters over native S30/S60 labels."""
from bisect import bisect_right
from collections import defaultdict
from dataclasses import dataclass
from datetime import date, timedelta
import math
from random import Random
from statistics import correlation, fmean

from alpharsix_research.evaluation.statistics_alpha import ranks
from alpharsix_research.factors.strategy_miner import compute_eratio, evaluate_top5_day_exclusion, replay_non_overlapping
from alpharsix_research.factors.evolution_input import CONTEXT, HORIZONS

DAY_MS = 86_400_000
COLUMNS = frozenset({
    'quote_imbalance_3s', 'quote_imbalance_10s', 'quote_imbalance_30s',
    'micro_delta_mid_30s_atr', 'micro_vol_pct', 'micro_tick_rate_z',
    'micro_er30s', 'spread_to_atr1m', 'absorption_ratio_10s', 'm5_direction',
    'h1_direction', 'micro_pullback_30s', 'vwap_dev_atr', *CONTEXT,
})
MIN_EVENTS = 30
MIN_BLOCKS = 5


def _sign(x):
    if x is None or type(x) not in (float, int) or not math.isfinite(x):
        return 0
    return (x > 0) - (x < 0)


def _eligible(rows, index):
    # Shared opportunity set: neither side should disappear because of stale labels.
    return [r for r in rows if r.get('warmup_ready') is True and r.get('execution_halt') is False
            and all((r['row_id'], h, d) in index for h in HORIZONS for d in (-1, 1))]


def _signals(rows, values, direction_mode, threshold):
    result = {}
    for r in rows:
        rid = r['row_id']
        x = values.get(rid)
        sign = _sign(x)
        if (sign and abs(x) > threshold and
                (direction_mode == 'BOTH' or direction_mode == ('LONG_ONLY' if sign > 0 else 'SHORT_ONLY'))):
            result[rid] = sign
    return result


def _baselines(rows):
    momentum, session = {}, {}
    for r in rows:
        rid = r['row_id']
        if move := _sign(r.get('micro_delta_mid_30s_atr')):
            momentum[rid] = move
        if r.get('session_code') in {'LONDON', 'OVERLAP', 'NY'} and (trend := _sign(r.get('m5_direction'))):
            session[rid] = trend
    return momentum, session


def _daily(trades, days):
    sums = dict.fromkeys(days, 0.0)
    for t in trades:
        day = t['entry_ms'] // DAY_MS
        sums[day] += t['stress_bps']
    return list(sums.values())


BONFERRONI_ALPHA = 0.05
_EXACT_BLOCK_CAP = 28
_MC_DRAW_CAP = 999_999
_PERMUTATION_SEED = 617


@dataclass(frozen=True)
class PermutationPlan:
    max_trials: int

    @property
    def draws(self):
        # Ten p-value steps at the corrected cutoff, rather than merely one.
        return min(_MC_DRAW_CAP, max(4095, 200 * self.max_trials - 1))

    def to_dict(self):
        return dict(method='paired_5day_sign_flip_v2', max_trials=self.max_trials,
                    exact_block_cap=_EXACT_BLOCK_CAP, mc_draws=self.draws, mc_seed=_PERMUTATION_SEED)


def _subset_sums(weights):
    sums = [0]
    for weight in weights:
        sums += [s + weight for s in sums]
    return sums


def _exact_tail(weights, deficit):
    # Start all positive. Flipping a subset loses twice its sum; ties count.
    mid = len(weights) // 2
    right = sorted(_subset_sums(weights[mid:]))
    return sum(bisect_right(right, deficit - v) for v in _subset_sums(weights[:mid]))


def _sampled_tail(weights, deficit, draws):
    # Lookup tables amortize the work for repeated sign draws.
    lookup = [_subset_sums(weights[i:i + 8]) for i in range(0, len(weights), 8)]
    rng = Random(_PERMUTATION_SEED)
    return sum(sum(table[b & (len(table) - 1)] for table, b in zip(lookup, rng.randbytes(len(lookup))))
               <= deficit for _ in range(draws))


def _paired_p(x, y, plan):
    # One-sided test conditional on symmetric 5-trading-day block noise.
    delta = [a - b for a, b in zip(x, y, strict=True)]
    blocks = [sum(delta[i:i + 5]) for i in range(0, len(delta) - 4, 5)]
    blocks = [b for b in blocks if b != 0]
    if len(blocks) < MIN_BLOCKS or not all(map(math.isfinite, blocks)):
        return None, None

    # Float block totals are dyadic. Use a common exact integer scale so summing
    # in a different order cannot misclassify ties in the permutation tail.
    ratios = [float(b).as_integer_ratio() for b in blocks]
    scale = max(d for _, d in ratios)
    signed = [n * (scale // d) for n, d in ratios]
    weights = [abs(v) for v in signed]
    deficit = sum(-v for v in signed if v < 0)
    if len(weights) <= _EXACT_BLOCK_CAP:
        size = 1 << len(weights)
        return _exact_tail(weights, deficit) / size, 1 / size

    draws = plan.draws
    floor = 1 / (draws + 1)
    if floor * plan.max_trials > BONFERRONI_ALPHA:
        return None, floor
    count = _sampled_tail(weights, deficit, draws)
    return (1 + count) / (1 + draws), floor


def _robust_neighbors(rows, index, values, direction_mode, threshold):
    if threshold <= 0:
        return None
    means = []
    for factor in (0.85, 1.15):
        signals = _signals(rows, values, direction_mode, threshold * factor)
        trades = replay_non_overlapping(rows, signals, index, HORIZONS[1])
        if not trades:
            return None
        means.append(fmean(t['stress_bps'] for t in trades))
    return min(means)


def _diff_per_opportunity(trades, baselines, n):
    absolute = sum(t['stress_bps'] for t in trades)
    return [(absolute - sum(t['stress_bps'] for t in base)) / n if n else None
            for base in baselines]


def _summary(rows, index, days, values, mode, threshold, plan):
    active = _eligible(rows, index)
    used = _signals(active, values, mode, threshold)
    trades = replay_non_overlapping(active, used, index, HORIZONS[1])
    base = [replay_non_overlapping(active, s, index, HORIZONS[1]) for s in _baselines(active)]
    daily = _daily(trades, days)
    deltas = _diff_per_opportunity(trades, base, len(active))
    comparisons = [_paired_p(daily, _daily(b, days), plan) for b in base] if plan and all(
        x is not None and x > 0 for x in deltas) else []
    ps, floors = zip(*comparisons) if comparisons else ((), ())
    p = max(ps) if ps and None not in ps else None
    floor = max(floors) if floors and None not in floors else None
    return dict(
        opportunities=len(active), trades=len(trades),
        normal_mean_bps=fmean(t['normal_bps'] for t in trades) if trades else None,
        stress_mean_bps=fmean(t['stress_bps'] for t in trades) if trades else None,
        delta_vs_momentum_bps=deltas[0], delta_vs_session_bps=deltas[1],
        e_ratio=compute_eratio(used, index, HORIZONS[0])['e_ratio'],
        neighborhood_min_stress_bps=_robust_neighbors(active, index, values, mode, threshold),
        top5_trimmed_stress_bps=evaluate_top5_day_exclusion(trades)['stress_mean_bps'],
        raw_p=p, permutation_p_floor=floor,
    ), daily


def score(view, formula, direction_mode, threshold, *, plan=None):
    rows, index, days = view
    values = formula.evaluate(rows)
    groups = defaultdict(list)
    for r in rows:
        groups[r['instrument_id']].append(r)
    summary, series = {}, {}
    if direction_mode not in {'LONG_ONLY', 'SHORT_ONLY', 'BOTH'}:
        raise ValueError('Direction mode is not supported')
    for symbol, frame in sorted(groups.items()):
        summary[symbol], series[symbol] = _summary(frame, index, days, values, direction_mode, threshold, plan)
    return summary, series, values


def day_map(series, days):
    epoch = date(1970, 1, 1)
    return {s: {(epoch + timedelta(days=d)).isoformat(): r for d, r in zip(days, xs, strict=True)}
            for s, xs in series.items()}


def ensemble(series):
    return [fmean(xs) for xs in zip(*series.values(), strict=True)] if series else []


def max_rank_corr(candidate, champions):
    out = None
    for other in champions:
        keys = sorted(candidate.keys() & other.keys())
        keys = [k for k in keys if _sign(candidate[k]) or candidate[k] == 0
                if _sign(other[k]) or other[k] == 0]
        if len(keys) < 4:
            continue
        a, b = [candidate[k] for k in keys], [other[k] for k in keys]
        if len(set(a)) > 1 and len(set(b)) > 1:
            value = abs(correlation(ranks(a), ranks(b)))
            out = value if out is None else max(out, value)
    return out
