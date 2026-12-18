import argparse
import csv
from datetime import datetime, timezone
import json

import pytest

from alpharsix_research.data.export_mt5_train import BROKER_SYMBOL, DEAL_FIELDS, _utc_timestamp, main


def _epoch(value):
    return int(datetime.fromisoformat(value).replace(tzinfo=timezone.utc).timestamp())


WINDOWS = ['--clock', 'UTC', '--deals-start', '2025-01-01T00:00:00Z', '--deals-end', '2025-01-06T00:00:00Z',
           '--train-start', '2025-01-06T00:00:00Z', '--train-end', '2025-01-08T00:00:00Z']


def _export(root):
    root.mkdir()
    start, end = _epoch('2025-01-06'), _epoch('2025-01-08')
    deals_start = _epoch('2025-01-01')
    manifest = dict(schema='MT5_TRAIN_READONLY_EXPORT_V1', server='Bybit-Live-2', symbol=BROKER_SYMBOL,
                    train_start_server=start, train_end_server=end, deals_start_server=deals_start,
                    deals_end_server=start, tick_rows=2, deal_rows=30)
    (root / 'export.tsv').write_text(''.join(f'{k}\t{v}\n' for k, v in manifest.items()), encoding='utf-8')
    ticks = ('<DATE>\t<TIME>\t<BID>\t<ASK>\t<LAST>\t<VOLUME>\t<FLAGS>\ttime_msc\tvolume_real\n'
             f'2025.01.06\t00:00:00.010\t2650.0\t2650.2\t0\t0\t6\t{start * 1000 + 10}\t0\n'
             f'2025.01.06\t00:00:00.010\t2650.1\t2650.2\t0\t0\t2\t{start * 1000 + 10}\t0\n')
    (root / 'ticks.csv').write_bytes(ticks.encode())
    requests = []
    with (root / 'deals-server.csv').open('w', newline='', encoding='utf-8') as file:
        writer = csv.writer(file)
        writer.writerow(DEAL_FIELDS)
        for i in range(30):
            order, when = i + 100, deals_start * 1000 + 2000 + i * 50
            writer.writerow((i + 1, order, when, BROKER_SYMBOL, 'BUY', 0, 1, '2650.20', '2650.20',
                             0, 0, -1, 0))
            requests.append((order, BROKER_SYMBOL, 'BUY', when - 1, '2650.10'))
    return requests


def test_native_complete_quotes_and_original_request_prices(tmp_path):
    source, dest = tmp_path / 'source', tmp_path / 'draft'
    rows = _export(source)
    request_log = tmp_path / 'requests.csv'
    with request_log.open('w', encoding='utf-8', newline='') as file:
        writer = csv.writer(file)
        writer.writerow(('order_ticket', 'symbol', 'side', 'time_utc_ms', 'requested_price'))
        writer.writerows(rows)
    main(['prepare', str(source), str(dest), *WINDOWS, '--requests', str(request_log),
          '--request-evidence', 'verified journal reference'])
    assert (dest / 'XAUUSD.csv').read_bytes() == (source / 'ticks.csv').read_bytes()
    assert not (dest / 'XAUUSD.json').exists() and not (dest / 'XAUUSD.json.sig').exists()
    draft = json.loads((dest / 'XAUUSD.registration.draft.json').read_text())
    assert draft['instrument_type'] == 'CFD' and draft['license'] is None
    assert draft['holdout_start_ms'] == draft['end_ms']
    cal = json.loads((dest / 'slippage-calibration.candidate.json').read_text())
    assert cal['slippage_samples'] == 30 and cal['global_normal_pips'] == pytest.approx(1.0)


def test_order_history_price_is_not_a_request_and_quality_fails_closed(tmp_path):
    source, dest = tmp_path / 'source', tmp_path / 'draft'
    _export(source)
    main(['prepare', str(source), str(dest), *WINDOWS])
    review = json.loads((dest / 'export-review.json').read_text())
    assert review['cost']['status'] == 'MISSING_ORIGINAL_REQUEST_PRICES'
    assert not (dest / 'slippage-calibration.candidate.json').exists()
    original = (source / 'ticks.csv').read_bytes()
    (source / 'ticks.csv').write_bytes(original.replace(b'2650.1\t2650.2', b'\t2650.2'))
    rejected = tmp_path / 'rejected'
    with pytest.raises(SystemExit, match='2'):
        main(['prepare', str(source), str(rejected), *WINDOWS])
    assert not rejected.exists()


def test_time_window_is_explicit_and_must_match_terminal_manifest(tmp_path, capsys):
    with pytest.raises(argparse.ArgumentTypeError, match='explicit offset'):
        _utc_timestamp('2025-01-01T00:00:00')
    main(['bounds', *WINDOWS])
    assert 'TrainStart=2025.01.06 00:00:00' in capsys.readouterr().out
    source = tmp_path / 'source'
    _export(source)
    different = [*WINDOWS[:-1], '2025-01-09T00:00:00Z']
    with pytest.raises(SystemExit, match='2'):
        main(['prepare', str(source), str(tmp_path / 'draft'), *different])
    assert 'Export window mismatch' in capsys.readouterr().err
