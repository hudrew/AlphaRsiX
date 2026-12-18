"""Adapt explicitly pinned offline USD MT5 Strategy Tester HTML reports, never account history."""
from __future__ import annotations

import argparse
import codecs
import csv
import io
import json
import re
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
from decimal import Decimal, localcontext
from html.parser import HTMLParser
from pathlib import Path

from alpharsix_research.evaluation.freeze_ea_baseline import COLUMNS, MAX_INPUT, SHA256_RE, _bytes, _decimal, _normalize, _sha, describe

HEADER = ('time', 'deal', 'symbol', 'type', 'direction', 'volume', 'price', 'order', 'commission', 'swap')
MAX_ROWS = 200_000
FILE_NAME = re.compile(r'[A-Za-z0-9][A-Za-z0-9_.-]{0,110}\.html?', re.IGNORECASE)


class ReportRows(HTMLParser):
    def __init__(self):
        super().__init__(convert_charrefs=True)
        self.rows = []
        self.row = None
        self.cell = None

    def handle_starttag(self, tag, attrs):
        if tag == 'tr':
            self.row = []
            self.cell = None
        elif tag in {'td', 'th'} and self.row is not None:
            self.cell = []
        elif tag == 'br' and self.cell is not None:
            self.cell.append(' ')

    def handle_data(self, data):
        if self.cell is not None:
            self.cell.append(data)

    def handle_endtag(self, tag):
        if tag in {'td', 'th'} and self.cell is not None:
            self.row.append(' '.join(''.join(self.cell).split()))
            self.cell = None
        elif tag == 'tr' and self.row is not None:
            if len(self.rows) >= MAX_ROWS:
                raise ValueError('Too many HTML rows')
            self.rows.append(self.row)
            self.row = None
            self.cell = None


@dataclass(frozen=True)
class ClosedTrade:
    entry_ms: int
    exit_ms: int
    side: str
    volume: Decimal
    entry_price: Decimal
    net: Decimal


def _utf(raw):
    if raw.startswith((codecs.BOM_UTF16_LE, codecs.BOM_UTF16_BE)):
        return raw.decode('utf-16')
    return raw.decode('utf-8-sig')


def _deal_table(raw):
    p = ReportRows()
    p.feed(_utf(raw))
    p.close()
    if not any(any(c.casefold() == 'strategy tester report' for c in row) for row in p.rows):
        raise ValueError('Expected English MT5 Strategy Tester HTML, not a trading account report')
    values = [row[i+1].upper() for row in p.rows for i, cell in enumerate(row[:-1])
              if cell.casefold().rstrip(':') in {'currency', 'deposit currency'}]
    if not values or any(v != 'USD' for v in values):
        raise ValueError('Tester report must explicitly declare USD account currency')
    starts = [i for i, row in enumerate(p.rows) if _column_names(row)[:len(HEADER)] == HEADER]
    if len(starts) != 1:
        raise ValueError('Expected one standard MT5 Deals header with commission, swap and profit')
    cols = _column_names(p.rows[starts[0]])
    tails = {('profit', 'balance'), ('profit', 'balance', 'comment')}
    tails |= {('fee', *tail) for tail in tuple(tails)}
    if cols[len(HEADER):] not in tails:
        raise ValueError('Unsupported MT5 Deals columns; fees must not be silently ignored')
    rows = [row for row in p.rows[starts[0]+1:] if any(row)]
    if rows and len(rows[-1]) == 6 and rows[-1][0] == rows[-1][-1] == '' and 'fee' not in cols:
        footer = rows.pop()
        _verify_legacy_footer(rows, footer, cols)
    return rows, cols


def _column_names(row):
    aliases = {'trade': 'deal', 'profit column': 'profit'}
    return tuple(aliases.get(cell.casefold(), cell.casefold()) for cell in row)


def _report_decimal(value):
    # Legacy English reports may use groups of three digits separated by spaces.
    if re.fullmatch(r'-?[0-9]{1,3}(?: [0-9]{3})+(?:\.[0-9]+)?', value):
        value = value.replace(' ', '')
    return _decimal(value)


