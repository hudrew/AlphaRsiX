"""Local byte validation for ALPHA-001 DEV replay inputs; not a provenance attestation."""
from dataclasses import dataclass
import hashlib
import hmac
import json
import os
from pathlib import Path
import re
import stat

from alpharsix_research.research_contracts import ALLOWED_CLASSIFICATIONS

SYMBOL_RE = re.compile(r'[A-Z0-9._-]{2,24}')
SHA256 = re.compile(r'[0-9a-f]{64}')
MAX_MANIFEST_BYTES = 4 * 1024 * 1024
SUPPORTED_FEE_MODELS = {'PER_LOT', 'BPS_OF_NOTIONAL'}


class InputContractError(ValueError):
    def __init__(self, code, filename=None):
        self.code = code
        self.filename = filename
        super().__init__(code if filename is None else f'{code}: {filename}')


@dataclass(frozen=True)
class ReplayManifest:
    document: dict
    raw: bytes
    sha256: str


def open_regular_file(path: Path):
    if not stat.S_ISREG(path.lstat().st_mode):
        raise OSError(f'not a regular file: {path.name}')
    flags = os.O_RDONLY | getattr(os, 'O_NOFOLLOW', 0) | getattr(os, 'O_NONBLOCK', 0)
    fd = os.open(path, flags | getattr(os, 'O_BINARY', 0))
    try:
        if not stat.S_ISREG(os.fstat(fd).st_mode):
            raise OSError(f'not a regular file: {path.name}')
        return os.fdopen(fd, 'rb')
    except BaseException:
        os.close(fd)
        raise


def _unique_keys(entries):
    result = {}
    for key, value in entries:
        if key in result:
            raise InputContractError('DUPLICATE_MANIFEST_KEY', 'manifest.json')
        result[key] = value
    return result


def read_manifest(root: Path, *, expected_sha256: str | None = None) -> ReplayManifest:
    if expected_sha256 is not None and (not isinstance(expected_sha256, str) or not SHA256.fullmatch(expected_sha256)):
        raise InputContractError('INVALID_EXPECTED_MANIFEST_SHA')
    try:
        if not stat.S_ISDIR(root.lstat().st_mode):
            raise InputContractError('INVALID_INPUT_DIRECTORY')
        with open_regular_file(root/'manifest.json') as stream:
            content = stream.read(MAX_MANIFEST_BYTES + 1)
    except FileNotFoundError as exc:
        raise InputContractError('MISSING_MANIFEST', 'manifest.json') from exc
    except OSError as exc:
        raise InputContractError('UNREADABLE_MANIFEST', 'manifest.json') from exc
    if len(content) > MAX_MANIFEST_BYTES:
        raise InputContractError('MANIFEST_TOO_LARGE', 'manifest.json')
    digest = hashlib.sha256(content).hexdigest()
    if expected_sha256 is not None and not hmac.compare_digest(expected_sha256, digest):
        raise InputContractError('MANIFEST_SHA_MISMATCH', 'manifest.json')
    try:
        doc = json.loads(content, object_pairs_hook=_unique_keys)
    except (UnicodeError, json.JSONDecodeError) as exc:
        raise InputContractError('INVALID_MANIFEST_JSON', 'manifest.json') from exc
    if not isinstance(doc, dict):
        raise InputContractError('INVALID_MANIFEST_SCHEMA', 'manifest.json')
    return ReplayManifest(doc, content, digest)


