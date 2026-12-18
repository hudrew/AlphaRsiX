"""Admission and predeclared temporal windows for offline DSL campaigns."""
from collections import defaultdict
from dataclasses import dataclass
import hashlib
import json
import logging
import math
import re
from pathlib import Path

import pyarrow.parquet as pq

from alpharsix_research.factors.cross_symbol_context import enrich_context
from alpharsix_research.io_utils import sha256_text
from alpharsix_research.research_contracts import ALLOWED_CLASSIFICATIONS
from alpharsix_research.evaluation.stress_gate import require_stress_coverage

_LOG = logging.getLogger(__name__)
_DAY = 86_400_000
_FILES = ('micro_meta.json', 'micro_features.parquet', 'micro_labels.parquet')
_COLS = ('row_id', 'instrument_id', 'horizon', 'direction', 'filled', 'status', 'entry_ms',
         'exit_ms', 'label_available_ms', 'exit_reason', 'mfe_atr', 'mae_atr',
         'zero_bps', 'normal_bps', 'stress_bps')
HORIZONS = ('S30', 'S60')
_SHA256 = re.compile('[a-f0-9]{64}')
CONTEXT = ('usd_sync_align', 'rel_vol_pct_diff', 'xau_vs_fx_ret_spread', 'peer_halt_active')


@dataclass(frozen=True)
class ResearchWindow:
    train_start_ms: int
    train_end_ms: int
    validation_start_ms: int
    validation_end_ms: int

    def __post_init__(self):
        t = (self.train_start_ms, self.train_end_ms, self.validation_start_ms, self.validation_end_ms)
        if (any(type(x) is not int or x <= 0 or x % _DAY for x in t)
                or not t[0] < t[1] < t[2] < t[3]
                or t[2] - t[1] < _DAY):
            raise ValueError('Expected ordered UTC day windows with at least one embargo day')


def _regular(path):
    if not path.is_file() or path.is_symlink():
        raise ValueError('Expected a regular frozen input file')
    return path


def _unique(pairs):
    row = {}
    for key, value in pairs:
        if key in row:
            raise ValueError('Duplicate JSON key in research input')
        row[key] = value
    return row


def _json_doc(data):
    return json.loads(data, object_pairs_hook=_unique)


def _small(path):
    with _regular(path).open('rb') as stream:
        data = stream.read(2_000_001)
    if len(data) > 2_000_000:
        raise ValueError('Research JSON exceeds size limit')
    return data


@dataclass(frozen=True)
class FrozenSource:
    root: Path
    meta: dict
    checksums: dict
    digest: str

    @classmethod
    def inspect(cls, root):
        root = Path(root)
        if root.is_symlink():
            raise ValueError('Input root cannot be a symlink')
        meta_bytes = _small(root / _FILES[0])
        meta = _json_doc(meta_bytes)
        classification = meta.get('classification') if isinstance(meta, dict) else None
        if not isinstance(classification, str) or classification not in ALLOWED_CLASSIFICATIONS:
            _LOG.warning('DSL_CAMPAIGN_CLASSIFICATION_DENIED')
            raise PermissionError('HOLDOUT_ACCESS_FORBIDDEN')
        if (meta.get('schema'), meta.get('kind')) != (1, 'MICRO_WIDE_TABLES_PARQUET'):
            raise ValueError('Invalid frozen micro dataset contract')
        checksums = _json_doc(_small(root / 'micro_checksums.json'))
        if (not isinstance(checksums, dict) or set(checksums) != set(_FILES)
                or checksums[_FILES[0]] != hashlib.sha256(meta_bytes).hexdigest()):
            raise ValueError('Invalid frozen micro checksums')
        digest = sha256_text(json.dumps(checksums, sort_keys=True))
        return cls(root, meta, checksums, digest)

    def read_table(self, filename, **kwargs):
        with _regular(self.root / filename).open('rb') as stream:
            if hashlib.file_digest(stream, 'sha256').hexdigest() != self.checksums[filename]:
                raise ValueError('Frozen micro table checksum mismatch')
            stream.seek(0)
            return pq.read_table(stream, **kwargs).to_pylist()


def read_calibrations(calibrations, n):
    if calibrations is None:
        return [None] * n
    if len(calibrations) != n:
        raise ValueError('Expected one calibration per input')
    result = []
    for item in calibrations:
        if isinstance(item, (str, Path)):
            item = _json_doc(_small(Path(item)))
        if not isinstance(item, dict):
            raise ValueError('Invalid calibration descriptor')
        classification = item.get('classification')
        if not isinstance(classification, str) or classification not in ALLOWED_CLASSIFICATIONS:
            _LOG.warning('DSL_CAMPAIGN_CALIBRATION_CLASSIFICATION_DENIED')
            raise PermissionError('CALIBRATION_CLASSIFICATION_FORBIDDEN')
        result.append(item)
    return result


def _scope(source, window, calibration, pin):
    meta = source.meta
    if not set(HORIZONS).issubset(meta.get('horizons', [])):
        raise ValueError('Missing frozen S30 or S60 export')
    if meta['classification'] != 'TRAIN':
        return
    if source.digest != pin or calibration is None:
        raise ValueError('TRAIN requires independent dataset pin and volatility stress evidence')
    scope = meta.get('training_window') or {}
    symbols = meta.get('plan', {}).get('symbols')
    evidence = meta.get('execution_cost_evidence') or {}
    if (not isinstance(symbols, list) or len(symbols) != 1 or evidence.get('symbol') != symbols[0]
            or type(scope.get('start_ms')) is not int or type(scope.get('end_ms')) is not int
            or not scope['start_ms'] <= window.train_start_ms < window.validation_end_ms <= scope['end_ms']
            or not _SHA256.fullmatch(str(evidence.get('execution_evidence_sha256', '')))):
        raise ValueError('Frozen signed TRAIN scope does not cover the declared windows')
    require_stress_coverage(meta, calibration)
    lo, hi = evidence.get('coverage_start_ms'), evidence.get('coverage_end_ms')
    if type(lo) is not int or type(hi) is not int or not lo <= window.train_start_ms < window.validation_end_ms <= hi:
        raise ValueError('Pinned broker cost coverage must include both windows')


