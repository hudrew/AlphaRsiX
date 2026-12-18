"""Build a review-only combination from pre-purged daily return sleeves."""
from datetime import date, timedelta
import logging
import math
from statistics import correlation, fmean, stdev

from alpharsix_research.research_contracts import ALLOWED_CLASSIFICATIONS

_LOG = logging.getLogger(__name__)


def _admit(classification):
    if not isinstance(classification, str) or classification not in ALLOWED_CLASSIFICATIONS:
        _LOG.warning('PORTFOLIO_CLASSIFICATION_DENIED')
        raise PermissionError('PORTFOLIO_CLASSIFICATION_DENIED')


def _days(values):
    values = list(values)
    parsed = [date.fromisoformat(x) for x in values]
    if (len(parsed) < 3 or parsed != sorted(set(parsed))
            or any(x != day.isoformat() for x, day in zip(values, parsed, strict=True))):
        raise ValueError('Expected at least three unique ascending ISO UTC trading days')
    return values, parsed


def _series(by_symbol, days):
    if not isinstance(by_symbol, dict) or not by_symbol:
        raise ValueError('Missing factor symbol returns')
    for symbol, series in by_symbol.items():
        if not isinstance(symbol, str) or not symbol or not isinstance(series, dict) or set(series) != set(days):
            raise ValueError('Incomplete daily evidence; mark observed no-trade days as explicit zero')
        if any(type(x) not in (float, int) or not math.isfinite(x) or x <= -10_000
               for x in series.values()):
            raise ValueError('Invalid net daily return bps')
    return [fmean(by_symbol[s][d] for s in sorted(by_symbol)) for d in days]


def _train(candidates, train_days, limit):
    fit = []
    ids = set()
    for c in candidates:
        name = c['factor_id']
        if not isinstance(name, str) or not name or name in ids:
            raise ValueError('Expected distinct factor identifiers')
        ids.add(name)
        x = _series(c['train_by_symbol'], train_days)
        sigma = stdev(x)
        if sigma > 0:
            fit.append((fmean(x), name, sigma, x, c))
    selected = []
    for fit_row in sorted(fit, key=lambda item: (-item[0], item[1])):
        if all(abs(correlation(fit_row[3], prev[3])) < 0.50 for prev in selected):
            selected.append(fit_row)
        if len(selected) == limit:
            break
    return selected


def _validation(days, selected, weights):
    contributions = {}
    for (_, name, _, _, candidate), weight in zip(selected, weights, strict=True):
        by_symbol = candidate['validation_by_symbol']
        _series(by_symbol, days)  # Coverage and numeric validation, not a fitting input.
        if set(by_symbol) != set(candidate['train_by_symbol']):
            raise ValueError('TRAIN and validation factor symbol scopes differ')
        allocation = weight / len(by_symbol)
        for symbol in sorted(by_symbol):
            subtotal = contributions.setdefault(symbol, [0.0] * len(days))
            for i, day in enumerate(days):
                subtotal[i] += allocation * by_symbol[symbol][day]
    totals = [math.fsum(column) for column in zip(*contributions.values(), strict=True)]
    return totals, {s: math.fsum(xs) for s, xs in sorted(contributions.items())}


def _metrics(totals):
    log_equity = log_peak = max_dd = 0.0
    for value in totals:
        log_equity += math.log1p(value / 10_000)
        log_peak = max(log_peak, log_equity)
        max_dd = max(max_dd, -math.expm1(log_equity - log_peak))
    annual_log_growth = 252 * log_equity / len(totals)
    annualized = math.expm1(annual_log_growth) if annual_log_growth < 700 else None
    drop = math.ceil(len(totals) * .05)
    trimmed = sorted(totals)[:-drop]
    return dict(net_expectancy_bps=fmean(totals), max_drawdown=max_dd,
                calmar=annualized / max_dd if annualized is not None and max_dd > 0 else None,
                top5_removed_days=drop, top5_removed_net_expectancy_bps=fmean(trimmed))


def combine_portfolio(candidates, *, classification, train_days, validation_days, embargo_days=1, limit=6):
    """Fit only on TRAIN days and score once on a separate validation calendar.

    Per-sleeve settlement/labels must already be purged before supplying the daily
    bps results. A minimum calendar buffer adds separation, not a label proof.
    Explicit zero means observed but no trade; unknown days are rejected.
    """
    _admit(classification)
    train, train_dates = _days(train_days)
    validation, validation_dates = _days(validation_days)
    if type(embargo_days) is not int or embargo_days < 1 or type(limit) is not int or not 3 <= limit <= 6:
        raise ValueError('Expected an embargo and a 3-6 candidate limit')
    if validation_dates[0] <= train_dates[-1] + timedelta(days=embargo_days):
        raise ValueError('Validation dates overlap TRAIN or its embargo')
    candidates = list(candidates)
    for candidate in candidates:
        candidate_class = candidate.get('classification', classification)
        _admit(candidate_class)
        if candidate_class != classification:
            raise ValueError('Portfolio candidate classification mismatch')
    selected = _train(candidates, train, limit)
    header = dict(schema=1, kind='PORTFOLIO_CANDIDATE', classification=classification,
                  disposition='HUMAN_REVIEW_ONLY', train_days=train,
                  validation_days=validation, embargo_days=embargo_days)
    if len(selected) < 3:
        return header | dict(status='INSUFFICIENT_ORTHOGONAL_FACTORS', weights={})
    minimum_sigma = min(row[2] for row in selected)
    inv = [minimum_sigma / row[2] for row in selected]
    weights = [value / math.fsum(inv) for value in inv]
    totals, symbols = _validation(validation, selected, weights)
    return header | dict(
        status='INSUFFICIENT_EVIDENCE' if classification == 'SYNTHETIC' else 'DEVELOPMENT_ONLY',
        weights={row[1]: weight for row, weight in zip(selected, weights, strict=True)},
        utc_day_return_bps=dict(zip(validation, totals, strict=True)),
        symbol_contribution_bps=symbols, metrics=_metrics(totals))
