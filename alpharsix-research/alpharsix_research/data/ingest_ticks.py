"""Streaming raw Tick CSV quality auditor, physical TRAIN/HOLDOUT splitter, and proof generator.

Implements 07 §1 (Data Admission & Provenance) and 10 §3 (XAUUSD Pilot / Multi-Market 1..N):
  - Strategy + Registry pattern (TickSourceAdapter / SOURCE_ADAPTERS):
      * mt5          : Local MetaTrader 5 Tick CSV export (default; single file, multi-file, or folder)
      * exness       : Exness official historical tick CSV (UTC)
      * dukascopy    : Dukascopy Bank historical tick CSV (UTC, Ask/Bid order)
      * generic_utc  : Standard UTC epoch-ms or ISO-8601 CSV (timestamp,bid,ask)
  - Zero full-file memory loading (line-by-line streaming across one or more monthly CSVs)
  - Exact broker-clock -> UTC ms conversion aligned with Java BrokerTimeConverter
  - Preserves same-millisecond tick order (never deduplicates same-ms quotes)
  - Enforces physical directory isolation between TRAIN and HOLDOUT (zero holdout stats leaked to TRAIN)
  - Optionally aggregates strictly-causal pre-train H1/H4/D1 warmup bars (close_ms <= train_start_ms)
  - Rejects single-sided / invalid / out-of-order inputs by default (strict quarantine, zero silent fabrication)

Usage:
  # Local MT5 export (single CSV or directory of monthly CSVs):
  uv run --frozen python ingest_ticks.py audit /data/mt5_xauusd/ --symbol XAUUSD --clock US_DST_EET --out /tmp/audit
  uv run --frozen python ingest_ticks.py partition /data/mt5_xauusd/ --format mt5 --symbol XAUUSD --instrument-type CFD --broker-symbol XAUUSD.s \\
      --venue LOCAL_MT5 --source MT5_EXPORT --license BROKER_LOCAL_2026 --instruments config/instruments.yaml \\
      --train-start 2026-01-01T00:00:00Z --holdout-start 2026-05-01T00:00:00Z \\
      --train-out /data/train_xauusd --holdout-out /data/holdout_xauusd

  # Future external source (e.g. Dukascopy / Exness):
  uv run --frozen python ingest_ticks.py partition dukascopy_xau.csv --format dukascopy --clock UTC ...
"""
from __future__ import annotations

import argparse
from dataclasses import dataclass, field
import datetime as dt
import hashlib
import math
from pathlib import Path
import re
import sys
from typing import Any, Protocol
from zoneinfo import ZoneInfo

from alpharsix_research.io_utils import sha256_file, sha256_text, write_json_utf8

SYMBOL_RE = re.compile(r'^[A-Z0-9._-]{2,24}$')
SUPPORTED_CLOCKS = {'US_DST_EET', 'EU_DST_EET', 'UTC'}
SUPPORTED_CALENDARS = {'NY_17_V2', 'UTC_22_V2', 'UTC_00', 'UTC_00_V2'}
SUPPORTED_INSTRUMENT_TYPES = {'SPOT', 'FUTURES', 'EQUITY', 'ETF', 'PERP', 'CFD'}
GAP_THRESHOLD_MS = 300_000
EU_EET_ZONE = ZoneInfo('Europe/Helsinki')

WARMUP_TF_MS: dict[str, int] = {
    'H1': 3_600_000,
    'H4': 14_400_000,
    'D1': 86_400_000,
}


# ---------------- Clock & Timestamp Helpers ----------------

def _nth_sunday(year: int, month: int, n: int) -> dt.date:
    first = dt.date(year, month, 1)
    offset = (6 - first.weekday()) % 7
    return first + dt.timedelta(days=offset + 7 * (n - 1))


def is_us_dst(local_dt: dt.datetime) -> bool:
    """Matches Java BrokerTimeConverter.isUsDst: 2nd Sunday March 02:00 to 1st Sunday Nov 02:00."""
    start = dt.datetime.combine(_nth_sunday(local_dt.year, 3, 2), dt.time(2, 0))
    end = dt.datetime.combine(_nth_sunday(local_dt.year, 11, 1), dt.time(2, 0))
    return start <= local_dt < end


def parse_broker_datetime(date_part: str, time_part: str) -> dt.datetime:
    """Parses MT5 / Dukascopy date + time ('2026.01.05', '14:30:01.123') into naive datetime."""
    d_norm = date_part.strip().replace('/', '.').replace('-', '.')
    dp = d_norm.split('.')
    if len(dp) != 3:
        raise ValueError(f'Invalid date: {date_part}')
    if len(dp[0]) == 4:
        year, month, day = int(dp[0]), int(dp[1]), int(dp[2])
    else:
        # Support DD.MM.YYYY (Dukascopy default CSV format)
        day, month, year = int(dp[0]), int(dp[1]), int(dp[2])

    t_norm = time_part.strip().rstrip('Zz')
    if '.' in t_norm:
        hms, frac = t_norm.split('.', 1)
        micros = int((frac[:6]).ljust(6, '0')) if frac else 0
    else:
        hms, micros = t_norm, 0
    tp = hms.split(':')
    hour = int(tp[0])
    minute = int(tp[1]) if len(tp) > 1 else 0
    second = int(tp[2]) if len(tp) > 2 else 0
    return dt.datetime(year, month, day, hour, minute, second, micros)


def broker_to_utc_ms(local_dt: dt.datetime, clock: str) -> int:
    """Exact mirror of Java BrokerTimeConverter.toUtcMillis."""
    if clock == 'UTC':
        aware = local_dt.replace(tzinfo=dt.timezone.utc)
    elif clock == 'US_DST_EET':
        offset = dt.timezone(dt.timedelta(hours=3 if is_us_dst(local_dt) else 2))
        aware = local_dt.replace(tzinfo=offset)
    elif clock == 'EU_DST_EET':
        aware = local_dt.replace(tzinfo=EU_EET_ZONE)
    else:
        raise ValueError(f'Unsupported clock: {clock}')
    epoch = dt.datetime(1970, 1, 1, tzinfo=dt.timezone.utc)
    delta = aware.astimezone(dt.timezone.utc) - epoch
    return (delta.days * 86_400 + delta.seconds) * 1000 + delta.microseconds // 1000


