"""4-Tuple Short-Term & Ultra-Short-Term Native Strategy Miner (docs/v3.0/11).

Materializes `MicroTableExporter` JSONL outputs into Zstd Parquet and mines low-DOF (<= 4 params)
native short-term strategies across 4 orthogonal XAUUSD microstructure prototype families:
  1. `sweep_reversal`      : Liquidity sweep & fast reclaim reversal (1m-10m)
  2. `absorption_breakout` : Low-spread compression + high-efficiency quote push (1m-5m)
  3. `session_breakout`    : London/NY liquidity handover breakout + H1 alignment (10m-60m)
  4. `micro_exhaustion`    : Non-HALT extreme micro VWAP deviation + tick decay reversion (2m-15m)

Hard Anti-Overfitting Gates:
  - HOLDOUT firewall (`ALLOWED_CLASSIFICATIONS = {'SYNTHETIC', 'TRAIN'}`)
  - AST static safety + 3-cutpoint causal perturbation self-check (reused from `factor_harness.py`)
  - Gate 1: Entry purity via E-Ratio = Mean(MFE/ATR) / Mean(MAE/ATR)
  - Gate 2: Parameter neighborhood smoothness (+/-15% perturbation must not collapse)
  - Gate 3: Walk-Forward OOS stress expectancy + Top-5% best-day exclusion resilience
  - Gate 4: Orthogonality penalty against existing profitable strategy daily return series
  - Append-only `trials_log.jsonl` audit ledger with cumulative trial Bonferroni penalty

Usage:
    uv run --frozen python strategy_miner.py materialize JAVA_MICRO_DIR PARQUET_DIR
    uv run --frozen python strategy_miner.py mine PARQUET_DIR --trials-log trials.jsonl [--calibration cal.json]
"""
from __future__ import annotations

import argparse
from collections import defaultdict
import datetime as dt
from inspect import getsource
import json
import logging
import math
from pathlib import Path
from statistics import correlation
import textwrap
import time
from typing import Any, Callable

import pyarrow as pa
import pyarrow.compute as pc
import pyarrow.parquet as pq

from alpharsix_research.research_contracts import ALLOWED_CLASSIFICATIONS, causal_perturbation_check, static_safety_check
from alpharsix_research.factors.trial_ledger import append_trial_log
from alpharsix_research.replay.wide_arrow import read_label_index
from alpharsix_research.evaluation.slippage_calibrator import require_deal_classification
from alpharsix_research.evaluation.stress_gate import require_stress_coverage
from alpharsix_research.replay.prototype_arrow import build_neighbor_scorer
from alpharsix_research.io_utils import sha256_file, sha256_text, write_json_utf8

_LOG = logging.getLogger(__name__)

MICRO_IMMUTABLE_KEYS = frozenset({
    'row_id', 'instrument_id', 'trigger_type', 'feature_set',
    'bar_open_ms', 'bar_close_ms', 'signal_available_ms', 'max_input_available_ms',
    'decision_seq', 'utc_hour', 'utc_minute', 'session_code',
})


def _read_jsonl(path: Path) -> list[dict[str, Any]]:
    rows = []
    with path.open('r', encoding='utf-8') as f:
        for line in f:
            line = line.strip()
            if line:
                rows.append(json.loads(line))
    return rows


def _write_parquet(path: Path, rows: list[dict[str, Any]]) -> None:
    if not rows:
        pq.write_table(pa.table({'empty': pa.array([], type=pa.int64())}), path)
        return
    columns = {}
    int_keys = {
        'decision_seq', 'utc_hour', 'utc_minute', 'tick_count_10s', 'tick_count_30s',
        'micro_align', 'intraday_align', 'macro_align', 'overall_align',
        'direction', 'rollover_days',
    }
    bool_keys = {'execution_halt', 'warmup_ready', 'boll_squeeze', 'filled'}
    for key in rows[0]:
        values = [r.get(key) for r in rows]
        if key.endswith('_ms') or key.endswith('_direction') or key in int_keys:
            columns[key] = pa.array(values, type=pa.int64())
        elif key in bool_keys:
            columns[key] = pa.array(values, type=pa.bool_())
        elif any(isinstance(v, float) for v in values):
            columns[key] = pa.array([None if v is None else float(v) for v in values], type=pa.float64())
        else:
            columns[key] = pa.array(values)
    pq.write_table(pa.table(columns), path, compression='zstd')


