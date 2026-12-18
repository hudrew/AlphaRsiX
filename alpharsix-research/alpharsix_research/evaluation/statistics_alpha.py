"""ALPHA-001 development statistics and formal four-verdict evaluation."""
from collections import Counter, defaultdict
from math import isfinite
from random import Random
from statistics import correlation, fmean, quantiles, stdev

DEFAULT_STATIC_SESSION_UTC_HOURS = (7, 8, 9, 10, 11, 12, 13, 14, 15, 16)

VERDICT_LABELS = {
    'INVALID_INPUT': '输入无效',
    'INSUFFICIENT_EVIDENCE': '证据不足',
    'FAILED': '未通过',
    'PASSED': '通过',
}


def ranks(xs):
    order = sorted(range(len(xs)), key=xs.__getitem__)
    result = [None] * len(xs)
    start = 0
    while start < len(xs):
        end = start + 1
        while end < len(xs) and xs[order[end]] == xs[order[start]]:
            end += 1
        for i in order[start:end]:
            result[i] = (start + 1 + end) / 2
        start = end
    return result


def continuous(pairs, return_basis=None):
    pairs = [(x, y) for x, y in pairs if x is not None and y is not None and isfinite(x) and isfinite(y)]
    x = [a for a, _ in pairs]
    y = [b for _, b in pairs]
    extra = {'return_basis': return_basis} if return_basis is not None else {}
    if min(len(set(x)), len(set(y))) < 2:
        return dict(n=len(x), ic=None, rank_ic=None, duplicate_cuts=len(x) > 1 and len(set(x)) < 2,
                    reason='CONSTANT_OR_EMPTY', **extra)
    cuts = quantiles(x, n=5, method='inclusive')  # four cuts, five bins (20/40/60/80%)
    bins = [summary([b for a, b in pairs if sum(a > c for c in cuts) == k]) for k in range(5)]
    q5_mean, q1_mean = bins[4]['mean'], bins[0]['mean']
    q5_minus_q1 = (q5_mean - q1_mean) if (q5_mean is not None and q1_mean is not None) else None
    return dict(n=len(x), ic=correlation(x, y), rank_ic=correlation(ranks(x), ranks(y)),
                cuts=cuts, ties=len(x)-len(set(x)), duplicate_cuts=len(cuts) != len(set(cuts)),
                q5_minus_q1=q5_minus_q1, bins=bins, **extra)


def training(rows, next_start, embargo=0):
    if embargo < 0:
        raise ValueError('negative embargo')
    return [r for r in rows if r['label_available_ms'] < next_start - embargo]


def summary(values):
    return dict(n=len(values), mean=fmean(values) if values else None,
                se=stdev(values)/len(values)**0.5 if len(values) > 1 else None)


def holm(raw):
    result = {}
    prev = 0
    for i, (key, p) in enumerate(sorted(raw.items(), key=lambda item: item[1] if item[1] is not None else 2)):
        if p is not None:
            prev = min(1, max(prev, p*(len(raw)-i)))
            result[key] = prev
        else:
            result[key] = None
    return result


def single_occupancy_replay(rows, predicate=None):
    """Independent per-arm single-occupancy replay sorted by (entry_ms, decision_seq)."""
    eligible = [r for r in rows if (predicate is None or predicate(r))]
    ordered = sorted(eligible, key=lambda r: (r['entry_ms'], r.get('decision_seq', 0)))
    occupied = -1
    taken_normal, taken_stress = [], []
    for r in ordered:
        if r['entry_ms'] >= occupied:
            taken_normal.append(r['NORMAL'])
            taken_stress.append(r.get('STRESS', 0.0))
            occupied = r['exit_ms']
    return dict(
        taken=len(taken_normal),
        total_normal_bps=sum(taken_normal),
        mean_normal_bps=fmean(taken_normal) if taken_normal else None,
        total_stress_bps=sum(taken_stress),
        mean_stress_bps=fmean(taken_stress) if taken_stress else None,
    )


