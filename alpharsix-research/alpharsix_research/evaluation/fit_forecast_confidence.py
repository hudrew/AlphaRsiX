"""Fit a review-only, monotonic confidence map from separately reviewed real OOS evidence."""
from __future__ import annotations

import argparse
import hashlib
import json
import math
import os
from pathlib import Path
import re
import stat
import tempfile


MIN_TOTAL = 100
MIN_PER_BIN = 20
MIN_BINS = 3
MAX_BYTES = 16 * 1024 * 1024
MAX_HORIZON_MS = 7 * 24 * 60 * 60_000
TOKEN = re.compile(r"[A-Za-z0-9][A-Za-z0-9_.:-]{0,95}")
DIGEST = re.compile(r"[0-9a-f]{64}")
SYMBOL = re.compile(r"[A-Z0-9][A-Z0-9._-]{1,23}")


def _require(ok: bool, message: str) -> None:
    if not ok:
        raise ValueError(message)


def _read(path: Path, limit: int) -> bytes:
    _require(stat.S_ISREG(path.stat().st_mode), "evidence must be a regular file")
    with path.open("rb") as src:
        data = src.read(limit + 1)
    _require(0 < len(data) <= limit, "evidence file empty or too large")
    return data


def _unique(pairs: list[tuple]) -> dict:
    out = {}
    for key, value in pairs:
        _require(key not in out, "duplicate JSON key")
        out[key] = value
    return out


def _json(data: bytes) -> dict:
    obj = json.loads(data.decode("utf-8"), object_pairs_hook=_unique)
    _require(isinstance(obj, dict), "JSON object required")
    return obj


def _token(value: object, field: str, pattern: re.Pattern = TOKEN) -> str:
    _require(isinstance(value, str) and bool(pattern.fullmatch(value)), f"invalid {field}")
    return value


def _time(value: object) -> int:
    _require(type(value) is int and 0 < value < 2**63, "invalid UTC millisecond timestamp")
    return value


def _window(manifest: dict, field: str) -> tuple[int, int]:
    values = manifest.get(field)
    _require(isinstance(values, list) and len(values) == 2, f"missing {field} window")
    start, end = map(_time, values)
    _require(start < end, f"invalid {field} window")
    return start, end


def _isotonic(rows: list[tuple[int, int, int]]) -> list[dict]:
    # The pool-adjacent-violators algorithm, using exact integer comparisons.
    pools = []
    for index, count, hits in rows:
        pools.append([index, index, count, hits, [(index, count, hits)]])
        while len(pools) > 1 and pools[-2][3] * pools[-1][2] > pools[-1][3] * pools[-2][2]:
            right = pools.pop()
            left = pools[-1]
            left[1] = right[1]
            left[2] += right[2]
            left[3] += right[3]
            left[4].extend(right[4])
    return [
        {"bin": index, "observations": count, "hits": hits, "mappedConfidence": pool[3] / pool[2]}
        for pool in pools for index, count, hits in pool[4]
    ]