def materialize_micro_tables(java_micro_dir: Path, dest_dir: Path) -> dict[str, Any]:
    """Verify Java micro wide JSONL artifacts and materialize compressed typed Parquet tables."""
    java_micro_dir = Path(java_micro_dir)
    dest_dir = Path(dest_dir)
    manifest = json.loads((java_micro_dir / 'micro_manifest.json').read_text(encoding='utf-8'))
    if manifest.get('schema') != 1 or manifest.get('kind') != 'MICRO_WIDE_TABLES':
        raise ValueError('Invalid micro_manifest.json schema or kind')
    classification = manifest.get('classification')
    if classification not in ALLOWED_CLASSIFICATIONS:
        _LOG.warning('MICRO_CLASSIFICATION_DENIED')
        raise PermissionError(f'HOLDOUT_ACCESS_FORBIDDEN: classification={classification}')

    files = manifest.get('files') or {}
    for fname in ('micro_features.jsonl', 'micro_labels.jsonl'):
        fpath = java_micro_dir / fname
        if not fpath.is_file() or fpath.is_symlink():
            raise ValueError(f'Missing or symlink micro wide file: {fname}')
        if sha256_file(fpath) != files.get(fname):
            raise ValueError(f'SHA-256 mismatch for {fname}')

    features = _read_jsonl(java_micro_dir / 'micro_features.jsonl')
    labels = _read_jsonl(java_micro_dir / 'micro_labels.jsonl')
    if len(features) != manifest.get('feature_rows') or len(labels) != manifest.get('label_rows'):
        raise ValueError('Row count mismatch against micro_manifest.json')

    seen_rows = set()
    last_seq: dict[str, int] = {}
    for r in features:
        rid = r['row_id']
        if rid in seen_rows:
            raise ValueError(f'Duplicate feature row_id: {rid}')
        seen_rows.add(rid)
        if r['max_input_available_ms'] > r['signal_available_ms']:
            raise ValueError(f'Causal timestamp violation on {rid}')
        sym = r['instrument_id']
        if r['decision_seq'] <= last_seq.get(sym, 0):
            raise ValueError(f'Non-monotonic decision_seq for {sym} on {rid}')
        last_seq[sym] = r['decision_seq']

    dest_dir.mkdir(parents=True, exist_ok=True)
    feat_pq = dest_dir / 'micro_features.parquet'
    lbl_pq = dest_dir / 'micro_labels.parquet'
    _write_parquet(feat_pq, features)
    _write_parquet(lbl_pq, labels)

    meta = dict(
        schema=1,
        kind='MICRO_WIDE_TABLES_PARQUET',
        classification=classification,
        universe_scope=manifest['universe_scope'],
        plan_file=manifest['plan_file'],
        plan=manifest['plan'],
        session=manifest['session'],
        trading_days=manifest.get('trading_days', []),
        training_window=manifest.get('training_window'),
        sweep_event_semantics=manifest.get('sweep_event_semantics'),
        execution_cost_evidence=manifest.get('execution_cost_evidence'),
        horizons=manifest['horizons'],
        feature_rows=len(features),
        label_rows=len(labels),
        source_manifest_sha256=sha256_file(java_micro_dir / 'micro_manifest.json'),
    )
    write_json_utf8(dest_dir / 'micro_meta.json', meta)
    write_json_utf8(dest_dir / 'micro_checksums.json', {
        'micro_features.parquet': sha256_file(feat_pq),
        'micro_labels.parquet': sha256_file(lbl_pq),
        'micro_meta.json': sha256_file(dest_dir / 'micro_meta.json'),
    })
    return meta


