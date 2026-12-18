"""Guard the old entry points and the implementation-only package boundary."""
import ast
import importlib
from pathlib import Path
import subprocess
import sys

import pytest


ROOT = Path(__file__).resolve().parent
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
