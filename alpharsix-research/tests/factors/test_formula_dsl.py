import pytest

from alpharsix_research.factors.formula_dsl import compile_formula
from alpharsix_research.research_contracts import causal_perturbation_check


def rows(values, instrument='A'):
    return [dict(row_id=f'{instrument}:{i}', instrument_id=instrument, decision_seq=i,
                 signal_available_ms=i, x=value, y=2.) for i, value in enumerate(values)]


@pytest.mark.parametrize('formula, output', [
    ('delay(x, 1)', [None, 1, 2]),
    ('delta(x, 1)', [None, 1, 2]),
    ('ts_mean(x, 2)', [None, 1.5, 3]),
    ('ts_std(x, 2)', [None, 0.5, 1]),
    ('ts_zscore(x, 2)', [None, 1, 1]),
    ('ts_rank(x, 2)', [None, 1, 1]),
    ('ts_max(x, 2)', [None, 2, 4]),
    ('ts_min(x, 2)', [None, 1, 2]),
    ('ema(x, 2)', [None, 5/3, 10/3]),
    ('clip(x, -1, 2)', [1, 2, 2]),
    ('sign(x)', [1, 1, 1]),
    ('abs(x)', [1, 2, 4]),
    ('safe_div(x, y)', [.5, 1, 2]),
    ('gate(and_mask(x, y), x)', [1, 2, 4]),
])
def test_operators(formula, output):
    scores = compile_formula(formula, {'x', 'y'}).evaluate(rows([1, 2, 4]))
    assert list(scores.values()) == pytest.approx(output)


@pytest.mark.parametrize('formula', [
    'delay(x, -1)', 'delay(x, 0)', 'ts_mean(x, 1)', 'ts_mean(x, 257)', 'delay(x, 2.0)',
    'abs(abs(abs(abs(x))))', 'clip(clip(x, 1, 2), 3, safe_div(4, 5))',
    'x.__class__', 'x[0]', 'eval(x)', 'abs(x=x)', 'lambda: x', 'x+y', 'future_label',
    '__import__("os")', '(x for x in y)', '1e999', 'True',
])
def test_invalid_proposals(formula):
    with pytest.raises(ValueError):
        compile_formula(formula, {'x', 'y'})


def test_hash_partition_and_causality():
    a = compile_formula('safe_div(delta(x, 2), ts_mean(y, 3))', {'x', 'y'})
    b = compile_formula(' safe_div(delta((x), +2),ts_mean(y,3)) ', {'x', 'y'})
    assert a.factor_ast_hash == b.factor_ast_hash
    data = rows(range(12)) + rows(range(100, 112), 'B')
    scores = a.evaluate(list(reversed(data)))
    assert scores['B:0'] is None and scores['B:2'] == 1.
    result = causal_perturbation_check(a.evaluate, data, require_cutpoints=True)
    assert result['passed'] and result['cutpoints_checked'] == 6


def test_missing_data_does_not_turn_into_direction_or_ema_memory():
    data = rows([1., 2., None, 4., 6.])
    assert list(compile_formula('ema(x, 2)', {'x'}).evaluate(data).values()) == pytest.approx([None, 5/3, None, None, 16/3])
    assert compile_formula('safe_div(y, 0)', {'y'}).evaluate(data)['A:0'] is None
    assert compile_formula('gate(-1, x)', {'x'}).evaluate(data)['A:0'] is None


def test_ema_does_not_use_older_than_declared_window():
    formula = compile_formula('ema(x, 2)', {'x'})
    assert formula.evaluate(rows([1., 2., 3.]))['A:2'] == formula.evaluate(rows([999., 2., 3.]))['A:2']
    assert formula.dof == 1
    assert compile_formula('clip(x, -1., 1.0)', {'x'}).factor_ast_hash == compile_formula(
        'clip(x, -1, 1)', {'x'}).factor_ast_hash


@pytest.mark.parametrize('name', ['ts_mean', 'ts_std', 'ts_zscore', 'ts_min', 'ts_max'])
@pytest.mark.parametrize('width', [2, 7, 64])
def test_rolling_equivalence_across_symbols_and_extreme_missing_values(name, width):
    import math
    import random
    from statistics import fmean, pstdev

    rng = random.Random(9017)
    inputs = {
        'NORMAL': [rng.uniform(-4, 4) if rng.random() > .1 else None for _ in range(200)],
        'OFFSET': [1e15 + rng.uniform(-2, 2) for _ in range(120)],
        'TINY': [math.ldexp(rng.randrange(-8, 8), -1074) for _ in range(120)],
        'EXTREME': [rng.choice((1.79e308, -1.79e308, 1e150, 0.0, -0.0)) for _ in range(100)],
        'ZERO': [(-0.0 if i % 3 else 0.0) for i in range(100)],
    }
    data = [row for symbol, values in inputs.items() for row in rows(values, symbol)]
    rng.shuffle(data)
    compiled = compile_formula(f'{name}(x,{width})', {'x'})
    actual = compiled.evaluate(data)

    def reference(window):
        try:
            if name == 'ts_zscore':
                sigma = pstdev(window)
                result = (window[-1] - fmean(window)) / sigma if sigma else None
            else:
                result = dict(ts_mean=fmean, ts_std=pstdev, ts_min=min, ts_max=max)[name](window)
            return result if result is not None and math.isfinite(result) else None
        except ArithmeticError:
            return None

    for symbol, values in inputs.items():
        for i in range(len(values)):
            window = values[i-width+1:i+1] if i >= width - 1 else ()
            expected = reference(window) if window and None not in window else None
            observed = actual[f'{symbol}:{i}']
            assert observed == expected
            if observed == 0:
                assert math.copysign(1, observed) == math.copysign(1, expected)


def test_canonical_formula_can_be_recompiled_with_unchanged_hash():
    first = compile_formula(' clip( delta(x, +2), -1.0, 3.0) ', {'x'})
    assert first.canonical_formula == 'clip(delta(x, 2), -1, 3)'
    second = compile_formula(first.canonical_formula, {'x'})
    assert first.factor_ast_hash == second.factor_ast_hash
    assert first.dof == second.dof


def test_future_subnormal_does_not_affect_prefix_variance_or_mean():
    for name in ('ts_mean', 'ts_std', 'ts_zscore', 'ts_min', 'ts_max'):
        compiled = compile_formula(f'{name}(x, 4)', {'x'})
        data = rows([1., 2., 3., 4., 5., 6.])
        baseline = compiled.evaluate(data)
        data[-1]['x'] = float.fromhex('0x0.0000000000001p-1022')
        future_changed = compiled.evaluate(data)
        assert all(future_changed[rid] == baseline[rid] for rid in list(baseline)[:-1])