# ---------------- Orthogonal Native Short-Term Prototype Families (<= 4 DOF each) ----------------

RECLAIM_DIRECTIONS = {'RECLAIM_LOW': 1, 'RECLAIM_HIGH': -1}
SWEEP_EVENT_SEMANTICS = 'first-full-reclaim-v2'


def proto_sweep_reversal(
    rows: list[dict[str, Any]],
    *,
    max_spread_atr: float = 0.25,
    min_imb_10s: float = 0.25,
    min_tick_z: float = 1.0,
) -> dict[str, int]:
    """Filter confirmed same-side reclaims using current quote features."""
    out: dict[str, int] = {}
    for r in rows:
        direction = RECLAIM_DIRECTIONS.get(r['trigger_type'])
        if direction is None or r['execution_halt'] or not r['warmup_ready']:
            continue
        if r['spread_to_atr1m'] > max_spread_atr or r['micro_tick_rate_z'] < min_tick_z:
            continue
        if direction * r['quote_imbalance_10s'] >= min_imb_10s:
            out[r['row_id']] = direction
    return out


def proto_absorption_breakout(
    rows: list[dict[str, Any]],
    *,
    max_spread_atr: float = 0.20,
    min_imb_10s: float = 0.45,
    min_absorption: float = 0.03,
    min_er30s: float = 0.45,
) -> dict[str, int]:
    """Family B: Low-spread compression + high-efficiency directional quote push (4 params)."""
    out: dict[str, int] = {}
    for r in rows:
        if r['execution_halt'] or not r['warmup_ready']:
            continue
        if r['spread_to_atr1m'] > max_spread_atr or r['micro_er30s'] < min_er30s:
            continue
        if r['absorption_ratio_10s'] < min_absorption:
            continue
        if r['quote_imbalance_10s'] >= min_imb_10s and r['micro_delta_mid_30s_atr'] > 0.25:
            out[r['row_id']] = 1
        elif r['quote_imbalance_10s'] <= -min_imb_10s and r['micro_delta_mid_30s_atr'] < -0.25:
            out[r['row_id']] = -1
    return out


def proto_session_breakout(
    rows: list[dict[str, Any]],
    *,
    max_spread_atr: float = 0.25,
    max_adr_usage: float = 0.85,
    min_m5_adx: float = 20.0,
    min_imb_30s: float = 0.20,
) -> dict[str, int]:
    """Family C: London/NY handover breakout aligned with H1 regime & ADR room (4 params)."""
    out: dict[str, int] = {}
    for r in rows:
        if r['execution_halt'] or not r['warmup_ready']:
            continue
        if r['session_code'] not in ('LONDON', 'OVERLAP'):
            continue
        if r['spread_to_atr1m'] > max_spread_atr or r['adr_usage_ratio'] > max_adr_usage:
            continue
        if r['m5_adx'] < min_m5_adx:
            continue
        h1_dir = r['h1_direction']
        if h1_dir == 1 and r['dist_high15m_atr'] <= 0.0 and r['quote_imbalance_30s'] >= min_imb_30s:
            out[r['row_id']] = 1
        elif h1_dir == -1 and r['dist_low15m_atr'] <= 0.0 and r['quote_imbalance_30s'] <= -min_imb_30s:
            out[r['row_id']] = -1
    return out


def proto_micro_exhaustion(
    rows: list[dict[str, Any]],
    *,
    max_spread_atr: float = 0.25,
    min_vwap_dev_atr: float = 1.80,
    min_pullback_30s: float = 0.30,
    max_flip_rate: float = 0.65,
) -> dict[str, int]:
    """Family D: Non-HALT extreme micro VWAP deviation + pullback exhaustion reversion (4 params)."""
    out: dict[str, int] = {}
    for r in rows:
        if r['execution_halt'] or not r['warmup_ready']:
            continue
        if r['spread_to_atr1m'] > max_spread_atr or r['micro_pullback_30s'] < min_pullback_30s:
            continue
        if r['micro_flip_rate_120s'] > max_flip_rate:
            continue
        if r['vwap_dev_atr'] >= min_vwap_dev_atr and r['quote_imbalance_3s'] < 0.0:
            out[r['row_id']] = -1
        elif r['vwap_dev_atr'] <= -min_vwap_dev_atr and r['quote_imbalance_3s'] > 0.0:
            out[r['row_id']] = 1
    return out


