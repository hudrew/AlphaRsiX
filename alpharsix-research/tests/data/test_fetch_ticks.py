from argparse import Namespace
from collections import Counter
import csv
import lzma
from pathlib import Path
import stat
import urllib.error
import zipfile

import pytest

import alpharsix_research.data.fetch_ticks as f
from alpharsix_research.io_utils import read_json_utf8


def test_duka_limits_intrahour_and_resumes_completed_hours(tmp_path):
    start = f.utc_ms('2025-01-06T00:00:00.100Z')
    end = f.utc_ms('2025-01-06T02:00:00Z')
    args = Namespace(symbol='XAUUSD', start=start, end=end, out_dir=tmp_path / 'archive',
                     scale=None, max_hours=2, rate_limit_ms=200, max_retries=0, resume=False)
    calls = Counter()
    fixture = lzma.compress(b''.join(f.DUKA_RECORD.pack(offset, 2680200, 2680000, 2.5, 1.0)
                                     for offset in (99, 100, 200)))
    waits = []

    def fetch(url):
        calls[url] += 1
        assert url.startswith(f.DUKA_ENDPOINT + '/XAUUSD/2025/00/06/')
        if url.endswith('/01h_ticks.bi5'):
            if calls[url] == 1:
                raise urllib.error.HTTPError(url, 404, 'not available', {}, None)
            return b''
        return fixture

    with pytest.raises(urllib.error.HTTPError):
        f.dukascopy(args, request=fetch, sleep=waits.append)
    checkpoint = read_json_utf8(args.out_dir / 'checkpoint.json')
    assert len(checkpoint['hours']) == 1
    assert not (args.out_dir / f.MANIFEST).exists()
    args.resume = True
    doc = f.dukascopy(args, request=fetch, sleep=waits.append)
    assert sorted(calls.values()) == [1, 2]
    assert waits == [.2, .2, .2]
    assert doc['empty_hours'] == 1 and doc['successful_hours'] == 2
    with (args.out_dir / doc['files'][0]['file']).open(newline='') as src:
        rows = list(csv.reader(src))
    assert rows == [f.DUKA_HEADER, ['2025.01.06 00:00:00.100', '2680.2', '2680.0', '2.5', '1.0'],
                    ['2025.01.06 00:00:00.200', '2680.2', '2680.0', '2.5', '1.0']]
    path = next((args.out_dir / 'hours').glob('*.bi5'))
    path.write_bytes(b'changed')
    with pytest.raises(ValueError, match='differ'):
        f.dukascopy(args, request=fetch, sleep=waits.append)


@pytest.mark.parametrize('contents', [
    lzma.compress(b'x'), lzma.compress(f.DUKA_RECORD.pack(0, 1000, 1001, 2, 2)),
    lzma.compress(f.DUKA_RECORD.pack(f.HOUR_MS, 1001, 1000, 2, 2)),
    lzma.compress(b'') + lzma.compress(b''),
])
def test_bad_duka_payload_rejected(contents):
    with pytest.raises(ValueError):
        list(f._duka_rows(contents, 0, 0, f.HOUR_MS, 1000))


@pytest.mark.parametrize('provider', [True, False])
def test_zip_csv_archive_hashes_source_and_ordered_extracted_bytes(tmp_path, provider):
    raw = tmp_path / 'source.zip'
    header = ('Provider,' if provider else '') + 'Symbol,Timestamp,Bid,Ask\n'
    prefix = 'Exness,' if provider else ''
    with zipfile.ZipFile(raw, 'w') as z:
        z.writestr('nested/B.csv', header + prefix + 'XAUUSD,2025-01-06T01:00:00.123456Z,2680.1,2680.2\n')
        z.writestr('nested/A.csv', header + prefix + 'XAUUSD,2025-01-06T00:00:00Z,2680.1,2680.2\n')
    out = tmp_path / 'out'
    assert f.main(['--route', 'exness', '--symbol', 'XAUUSD', '--input', str(raw), '--out-dir', str(out)]) == 0
    doc = read_json_utf8(out / f.MANIFEST)
    assert doc['originals'][0]['sha256'] == f.sha256_file(raw)
    assert [x['file'] for x in doc['files']] == ['quotes-0001.csv', 'quotes-0000.csv']
    assert all(x['sha256'] == f.sha256_file(out / x['file']) for x in doc['files'])


@pytest.mark.parametrize('member,mode', [('../escape.csv', 0), ('C:/escape.csv', 0),
                                          ('nested/back\\escape.csv', 0), ('link.csv', stat.S_IFLNK)])
def test_zip_refuses_escape_and_links(tmp_path, member, mode):
    raw = tmp_path / 'source.zip'
    info = zipfile.ZipInfo(member)
    info.create_system = 3
    info.external_attr = mode << 16
    with zipfile.ZipFile(raw, 'w') as z:
        z.writestr(info, 'not extracted')
    out = tmp_path / 'out'
    assert f.main(['--route', 'exness', '--symbol', 'XAUUSD', '--input', str(raw), '--out-dir', str(out)]) == 2
    assert not out.exists() and not (tmp_path / 'escape.csv').exists()


def test_zip_size_budget_is_checked_before_decompression(tmp_path, monkeypatch):
    raw = tmp_path / 'source.zip'
    with zipfile.ZipFile(raw, 'w', zipfile.ZIP_DEFLATED) as z:
        z.writestr('sample.csv', 'A' * 1000)
    monkeypatch.setattr(f, 'MAX_CSV_BYTES', 20)
    with zipfile.ZipFile(raw) as z, pytest.raises(ValueError, match='oversized'):
        list(f._zip_members(z))



@pytest.mark.parametrize('folder', ['git', 'dashboard_data'])
def test_quote_archive_never_writes_to_repo_or_dashboard(tmp_path, folder):
    workspace = tmp_path / folder
    workspace.mkdir()
    if folder == 'git':
        (workspace / '.git').write_text('gitdir: worktree-lock', encoding='utf-8')
    out = workspace / 'quotes'
    assert f.main(['--route', 'generic_utc', '--symbol', 'XAUUSD',
                   '--input', str(tmp_path / 'candidate.csv'), '--out-dir', str(out)]) == 2
    assert not out.exists()


def test_local_archive_preserves_microseconds_and_cleans_up_late_failure(tmp_path):
    good = b'timestamp,bid,ask\n2025-01-06T01:00:00.123456Z,2680.1,2680.2\n'
    inputs = tmp_path / 'inputs'
    inputs.mkdir()
    (inputs / 'a.csv').write_bytes(good)
    bad = inputs / 'b.csv'
    bad.write_bytes(b'timestamp,bid,ask\n2025-01-06T02:00:00Z,2680.3,2680.2\n')
    out = tmp_path / 'out'
    argv = ['--route', 'generic_utc', '--symbol', 'XAUUSD', '--input', str(inputs), '--out-dir', str(out)]
    assert f.main(argv) == 2
    assert not out.exists() and not list(tmp_path.glob('.archive-*'))
    bad.unlink()
    assert f.main(argv) == 0
    doc = read_json_utf8(out / f.MANIFEST)
    assert doc['files'][0]['first_ms'] == f.parse_iso_utc_ms('2025-01-06T01:00:00.123456Z')
    assert (out / 'quotes-0000.csv').read_bytes() == good
    assert f.main(argv) == 2
    assert (out / 'quotes-0000.csv').read_bytes() == good
