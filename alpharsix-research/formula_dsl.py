"""Small causal, numeric factor formula language; no dynamic Python execution."""
import ast
from collections import defaultdict
from dataclasses import dataclass
import math
from statistics import fmean, pstdev

from io_utils import sha256_text
from research_contracts import static_safety_check

_MAX_WINDOW = 256
_SERIES = frozenset(('delay', 'delta', 'ts_mean', 'ts_std', 'ts_zscore',
                     'ts_rank', 'ts_max', 'ts_min', 'ema'))
_ARITY = dict.fromkeys(_SERIES, 2) | dict(clip=3, sign=1, abs=1, safe_div=2, gate=2, and_mask=2)


def _number(value):
    if type(value) not in (int, float, bool):
        return None
    try:
        out = float(value)
    except OverflowError:
        return None
    return out if math.isfinite(out) else None


def _literal(node):
    if isinstance(node, ast.Constant) and type(node.value) in (int, float):
        return node.value
    if isinstance(node, ast.UnaryOp) and isinstance(node.op, (ast.USub, ast.UAdd)):
        if isinstance(node.operand, ast.Constant) and type(node.operand.value) in (int, float):
            return -node.operand.value if isinstance(node.op, ast.USub) else node.operand.value
    return None


def _parse(node, columns, depth=1):
    if depth > 4:
        raise ValueError('FORMULA_DEPTH_EXCEEDED')
    literal = _literal(node)
    if literal is not None:
        if _number(literal) is None:
            raise ValueError('INVALID_FORMULA_NUMBER')
        canonical = int(literal) if float(literal).is_integer() and abs(literal) <= 2**53 else literal
        return ('number', canonical), 1
    if isinstance(node, ast.Name) and node.id in columns:
        return ('column', node.id), 0
    if not isinstance(node, ast.Call) or not isinstance(node.func, ast.Name) or node.keywords:
        raise ValueError('FORMULA_NODE_NOT_ALLOWED')
    name = node.func.id
    if name not in _ARITY or len(node.args) != _ARITY[name]:
        raise ValueError('FORMULA_OPERATOR_NOT_ALLOWED')
    if name in _SERIES:
        window = _literal(node.args[1])
        minimum = 1 if name in ('delay', 'delta') else 2
        if type(window) is not int or not minimum <= window <= _MAX_WINDOW:
            raise ValueError('INVALID_CAUSAL_WINDOW')
    args = [_parse(arg, columns, depth + 1) for arg in node.args]
    return (name, *(tree for tree, _ in args)), sum(n for _, n in args)


def _aggregate(name, values):
    current = values[-1]
    if name == 'ts_rank':
        less = sum(v < current for v in values)
        equal = values.count(current)
        return (less + (equal - 1) / 2) / (len(values) - 1)
    if name == 'ts_zscore':
        std = pstdev(values)
        return (current - fmean(values)) / std if std else None
    return {'ts_mean': fmean, 'ts_std': pstdev, 'ts_max': max, 'ts_min': min}[name](values)


def _series(name, values, w):
    if name == 'delay':
        return [None] * min(w, len(values)) + values[:max(0, len(values) - w)]
    if name == 'delta':
        return [None if i < w or v is None or values[i-w] is None else _number(v - values[i-w])
                for i, v in enumerate(values)]
    out = []
    alpha = 2 / (w + 1)
    weights = ((1 - alpha) ** (w - 1),) + tuple(alpha * (1 - alpha) ** j for j in range(w - 2, -1, -1))
    for i in range(len(values)):
        window = values[max(0, i-w+1):i+1]
        result = None
        if len(window) == w and None not in window:
            try:
                result = (math.fsum(v * weight for v, weight in zip(window, weights, strict=True))
                          if name == 'ema' else _aggregate(name, window))
            except (ArithmeticError, ValueError):
                pass
        out.append(_number(result))
    return out


def _point(name, args):
    if name == 'and_mask':
        return None if None in args else float(all(v > 0 for v in args))
    if name == 'gate':
        return args[1] if args[0] is not None and args[0] > 0 else None
    if None in args:
        return None
    a, *rest = args
    if name == 'clip':
        low, high = rest
        return min(max(a, low), high) if low <= high else None
    if name == 'safe_div':
        return _number(a / rest[0]) if rest[0] != 0 else None
    return abs(a) if name == 'abs' else float((a > 0) - (a < 0))


def _evaluate(tree, rows):
    name, *args = tree
    if name == 'number':
        return [float(args[0])] * len(rows)
    if name == 'column':
        return [_number(row.get(args[0])) for row in rows]
    if name in _SERIES:
        return _series(name, _evaluate(args[0], rows), args[1][1])
    return [_point(name, values) for values in zip(*(_evaluate(arg, rows) for arg in args), strict=True)]


@dataclass(frozen=True)
class CompiledFormula:
    factor_ast_hash: str
    _tree: tuple
    dof: int

    def evaluate(self, rows):
        """Evaluate each instrument separately in chronological decision order."""
        groups, seen = defaultdict(list), set()
        for row in rows:
            rid = row['row_id']
            if rid in seen:
                raise ValueError('DUPLICATE_FORMULA_ROW')
            seen.add(rid)
            groups[row['instrument_id']].append(row)
        out = {}
        for group in groups.values():
            group.sort(key=lambda row: (row['signal_available_ms'], row['decision_seq']))
            out.update(zip((row['row_id'] for row in group), _evaluate(self._tree, group), strict=True))
        return out


def compile_formula(formula, allowed_columns):
    """Validate safe expression syntax and return its stable semantic hash."""
    if not isinstance(formula, str) or not 0 < len(formula) <= 512:
        raise ValueError('INVALID_FORMULA_LENGTH')
    formula = formula.strip()
    safety = static_safety_check(formula)
    if not safety['passed']:
        raise ValueError('STATIC_FORMULA_SAFETY_VIOLATION')
    try:
        tree = ast.parse(formula, mode='eval').body
    except SyntaxError as exc:
        raise ValueError('INVALID_FORMULA_SYNTAX') from exc
    canonical, dof = _parse(tree, frozenset(allowed_columns))
    if dof > 4:
        raise ValueError('FORMULA_DOF_EXCEEDED')
    return CompiledFormula(sha256_text(repr(canonical)), canonical, dof)