PROTOTYPE_FAMILIES: dict[str, dict[str, Any]] = {
    'sweep_reversal': dict(
        fn=proto_sweep_reversal,
        default_params=dict(max_spread_atr=0.25, min_imb_10s=0.25, min_tick_z=1.0),
        eratio_horizon='S180',
        exit_horizon='LIMIT_PULLBACK_15S',
        fallback_exit='SCALP_ASYM',
    ),
    'absorption_breakout': dict(
        fn=proto_absorption_breakout,
        default_params=dict(max_spread_atr=0.20, min_imb_10s=0.45, min_absorption=0.03, min_er30s=0.45),
        eratio_horizon='S300',
        exit_horizon='SCALP_ASYM',
        fallback_exit='S300',
    ),
    'session_breakout': dict(
        fn=proto_session_breakout,
        default_params=dict(max_spread_atr=0.25, max_adr_usage=0.85, min_m5_adx=20.0, min_imb_30s=0.20),
        eratio_horizon='M30',
        exit_horizon='INTRADAY_TRAIL',
        fallback_exit='M30',
    ),
    'micro_exhaustion': dict(
        fn=proto_micro_exhaustion,
        default_params=dict(max_spread_atr=0.25, min_vwap_dev_atr=1.80, min_pullback_30s=0.30, max_flip_rate=0.65),
        eratio_horizon='S300',
        exit_horizon='LIMIT_PULLBACK_60S',
        fallback_exit='MEANREV_QUICK',
    ),
}


# ---------------- Metric Calculators & Anti-Overfitting Gates ----------------

def compute_eratio(signals: dict[str, int], label_index: dict[tuple, dict], horizon: str) -> dict[str, Any]:
    """Compute Edge Ratio = Mean(MFE/ATR) / Mean(|MAE|/ATR) for entry-signal purity."""
    # Keyed lookup preserves last-write and original signal order. Float clipping
    # is columnar; Python's ordered sum preserves the frozen numeric contract.
    pairs = [(float(lbl['mfe_atr']), float(lbl['mae_atr'])) for rid, d in signals.items()
             if (lbl := label_index.get((rid, horizon, d))) and lbl['status'] == 'OK'
             and lbl['mfe_atr'] is not None and lbl['mae_atr'] is not None]
    if not pairs:
        return dict(samples=0, mean_mfe_atr=None, mean_mae_atr=None, e_ratio=None)
    raw_mfe, raw_mae = zip(*pairs)
    if all(map(math.isfinite, raw_mfe)) and all(map(math.isfinite, raw_mae)):
        mfes = pc.max_element_wise(pa.array(raw_mfe), 0.0).to_pylist()
        maes = pc.max_element_wise(pc.abs(pa.array(raw_mae)), 1e-9).to_pylist()
    else:
        mfes = [max(0.0, v) for v in raw_mfe]
        maes = [max(1e-9, abs(v)) for v in raw_mae]
    mean_mfe = sum(mfes) / len(mfes)
    mean_mae = sum(maes) / len(maes)
    return dict(
        samples=len(mfes),
        mean_mfe_atr=round(mean_mfe, 4),
        mean_mae_atr=round(mean_mae, 4),
        e_ratio=round(mean_mfe / max(mean_mae, 1e-9), 4),
    )