def fit(manifest_path: Path, observations_path: Path) -> dict:
    manifest_bytes = _read(manifest_path, 64 * 1024)
    manifest = _json(manifest_bytes)
    _require(manifest.get("schema") == "alpharsix-confidence-oos-review-v1",
             "unrecognized independent review schema")
    _require(manifest.get("split") == "OOS" and manifest.get("source") == "BROKER_NATIVE_REAL",
             "requires independently reviewed broker-native OOS evidence")
    _require(manifest.get("approved") is True, "independent evidence approval required")
    review_id = _token(manifest.get("reviewId"), "review ID")
    reviewer = _token(manifest.get("reviewer"), "reviewer")
    producer = _token(manifest.get("producer"), "producer")
    _require(reviewer.casefold() != producer.casefold(), "reviewer must differ from evidence producer")
    symbol = _token(manifest.get("symbol"), "symbol", SYMBOL)
    model_source = _token(manifest.get("modelSource"), "model source")
    confidence_source = _token(manifest.get("confidenceSource"), "confidence source")
    reviewed_at = _time(manifest.get("reviewedAtUtcMs"))
    train = _window(manifest, "trainUtcMs")
    oos = _window(manifest, "oosUtcMs")
    holdout = _window(manifest, "holdoutUtcMs")
    horizon = manifest.get("horizonMs")
    _require(type(horizon) is int and 60_000 <= horizon <= MAX_HORIZON_MS, "invalid evaluation horizon")
    _require(train[1] + horizon <= oos[0] and oos[1] + horizon <= holdout[0],
             "training, calibration OOS and sealed holdout require a horizon-sized embargo")
    _require(reviewed_at >= oos[1], "independent review predates the OOS coverage")
    expected_hash = _token(manifest.get("observationsSha256"), "observations SHA-256", DIGEST)
    payload = _read(observations_path, MAX_BYTES)
    _require(hashlib.sha256(payload).hexdigest() == expected_hash, "observations SHA-256 mismatch")

    rows: list[tuple[int, int, int, bool]] = []
    seen: set[str] = set()
    for line in payload.splitlines():
        _require(0 < len(line) <= 1024, "invalid OOS row length")
        row = _json(line)
        record_id = _token(row.get("forecastId"), "forecast ID", DIGEST)
        _require(record_id not in seen, "duplicate OOS forecast ID")
        seen.add(record_id)
        start = _time(row.get("createdAtUtcMs"))
        end = _time(row.get("maturityUtcMs"))
        _require(end - start == horizon and oos[0] <= start < end <= oos[1], "row outside registered OOS/evaluation horizon")
        _require(row.get("costVerified") is True and row.get("source") == "BROKER_NATIVE_REAL"
                 and row.get("symbol") == symbol and row.get("modelSource") == model_source
                 and row.get("confidenceSource") == confidence_source,
                 "row lacks verified costs or matches a different evidence cohort")
        p = row.get("confidence")
        hit = row.get("hit")
        _require(type(p) in (float, int) and 0 <= p <= 1 and math.isfinite(p)
                 and type(hit) is bool, "invalid OOS confidence or observed hit flag")
        rows.append((start, end, min(9, int(p * 10)), hit))
    rows.sort()
    _require(len(rows) >= MIN_TOTAL, f"insufficient OOS observations (need {MIN_TOTAL})")
    previous = oos[0]
    counts = [0] * 10
    hits = [0] * 10
    for start, end, bin_index, hit in rows:
        _require(start >= previous, "overlapping OOS forecast windows")
        previous = end
        counts[bin_index] += 1
        hits[bin_index] += hit
    supported = [(index, n, hits[index]) for index, n in enumerate(counts) if n >= MIN_PER_BIN]
    _require(len(supported) >= MIN_BINS and sum(r[1] for r in supported) >= MIN_TOTAL,
             "insufficient supported bins/samples; do not extrapolate")
    supported_hits = sum(r[2] for r in supported)
    _require(0 < supported_hits < sum(r[1] for r in supported), "supported OOS bins require both outcomes")

    return {
        "schema": "alpharsix-confidence-calibration-v1", "active": False, "reviewOnly": True,
        "method": "PAVA_ON_DECILES", "unmappedBins": "UNAVAILABLE",
        "observationsSha256": expected_hash,
        "reviewManifestSha256": hashlib.sha256(manifest_bytes).hexdigest(),
        "reviewId": review_id, "symbol": symbol, "modelSource": model_source,
        "confidenceSource": confidence_source, "horizonMs": horizon,
        "oosUtcMs": list(oos), "totalObservations": len(rows),
        "bins": _isotonic(supported),
    }


def _publish(output: Path, fit_result: dict) -> None:
    _require(output.suffix.lower() in {".yml", ".yaml"}, "output must be a new YAML file")
    lines = []
    for key, value in fit_result.items():
        if key == "bins":
            lines.append("bins:")
            lines.extend(f"  - {json.dumps(row, allow_nan=False, separators=(',', ': '))}" for row in value)
        else:
            lines.append(f"{key}: {json.dumps(value, allow_nan=False)}")
    # Hard-link installation cannot silently replace an existing calibration or evidence file.
    with tempfile.NamedTemporaryFile(mode="w", encoding="utf-8", newline="\n",
                                     dir=output.parent, prefix=".confidence-", delete=False) as temp:
        stage = Path(temp.name)
        try:
            temp.write("\n".join(lines) + "\n")
            temp.flush()
            os.fsync(temp.fileno())
            temp.close()
            os.link(stage, output)
        finally:
            temp.close()
            stage.unlink(missing_ok=True)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--review-manifest", type=Path, required=True)
    parser.add_argument("--observations", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--write-review-artifact", action="store_true",
                        help="explicitly emit disabled YAML; cannot enable production use")
    args = parser.parse_args(argv)
    if not args.write_review_artifact:
        parser.error("output requires --write-review-artifact")
    try:
        _publish(args.output, fit(args.review_manifest, args.observations))
    except (ValueError, OSError) as exc:
        parser.exit(1, f"Calibration refused: {exc}\n")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
