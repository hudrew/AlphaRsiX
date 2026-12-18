"""Causal multi-instrument context from admitted feature rows, never from labels."""
from bisect import bisect_right
from collections import defaultdict
import logging
import math

from alpharsix_research.research_contracts import ALLOWED_CLASSIFICATIONS

_LOG = logging.getLogger(__name__)
# Signs orient quoted FX moves toward USD strength; cross pairs do not vote.
_USD_SIGNS = {'EURUSD': -1, 'GBPUSD': -1, 'AUDUSD': -1, 'USDJPY': 1,
              'USDCHF': 1, 'USDCAD': 1}


def _finite(row, key):
    n = row.get(key)
    return n if type(n) in (float, int) and math.isfinite(n) else None


def _sign(n):
    return (n > 0) - (n < 0)


def _vol(row):
    v = _finite(row, 'micro_vol_pct')
    return v if v is not None and 0 <= v <= 1 and row.get('warmup_ready') is True else None


def _relative(target, peers):
    return target - sum(peers) / len(peers) if target is not None and peers else None


def _context(target, peers, expected_peers):
    row, ret = target
    volumes = [v for p, _ in peers if (v := _vol(p)) is not None]
    moves = [r for _, r in peers if r is not None]
    usd = [_USD_SIGNS[p['instrument_id']] * _sign(r) for p, r in peers
           if p['instrument_id'] in _USD_SIGNS and r is not None]
    halts = [p.get('execution_halt') for p, _ in peers]
    halt = True if any(h is True for h in halts) else (
        False if halts and len(halts) == expected_peers and all(h is False for h in halts) else None
    )
    return dict(
        usd_sync_align=-_sign(ret) * _sign(sum(usd)) if ret is not None and usd else None,
        rel_vol_pct_diff=_relative(_vol(row), volumes),
        xau_vs_fx_ret_spread=_relative(ret, moves),
        peer_halt_active=halt,
    )


def _admit(classification):
    if not isinstance(classification, str) or classification not in ALLOWED_CLASSIFICATIONS:
        _LOG.warning('CROSS_SYMBOL_CLASSIFICATION_DENIED')
        raise PermissionError('CROSS_SYMBOL_CLASSIFICATION_DENIED')


def _index(rows, classification):
    index = defaultdict(list)
    ids, decisions = set(), set()
    for row in rows:
        if row.get('classification', classification) != classification:
            _LOG.warning('CROSS_SYMBOL_CLASSIFICATION_DENIED')
            raise PermissionError('CROSS_SYMBOL_CLASSIFICATION_DENIED')
        stamp, observed = row['signal_available_ms'], row['max_input_available_ms']
        if type(stamp) is not int or type(observed) is not int or not 0 <= observed <= stamp:
            raise ValueError('INVALID_CROSS_SYMBOL_INPUT_TIME')
        symbol, rid, seq = row['instrument_id'], row['row_id'], row['decision_seq']
        if type(seq) is not int or rid in ids or (symbol, stamp, seq) in decisions:
            raise ValueError('AMBIGUOUS_CROSS_SYMBOL_ORDER')
        ids.add(rid)
        decisions.add((symbol, stamp, seq))
        index[symbol].append(row)
    return {s: sorted(group, key=lambda r: (r['signal_available_ms'], r['decision_seq']))
            for s, group in index.items()}


def _observations(rows, lookback_ms, max_age_ms):
    times = [r['signal_available_ms'] for r in rows]
    values = []
    for row, stamp in zip(rows, times, strict=True):
        anchor = stamp - lookback_ms
        i = bisect_right(times, anchor) - 1
        prior = rows[i] if i >= 0 and anchor - times[i] <= max_age_ms else {}
        a, b = _finite(prior, 'mid'), _finite(row, 'mid')
        ret = None
        if (prior.get('warmup_ready') is True and row.get('warmup_ready') is True
                and prior.get('execution_halt') is False and row.get('execution_halt') is False
                and a is not None and b is not None and a > 0 and b > 0):
            ret = 10_000 * (b - a) / a
            if not math.isfinite(ret):
                ret = None
        values.append((row, ret))
    return times, values


def enrich_context(rows, *, classification, target_symbol, peer_symbols, max_age_ms,
                   lookback_ms=30_000):
    """Return sidecar by row_id; equal-time peer inputs are eligible, stale peers absent.

    Returns use only sampled mids (not a substitute for native Tick-price labels).
    usd_sync_align measures inverse USD alignment, for a USD-quoted target like gold.
    Metadata classification is not a substitute for signature/data admission.
    """
    _admit(classification)
    if type(max_age_ms) is not int or max_age_ms < 0 or type(lookback_ms) is not int or lookback_ms < 1:
        raise ValueError('INVALID_CROSS_SYMBOL_WINDOW')
    peers = sorted(set(peer_symbols) - {target_symbol})
    index = _index(rows, classification)
    frames = [_observations(index.get(s, []), lookback_ms, max_age_ms) for s in peers]
    _, targets = _observations(index.get(target_symbol, []), lookback_ms, max_age_ms)
    out = {}
    for target in targets:
        stamp = target[0]['signal_available_ms']
        matches = []
        for times, values in frames:
            i = bisect_right(times, stamp) - 1
            if i >= 0 and stamp - times[i] <= max_age_ms:
                matches.append(values[i])
        out[target[0]['row_id']] = _context(target, matches, len(peers))
    return out
