"""Per-day Sharpe and Bailey–López de Prado DSR (Eq. 2), for offline diagnostics.

https://davidhbailey.com/dhbpapers/deflated-sharpe.pdf
Count all attempts conservatively as independent for the trial penalty, but
estimate Sharpe dispersion from comparable completed trials only. This does
not correct serial dependence in daily returns or itself qualify a candidate.
"""
import math
from statistics import NormalDist, fmean, pstdev, stdev

_GAMMA = 0.5772156649015329
_NORMAL = NormalDist()


def _finite(value):
    return type(value) in (float, int) and math.isfinite(value)


def sharpe(daily_returns):
    """Nonannualized, zero-risk-free Sharpe using sample standard deviation."""
    rows = tuple(daily_returns)
    if len(rows) < 2 or not all(_finite(v) for v in rows):
        return None
    try:
        sigma = stdev(rows)
        value = fmean(rows) / sigma if sigma > 0 else None
        return value if _finite(value) else None
    except (OverflowError, ValueError):
        return None


def deflated_sharpe(daily_returns, trial_sharpes, *, total_attempts):
    """Return DSR confidence, or None if no defensible value is measurable.

    Trial estimates must all share the daily frequency, net-cost convention
    and comparable sample windows. Provide None for unmeasurable attempts or
    omit them from trial_sharpes; their attempts still enter total_attempts.
    """
    rows, estimates = tuple(daily_returns), tuple(trial_sharpes)
    if (len(rows) < 4 or type(total_attempts) is not int or total_attempts < max(2, len(estimates))
            or any(v is not None and not _finite(v) for v in estimates)):
        return None
    estimates = tuple(v for v in estimates if v is not None)
    sr = sharpe(rows)
    if sr is None or len(estimates) < 2:
        return None
    try:
        trial_sigma = stdev(estimates)
        if not math.isfinite(trial_sigma) or trial_sigma <= 0:
            return None
        # Symmetry avoids rounding (1 - tiny probability) up to 1.
        tail = 1 / total_attempts
        threshold = -trial_sigma * ((1 - _GAMMA) * _NORMAL.inv_cdf(tail)
                                    + _GAMMA * _NORMAL.inv_cdf(tail / math.e))
        mean, sigma = fmean(rows), pstdev(rows)
        standardized = [(x - mean) / sigma for x in rows]
        skew = fmean(x ** 3 for x in standardized)
        kurtosis = fmean(x ** 4 for x in standardized)  # Not excess kurtosis.
        variance_term = 1 - skew * sr + (kurtosis - 1) * sr ** 2 / 4
        if not math.isfinite(variance_term) or variance_term <= 0:
            return None
        score = (sr - threshold) * math.sqrt(len(rows) - 1) / math.sqrt(variance_term)
        return _NORMAL.cdf(score) if math.isfinite(score) else None
    except (OverflowError, ValueError, ZeroDivisionError):
        return None
