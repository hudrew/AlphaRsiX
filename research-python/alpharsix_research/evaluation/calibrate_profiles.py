"""Review-only sensitivity comparison using signed per-candidate DEV replays."""
from __future__ import annotations

import argparse
import hashlib
import json
import math
from pathlib import Path
from statistics import mean
import tempfile
from types import SimpleNamespace

from alpharsix_research.data.train_registrar import check, openssl, private_path, require_ed25519, sign_or_verify, small, unique

DOMAIN = b"AlphaRsiX/DEV-PROFILE-REPLAY/v1\n"
PROFILES = {"XAUUSD": "HIGH_BETA_METAL", "EURUSD": "LIQUID_MAJOR",
            "USDJPY": "LIQUID_MAJOR", "GBPJPY": "HIGH_BETA_CROSS",
            "EURGBP": "MEAN_REVERTING_CROSS"}
DAY = 86_400_000
MIN_TRADES = 20
MIN_DAYS = 5
BASELINE = "BASELINE"


def _receipt(root, symbol, key, proof):
    raw = small(root / f"{symbol}.dev.json", 1024 * 1024)
    public = small(key, 4096)
    require_ed25519(public)
    signature = small(root / f"{symbol}.dev.json.sig", 64)
    if len(signature) != 64:
        raise ValueError("Invalid DEV replay signature length")
    with tempfile.TemporaryDirectory(prefix="alpha-profile-review-") as directory:
        scratch = Path(directory)
        for name, blob in (("msg", DOMAIN + raw), ("key", public), ("sig", signature)):
            (scratch / name).write_bytes(blob)
        openssl("pkeyutl", "-verify", "-pubin", "-keyform", "DER", "-inkey", scratch / "key",
                "-rawin", "-in", scratch / "msg", "-sigfile", scratch / "sig")
    doc = json.loads(raw, object_pairs_hook=unique)
    if (doc.get("schema"), doc.get("symbol"), doc.get("profile"), doc.get("partition"),
        doc.get("train_proof_sha256"), doc.get("cost_reviewed")) != (
            1, symbol, PROFILES[symbol], "DEV", hashlib.sha256(proof).hexdigest(), True):
        raise ValueError("DEV receipt profile, partition, costs or TRAIN proof mismatch")
    return doc


def _folds(receipt, proof):
    horizon = receipt["horizon_ms"]
    if type(horizon) is not int or not 60_000 <= horizon <= DAY:
        raise ValueError("Invalid evaluation horizon")
    folds = receipt["folds"]
    if not isinstance(folds, list) or not 2 <= len(folds) <= 12:
        raise ValueError("Require 2 to 12 folds")
    prev_test = prev_train = 0
    for fold in folds:
        if not isinstance(fold, list) or len(fold) != 4 or not all(type(x) is int for x in fold):
            raise ValueError("Expected integer UTC fold boundaries")
        a, b, c, d = fold
        if not proof["start_ms"] <= a < b < c < d <= proof["end_ms"] or (
                c - b < horizon or c < prev_test or b <= prev_train or
                b - a < MIN_DAYS * DAY or d - c < MIN_DAYS * DAY):
            raise ValueError("Fold is overlapping, underpowered, outside TRAIN or missing embargo")
        prev_test, prev_train = d, b
    return horizon, folds


def _select_rows(path, receipt, proof, horizon):
    candidates = receipt["candidates"]
    if (not isinstance(candidates, dict) or not 2 <= len(candidates) <= 16 or
            BASELINE not in candidates or not all(k.isascii() and k.replace("_", "").isalnum()
                                                 and len(k) <= 40 for k in candidates)):
        raise ValueError("Invalid candidate roster")
    raw = small(path, 64 * 1024 * 1024)
    if hashlib.sha256(raw).hexdigest() != receipt["rows_sha256"]:
        raise ValueError("Replay bytes do not match signed DEV receipt")
    grouped = {candidate: [] for candidate in candidates}
    last = {candidate: 0 for candidate in candidates}
    for line in raw.splitlines():
        row = json.loads(line, object_pairs_hook=unique)
        name = row["candidate"]
        issue, observed, maturity = (row[k] for k in ("issue_ms", "input_available_ms", "maturity_ms"))
        net, stress = row["net_bps"], row["stress_net_bps"]
        if (name not in grouped or not all(type(x) is int for x in (issue, observed, maturity))
                or not proof["start_ms"] <= observed <= issue < maturity < proof["end_ms"]
                or not last[name] <= issue or maturity - issue > horizon
                or not all(type(x) in (int, float) and math.isfinite(x) and abs(x) <= 10_000
                           for x in (net, stress)) or stress > net):
            raise ValueError("Noncausal, overlapping, invalid-cost or out-of-bound replay row")
        grouped[name].append((issue, maturity, net, stress))
        last[name] = maturity
    return grouped


