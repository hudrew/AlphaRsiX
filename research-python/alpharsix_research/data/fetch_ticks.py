"""Fetch or archive bounded external quote streams; never attest data or fill a license."""
from __future__ import annotations

import argparse
import csv
import datetime as dt
import lzma
import math
from pathlib import Path, PurePosixPath
import re
import stat
import struct
import sys
import tempfile
import time
import urllib.error
import urllib.request
import zipfile

from alpharsix_research.data.ingest_ticks import get_source_adapter, parse_iso_utc_ms
from alpharsix_research.io_utils import read_json_utf8, sha256_file, write_json_utf8

HOUR_MS = 3_600_000
EPOCH = dt.datetime(1970, 1, 1, tzinfo=dt.UTC)
DUKA_ENDPOINT = 'https://datafeed.dukascopy.com/datafeed'
DUKA_SCALES = {'XAUUSD': 1000, 'USDJPY': 1000, 'GBPJPY': 1000, 'EURUSD': 100000}
DUKA_RECORD = struct.Struct('>IIIff')
DUKA_HEADER = ['Gmt time', 'Ask', 'Bid', 'AskVolume', 'BidVolume']
MANIFEST = 'raw_archive_manifest.json'
SCHEMA = 'ALPHARSIX_EXTERNAL_ARCHIVE_V1'
MAX_BI5_BYTES = 32 * 1024**2
MAX_HOUR_RECORDS = 1_000_000
MAX_CSV_BYTES = 512 * 1024**2
MAX_ARCHIVE_BYTES = 4 * 1024**3
MAX_MEMBERS = 512


def regular(path: Path) -> Path:
    if path.is_symlink() or not path.is_file():
        raise ValueError(f'Expected regular file: {path.name}')
    return path


def private_destination(path: Path) -> Path:
    resolved = path.resolve()
    if (any(part.casefold() == 'dashboard_data' for part in resolved.parts)
            or any((folder / '.git').exists() for folder in (resolved, *resolved.parents))):
        raise ValueError('Raw quotes and partitions require private output outside Git and dashboard_data')
    return resolved


def atomic_json(path: Path, content) -> None:
    with tempfile.TemporaryDirectory(prefix='.checkpoint-', dir=path.parent) as staging:
        tmp = Path(staging) / path.name
        write_json_utf8(tmp, content)
        tmp.replace(path)


def utc_ms(value: str) -> int:
    parsed = dt.datetime.fromisoformat(value.replace('Z', '+00:00'))
    if parsed.utcoffset() != dt.timedelta(0) or parsed.microsecond % 1000:
        raise ValueError('Use an explicit UTC time with millisecond precision or coarser')
    delta = parsed.astimezone(dt.UTC) - EPOCH
    ms = delta.days * 86_400_000 + delta.seconds * 1000 + delta.microseconds // 1000
    if ms <= 0:
        raise ValueError('Expected UTC time after the Unix epoch')
    return ms


def _symbol(value: str) -> str:
    if not re.fullmatch(r'[A-Z0-9][A-Z0-9._-]{0,31}', value):
        raise ValueError('Unsupported symbol name')
    return value


def _duka_url(symbol: str, hour_ms: int) -> str:
    d = EPOCH + dt.timedelta(milliseconds=hour_ms)
    # The datafeed uses a zero-based month number.
    return f'{DUKA_ENDPOINT}/{symbol}/{d.year:04d}/{d.month-1:02d}/{d.day:02d}/{d.hour:02d}h_ticks.bi5'


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def _request(url: str) -> bytes:
    opener = urllib.request.build_opener(_NoRedirect())
    with opener.open(url, timeout=20) as resp:
        if resp.status != 200 or resp.geturl() != url:
            raise ValueError('Unexpected Dukascopy response')
        raw = resp.read(MAX_BI5_BYTES + 1)
        if len(raw) > MAX_BI5_BYTES:
            raise ValueError('Dukascopy hour exceeds compressed byte limit')
        return raw


def _download(url, retries, rate_ms, request, sleep):
    for attempt in range(retries + 1):
        sleep(rate_ms / 1000)
        try:
            return request(url)
        except urllib.error.HTTPError as exc:
            if exc.code not in {408, 429, 500, 502, 503, 504} or attempt == retries:
                # 404 does not prove a holiday; no completed checkpoint on an HTTP error.
                raise
        except (TimeoutError, urllib.error.URLError):
            if attempt == retries:
                raise
        sleep(min(30, 2**attempt))
    raise AssertionError('unreachable download state')


