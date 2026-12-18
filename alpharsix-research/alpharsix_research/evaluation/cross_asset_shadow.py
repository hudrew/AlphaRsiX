#!/usr/bin/env python3
"""Offline-only, point-in-time XAUUSD model comparison; no service, broker or HOLDOUT access."""
from __future__ import annotations

import argparse
from bisect import bisect_right
from collections import Counter, defaultdict
from dataclasses import dataclass
from datetime import datetime, timezone
import hashlib
import json
import math
import os
from pathlib import Path
import random
import statistics
import tempfile
from zoneinfo import ZoneInfo, ZoneInfoNotFoundError

MINUTE = 60_000
DAY = 1_440 * MINUTE
HORIZONS = (5, 15, 60)
CLASSES = ("DOWN", "FLAT", "UP")
GROUPS = {"dollar": "DXY", "rates": "US10Y", "silver": "XAGUSD", "energy": "WTI", "equity": "NASDAQ"}
PROVENANCE = {"BROKER_NATIVE", "LICENSED_NATIVE", "DELAYED", "SYNTHETIC", "UNKNOWN"}
MIN_TRAIN = 30
MIN_OOS = 30
MAX_RECORDS = 300_000
MAX_POINTS = 240_000
MIN_BLOCKS = 10
BOOTSTRAP = 399


def require(ok, message):
    if not ok:
        raise ValueError(message)


def integer(x):
    return type(x) is int


def finite(x):
    return type(x) in (int, float) and abs(x) <= 1e12 and math.isfinite(x)


def token(x):
    return isinstance(x, str) and 0 < len(x) <= 96 and all(c.isascii() and (c.isalnum() or c in "._:-") for c in x)


def read_obj(raw):
    def unique(pairs):
        out = {}
        for k, v in pairs:
            require(k not in out, "duplicate JSON key")
            out[k] = v
        return out
    return json.loads(raw, object_pairs_hook=unique, parse_constant=lambda _: (_ for _ in ()).throw(ValueError("non-finite JSON")))


@dataclass(frozen=True)
class Quote:
    q: int
    received: int
    available: int
    value: float
    source: str
    contract: str
    session: str
    provenance: str
    bid: float | None
    ask: float | None


class Series:
    def __init__(self):
        self.rows = []
        self.times = []
        self.q_index = {}
        self.breaks = []

    def add(self, r, age):
        # Old or amended quotes cannot be inserted behind history already seen.
        if self.rows:
            require(self.rows[-1].q < r.q and self.rows[-1].available <= r.available,
                    "per-asset quote or availability out of sequence")
        n = self.breaks[-1] if self.breaks else 0
        if self.rows and (not pair(self.rows[-1], r) or r.q - self.rows[-1].q > age):
            n += 1
        self.q_index[r.q] = len(self.rows)
        self.rows.append(r)
        self.times.append(r.available)
        self.breaks.append(n)

    def unbroken(self, a, b):
        return pair(a, b) and self.breaks[self.q_index[a.q]] == self.breaks[self.q_index[b.q]]

    def at(self, t, age):
        i = bisect_right(self.times, t) - 1
        if i < 0 or t - self.rows[i].q > age:
            return None
        return self.rows[i]


