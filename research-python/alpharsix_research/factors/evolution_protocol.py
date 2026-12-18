"""Typed, offline-first proposal boundary. The provider receives no market data."""
import ast
import json
from dataclasses import dataclass
from enum import StrEnum
import math
import os
import re
from queue import Empty, Queue
from threading import Lock, Thread
from types import MappingProxyType
from urllib.parse import urlsplit
from urllib.request import HTTPRedirectHandler, Request, build_opener

from alpharsix_research.factors.formula_dsl import compile_formula

_ID = re.compile(r'[A-Za-z0-9][A-Za-z0-9_-]{0,63}')
_PARAM = re.compile(r'[a-z][a-z0-9_]{0,31}')
_UNSAFE_TEXT = re.compile(r'(?i)holdout|\bblind\b|[\\/]|\d{3,}|[<>]')
_DIRECTIONS = frozenset(('BOTH', 'LONG_ONLY', 'SHORT_ONLY'))
_FAMILIES = frozenset(('momentum', 'reversal', 'volatility', 'cross_symbol',
                      'trend', 'mean_reversion', 'microstructure'))
_MAX_BYTES = 16_384
_REQUEST_SLOT = Lock()


class ReflectionLesson(StrEnum):
    FAIL_SINGLE_SYMBOL = 'FAIL_SINGLE_SYMBOL'
    FAIL_STRESS_SLIPPAGE = 'FAIL_STRESS_SLIPPAGE'
    FAIL_HIGH_CORR = 'FAIL_HIGH_CORR'
    FAIL_TOP5_DEPENDENCY = 'FAIL_TOP5_DEPENDENCY'
    FAIL_CAUSAL_LEAK = 'FAIL_CAUSAL_LEAK'
    FAIL_DOF_EXCEEDED = 'FAIL_DOF_EXCEEDED'
    PROMOTED_CANDIDATE = 'PROMOTED_CANDIDATE'


def _id(value):
    return isinstance(value, str) and _ID.fullmatch(value) is not None


def _finite(value):
    return type(value) in (int, float) and abs(value) <= 1e12 and math.isfinite(value)


@dataclass(frozen=True)
class ProposalPacket:
    campaign_id: str
    generation: int
    parent_trial_id: str | None
    family: str
    economic_hypothesis: str
    dsl_formula: str
    params: dict
    direction_mode: str

    def __post_init__(self):
        if not _id(self.campaign_id) or self.parent_trial_id is not None and not _id(self.parent_trial_id):
            raise ValueError('INVALID_PROPOSAL_ID')
        if type(self.generation) is not int or not 0 <= self.generation <= 100_000:
            raise ValueError('INVALID_PROPOSAL_GENERATION')
        if not _id(self.family) or not isinstance(self.direction_mode, str) or self.direction_mode not in _DIRECTIONS:
            raise ValueError('INVALID_PROPOSAL_FAMILY_OR_DIRECTION')
        hypothesis = self.economic_hypothesis
        if (not isinstance(hypothesis, str) or not 1 <= len(hypothesis.strip()) <= 200
                or any(ord(c) < 32 for c in hypothesis) or _UNSAFE_TEXT.search(hypothesis)):
            raise ValueError('UNSAFE_PROPOSAL_HYPOTHESIS')
        if (not isinstance(self.dsl_formula, str) or not 1 <= len(self.dsl_formula.strip()) <= 512
                or _UNSAFE_TEXT.search(self.dsl_formula)):
            raise ValueError('UNSAFE_PROPOSAL_FORMULA')
        if not isinstance(self.params, dict) or len(self.params) > 4 or any(
                not isinstance(k, str) or not _PARAM.fullmatch(k) or not _finite(v)
                for k, v in self.params.items()):
            raise ValueError('INVALID_PROPOSAL_PARAMS')
        object.__setattr__(self, 'params', MappingProxyType(dict(self.params)))

    @classmethod
    def from_dict(cls, obj):
        if not isinstance(obj, dict) or set(obj) != set(cls.__dataclass_fields__):
            raise ValueError('INVALID_PROPOSAL_SCHEMA')
        return cls(**obj)

    def to_dict(self):
        result = dict(vars(self))
        result['params'] = dict(self.params)
        return result


