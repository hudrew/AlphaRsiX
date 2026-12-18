"""Small causal, numeric factor formula language; no dynamic Python execution."""
import ast
from collections import defaultdict, deque
from dataclasses import dataclass
import math
import sys
from statistics import fmean, pstdev

from alpharsix_research.io_utils import sha256_text
from alpharsix_research.research_contracts import static_safety_check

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


def _extrema(values, w, maximum):
    """A monotonic queue with first-occurrence tie behavior (including signed zero)."""
    candidates = deque()
    missing = -w
    output = []
    for i, value in enumerate(values):
        if candidates and candidates[0] <= i - w:
            candidates.popleft()
        if value is None:
            missing = i
        else:
            while candidates and (value > values[candidates[-1]] if maximum else value < values[candidates[-1]]):
                candidates.pop()
            candidates.append(i)
        output.append(values[candidates[0]] if i >= w - 1 and i - missing >= w else None)
    return output


def _rounded_stdev(n, d):
    # Round to odd before conversion to binary64 (same rounding as statistics.pstdev).
    if n == 0:
        return 0.0
    shift = (n.bit_length() - d.bit_length() - 109) // 2
    if shift >= 0:
        d <<= 2 * shift
    else:
        n <<= -2 * shift
    root = math.isqrt(n // d)
    root |= root * root * d != n
    return (root << shift) if shift >= 0 else root / (1 << -shift)


def _moment(name, total, squares, denominator, window_size, current):
    # Like fmean: round the exact total before dividing by the sample count.
    mean = total / denominator / window_size if name != 'ts_std' else None
    if name == 'ts_mean':
        return mean
    # Integer arithmetic preserves low-order variation even at large offsets.
    numerator = window_size * squares - total * total
    std = float(_rounded_stdev(numerator, (denominator * window_size) ** 2))
    return std if name == 'ts_std' else (current - mean) / std if std else None


def _moments(name, values, w):
    denominator = 1
    scale = 1
    history = deque()
    # fsum can overflow an intermediate subtotal even when the final total fits.
    # Use exactly its old behavior for such extreme windows.
    extreme_limit = sys.float_info.max / (2 * w)
    extreme = missing = -w
    total = square_sum = 0
    include_squares = name != 'ts_mean'
    out = []
    for i, value in enumerate(values):
        leave = i - w
        n, d = value.as_integer_ratio() if value is not None else (0, 1)
        exponent = d.bit_length()
        if exponent > scale:
            shift = exponent - scale
            total <<= shift
            square_sum <<= 2 * shift
            scale, denominator = exponent, d
        history.append((n, exponent))
        incoming = n << (scale - exponent)
        outgoing = 0
        if leave >= 0:
            old_n, old_exponent = history.popleft()
            outgoing = old_n << (scale - old_exponent)
        total += incoming - outgoing
        if include_squares:
            square_sum += (incoming - outgoing) * (incoming + outgoing)
        if value is None:
            missing = i
        elif abs(value) >= extreme_limit:
            extreme = i
        result = None
        if i >= w - 1 and i - missing >= w:
            try:
                result = (_aggregate(name, values[leave+1:i+1]) if i - extreme < w
                          else _moment(name, total, square_sum, denominator, w, value))
            except (ArithmeticError, ValueError):
                pass
        out.append(_number(result))
    return out


def _series(name, values, w):
    if name == 'delay':
        return [None] * min(w, len(values)) + values[:max(0, len(values) - w)]
    if name == 'delta':
        return [None if i < w or v is None or values[i-w] is None else _number(v - values[i-w])
                for i, v in enumerate(values)]
    if name in ('ts_max', 'ts_min'):
        return _extrema(values, w, name == 'ts_max')
    if name in ('ts_mean', 'ts_std', 'ts_zscore'):
        return _moments(name, values, w)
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


def _render(tree):
    name, *args = tree
    if name in ('number', 'column'):
        return str(args[0])
    return f"{name}({', '.join(_render(arg) for arg in args)})"


@dataclass(frozen=True)
class CompiledFormula:
    factor_ast_hash: str
    _tree: tuple
    dof: int

    @property
    def canonical_formula(self):
        return _render(self._tree)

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
