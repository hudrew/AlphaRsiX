"""MT5 live-deal broker slippage calibrator & existing-strategy return extractor (docs/v3.0/11).

Reads real MT5 execution deal logs (CSV or JSON) from an existing profitable strategy and produces:
  1. Session-bucketed empirical broker slippage calibration (`ASIA`, `LONDON`, `OVERLAP`, `NY`, `ROLLOVER`)
     ready to pass to `MicroTableExporter --slippage-calibration`. Scope real TRAIN inputs with
     `--venue` and the exact `--broker-symbol` from the signed partition.
  2. UTC daily return series of the existing strategy for orthogonality scoring in `strategy_miner.py`.

Usage:
    uv run --frozen python slippage_calibrator.py deals.csv --pip-size 0.1 --out calibration.json
"""
from __future__ import annotations

import argparse
from collections import defaultdict
import csv
import datetime as dt
import json
import logging
import math
from pathlib import Path
from typing import Any

from alpharsix_research.io_utils import write_json_utf8
from alpharsix_research.research_contracts import ALLOWED_CLASSIFICATIONS

SESSIONS = ('ASIA', 'LONDON', 'OVERLAP', 'NY', 'ROLLOVER')
DEFAULT_MIN_SLIPPAGE_SAMPLES = 30
VOLATILITY_BUCKETS = ('LOW', 'MID', 'HIGH')
_LOG = logging.getLogger(__name__)


def require_deal_classification(value):
    if not isinstance(value, str) or value not in ALLOWED_CLASSIFICATIONS:
        _LOG.warning('SLIPPAGE_CLASSIFICATION_DENIED')
        raise PermissionError('SLIPPAGE_CLASSIFICATION_DENIED')


def volatility_bucket(value):
    if value in (None, ''):
        return None
    if isinstance(value, bool):
        raise ValueError('volatility_percentile must be numeric in [0, 1]')
    p = float(value)
    if not 0 <= p <= 1:
        raise ValueError('volatility_percentile must be numeric in [0, 1]')
    return VOLATILITY_BUCKETS[min(2, int(3 * p))]


def _bucket_rate(values, parent, minimum):
    if len(values) < minimum:
        source = 'CONFIG_DEFAULT' if parent['source'] == 'CONFIG_DEFAULT' else 'SESSION_FALLBACK'
        return dict(samples=len(values), normal_pips=parent['normal_pips'],
                    stress_pips=parent['stress_pips'], source=source)
    vals = sorted(values)
    normal = max(parent['normal_pips'], round(_percentile(vals, 0.50), 4))
    stress = max(parent['stress_pips'], round(max(1.5 * normal, _percentile(vals, 0.90)), 4))
    return dict(samples=len(vals), normal_pips=normal, stress_pips=stress, source='EMPIRICAL')


def session_for_utc_hour(hour: int) -> str:
    if 0 <= hour <= 6:
        return 'ASIA'
    if 7 <= hour <= 11:
        return 'LONDON'
    if 12 <= hour <= 15:
        return 'OVERLAP'
    if 16 <= hour <= 20:
        return 'NY'
    return 'ROLLOVER'


def _percentile(sorted_vals: list[float], p: float) -> float:
    if not sorted_vals:
        return 0.0
    if len(sorted_vals) == 1:
        return sorted_vals[0]
    pos = max(0.0, min(1.0, p)) * (len(sorted_vals) - 1)
    lo = int(math.floor(pos))
    hi = min(len(sorted_vals) - 1, lo + 1)
    frac = pos - lo
    return sorted_vals[lo] + frac * (sorted_vals[hi] - sorted_vals[lo])


def _parse_utc_ms(raw: Any) -> int:
    if isinstance(raw, (int, float)) and not isinstance(raw, bool):
        v = int(raw)
        return v if v > 10_000_000_000 else v * 1000
    text = str(raw).strip()
    if text.isdigit():
        v = int(text)
        return v if v > 10_000_000_000 else v * 1000
    norm = text[:10].replace('.', '-') + text[10:]
    if norm.endswith('Z'):
        norm = norm[:-1] + '+00:00'
    parsed = dt.datetime.fromisoformat(norm)
    if parsed.tzinfo is None:
        parsed = parsed.replace(tzinfo=dt.timezone.utc)
    return int(parsed.astimezone(dt.timezone.utc).timestamp() * 1000)


