"""Guard the old entry points and the implementation-only package boundary."""
import ast
import importlib
from pathlib import Path
import subprocess
import sys

import pytest


ROOT = Path(__file__).resolve().parents[2]
PACKAGE = ROOT / 'alpharsix_research'


@pytest.mark.skipif(not (ROOT / 'README.md').exists(), reason='minimal stage excludes wrappers')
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
    legacy = {p.stem for p in sources if not p.name.startswith('_')}
    assert {'research', 'train_registrar', 'formula_dsl', 'worker'} <= legacy
    for source in sources:
        for node in ast.walk(ast.parse(source.read_text(encoding='utf-8'))):
            if isinstance(node, ast.Import):
                assert all(alias.name.split('.', 1)[0] not in legacy for alias in node.names), source
            elif isinstance(node, ast.ImportFrom) and node.level == 0 and node.module:
                assert node.module.split('.', 1)[0] not in legacy, source


def test_stdlib_preflight_module_and_new_cli_share_help(tmp_path):
    flags = [sys.executable, '-E', '-B', '-S']
    old = subprocess.run([*flags, str(ROOT / 'tools/research_cli.py'), 'research-preflight', '--help'],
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



def test_research_project_has_one_canonical_root():
    assert ROOT.name == 'alpharsix-research'
    assert (ROOT / 'pyproject.toml').is_file()
    assert not (ROOT.parent / 'research-python' / 'pyproject.toml').exists()
    assert not (ROOT / '_compat_entry.py').exists()


def test_unit_tests_are_not_at_the_project_root():
    assert not list(ROOT.glob('test_*.py'))
    assert (ROOT / 'tests' / 'data' / 'test_ingest_ticks.py').is_file()

@pytest.mark.skipif(not (ROOT / 'README.md').exists(), reason='isolated stage omits the legacy convenience directory')
def test_nested_legacy_commands_delegate_to_the_project(tmp_path):
    legacy = ROOT / 'legacy-cli'
    assert not (legacy / 'alpharsix_research').exists()
    for name in ('pyproject.toml', 'uv.lock'):
        assert (legacy / name).read_bytes() == (ROOT / name).read_bytes()
    flags = [sys.executable, '-E', '-B', '-S']
    results = [subprocess.run([*flags, str(at / 'research_preflight.py'), '--help'],
                              cwd=tmp_path, capture_output=True, check=True)
               for at in (ROOT, legacy)]
    assert b'--expected-manifest-sha256' in results[0].stdout
    assert results[0].stdout == results[1].stdout



def test_cli_rejects_unknown_command_from_foreign_directory(tmp_path):
    cli = ROOT / 'tools/research_cli.py'
    result = subprocess.run([sys.executable, '-E', '-B', '-S', str(cli), 'not-a-command'],
                            cwd=tmp_path, capture_output=True)
    assert result.returncode == 2
    assert b'Unknown research command' in result.stderr
    assert not list(tmp_path.iterdir())
