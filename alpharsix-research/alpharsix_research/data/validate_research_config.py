"""Offline precheck for a restricted YAML subset: block mappings/lists and simple flow lists.

Use double quotes for strings with punctuation or spaces. Anchors, aliases, tags,
multiline scalars, flow mappings (except {}), and duplicate keys are rejected.
"""
import argparse
import datetime as dt
from decimal import Decimal
import hashlib
import json
from pathlib import Path
import re

from alpharsix_research.data.ingest_ticks import SOURCE_ADAPTERS, SUPPORTED_CLOCKS, _detect_delimiter, get_source_adapter
from alpharsix_research.data.research_symbols import SYMBOL

MAX_BYTES = 1024 * 1024
KEY = re.compile(r"([A-Za-z][A-Za-z0-9_-]*):(?: +(.+))?$")

PLACEHOLDER = re.compile(r"\b(?:REVIEW|TODO|PLACEHOLDER)(?:\b|_)", re.I)
CALENDARS = {"NY_17_V2", "UTC_22_V2", "UTC_00", "UTC_00_V2"}
TYPES = {"SPOT", "FUTURES", "EQUITY", "ETF", "PERP", "CFD"}
DAYS = "MONDAY TUESDAY WEDNESDAY THURSDAY FRIDAY SATURDAY SUNDAY".split()


def snapshot(path):
    if path.is_symlink() or not path.is_file():
        raise ValueError(f"Expected regular file: {path.name}")
    with path.open("rb") as f:
        data = f.read(MAX_BYTES + 1)
    if not data or len(data) > MAX_BYTES:
        raise ValueError(f"Invalid configuration size: {path.name}")
    return data


def _scalar(s):
    if s in ("true", "false", "null"):
        return {"true": True, "false": False, "null": None}[s]
    if s == "{}":
        return {}
    if s.startswith("[") and s.endswith("]"):
        contents = s[1:-1].strip()
        return [_scalar(x.strip()) for x in contents.split(",")] if contents else []
    if re.fullmatch(r"-?(?:0|[1-9][0-9]*)", s):
        return int(s)
    if re.fullmatch(r"-?(?:0|[1-9][0-9]*)\.[0-9]+", s):
        return Decimal(s)
    if s.startswith('"'):
        val = json.loads(s)
        if isinstance(val, str):
            return val
    if re.fullmatch(r"[A-Za-z][A-Za-z0-9_.-]*", s):
        return s
    raise ValueError(f"Unsupported YAML scalar: {s[:60]}")


def parse_config(data):
    rows = []
    document_started = False
    for n, raw in enumerate(data.decode("utf-8").splitlines(), 1):
        # Strip comments only outside double-quoted strings.
        parts = re.findall(r'"(?:[^"\\]|\\.)*"|[^"#]+|#.*|."', raw)
        clean = "".join(p for p in parts[:next((i for i,p in enumerate(parts) if p.startswith("#")), len(parts))]).rstrip()
        if not clean.strip():
            continue
        # Jackson may emit a single document-start marker before its mapping.
        if clean == "---" and not rows and not document_started:
            document_started = True
            continue
        if "\t" in clean:
            raise ValueError(f"Unsupported indentation on line {n}")
        indent = len(clean) - len(clean.lstrip(" "))
        if indent % 2 or indent > 16:
            raise ValueError(f"Unsupported indentation on line {n}")
        val = clean[indent:]
        if val.startswith("- ") and KEY.fullmatch(val[2:]):
            rows.extend(((indent, "-", n), (indent + 2, val[2:], n)))
        else:
            rows.append((indent, val, n))

    def sequence_item(value):
        return value == "-" or value.startswith("- ")

    def block(i, indent):
        if i >= len(rows) or rows[i][0] != indent:
            raise ValueError("Missing YAML block")
        is_list = sequence_item(rows[i][1])
        obj = [] if is_list else {}
        while i < len(rows) and rows[i][0] == indent:
            _, value, n = rows[i]
            if is_list and not sequence_item(value):
                # An indentless sequence ends when the parent mapping resumes.
                if KEY.fullmatch(value):
                    break
                raise ValueError(f"Mixed sequence/mapping on line {n}")
            i += 1
            if is_list:
                if value == "-":
                    child, i = block(i, indent + 2)
                elif value.startswith("- "):
                    child = _scalar(value[2:])
                else:
                    raise ValueError(f"Mixed sequence/mapping on line {n}")
                obj.append(child)
                continue
            match = KEY.fullmatch(value)
            if not match or match[1] in obj:
                raise ValueError(f"Unsupported or duplicate YAML key on line {n}")
            if match[2] is None:
                child_indent = indent + 2
                if i < len(rows) and rows[i][0] == indent and sequence_item(rows[i][1]):
                    child_indent = indent
                obj[match[1]], i = block(i, child_indent)
            else:
                obj[match[1]] = _scalar(match[2])
        return obj, i

    doc, count = block(0, 0)
    if count != len(rows) or not isinstance(doc, dict):
        raise ValueError("Expected an unambiguous mapping")
    return doc


