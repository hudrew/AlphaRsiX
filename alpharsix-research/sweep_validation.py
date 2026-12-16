"""Offline XAUUSD sweep/reclaim pilot; inner OOS within TRAIN, never independent HOLDOUT."""
from __future__ import annotations

import argparse
import hashlib
from collections import defaultdict
from dataclasses import asdict, dataclass
from datetime import datetime, timezone
import json
import math
from pathlib import Path

import pyarrow.parquet as pq

from factor_harness import causal_perturbation_check, static_safety_check
from io_utils import read_json_utf8, sha256_file, sha256_text
from strategy_miner import compute_eratio, proto_sweep_reversal, replay_non_overlapping
from inspect import getsource

FAMILY = 'sweep_reversal'
SYMBOL = 'XAUUSD'
ENTRY_HORIZON = 'S180'
EXIT_HORIZON = 'SCALP_ASYM'
MIN_TRAIN_TRADES = 15
MIN_TRAIN_UTC_DAYS = 3
MIN_DEV_OOS_TRADES = 30
MIN_DEV_OOS_UTC_DAYS = 5
# Predeclared two points on one axis; leave all other axes fixed.
RECLAIM_CANDIDATES = (0.60, 0.75)
BPS_KEYS = ('normal_bps', 'stress_bps')


@dataclass(frozen=True)
class Fold:
    train_start_ms: int
    train_end_ms: int
    test_start_ms: int
    test_end_ms: int


@dataclass(frozen=True)
class FrozenRule:
    min_reclaim: float
    max_spread_atr: float = 0.25
    min_imb_10s: float = 0.25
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


def _index(rows, labels):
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
        index[key] = label
    return index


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
    """Same event and exit, but without the reclaim/imbalance/velocity/spread filters."""
    return {r['row_id']: (1 if r['trigger_type'] == 'SWEEP_LOW' else -1)
            for r in rows if r['trigger_type'] in {'SWEEP_LOW', 'SWEEP_HIGH'}
            and r['warmup_ready'] and not r['execution_halt']}


def _filtered(rows, rule):
    base = structural_reference(rows)
    return {rid: d for rid, d in proto_sweep_reversal(rows, **asdict(rule)).items() if base.get(rid) == d}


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
        'max_trade_path_drawdown_bps': round(drawdown, 6),
        'dropped_best_utc_days': sorted(dropped),
        'mean_bps_excluding_best_5pct_utc_days': round(sum(remaining) / len(remaining), 6) if remaining else None,
    }


def _score(rows, labels, signals):
    trades = replay_non_overlapping(rows, signals, labels, EXIT_HORIZON)
    return trades, {
        'signals': len(signals), 'e_ratio': compute_eratio(signals, labels, ENTRY_HORIZON),
        **{key: _metrics(trades, key) for key in BPS_KEYS},
    }


def _select(rows, labels):
    ledger = []
    best = None
    for value in RECLAIM_CANDIDATES:
        rule = FrozenRule(value)
        signals = _filtered(rows, rule)
        _, score = _score(rows, labels, signals)
        stress = score['stress_bps']
        eligible = (stress['trades'] >= MIN_TRAIN_TRADES and stress['active_utc_days'] >= MIN_TRAIN_UTC_DAYS and
                    stress['mean_bps'] > 0 and (score['e_ratio']['e_ratio'] or 0) >= 1.12)
        row = {'rule': asdict(rule), 'eligible': eligible, 'train_metrics': score}
        ledger.append(row)
        if eligible and (best is None or stress['mean_bps'] > best[0]):
            best = (stress['mean_bps'], rule)
    return (None if best is None else best[1]), ledger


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
    if not isinstance(data, dict) or data.get('classification', classification) != classification:
        raise ValueError('Existing EA replay classification mismatch')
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