def replay_non_overlapping(
    features_ordered: list[dict[str, Any]],
    signals: dict[str, int],
    label_index: dict[tuple, dict],
    horizon: str,
) -> list[dict[str, Any]]:
    """Single-position-per-symbol strictly sequential executable trade replay."""
    last_exit_by_sym: dict[str, int] = {}
    trades = []
    for r in features_ordered:
        rid = r['row_id']
        d = signals.get(rid)
        if d not in (1, -1):
            continue
        lbl = label_index.get((rid, horizon, d))
        if not lbl or lbl['status'] != 'OK' or not lbl['filled']:
            continue
        sym = r['instrument_id']
        entry_ms = int(lbl['entry_ms'])
        if entry_ms <= last_exit_by_sym.get(sym, -1):
            continue
        last_exit_by_sym[sym] = int(lbl['exit_ms'])
        day_str = dt.datetime.fromtimestamp(entry_ms / 1000.0, tz=dt.timezone.utc).strftime('%Y-%m-%d')
        trades.append(dict(
            row_id=rid,
            symbol=sym,
            day=day_str,
            session=r['session_code'],
            direction=d,
            entry_ms=entry_ms,
            exit_ms=int(lbl['exit_ms']),
            exit_reason=lbl['exit_reason'],
            zero_bps=float(lbl['zero_bps']),
            normal_bps=float(lbl['normal_bps']),
            stress_bps=float(lbl['stress_bps']),
        ))
    return trades


def evaluate_top5_day_exclusion(trades: list[dict[str, Any]]) -> dict[str, Any]:
    """Remove top 5% most profitable trading days (min 1 day if >= 2 days) and recompute stress mean."""
    if not trades:
        return dict(days=0, dropped_days=0, stress_mean_bps=None, passed=False)
    by_day: dict[str, list[float]] = defaultdict(list)
    for t in trades:
        by_day[t['day']].append(t['stress_bps'])
    day_totals = sorted(((sum(vs), day) for day, vs in by_day.items()), reverse=True)
    n_days = len(day_totals)
    drop_k = max(1, int(math.ceil(n_days * 0.05))) if n_days >= 2 else 0
    dropped = {day for _, day in day_totals[:drop_k]}
    kept_bps = [t['stress_bps'] for t in trades if t['day'] not in dropped]
    if not kept_bps:
        return dict(days=n_days, dropped_days=drop_k, stress_mean_bps=None, passed=False)
    mean_bps = sum(kept_bps) / len(kept_bps)
    return dict(
        days=n_days,
        dropped_days=drop_k,
        remaining_trades=len(kept_bps),
        stress_mean_bps=round(mean_bps, 4),
        passed=mean_bps > 0.0,
    )


def evaluate_walk_forward(trades: list[dict[str, Any]], folds: int = 4) -> dict[str, Any]:
    """Chronological block walk-forward stability check on sequential executable trades."""
    if len(trades) < folds * 3:
        return dict(folds=0, positive_folds=0, positive_ratio=0.0, fold_stress_means=[], passed=False)
    chunk = len(trades) // folds
    means = []
    for k in range(folds):
        sl = trades[k * chunk:(k + 1) * chunk if k < folds - 1 else len(trades)]
        means.append(round(sum(t['stress_bps'] for t in sl) / len(sl), 4))
    pos = sum(1 for m in means if m > 0.0)
    ratio = pos / len(means)
    return dict(
        folds=len(means),
        positive_folds=pos,
        positive_ratio=round(ratio, 4),
        fold_stress_means=means,
        passed=ratio >= 0.70,
    )


def compute_orthogonality_corr(
    trades: list[dict[str, Any]],
    existing_daily_pnl: dict[str, float] | None,
) -> float | None:
    """Compute daily PnL Pearson correlation against existing profitable strategy."""
    if not trades or not existing_daily_pnl:
        return None
    cand_daily: dict[str, float] = defaultdict(float)
    for t in trades:
        cand_daily[t['day']] += t['stress_bps']
    shared_days = sorted(set(cand_daily) & set(existing_daily_pnl))
    if len(shared_days) < 3:
        return None
    xs = [cand_daily[d] for d in shared_days]
    ys = [float(existing_daily_pnl[d]) for d in shared_days]
    if len(set(xs)) < 2 or len(set(ys)) < 2:
        return None
    return round(correlation(xs, ys), 4)