def read_config(path):
    return parse_config(snapshot(path))


def _placeholders(value, prefix):
    if isinstance(value, dict):
        for k, v in value.items():
            yield from _placeholders(v, f"{prefix}.{k}")
    elif isinstance(value, list):
        for i, item in enumerate(value):
            yield from _placeholders(item, f"{prefix}[{i}]")
    elif isinstance(value, str) and PLACEHOLDER.search(value):
        yield prefix


def _json(raw):
    def pairs(values):
        obj = dict(values)
        if len(obj) != len(values):
            raise ValueError("Duplicate proof key")
        return obj
    return json.loads(raw, object_pairs_hook=pairs)


def _utc(ms):
    return dt.datetime.fromtimestamp(ms / 1000, dt.timezone.utc)


def _clock_sample(path, clock, fmt):
    edges, count, last_bid, last_ask = {}, 0, None, None
    if path.is_symlink() or not path.is_file() or path.stat().st_size > 32 * 1024 * 1024:
        raise ValueError("Expected regular sample of at most 32 MiB")
    if clock not in SUPPORTED_CLOCKS or (fmt != "mt5" and clock != "UTC"):
        raise ValueError("External clock samples require UTC; MT5 requires a supported clock")
    adapter = get_source_adapter(fmt)
    with path.open(encoding="utf-8-sig", newline="") as f:
        header = f.readline(4097)
        delimiter = _detect_delimiter(header)
        if (len(header) > 4096 or not adapter.is_header(header)
                or not header.strip()):
            raise ValueError("Expected the selected ingest format's header")
        while line := f.readline(4097):
            count += 1
            if count > 200000 or len(line) > 4096:
                raise ValueError("Clock sample exceeded row or line limit")
            parsed = adapter.parse_line(line, delimiter, clock, last_bid, last_ask)
            if parsed.status != "OK" or parsed.utc_ms is None:
                raise ValueError(f"Invalid clock sample tick at row {count}")
            last_bid, last_ask = parsed.bid, parsed.ask
            ts = _utc(parsed.utc_ms)
            season = "winter" if ts.month in (1, 2) else ("summer" if ts.month in (6, 7, 8) else None)
            if season and ts.weekday() in (0, 4):
                key = (season, ts.date())
                operation = min if ts.weekday() == 0 else max
                edges[key] = operation(ts, edges.get(key, ts))
        if count == 0:
            raise ValueError("No clock sample rows")
    return {"status": "DIAGNOSTIC_ONLY", "clock": clock, "sample_format": fmt, "sample_rows": count,
            "utc_hours": {season: {day: sorted({v.hour for (k, _), v in edges.items()
                                                 if k == season and v.weekday() == wd})
                                    for day, wd in (("monday_first", 0), ("friday_last", 4))}
                          for season in ("winter", "summer")},
            "note": "Partial samples do not attest venue opens, closes or broker clock."}


