"""Offline XAUUSD sweep/reclaim pilot; inner OOS within TRAIN, never independent HOLDOUT."""
from __future__ import annotations

import argparse
import hashlib
from collections import Counter, defaultdict
from dataclasses import asdict, dataclass, replace
from datetime import datetime, timezone
import json
import math
from pathlib import Path
from random import Random
from statistics import quantiles

import pyarrow.parquet as pq

from alpharsix_research.research_contracts import causal_perturbation_check, static_safety_check
from alpharsix_research.io_utils import read_json_utf8, sha256_file, sha256_text
from alpharsix_research.factors import strategy_miner
from alpharsix_research.factors.strategy_miner import (RECLAIM_DIRECTIONS, SWEEP_EVENT_SEMANTICS, compute_eratio,
                            proto_sweep_reversal, replay_non_overlapping)
from inspect import getsource

FAMILY = 'sweep_reversal'
SYMBOL = 'XAUUSD'
ENTRY_HORIZON = 'S180'
EXIT_HORIZON = 'SCALP_ASYM'
MIN_TRAIN_TRADES = 15
MIN_TRAIN_UTC_DAYS = 3
MIN_DEV_OOS_TRADES = 30
MIN_DEV_OOS_UTC_DAYS = 5
IMBALANCE_CANDIDATES = (0.25, 0.40)
BPS_KEYS = ('normal_bps', 'stress_bps')
SIMULATED_COST_KEYS = ('zero_bps', *BPS_KEYS)
UTC_DAY_MS = 86_400_000
BOOTSTRAP_BLOCK_DAYS = 5
MIN_BOOTSTRAP_BLOCKS = 10


@dataclass(frozen=True)
class Fold:
    train_start_ms: int
    train_end_ms: int
    test_start_ms: int
    test_end_ms: int


@dataclass(frozen=True)
class FrozenRule:
    min_imb_10s: float = IMBALANCE_CANDIDATES[0]
    max_spread_atr: float = 0.25
    min_tick_z: float = 1.0


def _digest(value):
    return sha256_text(json.dumps(value, sort_keys=True, separators=(',', ':'), allow_nan=False))


def _int_ms(x):
    return type(x) is int and x > 0


def _folds(payload):
    if not isinstance(payload, dict) or set(payload) != {'schema', 'folds'} or payload['schema'] != 1:
        raise ValueError('Expected fold plan schema 1')
    entries = payload['folds']
    if not isinstance(entries, list) or not 2 <= len(entries) <= 12:
        raise ValueError('Declare 2 to 12 chronological development folds')
    folds = []
    for item in entries:
        if not isinstance(item, dict) or set(item) != set(Fold.__dataclass_fields__):
            raise ValueError('Invalid fold fields')
        f = Fold(**item)
        if not all(map(_int_ms, asdict(f).values())) or not (
                f.train_start_ms < f.train_end_ms <= f.test_start_ms < f.test_end_ms):
            raise ValueError('Invalid chronological fold bounds')
        if folds and (f.test_start_ms < folds[-1].test_end_ms or
                      f.train_end_ms <= folds[-1].train_end_ms or f.train_start_ms < folds[-1].train_start_ms):
            raise ValueError('Overlapping OOS windows or non-monotonic training windows')
        folds.append(f)
    return folds


def _read_export_contract(root):
    entries = ('micro_meta.json', 'micro_features.parquet', 'micro_labels.parquet')
    checksum_path = root / 'micro_checksums.json'
    metadata_path = root / entries[0]
    for f in (checksum_path, metadata_path):
        if not f.is_file() or f.is_symlink():
            raise ValueError(f'Missing or symlink input: {f.name}')
    with metadata_path.open('rb') as source:
        metadata_bytes = source.read(1024 * 1024 + 1)
    if len(metadata_bytes) > 1024 * 1024:
        raise ValueError('Micro metadata exceeds input limit')
    meta = json.loads(metadata_bytes)
    if meta.get('classification') not in {'TRAIN', 'SYNTHETIC'}:
        raise PermissionError('Only development TRAIN or SYNTHETIC data are allowed')
    if (meta.get('schema'), meta.get('kind'), meta.get('plan', {}).get('symbols')) != (
            1, 'MICRO_WIDE_TABLES_PARQUET', [SYMBOL]):
        raise ValueError('Expected a single-symbol XAUUSD micro export')
    if meta.get('sweep_event_semantics') != SWEEP_EVENT_SEMANTICS:
        raise ValueError('Re-export XAUUSD with first-full-reclaim-v2 event semantics')
    checksums = read_json_utf8(checksum_path)
    if checksums.get(entries[0]) != hashlib.sha256(metadata_bytes).hexdigest():
        raise ValueError('Micro metadata checksum mismatch')
    paths = [root / name for name in entries[1:]]
    for f in paths:
        if not f.is_file() or f.is_symlink() or checksums.get(f.name) != sha256_file(f):
            raise ValueError(f'Missing, unverified, or symlink input: {f.name}')
    return meta, _digest({name: checksums[name] for name in entries}), paths