def _candidate_scorer(fn, features_ordered):
    spec = next((s for s in PROTOTYPE_FAMILIES.values() if fn is s['fn']), None)
    return (build_neighbor_scorer(fn.__name__, features_ordered, fn, spec['default_params'])
            if spec is not None else lambda params: fn(features_ordered, **params))


def evaluate_neighborhood_smoothness(
    fn: Callable[..., dict[str, int]],
    base_params: dict[str, float],
    features_ordered: list[dict[str, Any]],
    label_index: dict[tuple, dict],
    exit_horizon: str,
    perturbation: float = 0.15,
) -> dict[str, Any]:
    """Perturb each numeric parameter by +/-15% to reject fragile parameter islands."""
    score = _candidate_scorer(fn, features_ordered)
    neighbor_means = []
    for k, val in sorted(base_params.items()):
        if not isinstance(val, (int, float)) or isinstance(val, bool) or val == 0:
            continue
        for factor in (1.0 - perturbation, 1.0 + perturbation):
            p = dict(base_params)
            p[k] = round(val * factor, 6)
            sig = score(p)
            tr = replay_non_overlapping(features_ordered, sig, label_index, exit_horizon)
            if tr:
                neighbor_means.append(sum(t['stress_bps'] for t in tr) / len(tr))
    if not neighbor_means:
        return dict(neighbors_tested=0, positive_ratio=0.0, min_stress_bps=None, mean_stress_bps=None, passed=False)
    pos_ratio = sum(1 for m in neighbor_means if m > 0.0) / len(neighbor_means)
    return dict(
        neighbors_tested=len(neighbor_means),
        positive_ratio=round(pos_ratio, 4),
        min_stress_bps=round(min(neighbor_means), 4),
        mean_stress_bps=round(sum(neighbor_means) / len(neighbor_means), 4),
        passed=pos_ratio >= 0.75 and min(neighbor_means) > -1.0,
    )


