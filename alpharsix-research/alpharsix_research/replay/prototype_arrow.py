"""Columnar masks for unchanged, built-in neighbor rules; custom plugins stay Python."""
import math

import pyarrow as pa
import pyarrow.compute as pc

# Predicates are evaluated only on the same feature rows the guarded Python rules see.
_COMMON = (('execution_halt', 'equal', False), ('warmup_ready', 'equal', True),
           ('spread_to_atr1m', 'less_equal', 'max_spread_atr'))
_RULES = {
    'proto_sweep_reversal': (
        (('micro_tick_rate_z', 'greater_equal', 'min_tick_z'),),
        (('trigger_type', 'equal', ('RECLAIM_LOW',)), ('quote_imbalance_10s', 'greater_equal', 'min_imb_10s')),
        (('trigger_type', 'equal', ('RECLAIM_HIGH',)), ('quote_imbalance_10s', 'less_equal', '-min_imb_10s')),
    ),
    'proto_absorption_breakout': (
        (('micro_er30s', 'greater_equal', 'min_er30s'), ('absorption_ratio_10s', 'greater_equal', 'min_absorption')),
        (('quote_imbalance_10s', 'greater_equal', 'min_imb_10s'), ('micro_delta_mid_30s_atr', 'greater', 0.25)),
        (('quote_imbalance_10s', 'less_equal', '-min_imb_10s'), ('micro_delta_mid_30s_atr', 'less', -0.25)),
    ),
    'proto_session_breakout': (
        (('session_code', 'is_in', ('LONDON', 'OVERLAP')), ('adr_usage_ratio', 'less_equal', 'max_adr_usage'),
         ('m5_adx', 'greater_equal', 'min_m5_adx')),
        (('h1_direction', 'equal', 1), ('dist_high15m_atr', 'less_equal', 0.0),
         ('quote_imbalance_30s', 'greater_equal', 'min_imb_30s')),
        (('h1_direction', 'equal', -1), ('dist_low15m_atr', 'less_equal', 0.0),
         ('quote_imbalance_30s', 'less_equal', '-min_imb_30s')),
    ),
    'proto_micro_exhaustion': (
        (('micro_pullback_30s', 'greater_equal', 'min_pullback_30s'),
         ('micro_flip_rate_120s', 'less_equal', 'max_flip_rate')),
        (('vwap_dev_atr', 'less_equal', '-min_vwap_dev_atr'), ('quote_imbalance_3s', 'greater', 0.0)),
        (('vwap_dev_atr', 'greater_equal', 'min_vwap_dev_atr'), ('quote_imbalance_3s', 'less', 0.0)),
    ),
}


def _columns(rows, rule):
    names = {'row_id', *(key for clause in (*rule, _COMMON) for key, _, _ in clause)}
    cols = {key: pa.array([row.get(key) for row in rows]) for key in names}
    for column in cols.values():
        if column.null_count or ((pa.types.is_integer(column.type) or pa.types.is_floating(column.type))
                                 and not pc.all(pc.is_finite(column)).as_py()):
            return None
    return cols


def _predicate(column, operation, value):
    if operation == 'is_in':
        return pc.is_in(column, value_set=pa.array(value, type=column.type))
    return pc.call_function(operation, [column, value[0] if isinstance(value, tuple) else value])


def _mask(cols, clauses, params):
    result = None
    for key, operation, value in clauses:
        if isinstance(value, str):
            value = -params[value[1:]] if value.startswith('-') else params[value]
        comp = _predicate(cols[key], operation, value)
        result = comp if result is None else pc.and_(result, comp)
    return result


def build_neighbor_scorer(name, rows, fn, defaults):
    rule = _RULES.get(name)
    if rule is None or not rows:
        return lambda params: fn(rows, **params)
    try:
        columns = _columns(rows, rule)
    except (TypeError, ValueError, OverflowError, pa.ArrowException):
        columns = None
    if columns is None:
        return lambda params: fn(rows, **params)
    common, long, short = rule

    def score(params):
        bound = defaults | params
        if any(type(v) not in (int, float) or not math.isfinite(v) for v in bound.values()):
            return fn(rows, **params)
        try:
            usable = _mask(columns, _COMMON + common, bound)
            buy = pc.and_(usable, _mask(columns, long, bound))
            sell = pc.and_(usable, _mask(columns, short, bound))
            ids = columns['row_id']
            result = dict.fromkeys(pc.filter(ids, buy).to_pylist(), 1)
            result.update(dict.fromkeys(pc.filter(ids, sell).to_pylist(), -1))
            return result
        except (pa.ArrowException, TypeError, OverflowError):
            return fn(rows, **params)

    return score