def _read_input(root):
    meta, digest, paths = _read_export_contract(root)
    rows, labels = (pq.read_table(p).to_pylist() for p in paths)
    if (len(rows), len(labels)) != (meta.get('feature_rows'), meta.get('label_rows')):
        raise ValueError('Micro export row count mismatch')
    return meta, digest, rows, labels


def _index(rows, labels, delay=None):
    by_id = {}
    previous = (0, 0)
    for row in rows:
        signal = row['signal_available_ms']
        order = (signal, row['decision_seq'])
        if (row['instrument_id'] != SYMBOL or not _int_ms(signal) or
                not _int_ms(row['max_input_available_ms']) or row['max_input_available_ms'] > signal or
                not _int_ms(row['decision_seq']) or order <= previous or row['decision_seq'] <= previous[1] or
                row['row_id'] in by_id):
            raise ValueError('Duplicate, noncausal or out-of-order micro feature')
        if row.get('trigger_type') in RECLAIM_DIRECTIONS:
            _validate_reclaim(row)
        by_id[row['row_id']] = row
        previous = order
    index = {}
    for label in labels:
        if label['horizon'] not in {ENTRY_HORIZON, EXIT_HORIZON}:
            continue
        key = (label['row_id'], label['horizon'], label['direction'])
        row = by_id.get(label['row_id'])
        if key in index or row is None or label['instrument_id'] != SYMBOL or label['direction'] not in {-1, 1}:
            raise ValueError('Duplicate, unknown, or invalid micro label key')
        if label['status'] == 'OK' and (not all(
                _int_ms(label[k]) for k in ('entry_ms', 'exit_ms', 'label_available_ms')) or
                not row['signal_available_ms'] <= label['entry_ms'] <= label['exit_ms'] <= label['label_available_ms'] or
                not all(_finite(label[k]) for k in (*BPS_KEYS, 'zero_bps', 'mfe_atr', 'mae_atr'))):
            raise ValueError('Invalid filled label timing or returns')
        trigger = label.get('exit_trigger_ms')
        if label['status'] == 'OK' and trigger is not None and (
                not _int_ms(trigger) or not label['entry_ms'] <= trigger <= label['exit_ms']):
            raise ValueError('Invalid exit trigger timing')
        if label['status'] == 'OK' and delay is not None and (
                label['entry_ms'] < row['signal_available_ms'] + delay or
                label['horizon'] == EXIT_HORIZON and (trigger is None or label['exit_ms'] < trigger + delay)):
            raise ValueError('Filled label violates the frozen execution delay')
        index[key] = label
    return index


def _validate_reclaim(row):
    direction = RECLAIM_DIRECTIONS[row['trigger_type']]
    anchor, extreme = row.get('sweep_anchor_px'), row.get('sweep_extreme_px')
    mid, ratio = row.get('mid'), row.get('sweep_reclaim_ratio')
    breach, signal = row.get('sweep_breach_ms'), row['signal_available_ms']
    if (not _int_ms(breach) or not 0 <= signal - breach <= 60_000
            or not all(_finite(v) for v in (anchor, extreme, mid, ratio))
            or direction * (anchor - extreme) <= 0 or direction * (mid - anchor) < 0
            or not math.isclose(ratio, min(3.0, (mid - extreme) / (anchor - extreme)), abs_tol=1e-9)):
        raise ValueError('Invalid same-side reclaim anchor, price or timing')


def _finite(x):
    return type(x) in (float, int) and math.isfinite(x)


