"""Prepare unsigned TRAIN files from the read-only Bybit MT5 export."""

from __future__ import annotations

import argparse
import csv
from datetime import datetime, timedelta, timezone
from math import isfinite
from pathlib import Path
import shutil
import tempfile

from alpharsix_research.data.ingest_ticks import (SUPPORTED_CLOCKS, audit_raw_csv, broker_to_utc_ms,
                          parse_broker_datetime, parse_iso_utc_ms, utc_ms_to_broker_parts)
from alpharsix_research.io_utils import sha256_file, write_json_utf8
from alpharsix_research.evaluation.slippage_calibrator import DEFAULT_MIN_SLIPPAGE_SAMPLES, calibrate_from_deals

SERVER = 'Bybit-Live-2'
SYMBOL = 'XAUUSD'
BROKER_SYMBOL = 'XAUUSD.s'
SCHEMA = 'MT5_TRAIN_READONLY_EXPORT_V1'
EPOCH = datetime(1970, 1, 1)
TIME_FIELDS = ('train_start', 'train_end', 'deals_start', 'deals_end')
TICK_FIELDS = ('<DATE>', '<TIME>', '<BID>', '<ASK>', '<LAST>', '<VOLUME>', '<FLAGS>', 'time_msc', 'volume_real')
REQUEST_FIELDS = {'order_ticket', 'symbol', 'side', 'time_utc_ms', 'requested_price'}
DEAL_FIELDS = ('deal_ticket', 'order_ticket', 'server_time_msc', 'symbol', 'side', 'entry_kind',
               'volume', 'fill_price', 'mt5_order_price_open', 'profit', 'swap', 'commission', 'fee')


def _utc_timestamp(value):
    local = datetime.fromisoformat(value.replace('Z', '+00:00'))
    if local.utcoffset() is None or local.microsecond:
        raise argparse.ArgumentTypeError('Use an ISO time with an explicit offset and whole seconds')
    return parse_iso_utc_ms(value)


def _bounds(args):
    utc = {key: getattr(args, key) for key in TIME_FIELDS}
    if not 0 < utc['deals_start'] < utc['deals_end'] <= utc['train_start'] < utc['train_end']:
        raise ValueError('Deal history must end at or before the start of the nonempty TRAIN window')
    if utc['train_end'] > int(datetime.now(timezone.utc).timestamp() * 1000):
        raise ValueError('TRAIN end must be in the past')
    server = {}
    for key, ms in utc.items():
        day, time, _ = utc_ms_to_broker_parts(ms, args.clock)
        wall_time = parse_broker_datetime(day, time)
        duplicates = any(utc_ms_to_broker_parts(ms + delta, args.clock) == (day, time, 0)
                         for delta in (-3_600_000, 3_600_000))
        if duplicates or broker_to_utc_ms(wall_time, args.clock) != ms:
            raise ValueError(f'{key} falls in an ambiguous terminal clock interval')
        server[key] = wall_time
    return utc, server


def _source_file(root, name):
    path = root / name
    if not path.is_file() or path.is_symlink():
        raise ValueError(f'Missing regular export file {name}')
    return path


def _manifest(root, server):
    with _source_file(root, 'export.tsv').open(encoding='utf-8-sig', newline='') as file:
        pairs = list(csv.reader(file, delimiter='\t'))
    fields = dict(pairs)
    if len(fields) != len(pairs) or (fields.get('schema'), fields.get('server'), fields.get('symbol')) != (
            SCHEMA, SERVER, BROKER_SYMBOL):
        raise ValueError('Expected a completed export from Bybit-Live-2 / XAUUSD.s')
    for key, wall_time in server.items():
        if int(fields[f'{key}_server']) != (wall_time - EPOCH) // timedelta(seconds=1):
            raise ValueError(f'Export window mismatch at {key}')
    return fields


def _positive(value):
    number = float(value)
    if not isfinite(number) or number <= 0:
        raise ValueError('Expected a finite positive price, volume or pip size')
    return number


