import hashlib
import json
from pathlib import Path

import pytest

import replay_inputs
from research_preflight import main


def fixture(root, *, split='SYNTHETIC'):
    parts = {'labels.json': b'[]', 'ledger.json': b'[]', 'XAUUSD.bin': b'', 'XAUUSD.features.json': b'[]'}
    for name, data in parts.items():
        (root/name).write_bytes(data)
    manifest = {
        'schema': 1, 'classification': split, 'plan': {'symbols': ['XAUUSD']},
        'specs': {'XAUUSD': {'symbol': 'XAUUSD', 'quoteCurrency': 'USD'}},
        'files': {name: hashlib.sha256(data).hexdigest() for name, data in parts.items()},
    }
    raw = json.dumps(manifest).encode()
    (root/'manifest.json').write_bytes(raw)
    return hashlib.sha256(raw).hexdigest()


def run(root, digest, capsys):
    status = main([str(root), '--expected-manifest-sha256', digest])
    return status, json.loads(capsys.readouterr().out)


def test_ready_is_read_only_and_not_attestation(tmp_path, capsys):
    digest = fixture(tmp_path)
    before = {p.name: p.read_bytes() for p in tmp_path.iterdir()}
    rc, report = run(tmp_path, digest, capsys)
    assert rc == 0 and report['status'] == 'ARTIFACTS_READY'
    assert report['scope'] == 'LOCAL_BYTES_ONLY' and report['classification'] == 'SYNTHETIC'
    assert {p.name: p.read_bytes() for p in tmp_path.iterdir()} == before


@pytest.mark.parametrize(('operation', 'reason'), [
    ('delete', 'MISSING_ARTIFACT'), ('change', 'ARTIFACT_SHA_MISMATCH'),
])
def test_missing_or_modified_file_reports_exact_reason(tmp_path, capsys, operation, reason):
    digest = fixture(tmp_path)
    path = tmp_path/'labels.json'
    if operation == 'delete':
        path.unlink()
    else:
        path.write_text('[1]', encoding='utf-8')
    assert run(tmp_path, digest, capsys) == (2, {'status': 'NOT_READY', 'reason': reason, 'file': 'labels.json'})


@pytest.mark.parametrize(('split', 'bad_pin', 'reason'), [
    ('HOLDOUT', False, 'NON_DEV_CLASSIFICATION'), ('SYNTHETIC', True, 'MANIFEST_SHA_MISMATCH'),
])
def test_non_dev_and_wrong_pin_do_not_open_payload(tmp_path, capsys, monkeypatch, split, bad_pin, reason):
    digest = fixture(tmp_path, split=split)
    original = replay_inputs.open_regular_file
    def header_only(path: Path):
        assert path.name == 'manifest.json'
        return original(path)
    monkeypatch.setattr(replay_inputs, 'open_regular_file', header_only)
    assert run(tmp_path, ('0' * 64) if bad_pin else digest, capsys)[1]['reason'] == reason


def test_duplicate_json_keys_are_rejected(tmp_path, capsys):
    raw = b'{"schema":1,"classification":"SYNTHETIC","classification":"TRAIN"}'
    (tmp_path/'manifest.json').write_bytes(raw)
    assert run(tmp_path, hashlib.sha256(raw).hexdigest(), capsys)[1]['reason'] == 'DUPLICATE_MANIFEST_KEY'


def test_symlink_payload_not_followed(tmp_path, capsys):
    digest = fixture(tmp_path)
    path = tmp_path/'labels.json'
    path.rename(tmp_path/'other.json')
    try:
        path.symlink_to(tmp_path/'other.json')
    except OSError:
        pytest.skip('symlinks unavailable')
    assert run(tmp_path, digest, capsys)[1]['reason'] == 'UNREADABLE_ARTIFACT'
