"""Unit tests for streaming tick quality auditor and physical TRAIN/HOLDOUT partitioner."""
from __future__ import annotations

import datetime as dt
import json
from pathlib import Path
import pytest

from alpharsix_research.data.ingest_ticks import (
    audit_raw_csv,
    broker_to_utc_ms,
    is_us_dst,
    main as ingest_main,
    parse_broker_datetime,
    parse_iso_utc_ms,
    partition_raw_csv,
)
from alpharsix_research.io_utils import sha256_file


def _write_raw_mt5_csv(path: Path, rows: list[str]) -> Path:
    path.write_text('<DATE>\t<TIME>\t<BID>\t<ASK>\t<LAST>\t<VOLUME>\n' + '\n'.join(rows) + '\n', encoding='utf-8')
    return path


def test_us_dst_eet_matches_broker_time_converter():
    # Winter (Jan 5 -> UTC+2): 02:00 broker == 00:00 UTC
    winter = parse_broker_datetime('2026.01.05', '02:00:00.500')
    assert not is_us_dst(winter)
    assert broker_to_utc_ms(winter, 'US_DST_EET') == parse_iso_utc_ms('2026-01-05T00:00:00.500Z')

    # 2026 US DST starts 2nd Sunday of March = 2026-03-08 02:00
    before_dst = parse_broker_datetime('2026.03.08', '01:59:59.000')
    at_dst = parse_broker_datetime('2026.03.08', '02:00:00.000')
    assert not is_us_dst(before_dst)
    assert is_us_dst(at_dst)
    assert broker_to_utc_ms(at_dst, 'US_DST_EET') == parse_iso_utc_ms('2026-03-07T23:00:00Z')

    # Summer (July 1 -> UTC+3): 03:00 broker == 00:00 UTC
    summer = parse_broker_datetime('2026.07.01', '03:00:00.000')
    assert is_us_dst(summer)
    assert broker_to_utc_ms(summer, 'US_DST_EET') == parse_iso_utc_ms('2026-07-01T00:00:00Z')

    # 2026 US DST ends 1st Sunday of Nov = 2026-11-01 02:00
    before_end = parse_broker_datetime('2026.11.01', '01:59:59.000')
    at_end = parse_broker_datetime('2026.11.01', '02:00:00.000')
    assert is_us_dst(before_end)
    assert not is_us_dst(at_end)


def test_audit_preserves_same_ms_and_reports_anomalies(tmp_path: Path):
    raw = _write_raw_mt5_csv(
        tmp_path / 'raw.csv',
        [
            '2026.01.05\t02:00:01.000\t2650.10\t2650.30\t\t0',
            '2026.01.05\t02:00:01.000\t2650.15\t2650.35\t\t0',  # same-ms distinct quote
            '2026.01.05\t02:00:01.000\t2650.15\t2650.35\t\t0',  # exact duplicate
            '2026.01.05\t02:00:02.000\t2650.20\t\t\t0',         # single-sided
            '2026.01.05\t02:00:01.500\t2650.20\t2650.40\t\t0',  # out-of-order
            '2026.01.05\t02:00:03.000\t2650.50\t2650.40\t\t0',  # inverted ask < bid
            '2026.01.05\t02:06:04.000\t2651.00\t2651.20\t\t0',  # >300s gap
        ],
    )
    out = tmp_path / 'audit'
    report = audit_raw_csv(raw, 'XAUUSD', 'US_DST_EET', out)
    assert report['total_rows'] == 7
    assert report['valid_rows'] == 5
    assert report['same_ms_rows'] == 2
    assert report['exact_duplicate_rows'] == 1
    assert report['single_sided_rows'] == 1
    assert report['out_of_order_rows'] == 1
    assert report['invalid_price_rows'] == 1
    assert report['gaps_over_300s'] == 1
    assert report['clean_original_bid_ask'] is False
    assert (out / 'data_quality_report.json').is_file()
    assert (out / 'data_quality_report.md').is_file()


