"""Stage a bounded local Parquet diagnostic window and optionally run BacktestRunner.

This does not take or produce TRAIN inputs, and does not publish dashboard data.
"""
from __future__ import annotations

import argparse
import csv
import hashlib
import hmac
import json
import os
from datetime import datetime, timedelta, timezone
from pathlib import Path
import re
import subprocess

import pyarrow as pa
import pyarrow.parquet as pq

HOUR_MS = 3_600_000
MAX_ROWS = 500_000
MAX_PARQUET_BYTES = 128 * 1024 * 1024
PURPOSE = b'LOCAL_DIAGNOSTIC_ONLY_NOT_TRAIN'
UTC = timezone.utc
EPOCH = datetime(1970, 1, 1, tzinfo=UTC)
SCHEMA = {'utc_ms': pa.int64(), 'sequence': pa.int64(),
          'bid_cents': pa.int32(), 'ask_cents': pa.int32()}


def parse_utc(value: str) -> int:
    if not re.fullmatch(r'\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(?:\.\d{1,3})?Z', value):
        raise ValueError('Use an ISO UTC timestamp ending in Z, with at most milliseconds')
    instant = datetime.fromisoformat(value)
    return (instant - EPOCH) // timedelta(milliseconds=1)


def quote(value: int) -> str:
    whole, frac = divmod(value, 100)
    return f'{whole}.{frac:02d}'


