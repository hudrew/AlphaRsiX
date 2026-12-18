"""Compare complete formula evaluation with the pre-optimization revision (100k synthetic rows)."""
import importlib.util
from pathlib import Path
import random
from statistics import median, quantiles
import subprocess
import sys
import time
from tempfile import TemporaryDirectory

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from alpharsix_research.factors.formula_dsl import compile_formula


def main():
    source = subprocess.check_output([
        'git', 'show', 'b9c1a8d:alpharsix-research/formula_dsl.py',
    ], cwd=Path(__file__).resolve().parent)
    with TemporaryDirectory(prefix='alpharsix-dsl-benchmark-') as tmp:
        path = Path(tmp) / 'baseline.py'
        path.write_bytes(source)
        spec = importlib.util.spec_from_file_location('_formula_dsl_baseline', path)
        legacy = importlib.util.module_from_spec(spec)
        sys.modules[legacy.__name__] = legacy
        spec.loader.exec_module(legacy)
    measure(legacy)


def measure(legacy):
    rng = random.Random(7331)
    rows = [dict(row_id=str(i), signal_available_ms=i, decision_seq=i, instrument_id=f'S{i % 4}',
                 x=rng.gauss(0.0, 1.0)) for i in range(100_000)]
    for name in ('ts_zscore', 'ts_max', 'ts_mean'):
        formula = f'{name}(x, 64)'
        old, new = (module(formula, {'x'}) for module in (legacy.compile_formula, compile_formula))
        assert old.factor_ast_hash == new.factor_ast_hash
        assert old.evaluate(rows) == new.evaluate(rows)
        timings = [[], []]
        for rep in range(5):
            for i in (rep % 2, 1 - rep % 2):
                start = time.monotonic_ns()
                (old, new)[i].evaluate(rows)
                timings[i].append((time.monotonic_ns() - start) / 1e6)
        old_ms, new_ms = map(median, timings)
        tail = [quantiles(t, n=20, method='inclusive')[18] for t in timings]
        print(f'{formula}: median {old_ms:.1f} -> {new_ms:.1f} ms; '
              f'p95 {tail[0]:.1f} -> {tail[1]:.1f} ms; {old_ms/new_ms:.2f}x', flush=True)


if __name__ == '__main__':
    main()