def replay_file_names(doc: dict) -> tuple[list[str], tuple[str, ...]]:
    if type(doc.get('schema')) is not int or doc['schema'] != 1:
        raise InputContractError('INVALID_MANIFEST_SCHEMA')
    split = doc.get('classification')
    if not isinstance(split, str) or split not in ALLOWED_CLASSIFICATIONS:
        raise InputContractError('NON_DEV_CLASSIFICATION')
    plan = doc.get('plan')
    symbols = plan.get('symbols') if isinstance(plan, dict) else None
    if not (isinstance(symbols, list) and symbols
            and all(isinstance(symbol, str) and SYMBOL_RE.fullmatch(symbol) for symbol in symbols)
            and len(set(symbols)) == len(symbols)):
        raise InputContractError('INVALID_SYMBOL_UNIVERSE')
    expected_scope = 'SINGLE_INSTRUMENT_PILOT' if len(symbols) == 1 else 'MULTI_SYMBOL_FAMILY'
    if doc.get('universe_scope', expected_scope) != expected_scope:
        raise InputContractError('INVALID_UNIVERSE_SCOPE')
    names = tuple(sorted({'labels.json', 'ledger.json'} |
                         {symbol+ext for symbol in symbols for ext in ('.bin', '.features.json')}))
    files = doc.get('files')
    if not isinstance(files, dict) or set(files) != set(names):
        raise InputContractError('UNEXPECTED_FILE_INVENTORY')
    for name in names:
        if not isinstance(files[name], str) or not SHA256.fullmatch(files[name]):
            raise InputContractError('INVALID_FILE_SHA', name)
    return symbols, names


def verify_replay_files(root: Path, manifest: ReplayManifest, names: tuple[str, ...]) -> None:
    for name in names:
        try:
            with open_regular_file(root/name) as stream:
                actual = hashlib.file_digest(stream, 'sha256').hexdigest()
        except FileNotFoundError as exc:
            raise InputContractError('MISSING_ARTIFACT', name) from exc
        except OSError as exc:
            raise InputContractError('UNREADABLE_ARTIFACT', name) from exc
        if not hmac.compare_digest(actual, manifest.document['files'][name]):
            raise InputContractError('ARTIFACT_SHA_MISMATCH', name)


def resolve_fx_spec(spec, plan, specs, account_ccy):
    quote_ccy = spec['quoteCurrency']
    if quote_ccy == account_ccy:
        return None, None
    fx_pairs = plan.get('fxPairs') or {}
    fx_sym = fx_pairs.get(quote_ccy) or plan.get('fxSymbol')
    if not fx_sym:
        raise ValueError(f"MISSING_FX: no FX pair configured for {spec['symbol']} ({quote_ccy}->{account_ccy})")
    if fx_sym not in specs:
        raise ValueError(f"MISSING_FX: missing FX spec {fx_sym} for {quote_ccy}->{account_ccy}")
    fx_spec = specs[fx_sym]
    valid_pair = (
        (fx_spec.get('baseCurrency') == account_ccy and fx_spec.get('quoteCurrency') == quote_ccy)
        or (fx_spec.get('baseCurrency') == quote_ccy and fx_spec.get('quoteCurrency') == account_ccy)
    )
    if not valid_pair:
        raise ValueError(f"MISSING_FX: invalid FX pair {fx_sym} for {quote_ccy}->{account_ccy}")
    return fx_sym, fx_spec


def prepare_input(root, *, expected_sha256=None):
    source = read_manifest(root, expected_sha256=expected_sha256)
    manifest = source.document
    symbols, names = replay_file_names(manifest)
    plan = manifest['plan']
    account_ccy = plan.get('accountCurrency') or 'USD'
    fee_model = plan.get('feeModel') or 'PER_LOT'
    if not isinstance(fee_model, str) or fee_model not in SUPPORTED_FEE_MODELS:
        raise InputContractError('UNSUPPORTED_FEE_MODEL')
    specs = manifest.get('specs')
    if not isinstance(specs, dict) or any(not isinstance(specs.get(symbol), dict) for symbol in symbols):
        raise InputContractError('MISSING_INSTRUMENT_SPEC')
    fx_bindings = {}
    for symbol in symbols:
        try:
            fx_sym, fx_spec = resolve_fx_spec(specs[symbol], plan, specs, account_ccy)
        except (KeyError, AttributeError, TypeError, ValueError) as exc:
            raise InputContractError('MISSING_FX' if 'MISSING_FX' in str(exc) else 'INVALID_INSTRUMENT_SPEC') from exc
        if fx_sym is not None and fx_sym + '.bin' not in names:
            raise InputContractError('MISSING_FX')
        fx_bindings[symbol] = (fx_sym, fx_spec)
    verify_replay_files(root, source, names)
    return source, symbols, names, account_ccy, fee_model, fx_bindings