def load_deals(path: Path, *, classification: str | None = None) -> list[dict[str, Any]]:
    if classification is not None:
        require_deal_classification(classification)
    path = Path(path)
    if path.suffix.lower() == '.json':
        data = json.loads(path.read_text(encoding='utf-8'))
        if isinstance(data, dict) and 'deals' in data:
            if 'classification' in data:
                require_deal_classification(data['classification'])
                if classification != data['classification']:
                    raise ValueError('Deal classification does not match the declared scope')
            return list(data['deals'])
        if isinstance(data, list):
            return data
        raise ValueError('JSON deal input must be a list or {"deals": [...]}')
    with path.open('r', encoding='utf-8-sig', newline='') as f:
        sample = f.read(2048)
        f.seek(0)
        dialect = csv.Sniffer().sniff(sample, delimiters=',;\t') if sample.strip() else csv.excel
        return list(csv.DictReader(f, dialect=dialect))


def calibrate_from_deals(
    deals: list[dict[str, Any]],
    pip_size: float = 0.1,
    default_normal_pips: float = 0.5,
    default_stress_pips: float = 1.5,
    min_session_samples: int = DEFAULT_MIN_SLIPPAGE_SAMPLES,
    venue: str | None = None,
    broker_symbol: str | None = None,
    *, classification: str | None = None,
) -> dict[str, Any]:
    """Compute per-session adverse slippage (pips) and UTC daily PnL series from MT5 deal records.

    Supported deal columns (case-insensitive aliases):
      - timestamp: `time_utc_ms` | `closeTimeUtcMs` | `openTimeUtcMs` | `time` | `timestamp`
      - slippage directly in pips: `slippage_pips`
      - or adverse price diff: `requested_price` & `fill_price` & `side` (`BUY`/`SELL` or `+1`/`-1`)
      - pre-fill, causal volatility_percentile in [0, 1] (optional; never inferred from PnL)
      - realized net pnl: `net_pnl` | (`profit` + `swap` + `commission`)
    """
    if classification is not None:
        require_deal_classification(classification)
    if classification == 'TRAIN' and (venue is None or broker_symbol is None):
        raise ValueError('TRAIN calibration requires exact venue and broker symbol')
    if not all(math.isfinite(x) for x in (default_normal_pips, default_stress_pips)) or not (
            0 <= default_normal_pips <= default_stress_pips):
        raise ValueError('Invalid default slippage rates')
    if not math.isfinite(pip_size) or pip_size <= 0:
        raise ValueError('pip_size must be positive')
    if type(min_session_samples) is not int or min_session_samples < 1:
        raise ValueError('min_session_samples must be a positive integer')
    if (venue is None) != (broker_symbol is None) or venue is not None and not (venue.strip() and broker_symbol.strip()):
        raise ValueError('Provide both venue and broker symbol for a scoped calibration')

    slips_by_session: dict[str, list[float]] = defaultdict(list)
    slips_by_bucket: dict[tuple[str, str], list[float]] = defaultdict(list)
    all_slips: list[float] = []
    first_observed_ms = last_observed_ms = None
    daily_pnl: dict[str, float] = defaultdict(float)
    valid_deals = 0
    last_deal_ms = None

    for raw_row in deals:
        row = {str(k).strip().lower(): v for k, v in raw_row.items()}
        if 'classification' in row:
            require_deal_classification(row['classification'])
            if row['classification'] != classification:
                raise ValueError('Deal classification does not match the declared scope')
        if broker_symbol is not None and str(row.get('symbol', '')).strip() != broker_symbol:
            continue
        ts_val = (
            row.get('time_utc_ms')
            or row.get('closetimeutcms')
            or row.get('opentimeutcms')
            or row.get('time')
            or row.get('timestamp')
        )
        if ts_val is None or str(ts_val).strip() == '':
            continue
        ts_ms = _parse_utc_ms(ts_val)
        utc_dt = dt.datetime.fromtimestamp(ts_ms / 1000.0, tz=dt.timezone.utc)
        session = session_for_utc_hour(utc_dt.hour)
        day_key = utc_dt.strftime('%Y-%m-%d')
        valid_deals += 1
        last_deal_ms = ts_ms if last_deal_ms is None else max(last_deal_ms, ts_ms)

        slip_pips = None
        if row.get('slippage_pips') not in (None, ''):
            slip_pips = float(row['slippage_pips'])
        elif row.get('requested_price') not in (None, '') and row.get('fill_price') not in (None, ''):
            req = float(row['requested_price'])
            fill = float(row['fill_price'])
            side_raw = str(row.get('side', '')).strip().upper()
            if req > 0 and fill > 0:
                if side_raw in ('BUY', '+1', '1', 'LONG'):
                    slip_pips = (fill - req) / pip_size
                elif side_raw in ('SELL', '-1', 'SHORT'):
                    slip_pips = (req - fill) / pip_size

        if slip_pips is not None and math.isfinite(slip_pips):
            slip_pips = max(0.0, slip_pips)
            slips_by_session[session].append(slip_pips)
            bucket = volatility_bucket(row.get('volatility_percentile'))
            if bucket is not None:
                if classification is None:
                    raise ValueError('Volatility buckets require an explicit classification')
                slips_by_bucket[session, bucket].append(slip_pips)
            all_slips.append(slip_pips)
            first_observed_ms = ts_ms if first_observed_ms is None else min(first_observed_ms, ts_ms)
            last_observed_ms = ts_ms if last_observed_ms is None else max(last_observed_ms, ts_ms)

        if row.get('net_pnl') not in (None, ''):
            daily_pnl[day_key] += float(row['net_pnl'])
        elif row.get('profit') not in (None, ''):
            net = float(row['profit']) + float(row.get('swap') or 0.0) + float(row.get('commission') or 0.0)
            daily_pnl[day_key] += net

    all_sorted = sorted(all_slips)
    global_observed = len(all_sorted) >= min_session_samples
    global_normal = round(_percentile(all_sorted, 0.50), 4) if global_observed else default_normal_pips
    global_stress = (round(max(global_normal * 1.5, _percentile(all_sorted, 0.90)), 4)
                     if global_observed else default_stress_pips)

    sessions_out: dict[str, dict[str, Any]] = {}
    for s in SESSIONS:
        vals = sorted(slips_by_session.get(s, []))
        if len(vals) >= min_session_samples:
            norm = round(_percentile(vals, 0.50), 4)
            stress = round(max(norm * 1.5, _percentile(vals, 0.90)), 4)
            source = 'EMPIRICAL'
        else:
            norm = global_normal
            stress = global_stress
            source = 'GLOBAL_FALLBACK' if global_observed else 'CONFIG_DEFAULT'
        sessions_out[s] = dict(
            samples=len(vals),
            normal_pips=norm,
            stress_pips=stress,
            mean_pips=round(sum(vals) / len(vals), 4) if vals else norm,
            source=source,
        )

    result = dict(
        schema=1,
        kind='BROKER_SLIPPAGE_CALIBRATION',
        pip_size=pip_size,
        venue=venue,
        broker_symbol=broker_symbol,
        valid_deals=valid_deals,
        slippage_samples=len(all_slips),
        first_observed_ms=first_observed_ms,
        last_observed_ms=last_observed_ms,
        global_normal_pips=global_normal,
        global_stress_pips=global_stress,
        sessions=sessions_out,
        existing_strategy_daily_pnl={k: round(daily_pnl[k], 4) for k in sorted(daily_pnl)},
    )

    if classification is not None:
        result.update(classification=classification, disposition='HUMAN_REVIEW_ONLY',
                      last_deal_ms=last_deal_ms)
    if slips_by_bucket:
        result['volatility_percentile_buckets'] = {
            session: {bucket: _bucket_rate(slips_by_bucket[session, bucket], rate, min_session_samples)
                      for bucket in VOLATILITY_BUCKETS}
            for session, rate in sessions_out.items()
        }
    return result


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('deals_file', type=Path)
    parser.add_argument('--pip-size', type=float, default=0.1)
    parser.add_argument('--venue')
    parser.add_argument('--broker-symbol')
    parser.add_argument('--classification', choices=sorted(ALLOWED_CLASSIFICATIONS))
    parser.add_argument('--out', type=Path, required=True)
    args = parser.parse_args()
    result = calibrate_from_deals(load_deals(args.deals_file, classification=args.classification),
                                  pip_size=args.pip_size, venue=args.venue, broker_symbol=args.broker_symbol,
                                  classification=args.classification)
    write_json_utf8(args.out, result)
    print(json.dumps(result, ensure_ascii=False, indent=2, sort_keys=True))


if __name__ == '__main__':
    main()
