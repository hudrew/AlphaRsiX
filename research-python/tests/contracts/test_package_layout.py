"""Guard the old entry points and the implementation-only package boundary."""
import ast
import importlib
from pathlib import Path
import subprocess
import sys

import pytest


ROOT = Path(__file__).resolve().parents[2]
PACKAGE = ROOT / 'alpharsix_research'


@pytest.mark.parametrize(('old', 'canonical'), [
    ('train_registrar', 'data.train_registrar'),
    ('replay_inputs', 'replay.replay_inputs'),
    ('research', 'replay.research'),
    ('cross_asset_shadow', 'evaluation.cross_asset_shadow'),
    ('formula_dsl', 'factors.formula_dsl'),
    ('research_preflight', 'runtime.research_preflight'),
    ('worker', 'runtime.worker'),
    ('io_utils', 'io_utils'),
])
def test_old_import_reuses_canonical_module(old, canonical):
    result = importlib.import_module(f'alpharsix_research.{canonical}')
    assert importlib.import_module(old) is result
    assert PACKAGE in Path(result.__file__).parents


def test_package_never_imports_root_compatibility_wrappers():
    sources = list(PACKAGE.rglob('*.py'))
    legacy = {p.stem for p in sources if p.name != '__init__.py' and (ROOT / p.name).is_file()}
    assert {'research', 'train_registrar', 'formula_dsl', 'worker'} <= legacy
    for source in sources:
        for node in ast.walk(ast.parse(source.read_text(encoding='utf-8'))):
            if isinstance(node, ast.Import):
                assert all(alias.name.split('.', 1)[0] not in legacy for alias in node.names), source
            elif isinstance(node, ast.ImportFrom) and node.level == 0 and node.module:
                assert node.module.split('.', 1)[0] not in legacy, source


def test_stdlib_preflight_module_and_old_cli_share_help(tmp_path):
    flags = [sys.executable, '-E', '-B', '-S']
    old = subprocess.run([*flags, str(ROOT / 'research_preflight.py'), '--help'],
                         cwd=tmp_path, capture_output=True, check=True)
    new = subprocess.run([*flags, '-m', 'alpharsix_research.runtime.research_preflight', '--help'],
                         cwd=ROOT, capture_output=True, check=True)
    assert old.stdout == new.stdout
    assert b'--expected-manifest-sha256' in new.stdout


def test_every_legacy_wrapper_has_its_packaged_source():
    missing = []
    for entry in ROOT.glob('*.py'):
        for node in ast.walk(ast.parse(entry.read_text(encoding='utf-8'))):
            if (isinstance(node, ast.Call) and isinstance(node.func, ast.Name)
                    and node.func.id == '_run_legacy' and len(node.args) == 2
                    and isinstance(node.args[1], ast.Constant)
                    and isinstance(node.args[1].value, str)):
                module = node.args[1].value
                parts = module.split('.')
                assert parts[0] == PACKAGE.name
                target = ROOT.joinpath(*parts).with_suffix('.py')
                if not target.is_file():
                    missing.append((entry.name, module))
    assert not missing


LEGACY_ROOT = ROOT.with_name('alpharsix-research')


@pytest.mark.skipif(not LEGACY_ROOT.is_dir(), reason='canonical-only isolated verification stage')
def test_legacy_checkout_entrypoints_delegate_from_another_cwd(tmp_path):
    assert not (LEGACY_ROOT / 'alpharsix_research').exists()
    for name in ('pyproject.toml', 'uv.lock'):
        assert (LEGACY_ROOT / name).read_bytes() == (ROOT / name).read_bytes()
    for pattern in ("*.sh", "*.py"):
        for entry in ROOT.glob(pattern):
            if not entry.name.startswith("test_"):
                assert (LEGACY_ROOT / entry.name).is_file(), entry.name
    flags = [sys.executable, '-E', '-B', '-S']
    for archive in (ROOT, LEGACY_ROOT):
        result = subprocess.run([*flags, str(archive / 'research_preflight.py'), '--help'],
                                cwd=tmp_path, capture_output=True, check=True)
        assert b'--expected-manifest-sha256' in result.stdout
    cmds = [subprocess.run(['bash', str(archive / 'run_xauusd_pilot.sh'), '--help'],
                           cwd=tmp_path, capture_output=True, check=True)
            for archive in (ROOT, LEGACY_ROOT)]
    assert cmds[0].stdout and cmds[0].stdout == cmds[1].stdout



def test_unit_tests_are_not_at_the_project_root():
    assert not list(ROOT.glob('test_*.py'))
    assert (ROOT / 'tests' / 'data' / 'test_ingest_ticks.py').is_file()
