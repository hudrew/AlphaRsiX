"""Offline route selection, strict quote audit, and unsigned, disjoint research partitions."""
from __future__ import annotations

import argparse
import csv
import hashlib
import json
from datetime import timedelta
from pathlib import Path
import re
import shutil
import stat
import sys
from tempfile import TemporaryDirectory

import alpharsix_research.data.export_mt5_train as export_mt5_train
from alpharsix_research.data.fetch_ticks import MANIFEST, SCHEMA, private_destination, regular, utc_ms
from alpharsix_research.data.ingest_ticks import (SUPPORTED_CALENDARS, SUPPORTED_CLOCKS, SUPPORTED_INSTRUMENT_TYPES,
                          audit_raw_csv, broker_to_utc_ms, partition_raw_csv)
from alpharsix_research.io_utils import sha256_file, write_json_utf8

MT5_SCHEMA = 'ALPHARSIX_MT5_THROTTLED_ARCHIVE_V1'
HEX_SHA = re.compile(r'[0-9a-f]{64}')
PLACEHOLDER = re.compile(r'(?i)(?:^|[^A-Z0-9])(TBD|PLACEHOLDER|REVIEW|TODO|UNKNOWN)(?:[^A-Z0-9]|$)')


def _manifest(root: Path):
    p = regular(root / MANIFEST)
    if p.stat().st_size > 4 * 1024**2:
        raise ValueError('Archive manifest exceeds size limit')
    raw = p.read_bytes()
    if len(raw) > 4 * 1024**2:
        raise ValueError('Archive manifest exceeds size limit')
    doc = json.loads(raw.decode('utf-8-sig'))
    if not isinstance(doc, dict):
        raise ValueError('Expected archive manifest object')
    return doc, hashlib.sha256(raw).hexdigest()


def _files(root: Path, items: list):
    if not isinstance(items, list) or not 1 <= len(items) <= 2048:
        raise ValueError('Missing or oversized archive inventory')
    files, names = [], set()
    for item in items:
        if not isinstance(item, dict):
            raise ValueError('Invalid archive inventory item')
        name, digest = item.get('file'), item.get('sha256')
        if (not isinstance(name, str) or not re.fullmatch(r'[A-Za-z0-9_.-]+\.csv', name, re.I)
                or name.casefold() in names or not isinstance(digest, str) or not HEX_SHA.fullmatch(digest)):
            raise ValueError('Invalid or duplicate archive filename or digest')
        path = regular(root / name)
        if ('bytes' in item and (type(item['bytes']) is not int or item['bytes'] != path.stat().st_size)
                or sha256_file(path) != digest):
            raise ValueError('Archived CSV differs from recorded bytes')
        names.add(name.casefold())
        files.append(path)
    return files


def _valid_window(start, end):
    if type(start) is not int or type(end) is not int or not 0 < start < end:
        raise ValueError('Invalid archive window')
    return start, end


def _external(args, root, fmt):
    if args.clock != 'UTC':
        raise ValueError('External archives require UTC')
    doc, digest = _manifest(root)
    expected_symbol = args.broker_symbol or args.symbol
    if ((doc.get('schema'), doc.get('route'), doc.get('clock'), doc.get('symbol')) != (
            SCHEMA, fmt, 'UTC', args.symbol)
            or doc.get('broker_symbol', args.symbol) != expected_symbol):
        raise ValueError('External archive scope does not match route and requested instrument')
    items = doc.get('files')
    files = _files(root, items)
    if fmt == 'dukascopy':
        start, end = _valid_window(doc.get('start_ms'), doc.get('end_ms'))
        windows = [(start, end, None, False)] * len(items)
    else:
        windows = []
        for item in items:
            first, last = item.get('first_ms'), item.get('last_ms')
            if type(last) is not int:
                raise ValueError('Invalid external CSV endpoint')
            left, right = _valid_window(first, last + 1)
            if windows and windows[-1][1] > left:
                raise ValueError('External archive files must be ordered and nonoverlapping')
            windows.append((left, right, None, True))
        start, end = windows[0][0], windows[-1][1]
    return files, doc, fmt, digest, (start, end), windows


