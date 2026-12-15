"""L1 sub-second wide-table Parquet materializer & plugin factor harness (09 §3.1 / 10 §4).

Usage:
    uv run --frozen python factor_harness.py materialize JAVA_WIDE_DIR PARQUET_DIR
    uv run --frozen python factor_harness.py eval PARQUET_DIR --plugin mtf_01 --horizon M5x3 --trials-log trials_log.jsonl
"""
import argparse
import ast
from collections import defaultdict
import datetime as dt
import json
import math
from pathlib import Path
from statistics import correlation
import time

import pyarrow as pa
import pyarrow.parquet as pq
from io_utils import sha256_file as _sha256_file, sha256_text as _sha256_text, write_json_utf8 as _write_json
from statistics_alpha import analyze, continuous, ranks, walk_forward

ALLOWED_CLASSIFICATIONS = {'SYNTHETIC', 'TRAIN'}

FORBIDDEN_IMPORTS = {
    'os', 'sys', 'subprocess', 'socket', 'http', 'urllib', 'requests',
    'pathlib', 'shutil', 'ctypes', 'importlib', 'pickle', 'builtins',
}
FORBIDDEN_CALLS = {'open', 'eval', 'exec', 'compile', '__import__', 'getattr', 'setattr', 'delattr'}
FORBIDDEN_ATTRS = {'bfill', 'backfill'}

IMMUTABLE_IDENTITY_KEYS = {
    'row_id', 'instrument_id', 'timeframe', 'feature_set',
    'bar_open_ms', 'bar_close_ms', 'signal_available_ms', 'max_input_available_ms',
    'decision_seq', 'h1_close_ms',
}


def _read_jsonl(path: Path):
    rows = []
    with path.open('r', encoding='utf-8') as f:
        for line in f:
            line = line.strip()
            if line:
                rows.append(json.loads(line))
    return rows


def _write_parquet(path: Path, rows):
    if not rows:
        pq.write_table(pa.table({'empty': pa.array([], type=pa.int64())}), path)
        return
    columns = {}
    for key in rows[0]:
        values = [r.get(key) for r in rows]
        if key.endswith('_ms') or key in ('decision_seq', 'tick_count', 'rollover_days',
                                          'direction', 'micro_align', 'intraday_align',
                                          'macro_align', 'overall_align', 'factor_mtf') or key.endswith('_direction'):
            columns[key] = pa.array(values, type=pa.int64())
        elif key in ('execution_halt', 'warmup_ready', 'is_first_hvt_entry', 'boll_squeeze'):
            columns[key] = pa.array(values, type=pa.bool_())
        elif any(isinstance(v, float) for v in values):
            columns[key] = pa.array([None if v is None else float(v) for v in values], type=pa.float64())
        else:
            columns[key] = pa.array(values)
    pq.write_table(pa.table(columns), path, compression='zstd')


