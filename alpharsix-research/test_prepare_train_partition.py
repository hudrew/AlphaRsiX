import datetime as dt
from pathlib import Path
import stat
import sys

import pytest

import export_mt5_train as mql
import fetch_ticks as f
from io_utils import read_json_utf8, sha256_file, write_json_utf8
import prepare_train_partition as p

START = '2025-01-06T00:00:00Z'
BOUNDARY = '2025-01-06T01:00:00Z'
END = '2025-01-06T02:00:00Z'
VENUE = 'fixture-broker'


def _common(tmp, raw, route, venue=VENUE, broker='XAUUSD'):
    instruments = tmp / 'spec.yaml'
    instruments.write_text('fixture: 1', encoding='utf-8')
    return ['--route', route, '--raw-input', str(raw), '--symbol', 'XAUUSD',
            '--broker-symbol', broker, '--instrument-type', 'CFD', '--venue', venue,
            '--source', 'offline-fixture', '--license', 'license-evidence-42', '--instruments', str(instruments),
            '--train-start', START, '--holdout-start', BOUNDARY, '--holdout-end', END,
            '--train-out', str(tmp / 'train'), '--holdout-out', str(tmp / 'holdout'),
            '--clock', 'UTC', '--calendar', 'NY_17_V2']


def _generic(tmp):
    raw, archive = tmp / 'input.csv', tmp / 'archive'
    raw.write_text('timestamp,bid,ask\n2025-01-05T23:59:00Z,2680.11,2680.42\n'
                   '2025-01-06T00:00:00Z,2680.11,2680.42\n'
                   '2025-01-06T01:00:00Z,2912.51,2912.72\n'
                   '2025-01-06T02:00:00Z,3000.1,3000.2\n', encoding='utf-8')
    assert f.main(['--route', 'generic_utc', '--symbol', 'XAUUSD', '--input', str(raw),
                   '--out-dir', str(archive)]) == 0
    return _common(tmp, archive, 'external_generic_utc')


def _mt5(tmp):
    raw = tmp / 'archive'
    raw.mkdir()
    header = '<DATE>\t<TIME>\t<BID>\t<ASK>\t<LAST>\t<VOLUME>\t<FLAGS>\n'
    rows = [('2025.01.05\t23:59:00.000', '2680.11', '2680.42'),
            ('2025.01.06\t00:00:00.000', '2680.11', '2680.42'),
            ('2025.01.06\t01:00:00.000', '2912.51', '2912.72')]
    span = [f.utc_ms('2025-01-05T23:00:00Z'), *map(f.utc_ms, (START, BOUNDARY, END))]
    chunks = []
    for i, (stamp, bid, ask) in enumerate(rows):
        csv = raw / f'chunk-{i}.csv'
        csv.write_text(f'{header}{stamp}\t{bid}\t{ask}\t0\t0\t6\n', encoding='utf-8')
        chunks.append(dict(file=csv.name, sha256=sha256_file(csv), rows=1,
                           start_ms=span[i], end_ms=span[i+1]))
    write_json_utf8(raw / f.MANIFEST, dict(schema=p.MT5_SCHEMA, venue=VENUE, broker_symbol='XAUUSD',
                    symbol='XAUUSD', clock='UTC', chunks=chunks, rows=3, empty_chunks=0,
                    start_ms=span[0], end_ms=span[-1]))
    return _common(tmp, raw, 'mt5_throttled_python')


@pytest.mark.parametrize('build', [_generic, _mt5])
def test_dual_routes_emit_same_train_and_separate_unsigned_holdout(tmp_path, build):
    args = build(tmp_path)
    assert p.main(args) == 0
    train, holdout = tmp_path / 'train', tmp_path / 'holdout'
    try:
        train_lines = (train / 'XAUUSD.csv').read_text().splitlines()
        holdout_lines = (holdout / 'XAUUSD.csv').read_text().splitlines()
        assert len(train_lines) == len(holdout_lines) == 2
        assert '2680.11' in train_lines[1] and '2912.51' not in train_lines[1]
        assert '2912.51' in holdout_lines[1] and '3000.1' not in holdout_lines[1]
        proof = read_json_utf8(train / 'XAUUSD.json')
        assert proof['split'] == 'TRAIN' and proof['sha256'] == sha256_file(train / 'XAUUSD.csv')
        assert proof['license'] == 'license-evidence-42'
        assert proof == read_json_utf8(train / 'registration.draft.json')
        assert not (train / 'XAUUSD.json.sig').exists()
        assert not (train / f.MANIFEST).exists() and (holdout / f.MANIFEST).is_file()
        assert read_json_utf8(holdout / 'XAUUSD.json')['split'] == 'HOLDOUT'
        if sys.platform == 'linux':
            assert stat.S_IMODE(holdout.stat().st_mode) == 0o500
    finally:
        holdout.chmod(0o700)  # pytest owns the disposable directory and can remove it.