def test_partition_clean_original_with_causal_warmup_and_disjoint_holdout(tmp_path: Path):
    instruments = tmp_path / 'instruments.yaml'
    instruments.write_text('instruments:\n  - symbol: XAUUSD\n', encoding='utf-8')

    # Pre-train ticks: 2026-01-04T20:00Z .. 2026-01-05T00:00Z (4 complete H1 bars + 1 H4 bar before train_start)
    # Train ticks:     2026-01-05T00:00Z .. 2026-01-05T02:00Z
    # Holdout ticks:   2026-01-05T02:00Z .. 2026-01-05T03:00Z
    rows: list[str] = []
    start = dt.datetime(2026, 1, 4, 20, 0, 0, tzinfo=dt.timezone.utc)
    for step in range(42):  # every 10 min for 7 hours
        ts = start + dt.timedelta(minutes=step * 10)
        bid = 2640.0 + step * 0.25
        rows.append(f'{ts:%Y.%m.%d}\t{ts:%H:%M:%S}.000\t{bid:.2f}\t{bid + 0.20:.2f}\t\t0')

    raw = _write_raw_mt5_csv(tmp_path / 'XAUUSD_raw.csv', rows)
    train_dir = tmp_path / 'train_xauusd'
    holdout_dir = tmp_path / 'holdout_xauusd'

    # Disjointness guard: nested holdout directory must be rejected
    with pytest.raises(ValueError, match='disjoint'):
        partition_raw_csv(
            raw,
            symbol='XAUUSD',
            venue='ICMARKETS',
            source='RAW_TICKS',
            license_id='LIC-2026',
            instruments_yaml=instruments,
            clock='UTC',
            calendar='NY_17_V2',
            instrument_type='SPOT',
            train_start_ms=parse_iso_utc_ms('2026-01-05T00:00:00Z'),
            holdout_start_ms=parse_iso_utc_ms('2026-01-05T02:00:00Z'),
            holdout_end_ms=None,
            train_out=train_dir,
            holdout_out=train_dir / 'nested_holdout',
        )

    res = partition_raw_csv(
        raw,
        symbol='XAUUSD',
        venue='ICMARKETS',
        source='RAW_TICKS',
        license_id='LIC-2026',
        instruments_yaml=instruments,
        clock='UTC',
        calendar='NY_17_V2',
        instrument_type='CFD',
        broker_symbol='XAUUSD.s',
        train_start_ms=parse_iso_utc_ms('2026-01-05T00:00:00Z'),
        holdout_start_ms=parse_iso_utc_ms('2026-01-05T02:00:00Z'),
        holdout_end_ms=None,
        train_out=train_dir,
        holdout_out=holdout_dir,
    )
    assert res['status'] == 'READY'
    assert res['kind'] == 'ORIGINAL_BID_ASK'
    assert res['holdout_sealed'] is True

    train_proof = json.loads((train_dir / 'XAUUSD.json').read_text(encoding='utf-8'))
    assert train_proof['split'] == 'TRAIN'
    assert train_proof['kind'] == 'ORIGINAL_BID_ASK'
    assert train_proof['sha256'] == sha256_file(train_dir / 'XAUUSD.csv')
    assert train_proof['spec_sha256'] == sha256_file(instruments)
    assert train_proof['instrument_type'] == 'CFD'
    assert train_proof['broker_symbol'] == 'XAUUSD.s'
    signed_warmup = train_proof['warmup_sha256']
    assert {'H1', 'H4'} <= signed_warmup.keys()
    assert signed_warmup == {
        p.stem.removeprefix('XAUUSD_'): sha256_file(p)
        for p in (train_dir / 'warmup').glob('XAUUSD_*.csv')
    }
    assert res['train_report']['valid_rows'] == 12  # 2h * 6 ticks/h

    # Causal warmup bars must all close <= train_start_ms
    train_start_ms = parse_iso_utc_ms('2026-01-05T00:00:00Z')
    assert 'warmup/XAUUSD_H1.csv' in res['warmup']
    assert res['warmup']['warmup/XAUUSD_H1.csv']['bars'] == 4
    assert res['warmup']['warmup/XAUUSD_H1.csv']['last_close_ms'] <= train_start_ms
    assert res['warmup']['warmup/XAUUSD_H4.csv']['last_close_ms'] <= train_start_ms

    # Holdout isolated and sealed
    holdout_proof = json.loads((holdout_dir / 'XAUUSD.json').read_text(encoding='utf-8'))
    assert holdout_proof['split'] == 'HOLDOUT'
    assert holdout_proof['sha256'] == sha256_file(holdout_dir / 'XAUUSD.csv')
    holdout_seal = json.loads((holdout_dir / 'holdout_seal.json').read_text(encoding='utf-8'))
    assert holdout_seal['valid_rows'] == 6  # last 1h

    # Zero holdout quote stats leaked into TRAIN files
    train_reg = (train_dir / 'registration_draft.md').read_text(encoding='utf-8')
    assert 'holdout_seal' not in train_reg
    assert holdout_proof['sha256'] not in train_reg