def _metrics(rows, start, end, horizon):
    scoped = [(t, n, s) for t, m, n, s in rows if start <= t < end - horizon and m < end]
    days = len({t // DAY for t, _, _ in scoped})
    qualified = len(scoped) >= MIN_TRADES and days >= MIN_DAYS
    return {"trades": len(scoped), "days": days,
            "net_bps": mean(n for _, n, _ in scoped) if qualified else None,
            "stress_net_bps": mean(s for _, _, s in scoped) if qualified else None}


def _score(grouped, folds, horizon):
    out = []
    for a, b, c, d in folds:
        train = {k: _metrics(rows, a, b, horizon) for k, rows in grouped.items()}
        eligible = [k for k, v in train.items() if v["stress_net_bps"] is not None]
        winner = max(sorted(eligible), key=lambda k: (train[k]["stress_net_bps"], k == BASELINE),
                     default=None)
        out.append({"bounds_utc_ms": [a, b, c, d], "train": train, "chosen": winner,
                    "dev_oos": _metrics(grouped[winner], c, d, horizon) if winner else None,
                    "dev_oos_baseline": _metrics(grouped[BASELINE], c, d, horizon)})
    return out


def review(symbol, train, instruments, key, evidence):
    if ((not evidence.is_dir()) or evidence.is_symlink() or evidence.resolve() == train.resolve()
            or evidence.resolve().is_relative_to(train.resolve()) or train.resolve().is_relative_to(evidence.resolve())):
        raise ValueError("Use distinct nonnested TRAIN and attested DEV evidence directories")
    args = SimpleNamespace(command="verify", train_dir=train, symbol=symbol,
                           instruments=instruments, public_key=key)
    proof_before = check(train, symbol, instruments)
    sign_or_verify(args)
    proof = json.loads(proof_before, object_pairs_hook=unique)
    rejected_sources = ("SYNTH", "FIXTURE", "MOCK", "TEST_ONLY", "TEMPLATE", "RECONSTRUCT")
    if any(term in str(proof[k]).upper() for k in ("source", "venue") for term in rejected_sources):
        raise ValueError("Synthetic or fixture TRAIN evidence is not admissible")
    pinned_key = private_path(key, train)
    if pinned_key.is_relative_to(evidence.resolve()):
        raise ValueError("Pinned registrar key must also be outside DEV evidence")
    receipt = _receipt(evidence, symbol, pinned_key, proof_before)
    horizon, folds = _folds(receipt, proof)
    grouped = _select_rows(evidence / f"{symbol}.dev.jsonl", receipt, proof, horizon)
    if check(train, symbol, instruments) != proof_before:
        raise ValueError("TRAIN proof changed during review")
    return {"symbol": symbol, "profile": PROFILES[symbol], "active": False,
            "classification": "REVIEW_ONLY_NOT_PRODUCTION_EVIDENCE",
            "signed_rows_sha256": receipt["rows_sha256"], "candidates": receipt["candidates"],
            "folds": _score(grouped, folds, horizon)}


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--symbol", choices=PROFILES, required=True)
    for name in ("train-dir", "instruments", "public-key", "evidence-dir"):
        parser.add_argument("--" + name, type=Path, required=True)
    args = parser.parse_args(argv)
    try:
        result = review(args.symbol, args.train_dir, args.instruments, args.public_key, args.evidence_dir)
    except (OSError, TypeError, ValueError, KeyError, AttributeError) as exc:
        parser.exit(2, f"DEV profile review refused: {exc}\n")
    print(json.dumps(result, sort_keys=True, allow_nan=False))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