def _window(rows, index, start, end, embargo_ms=0):
    view = [r for r in rows if start <= r['signal_available_ms'] < end - embargo_ms]
    picked = {}
    purged = 0
    for r in view:
        for horizon in (ENTRY_HORIZON, EXIT_HORIZON):
            for d in (-1, 1):
                key = (r['row_id'], horizon, d)
                label = index.get(key)
                if label and label['status'] == 'OK':
                    if label['label_available_ms'] < end:
                        picked[key] = label
                    else:
                        purged += 1
    # Censor each path metric and executable label independently at its boundary.
    return view, picked, purged


def structural_reference(rows):
    """Use every confirmed reclaim on the candidate's spread gate and exit."""
    return {r['row_id']: RECLAIM_DIRECTIONS[r['trigger_type']]
            for r in rows if r['trigger_type'] in RECLAIM_DIRECTIONS
            and r['warmup_ready'] and not r['execution_halt']
            and r['spread_to_atr1m'] <= FrozenRule().max_spread_atr}


def _filtered(rows, rule):
    return proto_sweep_reversal(rows, **asdict(rule))


def quote_reversal_reference(rows, rule):
    """Quote reversals observed on ticks, with the same execution and quote gates."""
    directions = {'QUOTE_REVERSAL_UP': 1, 'QUOTE_REVERSAL_DOWN': -1}
    return {r['row_id']: directions[r['trigger_type']]
            for r in rows if r['trigger_type'] in directions
            and r['warmup_ready'] and not r['execution_halt']
            and r['spread_to_atr1m'] <= rule.max_spread_atr and r['micro_tick_rate_z'] >= rule.min_tick_z
            and directions[r['trigger_type']] * r['quote_imbalance_10s'] >= rule.min_imb_10s}


def _metrics(trades, key='stress_bps'):
    values = [t[key] for t in trades]
    daily = defaultdict(float)
    running = peak = drawdown = 0.0
    for trade, value in zip(trades, values):
        daily[trade['day']] += value
        running += value
        peak = max(peak, running)
        drawdown = max(drawdown, peak - running)
    dropped = set(sorted(daily, key=lambda day: (-daily[day], day))[:math.ceil(len(daily) * .05)])
    remaining = [t[key] for t in trades if t['day'] not in dropped]
    return {
        'trades': len(values), 'active_utc_days': len(daily), 'sum_bps': round(running, 6),
        'mean_bps': round(running / len(values), 6) if values else None,
        'additional_round_trip_cost_to_break_even_bps': round(max(0.0, running / len(values)), 6) if values else None,
        'max_trade_path_drawdown_bps': round(drawdown, 6),
        'dropped_best_utc_days': sorted(dropped),
        'mean_bps_excluding_best_5pct_utc_days': round(sum(remaining) / len(remaining), 6) if remaining else None,
    }


def _score(rows, labels, signals):
    trades = replay_non_overlapping(rows, signals, labels, EXIT_HORIZON)
    return trades, {
        'signals': len(signals), 'e_ratio': compute_eratio(signals, labels, ENTRY_HORIZON),
        **{key: _metrics(trades, key) for key in SIMULATED_COST_KEYS},
    }


def _execution_counts(signals, index, labels, trades):
    entered = {t['row_id'] for t in trades}
    outcomes = Counter()
    for row_id, direction in signals.items():
        key = (row_id, EXIT_HORIZON, direction)
        label = index.get(key)
        if row_id in entered:
            outcomes['TRADE'] += 1
        elif key in labels and labels[key]['filled']:
            outcomes['POSITION_BUSY'] += 1
        elif label is None:
            outcomes['MISSING_LABEL'] += 1
        elif label['status'] == 'OK' and not label['filled']:
            outcomes['UNFILLED'] += 1
        elif label['status'] == 'OK':
            outcomes['LABEL_AFTER_FOLD'] += 1
        else:
            outcomes[label.get('reason_code') or label['status']] += 1
    return dict(sorted(outcomes.items()))


def _select(rows, labels):
    ledger = []
    best = None
    reference = structural_reference(rows)
    _, reference_score = _score(rows, labels, reference)
    for value in IMBALANCE_CANDIDATES:
        rule = FrozenRule(value)
        signals = _filtered(rows, rule)
        _, score = _score(rows, labels, signals)
        stress = score['stress_bps']
        delta = (stress['sum_bps'] - reference_score['stress_bps']['sum_bps']) / max(1, len(reference))
        eligible = (stress['trades'] >= MIN_TRAIN_TRADES and stress['active_utc_days'] >= MIN_TRAIN_UTC_DAYS and
                    stress['mean_bps'] > 0 and delta > 0 and (score['e_ratio']['e_ratio'] or 0) >= 1.12)
        row = {'rule': asdict(rule), 'eligible': eligible, 'train_metrics': score,
               'stress_delta_per_reference_signal_bps': delta}
        ledger.append(row)
        if eligible and (best is None or delta > best[0]):
            best = (delta, rule)
    return (None if best is None else best[1]), ledger


