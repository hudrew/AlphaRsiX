from __future__ import annotations

import re
from dataclasses import dataclass

from alpharsix_rsi.domain.schemas import Mql5AuditReport, Mql5AuditViolation

_COMMENT_PATTERN = re.compile(r"//[^\n]*|/\*[\s\S]*?\*/")
_STRING_PATTERN = re.compile(r'"(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\])*\'')

_TOKEN_SPEC = re.compile(
    r"""
    (?P<STRING>"(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*')
    | (?P<PREPROC>\#[A-Za-z_]\w*)
    | (?P<NUMBER>\d+(?:\.\d+)?)
    | (?P<IDENT>[A-Za-z_]\w*)
    | (?P<OP>==|!=|>=|<=|&&|\|\||[><=+\-*/%()])
    | (?P<PUNCT>[;,{}\[\]])
    """,
    re.VERBOSE,
)

_RESTRICTED_EXEC_APIS: frozenset[str] = frozenset(
    {
        "OrderSend",
        "OrderSendAsync",
        "OrderModify",
        "OrderDelete",
        "PositionClose",
        "PositionModify",
        "CTrade",
    }
)
_RESTRICTED_ESCAPE_APIS: frozenset[str] = frozenset(
    {
        "webrequest",
        "shellexecute",
        "shellexecutea",
        "shellexecutew",
        "fileopen",
        "filewrite",
        "filedelete",
        "sendftp",
        "sendmail",
        "terminalclose",
        "expertremove",
        "globalvariableset",
    }
)
_ALLOWED_SLOT_INCLUDES: frozenset[str] = frozenset(
    {
        "../core/featureextractor.mqh",
        "../core/alphatypes.mqh",
        "alphaparams.mqh",
        "alphaentryfilter.mqh",
        "alphaexitrule.mqh",
    }
)
_INCLUDE_PATH_RE = re.compile(r'#include\s+[<"]([^>"]+)[>"]', re.IGNORECASE)
_BAR_SHIFT_ARG_INDEX: dict[str, int] = {
    "iClose": 2,
    "iOpen": 2,
    "iHigh": 2,
    "iLow": 2,
    "iTime": 2,
    "CopyBuffer": 2,
    "CopyRates": 2,
    "iHighest": 4,
    "iLowest": 4,
}
_MACRO_RESTRICTED_LOWER: frozenset[str] = frozenset(
    {
        *(k.lower() for k in _RESTRICTED_EXEC_APIS),
        *_RESTRICTED_ESCAPE_APIS,
        *(k.lower() for k in _BAR_SHIFT_ARG_INDEX),
    }
)
_PRICE_IDENT_NAMES: frozenset[str] = frozenset({"Bid", "Ask", "Close"})
_PRICE_CALL_NAMES: frozenset[str] = frozenset({"iClose", "iOpen", "iHigh", "iLow", "SymbolInfoDouble"})
_CMP_OPS: frozenset[str] = frozenset({"==", "!=", ">=", "<=", ">", "<"})


@dataclass(frozen=True)
class _Token:
    kind: str
    value: str
    line: int


def _strip_comments_preserve_lines(source: str) -> str:
    """Remove // and /* */ comments while preserving newline offsets for accurate line reporting."""
    return _COMMENT_PATTERN.sub(lambda m: "\n" * m.group(0).count("\n"), source)


def _tokenize(cleaned: str) -> list[_Token]:
    tokens: list[_Token] = []
    line = 1
    last_pos = 0
    for m in _TOKEN_SPEC.finditer(cleaned):
        line += cleaned.count("\n", last_pos, m.start())
        last_pos = m.start()
        kind = m.lastgroup or "UNKNOWN"
        tokens.append(_Token(kind=kind, value=m.group(0), line=line))
    return tokens


def _parse_call_args(tokens: list[_Token], lparen_idx: int) -> tuple[list[list[_Token]], int]:
    """Parse balanced parenthesized argument list starting at '(' -> (args, closing_rparen_idx)."""
    args: list[list[_Token]] = []
    cur: list[_Token] = []
    depth = 0
    i = lparen_idx
    n = len(tokens)
    while i < n:
        tok = tokens[i]
        if tok.value == "(":
            depth += 1
            if depth > 1:
                cur.append(tok)
        elif tok.value == ")":
            depth -= 1
            if depth == 0:
                if cur or args:
                    args.append(cur)
                return args, i
            cur.append(tok)
        elif tok.value == "," and depth == 1:
            args.append(cur)
            cur = []
        else:
            cur.append(tok)
        i += 1
    if cur:
        args.append(cur)
    return args, n - 1