def materialize_wide_tables(java_wide_dir: Path, dest_dir: Path):
    """Verify Java wide JSONL artifacts and materialize compressed typed Parquet tables."""
    java_wide_dir = Path(java_wide_dir)
    dest_dir = Path(dest_dir)
    manifest = json.loads((java_wide_dir / 'wide_manifest.json').read_text(encoding='utf-8'))
    if manifest.get('schema') != 1 or manifest.get('kind') != 'WIDE_BASE_TABLES':
        raise ValueError('Invalid wide_manifest.json schema or kind')
    classification = manifest.get('classification')
    if classification not in ALLOWED_CLASSIFICATIONS:
        raise PermissionError(f'HOLDOUT_ACCESS_FORBIDDEN: classification={classification}')

    files = manifest.get('files') or {}
    for fname in ('base_features.jsonl', 'base_labels.jsonl'):
        fpath = java_wide_dir / fname
        if not fpath.is_file() or fpath.is_symlink():
            raise ValueError(f'Missing or symlink wide file: {fname}')
        if _sha256_file(fpath) != files.get(fname):
            raise ValueError(f'SHA-256 mismatch for {fname}')

    features = _read_jsonl(java_wide_dir / 'base_features.jsonl')
    labels = _read_jsonl(java_wide_dir / 'base_labels.jsonl')
    if len(features) != manifest.get('feature_rows') or len(labels) != manifest.get('label_rows'):
        raise ValueError('Row count mismatch against wide_manifest.json')

    seen_rows = set()
    last_seq_by_symbol = {}
    for r in features:
        rid = r['row_id']
        if rid in seen_rows:
            raise ValueError(f'Duplicate feature row_id: {rid}')
        seen_rows.add(rid)
        if r['signal_available_ms'] < r['bar_close_ms'] or r['max_input_available_ms'] > r['signal_available_ms']:
            raise ValueError(f'Causal timestamp violation on {rid}')
        sym = r['instrument_id']
        prev_seq = last_seq_by_symbol.get(sym, 0)
        if r['decision_seq'] <= prev_seq:
            raise ValueError(f'Non-monotonic decision_seq for {sym} on {rid}')
        last_seq_by_symbol[sym] = r['decision_seq']

    seen_labels = set()
    for l in labels:
        lkey = (l['row_id'], l['horizon'], l['direction'])
        if lkey in seen_labels:
            raise ValueError(f'Duplicate label key: {lkey}')
        if l['row_id'] not in seen_rows:
            raise ValueError(f'Orphan label row_id: {l["row_id"]}')
        seen_labels.add(lkey)

    dest_dir.mkdir(parents=True, exist_ok=True)
    feat_pq = dest_dir / 'base_features.parquet'
    lbl_pq = dest_dir / 'base_labels.parquet'
    _write_parquet(feat_pq, features)
    _write_parquet(lbl_pq, labels)

    meta = dict(
        schema=1,
        kind='WIDE_BASE_TABLES_PARQUET',
        classification=classification,
        universe_scope=manifest['universe_scope'],
        plan_file=manifest['plan_file'],
        plan=manifest['plan'],
        session=manifest['session'],
        trading_days=manifest.get('trading_days', []),
        horizons=manifest['horizons'],
        feature_rows=len(features),
        label_rows=len(labels),
        source_manifest_sha256=_sha256_file(java_wide_dir / 'wide_manifest.json'),
    )
    _write_json(dest_dir / 'wide_meta.json', meta)
    checksums = {
        'base_features.parquet': _sha256_file(feat_pq),
        'base_labels.parquet': _sha256_file(lbl_pq),
        'wide_meta.json': _sha256_file(dest_dir / 'wide_meta.json'),
    }
    _write_json(dest_dir / 'wide_checksums.json', checksums)
    return meta


def static_safety_check(source_code: str):
    """AST static sandbox check blocking IO/network/dynamic execution and explicit lookahead patterns."""
    violations = []
    try:
        tree = ast.parse(source_code)
    except SyntaxError as exc:
        return dict(passed=False, violations=[f'SYNTAX_ERROR:{exc.msg}'])

    for node in ast.walk(tree):
        if isinstance(node, ast.Import):
            for alias in node.names:
                root_mod = alias.name.split('.')[0]
                if root_mod in FORBIDDEN_IMPORTS:
                    violations.append(f'FORBIDDEN_IMPORT:{root_mod}')
        elif isinstance(node, ast.ImportFrom):
            root_mod = (node.module or '').split('.')[0]
            if root_mod in FORBIDDEN_IMPORTS:
                violations.append(f'FORBIDDEN_IMPORT:{root_mod}')
        elif isinstance(node, ast.Call):
            if isinstance(node.func, ast.Name) and node.func.id in FORBIDDEN_CALLS:
                violations.append(f'FORBIDDEN_CALL:{node.func.id}')
            elif isinstance(node.func, ast.Attribute):
                attr = node.func.attr
                if attr in FORBIDDEN_ATTRS:
                    violations.append(f'FORBIDDEN_LOOKAHEAD_ATTR:{attr}')
                if attr == 'shift' and node.args:
                    arg0 = node.args[0]
                    if isinstance(arg0, ast.UnaryOp) and isinstance(arg0.op, ast.USub):
                        violations.append('FORBIDDEN_NEGATIVE_SHIFT')
                    elif isinstance(arg0, ast.Constant) and isinstance(arg0.value, (int, float)) and arg0.value < 0:
                        violations.append('FORBIDDEN_NEGATIVE_SHIFT')
    return dict(passed=len(violations) == 0, violations=sorted(set(violations)))


