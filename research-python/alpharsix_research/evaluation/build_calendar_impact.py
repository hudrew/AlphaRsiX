"""Build a pinned, reviewed calendar impact table from actual releases and completed M1 bars."""
import argparse
import csv
import hashlib
import math
import os
from pathlib import Path
from statistics import median
import tempfile

from alpharsix_research.evaluation.fit_forecast_confidence import _json, _read, _require, _time, _token, SYMBOL, DIGEST

MINUTE = 60_000
KINDS = {"NFP", "CPI", "PCE", "FOMC", "ECB", "BOE", "BOJ", "PMI_GDP", "JOBS"}
MIN_EVENTS = 20
VERSION = "alpharsix-calendar-impact-v1"


def releases(doc, raw, symbols):
    _require(hashlib.sha256(raw).hexdigest() == doc.get("eventsSha256"), "event bytes differ")
    by_symbol = {symbol: [] for symbol in symbols}
    seen = set()
    for line in raw.splitlines():
        item = _json(line)
        event = _token(item.get("eventId"), "event ID")
        source = item.get("source")
        _require(source in ("OFFICIAL_RELEASE", "LICENSED_CALENDAR_ACTUAL"), "non-actual event source")
        ref = item.get("sourceUrl")
        _require(isinstance(ref, str) and ref.startswith("https://") and len(ref) <= 1024,
                 "missing release evidence reference")
        at = _time(item.get("eventUtcMs"))
        kind, ccy = item.get("category"), item.get("currency")
        _require(event not in seen and at % MINUTE == 0 and 0 < at < doc["cutoffUtcMs"]
                 and isinstance(ccy, str) and len(ccy) == 3 and ccy.isascii()
                 and ccy.isalpha() and ccy.isupper(), "invalid, duplicate or unaligned release")
        seen.add(event)
        affected = item.get("symbols")
        _require(isinstance(affected, list) and affected and len(affected) <= 24, "invalid event symbols")
        for symbol in {_token(x, "event symbol", SYMBOL) for x in affected} & symbols:
            by_symbol[symbol].append((at, kind if isinstance(kind, str) else "", ccy))
    return by_symbol


def windows(events, cutoff):
    ordered = sorted(events)
    for i, (at, kind, ccy) in enumerate(ordered):
        if kind not in KINDS or at + 60 * MINUTE > cutoff:
            continue
        if i and at - ordered[i - 1][0] < 75 * MINUTE:
            continue
        if i + 1 < len(ordered) and ordered[i + 1][0] - at < 75 * MINUTE:
            continue
        yield at, kind, ccy


def observations(path, expected_digest, selected):
    _require(path.is_file(), "bars must be a regular file")
    needed = {at + minute * MINUTE for at, _, _ in selected for minute in range(-14, 61)}
    kept, digest = {}, hashlib.sha256()
    previous = 0
    with path.open("rb") as data:
        first = data.readline(1024)
        digest.update(first)
        _require(first.decode("ascii").strip() == "closeUtcMs,open,high,low,close", "invalid M1 fields")
        while line := data.readline(1024):
            _require(len(line) < 1024 and data.tell() <= 512 * 1024 * 1024, "bar file exceeds limit")
            digest.update(line)
            stamp, o, h, l, c = next(csv.reader([line.decode("ascii")], strict=True))
            at = _time(int(stamp))
            _require(previous < at and at % MINUTE == 0, "bars must be UTC aligned, unique and sorted")
            previous = at
            hi, lo, op, close = map(float, (h, l, o, c))
            _require(all(math.isfinite(x) and x > 0 for x in (hi, lo, op, close))
                     and lo <= min(op, close) <= max(op, close) <= hi, "invalid OHLC")
            if at in needed:
                kept[at] = hi, lo
    _require(digest.hexdigest() == expected_digest, "M1 bytes differ")
    return kept


def calculate(selected, bars):
    groups = {}
    for at, kind, ccy in selected:
        rows = [bars.get(at + i * MINUTE) for i in range(-14, 61)]
        if None in rows:
            continue
        prior, post = rows[:15], rows[15:]
        prior_high, prior_low = max(p[0] for p in prior), min(p[1] for p in prior)
        out = groups.setdefault((kind, ccy), [])
        entry = []
        for n in (15, 60):
            hi, lo = max(p[0] for p in post[:n]), min(p[1] for p in post[:n])
            entry.extend((hi - lo, bool(hi > prior_high and lo < prior_low)))
        out.append(entry)
    return groups


