"""Reject under-stressed TRAIN settlements; never patch immutable return labels."""
import math

from alpharsix_research.evaluation.slippage_calibrator import VOLATILITY_BUCKETS


def _rate(row):
    if not isinstance(row, dict):
        raise ValueError('Missing slippage rate')
    rate = row.get('stress_pips')
    if type(rate) not in (int, float) or not math.isfinite(rate) or rate < 0:
        raise ValueError('Invalid stress slippage rate')
    return rate


def require_stress_coverage(meta, calibration):
    """Conservative envelope over predeclared UTC session/volatility buckets.

    A frozen settlement can run only if it already prices each used session at
    least as harshly as every bucket. This does not use the outcome's volatility.
    """
    if calibration.get('kind') != 'BROKER_SLIPPAGE_CALIBRATION' or calibration.get('schema') != 1:
        raise ValueError('Invalid volatility calibration artifact')
    if meta.get('classification') != 'TRAIN' or calibration.get('classification') != 'TRAIN':
        raise ValueError('Stress coverage requires matching TRAIN artifacts')
    evidence = meta.get('execution_cost_evidence') or {}
    start = (meta.get('training_window') or {}).get('start_ms')
    first, last = calibration.get('first_observed_ms'), calibration.get('last_observed_ms')
    last_deal = calibration.get('last_deal_ms')
    if not (all(type(t) is int for t in (first, last, last_deal, start))
            and 0 < first <= last <= last_deal < start):
        raise ValueError('Calibration must predate the frozen TRAIN window')
    pip = calibration.get('pip_size')
    if (evidence.get('status') != 'PINNED_SCOPE_MATCHED'
            or type(pip) not in (float, int) or not math.isfinite(pip) or pip <= 0
            or any(not isinstance(calibration.get(k), str) or not calibration[k].strip()
                   for k in ('venue', 'broker_symbol'))
            or any(calibration.get(k) != evidence.get(k) for k in ('venue', 'broker_symbol', 'pip_size'))):
        raise ValueError('Calibration scope must match the frozen broker cost evidence')
    used = evidence.get('used_sessions')
    if not isinstance(used, list) or not used:
        raise ValueError('Missing frozen execution sessions')
    required = calibration['volatility_percentile_buckets']
    frozen = evidence.get('calibration_sessions') or {}
    for session in used:
        buckets = required.get(session, {})
        floor = max(_rate(buckets.get(bucket)) for bucket in VOLATILITY_BUCKETS)
        priced = frozen.get(session)
        if _rate(priced) < floor or priced.get('source') == 'CONFIG_DEFAULT':
            raise ValueError('Frozen labels do not cover the calibrated stress envelope')