def _values_equal(a, b) -> bool:
    if type(a) is not type(b):
        if isinstance(a, (int, float)) and isinstance(b, (int, float)) and not isinstance(a, bool) and not isinstance(b, bool):
            if math.isnan(a) and math.isnan(b):
                return True
            return a == b
        return False
    if isinstance(a, float):
        return (math.isnan(a) and math.isnan(b)) or a == b
    if isinstance(a, dict):
        return a.keys() == b.keys() and all(_values_equal(a[k], b[k]) for k in a)
    if isinstance(a, (list, tuple)):
        return len(a) == len(b) and all(_values_equal(x, y) for x, y in zip(a, b))
    return a == b


def _perturb_row(row, flip_idx):
    out = dict(row)
    spike = 1e9 if (flip_idx % 2 == 0) else -1e9
    for k, v in row.items():
        if k in IMMUTABLE_IDENTITY_KEYS:
            continue
        if isinstance(v, bool):
            out[k] = not v
        elif isinstance(v, int):
            out[k] = -v if v != 0 else (1 if flip_idx % 2 == 0 else -1)
        elif isinstance(v, float):
            out[k] = spike
        elif isinstance(v, str):
            out[k] = 'HALT' if v != 'HALT' else 'LOW_VOL_RANGE'
    return out


def causal_perturbation_check(factor_fn, feature_rows, num_cutpoints=3, *, require_cutpoints=False):
    """09 §2.1 / AT19 automatic causal perturbation self-check.

    Picks up to `num_cutpoints` timestamps T per symbol, overwrites all feature columns for
    t > T with extreme adversarial spikes, re-runs `factor_fn`, and asserts bit-for-bit
    identical outputs for every row with t <= T.
    """
    by_symbol = defaultdict(list)
    for row in feature_rows:
        by_symbol[row['instrument_id']].append(row)

    cutpoints_checked = 0
    for symbol in sorted(by_symbol):
        rows = sorted(by_symbol[symbol], key=lambda r: (r['signal_available_ms'], r['decision_seq']))
        if len(rows) < 4 or rows[0]['signal_available_ms'] == rows[-1]['signal_available_ms']:
            if require_cutpoints:
                return dict(passed=False, cutpoints_checked=cutpoints_checked,
                            reason='INSUFFICIENT_CAUSAL_CUTPOINTS', instrument_id=symbol)
            continue
        baseline = factor_fn(rows)
        if not isinstance(baseline, dict):
            return dict(passed=False, cutpoints_checked=cutpoints_checked,
                        reason='INVALID_FACTOR_OUTPUT_TYPE')
        indices = sorted({max(1, min(len(rows) - 2, int(len(rows) * frac)))
                          for frac in (0.25, 0.50, 0.75)})[:num_cutpoints]
        if require_cutpoints and not any(rows[i]['signal_available_ms'] < rows[-1]['signal_available_ms']
                                         for i in indices):
            return dict(passed=False, cutpoints_checked=cutpoints_checked,
                        reason='INSUFFICIENT_CAUSAL_CUTPOINTS', instrument_id=symbol)
        for cut_idx in indices:
            cutoff_ms = rows[cut_idx]['signal_available_ms']
            if cutoff_ms == rows[-1]['signal_available_ms']:
                continue
            perturbed_rows = [
                _perturb_row(r, idx) if r['signal_available_ms'] > cutoff_ms else dict(r)
                for idx, r in enumerate(rows)
            ]
            perturbed_out = factor_fn(perturbed_rows)
            cutpoints_checked += 1
            for r in rows:
                if r['signal_available_ms'] <= cutoff_ms:
                    rid = r['row_id']
                    in_base = rid in baseline
                    in_pert = rid in perturbed_out
                    if in_base != in_pert or (in_base and not _values_equal(baseline[rid], perturbed_out[rid])):
                        return dict(
                            passed=False,
                            cutpoints_checked=cutpoints_checked,
                            reason='FUTURE_LEAKAGE_DETECTED',
                            first_leakage=dict(
                                instrument_id=symbol,
                                cutoff_ms=cutoff_ms,
                                leaked_row_id=rid,
                                leaked_signal_ms=r['signal_available_ms'],
                            ),
                        )
    if require_cutpoints and not cutpoints_checked:
        return dict(passed=False, cutpoints_checked=0, reason='INSUFFICIENT_CAUSAL_CUTPOINTS')
    return dict(passed=True, cutpoints_checked=cutpoints_checked, reason='')