def _verify_legacy_footer(rows, footer, cols):
    if not rows or any(len(row) != len(cols) for row in rows):
        raise ValueError('Malformed rows before legacy MT5 totals')
    trades = [row for row in rows if row[3].casefold() != 'balance']
    with localcontext() as ctx:
        ctx.prec = 120
        actual = [sum(_report_decimal(row[cols.index(name)]) for row in trades)
                  for name in ('commission', 'swap', 'profit')]
    actual.append(_report_decimal(rows[-1][cols.index('balance')]))
    if actual != [_report_decimal(value) for value in footer[1:5]]:
        raise ValueError('Legacy MT5 totals do not reconcile to deals')


def _trades(raw, symbol, offset, window):
    rows, cols = _deal_table(raw)
    tz = timezone(timedelta(minutes=offset))
    deals_seen = set()
    opened = None
    previous_exit = 0
    deposit_seen = False
    closed = []
    for row in rows:
        if len(row) != len(cols):
            raise ValueError('Malformed MT5 Deals row')
        when, ticket, deal_symbol, side, direction = row[:5]
        epoch = int(datetime.strptime(when, '%Y.%m.%d %H:%M:%S').replace(tzinfo=tz).timestamp()) * 1000
        if not ticket.isdecimal() or ticket in deals_seen:
            raise ValueError('Invalid or duplicate Tester deal ticket')
        deals_seen.add(ticket)
        side, direction = side.casefold(), direction.casefold()
        if side == 'balance' and not deposit_seen and len(deals_seen) == 1 and not deal_symbol and not direction:
            deposit_seen = True
            continue  # Only the first initial funding row is allowed.
        if deal_symbol != symbol or side not in {'buy', 'sell'} or direction not in {'in', 'out'}:
            raise ValueError('Unsupported, non-matching symbol, or non-simple Tester deal')
        if not window[0] <= epoch < window[1]:
            raise ValueError('Tester deal outside the declared development fold')
        vol, price = (_report_decimal(row[i]) for i in (5, 6))
        comm, swap, profit = (_report_decimal(row[cols.index(name)]) for name in ('commission', 'swap', 'profit'))
        fee = _report_decimal(row[cols.index('fee')]) if 'fee' in cols else Decimal(0)
        with localcontext() as ctx:
            ctx.prec = 120
            net = comm + swap + profit + fee
        if vol <= 0 or price <= 0:
            raise ValueError('Non-positive deal price or volume')
        if direction == 'in':
            if opened is not None or epoch <= previous_exit or profit != 0 or swap != 0:
                raise ValueError('Unsupported overlapping entries or entry adjustment')
            opened = (epoch, side, vol, price, net)
        else:
            if opened is None or epoch < opened[0] or opened[1] == side or opened[2] != vol:
                raise ValueError('Cannot pair exit: partial close, overlap or missing entry')
            entry_ms, entry_side, volume, entry_price, fees = opened
            with localcontext() as ctx:
                ctx.prec = 120
                closed.append(ClosedTrade(entry_ms, epoch, entry_side, volume, entry_price, fees + net))
            previous_exit = epoch
            opened = None
    if opened is not None or not closed:
        raise ValueError('Need closed round trips, not an open position or empty series')
    return closed


def _read_report(root, name, expected):
    if not isinstance(name, str) or not FILE_NAME.fullmatch(name):
        raise ValueError('Use a simple Tester HTML basename')
    if not isinstance(expected, str) or not SHA256_RE.fullmatch(expected):
        raise ValueError('Missing pinned Tester HTML digest')
    raw = _bytes(root / name, MAX_INPUT)
    if _sha(raw) != expected:
        raise ValueError('Tester report SHA-256 mismatch')
    return raw


