import hashlib
import json

import pytest

from alpharsix_research.runtime.package_dev_bundle import main, package
from alpharsix_research.replay.replay_inputs import InputContractError
from tests.replay.test_research import _write_single_symbol_bundle


@pytest.fixture
def dirs(tmp_path):
    source, root = tmp_path / 'replay', tmp_path / 'dev'
    root.mkdir()
    spec = dict(symbol='XAUUSD', baseCurrency='XAU', quoteCurrency='USD', pipSize=0.10,
                contractSize=100.0, commissionPerLotUsd=7.0,
                defaultSlippageNormalPips=3.0, defaultSlippageStressPips=6.0)
    plan = dict(symbols=['XAUUSD'], version='alpha-001-xauusd-pilot-v1', hours=24,
                delayMs=250, maxAgeMs=5000, gapMs=300000, quantity=1, barrierAtr=10.0,
                accountCurrency='USD', feeModel='PER_LOT', clock='US_DST_EET',
                calendar='NY_17_V2', instrumentType='SPOT', seed=1729, draws=200,
                minimumBlocks=2, minimumGroup=2, minimumCoverage=0.1)
    _write_single_symbol_bundle(source, 'XAUUSD', spec, plan)
    return source, root


def test_reconciled_bundle_preserves_exact_bytes_and_excludes_extras(dirs, capsys):
    source, root = dirs
    (source / 'unrelated.csv').write_text('excluded')
    assert main([str(source), '--dev-root', str(root)]) == 0
    receipt = json.loads(capsys.readouterr().out)
    assert receipt['reconciliation'] == 'VERIFIED_LOCAL_RECOMPUTATION'
    assert receipt['registered'] is False
    final = root / receipt['manifest_sha256']
    assert stateless_inventory(final) == stateless_inventory(source) - {'unrelated.csv'} | {'bundle_ready.json'}
    for item in final.iterdir():
        if item.name != 'bundle_ready.json':
            assert item.read_bytes() == (source / item.name).read_bytes()
    with pytest.raises(FileExistsError):
        package(source, root)
    assert set(root.iterdir()) == {final}


def stateless_inventory(directory):
    return {item.name for item in directory.iterdir()}


@pytest.mark.parametrize('mode', ['holdout', 'modified', 'semantic'])
def test_invalid_artifacts_never_publish(dirs, mode):
    source, root = dirs
    manifest = source / 'manifest.json'
    obj = json.loads(manifest.read_text())
    if mode == 'holdout':
        obj['classification'] = 'HOLDOUT'
    else:
        artifact = source / 'ledger.json'
        artifact.write_bytes(b'[]')
        if mode == 'semantic':
            obj['files']['ledger.json'] = hashlib.sha256(artifact.read_bytes()).hexdigest()
    manifest.write_text(json.dumps(obj))
    with pytest.raises((InputContractError, ValueError, AssertionError), match='.+'):
        package(source, root)
    assert not list(root.iterdir())


def test_symlink_is_not_a_publishable_artifact(dirs):
    source, root = dirs
    path = source / 'labels.json'
    renamed = path.rename(source / 'labels.original')
    try:
        path.symlink_to(renamed)
    except OSError:
        pytest.skip('symlink not available')
    with pytest.raises((OSError, ValueError)):
        package(source, root)
    assert not list(root.iterdir())
