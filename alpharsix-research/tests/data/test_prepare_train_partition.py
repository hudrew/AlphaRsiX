import datetime as dt
from pathlib import Path
import stat
import sys

import pytest

import alpharsix_research.data.export_mt5_train as mql
import alpharsix_research.data.fetch_ticks as f
from alpharsix_research.io_utils import read_json_utf8, sha256_file, write_json_utf8
import alpharsix_research.data.prepare_train_partition as p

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
    from alpharsix_research.runtime.pilot_tools import preflight
    from alpharsix_research.data.train_registrar import main as registrar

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


MONTHS = [f'2025-{month:02d}-01T00:00:00Z' for month in range(1, 8)]


def _multi(tmp, mt5):
    from alpharsix_research.data.ingest_ticks import utc_ms_to_broker_parts

    archives = []
    for index, (start, end) in enumerate(zip(MONTHS, MONTHS[1:])):
        root = tmp / f'month-{index}'
        archives.append(root)
        if mt5:
            root.mkdir()
            # Exporters can reuse basenames. Keep each digest distinct and auditable.
            quote = root / 'chunk-0.csv'
            day, time, ms = utc_ms_to_broker_parts(f.utc_ms(start), 'US_DST_EET')
            quote.write_text('<DATE>\t<TIME>\t<BID>\t<ASK>\t<LAST>\t<VOLUME>\t<FLAGS>\n'
                             f'{day}\t{time}.{ms:03d}\t26{80 + index}.11\t26{80 + index}.42\t0\t0\t6\n',
                             encoding='utf-8')
            left, right = map(f.utc_ms, (start, end))
            write_json_utf8(root / f.MANIFEST, dict(
                schema=p.MT5_SCHEMA, venue=VENUE, broker_symbol='XAUUSD', symbol='XAUUSD',
                clock='US_DST_EET', chunks=[dict(file=quote.name, sha256=sha256_file(quote),
                rows=1, start_ms=left, end_ms=right)], rows=1, empty_chunks=0, start_ms=left, end_ms=right))
        else:
            quote = tmp / f'quotes-{index}.csv'
            quote.write_text(f'timestamp,bid,ask\n{start},26{80 + index}.11,26{80 + index}.42\n',
                             encoding='utf-8')
            assert f.main(['--route', 'generic_utc', '--symbol', 'XAUUSD', '--input', str(quote),
                           '--out-dir', str(root)]) == 0
    args = _common(tmp, archives[0], 'mt5_throttled_python' if mt5 else 'external_generic_utc')
    args[args.index('--train-start') + 1] = MONTHS[0]
    args[args.index('--holdout-start') + 1] = MONTHS[4]
    args[args.index('--holdout-end') + 1] = MONTHS[6]
    if mt5:
        args[args.index('--clock') + 1] = 'US_DST_EET'
    args[args.index('--raw-input') + 1:args.index('--symbol')] = list(map(str, archives))
    return args, archives


@pytest.mark.parametrize('mt5', [False, True])
def test_six_monthly_archives_make_four_month_train_and_two_month_holdout(tmp_path, mt5):
    args, roots = _multi(tmp_path, mt5)
    assert p.main(args) == 0
    train, holdout = tmp_path / 'train', tmp_path / 'holdout'
    try:
        proof = read_json_utf8(train / 'registration.draft.json')
        assert (proof['start_ms'], proof['end_ms']) == tuple(map(f.utc_ms, (MONTHS[0], MONTHS[4])))
        assert len((train / 'XAUUSD.csv').read_text().splitlines()) == 5
        assert len((holdout / 'XAUUSD.csv').read_text().splitlines()) == 3
        assert '2684.11' not in (train / 'XAUUSD.csv').read_text()
        assert read_json_utf8(holdout / 'registration.draft.json')['end_ms'] == f.utc_ms(MONTHS[-1])
        receipt = read_json_utf8(holdout / f.MANIFEST)
        assert [entry['manifest_sha256'] for entry in receipt['archives']] == [
            sha256_file(root / f.MANIFEST) for root in roots]
        assert not (train / f.MANIFEST).exists()
    finally:
        holdout.chmod(0o700)


@pytest.mark.parametrize('issue', ['reversed', 'overlap', 'gap', 'wrong_clock', 'wrong_symbol',
                                  'different_hash', 'missing_manifest', 'false_window', 'nested_output'])
def test_rejects_unsafe_multi_archive_sets(tmp_path, issue):
    args, roots = _multi(tmp_path, True)
    if issue == 'reversed':
        args[args.index('--raw-input') + 1:args.index('--symbol')] = list(map(str, reversed(roots)))
    elif issue == 'nested_output':
        args[args.index('--train-out') + 1] = str(roots[-1] / 'train')
    elif issue == 'missing_manifest':
        (roots[-1] / f.MANIFEST).unlink()
    elif issue == 'different_hash':
        (roots[-1] / 'chunk-0.csv').write_bytes(b'tampered')
    else:
        path = roots[-1] / f.MANIFEST
        doc = read_json_utf8(path)
        if issue == 'wrong_clock':
            doc['clock'] = 'UTC'
        elif issue == 'wrong_symbol':
            doc['broker_symbol'] = 'XAUUSD.p'
        elif issue in ('gap', 'overlap'):
            diff = 1000 if issue == 'gap' else -1000
            doc['start_ms'] += diff
            doc['chunks'][0]['start_ms'] += diff
        elif issue == 'false_window':
            # Change a CSV to fall outside its declared interval; even a matching hash must not admit it.
            quote = roots[-1] / 'chunk-0.csv'
            quote.write_text(quote.read_text().replace('2025.06.01', '2025.07.01'), encoding='utf-8')
            doc['chunks'][0]['sha256'] = sha256_file(quote)
        write_json_utf8(path, doc)
    assert p.main(args) == 2
    assert not (tmp_path / 'train').exists() and not (tmp_path / 'holdout').exists()
    assert not (roots[-1] / 'train').exists()


def test_rejects_overlapping_external_quote_intervals(tmp_path):
    args, roots = _multi(tmp_path, False)
    index = args.index('--raw-input') + 1
    args.insert(index + 1, str(roots[0]))
    assert p.main(args) == 2
    assert not (tmp_path / 'holdout').exists()