def _strip_outer_parens(expr: list[_Token]) -> list[_Token]:
    out = list(expr)
    while len(out) >= 2 and out[0].value == "(" and out[-1].value == ")":
        depth = 0
        wraps_all = True
        for idx, tok in enumerate(out):
            if tok.value == "(":
                depth += 1
            elif tok.value == ")":
                depth -= 1
                if depth == 0 and idx < len(out) - 1:
                    wraps_all = False
                    break
        if wraps_all:
            out = out[1:-1]
        else:
            break
    return out


def _eval_int_expr(expr: list[_Token], const_ints: dict[str, int]) -> int | None:
    """Evaluate simple integer constant/alias/parenthesized/unary/additive expressions."""
    core = _strip_outer_parens(expr)
    if not core:
        return None
    if len(core) == 1:
        tok = core[0]
        if tok.kind == "NUMBER":
            try:
                return int(float(tok.value))
            except ValueError:
                return None
        if tok.kind == "IDENT" and tok.value in const_ints:
            return const_ints[tok.value]
        return None
    if len(core) == 2 and core[0].value in ("-", "+"):
        sub = _eval_int_expr(core[1:], const_ints)
        if sub is None:
            return None
        return -sub if core[0].value == "-" else sub
    # Handle simple binary + / - at depth 0
    depth = 0
    for idx in range(len(core) - 1, 0, -1):
        v = core[idx].value
        if v == ")":
            depth += 1
        elif v == "(":
            depth -= 1
        elif depth == 0 and v in ("+", "-"):
            left = _eval_int_expr(core[:idx], const_ints)
            right = _eval_int_expr(core[idx + 1 :], const_ints)
            if left is not None and right is not None:
                return left + right if v == "+" else left - right
    return None


def _is_safe_shift_wrapper(expr: list[_Token]) -> bool:
    core = _strip_outer_parens(expr)
    return (
        len(core) >= 3
        and core[0].kind == "IDENT"
        and core[0].value == "AlphaSafeShift"
        and core[1].value == "("
    )


def _is_abs_price_literal(tok: _Token) -> bool:
    if tok.kind != "NUMBER":
        return False
    try:
        return float(tok.value) >= 100.0
    except ValueError:
        return False


def _expr_is_price_ref(expr: list[_Token], price_aliases: set[str]) -> bool:
    core = _strip_outer_parens(expr)
    if not core:
        return False
    if len(core) == 1 and core[0].kind == "IDENT":
        return core[0].value in _PRICE_IDENT_NAMES or core[0].value in price_aliases
    if len(core) >= 3 and core[0].kind == "IDENT" and core[1].value == "(":
        fn = core[0].value
        if fn in ("iClose", "iOpen", "iHigh", "iLow"):
            return True
        if fn == "SymbolInfoDouble":
            joined = " ".join(t.value for t in core)
            return "SYMBOL_BID" in joined or "SYMBOL_ASK" in joined or "SYMBOL_LAST" in joined
    return False


