"""ALPHA-001 development statistics. Estimates never authorize an OOS claim."""
from collections import Counter, defaultdict
from math import isfinite
from random import Random
from statistics import correlation, fmean, quantiles, stdev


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


def continuous(pairs):
    pairs = [(x, y) for x, y in pairs if x is not None and y is not None and isfinite(x) and isfinite(y)]
    x = [a for a, _ in pairs]
    y = [b for _, b in pairs]
    if min(len(set(x)), len(set(y))) < 2:
        return dict(n=len(x), ic=None, rank_ic=None, duplicate_cuts=len(x) > 1 and len(set(x)) < 2,
                    reason='CONSTANT_OR_EMPTY')
    cuts = quantiles(x, n=5, method='inclusive')  # four cuts, five bins
    return dict(n=len(x), ic=correlation(x, y), rank_ic=correlation(ranks(x), ranks(y)),
                cuts=cuts, ties=len(x)-len(set(x)), duplicate_cuts=len(cuts) != len(set(cuts)),
                bins=[summary([b for a, b in pairs if sum(a > c for c in cuts) == k]) for k in range(5)])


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


def analyze(by_symbol, excluded, plan, all_days=None):
    # Use caller-supplied full trading-day calendar when available so bootstrap
    # blocks include zero-event days, as the spec requires.
    event_days = sorted({r['day'] for rows in by_symbol.values() for r in rows})
    days = sorted(set(all_days)) if all_days else event_days
    results, curves = {}, []
    for symbol, rows in by_symbol.items():
        groups = {'A': rows, **{k: [r for r in rows if r['group'] == k] for k in 'BCD'}}
        if sum(len(groups[g]) for g in 'BCD') != len(rows):
            raise ValueError('group mismatch')
        stats = {g: {case: summary([r[case] for r in items]) for case in ('NORMAL','STRESS','ZERO')}
                 for g, items in groups.items()}
        a, b, c = (stats[g]['NORMAL']['mean'] for g in 'ABC')
        blocks = defaultdict(list)
        occupied = occupied_b = -1
        curve = curve_b = overlapping = 0
        for row in rows:
            blocks[row['day']].append(row)
            overlapping += row['NORMAL']
            # Shared single-occupancy curve across all groups (original behaviour).
            taken = row['entry_ms'] >= occupied
            if taken:
                curve += row['NORMAL']
                occupied = row['exit_ms']
            # B-exclusive single-occupancy curve: selects only B events independently.
            taken_b = row['group'] == 'B' and row['entry_ms'] >= occupied_b
            if taken_b:
                curve_b += row['NORMAL']
                occupied_b = row['exit_ms']
            curves.append(dict(sample_id=row['sample_id'], symbol=symbol, taken=taken,
                               single_bps=curve, overlap_bps=overlapping,
                               b_only_taken=taken_b, b_only_bps=curve_b))
        delta = b-c if b is not None and c is not None else None
        p = interval = None
        # Recreate the same UTC block sequence per symbol, including days with no observations.
        if (delta is not None and min(len(groups['B']),len(groups['C'])) >= plan['minimumGroup']
                and len(blocks) >= plan['minimumBlocks']):
            rng = Random(plan['seed'])
            diffs = []
            for _ in range(plan['draws']):
                sample = [r for day in rng.choices(days,k=len(days)) for r in blocks[day]]
                bs, cs = ([r['NORMAL'] for r in sample if r['group'] == g] for g in 'BC')
                if bs and cs:
                    diffs.append(fmean(bs)-fmean(cs))
            if len(diffs) >= plan['draws']*.95:
                qs = quantiles(diffs,n=40,method='inclusive')
                interval = [qs[0],qs[-1]]
                p = (1+sum(x-delta >= delta for x in diffs))/(1+len(diffs))
        # Guard: B−C positive while B mean is negative means the edge comes from C
        # being worse than zero, not from B being genuinely positive — reject.
        if delta is not None and delta > 0 and b is not None and b < 0:
            conclusion = '拒绝（B 为负）'
        else:
            conclusion = '证据不足'
        results[symbol] = dict(counts={k:len(v) for k,v in groups.items()}, bps=stats,
            coverage=len(groups['B'])/len(rows) if rows else None, blocks=len(blocks),
            excluded=dict(Counter(excluded[symbol])), delta_bc=delta, delta_ba=b-a if b is not None else None,
            ci95=interval, p=p, rev=continuous((r['rev'],r['market_return']) for r in rows),
            conclusion=conclusion)
    for symbol, adj in holm({k:v['p'] for k,v in results.items()}).items():
        results[symbol]['holm'] = adj
    return results, curves


def walk_forward(symbols, days, embargo=0):
    """Expanding UTC daily folds. Purge by final availability, never by signal time alone."""
    folds = []
    for day in days[1:]:
        start, until = day*86400000, (day+1)*86400000
        for symbol, rows in symbols.items():
            train = training([r for r in rows if r['day']<day], start, embargo)
            valid = training([r for r in rows if r['day']==day], until, embargo)
            fitted = continuous((r['rev'],r['market_return']) for r in train)
            cuts, bins = fitted.get('cuts'), None
            if cuts:
                bins = [summary([r['market_return'] for r in valid
                                 if sum(r['rev']>cut for cut in cuts)==k]) for k in range(len(cuts)+1)]
            group_cover = {g: len([r for r in valid if r.get('group') == g])/len(valid)
                           for g in 'BCD'} if valid else None
            folds.append(dict(instrument=symbol, start_ms=start, end_ms=until, train=len(train),
                              validation=len(valid), cuts=cuts, duplicate_cuts=fitted.get('duplicate_cuts'),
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
