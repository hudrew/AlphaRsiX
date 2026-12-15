"""Static CI checks. Run from the repository root with Python 3.12."""
import re
import json
import hashlib
import xml.etree.ElementTree as ET
from pathlib import Path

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
        text = file.read_text()
        assert not re.search(r'import (org.springframework|com.quant.alpharsix.(ai|backtest|server)|java.sql|java.net)\.', text), file
sampler = (java/'backtest/src/main/java/com/quant/alpharsix/backtest/research/AlphaSampler.java').read_text()
assert not re.search(r'AlphaReplay|AlphaSettlement|BaseTableExporter|\.labeler\.|\.metrics\.', sampler)
wide_sampler = (java/'backtest/src/main/java/com/quant/alpharsix/backtest/research/BaseFeatureSampler.java').read_text()
assert not re.search(r'AlphaReplay|AlphaSettlement|BaseTableExporter|\.labeler\.|\.metrics\.', wide_sampler)
routes = set(re.findall(r"path: '([a-z0-9-]+)', name:",Path('alpharsix-web/src/router/index.ts').read_text()))
assert routes == set('dashboard mt5-trading mt5-backtest intel matrix chart indicators calendar alerts scorecard tasks data external-sources instruments engine-config ai-center system research'.split())
assert len(Path('alpharsix/server/src/test/resources/legacy-api-routes.txt').read_text().splitlines())==150
print('PASS: six Maven modules, core isolation, sampler boundary, 17+1 pages, 150 legacy routes')