@dataclass(frozen=True)
class EvaluationReceipt:
    proposal: ProposalPacket
    per_symbol: dict
    cumulative_trials: int
    dsr: float | None = None
    corrected_p: float | None = None
    disposition: str = 'HUMAN_REVIEW_ONLY'

    def __post_init__(self):
        if not isinstance(self.proposal, ProposalPacket) or self.disposition != 'HUMAN_REVIEW_ONLY':
            raise ValueError('INVALID_RECEIPT_DISPOSITION')
        if type(self.cumulative_trials) is not int or self.cumulative_trials < 1:
            raise ValueError('INVALID_RECEIPT_TRIAL_COUNT')
        if any(v is not None and (not _finite(v) or not 0 <= v <= 1) for v in (self.dsr, self.corrected_p)):
            raise ValueError('INVALID_RECEIPT_PROBABILITY')
        if not isinstance(self.per_symbol, dict):
            raise ValueError('INVALID_RECEIPT_SYMBOLS')
        frozen = {}
        for symbol, metrics in self.per_symbol.items():
            if not isinstance(symbol, str) or not re.fullmatch(r'[A-Z0-9._-]{1,24}', symbol) or not isinstance(metrics, dict):
                raise ValueError('INVALID_RECEIPT_SYMBOL')
            if any(not isinstance(k, str) or not _PARAM.fullmatch(k) or (v is not None and not _finite(v))
                   for k, v in metrics.items()):
                raise ValueError('INVALID_RECEIPT_METRICS')
            frozen[symbol] = MappingProxyType(dict(metrics))
        object.__setattr__(self, 'per_symbol', MappingProxyType(frozen))

    def to_dict(self):
        return dict(proposal=self.proposal.to_dict(), per_symbol={s: dict(m) for s, m in self.per_symbol.items()},
                    cumulative_trials=self.cumulative_trials, dsr=self.dsr, corrected_p=self.corrected_p,
                    disposition=self.disposition)


def _canonical_provider_formula(formula, columns):
    canonical = compile_formula(formula, columns).canonical_formula
    # Periods are structural; other literals must be bounded dimensionless constants.
    tree = ast.parse(canonical, mode='eval')
    periods = {id(n.args[1]) for n in ast.walk(tree) if isinstance(n, ast.Call)
               and n.func.id in {'delay', 'delta', 'ts_mean', 'ts_std', 'ts_zscore',
                                 'ts_rank', 'ts_max', 'ts_min', 'ema'}}
    for node in ast.walk(tree):
        if isinstance(node, ast.Constant) and id(node) not in periods and abs(node.value) > 5:
            raise ValueError('UNSAFE_PROVIDER_ATTEMPT_LITERAL')
    return canonical


def _provider_attempt(entry, columns):
    if not isinstance(entry, dict) or set(entry) != {'formula', 'direction_mode', 'lesson_tags'}:
        raise ValueError('INVALID_PROVIDER_ATTEMPT')
    formula, direction, lessons = (entry[k] for k in ('formula', 'direction_mode', 'lesson_tags'))
    if not isinstance(lessons, (tuple, list)) or len(lessons) > len(ReflectionLesson):
        raise ValueError('INVALID_PROVIDER_ATTEMPT_TAGS')
    tags = [ReflectionLesson(tag).value for tag in lessons]
    if formula is None and direction is None and tags:
        return dict(formula=None, direction_mode=None, lesson_tags=tags)
    if not isinstance(direction, str) or direction not in _DIRECTIONS:
        raise ValueError('INVALID_PROVIDER_ATTEMPT')
    return dict(formula=_canonical_provider_formula(formula, columns), direction_mode=direction, lesson_tags=tags)


def provider_projection(family, columns, lessons, safe_columns, *, parent_formula: str | None = None, recent_attempts=None):
    """Project only independently trusted feature names and enumerated tags."""
    if not isinstance(family, str) or family not in _FAMILIES:
        raise ValueError('UNSUPPORTED_PROVIDER_FAMILY')
    columns = sorted(set(columns))
    if not 1 <= len(columns) <= 32 or not set(columns) <= frozenset(safe_columns) or any(
            not _PARAM.fullmatch(col) or _UNSAFE_TEXT.search(col) for col in columns):
        raise ValueError('UNSAFE_PROVIDER_COLUMNS')
    tags = [ReflectionLesson(tag).value for tag in lessons[-8:]]
    projected = dict(family=family, allowed_columns=columns, lesson_tags=tags)
    if parent_formula is not None:
        projected['parent_formula'] = _canonical_provider_formula(parent_formula, columns)
    if recent_attempts is not None and not isinstance(recent_attempts, list):
        raise ValueError('INVALID_PROVIDER_ATTEMPT_HISTORY')
    attempts = []
    for entry in (recent_attempts or ())[-4:]:
        try:
            attempts.append(_provider_attempt(entry, columns))
        except (ValueError, TypeError):
            # Corrupt/legacy history must not leak or poison the next proposal.
            continue
    if attempts:
        projected['recent_attempts'] = attempts
    return projected


class _NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, *_args, **_kwargs):
        return None


def _strict_json(data):
    def keys(pairs):
        obj = dict(pairs)
        if len(obj) != len(pairs):
            raise ValueError('DUPLICATE_PROVIDER_JSON_KEY')
        return obj
    return json.loads(data, object_pairs_hook=keys)