def validate(args):
    ib, pb = snapshot(args.instruments), snapshot(args.plan)
    instruments, plan = parse_config(ib), parse_config(pb)
    errors = [f"Placeholder: {p}" for p in (*_placeholders(instruments, "instruments"), *_placeholders(plan, "plan"))]
    spec_sha, plan_sha = [hashlib.sha256(b).hexdigest() for b in (ib, pb)]
    symbols = plan.get("symbols")
    configured = instruments.get("instruments")
    if not isinstance(configured, list) or not all(isinstance(x, dict) and isinstance(x.get("symbol"), str)
                                                    for x in configured):
        raise ValueError("Expected instruments list with symbol mappings")
    listed = [x["symbol"] for x in configured]
    if (not isinstance(symbols, list) or not symbols or
            not all(isinstance(s, str) and SYMBOL.fullmatch(s) for s in symbols)
            or len(set(symbols)) != len(symbols) or not set(symbols) <= set(listed)
            or len(set(listed)) != len(listed)):
        errors.append("Invalid symbols or missing/duplicate instrument specifications")
    for key, allowed in (("clock", SUPPORTED_CLOCKS), ("calendar", CALENDARS), ("instrumentType", TYPES),
                         ("feeModel", {"PER_LOT", "BPS_OF_NOTIONAL"})):
        value = plan.get(key)
        if not isinstance(value, str) or value not in allowed:
            errors.append(f"Invalid or missing {key}")
    if plan.get("feeModel") == "BPS_OF_NOTIONAL":
        fee = plan.get("feeBps")
        if type(fee) not in (int, Decimal) or fee < 0:
            errors.append("BPS_OF_NOTIONAL requires explicit nonnegative feeBps")
    for item in configured:
        if not isinstance(symbols, list) or item["symbol"] not in symbols:
            continue
        fields = {"pipSize": True, "contractSize": True, "maxAbsoluteSpreadPips": True,
                  "defaultSlippageNormalPips": False, "defaultSlippageStressPips": False}
        if plan.get("feeModel") == "PER_LOT":
            fields["commissionPerLotUsd"] = False
        for key, positive in fields.items():
            val = item.get(key)
            if type(val) not in (int, Decimal) or val < 0 or (positive and val == 0):
                errors.append(f"Missing or invalid {item['symbol']}.{key}")
        normal, stress = (item.get(k) for k in ("defaultSlippageNormalPips", "defaultSlippageStressPips"))
        if type(normal) in (int, Decimal) and type(stress) in (int, Decimal) and stress < normal:
            errors.append(f"Stress slippage below normal for {item['symbol']}")
    flag = plan.get("requireExplicitFinancingOnRollover", False)
    if type(flag) is not bool:
        errors.append("requireExplicitFinancingOnRollover must be boolean")
    if flag:
        for key in ("financingLongPerLotPerDayUsd", "financingShortPerLotPerDayUsd"):
            if type(plan.get(key)) not in (int, Decimal):
                errors.append(f"Missing explicit finite {key}")
        if plan.get("financingTripleDay") not in DAYS:
            errors.append("Invalid financingTripleDay")
    lo, hi = args.train_start_ms, args.train_end_ms
    proof = _json(snapshot(args.proof)) if args.proof else None
    if args.proof:
        if not isinstance(proof, dict):
            raise ValueError("Expected proof JSON object")
        for key, expected in (("clock", plan.get("clock")), ("calendar", plan.get("calendar")),
                              ("instrument_type", plan.get("instrumentType")), ("spec_sha256", spec_sha)):
            if proof.get(key) != expected:
                errors.append(f"Proof mismatch: {key}")
        if not isinstance(symbols, list) or proof.get("symbol") not in symbols or proof.get("split") != "TRAIN":
            errors.append("Proof is not a TRAIN proof for a plan symbol")
        if (lo is None and hi is None):
            lo, hi = proof.get("start_ms"), proof.get("end_ms")
        elif (lo, hi) != (proof.get("start_ms"), proof.get("end_ms")):
            errors.append("Proof interval differs from requested TRAIN window")
    years = set()
    closures = plan.get("marketClosures", [])
    if not isinstance(closures, list):
        errors.append("Invalid marketClosures list")
    else:
        intervals = []
        for entry in closures:
            a, b = (entry.get(k) if isinstance(entry, dict) else None for k in ("startMs", "endMs"))
            if type(a) is not int or type(b) is not int or not 0 < a < b:
                errors.append("Invalid closure startMs/endMs")
                continue
            intervals.append((a, b))
            years.add(_utc(a).year)
        ordered = sorted(intervals)
        if any(b > c for (_, b), (c, _) in zip(ordered, ordered[1:])):
            errors.append("Overlapping market closures")
    if lo is not None or hi is not None or args.proof:
        if type(lo) is not int or type(hi) is not int or not 0 < lo < hi:
            errors.append("Expected explicit nonempty TRAIN interval")
        else:
            missing = set(range(_utc(lo).year, _utc(hi - 1).year + 1)) - years
            if missing:
                errors.append(f"Missing closure entries for TRAIN years: {sorted(missing)}")
    diagnostic = (_clock_sample(args.sample_ticks, args.clock or plan.get("clock"), args.sample_format)
                  if args.sample_ticks else None)
    return dict(status="INVALID" if errors else "VALID", errors=errors, symbols=symbols,
                spec_sha256=spec_sha, plan_sha256=plan_sha, clock_verification=diagnostic,
                calendar_note="Closure year presence is not broker-calendar attestation.")


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--instruments", type=Path, required=True)
    parser.add_argument("--plan", type=Path, required=True)
    parser.add_argument("--proof", type=Path)
    parser.add_argument("--train-start-ms", type=int)
    parser.add_argument("--train-end-ms", type=int)
    parser.add_argument("--sample-ticks", type=Path)
    parser.add_argument("--sample-format", choices=sorted(SOURCE_ADAPTERS), default="mt5")
    parser.add_argument("--clock", choices=sorted(SUPPORTED_CLOCKS))
    try:
        report = validate(parser.parse_args(argv))
    except (OSError, ValueError, KeyError, OverflowError) as exc:
        report = {"status": "INVALID", "errors": [str(exc)]}
    print(json.dumps(report, sort_keys=True))
    return 0 if report["status"] == "VALID" else 2


if __name__ == "__main__":
    raise SystemExit(main())
