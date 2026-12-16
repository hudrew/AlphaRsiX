"""Fixed-rule blind score core for an independently authorized review process.

The standalone CLI handles synthetic fixtures only. A separate isolated adapter
is responsible for verifying and committing the BLIND claim before injecting a
real grant; this module never creates or verifies a production claim itself.
"""
from __future__ import annotations

import argparse
from dataclasses import astuple, dataclass
import hashlib
from inspect import getsource
import json
import os
from pathlib import Path
import re
import stat
from uuid import UUID

import pyarrow as pa
import pyarrow.compute as pc
import pyarrow.parquet as pq

import sweep_validation as sweep
from strategy_miner import proto_sweep_reversal

CHECKSUM_FILES = ('micro_meta.json', 'micro_features.parquet', 'micro_labels.parquet')
MAX_META_BYTES = 1 << 20
MAX_PARQUET_BYTES = 128 << 20
MAX_FEATURE_ROWS = 100_000
MAX_LABEL_ROWS = 2_400_000
HORIZONS = (sweep.ENTRY_HORIZON, sweep.EXIT_HORIZON)
FEATURE_NUMBERS = (
    'spread_to_atr1m', 'micro_tick_rate_z', 'sweep_reclaim_ratio',
    'dist_high15m_atr', 'dist_low15m_atr', 'quote_imbalance_10s',
)
FEATURE_COLUMNS = (
    'row_id', 'instrument_id', 'signal_available_ms', 'max_input_available_ms', 'decision_seq',
    'execution_halt', 'warmup_ready', 'trigger_type', 'session_code', *FEATURE_NUMBERS,
)
LABEL_NUMBERS = ('mfe_atr', 'mae_atr', 'zero_bps', 'normal_bps', 'stress_bps')
LABEL_COLUMNS = (
    'row_id', 'horizon', 'direction', 'instrument_id', 'status', 'filled',
    'entry_ms', 'exit_ms', 'label_available_ms', 'exit_reason', *LABEL_NUMBERS,
)
AGGREGATE_KEYS = (
    'trades', 'active_utc_days', 'sum_bps', 'mean_bps', 'max_trade_path_drawdown_bps',
    'mean_bps_excluding_best_5pct_utc_days',
)


@dataclass(frozen=True)
class BlindScoreGrant:
    """Privileged adapter input, not trustworthy when constructed from public JSON."""
    mode: str
    task_id: str
    claim_receipt_sha256: str
    plan_sha256: str
    dataset_sha256: str
    start_ms: int
    end_ms: int
    freeze_sha256: str
    selection_sha256: str
    strategy_sha256: str
    cost_evidence_sha256: str
    frozen_rule: sweep.FrozenRule


def _sha(data):
    return hashlib.sha256(data).hexdigest()


def _is_sha(value):
    return isinstance(value, str) and re.fullmatch(r'[a-f0-9]{64}', value) is not None


def _unique(pairs):
    out = {}
    for key, value in pairs:
        if key in out:
            raise ValueError('Duplicate JSON key')
        out[key] = value
    return out


def _parse(data):
    return json.loads(data, object_pairs_hook=_unique)


def _snapshot(path, limit):
    if path.is_symlink() or not path.is_file():
        raise ValueError('Missing or symlink blind artifact')
    fd = os.open(path, os.O_RDONLY | getattr(os, 'O_NOFOLLOW', 0) | getattr(os, 'O_BINARY', 0))
    with os.fdopen(fd, 'rb') as handle:
        if not stat.S_ISREG(os.fstat(handle.fileno()).st_mode):
            raise ValueError('Blind artifact must be regular')
        content = handle.read(limit + 1)
    if not 0 < len(content) <= limit:
        raise ValueError('Blind artifact size outside supported limit')
    return content


