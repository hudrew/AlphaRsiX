"""Offline, review-only XAU event momentum pilot. No broker, network or order APIs."""
from __future__ import annotations

import argparse
import csv
import hashlib
import itertools
import json
import math
from bisect import bisect_left
from dataclasses import asdict, dataclass
from pathlib import Path
from typing import Any


@dataclass(frozen=True)
class Quote:
    utc_ms: int
    bid: float
    ask: float

    @property
    def mid(self) -> float:
        return (self.bid + self.ask) / 2

    @property
    def spread_bps(self) -> float:
        return (self.ask - self.bid) / self.mid * 10_000


@dataclass(frozen=True)
class Event:
    event_id: str
    event_type: str
    release_utc_ms: int
    available_utc_ms: int


@dataclass(frozen=True)
class Policy:
    observe_ms: int
    horizon_ms: int
    min_move_bps: float
    max_spread_bps: float
    execution_delay_ms: int
    max_quote_gap_ms: int
    slippage_bps_each_side: float
    commission_bps_round_trip: float

    def validate(self) -> None:
        if min(self.observe_ms, self.horizon_ms, self.max_quote_gap_ms) <= 0 or self.execution_delay_ms < 0:
            raise ValueError("invalid time policy")
        values = (
            self.min_move_bps,
            self.max_spread_bps,
            self.slippage_bps_each_side,
            self.commission_bps_round_trip,
        )
        if any(not math.isfinite(x) or x < 0 for x in values) or self.min_move_bps <= 0:
            raise ValueError("invalid cost or threshold policy")


def replay(quotes: list[Quote], events: list[Event], policy: Policy) -> list[dict[str, Any]]:
    """One opportunity per event, first observable decision after the 3s window by default.

    Results measure quote-based mark-to-market under explicit modeled costs, not actual fills.
    """
    policy.validate()
    if not quotes:
        raise ValueError("empty quote feed")
    times = [q.utc_ms for q in quotes]
    if any(t <= 0 for t in times) or any(a >= b for a, b in itertools.pairwise(times)):
        raise ValueError("quotes must have strictly increasing positive UTC millisecond timestamps")
    for q in quotes:
        if not (math.isfinite(q.bid) and math.isfinite(q.ask) and 0 < q.bid <= q.ask):
            raise ValueError("invalid two-sided quote")

    def first_at_or_after(target: int) -> int | None:
        i = bisect_left(times, target)
        return i if i < len(times) and times[i] - target <= policy.max_quote_gap_ms else None

    if not events:
        raise ValueError("empty event list")
    ordered = sorted(events, key=lambda e: e.release_utc_ms)
    if len({e.event_id for e in ordered}) != len(ordered):
        raise ValueError("duplicate event ID")
    if any(
        not e.event_id or not e.event_type or e.release_utc_ms <= 0
        or e.available_utc_ms < e.release_utc_ms
        for e in ordered
    ):
        raise ValueError("invalid event identity or causal UTC times")
    # Treat overlapping observation/settlement windows as unavailable, not independent samples.
    window = policy.observe_ms + policy.execution_delay_ms + policy.horizon_ms + 3 * policy.max_quote_gap_ms
    conflicted: set[str] = set()
    for left, right in itertools.pairwise(ordered):
        if right.release_utc_ms <= left.release_utc_ms + window:
            conflicted.update((left.event_id, right.event_id))

    rows: list[dict[str, Any]] = []
    for e in ordered:
        row: dict[str, Any] = {
            "event_id": e.event_id, "event_type": e.event_type, "release_utc_ms": e.release_utc_ms,
            "status": "UNAVAILABLE", "reason": "", "net_return_bps": None,
        }
        rows.append(row)
        if e.event_id in conflicted:
            row["reason"] = "OVERLAPPING_EVENTS"
            continue
        target = e.release_utc_ms + policy.observe_ms
        if e.available_utc_ms > target:
            row["reason"] = "EVENT_NOT_AVAILABLE_AT_DECISION"
            continue
        base = bisect_left(times, e.release_utc_ms) - 1
        obs = first_at_or_after(target)
        if base < 0 or e.release_utc_ms - times[base] > policy.max_quote_gap_ms or obs is None:
            row["reason"] = "MISSING_OBSERVATION_QUOTE"
            continue
        if any(times[j + 1] - times[j] > policy.max_quote_gap_ms for j in range(base, obs)):
            row["reason"] = "OBSERVATION_GAP"
            continue
        q0, q_obs = quotes[base], quotes[obs]
        move = (q_obs.mid - q0.mid) / q0.mid * 10_000
        row.update(move_bps=move, move_price=q_obs.mid - q0.mid, decision_utc_ms=q_obs.utc_ms)
        if abs(move) < policy.min_move_bps or q_obs.spread_bps > policy.max_spread_bps:
            row.update(status="SKIPPED", reason="THRESHOLD_OR_SPREAD", net_return_bps=0.0)
            continue
        entry = first_at_or_after(q_obs.utc_ms + policy.execution_delay_ms)
        if entry is None or any(
            times[j + 1] - times[j] > policy.max_quote_gap_ms for j in range(obs, entry)
        ):
            row["reason"] = "MISSING_ENTRY_QUOTE"
            continue
        qe = quotes[entry]
        if qe.spread_bps > policy.max_spread_bps:
            row.update(status="SKIPPED", reason="ENTRY_SPREAD", net_return_bps=0.0)
            continue
        end = first_at_or_after(qe.utc_ms + policy.horizon_ms)
        if end is None or any(times[j + 1] - times[j] > policy.max_quote_gap_ms for j in range(entry, end)):
            row["reason"] = "MISSING_EXIT_OR_GAP"
            continue
        qx = quotes[end]
        direction = 1 if move > 0 else -1
        entry_side = qe.ask if direction > 0 else qe.bid
        exit_side = qx.bid if direction > 0 else qx.ask
        # Both sides of spread included; modeled slippage applied adversely to each fill.
        slip = policy.slippage_bps_each_side / 10_000
        modeled_entry = entry_side * (1 + direction * slip)
        modeled_exit = exit_side * (1 - direction * slip)
        net = direction * (modeled_exit - modeled_entry) / q0.mid * 10_000
        net -= policy.commission_bps_round_trip
        row.update(
            status="MODELED_CLOSED", reason="FIXED_HORIZON", direction="BUY" if direction > 0 else "SELL",
            entry_utc_ms=qe.utc_ms, exit_utc_ms=qx.utc_ms,
            entry_price=modeled_entry, exit_price=modeled_exit,
            net_return_bps=net,
        )
    return rows