def test_partition_quarantines_single_sided_by_default_and_marks_explicit_materialization(tmp_path: Path):
    instruments = tmp_path / 'instruments.yaml'
    instruments.write_text('instruments:\n  - symbol: XAUUSD\n', encoding='utf-8')
    raw = _write_raw_mt5_csv(
        tmp_path / 'delta.csv',
        [
            '2026.01.05\t00:00:01.000\t2650.10\t2650.30\t\t0',
            '2026.01.05\t00:00:02.000\t2650.15\t\t\t0',  # single-sided MT5 delta
            '2026.01.05\t00:00:03.000\t2650.20\t2650.40\t\t0',
        ],
    )

    # Strict default: quarantine and do NOT issue XAUUSD.json
    strict_dir = tmp_path / 'strict_train'
    rc = ingest_main([
        'partition', str(raw),
        '--symbol', 'XAUUSD', '--venue', 'BROKER', '--source', 'MT5', '--license', 'LIC',
        '--instruments', str(instruments), '--clock', 'UTC', '--instrument-type', 'SPOT',
        '--train-start', '2026-01-05T00:00:00Z', '--holdout-start', '2026-01-05T01:00:00Z',
        '--train-out', str(strict_dir),
    ])
    assert rc == 2
    assert not (strict_dir / 'XAUUSD.json').exists()
    assert not (strict_dir / 'XAUUSD.csv').exists()
    assert (strict_dir / 'quarantine_report.json').is_file()

    # Explicit materialization: allowed, fills both sides, and MUST NOT claim ORIGINAL_BID_ASK
    mat_dir = tmp_path / 'mat_train'
    rc2 = ingest_main([
        'partition', str(raw),
        '--symbol', 'XAUUSD', '--venue', 'BROKER', '--source', 'MT5', '--license', 'LIC',
        '--instruments', str(instruments), '--clock', 'UTC', '--instrument-type', 'SPOT',
        '--train-start', '2026-01-05T00:00:00Z', '--holdout-start', '2026-01-05T01:00:00Z',
        '--train-out', str(mat_dir),
        '--mt5-delta-materialize',
    ])
    assert rc2 == 0
    proof = json.loads((mat_dir / 'XAUUSD.json').read_text(encoding='utf-8'))
    assert proof['kind'] == 'MT5_DELTA_MATERIALIZED'
    lines = (mat_dir / 'XAUUSD.csv').read_text(encoding='utf-8').splitlines()
    assert len(lines) == 4
    assert '2650.15\t2650.30' in lines[2]


