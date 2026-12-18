import hashlib
import json
import shutil
import subprocess
import sys
from pathlib import Path

import pytest

import alpharsix_research.replay.replay_inputs as replay_inputs
from alpharsix_research.runtime.research_preflight import main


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


@pytest.mark.parametrize(('instrument', 'fee', 'reason'), [
    ('JPY', 'PER_LOT', 'MISSING_FX'),
    ('USD', 'unsupported', 'UNSUPPORTED_FEE_MODEL'),
])
def test_fee_and_fx_validation_identical_after_extraction(tmp_path, capsys, instrument, fee, reason):
    fixture(tmp_path)
    p = tmp_path/'manifest.json'
    m = json.loads(p.read_bytes())
    m['specs']['XAUUSD']['quoteCurrency'] = instrument
    m['plan']['feeModel'] = fee
    raw = json.dumps(m).encode()
    p.write_bytes(raw)
    assert run(tmp_path, hashlib.sha256(raw).hexdigest(), capsys) == (
        2, {'status': 'NOT_READY', 'reason': reason, 'file': None},
    )


def test_legacy_consumer_helpers_still_use_shared_contract():
    import alpharsix_research.replay.research as research
    assert research.prepare_input is replay_inputs.prepare_input
    assert research.resolve_fx_spec is replay_inputs.resolve_fx_spec
    assert research.InputContractError is replay_inputs.InputContractError


def test_staged_preflight_runs_with_stdlib_only(tmp_path):
    bash = shutil.which('bash')
    if bash is None:
        pytest.skip('Bash staging applies to WSL/Linux')
    local = Path(__file__).resolve().parents[2]
    stage = tmp_path/'stage output'
    stage.mkdir()
    package = subprocess.run([bash, str(local/'tools/_internal/stage_research_sources.sh'), str(stage)],
                             capture_output=True, text=True, check=False)
    assert package.returncode == 0, package.stderr
    staged = stage/'alpharsix-research'
    assert (staged/'tools/research_cli.py').is_file()
    assert (staged/'alpharsix_research/runtime/worker.py').is_file()
    assert not (staged/'research.py').exists() and not (staged/'legacy-cli').exists()
    assert (stage/'alpharsix/test-fixtures/config/xauusd-pilot.yaml').is_file()
    assert not (stage/'config').exists() and not (stage/'output').exists()
    bundle = tmp_path/'input bundle'
    bundle.mkdir()
    digest = fixture(bundle)

    command = [sys.executable, '-B', '-E', '-S', str(staged/'tools/research_cli.py'), 'research-preflight',
               str(bundle), '--expected-manifest-sha256', digest]
    result = subprocess.run(command, cwd=tmp_path, capture_output=True, text=True, check=False)
    assert result.returncode == 0, result.stderr
    assert json.loads(result.stdout)['status'] == 'ARTIFACTS_READY'

    (bundle/'labels.json').write_text('[1]', encoding='utf-8')
    result = subprocess.run(command, cwd=tmp_path, capture_output=True, text=True, check=False)
    assert result.returncode == 2, result.stderr
    assert json.loads(result.stdout) == {'status': 'NOT_READY', 'reason': 'ARTIFACT_SHA_MISMATCH', 'file': 'labels.json'}

    again = subprocess.run([bash, str(local/'tools/_internal/stage_research_sources.sh'), str(stage)],
                           capture_output=True, text=True, check=False)
    assert again.returncode == 2