def append_trial_log(trials_log_path: Path, entry: dict) -> dict:
    """Append-only unalterable trial ledger (09 §4.1). Computes cumulative trial count N & Bonferroni penalty."""
    trials_log_path = Path(trials_log_path)
    trials_log_path.parent.mkdir(parents=True, exist_ok=True)
    with trials_log_path.open('a+', encoding='utf-8') as f:
        try:
            import fcntl
            fcntl.flock(f.fileno(), fcntl.LOCK_EX)
        except ImportError:
            pass
        try:
            f.seek(0)
            existing = sum(1 for line in f if line.strip())
            trial_index = existing + 1
            record = dict(entry)
            record['trial_index'] = trial_index
            record['total_trials_n'] = trial_index
            record['logged_at_utc'] = dt.datetime.now(dt.timezone.utc).isoformat().replace('+00:00', 'Z')
            raw_p = record.get('best_raw_p')
            record['penalized_p'] = min(1.0, raw_p * trial_index) if raw_p is not None else None
            f.seek(0, 2)
            f.write(json.dumps(record, ensure_ascii=False, allow_nan=False, sort_keys=True) + '\n')
            f.flush()
            return record
        finally:
            try:
                import fcntl
                fcntl.flock(f.fileno(), fcntl.LOCK_UN)
            except ImportError:
                pass


def _rank_corr_abs(xs, ys) -> float | None:
    pairs = [(x, y) for x, y in zip(xs, ys)
             if x is not None and y is not None and math.isfinite(x) and math.isfinite(y)]
    if len(pairs) < 3:
        return None
    ax = [a for a, _ in pairs]
    ay = [b for _, b in pairs]
    if len(set(ax)) < 2 or len(set(ay)) < 2:
        return None
    return abs(correlation(ranks(ax), ranks(ay)))