def audit_mql5_slot_source(source: str) -> Mql5AuditReport:
    """Layer 2 lexical/AST static auditor for evolvable Slots/*.mqh files."""
    cleaned = _strip_comments_preserve_lines(source or "")
    tokens = _tokenize(cleaned)
    violations: list[Mql5AuditViolation] = []
    seen: set[tuple[str, int]] = set()

    def _add(rule_id: str, line: int, message: str) -> None:
        key = (rule_id, line)
        if key not in seen:
            seen.add(key)
            violations.append(
                Mql5AuditViolation(rule_id=rule_id, severity="ERROR", line=line, message=message)
            )

    # Pass 1: Preprocessor directives (#import, #define) & simple integer/macro/price alias tracking
    const_ints: dict[str, int] = {}
    price_aliases: set[str] = set()
    lines_raw = cleaned.splitlines()
    for line_no, raw_line in enumerate(lines_raw, start=1):
        stripped = raw_line.strip()
        if not stripped.startswith("#"):
            continue
        low = stripped.lower()
        if low.startswith("#import") and not low.startswith("#import\n") and low != "#import":
            _add("NO_DLL_IMPORT", line_no, "External #import directives (DLL/EX5) are strictly forbidden under the zero-DLL redline.")
        if low.startswith("#include"):
            inc_m = _INCLUDE_PATH_RE.search(stripped)
            if inc_m:
                inc_raw = inc_m.group(1).strip().replace("\\", "/")
                inc_low = inc_raw.lower()
                is_abs = inc_raw.startswith("/") or bool(re.match(r"^[a-zA-Z]:", inc_raw))
                if is_abs or ".." in inc_low.split("/") and inc_low not in _ALLOWED_SLOT_INCLUDES or inc_low not in _ALLOWED_SLOT_INCLUDES:
                    _add(
                        "NO_PATH_TRAVERSAL_INCLUDE",
                        line_no,
                        f"Disallowed or path-traversing #include '{inc_raw}' in evolvable slot.",
                    )
        if low.startswith("#define"):
            parts = stripped.split(None, 2)
            if len(parts) >= 3:
                macro_name = parts[1].split("(", 1)[0].strip()
                macro_body = parts[2].strip()
                if macro_name.lower() == "alphasafeshift":
                    _add(
                        "NO_MACRO_OBFUSCATION",
                        line_no,
                        "Preprocessor macro must not redefine AlphaSafeShift guardrail wrapper.",
                    )
                body_tokens = _tokenize(macro_body)
                for bt in body_tokens:
                    if bt.kind == "IDENT" and bt.value.lower() in _MACRO_RESTRICTED_LOWER:
                        _add(
                            "NO_MACRO_OBFUSCATION",
                            line_no,
                            f"Preprocessor macro '{macro_name}' aliases restricted API '{bt.value}'.",
                        )
                        break
                val = _eval_int_expr(body_tokens, const_ints)
                if val is not None:
                    const_ints[macro_name] = val
                if _expr_is_price_ref(body_tokens, price_aliases):
                    price_aliases.add(macro_name)

    # Pass 2: Track simple local variable assignments (int/long shift vars & double price aliases)
    n = len(tokens)
    i = 0
    while i < n:
        tok = tokens[i]
        # Track: [const] int|long|double var = <expr>;
        if (
            tok.kind == "IDENT"
            and tok.value in ("int", "long", "short", "uint", "double", "float")
            and i + 2 < n
            and tokens[i + 1].kind == "IDENT"
            and tokens[i + 2].value == "="
        ):
            var_name = tokens[i + 1].value
            j = i + 3
            rhs: list[_Token] = []
            while j < n and tokens[j].value not in (";", ","):
                rhs.append(tokens[j])
                j += 1
            if tok.value in ("int", "long", "short", "uint"):
                val = _eval_int_expr(rhs, const_ints)
                if val is not None:
                    const_ints[var_name] = val
            elif _expr_is_price_ref(rhs, price_aliases):
                price_aliases.add(var_name)
        i += 1

    # Pass 3: AST/token walk for forbidden APIs, bar shift analysis, bidirectional price checks, unbounded loops
    i = 0
    while i < n:
        tok = tokens[i]
        if tok.kind == "IDENT":
            ident = tok.value
            low = ident.lower()

            # 3a. Forbidden order execution
            if ident in _RESTRICTED_EXEC_APIS:
                _add(
                    "NO_SLOT_ORDER_EXEC",
                    tok.line,
                    f"Order execution '{ident}' is locked to immutable Core/ and forbidden in Slots/.",
                )

            # 3b. Forbidden external/file escape calls
            if low in _RESTRICTED_ESCAPE_APIS and i + 1 < n and tokens[i + 1].value == "(":
                _add(
                    "NO_EXTERNAL_ESCAPE",
                    tok.line,
                    f"External network/OS/file escape call '{ident}' is forbidden in evolvable slots.",
                )

            # 3c. Bar shift lookahead / unclosed shift=0 / non-constant unguarded shift
            if ident in _BAR_SHIFT_ARG_INDEX and i + 1 < n and tokens[i + 1].value == "(":
                args, _ = _parse_call_args(tokens, i + 1)
                shift_idx = _BAR_SHIFT_ARG_INDEX[ident]
                if len(args) > shift_idx:
                    shift_expr = args[shift_idx]
                    shift_line = shift_expr[0].line if shift_expr else tok.line
                    if not _is_safe_shift_wrapper(shift_expr):
                        eval_shift = _eval_int_expr(shift_expr, const_ints)
                        if eval_shift is not None:
                            if eval_shift < 0:
                                _add(
                                    "NO_LOOKAHEAD_NEGATIVE_SHIFT",
                                    shift_line,
                                    f"Negative bar shift ({eval_shift}) detected in {ident} (lookahead bias).",
                                )
                            elif eval_shift == 0:
                                _add(
                                    "NO_UNCLOSED_BAR_SHIFT_ZERO",
                                    shift_line,
                                    f"Unclosed current bar access (shift=0) detected in {ident}; use shift >= 1.",
                                )
                        else:
                            _add(
                                "NO_UNCLOSED_BAR_SHIFT_ZERO",
                                shift_line,
                                f"Unprovable non-constant bar shift in {ident}; wrap with AlphaSafeShift(s) or use constant >= 1.",
                            )

            # 3d. Unbounded loops: while(true), while(1), for(;;)
            if ident == "while" and i + 1 < n and tokens[i + 1].value == "(":
                cond_args, _ = _parse_call_args(tokens, i + 1)
                cond_toks = _strip_outer_parens(cond_args[0]) if cond_args else []
                if len(cond_toks) == 1 and cond_toks[0].value.lower() in ("true", "1"):
                    _add(
                        "NO_UNBOUNDED_LOOP",
                        tok.line,
                        "Unbounded while(true)/while(1) loop is forbidden in evolvable slots.",
                    )
            if ident == "for" and i + 1 < n and tokens[i + 1].value == "(":
                # Check for(;;) pattern
                j = i + 2
                depth = 1
                inner: list[_Token] = []
                while j < n and depth > 0:
                    if tokens[j].value == "(":
                        depth += 1
                    elif tokens[j].value == ")":
                        depth -= 1
                        if depth == 0:
                            break
                    inner.append(tokens[j])
                    j += 1
                if len(inner) == 2 and inner[0].value == ";" and inner[1].value == ";":
                    _add(
                        "NO_UNBOUNDED_LOOP",
                        tok.line,
                        "Unbounded for(;;) loop is forbidden in evolvable slots.",
                    )

        # 3e. Bidirectional absolute price comparison: <price_expr> <cmp> <num>=100 OR <num>=100 <cmp> <price_expr>
        if tok.kind == "OP" and tok.value in _CMP_OPS:
            # Extract left operand tokens (up to previous separator/operator)
            left_end = i
            left_start = i - 1
            depth = 0
            while left_start >= 0:
                lv = tokens[left_start].value
                if lv == ")":
                    depth += 1
                elif lv == "(":
                    if depth == 0:
                        break
                    depth -= 1
                elif depth == 0 and (
                    tokens[left_start].kind == "PUNCT"
                    or lv in ("&&", "||", "==", "!=", ">=", "<=", ">", "<", "=", "return", "if")
                ):
                    break
                left_start -= 1
            left_expr = tokens[left_start + 1 : left_end]

            # Extract right operand tokens
            right_start = i + 1
            right_end = right_start
            depth = 0
            while right_end < n:
                rv = tokens[right_end].value
                if rv == "(":
                    depth += 1
                elif rv == ")":
                    if depth == 0:
                        break
                    depth -= 1
                elif depth == 0 and (
                    tokens[right_end].kind == "PUNCT"
                    or rv in ("&&", "||", "==", "!=", ">=", "<=", ">", "<", "=")
                ):
                    break
                right_end += 1
            right_expr = tokens[right_start:right_end]

            left_core = _strip_outer_parens(left_expr)
            right_core = _strip_outer_parens(right_expr)
            if (
                _expr_is_price_ref(left_core, price_aliases)
                and len(right_core) == 1
                and _is_abs_price_literal(right_core[0])
            ) or (
                _expr_is_price_ref(right_core, price_aliases)
                and len(left_core) == 1
                and _is_abs_price_literal(left_core[0])
            ):
                _add(
                    "NO_ABSOLUTE_PRICE_HARDCODE",
                    tok.line,
                    "Absolute price level hardcoding detected; use dimensionless ATR/EMA ratios instead.",
                )

        i += 1

    violations.sort(key=lambda v: (v.line, v.rule_id))
    return Mql5AuditReport(passed=len(violations) == 0, violations=violations)