def plan(raw):
    d = read_obj(raw)
    fields = {"schema", "train", "valid", "oos", "groups", "thresholdBp", "coverage", "stepMinutes",
              "maxAgeMs", "verifiedExecutionCostBp"}
    require(isinstance(d, dict) and not set(d) - fields and d.get("schema") == "cross-asset-shadow-plan-v1",
            "unexpected plan schema or key")
    for part in ("train", "valid", "oos"):
        boundaries = d.get(part)
        require(isinstance(boundaries, list) and len(boundaries) == 2
                and all(integer(x) and 0 < x < 4_102_444_800_000 for x in boundaries)
                and boundaries[0] < boundaries[1], "invalid time partition")
    require(d["valid"][0] - d["train"][1] >= max(HORIZONS) * MINUTE
            and d["oos"][0] - d["valid"][1] >= max(HORIZONS) * MINUTE, "need 60 minute partition embargo")
    groups = d.get("groups", ["dollar", "rates", "silver"])
    require(isinstance(groups, list) and groups and len(groups) <= len(GROUPS)
            and all(isinstance(k, str) and k in GROUPS for k in groups)
            and len(set(groups)) == len(groups), "invalid factor groups")
    d["groups"] = groups
    cuts = d.get("thresholdBp")
    require(isinstance(cuts, dict) and set(cuts) == set(map(str, HORIZONS))
            and all(finite(v) and 0 < v <= 1_000 for v in cuts.values()), "predeclare positive thresholdBp for each horizon")
    cov = d.get("coverage", .5)
    require(finite(cov) and .1 <= cov <= 1, "coverage must be 0.1 to 1")
    step = d.get("stepMinutes", 1)
    require(integer(step) and 1 <= step <= 60, "invalid decision step")
    age = d.get("maxAgeMs", 90_000)
    require(integer(age) and 1_000 <= age <= 180_000, "invalid permitted quote age")
    fees = d.get("verifiedExecutionCostBp")
    require(fees is None or finite(fees) and 0 <= fees <= 100, "invalid predeclared execution cost")
    points = sum((d[part][1] - d[part][0]) // (step * MINUTE) + 1 for part in ("train", "valid", "oos"))
    require(points <= MAX_POINTS, "too many decision frames")
    return dict(d, coverage=float(cov), stepMinutes=step, maxAgeMs=age, verifiedExecutionCostBp=fees)


def load(stream, p):
    series = defaultdict(Series)
    existing = {}
    event = set()
    dig = hashlib.sha256()
    low = p["train"][0] - 15 * MINUTE - p["maxAgeMs"]
    high = p["oos"][1]
    for line_no in range(1, MAX_RECORDS + 2):
        raw = stream.readline(8193)
        if not raw:
            break
        require(line_no <= MAX_RECORDS and len(raw) <= 8192, "input row or file limit exceeded")
        dig.update(raw)
        row = read_obj(raw)
        require(isinstance(row, dict), "expected JSON object")
        kind = row.get("type")
        keys = {
            "quote": {"type", "asset", "quoteTimeUtcMs", "receivedAtUtcMs", "availableAtUtcMs", "value",
                      "source", "contract", "sessionId", "provenance", "bid", "ask"},
            "existing": {"type", "horizonMinutes", "issuedAtUtcMs", "availableAtUtcMs", "probabilities"},
            "event": {"type", "decisionUtcMs", "availableAtUtcMs", "risk"},
        }
        require(kind in keys and not set(row) - keys[kind], f"unexpected row type or key at row {line_no}")
        if kind == "quote":
            asset = row.get("asset")
            q, r, a = (row.get(k) for k in ("quoteTimeUtcMs", "receivedAtUtcMs", "availableAtUtcMs"))
            value, bid, ask = (row.get(k) for k in ("value", "bid", "ask"))
            require(asset in ({"XAUUSD"} | set(GROUPS.values())) and all(integer(x) for x in (q, r, a))
                    and low <= q <= r <= a < high, "invalid quote identity/timestamps or outside declared development range")
            require(finite(value) and ((-10 < value < 100) if asset == "US10Y" else 1e-6 <= value <= 1e9)
                    and all(token(row.get(k)) for k in ("source", "contract", "sessionId"))
                    and row.get("provenance") in PROVENANCE, "invalid quote value/provenance")
            require((bid is None and ask is None)
                    or asset == "XAUUSD" and finite(bid) and finite(ask) and 0 < bid <= value <= ask,
                    "only XAUUSD may include valid paired bid/ask")
            series[asset].add(Quote(q, r, a, value, row["source"], row["contract"], row["sessionId"],
                                    row["provenance"], bid, ask), p["maxAgeMs"])
        elif kind == "existing":
            t, a, h, prob = (row.get(k) for k in ("issuedAtUtcMs", "availableAtUtcMs", "horizonMinutes", "probabilities"))
            require(integer(t) and integer(a) and low <= a == t < high and integer(h) and h in HORIZONS
                    and isinstance(prob, dict) and set(prob) == set(CLASSES)
                    and all(finite(x) and 0 <= x <= 1 for x in prob.values())
                    and abs(sum(prob.values()) - 1) <= 1e-8 and (t, h) not in existing, "invalid existing issue evidence")
            existing[t, h] = tuple(prob[k] for k in CLASSES)
        else:
            t, a = row.get("decisionUtcMs"), row.get("availableAtUtcMs")
            require(integer(t) and integer(a) and low <= a <= t < high and row.get("risk") == "HIGH",
                    "invalid event fence")
            event.add(t)
    return series, existing, event, dig.hexdigest()


def pair(a, b):
    return bool(a and b and b.q > a.q and (a.source, a.contract, a.session, a.provenance)
                == (b.source, b.contract, b.session, b.provenance))


def delta(asset, a, b):
    return (b.value - a.value) * 100 if asset == "US10Y" else 10_000 * (b.value / a.value - 1)


try:
    NY, LON = ZoneInfo("America/New_York"), ZoneInfo("Europe/London")
except ZoneInfoNotFoundError:
    NY = LON = None


def session_of(t):
    if not NY:
        return "UNKNOWN"
    now = datetime.fromtimestamp(t / 1000, timezone.utc)
    if 8 <= now.astimezone(NY).hour < 17:
        return "NEW_YORK"
    if 8 <= now.astimezone(LON).hour < 17:
        return "LONDON"
    return "ASIA_OTHER"


@dataclass(frozen=True)
class Sample:
    t: int
    base: tuple
    factors: dict
    truth: int | None
    session: str
    real: bool
    long_bp: float | None
    short_bp: float | None


_EXCLUSIONS = ("right_edge_purged", "high_event_abstained", "warmup_purged", "overlap_purged",
               "missing_gold_or_boundary", "missing_factor_or_boundary")


def grid_slots(start, end, step):
    """Exact scheduled UTC decision-grid slots inside a half-open interval."""
    return max(0, (end + step - 1) // step - (start + step - 1) // step)


def samples(data, p, segment, h, blocked, required=None):
    start, end = p[segment]
    delay, step, age = h * MINUTE, p["stepMinutes"] * MINUTE, p["maxAgeMs"]
    groups = tuple(p["groups"] if required is None else required)
    gold = data["XAUUSD"]
    ready, counts = [], dict.fromkeys((*_EXCLUSIONS, "planned_grid", "candidate", "warmup_elapsed",
        "gold_inputs_available", "all_required_inputs_available", "eligible_before_settlement",
        "unsettled_label_gap_or_boundary", "sample"), 0)
    next_eligible = start
    for t in range((start + step - 1) // step * step, end, step):
        counts["planned_grid"] += 1
        if t + delay >= end:
            counts["right_edge_purged"] += 1
            continue
        counts["candidate"] += 1
        warm = t - 15 * MINUTE - age >= start
        feats = {}
        if warm:
            counts["warmup_elapsed"] += 1
            q = gold.at(t, age)
            a, b = gold.at(t - 5 * MINUTE, age), gold.at(t - 15 * MINUTE, age)
            gold_ok = bool(pair(a, q) and gold.unbroken(b, q))
            if gold_ok:
                counts["gold_inputs_available"] += 1
                used = [q, a, b]
                for group in groups:
                    asset = GROUPS[group]
                    peer = data[asset]
                    pa, pb, pc = peer.at(t - 5 * MINUTE, age), peer.at(t - 15 * MINUTE, age), peer.at(t, age)
                    if pair(pa, pc) and peer.unbroken(pb, pc):
                        feats[group] = (delta(asset, pa, pc), delta(asset, pb, pc))
                        used += [pa, pb, pc]
                if len(feats) == len(groups):
                    counts["all_required_inputs_available"] += 1
        # Exclusive attribution order, separate from all-grid data-availability counts.
        if t in blocked:
            counts["high_event_abstained"] += 1
            continue
        if not warm:
            counts["warmup_purged"] += 1
            continue
        if t < next_eligible:
            counts["overlap_purged"] += 1
            continue
        if not gold_ok:
            counts["missing_gold_or_boundary"] += 1
            continue
        if len(feats) != len(groups):
            counts["missing_factor_or_boundary"] += 1
            continue

        counts["eligible_before_settlement"] += 1
        next_eligible = t + delay
        spread = 10_000 * (q.ask - q.bid) / q.value if q.bid is not None else None
        base = (delta("XAUUSD", a, q), delta("XAUUSD", b, q), 0.0 if spread is None else spread,
                float(spread is None))
        session = session_of(t)
        base += (float(session == "LONDON"), float(session == "NEW_YORK"))
        all_real = all(u.provenance in {"BROKER_NATIVE", "LICENSED_NATIVE"} for u in used)
        later = gold.at(t + delay, age)
        if not gold.unbroken(q, later):
            counts["unsettled_label_gap_or_boundary"] += 1
            ready.append(Sample(t, base, feats, None, session, all_real, None, None))
            continue
        movement, cut = delta("XAUUSD", q, later), p["thresholdBp"][str(h)]
        y = 2 if movement > cut else 0 if movement < -cut else 1
        all_real = all_real and later.provenance in {"BROKER_NATIVE", "LICENSED_NATIVE"}
        fees = p["verifiedExecutionCostBp"]
        long_bp = short_bp = None
        # Midpoint labels and quote-side economics do not imply actual executable fills.
        if (all_real and q.provenance == later.provenance == "BROKER_NATIVE" and fees is not None
                and q.bid is not None and later.bid is not None and q.q == t and later.q == t + delay):
            long_bp = (later.bid - q.ask) / q.value * 10_000 - fees
            short_bp = (q.bid - later.ask) / q.value * 10_000 - fees
        ready.append(Sample(t, base, feats, y, session, all_real, long_bp, short_bp))
        counts["sample"] += 1
    assert sum(counts[k] for k in _EXCLUSIONS) + len(ready) == counts["planned_grid"]
    assert counts["unsettled_label_gap_or_boundary"] + counts["sample"] == len(ready)
    return ready, counts


def settled(rows):
    return [r for r in rows if r.truth is not None]


def decision_accounting(rows, counts, scores=None, threshold=None):
    """A deployable shadow policy scored only on time-eligible rows, including unsettled outcomes."""
    evaluated = scores is not None
    issued = []
    if evaluated:
        assert len(scores) == len(rows)
        issued = [i for i, pr in enumerate(scores) if certainty(pr) >= threshold]
    issued_settled = sum(rows[i].truth is not None for i in issued)
    denominator = counts["planned_grid"]
    return {
        "status": "FROZEN_POLICY_REPLAY" if evaluated else "NOT_RUN",
        "planned_grid": denominator,
        "eligible_before_settlement": len(rows),
        "not_eligible_on_grid": denominator - len(rows),
        "model_evaluated": len(rows) if evaluated else 0,
        "not_run_on_eligible": 0 if evaluated else len(rows),
        "confidence_abstentions": len(rows) - len(issued) if evaluated else 0,
        "issued": len(issued),
        "issued_settled": issued_settled,
        "issued_unsettled": len(issued) - issued_settled,
        "issued_coverage_full_grid": len(issued) / denominator if denominator else None,
        "issued_coverage_eligible_only": len(issued) / len(rows) if rows else None,
    }


def features(sample, groups):
    return sample.base + tuple(value for name in groups for value in sample.factors[name])


def softmax(logits):
    shift = max(logits)
    ratios = tuple(math.exp(x - shift) for x in logits)
    z = sum(ratios)
    return tuple(r / z for r in ratios)


def fit(rows, groups):
    raw = [features(r, groups) for r in rows]
    cols = list(zip(*raw))
    center = tuple(statistics.fmean(c) for c in cols)
    scale = tuple(max(statistics.pstdev(c), 1e-5) for c in cols)
    def vector(values):
        return (1.0,) + tuple(max(-6.0, min(6.0, (x - m) / s)) for x, m, s in zip(values, center, scale))
    xx = [vector(v) for v in raw]
    weights = [[0.0 for _ in xx[0]] for _ in CLASSES]
    for _ in range(65):
        grad = [[0.0 for _ in xx[0]] for _ in CLASSES]
        for x, row in zip(xx, rows):
            scores = softmax([sum(v * w for v, w in zip(x, wf)) for wf in weights])
            for k, pr in enumerate(scores):
                e = pr - (k == row.truth)
                for j, v in enumerate(x):
                    grad[k][j] += e * v
        for k, wf in enumerate(weights):
            for j in range(len(wf)):
                wf[j] -= 0.12 * (grad[k][j] / len(rows) + (0.05 * wf[j] if j else 0))
    def predict(row):
        x = vector(features(row, groups))
        return softmax([sum(v * w for v, w in zip(x, wf)) for wf in weights])
    return predict, {"center": center, "scale": scale, "weights": weights}


def argmax(scores):
    # ties are explicitly FLAT; never count model refusal as a FLAT prediction.
    k = max(range(3), key=scores.__getitem__)
    return 1 if scores.count(scores[k]) > 1 else k


def certainty(scores):
    hi, second, _ = sorted(scores, reverse=True)
    return hi - second


def equal_mask(scores, rows, k):
    # This *diagnostic* answer uses a retrospective rank to compare identical counts.
    chosen = sorted(range(len(rows)), key=lambda i: (-certainty(scores[i]), rows[i].t))[:k]
    return set(chosen)


def brier(truth, scores):
    return sum((p - (k == truth)) ** 2 for k, p in enumerate(scores))


def metrics(rows, scores, selected):
    matrix = [[0, 0, 0] for _ in CLASSES]
    actual, calibrate = Counter(r.truth for r in rows), defaultdict(lambda: [0, 0, 0.0])
    outcome_bp = []
    for i in sorted(selected):
        row, pr = rows[i], scores[i]
        pred = argmax(pr)
        matrix[row.truth][pred] += 1
        g = calibrate[min(4, int(pr[pred] * 5))]
        g[0] += 1
        g[1] += int(pred == row.truth)
        g[2] += pr[pred]
        pnl = row.long_bp if pred == 2 else row.short_bp if pred == 0 else None
        if pnl is not None:
            outcome_bp.append(pnl)
    for_class = {}
    for k, label in enumerate(CLASSES):
        pred_count = sum(m[k] for m in matrix)
        recall_n = sum(matrix[k])
        for_class[label] = {"correct": matrix[k][k], "predicted": pred_count, "covered_truth": recall_n,
                            "all_truth": actual[k], "precision": matrix[k][k] / pred_count if pred_count else None,
                            "recall": matrix[k][k] / recall_n if recall_n else None,
                            "recall_including_abstention": matrix[k][k] / actual[k] if actual[k] else None}
    recalls = [v["recall"] for v in for_class.values()]
    return {"total": len(rows), "covered": len(selected), "abstained": len(rows) - len(selected),
            "coverage": len(selected) / len(rows) if rows else 0.0,
            "balanced_accuracy": statistics.fmean(recalls) if all(x is not None for x in recalls) else None,
            "brier_all": statistics.fmean(brier(r.truth, pr) for r, pr in zip(rows, scores)) if rows else None,
            "brier_covered": statistics.fmean(brier(rows[i].truth, scores[i]) for i in sorted(selected)) if selected else None,
            "classes": for_class,
            "calibration_bins_uncalibrated": {k: {"count": v[0], "hit_rate": v[1] / v[0], "mean_probability": v[2] / v[0]}
                                               for k, v in calibrate.items()},
            "execution_diagnostic": {"n": len(outcome_bp), "mean_bp": statistics.fmean(outcome_bp) if outcome_bp else None}}


def ci(rows, left, right, comparisons):
    # Block by UTC trading date. Bootstrap paired daily scores; avoid overlap with
    # TRAIN/VALID or tuning an accepted model on these diagnostics.
    day = defaultdict(list)
    for row, a, b in zip(rows, left, right):
        day[row.t // DAY].append(brier(row.truth, b) - brier(row.truth, a))
    groups = [(sum(r), len(r)) for _, r in sorted(day.items())]
    observed = sum(v[0] for v in groups) / sum(v[1] for v in groups) if groups else None
    if len(groups) < MIN_BLOCKS:
        return {"days": len(groups), "delta_brier_reduction": observed, "interval": None,
                "status": "INSUFFICIENT_DAY_BLOCKS"}
    randomizer = random.Random(1723)
    estimates = []
    for _ in range(BOOTSTRAP):
        draws = randomizer.choices(groups, k=len(groups))
        estimates.append(sum(v[0] for v in draws) / sum(v[1] for v in draws))
    estimates.sort()
    # 95% family-wise nominal coverage across the predetermined horizon comparisons.
    tail = 0.025 / max(1, comparisons)
    lower = max(0, math.floor(tail * (len(estimates) - 1)))
    upper = min(len(estimates) - 1, math.ceil((1 - tail) * (len(estimates) - 1)))
    return {"days": len(groups), "delta_brier_reduction": observed, "interval": [estimates[lower], estimates[upper]],
            "status": "DIAGNOSTIC_ONLY", "block": "UTC_DAY", "family_comparisons": comparisons,
            "resamples": BOOTSTRAP}


def run(p, data, existing, blocked):
    reports = []
    step = p["stepMinutes"] * MINUTE
    embargo = {"train_to_valid": grid_slots(p["train"][1], p["valid"][0], step),
               "valid_to_oos": grid_slots(p["valid"][1], p["oos"][0], step)}
    for h in HORIZONS:
        train_ready, tc = samples(data, p, "train", h, blocked)
        valid_ready, vc = samples(data, p, "valid", h, blocked)
        oos_ready, oc = samples(data, p, "oos", h, blocked)
        train, oos = settled(train_ready), settled(oos_ready)
        assert tc["planned_grid"] + vc["planned_grid"] + oc["planned_grid"] + sum(embargo.values()) == grid_slots(
            p["train"][0], p["oos"][1], step)
        report = {"horizonMinutes": h, "counts": {"train": tc, "valid": vc, "oos": oc},
                  "embargo_grid_slots": embargo, "full_grid_including_embargo": grid_slots(p["train"][0], p["oos"][1], step),
                  "status": "INSUFFICIENT_DATA", "promotionAllowed": False,
                  "models": {}}
        reports.append(report)
        groups = p["groups"]
        options = {"XAU_ONLY": (), "CROSS_ASSET": tuple(groups)}
        if len(groups) > 1:
            options.update({"WITHOUT_" + g.upper(): tuple(v for v in groups if v != g) for g in groups})
        predictions = {}
        limit = max(1, int(p["coverage"] * len(oos)))
        ready_to_fit = len(train) >= MIN_TRAIN and len({r.truth for r in train}) == 3
        for name, grouping in options.items():
            variant_valid, vvc = ((valid_ready, vc) if grouping == tuple(groups)
                                  else samples(data, p, "valid", h, blocked, grouping))
            variant_oos, voc = ((oos_ready, oc) if grouping == tuple(groups)
                                else samples(data, p, "oos", h, blocked, grouping))
            variant = {"groups": grouping, "status": "NOT_RUN",
                       "not_run_reason": None, "readiness": {"valid": vvc, "oos": voc},
                       "oos_decision_accounting": decision_accounting(variant_oos, voc)}
            report["models"][name] = variant
            if not ready_to_fit or len(variant_valid) < MIN_OOS:
                variant["not_run_reason"] = ("INSUFFICIENT_COMMON_TRAIN" if not ready_to_fit
                                             else "INSUFFICIENT_ELIGIBLE_VALID")
                continue
            predict, frozen = fit(train, grouping)
            # Margin comes from point-in-time VALID features, not from which labels happened to settle.
            val_scores = [predict(r) for r in variant_valid]
            rank = min(len(variant_valid) - 1, math.ceil(p["coverage"] * len(variant_valid)) - 1)
            cutoff = sorted(map(certainty, val_scores), reverse=True)[rank]
            own_scores = [predict(r) for r in variant_oos]
            eligible_labeled = [i for i, row in enumerate(variant_oos) if row.truth is not None]
            own_settled = [variant_oos[i] for i in eligible_labeled]
            own_settled_scores = [own_scores[i] for i in eligible_labeled]
            selected = {i for i, pr in enumerate(own_settled_scores) if certainty(pr) >= cutoff}
            scores = [predict(r) for r in oos]
            predictions[name] = scores
            matched = equal_mask(scores, oos, limit)
            variant.update({"status": "FROZEN_POLICY_REPLAY", "frozen_train": frozen, "valid_margin_cutoff": cutoff,
                "oos_decision_accounting": decision_accounting(variant_oos, voc, own_scores, cutoff),
                "oos_fixed_threshold": metrics(own_settled, own_settled_scores, selected),
                "oos_equal_count_retrospective": metrics(oos, scores, matched)})
        if len(oos) < MIN_OOS or not {"CROSS_ASSET", "XAU_ONLY"} <= predictions.keys():
            continue
        core, control = predictions["CROSS_ASSET"], predictions["XAU_ONLY"]
        report["paired_all_row_brier_reduction"] = ci(oos, core, control, len(HORIZONS) * (len(options) + 1))
        report["session_diagnostics"] = {}
        for session in sorted({r.session for r in oos}):
            inds = [i for i, r in enumerate(oos) if r.session == session]
            report["session_diagnostics"][session] = {"n": len(inds),
                "paired_brier_reduction": statistics.fmean(brier(oos[i].truth, control[i]) - brier(oos[i].truth, core[i]) for i in inds)}
        report["source_claims"] = {"all_native_claimed": all(r.real for r in train + valid_ready + oos_ready),
            "oos_non_native_rows": sum(not r.real for r in oos), "verified_from_custodian": False}
        shared = [i for i, row in enumerate(oos) if (row.t, h) in existing]
        report["existing_baseline"] = {"status": "MISSING_POINT_IN_TIME_OUTPUT", "shared_rows": len(shared)}
        if len(shared) >= MIN_OOS:
            both = [oos[i] for i in shared]
            s0 = [existing[oos[i].t, h] for i in shared]
            s1, s2 = [core[i] for i in shared], [control[i] for i in shared]
            n = max(1, int(p["coverage"] * len(both)))
            report["existing_baseline"] = {"status": "UNVERIFIED_SUPPLIED_POINT_IN_TIME_OUTPUT", "shared_rows": len(shared),
                "equal_count_retrospective": {k: metrics(both, v, equal_mask(v, both, n))
                    for k, v in (("EXISTING", s0), ("CROSS_ASSET", s1), ("XAU_ONLY", s2))},
                "paired_all_row_brier_reduction_cross_vs_existing": ci(both, s1, s0, len(HORIZONS) * (len(options) + 1))}
        report["status"] = "SHADOW_ONLY" if report["source_claims"]["all_native_claimed"] else "SYNTHETIC_OR_UNVERIFIED"
    return reports


def evaluate(plan_path, input_path):
    plan_path, input_path = Path(plan_path), Path(input_path)
    require(not any("holdout" in part.casefold() or "blind" in part.casefold()
                    for path in (plan_path, input_path) for part in (*path.parts, *path.resolve().parts)),
            "HOLDOUT/BLIND files are forbidden")
    require(not plan_path.is_symlink() and not input_path.is_symlink(), "reject symlink input")
    with plan_path.open("rb") as stream:
        raw = stream.read(8193)
    require(len(raw) <= 8192, "plan too large")
    p = plan(raw)
    with input_path.open("rb") as stream:
        data, existing, blocked, digest = load(stream, p)
    return {"schema": "cross-asset-shadow-report-v2", "active": False, "promotionAllowed": False,
            "independentReviewRequired": True, "planSha256": hashlib.sha256(raw).hexdigest(), "inputSha256": digest,
            "comparability": "Equal-count diagnostics use common settled rows; full-grid policy coverage includes unsettled issues",
            "economics": "QUOTE_SIDE_DIAGNOSTIC_ONLY; missing cost evidence yields null",
            "horizons": run(p, data, existing, blocked)}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("plan", type=Path)
    parser.add_argument("input", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    try:
        result = evaluate(args.plan, args.input)
        dest = args.output.absolute()
        payload = json.dumps(result, indent=2, allow_nan=False, sort_keys=True) + "\n"
        # Same-filesystem hardlink atomically publishes without overwriting.
        with tempfile.NamedTemporaryFile(dir=dest.parent) as f:
            f.write(payload.encode())
            f.flush()
            os.fsync(f.fileno())
            os.link(f.name, dest)
    except (OSError, ValueError, TypeError) as e:
        parser.error(str(e))


if __name__ == "__main__":
    main()