def _duka_rows(raw: bytes, hour: int, start: int, end: int, scale: int):
    if not raw:
        return
    decoder = lzma.LZMADecompressor(memlimit=64 * 1024**2)
    decoded = decoder.decompress(raw, max_length=MAX_HOUR_RECORDS * DUKA_RECORD.size + 1)
    if not decoder.eof or decoder.unused_data or len(decoded) % DUKA_RECORD.size or (
            len(decoded) > MAX_HOUR_RECORDS * DUKA_RECORD.size):
        raise ValueError('Truncated, oversized or malformed Dukascopy LZMA hour')
    prev = -1
    for offset, ask, bid, av, bv in DUKA_RECORD.iter_unpack(decoded):
        if (offset < prev or offset >= HOUR_MS or not 0 < bid <= ask
                or not all(math.isfinite(v) and v >= 0 for v in (av, bv))):
            raise ValueError('Invalid or out-of-order Dukascopy quote')
        prev = offset
        ts = hour + offset
        if start <= ts < end:
            d = EPOCH + dt.timedelta(milliseconds=ts)
            yield d.strftime('%Y.%m.%d %H:%M:%S.%f')[:-3], ask / scale, bid / scale, av, bv


def _inventory(path: Path) -> dict:
    return {'file': path.name, 'sha256': sha256_file(path), 'bytes': path.stat().st_size}


def dukascopy(args, *, request=_request, sleep=time.sleep):
    if args.start is None or args.end is None or args.symbol not in DUKA_SCALES:
        raise ValueError('Dukascopy requires an explicit UTC range and a supported symbol')
    start, end = args.start, args.end
    first = start // HOUR_MS * HOUR_MS
    hours = range(first, end, HOUR_MS)
    if not start < end <= int(time.time() * 1000) or not 1 <= len(hours) <= args.max_hours <= 744:
        raise ValueError('Invalid historical Dukascopy interval or hour limit')
    scale = args.scale if args.scale is not None else DUKA_SCALES[args.symbol]
    if not 1 <= scale <= 1_000_000_000 or not 0 <= args.rate_limit_ms <= 60_000 or not 0 <= args.max_retries <= 8:
        raise ValueError('Invalid Dukascopy scale, throttle or retry budget')
    root = args.out_dir
    if root.is_symlink():
        raise ValueError('Untrusted output directory')
    root.mkdir(parents=True, exist_ok=args.resume)
    cache = root / 'hours'
    if cache.is_symlink():
        raise ValueError('Untrusted hourly archive directory')
    cache.mkdir(exist_ok=args.resume)
    checkpoint = root / 'checkpoint.json'
    scope = dict(route='dukascopy', symbol=args.symbol, start_ms=start, end_ms=end, scale=scale,
                 template_version='datafeed-zero-based-month-v1')
    if checkpoint.exists():
        data = read_json_utf8(regular(checkpoint))
        if data.get('scope') != scope or not isinstance(data.get('hours'), dict):
            raise ValueError('Resume parameters do not match checkpoint')
    else:
        if args.resume and (root / MANIFEST).exists():
            raise ValueError('Cannot resume completed archive without checkpoint')
        data = dict(scope=scope, hours={})
        atomic_json(checkpoint, data)
    if set(data['hours']) - {str(h) for h in hours}:
        raise ValueError('Checkpoint hours out of scope')
    monthly = {}
    for hour in hours:
        key = str(hour)
        path = cache / f'{hour}.bi5'
        if key in data['hours']:
            raw = regular(path).read_bytes() if regular(path).stat().st_size <= MAX_BI5_BYTES else b''
            if _inventory(path) != data['hours'][key]['raw'] or path.stat().st_size > MAX_BI5_BYTES:
                raise ValueError('Cached Dukascopy bytes differ from checkpoint')
            rows = sum(1 for _ in _duka_rows(raw, hour, start, end, scale))
            if rows != data['hours'][key]['rows']:
                raise ValueError('Cached Dukascopy row count differs from checkpoint')
        else:
            raw = _download(_duka_url(args.symbol, hour), args.max_retries, args.rate_limit_ms, request, sleep)
            if len(raw) > MAX_BI5_BYTES:
                raise ValueError('Oversized Dukascopy hour')
            rows = sum(1 for _ in _duka_rows(raw, hour, start, end, scale))
            # An interrupted hour without a checkpoint is overwritten only inside this dedicated archive.
            with tempfile.TemporaryDirectory(prefix='.hour-', dir=cache) as staging:
                tmp = Path(staging) / path.name
                tmp.write_bytes(raw)
                tmp.replace(path)
            data['hours'][key] = dict(raw=_inventory(path), rows=rows, empty=not raw or
                                      rows == 0 and not any(_duka_rows(raw, hour, hour, hour + HOUR_MS, scale)))
            atomic_json(checkpoint, data)
        month = (EPOCH + dt.timedelta(milliseconds=hour)).strftime('%Y-%m')
        monthly.setdefault(month, []).append(hour)
    outputs = []
    for month, spans in monthly.items():
        path = root / f'{args.symbol}-{month}.csv'
        with tempfile.TemporaryDirectory(prefix='.month-', dir=root) as staging:
            tmp = Path(staging) / path.name
            with tmp.open('x', encoding='utf-8', newline='') as dest:
                writer = csv.writer(dest)
                writer.writerow(DUKA_HEADER)
                for hour in spans:
                    writer.writerows(_duka_rows(regular(cache / f'{hour}.bi5').read_bytes(), hour, start, end, scale))
            tmp.replace(path)
        outputs.append(_inventory(path))
    return dict(schema=SCHEMA, clock='UTC', **scope, files=outputs,
                successful_hours=len(data['hours']),
                empty_hours=sum(item['empty'] for item in data['hours'].values()),
                hours=[dict(start_ms=h, **data['hours'][str(h)]) for h in hours])