def _paired_days(days, candidate, reference):
    totals = {day: dict.fromkeys(SIMULATED_COST_KEYS, 0.0) for day in days}
    activity = {t['day'] for arm in (candidate, reference) for t in arm}
    for sign, trades in ((1, candidate), (-1, reference)):
        for trade in trades:
            day = totals[trade['day']]
            for key in SIMULATED_COST_KEYS:
                day[key] += sign * trade[key]
    return [(delta, day in activity) for day, delta in totals.items()]


def _paired_comparison(all_days, reference_signals, seed, draws):
    blocks = [all_days[i:i + BOOTSTRAP_BLOCK_DAYS] for i in range(0, len(all_days), BOOTSTRAP_BLOCK_DAYS)]
    active = sum(any(traded for _, traded in block) for block in blocks)
    results = {}
    for key in SIMULATED_COST_KEYS:
        delta = sum(day[key] for day, _ in all_days)
        results[key] = dict(sum_delta_bps=round(delta, 6), daily_delta_bps=delta / len(all_days) if all_days else None,
                            delta_per_reference_signal_bps=delta / reference_signals if reference_signals else None,
                            daily_delta_ci95_bps=None)
        if active >= MIN_BOOTSTRAP_BLOCKS and draws >= 40:
            sums = [(sum(day[key] for day, _ in block), len(block)) for block in blocks]
            rng = Random(seed)
            samples = []
            for _ in range(draws):
                resampled = rng.choices(sums, k=len(sums))
                samples.append(sum(value for value, _ in resampled) / sum(days for _, days in resampled))
            cuts = quantiles(samples, n=40, method='inclusive')
            results[key]['daily_delta_ci95_bps'] = [cuts[0], cuts[-1]]
    return dict(trading_days=len(all_days), active_blocks=active, total_blocks=len(blocks),
                block_days=BOOTSTRAP_BLOCK_DAYS, min_active_blocks=MIN_BOOTSTRAP_BLOCKS, cost_scenarios=results)


def _optional_ea(path, expected_sha, dataset_digest, cost_evidence, folds, classification):
    if path is None and expected_sha is None:
        return None
    if path is None or expected_sha is None or path.is_symlink() or not path.is_file():
        raise ValueError('Existing EA baseline requires a frozen file and matching --ea-sha256')
    limit = 16 * 1024 * 1024
    with path.open('rb') as source:
        snapshot = source.read(limit + 1)
    if not 0 < len(snapshot) <= limit or hashlib.sha256(snapshot).hexdigest() != expected_sha:
        raise ValueError('Existing EA baseline requires a frozen file and matching --ea-sha256')
    data = json.loads(snapshot)
    # Legacy unclassified artifacts may only be reused for synthetic fixtures.
    expected_class = 'SYNTHETIC' if classification == 'SYNTHETIC' else None
    if not isinstance(data, dict) or data.get('classification', expected_class) != classification:
        raise ValueError('Existing EA replay classification mismatch')
    if (cost_evidence.get('status') == 'PINNED_SCOPE_MATCHED'
            and data.get('broker_symbol') != cost_evidence.get('broker_symbol')):
        raise ValueError('Existing EA venue symbol does not match pinned cost evidence')
    if (data.get('schema') != 1 or data.get('instrument_id') != SYMBOL or
            data.get('kind') != 'FROZEN_EA_COMPARABLE_REPLAY' or data.get('dataset_sha256') != dataset_digest or
            data.get('cost_evidence_sha256') != _digest(cost_evidence) or data.get('pnl_unit') != 'RETURN_BPS' or
            data.get('coverage') != [[f.test_start_ms, f.test_end_ms] for f in folds] or
            not isinstance(data.get('trades'), list)):
        raise ValueError('Existing EA series does not establish declared data/cost/unit/OOS-window comparability')
    previous = 0
    for t in data['trades']:
        entry, exit_ms = t['entry_ms'], t['exit_ms']
        if (not _int_ms(entry) or not _int_ms(exit_ms) or not previous < entry <= exit_ms or
                not any(f.test_start_ms <= entry <= exit_ms < f.test_end_ms for f in folds) or
                not all(_finite(t.get(key)) for key in BPS_KEYS)):
            raise ValueError('Invalid, overlapping, or out-of-window EA trade')
        previous = exit_ms
    return data['trades']