def file_sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--ticks", type=Path, required=True)
    parser.add_argument("--events", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--source", required=True, help="Declared quote provenance; never inferred")
    parser.add_argument("--symbol", required=True)
    parser.add_argument("--dataset-role", required=True, choices=["SYNTHETIC", "TRAIN", "VALID"])
    parser.add_argument("--observe-ms", type=int, default=3000)
    parser.add_argument("--horizon-ms", type=int, required=True)
    parser.add_argument("--min-move-bps", type=float, required=True)
    parser.add_argument("--max-spread-bps", type=float, required=True)
    parser.add_argument("--execution-delay-ms", type=int, required=True)
    parser.add_argument("--max-quote-gap-ms", type=int, required=True)
    parser.add_argument("--slippage-bps-each-side", type=float, required=True)
    parser.add_argument("--commission-bps-round-trip", type=float, required=True)
    args = parser.parse_args()
    if not args.source.strip() or not args.symbol.strip():
        parser.error("source and symbol cannot be empty")
    policy = Policy(
        args.observe_ms, args.horizon_ms, args.min_move_bps, args.max_spread_bps,
        args.execution_delay_ms, args.max_quote_gap_ms, args.slippage_bps_each_side,
        args.commission_bps_round_trip,
    )
    with args.ticks.open(encoding="utf-8-sig", newline="") as f:
        quotes = [Quote(int(r["utc_ms"]), float(r["bid"]), float(r["ask"])) for r in csv.DictReader(f)]
    with args.events.open(encoding="utf-8-sig", newline="") as f:
        events = [
            Event(r["event_id"], r["event_type"], int(r["release_utc_ms"]), int(r["available_utc_ms"]))
            for r in csv.DictReader(f)
        ]
    rows = replay(quotes, events, policy)
    report = {
        "version": 1, "scope": "REVIEW_ONLY_MODELED_NOT_ACTUAL_EXECUTION",
        "source_declared": args.source, "symbol": args.symbol, "role_declared": args.dataset_role,
        "policy": asdict(policy), "events": rows,
        "ticks_sha256": file_sha256(args.ticks),
        "events_sha256": file_sha256(args.events),
    }
    with args.output.open("x", encoding="utf-8") as f:
        json.dump(report, f, ensure_ascii=False, allow_nan=False, indent=2)
        f.write("\n")


if __name__ == "__main__":
    main()