def _time(x):
    return type(x) is int and x > 0


def _index(source):
    rows = source.read_table(_FILES[1])
    labels = source.read_table(_FILES[2], columns=list(_COLS), filters=[('horizon', 'in', list(HORIZONS))])
    if len(rows) != source.meta.get('feature_rows') or len(labels) > source.meta.get('label_rows', -1):
        raise ValueError('Frozen micro row counts differ')
    by_id = {}
    allowed_symbols = set(source.meta.get('plan', {}).get('symbols', []))
    orders = set()
    for row in rows:
        if row.get('classification', source.meta['classification']) != source.meta['classification']:
            _LOG.warning('DSL_CAMPAIGN_ROW_CLASSIFICATION_DENIED')
            raise PermissionError('MIXED_INPUT_CLASSIFICATIONS')
        rid, symbol, stamp, seq = (row[k] for k in ('row_id', 'instrument_id', 'signal_available_ms', 'decision_seq'))
        observed = row['max_input_available_ms']
        order = (symbol, stamp, seq)
        if (rid in by_id or order in orders or symbol not in allowed_symbols or
                not all(map(_time, (stamp, seq, observed))) or observed > stamp):
            raise ValueError('Ambiguous or noncausal micro feature')
        orders.add(order)
        by_id[rid] = row
    index = {}
    for label in labels:
        rid, horizon, direction = (label[k] for k in ('row_id', 'horizon', 'direction'))
        if horizon not in HORIZONS:
            continue
        row = by_id.get(rid)
        key = rid, horizon, direction
        if (key in index or row is None or row['instrument_id'] != label['instrument_id']
                or direction not in (-1, 1) or isinstance(direction, bool)):
            raise ValueError('Ambiguous or orphaned micro label')
        if label['status'] == 'OK':
            entry, exit_, available = (label[k] for k in ('entry_ms', 'exit_ms', 'label_available_ms'))
            if (label['filled'] is not True or not all(map(_time, (entry, exit_, available)))
                    or not row['signal_available_ms'] <= entry <= exit_ <= available
                    or any(type(label[k]) not in (float, int) or not math.isfinite(label[k])
                           for k in ('normal_bps', 'stress_bps', 'zero_bps', 'mfe_atr', 'mae_atr'))):
                raise ValueError('Invalid frozen executable label')
        index[key] = label
    return rows, index


def _days(sources, start, end):
    calendars = [s.meta.get('trading_days') for s in sources]
    if any(not isinstance(c, list) or not all(type(d) is int and d > 0 for d in c) for c in calendars):
        raise ValueError('Invalid frozen trading calendar')
    common = set.intersection(*(set(c) for c in calendars))
    days = sorted(d for d in common if start // _DAY <= d < end // _DAY)
    if len(days) < 3:
        raise ValueError('Insufficient common calendar days')
    return days


def _view(rows, labels, start, end, days):
    available_days = set(days)
    view = [r for r in rows if start <= r['signal_available_ms'] < end
            and r['signal_available_ms'] // _DAY in available_days]
    ids = {r['row_id'] for r in view}
    # Take only labels knowable by boundary, independently per horizon.
    picked = {k: v for k, v in labels.items() if k[0] in ids and v['status'] == 'OK'
              and v['label_available_ms'] < end and v['entry_ms'] // _DAY in available_days}
    return view, picked, days


def assemble(sources, window, pins, calibrations):
    for source, pin, calibration in zip(sources, pins, calibrations, strict=True):
        _scope(source, window, calibration, pin)
    rows, labels = [], {}
    for source in sources:
        rs, idx = _index(source)
        if labels.keys() & idx.keys():
            raise ValueError('Repeated label identity across sources')
        rows.extend(rs)
        labels.update(idx)
    if len({r['row_id'] for r in rows}) != len(rows):
        raise ValueError('Repeated feature identity across sources')
    rows.sort(key=lambda r: (r['signal_available_ms'], r['decision_seq'], r['instrument_id']))
    symbols = sorted({r['instrument_id'] for r in rows})
    pairs = {
        'XAUUSD': ('EURUSD', 'USDJPY', 'GBPJPY'),
        'EURUSD': ('GBPUSD', 'AUDUSD', 'NZDUSD'),
        'GBPUSD': ('EURUSD', 'AUDUSD', 'NZDUSD'),
    }
    templates = defaultdict(dict)
    for symbol in symbols:
        peers = set(pairs.get(symbol, ())).intersection(symbols)
        if peers:
            templates[symbol] = enrich_context(rows, classification=sources[0].meta['classification'],
                                               target_symbol=symbol, peer_symbols=peers, max_age_ms=90_000)
    for row in rows:
        values = templates[row['instrument_id']].get(row['row_id'], {})
        row.update({key: values.get(key) for key in CONTEXT})
    train = (window.train_start_ms, window.train_end_ms)
    val = (window.validation_start_ms, window.validation_end_ms)
    return tuple(_view(rows, labels, a, b, _days(sources, a, b)) for a, b in (train, val))