def _input_files(path: Path, formats: set[str]) -> list[Path]:
    if path.is_symlink():
        raise ValueError('Untrusted input path')
    files = sorted(f for f in path.iterdir() if f.suffix.lower() in formats) if path.is_dir() else [path]
    if not files or len(files) > MAX_MEMBERS:
        raise ValueError('Missing inputs or too many archive files')
    for f in files:
        regular(f)
        if f.suffix.lower() not in formats:
            raise ValueError('Unsupported archive file extension')
    return files


def _copy_bounded(src, dest, budget):
    n = 0
    while chunk := src.read(1024**2):
        n += len(chunk)
        if n > budget:
            raise ValueError('Archive exceeds decompressed byte limits')
        dest.write(chunk)
    return n


def _check_csv(path, adapter, symbol):
    """Retain original bytes, check exact format, source identity and per-file ordering."""
    last = None
    with regular(path).open(encoding='utf-8-sig', newline='') as source:
        reader = csv.reader(source)
        header = tuple(v.strip().lower() for v in next(reader, []))
        expected = ('timestamp','bid','ask')
        if adapter.name == 'exness':
            if len(header) not in (4, 5) or header[-4:] != ('symbol', 'timestamp', 'bid', 'ask'):
                raise ValueError('Unexpected Exness CSV header')
        elif header != expected:
            raise ValueError('Expected timestamp,bid,ask header')
        first, count = None, 0
        for cells in reader:
            if not cells:
                continue
            if adapter.name == 'exness' and (
                    len(cells) != len(header) or len(cells) == 5 and cells[0].strip().lower() != 'exness'
                    or cells[-4].strip() != symbol):
                raise ValueError('Exness rows must match the explicit venue and broker symbol')
            if any(',' in cell or '\n' in cell or '\r' in cell for cell in cells) or len(cells) != len(header):
                raise ValueError('Invalid quote CSV shape')
            timestamp = cells[-3] if adapter.name == 'exness' else cells[0]
            if not timestamp.strip().isdigit():
                text = timestamp.strip().strip('"').strip("'")
                if dt.datetime.fromisoformat(text).utcoffset() != dt.timedelta(0):
                    raise ValueError('Archive CSV timestamps require an explicit UTC time')
                if parse_iso_utc_ms(text) <= 0:
                    raise ValueError('Expected UTC time after the Unix epoch')
            tick = adapter.parse_line(','.join(cells), ',', 'UTC', None, None)
            if (tick.status != 'OK' or tick.single_sided or not tick.utc_ms or tick.utc_ms < 0
                    or (last is not None and tick.utc_ms < last)):
                raise ValueError('Invalid, single-sided or out-of-order archive quote')
            first = tick.utc_ms if first is None else first
            last = tick.utc_ms
            count += 1
    if not count:
        raise ValueError('Empty CSV archive')
    return first, last


