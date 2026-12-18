"""Research source freeze preserves nested imports and excludes non-code inputs."""
from pathlib import Path
import shutil
import subprocess
import sys

import pytest


@pytest.fixture
def tree(tmp_path):
    bash = shutil.which('bash')
    if not bash or sys.platform == 'win32':
        pytest.skip('Source freeze uses the Linux/WSL Bash entrypoint')
    repo = tmp_path / 'source tree'
    research = repo / 'alpharsix-research'
    stage = tmp_path / 'staging area'
    stage.mkdir()

    def put(path, value=''):
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(value, encoding='utf-8')

    command = research / 'stage_research_sources.sh'
    put(command, (Path(__file__).resolve().parents[2] / command.name).read_text(encoding='utf-8'))
    for name in ('pyproject.toml', 'uv.lock', 'tests/integration/compose.check.yml', 'tests/integration/postgres/check_sealed_receipts.sql'):
        put(research / name)
    for name in ('xauusd-pilot', 'instruments', 'alpharsix-engine-default'):
        put(repo / f'alpharsix/test-fixtures/config/{name}.yaml')
    package = research / 'alpharsix_research'
    put(package / '__init__.py')
    put(package / 'data/__init__.py')
    put(package / 'data/nested/__init__.py')
    put(package / 'data/nested/probe.py', 'VALUE = 42\n')
    put(package / 'data/nested/quotes.csv', 'private quotes')
    put(package / 'data/__pycache__/generated.py', 'generated cache')
    put(package / 'fixtures/user.py', 'private fixtures')
    put(research / 'tests/contracts/test_probe.py', 'VALUE = 1\n')
    put(research / 'tests/contracts/private.csv', 'private quotes')
    put(research / 'local.csv', 'private quotes')
    put(research / 'entry.py', 'from alpharsix_research.data.nested.probe import VALUE\nprint(VALUE)\n')

    def invoke():
        return subprocess.run([bash, str(command), str(stage)], capture_output=True, text=True, check=False)

    return research, package, stage, invoke


def test_stage_recursive_python_only_and_no_overwrite(tree, tmp_path):
    _, _, stage, invoke = tree
    first = invoke()
    assert first.returncode == 0, first.stderr
    staged = stage / 'alpharsix-research'
    result = subprocess.run([sys.executable, '-B', '-E', '-S', str(staged / 'entry.py')],
                            cwd=tmp_path, capture_output=True, text=True, check=False)
    assert result.returncode == 0, result.stderr
    assert result.stdout == '42\n'
    assert (staged / 'tests/contracts/test_probe.py').is_file()
    assert (staged / 'tests/integration/compose.check.yml').is_file()
    assert not (staged / 'local.csv').exists()
    assert not list(staged.rglob('*.csv'))
    assert not list(staged.rglob('__pycache__'))
    assert not list(staged.rglob('user.py'))
    (staged / 'entry.py').write_text('sentinel', encoding='utf-8')
    assert invoke().returncode == 2
    assert (staged / 'entry.py').read_text(encoding='utf-8') == 'sentinel'


@pytest.mark.parametrize('link_path,is_dir', [('link.py', False), ('nested_link', True), ('.', True)])
def test_source_symlinks_fail_before_stage_writes(tree, tmp_path, link_path, is_dir):
    _, package, stage, invoke = tree
    outside = tmp_path / 'outside.py'
    if is_dir:
        outside.mkdir()
    else:
        outside.write_text('raise AssertionError', encoding='utf-8')
    if link_path == '.':
        moved = tmp_path / 'moved'
        package.rename(moved)
        outside = moved
    (package / link_path).symlink_to(outside, target_is_directory=is_dir)
    assert invoke().returncode == 2
    assert not list(stage.iterdir())