def _python_mt5(args, root):
    doc, digest = _manifest(root)
    if ((doc.get('schema'), doc.get('clock'), doc.get('venue'), doc.get('symbol'), doc.get('broker_symbol')) != (
            MT5_SCHEMA, args.clock, args.venue, args.symbol, args.broker_symbol or args.symbol)
            or doc.get('route', 'mt5_throttled_python') != 'mt5_throttled_python'):
        raise ValueError('MT5 archive scope mismatch')
    items = doc.get('chunks')
    paths = _files(root, items)
    first, end_ms = _valid_window(doc.get('start_ms'), doc.get('end_ms'))
    last = first
    rows = empty = 0
    windows = []
    for item in items:
        count, start, end = (item.get(key) for key in ('rows', 'start_ms', 'end_ms'))
        if (not all(type(v) is int for v in (count, start, end)) or count < 0 or start != last or end <= start):
            raise ValueError('MT5 archive checkpoints must be complete and contiguous')
        last = end
        rows += count
        empty += count == 0
        windows.append((start, end, count, False))
    if last != end_ms or type(doc.get('rows')) is not int or rows != doc['rows'] or not rows or (
            type(doc.get('empty_chunks')) is not int or empty != doc['empty_chunks']):
        raise ValueError('MT5 archive coverage or row counts do not match')
    return paths, doc, 'mt5', digest, (first, last), windows


def _mql5(args, root):
    path = regular(root / 'export.tsv')
    if path.stat().st_size > 64 * 1024:
        raise ValueError('MQL5 completion record exceeds size limit')
    with path.open(encoding='utf-8-sig', newline='') as fd:
        pairs = list(csv.reader(fd, delimiter='\t'))
    fields = dict(pairs)
    if (len(fields) != len(pairs) or args.symbol != export_mt5_train.SYMBOL
            or (fields.get('schema'), fields.get('server'), fields.get('symbol')) != (
                export_mt5_train.SCHEMA, args.venue, args.broker_symbol or args.symbol)):
        raise ValueError('MQL5 archive scope or completion record mismatch')
    start, end = (broker_to_utc_ms(export_mt5_train.EPOCH + timedelta(seconds=int(fields[k])), args.clock)
                  for k in ('train_start_server', 'train_end_server'))
    if start > args.train_start or end < (args.holdout_end or args.holdout_start):
        raise ValueError('Completed MQL5 archive does not cover requested windows')
    ticks = regular(root / 'ticks.csv')
    return [ticks], dict(schema='ALPHARSIX_MQL5_ARCHIVE_V1', clock=args.clock,
                         tick_rows=int(fields['tick_rows']), files=[dict(file=ticks.name, sha256=sha256_file(ticks))],
                         completion_sha256=sha256_file(path)), 'mt5', None, (start, end), [(start, end, int(fields['tick_rows']), False)]


ROUTES = {
    'external_dukascopy': lambda args, root: _external(args, root, 'dukascopy'),
    'external_exness': lambda args, root: _external(args, root, 'exness'),
    'external_generic_utc': lambda args, root: _external(args, root, 'generic_utc'),
    'mt5_throttled_python': _python_mt5,
    'mt5_mql5_readonly': _mql5,
}


def _archive_set(args):
    if args.route == 'mt5_mql5_readonly' and len(args.raw_input) != 1:
        raise ValueError('MQL5 uses a single export.tsv completion record')
    paths, keys, hashes, windows, receipts = [], [], {}, {}, []
    first = last = None
    fmt = None
    multi = len(args.raw_input) > 1
    mt5 = args.route == 'mt5_throttled_python'
    for index, root in enumerate(args.raw_input, start=1):
        files, doc, fmt, digest, (start, end), ranges = ROUTES[args.route](args, root)
        if last is not None and (start < last or mt5 and start != last):
            raise ValueError('Archives must be ordered, nonoverlapping and contiguous for MT5 Python')
        first = start if first is None else first
        last = end
        receipts.append(dict(manifest_sha256=digest, manifest=doc))
        items = doc['chunks'] if mt5 else doc['files']
        for path, item, window in zip(files, items, ranges, strict=True):
            # Exporters reuse basenames across archives; keep the full ordered digest inventory.
            key = f'{index:06d}/{path.name}' if multi else path.name
            paths.append(path)
            keys.append(key)
            hashes[key] = item['sha256']
            windows[key] = window
    if mt5 and (first > args.train_start or last < (args.holdout_end or args.holdout_start)):
        raise ValueError('MT5 archive set does not cover requested windows')
    receipt = dict(schema='ALPHARSIX_RAW_ARCHIVE_SET_V1', route=args.route,
                   archives=receipts) if multi else receipts[0]['manifest']
    return paths, keys, hashes, windows, receipt, fmt