def run_window(parquet: Path, expected_sha: str, start: int, end: int, out: Path,
               *, jar: Path | None = None, java: str = 'java') -> dict:
    if not re.fullmatch(r'[0-9a-f]{64}', expected_sha):
        raise ValueError('Expected Parquet SHA-256 must be explicit lowercase hex')
    if not 0 < start < end <= start + HOUR_MS:
        raise ValueError('Diagnostic time window must be positive and at most one hour')
    parquet = parquet.resolve(strict=True)
    if not parquet.is_file() or parquet.suffix != '.parquet':
        raise ValueError('A local diagnostic Parquet file is required')
    if jar is not None:
        jar = jar.resolve(strict=True)
        if not jar.is_file() or jar.suffix != '.jar':
            raise ValueError('Use the locally built shaded backtest JAR')
    if out.exists() or out.is_symlink():
        raise ValueError('Output must be a new isolated directory')
    out = out.absolute()
    # The input must already be a selected local diagnostic partition. Hashing verifies the
    # whole bounded file; only overlapping row groups have their quote columns decoded.
    with parquet.open('rb') as src:
        if not 0 < os.fstat(src.fileno()).st_size <= MAX_PARQUET_BYTES:
            raise ValueError('Diagnostic Parquet partition exceeds 128 MiB')
        actual = hashlib.file_digest(src, 'sha256').hexdigest()
        if not hmac.compare_digest(actual, expected_sha):
            raise ValueError('Parquet SHA-256 does not match the selected version')
        src.seek(0)
        pf = pq.ParquetFile(src)
        meta = pf.schema_arrow.metadata or {}
        if meta.get(b'purpose') != PURPOSE or meta.get(b'price_scale') != b'100':
            raise ValueError('Expected a two-decimal local diagnostic preview, not a TRAIN partition')
        source_sha = (meta.get(b'raw_sha256') or b'').decode('ascii')
        if not re.fullmatch(r'[0-9a-f]{64}', source_sha):
            raise ValueError('Missing original CSV SHA-256')
        for field, typ in SCHEMA.items():
            if pf.schema_arrow.get_field_index(field) < 0 or pf.schema_arrow.field(field).type != typ:
                raise ValueError(f'Unexpected diagnostic column: {field}')
        ts_index = pf.schema.names.index('utc_ms')
        groups = []
        prior_group_max = None
        for i in range(pf.num_row_groups):
            rg = pf.metadata.row_group(i)
            s = rg.column(ts_index).statistics
            if not s or not s.has_min_max or s.null_count != 0 or s.min > s.max:
                raise ValueError('Missing or invalid UTC row-group statistics')
            if prior_group_max is not None and s.min < prior_group_max:
                raise ValueError('UTC row groups are not in chronological order')
            prior_group_max = s.max
            if s.max >= start and s.min < end:
                groups.append(i)
        if not groups:
            raise ValueError('No diagnostic quotes in the requested time window')

        out.mkdir(exist_ok=False)
        part = out / 'XAUUSD.csv.part'
        stable = out / 'XAUUSD.csv'
        batch_manifest = out / 'window.json'
        count = 0
        first = last = None
        previous_seq = None
        with part.open('x', encoding='utf-8', newline='') as h:
            writer = csv.writer(h, delimiter='\t', lineterminator='\n')
            writer.writerow(['<DATE>', '<TIME>', '<BID>', '<ASK>', '<LAST>', '<VOLUME>'])
            for batch in pf.iter_batches(row_groups=groups, columns=list(SCHEMA), batch_size=4096):
                for row in batch.to_pylist():
                    ts, seq, bid, ask = (row[k] for k in SCHEMA)
                    if not start <= ts < end:
                        continue
                    if (seq is None or seq < 0 or bid is None or ask is None
                            or not 0 < bid <= ask
                            or (last is not None and (ts < last or seq <= previous_seq))):
                        raise ValueError('Invalid window quote or source sequence')
                    count += 1
                    if count > MAX_ROWS:
                        raise ValueError('Diagnostic window exceeds 500,000 ticks')
                    first = ts if first is None else first
                    last, previous_seq = ts, seq
                    dt = EPOCH + timedelta(milliseconds=ts)
                    writer.writerow([dt.strftime('%Y.%m.%d'), dt.strftime('%H:%M:%S.%f')[:-3],
                                     quote(bid), quote(ask), '', '0'])
        if not count:
            raise ValueError('No diagnostic quotes in the requested time window')
        src.seek(0)
        if not hmac.compare_digest(hashlib.file_digest(src, 'sha256').hexdigest(), expected_sha):
            raise ValueError('Diagnostic partition changed while being read')
        part.rename(stable)

    result = dict(purpose=PURPOSE.decode(), symbol='XAUUSD', parquet_sha256=expected_sha,
                  original_csv_sha256=source_sha, start_utc_ms=start, end_utc_ms_exclusive=end,
                  selected_ticks=count, first_tick_ms=first, last_tick_ms=last,
                  row_groups_decoded=groups, row_groups_total=pf.num_row_groups, java_replayed=False)
    with stable.open('rb') as f:
        result['staged_csv_sha256'] = hashlib.file_digest(f, 'sha256').hexdigest()
    if jar is not None:
        config = out / 'engine-utc.yaml'
        with config.open('x', encoding='ascii') as f:
            f.write('brokerTimeZoneMode: UTC\n')
        reports = out / 'isolated-replay'
        reports.mkdir(exist_ok=False)
        subprocess.run([java, '-jar', str(jar), '--config', str(config), '--symbol', 'XAUUSD',
                        '--tick-csv', str(stable), '--ai-mode', 'off', '--threads', '1',
                        '--output', str(reports)], cwd=out, check=True, timeout=90)
        expected_report = reports / 'XAUUSD' / 'evaluation_report.md'
        if not expected_report.is_file():
            raise RuntimeError('BacktestRunner did not produce the isolated XAUUSD report')
        result['java_replayed'] = True
        with jar.open('rb') as f:
            result['backtest_jar_sha256'] = hashlib.file_digest(f, 'sha256').hexdigest()
    with batch_manifest.open('x', encoding='utf-8') as f:
        f.write(json.dumps(result, indent=2) + '\n')
    return result


def main() -> None:
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--parquet', type=Path, required=True)
    p.add_argument('--sha256', required=True)
    p.add_argument('--start', required=True)
    p.add_argument('--end', required=True)
    p.add_argument('--out', type=Path, required=True)
    p.add_argument('--jar', type=Path)
    args = p.parse_args()
    print(json.dumps(run_window(args.parquet, args.sha256, parse_utc(args.start),
                                parse_utc(args.end), args.out, jar=args.jar), indent=2))


if __name__ == '__main__':
    main()