def _requests(path, utc):
    if path is None:
        return {}
    matches = {}
    with path.open(encoding='utf-8-sig', newline='') as file:
        rows = csv.DictReader(file)
        if not REQUEST_FIELDS <= set(rows.fieldnames or ()):
            raise ValueError('The original request log is missing required columns')
        for row in rows:
            ticket = int(row['order_ticket'])
            time_ms = int(row['time_utc_ms'])
            if (ticket <= 0 or ticket in matches or row['symbol'] != BROKER_SYMBOL or row['side'] not in {'BUY', 'SELL'}
                    or not utc['deals_start'] <= time_ms < utc['deals_end']):
                raise ValueError('Request log must contain unique scoped XAUUSD.s orders inside the calibration window')
            matches[ticket] = (time_ms, row['side'], _positive(row['requested_price']))
    return matches


def _read_deals(path, requests, utc, clock):
    normalised = []
    seen = set()
    with path.open(encoding='utf-8-sig', newline='') as file:
        rows = csv.DictReader(file)
        if tuple(rows.fieldnames or ()) != DEAL_FIELDS:
            raise ValueError('Unexpected terminal deal export columns')
        for row in rows:
            ticket = int(row['deal_ticket'])
            time_ms = broker_to_utc_ms(EPOCH + timedelta(milliseconds=int(row['server_time_msc'])), clock)
            if (ticket <= 0 or ticket in seen or row['symbol'] != BROKER_SYMBOL or row['side'] not in {'BUY', 'SELL'}
                    or not utc['deals_start'] <= time_ms < utc['deals_end']):
                raise ValueError('Unexpected, duplicate or out-of-window terminal deal')
            seen.add(ticket)
            request = requests.get(int(row['order_ticket']))
            if request and (request[0] > time_ms or request[1] != row['side']):
                raise ValueError('Original request timestamp or side contradicts its matched deal')
            fees = sum(float(row[k]) for k in ('profit', 'swap', 'commission', 'fee'))
            if not isfinite(fees):
                raise ValueError('Nonfinite deal amount')
            normalised.append(dict(row, time_utc_ms=time_ms, net_pnl=fees, fill_price=_positive(row['fill_price']),
                                   request_time_utc_ms=request[0] if request else '',
                                   requested_price=request[2] if request else '',
                                   price_reference='ORIGINAL_REQUEST_LOG' if request else 'MISSING_REQUEST'))
    return normalised


def _write_deals(root, terminal_deals, manifest, args, utc):
    deals = _read_deals(terminal_deals, _requests(args.requests, utc), utc, args.clock)
    if len(deals) != int(manifest['deal_rows']):
        raise ValueError('Deal rows differ from the completed export')
    extra = ('time_utc_ms', 'net_pnl', 'request_time_utc_ms', 'requested_price', 'price_reference')
    with (root / 'deals.csv').open('w', encoding='utf-8', newline='') as file:
        writer = csv.DictWriter(file, fieldnames=(*DEAL_FIELDS, *extra))
        writer.writeheader()
        writer.writerows(deals)
    matched = sum(bool(deal['requested_price']) for deal in deals)
    if not matched:
        return {'status': 'MISSING_ORIGINAL_REQUEST_PRICES', 'deals': len(deals), 'matched': 0}
    calibration = calibrate_from_deals(deals, venue=SERVER, broker_symbol=BROKER_SYMBOL, pip_size=args.pip_size)
    enough = calibration['slippage_samples'] >= DEFAULT_MIN_SLIPPAGE_SAMPLES
    if enough:
        write_json_utf8(root / 'slippage-calibration.candidate.json', calibration)
    return {'status': 'CANDIDATE_UNVERIFIED' if enough else 'INSUFFICIENT_MATCHED_DEALS',
            'deals': len(deals), 'matched': matched, 'request_evidence_reference': args.request_evidence,
            'request_log_sha256': sha256_file(args.requests)}


