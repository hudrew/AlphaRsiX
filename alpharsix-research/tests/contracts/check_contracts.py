"""Static CI checks. Run from the repository root with Python 3.12."""
import argparse
import os
import re
import json
import hashlib
import xml.etree.ElementTree as ET
from pathlib import Path

parser = argparse.ArgumentParser()
parser.add_argument('--repo-root', default=Path(__file__).resolve().parents[3], type=Path)
os.chdir(parser.parse_args().repo_root)

# Read bytes; universal-newline decoding would hide CRLF in a Windows checkout.
project = Path('alpharsix-research')
shell_files = (*project.glob('*.sh'), *(project / 'legacy-cli').glob('*.sh'),
               *(project / 'tools').glob('*.sh'), *(project / 'tools/_internal').glob('*.sh'))
for script in sorted(shell_files):
    if b'\r' in script.read_bytes():
        raise SystemExit(f'{script}: shell scripts require LF line endings (CR/CRLF found)')

java = Path('alpharsix')
parent = ET.parse(java/'pom.xml')
assert parent.findtext('./{*}artifactId')=='alpharsix'
modules = parent.findall('./{*}modules/{*}module')
assert [m.text for m in modules]==['common','engine','indicator','extensions','backtest','server']
for m in modules:
    assert (java/m.text/'src/main/java').is_dir(), m.text
    pom = ET.parse(java/m.text/'pom.xml')
    assert pom.findtext('./{*}artifactId')=='alpharsix-'+m.text, m.text
    assert not pom.findall('.//{*}compileSourceRoot'), m.text
for directory in (Path('docs'), Path('scripts')):
    assert directory.is_dir() and not directory.is_symlink(), directory
assert Path('alpharsix/server/src/main/resources/db/schema.sql').is_file() and not Path('sql').exists()
contracts=java/'contracts'
assert '/api/research' in json.loads((contracts/'openapi.json').read_text())['paths']
for name, expected in json.loads((contracts/'examples/checksums.json').read_text()).items():
    assert hashlib.sha256((contracts/'examples'/name).read_bytes()).hexdigest()==expected,name
for module in ['common','engine','indicator']:
    deps = ET.parse(java/module/'pom.xml').findall('./{*}dependencies/{*}dependency')
    actual = [(d.findtext('{*}groupId'),d.findtext('{*}artifactId')) for d in deps
              if d.findtext('{*}scope')!='test']
    assert actual == ([] if module=='common' else [('com.quant.alpharsix','alpharsix-common')]), actual
    for file in (java/module/'src/main').rglob('*.java'):
        text = file.read_text(encoding='utf-8')
        assert not re.search(r'import (org.springframework|com.quant.alpharsix.(ai|backtest|server)|java.sql|java.net)\.', text), file
# Enforce centralized JsonYamlMappers / JsonYamlUtils across extensions, backtest, and server
for module in ['extensions','backtest','server']:
    for file in (java/module/'src/main').rglob('*.java'):
        if file.name == 'JsonYamlMappers.java':
            continue
        text = file.read_text(encoding='utf-8')
        assert 'new ObjectMapper(' not in text, f'Scattered ObjectMapper in {file}; reuse JsonYamlMappers / JsonYamlUtils'
sampler = (java/'backtest/src/main/java/com/quant/alpharsix/backtest/research/AlphaSampler.java').read_text(encoding='utf-8')
assert not re.search(r'AlphaReplay|AlphaSettlement|BaseTableExporter|\.labeler\.|\.metrics\.', sampler)
wide_sampler = (java/'backtest/src/main/java/com/quant/alpharsix/backtest/research/BaseFeatureSampler.java').read_text(encoding='utf-8')
assert not re.search(r'AlphaReplay|AlphaSettlement|BaseTableExporter|MicroTableExporter|\.labeler\.|\.metrics\.', wide_sampler)
micro_sampler = (java/'backtest/src/main/java/com/quant/alpharsix/backtest/research/MicroEventSampler.java').read_text(encoding='utf-8')
assert not re.search(r'AlphaReplay|AlphaSettlement|BaseTableExporter|MicroTableExporter|\.labeler\.|\.metrics\.', micro_sampler)
router_text = Path('alpharsix-web/src/router/index.ts').read_text(encoding='utf-8')
routes = set(re.findall(r"path: '([a-z0-9-]+)', name:", router_text))
assert routes == set('dashboard mt5-trading mt5-backtest intel matrix chart indicators calendar alerts scorecard tasks data external-sources instruments engine-config ai-center system research'.split())
# Enforce frontend AGENTS.md §4.2 / §6 hygiene rules
web_src = Path('alpharsix-web/src')
for view_file in (web_src/'views').glob('*.vue'):
    assert view_file.name in router_text, f'Unrouted view in src/views/: {view_file.name}'
for src_file in list(web_src.rglob('*.ts')) + list(web_src.rglob('*.vue')):
    text = src_file.read_text(encoding='utf-8')
    if src_file.name != 'client.ts':
        assert "fetch('/api/" not in text and 'fetch(`/api/' not in text, f'Bare /api fetch in {src_file}; use apiRequest'
    if src_file.name != 'echarts.ts':
        assert "from 'echarts'" not in text and 'from "echarts"' not in text, f'Full echarts import in {src_file}; use @/utils/echarts'
assert len(Path('alpharsix/server/src/test/resources/legacy-api-routes.txt').read_text(encoding='utf-8').splitlines())==150
print('PASS: six Maven modules, core isolation, sampler boundary, 17+1 pages, 150 legacy routes, hygiene contracts')
