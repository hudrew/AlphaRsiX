"""Guard the canonical entry points and the implementation-only package boundary."""
import ast
from pathlib import Path
import subprocess
import sys


ROOT = Path(__file__).resolve().parents[2]
PACKAGE = ROOT / 'alpharsix_research'


def test_package_never_imports_flat_modules():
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
    cli = subprocess.run([*flags, str(ROOT / 'tools/research_cli.py'), 'research-preflight', '--help'],
                         cwd=tmp_path, capture_output=True, check=True)
    module = subprocess.run([*flags, '-m', 'alpharsix_research.runtime.research_preflight', '--help'],
                         cwd=ROOT, capture_output=True, check=True)
    assert cli.stdout == module.stdout
    assert b'--expected-manifest-sha256' in module.stdout


def test_research_root_only_contains_metadata_files():
    assert ROOT.name == 'alpharsix-research'
    metadata = {p.name for p in ROOT.iterdir() if p.is_file() and not p.name.startswith('.')}
    expected = {'pyproject.toml', 'uv.lock'}
    if (ROOT / 'README.md').is_file():
        expected.add('README.md')  # A deliberately minimal stage excludes documentation.
    assert metadata == expected
    assert not (ROOT / 'legacy-cli').exists()
    assert not (PACKAGE / '_compat.py').exists()
    assert not (ROOT.parent / 'research-python').exists()
    assert (ROOT / 'tests' / 'data' / 'test_ingest_ticks.py').is_file()


def test_all_registered_commands_resolve_to_package_sources():
    cli = ROOT / 'tools/research_cli.py'
    tree = ast.parse(cli.read_text(encoding='utf-8'))
    commands, = [ast.literal_eval(node.value) for node in tree.body
                 if isinstance(node, ast.Assign)
                 and any(isinstance(target, ast.Name) and target.id == 'COMMANDS'
                         for target in node.targets)]
    assert {'research', 'research-preflight', 'worker', 'fetch-ticks'} <= commands.keys()
    for target in commands.values():
        parts = target.split('.')
        assert parts[0] == PACKAGE.name and len(parts) > 1
        assert ROOT.joinpath(*parts).with_suffix('.py').is_file(), target


def test_cli_rejects_unknown_command_from_foreign_directory(tmp_path):
    cli = ROOT / 'tools/research_cli.py'
    result = subprocess.run([sys.executable, '-E', '-B', '-S', str(cli), 'not-a-command'],
                            cwd=tmp_path, capture_output=True)
    assert result.returncode == 2
    assert b'Unknown research command' in result.stderr
    assert not list(tmp_path.iterdir())