def _prepare(args, utc, server):
    manifest = _manifest(args.export_dir, server)
    terminal_ticks = _source_file(args.export_dir, 'ticks.csv')
    terminal_deals = _source_file(args.export_dir, 'deals-server.csv')
    dest = args.out.resolve()
    if dest.exists() or dest.is_relative_to(args.export_dir.resolve()):
        raise ValueError('Choose a new output directory outside the terminal export')
    if (args.requests is None) != (args.request_evidence is None) or args.request_evidence == '':
        raise ValueError('Provide both --requests and --request-evidence for a request log')
    dest.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix='.mt5-train-', dir=dest.parent) as tmp:
        root = Path(tmp) / 'draft'
        root.mkdir()
        candidate = root / f'{SYMBOL}.csv'
        shutil.copyfile(terminal_ticks, candidate)
        with candidate.open(encoding='utf-8-sig', newline='') as file:
            if tuple(next(csv.reader(file, delimiter='\t'), ())) != TICK_FIELDS:
                raise ValueError('Unexpected terminal tick snapshot columns')
        audit = audit_raw_csv(candidate, SYMBOL, args.clock, root / 'quote-audit')
        if (not audit['clean_original_bid_ask'] or audit['total_rows'] != int(manifest['tick_rows'])
                or not utc['train_start'] <= audit['first_utc_ms'] <= audit['last_utc_ms'] < utc['train_end']):
            raise ValueError(f"Quote export failed TRAIN quality checks: rows={audit['total_rows']}, "
                             f"single_sided={audit['single_sided_rows']}, out_of_order={audit['out_of_order_rows']}")
        shutil.copyfile(terminal_deals, root / 'deals-server.csv')
        cost = _write_deals(root, root / 'deals-server.csv', manifest, args, utc)
        draft = dict(symbol=SYMBOL, venue=SERVER, source='MT5_COPY_TICKS_RANGE', license=args.license_reference,
                     kind='ORIGINAL_BID_ASK', split='TRAIN', clock=args.clock, calendar='NY_17_V2',
                     instrument_type='CFD', broker_symbol=BROKER_SYMBOL, start_ms=utc['train_start'],
                     end_ms=utc['train_end'], holdout_start_ms=utc['train_end'], sha256=sha256_file(candidate),
                     spec_sha256=sha256_file(args.instruments) if args.instruments else None, warmup_sha256={})
        write_json_utf8(root / f'{SYMBOL}.registration.draft.json', draft)
        write_json_utf8(root / 'export-review.json', dict(status='UNSIGNED_REVIEW_REQUIRED', clock=args.clock,
                        terminal_export=manifest, deals_server_sha256=sha256_file(root / 'deals-server.csv'),
                        cost=cost, bindings=utc))
        if dest.exists():
            raise ValueError('Output directory already exists')
        root.rename(dest)
    print(f'Prepared unsigned TRAIN review under {dest}')


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest='command', required=True)
    bounds = commands.add_parser('bounds', help='Print the four exact datetime inputs for the MQL5 script')
    prepare = commands.add_parser('prepare', help='Verify the completed export and prepare an unsigned draft')
    for cmd in (bounds, prepare):
        cmd.add_argument('--clock', required=True, choices=sorted(SUPPORTED_CLOCKS))
        for key in TIME_FIELDS:
            cmd.add_argument(f"--{key.replace('_', '-')}", required=True, type=_utc_timestamp)
    prepare.add_argument('export_dir', type=Path)
    prepare.add_argument('out', type=Path)
    prepare.add_argument('--requests', type=Path)
    prepare.add_argument('--request-evidence')
    prepare.add_argument('--pip-size', type=_positive, default=0.1)
    prepare.add_argument('--instruments', type=Path)
    prepare.add_argument('--license-reference')
    args = parser.parse_args(argv)
    try:
        utc, server = _bounds(args)
        if args.command == 'bounds':
            for key, wall_time in server.items():
                mt5_name = ''.join(part.title() for part in key.split('_'))
                print(f'{mt5_name}={wall_time:%Y.%m.%d %H:%M:%S}')
        else:
            _prepare(args, utc, server)
    except (OSError, ValueError, KeyError, OverflowError) as exc:
        parser.exit(2, f'Export refused: {exc}\n')


if __name__ == '__main__':
    main()