def test_mt5_monthly_directory_streaming_and_external_source_adapters(tmp_path: Path):
    instruments = tmp_path / 'instruments.yaml'
    instruments.write_text('instruments:\n  - symbol: XAUUSD\n', encoding='utf-8')

    # 1) Local MT5 monthly folder (2 monthly CSV files streamed seamlessly in sorted order)
    mt5_dir = tmp_path / 'mt5_exports'
    mt5_dir.mkdir()
    _write_raw_mt5_csv(
        mt5_dir / 'XAUUSD_202601.csv',
        ['2026.01.05\t02:00:01.000\t2650.10\t2650.30\t\t0'],
    )
    _write_raw_mt5_csv(
        mt5_dir / 'XAUUSD_202602.csv',
        ['2026.02.05\t02:00:02.000\t2710.10\t2710.30\t\t0'],
    )
    mt5_train = tmp_path / 'train_mt5'
    res_mt5 = partition_raw_csv(
        mt5_dir,
        symbol='XAUUSD',
        venue='LOCAL_MT5',
        source='MT5_MONTHLY',
        license_id='LOCAL',
        instruments_yaml=instruments,
        clock='US_DST_EET',
        calendar='NY_17_V2',
        instrument_type='SPOT',
        train_start_ms=parse_iso_utc_ms('2026-01-01T00:00:00Z'),
        holdout_start_ms=parse_iso_utc_ms('2026-03-01T00:00:00Z'),
        holdout_end_ms=None,
        train_out=mt5_train,
        holdout_out=None,
        source_format='mt5',
    )
    assert res_mt5['status'] == 'READY'
    assert res_mt5['train_report']['valid_rows'] == 2
    assert sorted(res_mt5['train_report']['raw_files'].keys()) == ['XAUUSD_202601.csv', 'XAUUSD_202602.csv']

    # 2) Exness UTC CSV adapter
    exness_csv = tmp_path / 'exness.csv'
    exness_csv.write_text(
        '"Exness","Symbol","Timestamp","Bid","Ask"\n'
        '"Exness","XAUUSD","2026-01-05 00:00:01.123Z",2650.10,2650.30\n',
        encoding='utf-8',
    )
    ex_train = tmp_path / 'train_exness'
    res_ex = partition_raw_csv(
        exness_csv,
        symbol='XAUUSD',
        venue='EXNESS',
        source='EXNESS_HIST',
        license_id='PUBLIC_RESEARCH',
        instruments_yaml=instruments,
        clock='UTC',
        calendar='NY_17_V2',
        instrument_type='SPOT',
        train_start_ms=parse_iso_utc_ms('2026-01-05T00:00:00Z'),
        holdout_start_ms=parse_iso_utc_ms('2026-01-06T00:00:00Z'),
        holdout_end_ms=None,
        train_out=ex_train,
        holdout_out=None,
        source_format='exness',
    )
    assert res_ex['status'] == 'READY'
    assert res_ex['kind'] == 'ORIGINAL_BID_ASK'
    ex_lines = (ex_train / 'XAUUSD.csv').read_text(encoding='utf-8').splitlines()
    assert ex_lines[1] == '2026.01.05\t00:00:01.123\t2650.10\t2650.30\t\t0'

    # 3) Dukascopy UTC CSV adapter (note: Ask in col 1, Bid in col 2, DD.MM.YYYY date)
    duka_csv = tmp_path / 'dukascopy.csv'
    duka_csv.write_text(
        'Gmt time,Ask,Bid,AskVolume,BidVolume\n'
        '05.01.2026 00:00:01.250,2650.35,2650.15,1.0,1.0\n',
        encoding='utf-8',
    )
    duka_train = tmp_path / 'train_duka'
    res_duka = partition_raw_csv(
        duka_csv,
        symbol='XAUUSD',
        venue='DUKASCOPY',
        source='DUKA_FEED',
        license_id='PUBLIC_RESEARCH',
        instruments_yaml=instruments,
        clock='UTC',
        calendar='NY_17_V2',
        instrument_type='SPOT',
        train_start_ms=parse_iso_utc_ms('2026-01-05T00:00:00Z'),
        holdout_start_ms=parse_iso_utc_ms('2026-01-06T00:00:00Z'),
        holdout_end_ms=None,
        train_out=duka_train,
        holdout_out=None,
        source_format='dukascopy',
    )
    assert res_duka['status'] == 'READY'
    duka_lines = (duka_train / 'XAUUSD.csv').read_text(encoding='utf-8').splitlines()
    assert duka_lines[1] == '2026.01.05\t00:00:01.250\t2650.15\t2650.35\t\t0'

    # 4) Generic UTC epoch-ms CSV adapter
    gen_csv = tmp_path / 'generic.csv'
    ts_ms = parse_iso_utc_ms('2026-01-05T00:00:01.500Z')
    gen_csv.write_text(f'timestamp_ms,bid,ask\n{ts_ms},2650.20,2650.40\n', encoding='utf-8')
    gen_train = tmp_path / 'train_generic'
    res_gen = partition_raw_csv(
        gen_csv,
        symbol='XAUUSD',
        venue='CUSTOM',
        source='GENERIC_FEED',
        license_id='INTERNAL',
        instruments_yaml=instruments,
        clock='UTC',
        calendar='NY_17_V2',
        instrument_type='SPOT',
        train_start_ms=parse_iso_utc_ms('2026-01-05T00:00:00Z'),
        holdout_start_ms=parse_iso_utc_ms('2026-01-06T00:00:00Z'),
        holdout_end_ms=None,
        train_out=gen_train,
        holdout_out=None,
        source_format='generic_utc',
    )
    assert res_gen['status'] == 'READY'
    gen_lines = (gen_train / 'XAUUSD.csv').read_text(encoding='utf-8').splitlines()
    assert gen_lines[1] == '2026.01.05\t00:00:01.500\t2650.20\t2650.40\t\t0'