def evaluate_factor(wide_dir: Path, factor_fn, factor_name: str, mode='EVENT', horizon='M5x3',
                    trials_log: Path = None, parent_id=None, source_code: str = None,
                    existing_factor_scores=None, require_causal_cutpoints=False):
    """Evaluate a plugin factor on frozen Parquet wide tables in < 1-5s with mandatory causal guard."""
    t_start = time.monotonic()
    wide_dir = Path(wide_dir)
    meta = json.loads((wide_dir / 'wide_meta.json').read_text(encoding='utf-8'))
    classification = meta.get('classification')
    if classification not in ALLOWED_CLASSIFICATIONS:
        raise PermissionError(f'HOLDOUT_ACCESS_FORBIDDEN: classification={classification}')

    code_hash = _sha256_text(source_code if source_code is not None else f'builtin:{factor_name}:{mode}')

    if source_code is not None:
        sec = static_safety_check(source_code)
        if not sec['passed']:
            res = dict(
                factor_name=factor_name, mode=mode, horizon=horizon, code_hash=code_hash,
                parent_id=parent_id, classification=classification,
                causal_check_passed=False, static_safety=sec,
                reject_reason='STATIC_SAFETY_VIOLATION', elapsed_ms=round((time.monotonic() - t_start) * 1000, 2),
            )
            if trials_log is not None:
                res['trial_record'] = append_trial_log(trials_log, res)
            return res

    features = pq.read_table(wide_dir / 'base_features.parquet').to_pylist()
    causal = causal_perturbation_check(factor_fn, features, require_cutpoints=require_causal_cutpoints)
    if not causal['passed']:
        res = dict(
            factor_name=factor_name, mode=mode, horizon=horizon, code_hash=code_hash,
            parent_id=parent_id, classification=classification,
            causal_check_passed=False, causal_check=causal,
            reject_reason=causal.get('reason', 'FUTURE_LEAKAGE_DETECTED'),
            elapsed_ms=round((time.monotonic() - t_start) * 1000, 2),
        )
        if trials_log is not None:
            res['trial_record'] = append_trial_log(trials_log, res)
        return res

    labels_list = pq.read_table(wide_dir / 'base_labels.parquet').to_pylist()
    label_index = {(l['row_id'], l['horizon'], l['direction']): l for l in labels_list}

    by_symbol_features = defaultdict(list)
    for row in features:
        by_symbol_features[row['instrument_id']].append(row)

    plan = meta['plan']
    all_days = meta.get('trading_days') or None

    if mode == 'EVENT':
        rows_by_sym, excluded_by_sym = {}, {}
        for symbol in sorted(by_symbol_features):
            sym_feats = sorted(by_symbol_features[symbol], key=lambda r: (r['signal_available_ms'], r['decision_seq']))
            decisions = factor_fn(sym_feats)
            rows_by_sym[symbol] = []
            excluded_by_sym[symbol] = []
            for frow in sym_feats:
                dec = decisions.get(frow['row_id'])
                if dec is None:
                    continue
                if isinstance(dec, dict) and dec.get('reason_code'):
                    excluded_by_sym[symbol].append(dec['reason_code'])
                    continue
                direction = dec['direction']
                group = dec.get('group', 'B')
                lbl = label_index.get((frow['row_id'], horizon, direction))
                if lbl is None:
                    excluded_by_sym[symbol].append('MISSING_LABEL')
                    continue
                if lbl['status'] != 'OK':
                    excluded_by_sym[symbol].append(lbl['reason_code'])
                    continue
                prev_c = frow.get('prev_m5_close')
                if prev_c is None:
                    mom_sign = None
                else:
                    diff = frow['close'] - prev_c
                    mom_sign = 1 if diff > 0 else (-1 if diff < 0 else 0)
                rows_by_sym[symbol].append(dict(
                    sample_id=frow['row_id'],
                    group=group,
                    direction=direction,
                    decision_seq=frow['decision_seq'],
                    mom_sign=mom_sign,
                    rev=dec.get('score', frow['factor_rev']),
                    mid_return=lbl['mid_return'],
                    market_return=lbl['forward_return'] * direction,
                    entry_ms=lbl['entry_ms'],
                    exit_ms=lbl['exit_ms'],
                    label_available_ms=lbl['label_available_ms'],
                    day=frow['signal_available_ms'] // 86_400_000,
                    NORMAL=lbl['normal_bps'],
                    STRESS=lbl['stress_bps'],
                    ZERO=lbl['zero_bps'],
                ))
        analysis, _ = analyze(rows_by_sym, excluded_by_sym, plan, all_days=all_days, classification=classification)
        p_vals = [v['p'] for v in analysis.values() if v.get('p') is not None]
        best_raw_p = min(p_vals) if p_vals else None
        out = dict(
            factor_name=factor_name, mode=mode, horizon=horizon, code_hash=code_hash,
            parent_id=parent_id, classification=classification,
            universe_scope=meta['universe_scope'],
            causal_check_passed=True, causal_check=causal,
            best_raw_p=best_raw_p,
            results=analysis,
            reject_reason='',
            elapsed_ms=round((time.monotonic() - t_start) * 1000, 2),
        )
    elif mode == 'CONTINUOUS':
        per_symbol = {}
        all_scores = {}
        for symbol in sorted(by_symbol_features):
            sym_feats = sorted(by_symbol_features[symbol], key=lambda r: (r['signal_available_ms'], r['decision_seq']))
            scores = factor_fn(sym_feats)
            wf_rows = []
            for frow in sym_feats:
                val = scores.get(frow['row_id'])
                if val is None or not math.isfinite(val):
                    continue
                lbl = label_index.get((frow['row_id'], horizon, 1))
                if lbl is None or lbl['status'] != 'OK' or lbl['mid_return'] is None:
                    continue
                all_scores[frow['row_id']] = val
                wf_rows.append(dict(
                    rev=float(val),
                    mid_return=lbl['mid_return'],
                    market_return=lbl['mid_return'],
                    day=frow['signal_available_ms'] // 86_400_000,
                    label_available_ms=lbl['label_available_ms'],
                ))
            cont = continuous(((r['rev'], r['mid_return']) for r in wf_rows), return_basis='MID_PRICE_UNIFIED')
            days = sorted(set(all_days) | {r['day'] for r in wf_rows}) if all_days else sorted({r['day'] for r in wf_rows})
            folds = walk_forward({symbol: wf_rows}, days) if len(days) >= 2 else []
            per_symbol[symbol] = dict(continuous=cont, walk_forward_folds=len(folds))

        max_corr = None
        if existing_factor_scores:
            for _, other_map in existing_factor_scores.items():
                shared_ids = [rid for rid in all_scores if rid in other_map]
                c = _rank_corr_abs([all_scores[rid] for rid in shared_ids],
                                   [other_map[rid] for rid in shared_ids])
                if c is not None:
                    max_corr = c if max_corr is None else max(max_corr, c)

        out = dict(
            factor_name=factor_name, mode=mode, horizon=horizon, code_hash=code_hash,
            parent_id=parent_id, classification=classification,
            universe_scope=meta['universe_scope'],
            causal_check_passed=True, causal_check=causal,
            max_corr_existing=max_corr,
            results=per_symbol,
            reject_reason='',
            elapsed_ms=round((time.monotonic() - t_start) * 1000, 2),
        )
    else:
        raise ValueError(f'Unsupported mode: {mode}')

    if trials_log is not None:
        log_entry = {k: v for k, v in out.items() if k != 'results'}
        log_entry['symbols'] = sorted(out['results'].keys())
        out['trial_record'] = append_trial_log(trials_log, log_entry)
    return out