def run(root, fold_plan, output, ea_path=None, ea_sha=None):
    root, output = Path(root), Path(output)
    folds = _folds(read_json_utf8(fold_plan))
    meta, dataset_digest, rows, labels = _read_input(root)
    index = _index(rows, labels)
    chronological_bound = meta.get('training_window')
    if meta['classification'] == 'TRAIN':
        if (not isinstance(chronological_bound, dict) or not _int_ms(chronological_bound.get('start_ms')) or
                not _int_ms(chronological_bound.get('end_ms')) or
                any(not chronological_bound['start_ms'] <= f.train_start_ms < f.test_end_ms
                        <= chronological_bound['end_ms'] for f in folds) or
                any(not chronological_bound['start_ms'] <= r['signal_available_ms']
                        < chronological_bound['end_ms'] for r in rows)):
            raise ValueError('TRAIN requires declared bounds containing all requested folds and feature timestamps')
    plan = meta['plan']
    delay = plan.get('delayMs', 250 if meta['classification'] == 'SYNTHETIC' else None)
    age = plan.get('maxAgeMs', 5_000 if meta['classification'] == 'SYNTHETIC' else None)
    if type(delay) is not int or delay < 0 or not _int_ms(age):
        raise ValueError('Explicit execution delay and quote max-age are required for fold embargo')
    # Remove end-of-window decisions regardless of realized exit time, so early
    # stops cannot survive near a cutoff simply because time stops would be censored.
    embargo_ms = 300_000 + delay + 2 * age
    cost_evidence = meta.get('execution_cost_evidence') or {'status': 'UNCALIBRATED'}
    ea = _optional_ea(ea_path, ea_sha, dataset_digest, cost_evidence, folds, meta['classification'])
    selection_code_sha = sha256_file(Path(__file__))
    strategy_source = getsource(proto_sweep_reversal)
    for source in (strategy_source, getsource(structural_reference), getsource(_filtered)):
        if not static_safety_check(source)['passed']:
            raise ValueError('Sweep function failed static safety')
    output.mkdir(parents=False, exist_ok=False)
    summaries = []
    frozen_acc, reference_acc = [], []
    with (output / 'fold_ledger.jsonl').open('x', encoding='utf-8') as ledger:
        for fold in folds:
            train_rows, train_labels, purged = _window(rows, index, fold.train_start_ms, fold.train_end_ms, embargo_ms)
            # Selection never receives later features, carries no later labels across the boundary,
            # and the immutable selected rule is persisted before this fold scores its OOS window.
            check = causal_perturbation_check(lambda rs: _filtered(rs, FrozenRule(RECLAIM_CANDIDATES[0])),
                                              train_rows, require_cutpoints=True)
            chosen, trials = _select(train_rows, train_labels) if check['passed'] else (None, [])
            proof = {
                'fold': asdict(fold), 'dataset_sha256': dataset_digest,
                'fold_plan_sha256': _digest([asdict(f) for f in folds]),
                'selection_sha256': selection_code_sha, 'strategy_sha256': sha256_text(strategy_source),
                'existing_ea_sha256': ea_sha, 'purged_train_labels': purged, 'label_embargo_ms': embargo_ms, 'status': 'RULE_FROZEN' if chosen else 'NO_RULE',
                'train_feature_rows': len(train_rows), 'train_causal_check': check,
                'train_trials': trials, 'frozen_rule': asdict(chosen) if chosen else None,
            }
            proof_sha = _digest(proof)
            ledger.write(json.dumps({'freeze_sha256': proof_sha, **proof}, sort_keys=True, allow_nan=False) + '\n')
            ledger.flush()

            test_rows, test_labels, test_purge = _window(rows, index, fold.test_start_ms, fold.test_end_ms, embargo_ms)
            reference_trades, reference = _score(test_rows, test_labels, structural_reference(test_rows))
            reference_acc.extend(reference_trades)
            candidate = None
            if chosen:
                candidate_trades, candidate = _score(test_rows, test_labels, _filtered(test_rows, chosen))
                frozen_acc.extend(candidate_trades)
            summaries.append(dict(fold=asdict(fold), freeze_sha256=proof_sha, candidate_oos=candidate,
                                  structural_reference_oos=reference, purged_oos_labels=test_purge))
    aggregate = {key: _metrics(frozen_acc, key) for key in BPS_KEYS}
    reasons = ['INDEPENDENT_HOLDOUT_NOT_READ', 'EXECUTION_COSTS_NOT_INDEPENDENTLY_VERIFIED']
    if meta['classification'] == 'SYNTHETIC':
        reasons.append('SYNTHETIC_DATA_ONLY')
    if ea is None:
        reasons.append('TRUE_EA_BASELINE_MISSING')
    if any(f['candidate_oos'] is None for f in summaries):
        reasons.append('NOT_ALL_FOLDS_SELECTED_A_RULE')
    stats = aggregate['stress_bps']
    if stats['trades'] < MIN_DEV_OOS_TRADES or stats['active_utc_days'] < MIN_DEV_OOS_UTC_DAYS:
        reasons.append('THIN_DEV_OOS_EVIDENCE')
    if (stats['mean_bps_excluding_best_5pct_utc_days'] or 0) <= 0:
        reasons.append('NON_POSITIVE_STRESS_WITHOUT_BEST_UTC_DAYS')
    if ea is not None:
        ea = [dict(t, day=datetime.fromtimestamp(t['entry_ms'] / 1000, timezone.utc).date().isoformat()) for t in ea]
    report = {
        'classification': meta['classification'], 'status': 'INSUFFICIENT_EVIDENCE',
        'scope': 'DEVELOPMENT_OOS_ONLY', 'family': FAMILY, 'dataset_sha256': dataset_digest,
        'execution_cost_evidence': cost_evidence, 'development_folds': summaries,
        'candidate_oos': aggregate,
        'structural_reference_oos': {key: _metrics(reference_acc, key) for key in BPS_KEYS},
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