def evaluate_strategy_candidate(
    parquet_dir: Path,
    family_name: str,
    fn: Callable[..., dict[str, int]],
    params: dict[str, float],
    eratio_horizon: str,
    exit_horizon: str,
    *,
    source_code: str | None = None,
    trials_log: Path | None = None,
    existing_daily_pnl: dict[str, float] | None = None,
    ortho_lambda: float = 0.5,
    min_eratio: float = 1.12,
    min_trades: int = 30,
    require_causal_cutpoints: bool = True,
) -> dict[str, Any]:
    """Evaluate a 4-tuple short-term native strategy candidate with all anti-overfitting gates."""
    t0 = time.monotonic()
    parquet_dir = Path(parquet_dir)
    if len(params) > 4:
        raise ValueError(f'MAX_DOF_EXCEEDED: {len(params)} > 4 independent parameters')

    meta = json.loads((parquet_dir / 'micro_meta.json').read_text(encoding='utf-8'))
    classification = meta.get('classification')
    if classification not in ALLOWED_CLASSIFICATIONS:
        _LOG.warning('MICRO_CLASSIFICATION_DENIED')
        raise PermissionError(f'HOLDOUT_ACCESS_FORBIDDEN: classification={classification}')

    src = textwrap.dedent(source_code if source_code is not None else getsource(fn))
    code_hash = sha256_text(src)
    param_hash = sha256_text(json.dumps(params, sort_keys=True))

    sec = static_safety_check(src)
    if not sec['passed']:
        res = dict(
            family=family_name, params=params, param_hash=param_hash, code_hash=code_hash,
            classification=classification, eratio_horizon=eratio_horizon, exit_horizon=exit_horizon,
            causal_check_passed=False, static_safety=sec, reject_reason='STATIC_SAFETY_VIOLATION',
            verdict='INVALID_INPUT', elapsed_ms=round((time.monotonic() - t0) * 1000, 2),
        )
        if trials_log is not None:
            res['trial_record'] = append_trial_log(trials_log, res)
        return res

    features = pq.read_table(parquet_dir / 'micro_features.parquet').to_pylist()
    features_ordered = sorted(features, key=lambda r: (r['signal_available_ms'], r['decision_seq']))
    bound_fn = lambda rs: fn(rs, **params)

    causal = causal_perturbation_check(bound_fn, features_ordered, require_cutpoints=require_causal_cutpoints)
    if not causal['passed']:
        res = dict(
            family=family_name, params=params, param_hash=param_hash, code_hash=code_hash,
            classification=classification, eratio_horizon=eratio_horizon, exit_horizon=exit_horizon,
            causal_check_passed=False, causal_check=causal,
            reject_reason=causal.get('reason', 'FUTURE_LEAKAGE_DETECTED'),
            verdict='INVALID_INPUT', elapsed_ms=round((time.monotonic() - t0) * 1000, 2),
        )
        if trials_log is not None:
            res['trial_record'] = append_trial_log(trials_log, res)
        return res

    label_index = read_label_index(
        parquet_dir / 'micro_labels.parquet', (eratio_horizon, exit_horizon),
        ('status', 'mfe_atr', 'mae_atr', 'filled', 'entry_ms', 'exit_ms',
         'exit_reason', 'zero_bps', 'normal_bps', 'stress_bps'),
    )

    signals = _candidate_scorer(fn, features_ordered)(params)
    eratio = compute_eratio(signals, label_index, eratio_horizon)
    trades = replay_non_overlapping(features_ordered, signals, label_index, exit_horizon)
    unfilled_count = sum(
        1 for rid, d in signals.items()
        if (lbl := label_index.get((rid, exit_horizon, d))) and lbl['status'] == 'UNFILLED'
    )
    fill_rate = (len(trades) / (len(trades) + unfilled_count)) if (len(trades) + unfilled_count) > 0 else 0.0

    normal_mean = round(sum(t['normal_bps'] for t in trades) / len(trades), 4) if trades else None
    stress_mean = round(sum(t['stress_bps'] for t in trades) / len(trades), 4) if trades else None
    win_rate = round(sum(1 for t in trades if t['stress_bps'] > 0) / len(trades), 4) if trades else None

    top5 = evaluate_top5_day_exclusion(trades)
    wf = evaluate_walk_forward(trades)
    smooth = evaluate_neighborhood_smoothness(fn, params, features_ordered, label_index, exit_horizon)
    corr_existing = compute_orthogonality_corr(trades, existing_daily_pnl)
    ortho_factor = 1.0 - ortho_lambda * max(0.0, corr_existing or 0.0)

    # Composite orthogonality-adjusted fitness score
    if stress_mean is not None and len(trades) > 0:
        fitness = round(
            stress_mean * min(math.sqrt(len(trades)), 20.0) * smooth['positive_ratio'] * ortho_factor,
            4,
        )
    else:
        fitness = None

    # Strict verdict evaluation (synthetic data can NEVER pass production promotion)
    reasons = []
    if classification == 'SYNTHETIC':
        reasons.append('SYNTHETIC_DATA_ONLY')
    if len(trades) < min_trades:
        reasons.append(f'INSUFFICIENT_TRADES:{len(trades)}<{min_trades}')
    if eratio['e_ratio'] is None or eratio['e_ratio'] < min_eratio:
        reasons.append(f'ERATIO_BELOW_GATE:{eratio["e_ratio"]}<{min_eratio}')
    if stress_mean is None or stress_mean <= 0.0:
        reasons.append(f'NON_POSITIVE_STRESS_MEAN:{stress_mean}')
    if not top5['passed']:
        reasons.append('FAILED_TOP5_DAY_EXCLUSION')
    if not smooth['passed']:
        reasons.append('FAILED_NEIGHBORHOOD_SMOOTHNESS')
    if not wf['passed']:
        reasons.append('FAILED_WALK_FORWARD_STABILITY')

    if classification == 'SYNTHETIC' or len(trades) < min_trades:
        verdict = 'INSUFFICIENT_EVIDENCE'
    elif reasons:
        verdict = 'FAILED'
    else:
        verdict = 'CANDIDATE_FOR_HUMAN_REVIEW'

    res = dict(
        family=family_name,
        params=params,
        param_hash=param_hash,
        code_hash=code_hash,
        classification=classification,
        eratio_horizon=eratio_horizon,
        exit_horizon=exit_horizon,
        causal_check_passed=True,
        causal_check=causal,
        raw_signals=len(signals),
        executable_trades=len(trades),
        unfilled_limit_orders=unfilled_count,
        fill_rate=round(fill_rate, 4),
        eratio=eratio,
        normal_mean_bps=normal_mean,
        stress_mean_bps=stress_mean,
        stress_win_rate=win_rate,
        top5_day_exclusion=top5,
        walk_forward=wf,
        neighborhood_smoothness=smooth,
        corr_with_existing=corr_existing,
        orthogonality_factor=round(ortho_factor, 4),
        fitness_score=fitness,
        verdict=verdict,
        reasons=reasons,
        reject_reason=';'.join(reasons),
        elapsed_ms=round((time.monotonic() - t0) * 1000, 2),
    )
    if trials_log is not None:
        ledger_entry = {k: v for k, v in res.items() if k != 'causal_check'}
        res['trial_record'] = append_trial_log(trials_log, ledger_entry)
    return res