def _provider_settings():
    if any(os.getenv(key, '').strip().lower() not in ('', '0', 'false', 'no')
           for key in ('UV_OFFLINE', 'ALPHA_OFFLINE')):
        raise RuntimeError('LLM_PROPOSER_OFFLINE')
    base = os.getenv('ALPHARSIX_LLM_BASE_URL', '').rstrip('/')
    model = os.getenv('ALPHARSIX_LLM_MODEL', '')
    api_key = os.getenv('ALPHARSIX_LLM_API_KEY', '')
    url = urlsplit(base)
    if (url.scheme != 'https' or not url.hostname or url.netloc != (url.hostname if not url.port else
             f'{url.hostname}:{url.port}') or url.query or url.fragment
             or not re.fullmatch(r'[A-Za-z0-9._:/-]{1,100}', model)
             or not 1 <= len(api_key) <= 4096 or not api_key.isascii()
             or any(ord(c) < 33 or ord(c) > 126 for c in api_key)):
        raise ValueError('INVALID_LLM_PROPOSER_SETTINGS')
    try:
        timeout = float(os.getenv('ALPHARSIX_LLM_TIMEOUT_SEC', '15'))
    except ValueError:
        raise ValueError('INVALID_LLM_PROPOSER_SETTINGS') from None
    if not math.isfinite(timeout) or not 1 <= timeout <= 60:
        raise ValueError('INVALID_LLM_PROPOSER_SETTINGS')
    return base + '/chat/completions', model, api_key, timeout


def _provider_response(url, model, key, projection, timeout):
    msg = 'Return JSON with economic_hypothesis, dsl_formula, params and direction_mode. '
    msg += ('Use allowed columns and only causal delay/delta, ts_mean/std/zscore/rank/max/min, '
            'ema, clip, sign, abs, safe_div, gate and and_mask; no code or data requests. '
            'Direction is BOTH, LONG_ONLY, or SHORT_ONLY. Use params.threshold between 0.001 and 5. When parent or recent attempts are present, '
            'use their lesson tags to make a targeted change. Non-period constants must be between -5 and 5. '
            'Do not repeat earlier formulas exactly.')
    payload = dict(model=model, max_tokens=384, temperature=0,
                   messages=[dict(role='system', content=msg),
                             dict(role='user', content=json.dumps(projection, sort_keys=True))],
                   response_format={'type': 'json_object'})
    request = Request(url, data=json.dumps(payload).encode(),
                      headers={'Authorization': 'Bearer ' + key, 'Content-Type': 'application/json'})
    if not _REQUEST_SLOT.acquire(blocking=False):
        raise RuntimeError('LLM_PROPOSER_BUSY')
    outcome = Queue(maxsize=1)

    def fetch():
        try:
            with build_opener(_NoRedirect()).open(request, timeout=timeout) as response:
                raw = response.read(_MAX_BYTES + 1)
            if len(raw) > _MAX_BYTES:
                raise ValueError('LLM_PROPOSER_RESPONSE_TOO_LARGE')
            outcome.put((True, _strict_json(_strict_json(raw)['choices'][0]['message']['content'])))
        except (OSError, ValueError, KeyError, IndexError, TypeError, RecursionError):
            # Never echo provider bodies, credentials, or endpoint information.
            outcome.put((False, None))
        finally:
            _REQUEST_SLOT.release()

    worker = Thread(target=fetch, daemon=True)
    try:
        worker.start()
    except RuntimeError:
        _REQUEST_SLOT.release()
        raise RuntimeError('LLM_PROPOSER_FAILED') from None
    try:
        success, result = outcome.get(timeout=timeout)
    except Empty:
        raise RuntimeError('LLM_PROPOSER_TIMEOUT') from None
    if not success:
        raise RuntimeError('LLM_PROPOSER_FAILED')
    return result


def propose_llm(*, campaign_id, generation, parent_trial_id, family, columns, lessons, safe_columns,
                parent_formula: str | None = None, recent_attempts=None):
    """Opt-in proposal; no retries, external samples, or provider-controlled identities."""
    url, model, key, timeout = _provider_settings()
    projection = provider_projection(family, columns, lessons, safe_columns,
                                     parent_formula=parent_formula, recent_attempts=recent_attempts)
    obj = _provider_response(url, model, key, projection, timeout)
    if not isinstance(obj, dict) or set(obj) != {'economic_hypothesis', 'dsl_formula', 'params', 'direction_mode'}:
        raise ValueError('INVALID_PROVIDER_PROPOSAL_SCHEMA')
    packet = ProposalPacket(campaign_id, generation, parent_trial_id, family, **obj)
    _canonical_provider_formula(packet.dsl_formula, projection['allowed_columns'])
    return packet