def _zip_members(archive):
    names = set()
    files = archive.infolist()
    if not 1 <= len(files) <= MAX_MEMBERS:
        raise ValueError('ZIP member count outside permitted budget')
    for member in files:
        name = member.orig_filename
        path = PurePosixPath(name)
        parts = name.rstrip('/').split('/')
        mode = (member.external_attr >> 16) & 0xffff
        if (not parts or not all(re.fullmatch(r'[A-Za-z0-9._ -]+', p) and p not in {'.','..'} for p in parts)
                or path.is_absolute() or '\\' in name or ':' in name or name.casefold() in names
                or stat.S_IFMT(mode) not in {0, stat.S_IFREG, stat.S_IFDIR}
                or member.flag_bits & 1):
            raise ValueError('Unsafe ZIP member path, type, or duplicate')
        names.add(name.casefold())
        if member.is_dir():
            continue
        if (path.suffix.lower() != '.csv' or member.file_size > MAX_CSV_BYTES
                or member.file_size > max(1024**2, 2000 * member.compress_size)):
            raise ValueError('Unsupported or oversized ZIP member')
        yield member


def local_archive(args):
    if args.input is None or args.resume:
        raise ValueError('Local archive requires --input and a new output directory')
    formats = {'.csv', '.zip'} if args.route == 'exness' else {'.csv'}
    sources = _input_files(args.input, formats)
    if args.out_dir.exists() or args.out_dir.is_symlink():
        raise ValueError('Local archive requires a new output directory')
    args.out_dir.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix='.archive-', dir=args.out_dir.parent) as scratch:
        staging = Path(scratch) / 'ready'
        staging.mkdir(mode=0o700)
        result = _stage_local_archive(args, sources, staging)
        write_json_utf8(staging / MANIFEST, result)
        if args.out_dir.exists() or args.out_dir.is_symlink():
            raise ValueError('An output directory appeared during archive preparation')
        staging.rename(args.out_dir)
    return result


def _stage_local_archive(args, sources, staging):
    adapter = get_source_adapter(args.route)
    entries, originals, cumulative = [], [], 0

    def export(fh):
        nonlocal cumulative
        if len(entries) >= MAX_MEMBERS:
            raise ValueError('Exceeded archive CSV budget')
        dest = staging / f'quotes-{len(entries):04d}.csv'
        with dest.open('xb') as out:
            cumulative += _copy_bounded(fh, out, min(MAX_CSV_BYTES, MAX_ARCHIVE_BYTES - cumulative))
        first, last = _check_csv(dest, adapter, args.broker_symbol or args.symbol)
        entries.append(dict(**_inventory(dest), first_ms=first, last_ms=last))

    for src in sources:
        if src.stat().st_size > MAX_ARCHIVE_BYTES:
            raise ValueError('Original archive exceeds byte limit')
        originals.append(_inventory(src))
        if src.suffix.lower() == '.zip':
            with zipfile.ZipFile(src) as archive:
                for member in _zip_members(archive):
                    with archive.open(member) as file:
                        export(file)
        else:
            with src.open('rb') as file:
                export(file)
        if _inventory(src) != originals[-1]:
            raise ValueError('Original archive changed during processing')
    entries.sort(key=lambda item: (item['first_ms'], item['file']))
    if not entries or any(a['last_ms'] >= b['first_ms'] for a, b in zip(entries, entries[1:])):
        raise ValueError('Local archives require nonoverlapping, chronologically ordered intervals')
    return dict(schema=SCHEMA, route=args.route, symbol=args.symbol, broker_symbol=args.broker_symbol or args.symbol,
                clock='UTC', files=entries, originals=originals)


FETCH_ADAPTERS = {'dukascopy': dukascopy, 'exness': local_archive, 'generic_utc': local_archive}


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--route', choices=FETCH_ADAPTERS, required=True)
    parser.add_argument('--symbol', type=_symbol, required=True)
    parser.add_argument('--broker-symbol')
    parser.add_argument('--out-dir', type=Path, required=True)
    parser.add_argument('--input', type=Path)
    parser.add_argument('--start', type=utc_ms)
    parser.add_argument('--end', type=utc_ms)
    parser.add_argument('--scale', type=int)
    parser.add_argument('--rate-limit-ms', type=int, default=200)
    parser.add_argument('--max-retries', type=int, default=3)
    parser.add_argument('--max-hours', type=int, default=168)
    parser.add_argument('--resume', action='store_true')
    args = parser.parse_args(argv)
    try:
        private_destination(args.out_dir)
        result = FETCH_ADAPTERS[args.route](args)
        if args.route == 'dukascopy':
            atomic_json(args.out_dir / MANIFEST, result)
    except (OSError, ValueError, lzma.LZMAError, zipfile.BadZipFile, struct.error, csv.Error, KeyError, TypeError) as exc:
        print(f'Archive not completed: {exc}', file=sys.stderr)
        return 2
    print('ARCHIVE_READY — unsigned; verify license and source separately')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
