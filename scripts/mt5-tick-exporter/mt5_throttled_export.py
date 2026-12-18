"""Read-only Windows MT5 history export, using a dedicated portable terminal."""
from __future__ import annotations

import argparse
import csv
from datetime import datetime, timedelta, timezone
from itertools import pairwise
import os
from pathlib import Path
import re
import sys
import tempfile
import time

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / 'alpharsix-research'))
from alpharsix_research.data.ingest_ticks import SUPPORTED_CLOCKS, broker_to_utc_ms, parse_iso_utc_ms, utc_ms_to_broker_parts
from alpharsix_research.io_utils import read_json_utf8, sha256_file, write_json_utf8

CHUNK_SCHEMA = 'ALPHARSIX_MT5_THROTTLED_ARCHIVE_V1'
HEADER = ('<DATE>', '<TIME>', '<BID>', '<ASK>', '<LAST>', '<VOLUME>', '<FLAGS>')
HOUR_MS = 3_600_000
MAX_HOURS = 31 * 24
MAX_CHUNK_ROWS = 2_000_000
MARKER = '.alpharsix-readonly-portable'
EPOCH = datetime(1970, 1, 1, tzinfo=timezone.utc)


def utc_whole_second(value):
    try:
        instant = datetime.fromisoformat(value)
        if instant.utcoffset() is None or instant.microsecond:
            raise ValueError
        return parse_iso_utc_ms(value)
    except (ValueError, OverflowError) as error:
        raise argparse.ArgumentTypeError('Use an ISO timestamp with an offset and whole seconds') from error


def _regular(path):
    return path.is_file() and not (path.is_symlink() or path.is_junction())


def terminal_path(path):
    if (not _regular(path) or path.name.lower() != 'terminal64.exe'
            or not _regular(path.parent / MARKER)):
        raise ValueError(f'Select a dedicated portable terminal64.exe beside a {MARKER} marker')
    return path.resolve()


def _wall_time(ms, clock):
    day, hour, millis = utc_ms_to_broker_parts(ms, clock)
    return datetime.fromisoformat(f"{day.replace('.', '-')}T{hour}+00:00") + timedelta(milliseconds=millis)


def _offset(ms, clock):
    return _wall_time(ms, clock) - (EPOCH + timedelta(milliseconds=ms))


def _sdk_ranges(start, end, clock):
    """SDK takes UTC-aware datetimes carrying the configured server-wall epoch.

    Split a chunk at a clock transition. The range is inclusive in SDK seconds,
    so query through its right edge and keep the UTC checkpoint half-open.
    """
    while start < end:
        offset = _offset(start, clock)
        right = end
        if _offset(end - 1000, clock) != offset:
            lo, hi = start // 1000, (end - 1000) // 1000
            while hi - lo > 1:
                mid = (lo + hi) // 2
                if _offset(mid * 1000, clock) == offset:
                    lo = mid
                else:
                    hi = mid
            right = hi * 1000
        yield start, right, EPOCH + timedelta(milliseconds=start) + offset, (
            EPOCH + timedelta(milliseconds=right) + offset)
        start = right