def _verify_grant(grant, enable_real_holdout):
    if type(grant) is not BlindScoreGrant or type(enable_real_holdout) is not bool:
        raise ValueError('Invalid frozen blind grant')
    if grant.mode == 'PRIVILEGED_CLAIM':
        if not enable_real_holdout:
            raise PermissionError('Real HOLDOUT is disabled without an isolated privileged adapter')
        classification = 'HOLDOUT'
    elif grant.mode == 'SYNTHETIC_FIXTURE' and not enable_real_holdout:
        classification = 'SYNTHETIC'
    else:
        raise PermissionError('No blind grant for this mode')
    try:
        uid = UUID(grant.task_id)
    except (ValueError, TypeError, AttributeError) as error:
        raise ValueError('Invalid claim task ID') from error
    if str(uid) != grant.task_id or not uid.int:
        raise ValueError('Invalid claim task ID')
    for value in (grant.plan_sha256, grant.claim_receipt_sha256, grant.dataset_sha256, grant.freeze_sha256,
                  grant.selection_sha256, grant.strategy_sha256, grant.cost_evidence_sha256):
        if not _is_sha(value):
            raise ValueError('Invalid frozen grant SHA-256')
    if (not sweep._int_ms(grant.start_ms) or not sweep._int_ms(grant.end_ms) or
            not grant.start_ms < grant.end_ms <= 253_402_300_799_000):
        raise ValueError('Invalid frozen grant interval')
    if (type(grant.frozen_rule) is not sweep.FrozenRule or
            not all(sweep._finite(val) for val in astuple(grant.frozen_rule)) or
            grant.frozen_rule not in tuple(sweep.FrozenRule(value) for value in sweep.RECLAIM_CANDIDATES)):
        raise ValueError('Frozen rule is outside the predeclared sweep pilot rules')
    if (grant.strategy_sha256 != sweep.sha256_text(getsource(proto_sweep_reversal)) or
            grant.selection_sha256 != _sha(Path(sweep.__file__).read_bytes())):
        raise ValueError('Running code differs from the frozen candidate')
    return classification


def _read_contract(root, grant, classification):
    check = _parse(_snapshot(root / 'micro_checksums.json', MAX_META_BYTES))
    if (not isinstance(check, dict) or set(check) != set(CHECKSUM_FILES) or
            not all(_is_sha(value) for value in check.values()) or sweep._digest(check) != grant.dataset_sha256):
        raise ValueError('Blind checksum inventory does not match the claim')
    meta_snapshot = _snapshot(root / CHECKSUM_FILES[0], MAX_META_BYTES)
    if _sha(meta_snapshot) != check[CHECKSUM_FILES[0]]:
        raise ValueError('Blind metadata checksum mismatch')
    meta = _parse(meta_snapshot)
    if not isinstance(meta, dict) or meta.get('classification') != classification:
        raise PermissionError('Unexpected partition class for blind scoring')
    window = meta.get('holdout_window')
    if (type(meta.get('schema')) is not int or meta['schema'] != 1 or
            meta.get('kind') != 'MICRO_WIDE_TABLES_PARQUET' or
            not isinstance(meta.get('plan'), dict) or meta['plan'].get('symbols') != [sweep.SYMBOL] or
            not isinstance(window, dict) or not all(sweep._int_ms(v) for v in window.values()) or
            window != {'start_ms': grant.start_ms, 'end_ms': grant.end_ms}):
        raise ValueError('Blind descriptor does not match the authorized instrument and window')
    labels, features = meta.get('label_rows'), meta.get('feature_rows')
    if (type(labels) is not int or not 0 <= labels <= MAX_LABEL_ROWS or
            type(features) is not int or not 0 <= features <= MAX_FEATURE_ROWS):
        raise ValueError('Blind partition row counts exceed supported limits')
    cost = meta.get('execution_cost_evidence')
    if not isinstance(cost, dict) or sweep._digest(cost) != grant.cost_evidence_sha256:
        raise ValueError('Blind cost evidence differs from the claim')
    if classification == 'HOLDOUT' and (
            meta.get('frozen_strategy_sha256') != grant.strategy_sha256 or
            cost.get('status') != 'PINNED_SCOPE_MATCHED' or
            not sweep._int_ms(cost.get('coverage_start_ms')) or not sweep._int_ms(cost.get('coverage_end_ms')) or
            not cost['coverage_start_ms'] <= grant.start_ms < grant.end_ms <= cost['coverage_end_ms']):
        raise ValueError('Real HOLDOUT requires pinned cost evidence over the complete claimed interval')
    delay, age = meta['plan'].get('delayMs'), meta['plan'].get('maxAgeMs')
    if (type(delay) is not int or not 0 <= delay <= 300_000 or
            type(age) is not int or not 0 < age <= 300_000):
        raise ValueError('Missing or invalid frozen execution timing')
    return check, meta, 300_000 + delay + 2 * age