def _matches_file_ranges(actual, expected):
    for key, (start, end, count, exact) in expected.items():
        entry = actual[key]
        first, last = entry['first_ms'], entry['last_ms']
        if count is not None and entry['rows'] != count:
            return False
        if first is None:
            if exact:
                return False
        elif not start <= first <= last < end or exact and (first != start or last != end - 1):
            return False
    return True


def _contains(a: Path, b: Path):
    return a.is_relative_to(b) or b.is_relative_to(a)


def _output_pair(args):
    train, holdout = map(private_destination, (args.train_out, args.holdout_out))
    sources = [root.resolve() for root in args.raw_input]
    if (_contains(train, holdout) or any(_contains(train, src) or _contains(holdout, src) for src in sources)
            or any(p.is_symlink() or p.exists() for p in (args.train_out, args.holdout_out))):
        raise ValueError('Use fresh sibling TRAIN and HOLDOUT outside raw inputs and dashboard_data')
    return train, holdout


def _cost_review(args, transient, stage_train):
    if args.route != 'mt5_mql5_readonly' or not args.export_dir:
        if args.export_dir:
            raise ValueError('--export-dir is only valid for mt5_mql5_readonly')
        return
    # The completion record must cover this TRAIN window exactly before deal log linkage.
    if args.deals_start is None or args.deals_end is None:
        raise ValueError('Use a TRAIN-only completed MQL5 export and an explicit prior deals window')
    deal_args = argparse.Namespace(clock=args.clock, train_start=args.train_start, train_end=args.holdout_start,
                                   deals_start=args.deals_start, deals_end=args.deals_end,
                                   export_dir=args.export_dir, out=transient / 'cost-review',
                                   requests=args.requests, request_evidence=args.request_evidence,
                                   instruments=args.instruments, pip_size=args.pip_size,
                                   license_reference=args.license_id)
    utc, server = export_mt5_train._bounds(deal_args)
    export_mt5_train._prepare(deal_args, utc, server)
    reviewed = stage_train / 'cost_review'
    reviewed.mkdir(mode=0o700)
    for name in ('deals.csv', 'deals-server.csv', 'slippage-calibration.candidate.json', 'export-review.json'):
        p = deal_args.out / name
        if p.is_file():
            shutil.copyfile(p, reviewed / name)


