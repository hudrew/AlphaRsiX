"""Shared offline research checks, not a sandbox or production admission policy."""
import ast
from collections import defaultdict
import math

ALLOWED_CLASSIFICATIONS = frozenset({'SYNTHETIC', 'TRAIN'})

FORBIDDEN_IMPORTS = {
    'os', 'sys', 'subprocess', 'socket', 'http', 'urllib', 'requests',
    'pathlib', 'shutil', 'ctypes', 'importlib', 'pickle', 'builtins',
}
FORBIDDEN_CALLS = {'open', 'eval', 'exec', 'compile', '__import__', 'getattr', 'setattr', 'delattr'}
FORBIDDEN_ATTRS = {'bfill', 'backfill'}

IMMUTABLE_IDENTITY_KEYS = {
    'row_id', 'instrument_id', 'timeframe', 'feature_set',
    'bar_open_ms', 'bar_close_ms', 'signal_available_ms', 'max_input_available_ms',
    'decision_seq', 'h1_close_ms',
}


def static_safety_check(source_code: str):
    """Static inspection for common IO, dynamic execution and lookahead patterns in trusted code."""
    violations = []
    try:
        tree = ast.parse(source_code)
    except SyntaxError as exc:
        return dict(passed=False, violations=[f'SYNTAX_ERROR:{exc.msg}'])

    for node in ast.walk(tree):
        if isinstance(node, ast.Import):
            for alias in node.names:
                root_mod = alias.name.split('.')[0]
                if root_mod in FORBIDDEN_IMPORTS:
                    violations.append(f'FORBIDDEN_IMPORT:{root_mod}')
        elif isinstance(node, ast.ImportFrom):
            root_mod = (node.module or '').split('.')[0]
            if root_mod in FORBIDDEN_IMPORTS:
                violations.append(f'FORBIDDEN_IMPORT:{root_mod}')
        elif isinstance(node, ast.Call):
            if isinstance(node.func, ast.Name) and node.func.id in FORBIDDEN_CALLS:
                violations.append(f'FORBIDDEN_CALL:{node.func.id}')
            elif isinstance(node.func, ast.Attribute):
                attr = node.func.attr
                if attr in FORBIDDEN_ATTRS:
                    violations.append(f'FORBIDDEN_LOOKAHEAD_ATTR:{attr}')
                if attr == 'shift' and node.args:
                    arg0 = node.args[0]
                    if isinstance(arg0, ast.UnaryOp) and isinstance(arg0.op, ast.USub):
                        violations.append('FORBIDDEN_NEGATIVE_SHIFT')
                    elif isinstance(arg0, ast.Constant) and isinstance(arg0.value, (int, float)) and arg0.value < 0:
                        violations.append('FORBIDDEN_NEGATIVE_SHIFT')
    return dict(passed=len(violations) == 0, violations=sorted(set(violations)))


def _values_equal(a, b) -> bool:
    if type(a) is not type(b):
        if isinstance(a, (int, float)) and isinstance(b, (int, float)) and not isinstance(a, bool) and not isinstance(b, bool):
            if math.isnan(a) and math.isnan(b):
                return True
            return a == b
        return False
    if isinstance(a, float):
        return (math.isnan(a) and math.isnan(b)) or a == b
    if isinstance(a, dict):
        return a.keys() == b.keys() and all(_values_equal(a[k], b[k]) for k in a)
    if isinstance(a, (list, tuple)):
        return len(a) == len(b) and all(_values_equal(x, y) for x, y in zip(a, b))
    return a == b


def _perturb_row(row, flip_idx):
    out = dict(row)
    spike = 1e9 if (flip_idx % 2 == 0) else -1e9
    for k, v in row.items():
        if k in IMMUTABLE_IDENTITY_KEYS:
            continue
        if isinstance(v, bool):
            out[k] = not v
        elif isinstance(v, int):
            out[k] = -v if v != 0 else (1 if flip_idx % 2 == 0 else -1)
        elif isinstance(v, float):
            out[k] = spike
        elif isinstance(v, str):
            out[k] = 'HALT' if v != 'HALT' else 'LOW_VOL_RANGE'
    return out


def causal_perturbation_check(factor_fn, feature_rows, num_cutpoints=3, *, require_cutpoints=False):
    """09 §2.1 / AT19 automatic causal perturbation self-check.

    Picks up to `num_cutpoints` timestamps T per symbol, overwrites all feature columns for
    t > T with extreme adversarial spikes, re-runs `factor_fn`, and asserts bit-for-bit
    identical outputs for every row with t <= T.
    """
    by_symbol = defaultdict(list)
    for row in feature_rows:
        by_symbol[row['instrument_id']].append(row)

    cutpoints_checked = 0
    for symbol in sorted(by_symbol):
        rows = sorted(by_symbol[symbol], key=lambda r: (r['signal_available_ms'], r['decision_seq']))
        if len(rows) < 4 or rows[0]['signal_available_ms'] == rows[-1]['signal_available_ms']:
            if require_cutpoints:
                return dict(passed=False, cutpoints_checked=cutpoints_checked,
                            reason='INSUFFICIENT_CAUSAL_CUTPOINTS', instrument_id=symbol)
            continue
        baseline = factor_fn(rows)
        if not isinstance(baseline, dict):
            return dict(passed=False, cutpoints_checked=cutpoints_checked,
                        reason='INVALID_FACTOR_OUTPUT_TYPE')
        indices = sorted({max(1, min(len(rows) - 2, int(len(rows) * frac)))
                          for frac in (0.25, 0.50, 0.75)})[:num_cutpoints]
        if require_cutpoints and not any(rows[i]['signal_available_ms'] < rows[-1]['signal_available_ms']
                                         for i in indices):
            return dict(passed=False, cutpoints_checked=cutpoints_checked,
                        reason='INSUFFICIENT_CAUSAL_CUTPOINTS', instrument_id=symbol)
        for cut_idx in indices:
            cutoff_ms = rows[cut_idx]['signal_available_ms']
            if cutoff_ms == rows[-1]['signal_available_ms']:
                continue
            perturbed_rows = [
                _perturb_row(r, idx) if r['signal_available_ms'] > cutoff_ms else dict(r)
                for idx, r in enumerate(rows)
            ]
            perturbed_out = factor_fn(perturbed_rows)
            cutpoints_checked += 1
            for r in rows:
                if r['signal_available_ms'] <= cutoff_ms:
                    rid = r['row_id']
                    in_base = rid in baseline
                    in_pert = rid in perturbed_out
                    if in_base != in_pert or (in_base and not _values_equal(baseline[rid], perturbed_out[rid])):
                        return dict(
                            passed=False,
                            cutpoints_checked=cutpoints_checked,
                            reason='FUTURE_LEAKAGE_DETECTED',
                            first_leakage=dict(
                                instrument_id=symbol,
                                cutoff_ms=cutoff_ms,
                                leaked_row_id=rid,
                                leaked_signal_ms=r['signal_available_ms'],
                            ),
                        )
    if require_cutpoints and not cutpoints_checked:
        return dict(passed=False, cutpoints_checked=0, reason='INSUFFICIENT_CAUSAL_CUTPOINTS')
    return dict(passed=True, cutpoints_checked=cutpoints_checked, reason='')
