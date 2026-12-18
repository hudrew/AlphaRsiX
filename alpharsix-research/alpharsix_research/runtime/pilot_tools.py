"""Offline guard and report helpers for run_xauusd_pilot.sh."""
import argparse
from collections import Counter, defaultdict
from pathlib import Path
import subprocess
import sys

from alpharsix_research.io_utils import read_json_utf8, write_json_utf8
from alpharsix_research.data.research_symbols import SYMBOL

from alpharsix_research._paths import RESEARCH_ROOT

HERE = RESEARCH_ROOT


def preflight(train, key, instruments, plan, micro):
    from alpharsix_research.data.validate_research_config import read_config

    symbols = read_config(plan).get('symbols')
    if (not isinstance(symbols, list) or not symbols or len(symbols) > 32
            or any(not isinstance(x, str) or not SYMBOL.fullmatch(x) for x in symbols)
            or len(set(symbols)) != len(symbols)):
        raise ValueError('Invalid configured research symbols')
    if micro and symbols != ['XAUUSD']:
        raise ValueError('The sweep pilot currently requires a single XAUUSD symbol')
    for symbol in symbols:
        proof = train / f'{symbol}.json'
        subprocess.run([sys.executable, HERE / 'tools/research_cli.py', 'train-registrar', 'verify',
                        '--train-dir', train, '--symbol', symbol,
                        '--public-key', key, '--instruments', instruments], check=True)
        manifest = read_json_utf8(proof)
        subprocess.run([sys.executable, HERE / 'tools/research_cli.py', 'validate-research-config',
                        '--instruments', instruments, '--plan', plan, '--proof', proof,
                        '--train-start-ms', str(manifest['start_ms']),
                        '--train-end-ms', str(manifest['end_ms'])], check=True)


def synthetic_folds(root, out):
    import pyarrow.parquet as pq

    meta = read_json_utf8(root / 'micro_meta.json')
    if meta.get('classification') != 'SYNTHETIC':
        raise ValueError('Only synthetic data may generate automatic smoke folds')
    times = pq.read_table(root / 'micro_features.parquet', columns=['signal_available_ms']).column(0)
    if len(times) < 3:
        raise ValueError('Not enough synthetic features for micro smoke folds')
    from pyarrow.compute import min_max
    extent = min_max(times).as_py()
    low, high = extent["min"], extent["max"] + 1
    first, second = low + (high-low)//3, low + 2*(high-low)//3
    if not low < first < second < high:
        raise ValueError('Synthetic micro window is too narrow')
    write_json_utf8(out, dict(schema=1, folds=[
        dict(train_start_ms=low, train_end_ms=cut, test_start_ms=cut, test_end_ms=end)
        for cut, end in ((first, second), (second, high))
    ]))


def calibration(out):
    import pyarrow.parquet as pq

    manifest = read_json_utf8(out / 'replay/manifest.json')
    summary = read_json_utf8(out / 'report/summary.json')
    power = read_json_utf8(out / 'power_report.json')
    cls = manifest['classification']
    if cls not in {'TRAIN', 'SYNTHETIC'} or summary.get('classification') != cls or summary.get('verified') is not True:
        raise ValueError('Cannot describe calibration without a reconciled development report')
    lines = ['# TRAIN_DEVELOPMENT_ONLY', '',
             'Not a formal profitability or independent blind-test result.', '',
             f'- Classification: {cls}', '- Reconciliation: 0 diff',
             f"- Plan SHA-256: {manifest['config'].get(manifest['plan_file'], 'UNAVAILABLE')}",
             f"- Specification SHA-256: {manifest['config'].get('instruments.yaml', 'UNAVAILABLE')}", '']
    counts = defaultdict(Counter)
    days = defaultdict(set)
    groups = out / 'report/groups.parquet'
    if groups.exists():
        feature_symbols = {}
        for batch in pq.ParquetFile(out / 'report/features.parquet').iter_batches(columns=['sample_id', 'instrument_id']):
            for row in batch.to_pylist():
                feature_symbols[row['sample_id']] = row['instrument_id']
        for batch in pq.ParquetFile(groups).iter_batches(columns=['sample_id', 'group', 'day']):
            for row in batch.to_pylist():
                symbol = feature_symbols[row['sample_id']]
                counts[symbol][row['group']] += 1
                days[symbol].add(row['day'])
    lines += ['| Symbol | Venue | Source | A | B | C | D | C/A | Nonempty UTC day blocks |',
              '|---|---|---|---:|---:|---:|---:|---:|---:|']
    for symbol in summary['symbols']:
        proof = manifest['sources'].get(f'{symbol}_proof') or {}
        safe = lambda key: str(proof.get(key, 'SYNTHETIC' if cls == 'SYNTHETIC' else 'UNAVAILABLE')).replace('|', ' ').replace('\n', ' ').replace('\r', ' ')
        b, c, d = (counts[symbol][g] for g in 'BCD')
        total = b + c + d
        share = f'{c/total:.1%}' if total else 'N/A'
        lines.append(f'| {symbol} | {safe("venue")} | {safe("source")} | {total} | {b} | {c} | {d} | {share} | {len(days[symbol])} |')
    lines += ['', '| Days | Min-symbol detection power | Family false-positive rate |',
              '|---:|---:|---:|']
    for row in power.get('horizons', []):
        lines.append(f"| {row['horizon_days']} | {row['min_symbol_power']:.1%} | {row['family_false_positive_rate']:.1%} |")
    if not power.get('horizons'):
        lines.append('| N/A | Not estimated | Not estimated |')
    lines += ['', 'Freeze only after independent review:', '- minEconomicDeltaBp: REVIEW',
              '- minimumBlocks: REVIEW', '- minimumGroup: REVIEW', '']
    (out / 'preregistration_calibration.md').write_text('\n'.join(lines), encoding='utf-8')


def main(argv=None):
    p = argparse.ArgumentParser(description=__doc__)
    cmd = p.add_subparsers(dest='command', required=True)
    pre = cmd.add_parser('preflight')
    for arg in ('train', 'key', 'instruments', 'plan'):
        pre.add_argument(arg, type=Path)
    pre.add_argument('micro', choices=('0', '1'))
    folds = cmd.add_parser('synthetic-folds')
    folds.add_argument('root', type=Path)
    folds.add_argument('out', type=Path)
    cmd.add_parser('calibration').add_argument('out', type=Path)
    a = p.parse_args(argv)
    if a.command == 'preflight':
        preflight(a.train, a.key, a.instruments, a.plan, a.micro == '1')
    elif a.command == 'synthetic-folds':
        synthetic_folds(a.root, a.out)
    else:
        calibration(a.out)


if __name__ == '__main__':
    main()