def prepare(args):
    regular(args.instruments)
    if not args.license_id.strip() or PLACEHOLDER.search(args.license_id):
        raise ValueError('An actual provenance license reference is required; placeholders are prohibited')
    if not args.raw_input or any(root.is_symlink() or not root.is_dir() for root in args.raw_input):
        raise ValueError('Expected a completed local archive directory')
    train, holdout = _output_pair(args)
    if not args.train_start < args.holdout_start or (
            args.holdout_end is not None and args.holdout_end <= args.holdout_start):
        raise ValueError('Invalid TRAIN/HOLDOUT boundaries')
    paths, keys, hashes, windows, manifest, fmt = _archive_set(args)
    for path in (train, holdout):
        path.parent.mkdir(parents=True, exist_ok=True)
    with TemporaryDirectory(prefix='.train-preflight-', dir=train.parent) as workspace, (
            TemporaryDirectory(prefix='.holdout-preflight-', dir=holdout.parent)) as private:
        scratch, private_scratch = Path(workspace), Path(private)
        stage_train, stage_holdout = scratch / 'train', private_scratch / 'holdout'
        audit = audit_raw_csv(paths, args.symbol, args.clock, scratch / 'audit', source_format=fmt,
                              raw_file_keys=keys, include_file_ranges=True)
        if (not audit['clean_original_bid_ask'] or audit.get('raw_files') != hashes
                or not _matches_file_ranges(audit['raw_file_ranges'], windows)):
            raise ValueError('Raw archive failed quote audit or completion inventory check')
        result = partition_raw_csv(
            paths, symbol=args.symbol, venue=args.venue, source=args.source, license_id=args.license_id,
            instruments_yaml=args.instruments, clock=args.clock, calendar=args.calendar,
            instrument_type=args.instrument_type, train_start_ms=args.train_start,
            holdout_start_ms=args.holdout_start, holdout_end_ms=args.holdout_end, train_out=stage_train,
            holdout_out=stage_holdout, source_format=fmt, broker_symbol=args.broker_symbol, raw_file_keys=keys,
        )
        if (result['status'] != 'READY' or not result.get('holdout_sealed')
                or result['train_report']['raw_files'] != hashes):
            raise ValueError('TRAIN/HOLDOUT could not be separated into clean, nonempty partitions')
        _cost_review(args, scratch, stage_train)
        # Keep combined raw inventory and HOLDOUT artifacts out of the TRAIN tree.
        train_report = result['train_report'].copy()
        train_report.pop('raw_files', None)
        write_json_utf8(stage_train / 'data_quality_report.json', train_report)
        write_json_utf8(stage_holdout / MANIFEST, manifest)
        for folder in (stage_train, stage_holdout):
            shutil.copyfile(folder / f'{args.symbol}.json', folder / 'registration.draft.json')
        if train.exists() or holdout.exists() or train.is_symlink() or holdout.is_symlink():
            raise ValueError('An output directory appeared during preparation')
        # Publish HOLDOUT under the separate custodian path. Never equate chmod with an independent mount.
        permissions = 'CUSTODIAN_MOUNT_REQUIRED'
        linux = sys.platform == 'linux'
        if linux:
            stage_holdout.chmod(0o700)
            if stat.S_IMODE(stage_holdout.stat().st_mode) != 0o700:
                raise ValueError('Use Linux/WSL private storage for HOLDOUT')
        stage_holdout.rename(holdout)
        try:
            if linux:
                holdout.chmod(0o500)
                if stat.S_IMODE(holdout.stat().st_mode) != 0o500:
                    raise ValueError('Host filesystem did not enforce HOLDOUT permissions; use Linux/WSL private storage')
                permissions = '0500_SET_CUSTODIAN_MOUNT_REQUIRED'
            stage_train.rename(train)
        except (OSError, ValueError):
            if linux:
                holdout.chmod(0o700)
            holdout.rename(stage_holdout)
            raise
    return permissions


def main(argv=None):
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--route', required=True, choices=ROUTES)
    p.add_argument('--raw-input', type=Path, required=True, nargs='+',
                   help='Completed archives in chronological order (MQL5: one directory)')
    p.add_argument('--symbol', required=True)
    p.add_argument('--broker-symbol')
    p.add_argument('--instrument-type', choices=sorted(SUPPORTED_INSTRUMENT_TYPES), required=True)
    p.add_argument('--venue', required=True)
    p.add_argument('--source', required=True)
    p.add_argument('--license', dest='license_id', required=True)
    p.add_argument('--instruments', type=Path, required=True)
    p.add_argument('--train-start', type=utc_ms, required=True)
    p.add_argument('--holdout-start', type=utc_ms, required=True)
    p.add_argument('--holdout-end', type=utc_ms)
    p.add_argument('--train-out', type=Path, required=True)
    p.add_argument('--holdout-out', type=Path, required=True)
    p.add_argument('--clock', choices=sorted(SUPPORTED_CLOCKS), required=True)
    p.add_argument('--calendar', choices=sorted(SUPPORTED_CALENDARS), required=True)
    p.add_argument('--export-dir', type=Path, help='Separate TRAIN-only completed MQL5 export for optional cost review')
    p.add_argument('--deals-start', type=utc_ms)
    p.add_argument('--deals-end', type=utc_ms)
    p.add_argument('--requests', type=Path)
    p.add_argument('--request-evidence')
    p.add_argument('--pip-size', type=export_mt5_train._positive, default=0.1)
    try:
        result = prepare(p.parse_args(argv))
    except (OSError, ValueError, OverflowError, csv.Error, KeyError, TypeError) as exc:
        print(f'NOT_READY: {exc}', file=sys.stderr)
        return 2
    print(f'UNSIGNED_PARTITIONS_READY: {result}; keep HOLDOUT unmounted from TRAIN')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