def _execution_assumptions(meta, folds, delay):
    evidence = meta.get('execution_cost_evidence') or {'status': 'UNCALIBRATED'}
    if not isinstance(evidence, dict) or evidence.get('scalp_exit_delay_ms') != delay:
        raise ValueError('SCALP_ASYM exit delay must match the frozen quote plan')
    if meta['classification'] == 'TRAIN' and evidence.get('status') == 'PROVIDED_UNVERIFIED':
        first, last = evidence.get('first_observed_ms'), evidence.get('last_observed_ms')
        if (not _int_ms(first) or not _int_ms(last) or not first <= last < folds[0].train_start_ms
                or not _int_ms(evidence.get('slippage_samples'))
                or not _finite(evidence.get('pip_size')) or evidence['pip_size'] <= 0
                or any(not isinstance(evidence.get(k), str) or not evidence[k].strip()
                       for k in ('venue', 'broker_symbol'))):
            raise ValueError('Scoped calibration observations and units must predate the first TRAIN fold')
    if meta['classification'] == 'TRAIN' and evidence.get('status') == 'PINNED_SCOPE_MATCHED':
        start, end = evidence.get('sample_start_ms'), evidence.get('sample_end_ms')
        covering_from, covering_to = evidence.get('coverage_start_ms'), evidence.get('coverage_end_ms')
        scope = meta.get('training_window') or {}
        if (not all(_int_ms(x) for x in (start, end, covering_from, covering_to))
                or not isinstance(scope, dict)
                or not _int_ms(scope.get('start_ms')) or not _int_ms(scope.get('end_ms'))
                or not start < end <= covering_from <= scope['start_ms'] <= folds[0].train_start_ms
                or covering_to < scope['end_ms']):
            raise ValueError('Pinned slippage observations must predate and cover the TRAIN folds')
    return evidence