def adapt(parquet_dir, folds, manifest, manifest_sha, reports_root, output_dir):
    contract = describe(parquet_dir, folds)
    raw = _bytes(manifest, 128 * 1024)
    if _sha(raw) != manifest_sha:
        raise ValueError('Tester input manifest SHA-256 mismatch')
    doc = json.loads(raw)
    if not isinstance(doc, dict) or doc.get('schema') != 1 or doc.get('kind') != 'OFFLINE_TESTER_HTML_PAIRS':
        raise ValueError('Expected offline Tester paired report manifest schema 1')
    if any(doc.get(k) != v for k, v in contract.items()):
        raise ValueError('Tester reports must claim the same data, costs and development windows')
    for k in ('ea_sha256', 'settings_sha256'):
        if not isinstance(doc.get(k), str) or not SHA256_RE.fullmatch(doc[k]):
            raise ValueError(f'Invalid {k}')
    if doc.get('account_currency') != 'USD' or reports_root.is_symlink() or not reports_root.is_dir():
        raise ValueError('Expect USD reports in a local non-symlink directory')
    symbol = doc.get('broker_symbol')
    if not isinstance(symbol, str) or not re.fullmatch(r'XAUUSD(?:[._-][A-Za-z0-9._-]{1,12})?', symbol, re.IGNORECASE):
        raise ValueError('Set exact XAUUSD broker symbol')
    lot_units = _decimal(doc.get('contract_units_per_lot'))
    if not 0 < lot_units <= 10_000:
        raise ValueError('Invalid contract units per lot')
    pairs = doc.get('pairs')
    if not isinstance(pairs, list) or len(pairs) != len(contract['coverage']):
        raise ValueError('Require one normal/stress report pair per development fold')
    buf = io.StringIO(newline='')
    writer = csv.writer(buf, lineterminator='\n')
    writer.writerow(COLUMNS)
    used_names = set()
    required = {'window', 'offset_minutes', 'normal_file', 'normal_sha256', 'stress_file', 'stress_sha256'}
    for pair, window in zip(pairs, contract['coverage'], strict=True):
        if not isinstance(pair, dict) or set(pair) != required or pair['window'] != window:
            raise ValueError('Tester report pair window differs from predeclared OOS window')
        offset = pair['offset_minutes']
        if type(offset) is not int or not -14 * 60 <= offset <= 14 * 60:
            raise ValueError('Set explicit server UTC offset for the whole fold')
        if pair['normal_sha256'] == pair['stress_sha256']:
            raise ValueError('Normal and stress must be separate report artifacts')
        normal = _trades(_read_report(reports_root, pair['normal_file'], pair['normal_sha256']), symbol, offset, window)
        stress = _trades(_read_report(reports_root, pair['stress_file'], pair['stress_sha256']), symbol, offset, window)
        names = {pair['normal_file'].casefold(), pair['stress_file'].casefold()}
        if len(names) != 2 or used_names & names:
            raise ValueError('Do not reuse a report file across cost scenarios or folds')
        used_names.update(names)
        if len(normal) != len(stress):
            raise ValueError('Normal and stress reports have different trade paths')
        for n, s in zip(normal, stress, strict=True):
            if (n.entry_ms, n.exit_ms, n.side, n.volume) != (s.entry_ms, s.exit_ms, s.side, s.volume):
                raise ValueError('Normal and stress reports have different trade paths')
            with localcontext() as ctx:
                ctx.prec = 120
                notional = n.entry_price * n.volume * lot_units
            writer.writerow((n.entry_ms, n.exit_ms, format(notional, 'f'), format(n.net, 'f'), format(s.net, 'f')))
            if buf.tell() > MAX_INPUT:
                raise ValueError('Normalized Tester CSV exceeds offline size limit')
    data = buf.getvalue().encode()
    _normalize(data, contract['coverage'])
    source = {
        'schema': 1, 'source_kind': 'OFFLINE_TESTER_NORMALIZED', **contract,
        'ea_sha256': doc['ea_sha256'], 'settings_sha256': doc['settings_sha256'],
        'source_report_sha256': manifest_sha, 'deals_csv_sha256': _sha(data),
    }
    output_dir.mkdir(exist_ok=False)
    (output_dir / 'normalized_deals.csv').write_bytes(data)
    receipt = (json.dumps(source, sort_keys=True, indent=2, allow_nan=False) + '\n').encode()
    (output_dir / 'normalized_replay.json').write_bytes(receipt)
    return _sha(receipt)


def main(argv=None):
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('parquet_dir', type=Path)
    p.add_argument('fold_plan', type=Path)
    p.add_argument('tester_manifest', type=Path)
    p.add_argument('tester_manifest_sha256')
    p.add_argument('reports_root', type=Path)
    p.add_argument('new_output_dir', type=Path)
    a = p.parse_args(argv)
    print(adapt(a.parquet_dir, a.fold_plan, a.tester_manifest, a.tester_manifest_sha256,
                a.reports_root, a.new_output_dir))
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