def momentum_filter_baseline(rows):
    """06 §4 simple momentum filter: keep events whose prior 2-M5 close diff matches M5 direction.
    Zero diff and missing prior M5 bar are tracked separately."""
    aligned, opposed = [], []
    n_zero = n_missing = 0
    for r in rows:
        sign = r.get('mom_sign')
        direction = r.get('direction')
        if sign is None or direction not in (-1, 1):
            n_missing += 1
        elif sign == 0:
            n_zero += 1
        elif sign == direction:
            aligned.append(r)
        else:
            opposed.append(r)
    n_total = len(rows)
    return dict(
        n_total=n_total,
        n_aligned=len(aligned),
        n_opposed=len(opposed),
        n_zero=n_zero,
        n_missing=n_missing,
        coverage=(len(aligned) / n_total) if n_total else None,
        aligned_bps={c: summary([r[c] for r in aligned]) for c in ('NORMAL', 'STRESS', 'ZERO')},
        opposed_bps={c: summary([r[c] for r in opposed]) for c in ('NORMAL', 'STRESS', 'ZERO')},
        contribution_per_opportunity_normal=(sum(r['NORMAL'] for r in aligned) / n_total) if n_total else None,
        single_occupancy=single_occupancy_replay(rows, lambda r: r.get('mom_sign') in (-1, 1) and r.get('mom_sign') == r.get('direction')),
    )