def utc_ms_to_broker_parts(utc_ms: int, clock: str) -> tuple[str, str, int]:
    """Formats UTC ms into (YYYY.MM.DD, HH:MM:SS, millis) in the partition's broker clock."""
    secs, ms = divmod(utc_ms, 1000)
    inst = dt.datetime.fromtimestamp(secs, tz=dt.timezone.utc)
    if clock == 'UTC':
        local_dt = inst.replace(tzinfo=None)
    elif clock == 'US_DST_EET':
        probe = (inst + dt.timedelta(hours=2)).replace(tzinfo=None)
        offset_h = 3 if is_us_dst(probe) else 2
        local_dt = (inst + dt.timedelta(hours=offset_h)).replace(tzinfo=None)
    elif clock == 'EU_DST_EET':
        local_dt = inst.astimezone(EU_EET_ZONE).replace(tzinfo=None)
    else:
        raise ValueError(f'Unsupported clock: {clock}')
    return local_dt.strftime('%Y.%m.%d'), local_dt.strftime('%H:%M:%S'), ms


def utc_ms_to_broker_str(utc_ms: int, clock: str) -> tuple[str, str]:
    d_str, t_str, _ = utc_ms_to_broker_parts(utc_ms, clock)
    return d_str, t_str


def parse_iso_utc_ms(value: str) -> int:
    text = value.strip().strip('"').strip("'")
    if text.endswith('Z'):
        text = text[:-1] + '+00:00'
    parsed = dt.datetime.fromisoformat(text)
    if parsed.tzinfo is None:
        parsed = parsed.replace(tzinfo=dt.timezone.utc)
    epoch = dt.datetime(1970, 1, 1, tzinfo=dt.timezone.utc)
    delta = parsed.astimezone(dt.timezone.utc) - epoch
    return (delta.days * 86_400 + delta.seconds) * 1000 + delta.microseconds // 1000


def _count_decimals(num_str: str) -> int:
    if '.' not in num_str:
        return 0
    return len(num_str.split('.', 1)[1].rstrip('0'))


def _detect_delimiter(line: str) -> str:
    if '\t' in line:
        return '\t'
    if ',' in line:
        return ','
    if ';' in line:
        return ';'
    return '\t'


# ---------------- Extensible Source Adapters (Strategy + Registry) ----------------

@dataclass(frozen=True)
class ParsedTick:
    status: str  # OK | MALFORMED | INVALID_PRICE
    utc_ms: int | None
    bid: float | None
    ask: float | None
    single_sided: bool
    decimals: int
    raw_bid_str: str = ''
    raw_ask_str: str = ''


class TickSourceAdapter(Protocol):
    name: str
    preserves_raw_mt5_line: bool

    def is_header(self, line: str) -> bool: ...
    def parse_line(
        self,
        line: str,
        delimiter: str,
        clock: str,
        last_bid: float | None,
        last_ask: float | None,
    ) -> ParsedTick: ...


def _validate_bid_ask(
    utc_ms: int,
    bid_str: str,
    ask_str: str,
    last_bid: float | None,
    last_ask: float | None,
) -> ParsedTick:
    single_sided = (bid_str == '') or (ask_str == '')
    if bid_str == '' and ask_str == '':
        return ParsedTick('INVALID_PRICE', utc_ms, None, None, True, 0)
    try:
        bid = float(bid_str) if bid_str != '' else last_bid
        ask = float(ask_str) if ask_str != '' else last_ask
    except ValueError:
        return ParsedTick('INVALID_PRICE', utc_ms, None, None, single_sided, 0)
    if bid is None or ask is None or not math.isfinite(bid) or not math.isfinite(ask) or bid <= 0 or ask < bid:
        return ParsedTick('INVALID_PRICE', utc_ms, None, None, single_sided, 0)
    decimals = max(_count_decimals(bid_str), _count_decimals(ask_str))
    return ParsedTick('OK', utc_ms, bid, ask, single_sided, decimals, bid_str, ask_str)


class Mt5TickAdapter:
    """Native local MetaTrader 5 Tick CSV export (<DATE> <TIME> <BID> <ASK> [<LAST> <VOLUME>])."""
    name = 'mt5'
    preserves_raw_mt5_line = True

    def is_header(self, line: str) -> bool:
        upper = line.upper()
        return 'DATE' in upper or 'BID' in upper

    def parse_line(
        self, line: str, delimiter: str, clock: str, last_bid: float | None, last_ask: float | None
    ) -> ParsedTick:
        cols = [c.strip() for c in line.split(delimiter)]
        if len(cols) < 3:
            return ParsedTick('MALFORMED', None, None, None, False, 0)
        try:
            if ' ' in cols[0]:
                dt_parts = cols[0].split()
                if len(dt_parts) < 2:
                    return ParsedTick('MALFORMED', None, None, None, False, 0)
                local_dt = parse_broker_datetime(dt_parts[0], dt_parts[1])
                bid_str, ask_str = cols[1], cols[2]
            else:
                if len(cols) < 4:
                    return ParsedTick('MALFORMED', None, None, None, False, 0)
                local_dt = parse_broker_datetime(cols[0], cols[1])
                bid_str, ask_str = cols[2], cols[3]
            utc_ms = broker_to_utc_ms(local_dt, clock)
        except Exception:
            return ParsedTick('MALFORMED', None, None, None, False, 0)
        return _validate_bid_ask(utc_ms, bid_str, ask_str, last_bid, last_ask)


class ExnessTickAdapter:
    """Exness official historical tick CSV: "Exness","XAUUSD","2026-01-05 00:00:01.123Z",2650.10,2650.30."""
    name = 'exness'
    preserves_raw_mt5_line = False

    def is_header(self, line: str) -> bool:
        upper = line.upper()
        return 'TIMESTAMP' in upper or 'BID' in upper

    def parse_line(
        self, line: str, delimiter: str, clock: str, last_bid: float | None, last_ask: float | None
    ) -> ParsedTick:
        cols = [c.strip().strip('"').strip("'") for c in line.split(delimiter)]
        if len(cols) not in (4, 5):
            return ParsedTick('MALFORMED', None, None, None, False, 0)
        # The documented CSV begins with Symbol; legacy exports prefix provider.
        try:
            utc_ms = parse_iso_utc_ms(cols[-3])
        except Exception:
            return ParsedTick('MALFORMED', None, None, None, False, 0)
        return _validate_bid_ask(utc_ms, cols[-2], cols[-1], last_bid, last_ask)