def _evaluation_days(meta, folds):
    days = meta.get('trading_days')
    if not isinstance(days, list) or any(not _int_ms(day) for day in days):
        raise ValueError('Expected trading days from the micro export calendar')
    return [(f, [datetime.fromtimestamp(day * 86_400, timezone.utc).date().isoformat()
                 for day in sorted(set(days)) if f.test_start_ms // UTC_DAY_MS <= day
                 <= (f.test_end_ms - 1) // UTC_DAY_MS]) for f in folds]


def _score_fold(rows, labels, index, chosen):
    rule = chosen or FrozenRule()
    signals = {
        'candidate': _filtered(rows, chosen) if chosen else {},
        'structural_reference': structural_reference(rows),
        'quote_reversal_reference': quote_reversal_reference(rows, rule),
    }
    filled, scores = {}, {}
    for name, arm in signals.items():
        trades, score = _score(rows, labels, arm)
        scores[name] = dict(score, execution_outcomes=_execution_counts(arm, index, labels, trades))
        filled[name] = trades
    scores['candidate']['pre_execution_counts'] = {
        'spread_eligible_reclaims': len(signals['structural_reference']),
        'also_meets_quote_imbalance': len(_filtered(rows, replace(rule, min_tick_z=-math.inf))),
        'also_meets_tick_rate': len(signals['candidate']) if chosen else len(_filtered(rows, rule)),
        'frozen_rule_signals': len(signals['candidate']),
    }
    return filled, scores


def _aggregate_scores(trades, summaries, arm):
    scores = [fold[f'{arm}_oos'] for fold in summaries]
    outcomes = Counter()
    for score in scores:
        outcomes.update(score['execution_outcomes'])
    aggregate = dict(signals=sum(score['signals'] for score in scores), execution_outcomes=dict(sorted(outcomes.items())),
                     **{key: _metrics(trades, key) for key in SIMULATED_COST_KEYS})
    if arm == 'candidate':
        funnel = Counter()
        for score in scores:
            funnel.update(score['pre_execution_counts'])
        aggregate['pre_execution_counts'] = dict(funnel)
    return aggregate


def _validate_train_bounds(meta, folds, rows):
    chronological_bound = meta.get('training_window')
    if meta['classification'] == 'TRAIN':
        if (not isinstance(chronological_bound, dict) or not _int_ms(chronological_bound.get('start_ms')) or
                not _int_ms(chronological_bound.get('end_ms')) or
                any(not chronological_bound['start_ms'] <= f.train_start_ms < f.test_end_ms
                        <= chronological_bound['end_ms'] for f in folds) or
                any(not chronological_bound['start_ms'] <= r['signal_available_ms']
                        < chronological_bound['end_ms'] for r in rows)):
            raise ValueError('TRAIN requires declared bounds containing all requested folds and feature timestamps')


def run(root, fold_plan, output, ea_path=None, ea_sha=None):
    root, output = Path(root), Path(output)
    folds = _folds(read_json_utf8(fold_plan))
    meta, dataset_digest, rows, labels = _read_input(root)
    _validate_train_bounds(meta, folds, rows)
    plan = meta['plan']
    delay = plan.get('delayMs', 250 if meta['classification'] == 'SYNTHETIC' else None)
    age = plan.get('maxAgeMs', 5_000 if meta['classification'] == 'SYNTHETIC' else None)
    if type(delay) is not int or delay < 0 or not _int_ms(age):
        raise ValueError('Explicit execution delay and quote max-age are required for fold embargo')
    index = _index(rows, labels, delay)
    # Remove end-of-window decisions regardless of realized exit time, so early
    # stops cannot survive near a cutoff simply because time stops would be censored.
    embargo_ms = 300_000 + 2 * delay + 3 * age
    cost_evidence = _execution_assumptions(meta, folds, delay)
    fold_calendars = _evaluation_days(meta, folds)
    ea = _optional_ea(ea_path, ea_sha, dataset_digest, cost_evidence, folds, meta['classification'])
    strategy_source = getsource(proto_sweep_reversal)
    for source in (strategy_source, getsource(structural_reference), getsource(_filtered),
                   getsource(quote_reversal_reference)):
        if not static_safety_check(source)['passed']:
            raise ValueError('Sweep function failed static safety')
    frozen_inputs = dict(dataset_sha256=dataset_digest, fold_plan_sha256=_digest([asdict(f) for f in folds]),
                         selection_sha256=sha256_file(Path(__file__)), strategy_sha256=sha256_text(strategy_source),
                         strategy_module_sha256=sha256_file(Path(strategy_miner.__file__)),
                         existing_ea_sha256=ea_sha, label_embargo_ms=embargo_ms)
    output.mkdir(parents=False, exist_ok=False)
    summaries = []
    trades_by_arm = defaultdict(list)
    scored_days = set()
    with (output / 'fold_ledger.jsonl').open('x', encoding='utf-8') as ledger:
        for fold, calendar in fold_calendars:
            train_rows, train_labels, purged = _window(rows, index, fold.train_start_ms, fold.train_end_ms, embargo_ms)
            # Selection never receives later features, carries no later labels across the boundary,
            # and the immutable selected rule is persisted before this fold scores its OOS window.
            check = causal_perturbation_check(lambda rs: _filtered(rs, FrozenRule()),
                                              train_rows, require_cutpoints=True)
            chosen, trials = _select(train_rows, train_labels) if check['passed'] else (None, [])
            proof = {
                **frozen_inputs, 'fold': asdict(fold), 'purged_train_labels': purged,
                'status': 'RULE_FROZEN' if chosen else 'NO_RULE',
                'train_feature_rows': len(train_rows), 'train_causal_check': check,
                'train_trials': trials, 'frozen_rule': asdict(chosen) if chosen else None,
            }
            proof_sha = _digest(proof)
            ledger.write(json.dumps({'freeze_sha256': proof_sha, **proof}, sort_keys=True, allow_nan=False) + '\n')
            ledger.flush()

            test_rows, test_labels, test_purge = _window(rows, index, fold.test_start_ms, fold.test_end_ms, embargo_ms)
            filled, scores = _score_fold(test_rows, test_labels, index, chosen)
            days = set(calendar)
            for arm, trades in filled.items():
                if any(t['day'] not in days for t in trades):
                    raise ValueError('Trade day absent from the micro export calendar')
                trades_by_arm[arm].extend(trades)
            scored_days.update(days)
            summaries.append(dict(fold=asdict(fold), freeze_sha256=proof_sha, rule_selected=chosen is not None,
                                  trading_days=len(calendar), purged_oos_labels=test_purge,
                                  **{f'{arm}_oos': score for arm, score in scores.items()}))
    return _write_report(output, meta, dataset_digest, cost_evidence, summaries, trades_by_arm, sorted(scored_days), ea)


def _write_report(output, meta, dataset_digest, cost_evidence, summaries, trades_by_arm, days, ea):
    candidate = _aggregate_scores(trades_by_arm['candidate'], summaries, 'candidate')
    reference = _aggregate_scores(trades_by_arm['structural_reference'], summaries, 'structural_reference')
    quote_reference = _aggregate_scores(trades_by_arm['quote_reversal_reference'], summaries, 'quote_reversal_reference')
    seed, draws = meta['plan'].get('seed', 1729), meta['plan'].get('draws', 2_000)
    paired = {}
    for arm, score in (('structural_reference', reference), ('quote_reversal_reference', quote_reference)):
        daily = _paired_days(days, trades_by_arm['candidate'], trades_by_arm[arm])
        paired[arm] = _paired_comparison(daily, score['signals'], seed, draws)
    reasons = ['INDEPENDENT_HOLDOUT_NOT_READ', 'EXECUTION_COSTS_NOT_INDEPENDENTLY_VERIFIED']
    if meta['classification'] == 'SYNTHETIC':
        reasons.append('SYNTHETIC_DATA_ONLY')
    if ea is None:
        reasons.append('TRUE_EA_BASELINE_MISSING')
    if any(not f['rule_selected'] for f in summaries):
        reasons.append('NOT_ALL_FOLDS_SELECTED_A_RULE')
    stats = candidate['stress_bps']
    if stats['trades'] < MIN_DEV_OOS_TRADES or stats['active_utc_days'] < MIN_DEV_OOS_UTC_DAYS:
        reasons.append('THIN_DEV_OOS_EVIDENCE')
    if (stats['mean_bps_excluding_best_5pct_utc_days'] or 0) <= 0:
        reasons.append('NON_POSITIVE_STRESS_WITHOUT_BEST_UTC_DAYS')
    stress_pair = paired['structural_reference']['cost_scenarios']['stress_bps']
    if (stress_pair['daily_delta_bps'] or 0) <= 0:
        reasons.append('NON_POSITIVE_PAIRED_STRESS_UPLIFT')
    if stress_pair['daily_delta_ci95_bps'] is None:
        reasons.append('INSUFFICIENT_ACTIVE_DAY_BLOCKS')
    elif stress_pair['daily_delta_ci95_bps'][0] <= 0:
        reasons.append('PAIRED_STRESS_INTERVAL_INCLUDES_NO_UPLIFT')
    if ea is not None:
        ea = [dict(t, day=datetime.fromtimestamp(t['entry_ms'] / 1000, timezone.utc).date().isoformat()) for t in ea]
    report = {
        'classification': meta['classification'], 'status': 'INSUFFICIENT_EVIDENCE',
        'scope': 'DEVELOPMENT_OOS_ONLY', 'family': FAMILY, 'dataset_sha256': dataset_digest,
        'execution_cost_evidence': cost_evidence, 'development_folds': summaries,
        'candidate_oos': candidate,
        'structural_reference_oos': reference,
        'quote_reversal_reference_oos': quote_reference,
        'candidate_signal_coverage': candidate['signals'] / reference['signals'] if reference['signals'] else None,
        'paired_development_comparison': paired,
        'structural_reference_is_existing_ea': False,
        'existing_ea_oos': None if ea is None else {key: _metrics(ea, key) for key in BPS_KEYS},
        'existing_ea_comparability': 'MISSING' if ea is None else 'DECLARED_BY_FROZEN_INPUT_ONLY',
        'blocking_reasons': reasons,
    }
    with (output / 'report.json').open('x', encoding='utf-8') as f:
        json.dump(report, f, indent=2, sort_keys=True, allow_nan=False)
        f.write('\n')
    return report


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('parquet_dir', type=Path)
    parser.add_argument('fold_plan', type=Path)
    parser.add_argument('output_dir', type=Path)
    parser.add_argument('--ea-baseline', type=Path)
    parser.add_argument('--ea-sha256')
    args = parser.parse_args(argv)
    run(args.parquet_dir, args.fold_plan, args.output_dir, args.ea_baseline, args.ea_sha256)
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