def static_session_filter_baseline(rows, active_utc_hours=None):
    """06 §4 static UTC session filter: compare active window vs outside window, plus B−C inside/outside."""
    hours = tuple(sorted(set(active_utc_hours if active_utc_hours else DEFAULT_STATIC_SESSION_UTC_HOURS)))
    hour_set = set(hours)

    def in_window(r):
        return r.get('entry_ms') is not None and ((r['entry_ms'] // 3600000) % 24) in hour_set

    in_rows = [r for r in rows if in_window(r)]
    out_rows = [r for r in rows if not in_window(r)]

    def bucket_stats(items, include_curve):
        bs = [r['NORMAL'] for r in items if r.get('group') == 'B']
        cs = [r['NORMAL'] for r in items if r.get('group') == 'C']
        b_mean = fmean(bs) if bs else None
        c_mean = fmean(cs) if cs else None
        out = dict(
            n=len(items),
            coverage=(len(items) / len(rows)) if rows else None,
            bps={c: summary([r[c] for r in items]) for c in ('NORMAL', 'STRESS', 'ZERO')},
            b_n=len(bs),
            c_n=len(cs),
            b_mean=b_mean,
            c_mean=c_mean,
            delta_bc=(b_mean - c_mean) if (b_mean is not None and c_mean is not None) else None,
        )
        if include_curve:
            out['single_occupancy'] = single_occupancy_replay(rows, in_window)
        return out

    return dict(
        active_utc_hours=list(hours),
        in_session=bucket_stats(in_rows, include_curve=True),
        out_of_session=bucket_stats(out_rows, include_curve=False),
    )


def evaluate_verdict(symbol_stats, plan, classification='TRAIN', input_valid=True,
                     invalid_reasons=None, power_sufficient=None):
    """06 §6 formal 4-state verdict in strict priority order:
    1. INVALID_INPUT -> 2. INSUFFICIENT_EVIDENCE -> 3. FAILED -> 4. PASSED.
    """
    if not input_valid:
        reasons = list(invalid_reasons) if invalid_reasons else ['INPUT_VALIDATION_FAILED']
        return dict(code='INVALID_INPUT', label=VERDICT_LABELS['INVALID_INPUT'], reasons=reasons)

    insufficient = []
    if classification != 'HOLDOUT':
        insufficient.append(f'NON_HOLDOUT_CLASSIFICATION:{classification}')
    counts = symbol_stats.get('counts', {})
    min_group = plan.get('minimumGroup', 30)
    min_blocks = plan.get('minimumBlocks', 20)
    min_valid_ratio = plan.get('minValidBootstrapRatio', 0.95)
    if counts.get('B', 0) < min_group:
        insufficient.append('GROUP_B_BELOW_MIN')
    if counts.get('C', 0) < min_group:
        insufficient.append('GROUP_C_BELOW_MIN')
    if (symbol_stats.get('blocks') or 0) < min_blocks:
        insufficient.append('BLOCKS_BELOW_MIN')
    if symbol_stats.get('delta_bc') is None or symbol_stats.get('ci95') is None or symbol_stats.get('holm') is None:
        insufficient.append('INFERENCE_UNAVAILABLE')
    valid_ratio = symbol_stats.get('bootstrap_valid_ratio')
    if valid_ratio is not None and valid_ratio < min_valid_ratio:
        insufficient.append('BOOTSTRAP_VALID_RATIO_LOW')
    if power_sufficient is False:
        insufficient.append('POWER_INSUFFICIENT')
    if insufficient:
        return dict(code='INSUFFICIENT_EVIDENCE', label=VERDICT_LABELS['INSUFFICIENT_EVIDENCE'], reasons=insufficient)

    failed = []
    bps_b = symbol_stats.get('bps', {}).get('B', {})
    b_normal = bps_b.get('NORMAL', {}).get('mean')
    b_stress = bps_b.get('STRESS', {}).get('mean')
    delta_bc = symbol_stats['delta_bc']
    delta_ba = symbol_stats.get('delta_ba')
    ci95 = symbol_stats['ci95']
    holm_p = symbol_stats['holm']
    coverage = symbol_stats.get('coverage')
    min_delta = plan.get('minEconomicDeltaBp', 0.0)
    alpha = plan.get('alphaLevel', 0.05)
    min_cov = plan.get('minimumCoverage', 0.0)

    if b_normal is None or b_normal <= 0:
        failed.append('B_NORMAL_NON_POSITIVE')
    if b_stress is None or b_stress <= 0:
        failed.append('B_STRESS_NON_POSITIVE')
    if delta_bc < min_delta:
        failed.append('DELTA_BC_BELOW_MIN_ECONOMIC_DELTA')
    if ci95[0] <= 0:
        failed.append('CI95_LOWER_NON_POSITIVE')
    if holm_p >= alpha:
        failed.append('HOLM_P_NOT_SIGNIFICANT')
    if delta_ba is None or delta_ba <= 0:
        failed.append('DELTA_BA_NON_POSITIVE')
    if coverage is None or coverage < min_cov:
        failed.append('COVERAGE_BELOW_MIN')
    exec_b = symbol_stats.get('executable', {}).get('B', {})
    if exec_b and (exec_b.get('mean_normal_bps') is None or exec_b['mean_normal_bps'] <= 0):
        failed.append('EXECUTABLE_B_NON_POSITIVE')

    if failed:
        return dict(code='FAILED', label=VERDICT_LABELS['FAILED'], reasons=failed)
    return dict(code='PASSED', label=VERDICT_LABELS['PASSED'], reasons=[])


def analyze(by_symbol, excluded, plan, all_days=None, classification='TRAIN'):
    # Use caller-supplied full trading-day calendar when available so bootstrap
    # blocks include zero-event trading days, as the spec requires.
    event_days = sorted({r['day'] for rows in by_symbol.values() for r in rows})
    days = sorted(set(all_days) | set(event_days)) if all_days else event_days
    active_hours = plan.get('staticSessionUtcHours') or list(DEFAULT_STATIC_SESSION_UTC_HOURS)
    active_hour_set = set(active_hours)
    min_valid_ratio = plan.get('minValidBootstrapRatio', 0.95)
    results, curves = {}, []
    for symbol, rows in by_symbol.items():
        groups = {'A': rows, **{k: [r for r in rows if r['group'] == k] for k in 'BCD'}}
        if sum(len(groups[g]) for g in 'BCD') != len(rows):
            raise ValueError('group mismatch')
        stats = {g: {case: summary([r[case] for r in items]) for case in ('NORMAL','STRESS','ZERO')}
                 for g, items in groups.items()}
        a, b, c = (stats[g]['NORMAL']['mean'] for g in 'ABC')
        blocks = defaultdict(list)
        occupied = occupied_b = occupied_mom = occupied_sess = -1
        curve = curve_b = curve_mom = curve_sess = overlapping = 0
        for row in rows:
            blocks[row['day']].append(row)
            overlapping += row['NORMAL']
            # Shared single-occupancy curve across all groups (A).
            taken = row['entry_ms'] >= occupied
            if taken:
                curve += row['NORMAL']
                occupied = row['exit_ms']
            # B-exclusive single-occupancy curve: selects only B events independently.
            taken_b = row['group'] == 'B' and row['entry_ms'] >= occupied_b
            if taken_b:
                curve_b += row['NORMAL']
                occupied_b = row['exit_ms']
            # Momentum-filter independent single-occupancy curve.
            is_mom = row.get('mom_sign') in (-1, 1) and row.get('mom_sign') == row.get('direction')
            taken_mom = is_mom and row['entry_ms'] >= occupied_mom
            if taken_mom:
                curve_mom += row['NORMAL']
                occupied_mom = row['exit_ms']
            # Static-session independent single-occupancy curve.
            is_sess = row.get('entry_ms') is not None and ((row['entry_ms'] // 3600000) % 24) in active_hour_set
            taken_sess = is_sess and row['entry_ms'] >= occupied_sess
            if taken_sess:
                curve_sess += row['NORMAL']
                occupied_sess = row['exit_ms']
            curves.append(dict(sample_id=row['sample_id'], symbol=symbol, taken=taken,
                               single_bps=curve, overlap_bps=overlapping,
                               b_only_taken=taken_b, b_only_bps=curve_b,
                               mom_taken=taken_mom, mom_bps=curve_mom,
                               session_taken=taken_sess, session_bps=curve_sess))
        delta = b-c if b is not None and c is not None else None
        p = interval = bootstrap_valid_ratio = None
        # Recreate the same UTC block sequence per symbol, including zero-event trading days.
        if (delta is not None and min(len(groups['B']),len(groups['C'])) >= plan['minimumGroup']
                and len(blocks) >= plan['minimumBlocks'] and days):
            rng = Random(plan['seed'])
            diffs = []
            for _ in range(plan['draws']):
                sample = [r for day in rng.choices(days,k=len(days)) for r in blocks[day]]
                bs, cs = ([r['NORMAL'] for r in sample if r['group'] == g] for g in 'BC')
                if bs and cs:
                    diffs.append(fmean(bs)-fmean(cs))
            bootstrap_valid_ratio = len(diffs) / plan['draws']
            if bootstrap_valid_ratio >= min_valid_ratio:
                qs = quantiles(diffs,n=40,method='inclusive')
                interval = [qs[0],qs[-1]]
                p = (1+sum(x-delta >= delta for x in diffs))/(1+len(diffs))
        has_mid = any('mid_return' in r and r['mid_return'] is not None for r in rows)
        rev_primary = continuous(
            ((r['rev'], r['mid_return'] if has_mid else r['market_return']) for r in rows),
            return_basis='MID_PRICE_UNIFIED' if has_mid else 'EXECUTION_SIDE',
        )
        rev_exec = continuous(
            ((r['rev'], r['market_return']) for r in rows),
            return_basis='EXECUTION_SIDE',
        ) if has_mid else None
        mom_filter = momentum_filter_baseline(rows)
        sess_filter = static_session_filter_baseline(rows, active_hours)
        executable = dict(
            A=single_occupancy_replay(rows),
            B=single_occupancy_replay(rows, lambda r: r['group'] == 'B'),
            momentum=mom_filter['single_occupancy'],
            static_session=sess_filter['in_session']['single_occupancy'],
        )
        results[symbol] = dict(
            counts={k:len(v) for k,v in groups.items()}, bps=stats,
            coverage=len(groups['B'])/len(rows) if rows else None,
            blocks=len(blocks), calendar_days=len(days),
            excluded=dict(Counter(excluded[symbol])),
            delta_bc=delta, delta_ba=b-a if b is not None else None,
            b_contribution_per_opportunity=(sum(r['NORMAL'] for r in groups['B']) / len(rows)) if rows else None,
            ci95=interval, p=p, bootstrap_valid_ratio=bootstrap_valid_ratio,
            rev=rev_primary,
            baselines=dict(momentum=mom_filter, static_session=sess_filter),
            executable=executable,
        )
        if rev_exec is not None:
            results[symbol]['rev_exec'] = rev_exec
    for symbol, adj in holm({k:v['p'] for k,v in results.items()}).items():
        results[symbol]['holm'] = adj
        verdict = evaluate_verdict(results[symbol], plan, classification=classification)
        results[symbol]['verdict'] = verdict
        delta = results[symbol]['delta_bc']
        b = results[symbol]['bps']['B']['NORMAL']['mean']
        # Guard: B−C positive while B mean is negative signals immediate rejection even in dev.
        if delta is not None and delta > 0 and b is not None and b < 0:
            results[symbol]['conclusion'] = '拒绝（B 为负）'
        else:
            results[symbol]['conclusion'] = verdict['label']
    return results, curves


def walk_forward(symbols, days, embargo=0):
    """Expanding UTC daily folds. Purge by final availability, never by signal time alone."""
    folds = []
    for day in days[1:]:
        start, until = day*86400000, (day+1)*86400000
        for symbol, rows in symbols.items():
            has_mid = any('mid_return' in r and r['mid_return'] is not None for r in rows)
            ret_key = 'mid_return' if has_mid else 'market_return'
            train = training([r for r in rows if r['day']<day], start, embargo)
            valid = training([r for r in rows if r['day']==day], until, embargo)
            fitted = continuous(((r['rev'],r[ret_key]) for r in train),
                                return_basis='MID_PRICE_UNIFIED' if has_mid else 'EXECUTION_SIDE')
            cuts, bins = fitted.get('cuts'), None
            if cuts:
                bins = [summary([r[ret_key] for r in valid
                                 if sum(r['rev']>cut for cut in cuts)==k]) for k in range(len(cuts)+1)]
            group_cover = {g: len([r for r in valid if r.get('group') == g])/len(valid)
                           for g in 'BCD'} if valid else None
            folds.append(dict(instrument=symbol, start_ms=start, end_ms=until, train=len(train),
                              validation=len(valid), return_basis=fitted.get('return_basis'),
                              cuts=cuts, duplicate_cuts=fitted.get('duplicate_cuts'),
                              validation_bins=bins, validation_group_coverage=group_cover,
                              excluded=len([r for r in rows if r['day']<=day])-len(train)-len(valid)))
    return folds


def momentum_baseline(rows):
    """Simple momentum comparison: signed market_return averaged by sign of rev."""
    valid = [r for r in rows if r.get('market_return') is not None]
    up = [r['market_return'] for r in valid if r['rev'] > 0]
    down = [r['market_return'] for r in valid if r['rev'] < 0]
    return dict(n_up=len(up), n_down=len(down),
                mean_up=fmean(up) if up else None, mean_down=fmean(down) if down else None,
                spread=(fmean(up)-fmean(down)) if up and down else None)


def session_baseline(rows, utc_hours=(0,8,12,16,20)):
    """Static UTC session buckets: mean NORMAL bps per bucket, group-agnostic."""
    out = {}
    for hour in utc_hours:
        items = [r['NORMAL'] for r in rows if r.get('entry_ms') is not None
                 and (r['entry_ms']//3600000) % 24 == hour]
        out[hour] = summary(items)
    return out