class DukascopyTickAdapter:
    """Dukascopy historical tick CSV (UTC): Gmt time,Ask,Bid[,AskVolume,BidVolume]."""
    name = 'dukascopy'
    preserves_raw_mt5_line = False

    def is_header(self, line: str) -> bool:
        upper = line.upper()
        return 'TIME' in upper or 'ASK' in upper or 'BID' in upper

    def parse_line(
        self, line: str, delimiter: str, clock: str, last_bid: float | None, last_ask: float | None
    ) -> ParsedTick:
        cols = [c.strip().strip('"') for c in line.split(delimiter)]
        if len(cols) < 3:
            return ParsedTick('MALFORMED', None, None, None, False, 0)
        try:
            ts_parts = cols[0].split()
            if len(ts_parts) >= 2:
                local_dt = parse_broker_datetime(ts_parts[0], ts_parts[1])
                utc_ms = broker_to_utc_ms(local_dt, 'UTC')
            else:
                utc_ms = parse_iso_utc_ms(cols[0])
        except Exception:
            return ParsedTick('MALFORMED', None, None, None, False, 0)
        # Note: Dukascopy places Ask in col 1 and Bid in col 2
        return _validate_bid_ask(utc_ms, cols[2], cols[1], last_bid, last_ask)


class GenericUtcTickAdapter:
    """Generic UTC tick CSV: timestamp(epoch_ms or ISO-8601),bid,ask."""
    name = 'generic_utc'
    preserves_raw_mt5_line = False

    def is_header(self, line: str) -> bool:
        upper = line.upper()
        return 'TIME' in upper or 'BID' in upper

    def parse_line(
        self, line: str, delimiter: str, clock: str, last_bid: float | None, last_ask: float | None
    ) -> ParsedTick:
        cols = [c.strip().strip('"') for c in line.split(delimiter)]
        if len(cols) < 3:
            return ParsedTick('MALFORMED', None, None, None, False, 0)
        try:
            raw_ts = cols[0]
            if raw_ts.isdigit():
                val = int(raw_ts)
                utc_ms = val if val >= 100_000_000_000 else val * 1000
            else:
                utc_ms = parse_iso_utc_ms(raw_ts)
        except Exception:
            return ParsedTick('MALFORMED', None, None, None, False, 0)
        return _validate_bid_ask(utc_ms, cols[1], cols[2], last_bid, last_ask)


SOURCE_ADAPTERS: dict[str, TickSourceAdapter] = {
    'mt5': Mt5TickAdapter(),
    'exness': ExnessTickAdapter(),
    'dukascopy': DukascopyTickAdapter(),
    'generic_utc': GenericUtcTickAdapter(),
}


def get_source_adapter(fmt: str) -> TickSourceAdapter:
    adapter = SOURCE_ADAPTERS.get(fmt)
    if adapter is None:
        raise ValueError(f'Unsupported tick source format: {fmt} (supported: {sorted(SOURCE_ADAPTERS)})')
    return adapter


def resolve_input_files(inputs: list[Path]) -> list[Path]:
    """Expands files and/or directories into an ordered list of CSV files."""
    files: list[Path] = []
    for item in inputs:
        if item.is_dir():
            found = sorted(p for p in item.iterdir() if p.is_file() and p.suffix.lower() in ('.csv', '.tsv', '.txt'))
            files.extend(found)
        elif item.is_file():
            files.append(item)
        else:
            raise FileNotFoundError(f'Input path not found: {item}')
    if not files:
        raise ValueError('No CSV input files found')
    return files


# ---------------- Quality Stats & Causal Warmup Aggregator ----------------

@dataclass
class QualityStats:
    symbol: str
    clock: str
    source_format: str = 'mt5'
    total_rows: int = 0
    valid_rows: int = 0
    same_ms_rows: int = 0
    exact_duplicate_rows: int = 0
    out_of_order_rows: int = 0
    single_sided_rows: int = 0
    invalid_price_rows: int = 0
    malformed_rows: int = 0
    gaps_over_300s: int = 0
    max_gap_ms: int = 0
    first_utc_ms: int | None = None
    last_utc_ms: int | None = None
    max_decimals: int = 0
    min_spread: float | None = None
    max_spread: float | None = None
    sum_spread: float = 0.0
    per_day_counts: dict[str, int] = field(default_factory=dict)

    _last_ts: int | None = field(default=None, repr=False)
    _last_quote: tuple[int, float, float] | None = field(default=None, repr=False)

    def record_valid(self, utc_ms: int, bid: float, ask: float, decimals: int) -> None:
        self.valid_rows += 1
        self.max_decimals = max(self.max_decimals, decimals)
        spread = ask - bid
        self.min_spread = spread if self.min_spread is None else min(self.min_spread, spread)
        self.max_spread = spread if self.max_spread is None else max(self.max_spread, spread)
        self.sum_spread += spread
        if self.first_utc_ms is None:
            self.first_utc_ms = utc_ms
        self.last_utc_ms = utc_ms
        if self._last_ts is not None:
            gap = utc_ms - self._last_ts
            if gap == 0:
                self.same_ms_rows += 1
            elif gap > 0:
                if gap > self.max_gap_ms:
                    self.max_gap_ms = gap
                if gap > GAP_THRESHOLD_MS:
                    self.gaps_over_300s += 1
        if self._last_quote == (utc_ms, bid, ask):
            self.exact_duplicate_rows += 1
        self._last_ts = utc_ms
        self._last_quote = (utc_ms, bid, ask)
        day_key = dt.datetime.fromtimestamp(utc_ms / 1000.0, tz=dt.timezone.utc).strftime('%Y-%m-%d')
        self.per_day_counts[day_key] = self.per_day_counts.get(day_key, 0) + 1

    def is_clean_original(self) -> bool:
        return (
            self.valid_rows > 0
            and self.valid_rows == self.total_rows
            and self.single_sided_rows == 0
            and self.invalid_price_rows == 0
            and self.out_of_order_rows == 0
            and self.malformed_rows == 0
        )

    def to_dict(self) -> dict[str, Any]:
        mean_spread = (self.sum_spread / self.valid_rows) if self.valid_rows > 0 else None
        raw_tick_size = 10.0 ** (-max(self.max_decimals, 1)) if self.valid_rows > 0 else None
        return {
            'symbol': self.symbol,
            'clock': self.clock,
            'source_format': self.source_format,
            'total_rows': self.total_rows,
            'valid_rows': self.valid_rows,
            'same_ms_rows': self.same_ms_rows,
            'exact_duplicate_rows': self.exact_duplicate_rows,
            'out_of_order_rows': self.out_of_order_rows,
            'single_sided_rows': self.single_sided_rows,
            'invalid_price_rows': self.invalid_price_rows,
            'malformed_rows': self.malformed_rows,
            'gaps_over_300s': self.gaps_over_300s,
            'max_gap_ms': self.max_gap_ms,
            'first_utc_ms': self.first_utc_ms,
            'last_utc_ms': self.last_utc_ms,
            'first_utc_iso': _fmt_utc_iso(self.first_utc_ms),
            'last_utc_iso': _fmt_utc_iso(self.last_utc_ms),
            'raw_tick_size': raw_tick_size,
            'min_spread': self.min_spread,
            'mean_spread': round(mean_spread, 8) if mean_spread is not None else None,
            'max_spread': self.max_spread,
            'utc_days_covered': len(self.per_day_counts),
            'clean_original_bid_ask': self.is_clean_original(),
            'per_day_counts': dict(sorted(self.per_day_counts.items())),
        }