def mine_all_families(
    parquet_dir: Path,
    trials_log: Path,
    calibration_path: Path | None = None,
) -> dict[str, Any]:
    """Run all 4 orthogonal XAUUSD short-term prototype families on a frozen Parquet wide directory."""
    existing_daily = None
    if calibration_path is not None:
        meta = json.loads((Path(parquet_dir) / 'micro_meta.json').read_text(encoding='utf-8'))
        if meta.get('classification') not in ALLOWED_CLASSIFICATIONS:
            _LOG.warning('MICRO_CLASSIFICATION_DENIED')
            raise PermissionError('HOLDOUT_ACCESS_FORBIDDEN')
        cal = json.loads(Path(calibration_path).read_text(encoding='utf-8'))
        if 'classification' in cal:
            require_deal_classification(cal['classification'])
            if cal['classification'] != meta['classification']:
                raise ValueError('Calibration classification mismatch')
        if 'volatility_percentile_buckets' in cal:
            require_stress_coverage(meta, cal)
        existing_daily = cal.get('existing_strategy_daily_pnl')

    results = []
    for name, spec in PROTOTYPE_FAMILIES.items():
        res = evaluate_strategy_candidate(
            parquet_dir,
            name,
            spec['fn'],
            dict(spec['default_params']),
            spec['eratio_horizon'],
            spec['exit_horizon'],
            trials_log=trials_log,
            existing_daily_pnl=existing_daily,
        )
        results.append(res)
    results.sort(key=lambda r: (r['fitness_score'] is not None, r['fitness_score'] or -1e9), reverse=True)
    return dict(
        disposition='HUMAN_REVIEW_ONLY',
        families_evaluated=len(results),
        results=results,
    )


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest='cmd', required=True)

    p_mat = sub.add_parser('materialize', help='Convert Java micro JSONL to compressed Parquet')
    p_mat.add_argument('java_micro_dir', type=Path)
    p_mat.add_argument('dest_dir', type=Path)

    p_mine = sub.add_parser('mine', help='Run 4-family native short-term strategy mining')
    p_mine.add_argument('parquet_dir', type=Path)
    p_mine.add_argument('--trials-log', type=Path, required=True)
    p_mine.add_argument('--calibration', type=Path, default=None)

    args = parser.parse_args()
    if args.cmd == 'materialize':
        out = materialize_micro_tables(args.java_micro_dir, args.dest_dir)
    else:
        out = mine_all_families(args.parquet_dir, args.trials_log, args.calibration)
    print(json.dumps(out, ensure_ascii=False, indent=2, sort_keys=True))


if __name__ == '__main__':
    main()
