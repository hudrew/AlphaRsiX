"""Synchronized multi-symbol UTC day-block statistical power & Type-I error estimator (06 §5).

Usage:
    uv run --frozen python power_alpha.py REPORT_DIR --delta-bp 2.0 --days 60,90,120
"""
import argparse
from collections import defaultdict
import json
from pathlib import Path
from random import Random
from statistics import fmean, quantiles

import pyarrow.parquet as pq
from alpharsix_research.evaluation.statistics_alpha import holm


def _bootstrap_test_delta(blocks_by_day, sampled_days, draws, seed, min_valid_ratio=0.95):
    """Run one centered one-sided block-bootstrap test for B - C > 0 on a simulated series."""
    all_rows = [r for d in sampled_days for r in blocks_by_day[d]]
    bs_obs = [r[1] for r in all_rows if r[0] == 'B']
    cs_obs = [r[1] for r in all_rows if r[0] == 'C']
    if not bs_obs or not cs_obs:
        return None, None, 0.0
    delta = fmean(bs_obs) - fmean(cs_obs)
    rng = Random(seed)
    n_days = len(sampled_days)
    diffs = []
    for _ in range(draws):
        draw_days = rng.choices(sampled_days, k=n_days)
        bs, cs = [], []
        for d in draw_days:
            for grp, val in blocks_by_day[d]:
                if grp == 'B':
                    bs.append(val)
                elif grp == 'C':
                    cs.append(val)
        if bs and cs:
            diffs.append(fmean(bs) - fmean(cs))
    valid_ratio = len(diffs) / draws if draws > 0 else 0.0
    if valid_ratio < min_valid_ratio or len(diffs) < 2:
        return delta, None, valid_ratio
    qs = quantiles(diffs, n=40, method='inclusive')
    p_val = (1 + sum(x - delta >= delta for x in diffs)) / (1 + len(diffs))
    return delta, (qs[0], qs[-1], p_val), valid_ratio


def _prepare_centered_blocks(by_symbol, all_days, inject_delta_bp):
    """Center group B mean to equal group C mean (H0), then add inject_delta_bp (H1)."""
    event_days = sorted({r['day'] for rows in by_symbol.values() for r in rows})
    days = sorted(set(all_days) | set(event_days)) if all_days else event_days
    per_symbol_blocks = {}
    for symbol, rows in by_symbol.items():
        bs = [r['NORMAL'] for r in rows if r['group'] == 'B']
        cs = [r['NORMAL'] for r in rows if r['group'] == 'C']
        shift = (fmean(cs) - fmean(bs)) + inject_delta_bp if (bs and cs) else inject_delta_bp
        blocks = defaultdict(list)
        for r in rows:
            val = r['NORMAL'] + shift if r['group'] == 'B' else r['NORMAL']
            blocks[r['day']].append((r['group'], val))
        per_symbol_blocks[symbol] = blocks
    return days, per_symbol_blocks