def summarize(groups, symbol):
    for (kind, ccy), rows in sorted(groups.items()):
        n = len(rows)
        if n < MIN_EVENTS:
            continue
        row = {"symbol": symbol, "category": kind, "currency": ccy, "samples": n}
        for i, suffix in ((0, "15m"), (2, "1h")):
            ranges = sorted(r[i] for r in rows)
            row["median" + suffix] = median(ranges)
            row["p90" + suffix] = ranges[math.ceil(n * 0.90) - 1]
            row["dualSweeps" + suffix] = sum(r[i + 1] for r in rows)
        yield row


def build(review, events, bars_dir):
    raw = _read(review, 64 * 1024)
    doc = _json(raw)
    _require(doc.get("schema") == "alpharsix-calendar-impact-review-v1"
             and doc.get("approved") is True, "independent calendar evidence approval required")
    producer = _token(doc.get("producer"), "producer")
    reviewer = _token(doc.get("reviewer"), "reviewer")
    review_id = _token(doc.get("reviewId"), "review ID")
    _require(producer.casefold() != reviewer.casefold(), "reviewer must be independent")
    cutoff, reviewed = (_time(doc.get(k)) for k in ("cutoffUtcMs", "reviewedAtUtcMs"))
    _require(cutoff <= reviewed, "review cannot precede the evidence cutoff")
    inputs = doc.get("bars")
    _require(isinstance(inputs, dict) and 1 <= len(inputs) <= 24, "invalid M1 sources")
    symbols = {_token(k, "instrument", SYMBOL) for k in inputs}
    events_raw = _read(events, 8 * 1024 * 1024)
    _require(len(events_raw.splitlines()) <= 5000, "too many release events")
    by_symbol = releases(doc, events_raw, symbols)
    rows, hashes = [], {}
    for symbol in sorted(symbols):
        entry = inputs[symbol]
        _require(isinstance(entry, dict) and entry.get("source") == "BROKER_NATIVE_REAL",
                 "requires reviewed broker-native M1 data")
        digest = _token(entry.get("sha256"), "M1 digest", DIGEST)
        hashes[symbol] = digest
        selected = list(windows(by_symbol[symbol], cutoff))
        bars = observations(bars_dir / (symbol + ".csv"), digest, selected)
        rows.extend(summarize(calculate(selected, bars), symbol))
    _require(rows, "no reviewed category has enough complete, nonoverlapping event windows")
    return {"schema": VERSION, "cutoffUtcMs": cutoff, "reviewedAtUtcMs": reviewed,
            "reviewId": review_id, "reviewer": reviewer, "producer": producer,
            "source": "REVIEWED_BROKER_NATIVE_REAL", "reviewSha256": hashlib.sha256(raw).hexdigest(),
            "eventsSha256": doc["eventsSha256"], "barsSha256": hashes, "rows": rows}


def main():
    import json
    parser = argparse.ArgumentParser(description=__doc__)
    for arg in ("review", "events", "bars-dir", "output"):
        parser.add_argument("--" + arg, type=Path, required=True)
    args = parser.parse_args()
    try:
        target = args.output.resolve()
        _require(target.suffix == ".yaml" and not target.exists(), "output must be a new .yaml file")
        payload = (json.dumps(build(args.review, args.events, args.bars_dir), indent=2,
                              allow_nan=False) + "\n").encode()
        with tempfile.NamedTemporaryFile(dir=target.parent, delete=False) as tmp:
            name = Path(tmp.name)
            try:
                tmp.write(payload)
                tmp.flush()
                os.fsync(tmp.fileno())
                tmp.close()
                os.link(name, target)  # Atomic no-overwrite publication.
            finally:
                name.unlink(missing_ok=True)
        print("Review artifact SHA-256:", hashlib.sha256(payload).hexdigest())
    except (OSError, ValueError, csv.Error) as exc:
        parser.exit(2, f"calendar impact: {exc}\n")


if __name__ == "__main__":
    main()
