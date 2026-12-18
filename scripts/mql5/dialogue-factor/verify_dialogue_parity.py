#!/usr/bin/env python3
"""Compare nonempty synthetic signal streams in order; not an evidence or trading release gate."""
import argparse
import csv
import hashlib
import io
import json
import os
import tempfile
import pathlib
import re
import sys

HEADER = ["source_index", "utcMs", "band", "direction", "thresholdCents"]
ROW_CAP = 100_000
BYTE_CAP = 8 * 1024 * 1024
NATURAL = re.compile(r"(?:0|[1-9][0-9]{0,18})\Z")


def read(path):
    p = pathlib.Path(path)
    if p.is_symlink() or not p.is_file() or p.stat().st_size > BYTE_CAP:
        raise ValueError("expected a regular bounded parity CSV")
    result = []
    raw = load_bytes(p)
    with io.StringIO(raw.decode("ascii"), newline="") as f:
        rows = csv.reader(f, strict=True)
        if next(rows, None) != HEADER:
            raise ValueError("unexpected parity header")
        for row in rows:
            if len(result) >= ROW_CAP or len(row) != len(HEADER):
                raise ValueError("oversized or malformed parity rows")
            index, timestamp, band, direction, threshold = row
            if any(not NATURAL.fullmatch(value) for value in (index, timestamp, threshold)):
                raise ValueError("noncanonical numeric precision")
            index, timestamp, threshold = map(int, (index, timestamp, threshold))
            if (index >= ROW_CAP or not 0 < timestamp <= 2**63 - 1 - 60_000 or
                    not 1 <= threshold <= 10_000 or band not in {"LOW", "MID", "HIGH"} or
                    direction not in {"LONG", "SHORT"}):
                raise ValueError("parity row outside supported bounds")
            if result and (index <= result[-1][0] or timestamp < result[-1][1] or threshold != result[-1][-1]):
                raise ValueError("duplicate or out-of-order trigger, or mixed frozen thresholds")
            result.append((index, timestamp, band, direction, threshold))
    if not result:
        raise ValueError("empty streams cannot establish parity coverage")
    return result, hashlib.sha256(raw).hexdigest()


def compare(expected, actual):
    if len(expected) != len(actual):
        raise ValueError(f"trigger count differs: Java {len(expected)} / MQL5 {len(actual)}")
    for i, (reference, candidate) in enumerate(zip(expected, actual), 1):
        if reference != candidate:
            raise ValueError(f"trigger row {i} differs: Java {reference!r} / MQL5 {candidate!r}")


def load_bytes(path):
    path = pathlib.Path(path)
    if path.is_symlink() or not path.is_file():
        raise ValueError("expected regular parity artifact")
    with path.open("rb") as source:
        data = source.read(BYTE_CAP + 1)
    if len(data) > BYTE_CAP:
        raise ValueError("parity artifact exceeds byte limit")
    return data


def report(expected, reference_hash, candidate_hash, args):
    if args.observation not in (5, 10) or args.outcome not in (10, 30):
        raise ValueError("specify the frozen observation/outcome periods")
    if args.quote_age_ms is None or not 100 <= args.quote_age_ms <= 2000:
        raise ValueError("specify the frozen quote-age limit")
    if args.band not in ("LOW", "MID", "HIGH"):
        raise ValueError("a review receipt requires one frozen band")
    if any(row[2] != args.band for row in expected):
        raise ValueError("signal list does not match the frozen band")
    sources = pathlib.Path(__file__).resolve().parent
    path = pathlib.Path(args.report)
    data = {
        "schema": "ALPHARSIX_DIALOGUE_PARITY_V1",
        "evidenceKind": "UNSIGNED_CSV_COMPARISON_ONLY",
        "matched": True,
        "events": len(expected),
        "mismatches": 0,
        "frozen": {"observationSeconds": args.observation, "outcomeSeconds": args.outcome,
                   "thresholdCents": expected[0][-1], "quoteAgeMs": args.quote_age_ms, "band": args.band},
        "templateSha256": hashlib.sha256(load_bytes(sources / "DialogueFactor.mqh")).hexdigest(),
        "testerSha256": hashlib.sha256(load_bytes(sources / "DialogueFactorTester.mq5")).hexdigest(),
        "referenceCsvSha256": reference_hash,
        "candidateCsvSha256": candidate_hash,
    }
    with tempfile.TemporaryDirectory(prefix=".dialogue-parity-", dir=path.absolute().parent) as stage:
        candidate = pathlib.Path(stage) / "report.json"
        candidate.write_text(json.dumps(data, ensure_ascii=True, sort_keys=True) + "\n", encoding="ascii")
        os.link(candidate, path)
    print("UNSIGNED_COMPARISON_REPORT_WRITTEN; human verification of Tester origin is still required")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("java_reference")
    parser.add_argument("mql5_tester_result")
    parser.add_argument("--report", help="new unsigned comparison JSON; never an approval")
    parser.add_argument("--observation", type=int)
    parser.add_argument("--outcome", type=int)
    parser.add_argument("--quote-age-ms", type=int)
    parser.add_argument("--band")
    args = parser.parse_args()
    try:
        if pathlib.Path(args.java_reference).samefile(args.mql5_tester_result):
            raise ValueError("reference and tester result must be separate files")
        expected, reference_hash = read(args.java_reference)
        actual, candidate_hash = read(args.mql5_tester_result)
        compare(expected, actual)
        if args.report:
            report(expected, reference_hash, candidate_hash, args)
    except (OSError, ValueError, csv.Error) as error:
        print(f"PARITY_REJECTED: {error}", file=sys.stderr)
        return 1
    print(f"SYNTHETIC_SIGNAL_PARITY_MATCH rows={len(expected)}; not admitted trading evidence")
    return 0


if __name__ == "__main__":
    sys.exit(main())