def _fmt_utc_iso(utc_ms: int | None) -> str | None:
    if utc_ms is None:
        return None
    return dt.datetime.fromtimestamp(utc_ms / 1000.0, tz=dt.timezone.utc).strftime('%Y-%m-%dT%H:%M:%S.%f')[:-3] + 'Z'


@dataclass
class _BarState:
    open_ms: int
    close_ms: int
    open: float
    high: float
    low: float
    close: float
    ticks: int


class CausalWarmupAggregator:
    """Aggregates strictly-causal pre-train H1/H4/D1 bars (close_ms <= train_start_ms)."""

    def __init__(self, train_start_ms: int, calendar: str) -> None:
        self.train_start_ms = train_start_ms
        self.calendar = calendar
        self._current: dict[str, _BarState | None] = {tf: None for tf in WARMUP_TF_MS}
        self._closed: dict[str, list[_BarState]] = {tf: [] for tf in WARMUP_TF_MS}

    def _bucket_open_ms(self, utc_ms: int, tf: str) -> int:
        if tf == 'D1' and self.calendar in ('NY_17_V2', 'UTC_22_V2'):
            day_ms = 86_400_000
            shift = 2 * 3_600_000  # 22:00 UTC rollover (DailyRolloverMode.NY_CLOSE)
            return ((utc_ms + shift) // day_ms) * day_ms - shift
        dur = WARMUP_TF_MS[tf]
        return (utc_ms // dur) * dur

    def on_pretrain_tick(self, utc_ms: int, mid: float) -> None:
        if utc_ms >= self.train_start_ms:
            return
        for tf, dur in WARMUP_TF_MS.items():
            open_ms = self._bucket_open_ms(utc_ms, tf)
            close_ms = open_ms + dur
            cur = self._current[tf]
            if cur is None:
                self._current[tf] = _BarState(open_ms, close_ms, mid, mid, mid, mid, 1)
            elif open_ms == cur.open_ms:
                cur.high = max(cur.high, mid)
                cur.low = min(cur.low, mid)
                cur.close = mid
                cur.ticks += 1
            elif open_ms > cur.open_ms:
                if cur.close_ms <= self.train_start_ms:
                    self._closed[tf].append(cur)
                self._current[tf] = _BarState(open_ms, close_ms, mid, mid, mid, mid, 1)

    def finalize(self) -> dict[str, list[_BarState]]:
        for tf, cur in self._current.items():
            if cur is not None and cur.close_ms <= self.train_start_ms:
                self._closed[tf].append(cur)
            self._current[tf] = None
        return self._closed


def _format_quality_md(title: str, stats: dict[str, Any], extra_lines: list[str] | None = None) -> str:
    lines = [
        f'# {title}',
        '',
        '| 指标 | 数值 |',
        '| :--- | ---: |',
        f'| 品种 / 格式 / 时钟 | `{stats["symbol"]}` / `{stats["source_format"]}` / `{stats["clock"]}` |',
        f'| 原始总行数 / 有效双边行 | {stats["total_rows"]} / {stats["valid_rows"]} |',
        f'| 同毫秒保留行 / 精确重复行 | {stats["same_ms_rows"]} / {stats["exact_duplicate_rows"]} |',
        f'| 单边空值 / 无效价 / 逆序 / 格式错 | {stats["single_sided_rows"]} / {stats["invalid_price_rows"]} / {stats["out_of_order_rows"]} / {stats["malformed_rows"]} |',
        f'| 缺口 >300s 次数 / 最大缺口 (ms) | {stats["gaps_over_300s"]} / {stats["max_gap_ms"]} |',
        f'| 点差 Min / Mean / Max | {stats["min_spread"]} / {stats["mean_spread"]} / {stats["max_spread"]} |',
        f'| 推断 rawTickSize / UTC 覆盖天数 | {stats["raw_tick_size"]} / {stats["utc_days_covered"]} |',
        f'| UTC 首末时间 | `{stats["first_utc_iso"]}` ~ `{stats["last_utc_iso"]}` |',
        f'| 纯净原始双边 (`ORIGINAL_BID_ASK`) | `{stats["clean_original_bid_ask"]}` |',
    ]
    if extra_lines:
        lines.extend(['', *extra_lines])
    return '\n'.join(lines) + '\n'


def _write_warmup_bars(
    warmup_dir: Path,
    symbol: str,
    clock: str,
    bars_by_tf: dict[str, list[_BarState]],
    decimals: int,
) -> dict[str, dict[str, Any]]:
    written: dict[str, dict[str, Any]] = {}
    fmt = f'%.{max(decimals, 2)}f'
    for tf, bars in bars_by_tf.items():
        if not bars:
            continue
        warmup_dir.mkdir(parents=True, exist_ok=True)
        dest = warmup_dir / f'{symbol}_{tf}.csv'
        with dest.open('w', encoding='utf-8', newline='\n') as out:
            out.write('DATE,TIME,OPEN,HIGH,LOW,CLOSE,TICKVOL\n')
            for b in bars:
                d_str, t_str = utc_ms_to_broker_str(b.open_ms, clock)
                out.write(
                    f'{d_str},{t_str},{fmt % b.open},{fmt % b.high},{fmt % b.low},{fmt % b.close},{b.ticks}\n'
                )
        written[f'warmup/{dest.name}'] = {
            'bars': len(bars),
            'first_open_ms': bars[0].open_ms,
            'last_close_ms': bars[-1].close_ms,
            'sha256': sha256_file(dest),
        }
    return written


def _ensure_disjoint_dirs(train_out: Path, holdout_out: Path | None) -> None:
    if holdout_out is None:
        return
    t_res = train_out.resolve()
    h_res = holdout_out.resolve()
    if t_res == h_res or t_res in h_res.parents or h_res in t_res.parents:
        raise ValueError(f'TRAIN ({t_res}) and HOLDOUT ({h_res}) directories must be physically disjoint')


def _combine_raw_hashes(file_hashes: dict[str, str]) -> str:
    if len(file_hashes) == 1:
        return next(iter(file_hashes.values()))
    joined = '\n'.join(f'{name}:{digest}' for name, digest in sorted(file_hashes.items()))
    return sha256_text(joined)


def _format_canonical_line(
    original_line: str,
    delimiter: str,
    adapter: TickSourceAdapter,
    parsed: ParsedTick,
    clock: str,
    materialize: bool,
) -> str:
    if adapter.preserves_raw_mt5_line and not (parsed.single_sided and materialize):
        return original_line
    assert parsed.utc_ms is not None and parsed.bid is not None and parsed.ask is not None
    if adapter.preserves_raw_mt5_line and parsed.single_sided and materialize:
        cols = original_line.split(delimiter)
        fmt = f'%.{max(parsed.decimals, 2)}f'
        if ' ' in cols[0].strip():
            cols[1] = fmt % parsed.bid
            cols[2] = fmt % parsed.ask
        else:
            cols[2] = fmt % parsed.bid
            cols[3] = fmt % parsed.ask
        return delimiter.join(cols)
    # Non-MT5 external source adapters emit canonical MT5-compatible dual-sided TSV
    d_str, t_str, ms = utc_ms_to_broker_parts(parsed.utc_ms, clock)
    bid_out = parsed.raw_bid_str if parsed.raw_bid_str else f'{parsed.bid:.{max(parsed.decimals, 2)}f}'
    ask_out = parsed.raw_ask_str if parsed.raw_ask_str else f'{parsed.ask:.{max(parsed.decimals, 2)}f}'
    return f'{d_str}\t{t_str}.{ms:03d}\t{bid_out}\t{ask_out}\t\t0'


# ---------------- Public Audit & Partition Entrypoints ----------------


def _input_keys(input_files: list[Path], keys: list[str] | None):
    if keys is None:
        return [path.name for path in input_files]
    if len(keys) != len(input_files) or len(set(keys)) != len(keys):
        raise ValueError('Each raw input needs a unique inventory key')
    return keys


def audit_raw_csv(
    raw_inputs: Path | list[Path],
    symbol: str,
    clock: str,
    out_dir: Path,
    *,
    source_format: str = 'mt5',
    verify_mt5_flags: bool = False,
    raw_file_keys: list[str] | None = None,
    include_file_ranges: bool = False,
) -> dict[str, Any]:
    if verify_mt5_flags and source_format != 'mt5':
        raise ValueError('Native flags verification requires --format mt5')
    if not SYMBOL_RE.match(symbol):
        raise ValueError(f'Invalid symbol: {symbol}')
    if clock not in SUPPORTED_CLOCKS:
        raise ValueError(f'Unsupported clock: {clock}')
    adapter = get_source_adapter(source_format)
    input_files = resolve_input_files([raw_inputs] if isinstance(raw_inputs, Path) else list(raw_inputs))

    stats = QualityStats(symbol=symbol, clock=clock, source_format=source_format)
    file_hashes: dict[str, str] = {}
    last_bid: float | None = None
    last_ask: float | None = None
    last_ts: int | None = None

    verified_native = 0
    rejected_native = 0
    native_header = ('<DATE>', '<TIME>', '<BID>', '<ASK>', '<LAST>', '<VOLUME>', '<FLAGS>')
    file_ranges = {}
    for raw_csv, key in zip(input_files, _input_keys(input_files, raw_file_keys)):
        first_ms = last_ms = None
        initial_rows = stats.total_rows
        if verify_mt5_flags:
            last_bid = last_ask = None  # no quote state carried between files
        file_hash = hashlib.sha256()
        with raw_csv.open('rb') as bf:
            delimiter = '\t'
            header_checked = False
            for raw_line in bf:
                file_hash.update(raw_line)
                line = raw_line.decode('utf-8-sig', errors='strict').strip()
                if not line:
                    continue
                if not header_checked:
                    header_checked = True
                    delimiter = _detect_delimiter(line)
                    if verify_mt5_flags:
                        actual = tuple(col.strip().upper() for col in line.split(delimiter))
                        if actual != native_header:
                            raise ValueError(f'Native MT5 verification requires the exact FLAGS header: {raw_csv.name}')
                    if adapter.is_header(line):
                        continue
                stats.total_rows += 1
                parsed = adapter.parse_line(line, delimiter, clock, last_bid, last_ask)
                if verify_mt5_flags:
                    cols = [col.strip() for col in line.split(delimiter)]
                    flags = cols[6] if len(cols) == 7 else ''
                    # Bit 2 indicates a Bid update, bit 4 an Ask update.
                    # Do not guess prices or trust inputs whose mask contradicts the CSV.
                    presence = ((2 if cols[2] else 0) | (4 if cols[3] else 0)) if len(cols) == 7 else 0
                    flag_value = int(flags) if re.fullmatch(r'[0-9]{1,10}', flags) else -1
                    reason = (
                        presence == 0 or not 0 <= flag_value <= 0xffffffff
                        or flag_value & 6 != presence or parsed.status != 'OK'
                        or parsed.utc_ms is None
                        or (last_ts is not None and parsed.utc_ms < last_ts)
                        or (parsed.single_sided and
                            (last_bid is None or last_ask is None or last_ts is None
                             or parsed.utc_ms - last_ts > GAP_THRESHOLD_MS))
                    )
                    if reason:
                        rejected_native += 1
                        last_bid = last_ask = None  # reseed with a valid full quote
                        continue
                    if parsed.single_sided:
                        verified_native += 1
                if parsed.single_sided:
                    stats.single_sided_rows += 1
                if parsed.status == 'MALFORMED':
                    stats.malformed_rows += 1
                    continue
                if parsed.status == 'INVALID_PRICE' or parsed.utc_ms is None or parsed.bid is None or parsed.ask is None:
                    stats.invalid_price_rows += 1
                    continue
                if last_ts is not None and parsed.utc_ms < last_ts:
                    stats.out_of_order_rows += 1
                    continue
                last_bid, last_ask, last_ts = parsed.bid, parsed.ask, parsed.utc_ms
                stats.record_valid(parsed.utc_ms, parsed.bid, parsed.ask, parsed.decimals)
                if include_file_ranges:
                    first_ms = parsed.utc_ms if first_ms is None else first_ms
                    last_ms = parsed.utc_ms
        file_hashes[key] = file_hash.hexdigest()
        if include_file_ranges:
            file_ranges[key] = dict(first_ms=first_ms, last_ms=last_ms, rows=stats.total_rows - initial_rows)

    report = stats.to_dict()
    if include_file_ranges:
        report['raw_file_ranges'] = file_ranges
    report['raw_files'] = file_hashes
    report['raw_sha256'] = _combine_raw_hashes(file_hashes)
    if verify_mt5_flags:
        report['native_mt5_flags'] = {
            'passed': stats.valid_rows > 0 and rejected_native == 0,
            'verified_single_sided_updates': verified_native,
            'rejected_rows': rejected_native,
            'scope': 'diagnostic_only_not_train_admission',
        }

    out_dir.mkdir(parents=True, exist_ok=True)
    write_json_utf8(out_dir / 'data_quality_report.json', report)
    (out_dir / 'data_quality_report.md').write_text(
        _format_quality_md(f'{symbol} 原始 Tick 数据质量体检报告', report),
        encoding='utf-8',
    )
    return report


def partition_raw_csv(
    raw_inputs: Path | list[Path],
    *,
    symbol: str,
    venue: str,
    source: str,
    license_id: str,
    instruments_yaml: Path,
    clock: str,
    calendar: str,
    instrument_type: str,
    train_start_ms: int,
    holdout_start_ms: int,
    holdout_end_ms: int | None,
    train_out: Path,
    holdout_out: Path | None,
    source_format: str = 'mt5',
    build_warmup: bool = True,
    mt5_delta_materialize: bool = False,
    broker_symbol: str | None = None,
    raw_file_keys: list[str] | None = None,
) -> dict[str, Any]:
    if not SYMBOL_RE.match(symbol):
        raise ValueError(f'Invalid symbol: {symbol}')
    if clock not in SUPPORTED_CLOCKS:
        raise ValueError(f'Unsupported clock: {clock}')
    if calendar not in SUPPORTED_CALENDARS:
        raise ValueError(f'Unsupported calendar: {calendar}')
    if instrument_type not in SUPPORTED_INSTRUMENT_TYPES:
        raise ValueError(f'Unsupported instrument_type: {instrument_type}')
    if broker_symbol is None and instrument_type == 'CFD':
        raise ValueError('CFD requires an explicit broker_symbol')
    broker_symbol = symbol if broker_symbol is None else broker_symbol
    for label, val in (('venue', venue), ('source', source), ('license', license_id),
                       ('broker_symbol', broker_symbol)):
        if not val.strip() or len(val) > 128 or '|' in val:
            raise ValueError(f'Invalid provenance {label}: {val!r}')
    if train_start_ms <= 0 or train_start_ms >= holdout_start_ms:
        raise ValueError('Require 0 < train_start_ms < holdout_start_ms')
    if holdout_end_ms is not None and holdout_end_ms <= holdout_start_ms:
        raise ValueError('Require holdout_end_ms > holdout_start_ms')
    _ensure_disjoint_dirs(train_out, holdout_out)

    adapter = get_source_adapter(source_format)
    input_files = resolve_input_files([raw_inputs] if isinstance(raw_inputs, Path) else list(raw_inputs))
    spec_sha256 = sha256_file(instruments_yaml)

    train_out.mkdir(parents=True, exist_ok=True)
    if holdout_out is not None:
        holdout_out.mkdir(parents=True, exist_ok=True)

    train_csv = train_out / f'{symbol}.csv'
    holdout_csv = (holdout_out / f'{symbol}.csv') if holdout_out is not None else None

    train_stats = QualityStats(symbol=symbol, clock=clock, source_format=source_format)
    holdout_stats = QualityStats(symbol=symbol, clock=clock, source_format=source_format)
    warmup_agg = CausalWarmupAggregator(train_start_ms, calendar) if build_warmup else None
    file_hashes: dict[str, str] = {}

    last_bid: float | None = None
    last_ask: float | None = None
    last_ts: int | None = None
    header_line = '<DATE>\t<TIME>\t<BID>\t<ASK>\t<LAST>\t<VOLUME>'

    train_fh = train_csv.open('w', encoding='utf-8', newline='\n')
    holdout_fh = holdout_csv.open('w', encoding='utf-8', newline='\n') if holdout_csv is not None else None
    try:
        train_fh.write(header_line + '\n')
        if holdout_fh is not None:
            holdout_fh.write(header_line + '\n')

        for raw_csv, key in zip(input_files, _input_keys(input_files, raw_file_keys)):
            file_hash = hashlib.sha256()
            with raw_csv.open('rb') as bf:
                delimiter = '\t'
                header_checked = False
                for raw_line in bf:
                    file_hash.update(raw_line)
                    line = raw_line.decode('utf-8-sig', errors='strict').strip()
                    if not line:
                        continue
                    if not header_checked:
                        header_checked = True
                        delimiter = _detect_delimiter(line)
                        if adapter.is_header(line):
                            continue

                    parsed = adapter.parse_line(line, delimiter, clock, last_bid, last_ask)
                    utc_ms = parsed.utc_ms
                    in_train = utc_ms is not None and train_start_ms <= utc_ms < holdout_start_ms
                    in_holdout = (
                        utc_ms is not None
                        and utc_ms >= holdout_start_ms
                        and (holdout_end_ms is None or utc_ms < holdout_end_ms)
                    )
                    target_stats = train_stats if in_train else (holdout_stats if in_holdout else None)
                    if target_stats is not None:
                        target_stats.total_rows += 1
                        if parsed.single_sided:
                            target_stats.single_sided_rows += 1
                        if parsed.status == 'MALFORMED':
                            target_stats.malformed_rows += 1
                            continue
                        if parsed.status == 'INVALID_PRICE' or parsed.bid is None or parsed.ask is None:
                            target_stats.invalid_price_rows += 1
                            continue
                        if last_ts is not None and utc_ms < last_ts:
                            target_stats.out_of_order_rows += 1
                            continue
                    else:
                        if parsed.status != 'OK' or utc_ms is None or parsed.bid is None or parsed.ask is None:
                            continue
                        if last_ts is not None and utc_ms < last_ts:
                            continue

                    last_bid, last_ask, last_ts = parsed.bid, parsed.ask, utc_ms
                    if utc_ms < train_start_ms:
                        if warmup_agg is not None:
                            warmup_agg.on_pretrain_tick(utc_ms, (parsed.bid + parsed.ask) / 2.0)
                        continue

                    if in_train:
                        train_stats.record_valid(utc_ms, parsed.bid, parsed.ask, parsed.decimals)
                        out_line = _format_canonical_line(
                            line, delimiter, adapter, parsed, clock, mt5_delta_materialize
                        )
                        train_fh.write(out_line + '\n')
                    elif in_holdout and holdout_fh is not None:
                        holdout_stats.record_valid(utc_ms, parsed.bid, parsed.ask, parsed.decimals)
                        out_line = _format_canonical_line(
                            line, delimiter, adapter, parsed, clock, mt5_delta_materialize
                        )
                        holdout_fh.write(out_line + '\n')
            file_hashes[key] = file_hash.hexdigest()
    finally:
        train_fh.close()
        if holdout_fh is not None:
            holdout_fh.close()

    raw_source_sha256 = _combine_raw_hashes(file_hashes)
    train_report = train_stats.to_dict()
    train_report['raw_files'] = file_hashes
    train_report['raw_source_sha256'] = raw_source_sha256
    train_report['train_start_ms'] = train_start_ms
    train_report['holdout_start_ms'] = holdout_start_ms

    hard_errors = (
        train_stats.valid_rows == 0
        or train_stats.invalid_price_rows > 0
        or train_stats.out_of_order_rows > 0
        or train_stats.malformed_rows > 0
        or (train_stats.single_sided_rows > 0 and not mt5_delta_materialize)
    )
    if hard_errors:
        train_csv.unlink(missing_ok=True)
        if holdout_csv is not None:
            holdout_csv.unlink(missing_ok=True)
        train_report['status'] = 'QUARANTINED'
        write_json_utf8(train_out / 'quarantine_report.json', train_report)
        (train_out / 'quarantine_report.md').write_text(
            _format_quality_md(
                f'{symbol} TRAIN 分区隔离报告（未签发证明）',
                train_report,
                ['> 未通过严格原件准入，已阻止签发 `SYMBOL.json`。请先核查原件质量问题。'],
            ),
            encoding='utf-8',
        )
        return {'status': 'QUARANTINED', 'train_report': train_report}

    train_kind = 'MT5_DELTA_MATERIALIZED' if train_stats.single_sided_rows > 0 else 'ORIGINAL_BID_ASK'
    warmup_summary = (
        _write_warmup_bars(
            train_out / 'warmup', symbol, clock, warmup_agg.finalize(), train_stats.max_decimals
        )
        if warmup_agg is not None
        else {}
    )

    train_sha256 = sha256_file(train_csv)
    train_proof = {
        'symbol': symbol,
        'venue': venue,
        'source': source,
        'license': license_id,
        'source_format': source_format,
        'kind': train_kind,
        'split': 'TRAIN',
        'clock': clock,
        'calendar': calendar,
        'instrument_type': instrument_type,
        'start_ms': train_start_ms,
        'end_ms': holdout_start_ms,
        'holdout_start_ms': holdout_start_ms,
        'sha256': train_sha256,
        'spec_sha256': spec_sha256,
        'raw_source_sha256': raw_source_sha256,
        'broker_symbol': broker_symbol,
        'warmup_sha256': {
            tf: warmup_summary[path]['sha256']
            for tf in ('H1', 'H4', 'D1')
            if (path := f'warmup/{symbol}_{tf}.csv') in warmup_summary
        },
    }
    write_json_utf8(train_out / f'{symbol}.json', train_proof)
    train_report['status'] = 'READY'
    train_report['kind'] = train_kind
    train_report['partition_sha256'] = train_sha256
    train_report['spec_sha256'] = spec_sha256
    train_report['warmup'] = warmup_summary
    write_json_utf8(train_out / 'data_quality_report.json', train_report)
    (train_out / 'data_quality_report.md').write_text(
        _format_quality_md(f'{symbol} TRAIN 分区质量报告', train_report),
        encoding='utf-8',
    )
    (train_out / 'registration_draft.md').write_text(
        _format_registration_draft(train_proof, train_report),
        encoding='utf-8',
    )

    result: dict[str, Any] = {
        'status': 'READY',
        'kind': train_kind,
        'train_proof': train_proof,
        'train_report': train_report,
        'warmup': warmup_summary,
    }

    if holdout_csv is not None and holdout_out is not None and holdout_stats.valid_rows > 0:
        h_kind = 'MT5_DELTA_MATERIALIZED' if holdout_stats.single_sided_rows > 0 else 'ORIGINAL_BID_ASK'
        h_end = holdout_end_ms if holdout_end_ms is not None else (holdout_stats.last_utc_ms + 1)
        h_proof = {
            'symbol': symbol,
            'venue': venue,
            'source': source,
            'license': license_id,
            'source_format': source_format,
            'kind': h_kind,
            'split': 'HOLDOUT',
            'clock': clock,
            'calendar': calendar,
            'instrument_type': instrument_type,
            'broker_symbol': broker_symbol,
            'start_ms': holdout_start_ms,
            'end_ms': h_end,
            'holdout_start_ms': holdout_start_ms,
            'sha256': sha256_file(holdout_csv),
            'spec_sha256': spec_sha256,
            'raw_source_sha256': raw_source_sha256,
        }
        write_json_utf8(holdout_out / f'{symbol}.json', h_proof)
        write_json_utf8(holdout_out / 'holdout_seal.json', holdout_stats.to_dict())
        result['holdout_sealed'] = True
    return result


def _format_registration_draft(proof: dict[str, Any], report: dict[str, Any]) -> str:
    return '\n'.join([
        f'# {proof["symbol"]} 数据准入与实验预登记草稿（对应 07 §2）',
        '',
        '> 自动生成草稿，未冻结、未批准真实揭盲；仅含 `TRAIN` 统计，不含任何 `HOLDOUT` 内容。',
        '',
        '| 字段 | 当前值 |',
        '| :--- | :--- |',
        f'| 品种 / 类型 | `{proof["symbol"]}` / `{proof["instrument_type"]}` |',
        f'| 场所 / 来源 / 适配器 / 许可 | `{proof["venue"]}` / `{proof["source"]}` / `{proof["source_format"]}` / `{proof["license"]}` |',
        f'| 数据类别 / 分区 | `{proof["kind"]}` / `{proof["split"]}` |',
        f'| 时钟 / 日历 | `{proof["clock"]}` / `{proof["calendar"]}` |',
        f'| TRAIN 区间 [start, end) UTC | `{_fmt_utc_iso(proof["start_ms"])}` ~ `{_fmt_utc_iso(proof["end_ms"])}` |',
        f'| HOLDOUT 物理边界 UTC | `{_fmt_utc_iso(proof["holdout_start_ms"])}`（物理隔离目录） |',
        f'| TRAIN CSV SHA-256 | `{proof["sha256"]}` |',
        f'| 原始文件集 SHA-256 | `{proof["raw_source_sha256"]}` |',
        f'| instruments.yaml SHA-256 | `{proof["spec_sha256"]}` |',
        f'| TRAIN 有效 Tick / 覆盖天数 | {report["valid_rows"]} / {report["utc_days_covered"]} |',
        f'| 因果预热文件 | `{sorted(report.get("warmup", {}).keys())}` |',
        '',
    ])


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description='AlphaRsiX streaming Tick CSV auditor & TRAIN/HOLDOUT partitioner')
    sub = parser.add_subparsers(dest='cmd', required=True)

    p_audit = sub.add_parser('audit', help='Audit raw Tick CSV(s) quality without writing proofs')
    p_audit.add_argument('raw_inputs', type=Path, nargs='+', help='One or more raw CSV files or a directory')
    p_audit.add_argument('--format', dest='source_format', default='mt5', choices=sorted(SOURCE_ADAPTERS))
    p_audit.add_argument('--symbol', required=True)
    p_audit.add_argument('--clock', default='US_DST_EET', choices=sorted(SUPPORTED_CLOCKS))
    p_audit.add_argument('--out', type=Path, required=True)
    p_audit.add_argument('--verify-mt5-flags', action='store_true',
                         help='Validate native MT5 quote-change flags for diagnosis only; no TRAIN proof')

    p_part = sub.add_parser('partition', help='Physically split raw Tick CSV(s) into isolated TRAIN and HOLDOUT')
    p_part.add_argument('raw_inputs', type=Path, nargs='+', help='One or more raw CSV files or a directory')
    p_part.add_argument('--format', dest='source_format', default='mt5', choices=sorted(SOURCE_ADAPTERS))
    p_part.add_argument('--symbol', required=True)
    p_part.add_argument('--venue', required=True)
    p_part.add_argument('--source', required=True)
    p_part.add_argument('--license', dest='license_id', required=True)
    p_part.add_argument('--instruments', type=Path, required=True)
    p_part.add_argument('--clock', default='US_DST_EET', choices=sorted(SUPPORTED_CLOCKS))
    p_part.add_argument('--calendar', default='NY_17_V2', choices=sorted(SUPPORTED_CALENDARS))
    p_part.add_argument('--instrument-type', required=True, choices=sorted(SUPPORTED_INSTRUMENT_TYPES))
    p_part.add_argument('--broker-symbol', help='Exact broker instrument name; required for CFD')
    p_part.add_argument('--train-start', required=True, help='ISO-8601 UTC start of TRAIN (inclusive)')
    p_part.add_argument('--holdout-start', required=True, help='ISO-8601 UTC start of HOLDOUT (TRAIN exclusive end)')
    p_part.add_argument('--holdout-end', default=None, help='Optional ISO-8601 UTC end of HOLDOUT (exclusive)')
    p_part.add_argument('--train-out', type=Path, required=True)
    p_part.add_argument('--holdout-out', type=Path, default=None)
    p_part.add_argument('--no-warmup', action='store_true', help='Disable causal pre-train warmup bar aggregation')
    p_part.add_argument(
        '--mt5-delta-materialize',
        action='store_true',
        help='Explicitly materialize MT5 single-sided delta rows (marks kind=MT5_DELTA_MATERIALIZED)',
    )

    args = parser.parse_args(argv)
    if args.cmd == 'audit':
        report = audit_raw_csv(
            args.raw_inputs, args.symbol, args.clock, args.out, source_format=args.source_format,
            verify_mt5_flags=args.verify_mt5_flags,
        )
        print(f'AUDIT {report["symbol"]} ({args.source_format}): valid={report["valid_rows"]}/{report["total_rows"]} '
              f'clean={report["clean_original_bid_ask"]} out={args.out}')
        native = report.get('native_mt5_flags')
        if native is not None:
            print(f'Native MT5 flags: verified updates={native["verified_single_sided_updates"]}, '
                  f'rejected rows={native["rejected_rows"]} (diagnostic only)')
            return 0 if native['passed'] else 2
        return 0

    res = partition_raw_csv(
        args.raw_inputs,
        symbol=args.symbol,
        venue=args.venue,
        source=args.source,
        license_id=args.license_id,
        instruments_yaml=args.instruments,
        clock=args.clock,
        calendar=args.calendar,
        instrument_type=args.instrument_type,
        broker_symbol=args.broker_symbol,
        train_start_ms=parse_iso_utc_ms(args.train_start),
        holdout_start_ms=parse_iso_utc_ms(args.holdout_start),
        holdout_end_ms=parse_iso_utc_ms(args.holdout_end) if args.holdout_end else None,
        train_out=args.train_out,
        holdout_out=args.holdout_out,
        source_format=args.source_format,
        build_warmup=not args.no_warmup,
        mt5_delta_materialize=args.mt5_delta_materialize,
    )
    if res['status'] != 'READY':
        print(f'QUARANTINED {args.symbol}: see {args.train_out / "quarantine_report.json"}', file=sys.stderr)
        return 2
    print(f'READY {args.symbol} ({args.source_format}): kind={res["kind"]} '
          f'train_rows={res["train_report"]["valid_rows"]} warmup={sorted(res["warmup"].keys())}')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