@pytest.mark.parametrize('reason', ['placeholder', 'bad_clock', 'nest', 'tamper', 'gap', 'dashboard'])
def test_bad_scope_publishes_no_partition(tmp_path, reason):
    args = _mt5(tmp_path) if reason == 'gap' else _generic(tmp_path)
    def set_arg(k, v):
        args[args.index(k) + 1] = v
    if reason == 'placeholder':
        set_arg('--license', 'REVIEW_ME')
    elif reason == 'bad_clock':
        set_arg('--clock', 'US_DST_EET')
    elif reason == 'nest':
        set_arg('--holdout-out', str(tmp_path / 'train' / 'holdout'))
    elif reason == 'dashboard':
        set_arg('--train-out', str(tmp_path / 'dashboard_data' / 'train'))
    elif reason == 'tamper':
        (tmp_path / 'archive' / 'quotes-0000.csv').write_bytes(b'changed')
    else:
        manifest = tmp_path / 'archive' / f.MANIFEST
        doc = read_json_utf8(manifest)
        doc['chunks'][1]['start_ms'] += 1000
        write_json_utf8(manifest, doc)
    assert p.main(args) == 2
    assert not (tmp_path / 'train').exists() and not (tmp_path / 'holdout').exists()


def test_mql_requires_completed_matching_export(tmp_path):
    raw = tmp_path / 'archive'
    raw.mkdir()
    args = _common(tmp_path, raw, 'mt5_mql5_readonly', mql.SERVER, mql.BROKER_SYMBOL)
    assert p.main(args) == 2
    manifest = raw / 'export.tsv'
    manifest.write_text(f'schema\t{mql.SCHEMA}\nserver\t{mql.SERVER}\nsymbol\t{mql.BROKER_SYMBOL}\n'
                        f'train_start_server\t{f.utc_ms(START)//1000}\n'
                        f'train_end_server\t{f.utc_ms(END)//1000}\ntick_rows\t2\n', encoding='utf-8')
    (raw / 'ticks.csv').write_text('\t'.join(mql.TICK_FIELDS) + '\n'
        '2025.01.06\t00:00:00.000\t2680.11\t2680.42\t0\t0\t6\t1\t0\n'
        '2025.01.06\t01:00:00.000\t2912.51\t2912.72\t0\t0\t6\t2\t0\n', encoding='utf-8')
    assert p.main(args) == 0
    (tmp_path / 'holdout').chmod(0o700)



@pytest.mark.parametrize('build', [_generic, _mt5])
def test_route_output_passes_independent_registrar_and_pilot_preflight(tmp_path, tmp_path_factory, build):
    from pilot_tools import preflight
    from train_registrar import main as registrar

    args = build(tmp_path)
    instruments = tmp_path / 'spec.yaml'
    instruments.write_text('''instruments:
  - symbol: XAUUSD
    pipSize: 0.1
    contractSize: 100
    commissionPerLotUsd: 5
    maxAbsoluteSpreadPips: 15
    defaultSlippageNormalPips: 0.5
    defaultSlippageStressPips: 1.5
''', encoding='utf-8')
    plan = tmp_path / 'plan.yaml'
    plan.write_text('''symbols: [XAUUSD]
clock: UTC
calendar: NY_17_V2
instrumentType: CFD
feeModel: PER_LOT
marketClosures:
  - startMs: 1735776000000
    endMs: 1735779600000
''', encoding='utf-8')
    assert p.main(args) == 0
    train, holdout = tmp_path / 'train', tmp_path / 'holdout'
    try:
        registrar_root = tmp_path_factory.mktemp('separate-registrar')
        keys = registrar_root / 'keys'
        assert registrar(['keygen', '--out-dir', str(keys)]) == 0
        assert registrar(['sign', '--train-dir', str(train), '--symbol', 'XAUUSD',
                          '--private-key', str(keys / 'registrar.priv.pem'),
                          '--instruments', str(instruments)]) == 0
        preflight(train, keys / 'registrar.pub.der', instruments, plan, False)
        assert not (holdout / 'XAUUSD.json.sig').exists()
    finally:
        holdout.chmod(0o700)


@pytest.mark.skipif(sys.platform != 'linux', reason='Linux/WSL permissions gate')
def test_publication_does_not_expose_either_partition_if_holdout_mode_unavailable(tmp_path, monkeypatch):
    args = _generic(tmp_path)
    real_chmod = Path.chmod

    def pretend_permission_change(self, mode, *a, **kw):
        if mode != 0o500:
            return real_chmod(self, mode, *a, **kw)

    monkeypatch.setattr(Path, 'chmod', pretend_permission_change)
    assert p.main(args) == 2
    assert not (tmp_path / 'train').exists() and not (tmp_path / 'holdout').exists()