# ---------------- Built-in Reference Factor Plugins ----------------

def plugin_mtf_01(rows):
    """Exact ALPHA-001 MTF-01 reference plugin for zero-diff reconciliation with AlphaReplay."""
    out = {}
    for r in rows:
        if not r.get('is_first_hvt_entry'):
            continue
        reason = r.get('alpha001_reason_code') or ''
        if reason:
            out[r['row_id']] = dict(reason_code=reason)
            continue
        grp = {1: 'B', -1: 'C', 0: 'D'}[r['factor_mtf']]
        out[r['row_id']] = dict(direction=r['m5_direction'], group=grp, score=r['factor_rev'])
    return out


def plugin_rev_01(rows):
    """Reference continuous REV-01 plugin across all warmed-up non-HALT M5 bars."""
    out = {}
    for r in rows:
        if not r.get('warmup_ready') or r.get('execution_halt'):
            continue
        atr = r.get('m5_atr') or 0.0
        if atr <= 0:
            continue
        out[r['row_id']] = (r['vwap'] - r['close']) / atr
    return out


def plugin_ema_trend_gate(rows, *, adx_min=25):
    """Sample L1 exploratory event plugin: M5 EMA alignment + ADX > 25 gated by H1 direction."""
    out = {}
    for r in rows:
        if not r.get('warmup_ready') or r.get('execution_halt'):
            continue
        adx = r.get('m5_adx')
        if adx is None or not math.isfinite(adx) or adx <= adx_min:
            continue
        align = r.get('ema_alignment') or ''
        if align == 'BULLISH':
            d = 1
        elif align == 'BEARISH':
            d = -1
        else:
            continue
        h1_dir = r.get('h1_direction', 0)
        grp = 'B' if d * h1_dir == 1 else ('C' if d * h1_dir == -1 else 'D')
        out[r['row_id']] = dict(direction=d, group=grp, score=adx)
    return out


BUILTIN_PLUGINS = {
    'mtf_01': ('EVENT', plugin_mtf_01),
    'rev_01': ('CONTINUOUS', plugin_rev_01),
    'ema_trend_gate': ('EVENT', plugin_ema_trend_gate),
}


def main():
    parser = argparse.ArgumentParser(description='AlphaRsiX L1 wide-table materializer & plugin factor harness')
    sub = parser.add_subparsers(dest='cmd', required=True)

    p_mat = sub.add_parser('materialize', help='Convert Java wide JSONL output into typed Parquet')
    p_mat.add_argument('java_wide_dir')
    p_mat.add_argument('dest_dir')

    p_eval = sub.add_parser('eval', help='Evaluate a built-in factor plugin on Parquet wide tables')
    p_eval.add_argument('parquet_dir')
    p_eval.add_argument('--plugin', required=True, choices=sorted(BUILTIN_PLUGINS))
    p_eval.add_argument('--horizon', default='M5x3')
    p_eval.add_argument('--trials-log', default=None)
    p_eval.add_argument('--out', default=None)

    args = parser.parse_args()
    if args.cmd == 'materialize':
        meta = materialize_wide_tables(Path(args.java_wide_dir), Path(args.dest_dir))
        print(json.dumps(meta, ensure_ascii=False, indent=2, sort_keys=True))
    elif args.cmd == 'eval':
        mode, fn = BUILTIN_PLUGINS[args.plugin]
        res = evaluate_factor(
            Path(args.parquet_dir),
            fn,
            factor_name=args.plugin,
            mode=mode,
            horizon=args.horizon,
            trials_log=Path(args.trials_log) if args.trials_log else None,
        )
        rendered = json.dumps(res, ensure_ascii=False, indent=2, sort_keys=True) + '\n'
        if args.out:
            Path(args.out).write_text(rendered, encoding='utf-8')
        else:
            print(rendered)


if __name__ == '__main__':
    main()