class TerminalReader:
    """Only price history and read-only identity checks; checkpoint bounds are physical UTC."""
    def __init__(self, mt5, path, venue, clock, startup_attempts=1):
        self.mt5, self.path, self.venue, self.identity = mt5, path, venue, None
        self.clock, self.startup_attempts = clock, startup_attempts

    def __enter__(self):
        for attempt in range(self.startup_attempts):
            if self.mt5.initialize(str(self.path), timeout=10_000, portable=True):
                try:
                    term = self.mt5.terminal_info()
                    if term is not None and term.connected:
                        self._check()
                        return self
                except BaseException:
                    self.mt5.shutdown()
                    raise
            self.mt5.shutdown()
            if attempt + 1 < self.startup_attempts:
                time.sleep(2)
        raise ValueError('Could not connect to the dedicated portable terminal')

    def __exit__(self, *_):
        self.mt5.shutdown()

    def _check(self):
        term, account = self.mt5.terminal_info(), self.mt5.account_info()
        if (term is None or account is None or not term.connected or term.trade_allowed
                or account.trade_allowed or account.server != self.venue or account.login <= 0
                or Path(term.path).resolve() != self.path.parent
                or Path(term.data_path).resolve() != self.path.parent):
            raise ValueError('Expected matching portable data path and venue with both account and terminal read-only')
        if self.identity is not None and self.identity != (account.login, account.server):
            raise ValueError('Terminal account changed during export')
        self.identity = (account.login, account.server)

    def read(self, symbol, start, end):
        self._check()
        info = self.mt5.symbol_info(symbol)
        if info is None or not info.select:
            raise ValueError('Select the matching broker symbol in the dedicated terminal Market Watch')
        result = []
        for left, right, sdk_start, sdk_end in _sdk_ranges(start, end, self.clock):
            ticks = self.mt5.copy_ticks_range(symbol, sdk_start, sdk_end, self.mt5.COPY_TICKS_ALL)
            if ticks is None or self.mt5.last_error()[0] != 1:
                raise ValueError('Terminal returned incomplete quote history; no checkpoint was advanced')
            self._check()
            if len(result) + len(ticks) > MAX_CHUNK_ROWS:
                raise ValueError('Terminal result exceeded chunk row budget; retry with smaller --chunk-hours')
            for tick in ticks:
                wall_ms = int(tick['time_msc'])
                if int(tick['time']) != wall_ms // 1000:
                    raise ValueError('Mismatched terminal quote seconds and milliseconds')
                wall = EPOCH + timedelta(milliseconds=wall_ms)
                if sdk_end <= wall < sdk_end + timedelta(seconds=1):
                    continue  # Inclusive SDK endpoint belongs to the next UTC checkpoint.
                ms = broker_to_utc_ms(wall.replace(tzinfo=None), self.clock)
                if not left <= ms < right or _wall_time(ms, self.clock) != wall:
                    raise ValueError('Terminal quote is outside its requested window or has ambiguous server time')
                # Reject repeated DST hours rather than assign ticks to the wrong fold.
                if self.clock != 'UTC' and any(_wall_time(ms + shift, self.clock) == wall
                                               for shift in (-HOUR_MS, HOUR_MS)):
                    raise ValueError('Terminal quote has ambiguous server time')
                row = {key: tick[key] for key in ('bid', 'ask', 'last', 'volume', 'flags')}
                result.append(dict(row, time_msc=ms, time=ms // 1000))
        return result

def _atomic_json(path, payload):
    with tempfile.NamedTemporaryFile(dir=path.parent, prefix='.json-', delete=False) as tmp:
        temp = Path(tmp.name)
    try:
        write_json_utf8(temp, payload)
        os.replace(temp, path)
    finally:
        temp.unlink(missing_ok=True)


def _archive_entry(path, start, end, rows):
    return dict(file=path.name, sha256=sha256_file(path), start_ms=start, end_ms=end, rows=rows)


def _write_chunk(path, ticks, start, end, broker_clock):
    prev, count = start, 0
    if len(ticks) > MAX_CHUNK_ROWS:
        raise ValueError('Terminal result exceeded chunk row budget; retry with smaller --chunk-hours')
    temp = None
    try:
        with tempfile.NamedTemporaryFile(mode='w', encoding='utf-8', newline='', dir=path.parent,
                                         prefix='.chunk-', delete=False) as tmp:
            temp = Path(tmp.name)
            writer = csv.writer(tmp, dialect='excel-tab', lineterminator='\n')
            writer.writerow(HEADER)
            for tick in ticks:
                ms = int(tick['time_msc'])
                if ms < prev or ms >= end + 1_000 or int(tick['time']) != ms // 1_000:
                    raise ValueError('Nonchronological or out-of-window terminal quote')
                prev = ms
                if ms >= end:
                    continue
                bid, ask, last = (float(tick[field]) for field in ('bid', 'ask', 'last'))
                volume, flags = (int(tick[field]) for field in ('volume', 'flags'))
                if (not 0 < bid <= ask < float('inf') or not 0 <= last < float('inf')
                        or volume < 0 or not 1 <= flags <= 255):
                    raise ValueError('Invalid original bid/ask snapshot, last, volume or flags')
                day, clock, millis = utc_ms_to_broker_parts(ms, broker_clock)
                writer.writerow((day, f'{clock}.{millis:03}', bid, ask, last, volume, flags))
                count += 1
            tmp.flush()
            os.fsync(tmp.fileno())
        os.replace(temp, path)
    finally:
        if temp is not None:
            temp.unlink(missing_ok=True)
    return _archive_entry(path, start, end, count)


def _chunk_path(root, left, right):
    return root / f'ticks_{left}_{right}.csv'


def _checkpoint(path, scope, limits, resume):
    if not path.exists():
        return []
    if not resume or not _regular(path):
        raise ValueError('Existing export checkpoint requires --resume')
    saved = read_json_utf8(path)
    if not isinstance(saved, dict) or set(saved) != {'scope', 'chunks'} or saved['scope'] != scope:
        raise ValueError('Resume source and UTC chunk windows must match the original export')
    chunks = saved['chunks']
    if not isinstance(chunks, list) or len(chunks) >= len(limits):
        raise ValueError('Invalid checkpoint chunk count')
    for (left, right), record in zip(pairwise(limits), chunks):
        name = _chunk_path(path.parent, left, right)
        if (not isinstance(record, dict) or type(record.get('rows')) is not int
                or not 0 <= record['rows'] <= MAX_CHUNK_ROWS or not _regular(name)
                or _archive_entry(name, left, right, record['rows']) != record):
            raise ValueError('Checkpoint chunk identity or SHA-256 mismatch')
    return chunks


def export(reader, *, out, symbol, broker_symbol, venue, start, end, clock, chunk_hours=2,
           sleep_ms=300, resume=False, sleeper=time.sleep):
    if (not re.fullmatch(r'[A-Za-z0-9_.-]{1,32}', symbol)
            or not re.fullmatch(r'[A-Za-z0-9_.-]{1,64}', broker_symbol)
            or not re.fullmatch(r'[A-Za-z0-9_. -]{1,80}', venue)
            or clock not in SUPPORTED_CLOCKS or not 0 < start < end or start % 1_000 or end % 1_000
            or end - start > MAX_HOURS * HOUR_MS or not 1 <= chunk_hours <= 4 or not 0 <= sleep_ms <= 5_000):
        raise ValueError('Invalid source, bounded UTC window (max 31 days), chunk hours or throttle')
    if out.is_symlink() or out.is_junction():
        raise ValueError('Export directory cannot be a link')
    out = out.resolve()
    if any((p / '.git').exists() for p in (out, *out.parents)):
        raise ValueError('Keep quote archives outside Git worktrees')
    out.mkdir(parents=True, exist_ok=resume)
    lock = out / '.export.lock'
    with lock.open('x', encoding='utf-8'):
        pass
    try:
        return _export_locked(reader, out, symbol, broker_symbol, venue, start, end, clock, chunk_hours, sleep_ms,
                              resume, sleeper)
    finally:
        lock.unlink()


def _export_locked(reader, out, symbol, broker_symbol, venue, start, end, clock, chunk_hours, sleep_ms, resume, sleeper):
    scope = dict(schema=CHUNK_SCHEMA, clock=clock, venue=venue, symbol=symbol, broker_symbol=broker_symbol,
                 start_ms=start, end_ms=end, chunk_hours=chunk_hours)
    limits = [*range(start, end, chunk_hours * HOUR_MS), end]
    checkpoint = out / 'export_checkpoint.json'
    final = out / 'raw_archive_manifest.json'
    chunks = _checkpoint(checkpoint, scope, limits, resume)
    if not checkpoint.exists():
        if any(path.name != '.export.lock' for path in out.iterdir()):
            raise ValueError('A new export requires an empty directory')
        _atomic_json(checkpoint, dict(scope=scope, chunks=[]))
    if final.is_symlink() or (final.exists() and not _regular(final)):
        raise ValueError('Unexpected final manifest path')
    if final.exists() and len(chunks) != len(limits) - 1:
        raise ValueError('An incomplete checkpoint cannot have a final manifest')
    for left, right in list(pairwise(limits))[len(chunks):]:
        path = _chunk_path(out, left, right)
        if path.is_symlink() or (path.exists() and not _regular(path)):
            raise ValueError('Destination chunk is not a regular file')
        chunks.append(_write_chunk(path, reader.read(broker_symbol, left, right), left, right, clock))
        _atomic_json(checkpoint, dict(scope=scope, chunks=chunks))
        if sleep_ms and right < end:
            sleeper(sleep_ms / 1_000)
    rows = sum(chunk['rows'] for chunk in chunks)
    if not rows:
        raise ValueError('No quote rows returned; no final archive was published')
    manifest = dict(scope, chunks=chunks, rows=rows, empty_chunks=sum(chunk['rows'] == 0 for chunk in chunks))
    if final.exists():
        if read_json_utf8(final) != manifest:
            raise ValueError('Completed manifest differs from the checkpoint')
    else:
        _atomic_json(final, manifest)
    return manifest


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--terminal-path', type=Path, required=True)
    parser.add_argument('--venue', required=True, help='Exact server of the already configured read-only account')
    parser.add_argument('--symbol', required=True)
    parser.add_argument('--broker-symbol', required=True)
    parser.add_argument('--start', type=utc_whole_second, required=True)
    parser.add_argument('--end', type=utc_whole_second, required=True)
    parser.add_argument('--clock', required=True, choices=sorted(SUPPORTED_CLOCKS),
                        help='Independently verified SDK server clock; start/end remain ISO instants')
    parser.add_argument('--wait-for-terminal', action='store_true', help='Retry read-only connection after launch')
    parser.add_argument('--chunk-hours', type=int, default=2)
    parser.add_argument('--sleep-ms', type=int, default=300)
    parser.add_argument('--out-dir', type=Path, required=True)
    parser.add_argument('--resume', action='store_true')
    args = parser.parse_args(argv)
    try:
        if sys.platform != 'win32':
            raise ValueError('The real MT5 Python adapter runs only on Windows')
        if args.end > time.time_ns() // 1_000_000:
            raise ValueError('Export end must not be in the future')
        path = terminal_path(args.terminal_path)
        # Optional SDK in a separate Windows environment, never a research dependency.
        import MetaTrader5 as mt5
        with TerminalReader(mt5, path, args.venue, args.clock, 3 if args.wait_for_terminal else 1) as reader:
            report = export(reader, out=args.out_dir, symbol=args.symbol, broker_symbol=args.broker_symbol,
                            venue=args.venue, start=args.start, end=args.end, clock=args.clock, chunk_hours=args.chunk_hours,
                            sleep_ms=args.sleep_ms, resume=args.resume)
    except (ImportError, OSError, KeyError, TypeError, ValueError) as error:
        parser.exit(2, f'Export stopped: {error}\n')
    print(f"Exported {report['rows']} quote rows; {report['empty_chunks']} completed empty chunks; review source coverage.")
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