def estimate_power(by_symbol, delta_bp, horizon_days_list=(60, 90, 120), all_days=None,
                   simulations=200, bootstrap_draws=200, alpha=0.05, target_power=0.80,
                   min_valid_ratio=0.95, seed=1729):
    """Simulate synchronized day-block histories across symbols under H0 (delta=0) and H1 (delta=delta_bp).

    Returns empirical false-positive rates, detection power per horizon, and recommended
    minimum group sizes and valid block counts to reach target_power.
    """
    if delta_bp <= 0:
        raise ValueError('delta_bp must be positive')
    if simulations < 10 or bootstrap_draws < 40:
        raise ValueError('simulations >= 10 and bootstrap_draws >= 40 required')
    symbols = sorted(by_symbol.keys())
    if not symbols:
        raise ValueError('empty by_symbol')

    days_h0, blocks_h0 = _prepare_centered_blocks(by_symbol, all_days, 0.0)
    days_h1, blocks_h1 = _prepare_centered_blocks(by_symbol, all_days, float(delta_bp))
    if not days_h0:
        raise ValueError('no trading days available for power simulation')

    horizons_report = []
    recommendation = None

    for h_days in horizon_days_list:
        if h_days < 2:
            raise ValueError('horizon days must be >= 2')
        rng = Random(seed + h_days * 997)
        h0_fp = {s: 0 for s in symbols}
        h1_tp = {s: 0 for s in symbols}
        h0_family_fp = 0
        h1_any_tp = 0
        h1_all_tp = 0
        nb_samples = {s: [] for s in symbols}
        nc_samples = {s: [] for s in symbols}
        block_samples = {s: [] for s in symbols}

        for sim in range(simulations):
            # Synchronized day sequence shared by all symbols in the family.
            sampled_days = rng.choices(days_h0, k=h_days)
            sim_seed = seed + sim * 31 + h_days * 13

            for is_alt, blocks_map in ((False, blocks_h0), (True, blocks_h1)):
                raw_p = {}
                ci_low = {}
                for s in symbols:
                    bmap = blocks_map[s]
                    if is_alt:
                        nb = sum(1 for d in sampled_days for g, _ in bmap[d] if g == 'B')
                        nc = sum(1 for d in sampled_days for g, _ in bmap[d] if g == 'C')
                        non_empty_days = len({idx for idx, d in enumerate(sampled_days) if bmap[d]})
                        nb_samples[s].append(nb)
                        nc_samples[s].append(nc)
                        block_samples[s].append(non_empty_days)
                    _, stats, _ = _bootstrap_test_delta(
                        bmap, sampled_days, bootstrap_draws, sim_seed, min_valid_ratio
                    )
                    if stats is None:
                        raw_p[s] = None
                        ci_low[s] = None
                    else:
                        ci_low[s] = stats[0]
                        raw_p[s] = stats[2]
                adj_p = holm(raw_p)
                rejected = [
                    s for s in symbols
                    if adj_p[s] is not None and adj_p[s] < alpha and ci_low[s] is not None and ci_low[s] > 0
                ]
                if not is_alt:
                    for s in rejected:
                        h0_fp[s] += 1
                    if rejected:
                        h0_family_fp += 1
                else:
                    for s in rejected:
                        h1_tp[s] += 1
                    if rejected:
                        h1_any_tp += 1
                    if len(rejected) == len(symbols):
                        h1_all_tp += 1

        per_symbol = {}
        min_sym_power = 1.0
        for s in symbols:
            pwr = h1_tp[s] / simulations
            min_sym_power = min(min_sym_power, pwr)
            per_symbol[s] = dict(
                false_positive_rate=h0_fp[s] / simulations,
                power=pwr,
                mean_n_b=fmean(nb_samples[s]),
                mean_n_c=fmean(nc_samples[s]),
                mean_active_blocks=fmean(block_samples[s]),
            )
        entry = dict(
            horizon_days=h_days,
            family_false_positive_rate=h0_family_fp / simulations,
            any_symbol_power=h1_any_tp / simulations,
            all_symbols_power=h1_all_tp / simulations,
            min_symbol_power=min_sym_power,
            per_symbol=per_symbol,
        )
        horizons_report.append(entry)
        if recommendation is None and min_sym_power >= target_power:
            rec_group = max(2, int(min(
                min(per_symbol[s]['mean_n_b'], per_symbol[s]['mean_n_c']) for s in symbols
            )))
            rec_blocks = max(2, int(min(per_symbol[s]['mean_active_blocks'] for s in symbols)))
            recommendation = dict(
                sufficient=True,
                horizon_days=h_days,
                recommended_min_group=rec_group,
                recommended_min_blocks=rec_blocks,
                min_symbol_power=min_sym_power,
                family_false_positive_rate=entry['family_false_positive_rate'],
            )

    if recommendation is None:
        recommendation = dict(
            sufficient=False,
            reason=f'TARGET_POWER_{target_power:.2f}_NOT_REACHED',
            max_tested_horizon_days=max(horizon_days_list),
            best_min_symbol_power=max(h['min_symbol_power'] for h in horizons_report),
        )

    return dict(
        delta_bp=float(delta_bp),
        alpha=alpha,
        target_power=target_power,
        simulations=simulations,
        bootstrap_draws=bootstrap_draws,
        seed=seed,
        source_calendar_days=len(days_h0),
        symbols=symbols,
        horizons=horizons_report,
        recommendation=recommendation,
    )


def load_groups_from_report(report_dir):
    report_path = Path(report_dir)
    summary = json.loads((report_path / 'summary.json').read_text(encoding='utf-8'))
    table = pq.read_table(report_path / 'groups.parquet').to_pylist()
    # Map sample_id -> symbol via curves.parquet (which stores symbol alongside sample_id)
    curves = pq.read_table(report_path / 'curves.parquet').to_pylist()
    sym_by_id = {c['sample_id']: c['symbol'] for c in curves}
    by_symbol = {s: [] for s in summary['symbols']}
    for row in table:
        sym = sym_by_id.get(row['sample_id'])
        if sym in by_symbol:
            by_symbol[sym].append(row)
    return summary, by_symbol


def main():
    parser = argparse.ArgumentParser(description='ALPHA-001 synchronized block-bootstrap power estimator')
    parser.add_argument('report_dir', help='Directory containing summary.json, groups.parquet, curves.parquet')
    parser.add_argument('--delta-bp', type=float, default=2.0, help='Minimum economic delta in bps (default: 2.0)')
    parser.add_argument('--days', default='60,90,120', help='Comma-separated candidate history lengths in days')
    parser.add_argument('--simulations', type=int, default=200)
    parser.add_argument('--draws', type=int, default=200)
    parser.add_argument('--alpha', type=float, default=0.05)
    parser.add_argument('--target-power', type=float, default=0.80)
    parser.add_argument('--seed', type=int, default=1729)
    parser.add_argument('--out', default=None, help='Optional JSON output path')
    args = parser.parse_args()

    _, by_symbol = load_groups_from_report(args.report_dir)
    horizons = [int(x.strip()) for x in args.days.split(',') if x.strip()]
    report = estimate_power(
        by_symbol,
        delta_bp=args.delta_bp,
        horizon_days_list=horizons,
        simulations=args.simulations,
        bootstrap_draws=args.draws,
        alpha=args.alpha,
        target_power=args.target_power,
        seed=args.seed,
    )
    rendered = json.dumps(report, ensure_ascii=False, indent=2, sort_keys=True) + '\n'
    if args.out:
        Path(args.out).write_text(rendered, encoding='utf-8')
    else:
        print(rendered)


if __name__ == '__main__':
    main()