def _rows(root, name, expected, count, columns, is_label=False):
    snapshot = _snapshot(root / name, MAX_PARQUET_BYTES)
    if _sha(snapshot) != expected:
        raise ValueError('Blind Parquet checksum mismatch')
    parquet = pq.ParquetFile(pa.BufferReader(snapshot))
    if parquet.metadata.num_rows != count or not set(columns) <= set(parquet.schema_arrow.names):
        raise ValueError('Blind Parquet schema or row count mismatch')
    rows = []
    for batch in parquet.iter_batches(columns=list(columns), batch_size=4096):
        if is_label:
            horizons = batch.column(batch.schema.get_field_index('horizon'))
            batch = batch.filter(pc.is_in(horizons, value_set=pa.array(list(HORIZONS))))
        rows.extend(batch.to_pylist())
    return rows


def score_claimed_partition(root: Path, grant: BlindScoreGrant, *, enable_real_holdout=False):
    """Evaluate one frozen rule; a successful score is not a release approval."""
    classification = _verify_grant(grant, enable_real_holdout)
    root = Path(root)
    if root.is_symlink() or not root.is_dir():
        raise ValueError('Blind partition must be a local directory')
    check, meta, embargo = _read_contract(root, grant, classification)
    if grant.end_ms - grant.start_ms <= embargo:
        raise ValueError('Authorized interval must exceed its execution embargo')
    rows = _rows(root, CHECKSUM_FILES[1], check[CHECKSUM_FILES[1]], meta['feature_rows'], FEATURE_COLUMNS)
    if any(
        not sweep._int_ms(row['signal_available_ms']) or
        not grant.start_ms <= row['signal_available_ms'] < grant.end_ms or
        type(row['execution_halt']) is not bool or type(row['warmup_ready']) is not bool or
        not all(sweep._finite(row[key]) for key in FEATURE_NUMBERS)
        for row in rows
    ):
        raise ValueError('Blind features outside the claimed window or invalid')
    labels = _rows(root, CHECKSUM_FILES[2], check[CHECKSUM_FILES[2]], meta['label_rows'], LABEL_COLUMNS, True)
    if any(label['status'] == 'OK' and (
        type(label['filled']) is not bool or
        not all(sweep._finite(label[key]) and abs(label[key]) <= 1_000_000 for key in LABEL_NUMBERS)
    ) for label in labels):
        raise ValueError('Invalid filled blind label values')
    selected, idx, _ = sweep._window(
        rows, sweep._index(rows, labels), grant.start_ms, grant.end_ms, embargo
    )
    _, scores = sweep._score(selected, idx, sweep._filtered(selected, grant.frozen_rule))
    # The development helper reports best-day dates. Deliberately do not disclose
    # them here, nor pass through trade IDs, rows, timestamps, or raw reports.
    stress = scores['stress_bps']
    return {
        'schema': 1, 'family': sweep.FAMILY,
        'status': ('SYNTHETIC_DIAGNOSTIC_ONLY' if classification == 'SYNTHETIC'
                   else 'AGGREGATE_AWAITING_INDEPENDENT_REVIEW'),
        'task_id': grant.task_id, 'claim_receipt_sha256': grant.claim_receipt_sha256,
        'plan_sha256': grant.plan_sha256, 'dataset_sha256': grant.dataset_sha256,
        'freeze_sha256': grant.freeze_sha256, 'cost_evidence_sha256': grant.cost_evidence_sha256,
        'signals': scores['signals'], 'e_ratio': scores['e_ratio'],
        'normal_bps': {key: scores['normal_bps'][key] for key in AGGREGATE_KEYS},
        'stress_bps': {key: stress[key] for key in AGGREGATE_KEYS},
        'evidence_sufficient_for_review': (
            classification == 'HOLDOUT' and stress['trades'] >= sweep.MIN_DEV_OOS_TRADES
            and stress['active_utc_days'] >= sweep.MIN_DEV_OOS_UTC_DAYS
        ),
    }


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--synthetic-fixture', action='store_true', required=True)
    parser.add_argument('--partition', type=Path, required=True)
    parser.add_argument('--fixture-grant', type=Path, required=True)
    args = parser.parse_args(argv)
    try:
        doc = _parse(_snapshot(args.fixture_grant, MAX_META_BYTES))
        if not isinstance(doc, dict) or doc.get('mode') != 'SYNTHETIC_FIXTURE':
            raise PermissionError('The standalone CLI never accepts a real HOLDOUT grant')
        doc['frozen_rule'] = sweep.FrozenRule(**doc['frozen_rule'])
        result = score_claimed_partition(args.partition, BlindScoreGrant(**doc))
        print(json.dumps(result, sort_keys=True, allow_nan=False))
    except (ValueError, OSError, TypeError, KeyError) as error:
        parser.exit(2, f'Fixture score refused: {error}\n')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
