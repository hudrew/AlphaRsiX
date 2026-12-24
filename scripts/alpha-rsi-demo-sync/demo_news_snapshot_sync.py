"""Forward finalized, demo-only news trade rows into the existing AlphaRsi import API."""
from __future__ import annotations

import argparse
import csv
import hashlib
import io
import json
import math
import os
import re
import sqlite3
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path
from typing import Callable

ID = re.compile(r"[A-Za-z0-9_-]{3,32}")
HEADER = [
    "schema_version", "run_mode", "source_ref_id", "signal_uid", "deal_ticket", "magic_number",
    "symbol", "direction", "signal_action", "open_time_utc_ms", "close_time_utc_ms", "net_profit_usd",
    "calendar_value_id", "calendar_event_id", "scheduled_utc_ms", "observed_utc_ms", "decision_utc_ms",
    "move_bps", "requested_price", "entry_price", "exit_price", "entry_spread_bps", "entry_slippage_bps", "volume",
]
PATH = "/api/mt5/alpha-rsi/snapshots/import"
BATCH = 100


def finite(value: str) -> float:
    number = float(value)
    if not math.isfinite(number):
        raise ValueError("nonfinite numeric field")
    return number


def load_rows(path: Path, source: str, symbol: str, magic: int) -> list[dict]:
    if not ID.fullmatch(source) or not symbol or magic <= 0:
        raise ValueError("explicit source, symbol, magic required")
    if not path.exists():
        return []
    raw = path.read_bytes()
    # Writer may be appending; never parse a partial line.
    if raw and not raw.endswith(b"\n"):
        raw = raw[:raw.rfind(b"\n") + 1]
    if not raw:
        return []
    reader = csv.DictReader(io.StringIO(raw.decode("utf-8-sig")))
    if reader.fieldnames != HEADER:
        raise ValueError("unexpected demo CSV header")
    unique: dict[str, dict] = {}
    for row in reader:
        if None in row or any(v is None or v == "" for v in row.values()):
            raise ValueError("incomplete demo trade row")
        if (
            row["schema_version"] != "v1" or row["run_mode"] != "DEMO"
            or row["source_ref_id"] != source or row["symbol"] != symbol
            or int(row["magic_number"]) != magic or row["signal_action"] != "EXECUTED"
            or row["direction"] not in {"BUY", "SELL"}
            or not re.fullmatch(re.escape(source) + r"_[1-9][0-9]*", row["signal_uid"])
            or int(row["deal_ticket"]) <= 0
        ):
            raise ValueError("record is not a finalized trade from the configured demo source")
        opened, closed, scheduled, observed, decision = (
            int(row[k]) for k in (
                "open_time_utc_ms", "close_time_utc_ms", "scheduled_utc_ms", "observed_utc_ms", "decision_utc_ms"
            )
        )
        if not 0 < scheduled <= observed < decision <= opened <= closed or decision-observed < 3000:
            raise ValueError("invalid causal UTC timestamps")
        extras: dict = {
            "calendar_value_id": int(row["calendar_value_id"]),
            "calendar_event_id": int(row["calendar_event_id"]),
            "scheduled_utc_ms": scheduled,
            "observed_quote_utc_ms": observed,
            "decision_utc_ms": decision,
            "news_move_bps": finite(row["move_bps"]),
            "requested_price": finite(row["requested_price"]),
            "entry_price": finite(row["entry_price"]),
            "exit_price": finite(row["exit_price"]),
            "entry_spread_bps": finite(row["entry_spread_bps"]),
            "entry_slippage_bps": finite(row["entry_slippage_bps"]),
            "volume": finite(row["volume"]),
            "provenance": "NEWS_DEMO_EA_CLOSED",
        }
        if min(extras[k] for k in (
            "calendar_value_id", "calendar_event_id", "requested_price", "entry_price", "exit_price", "volume"
        )) <= 0 or extras["entry_spread_bps"] < 0:
            raise ValueError("invalid deal or event evidence")
        # No R/ATR/MFE/MAE or pip slippage is invented from unavailable measurements.
        record = {
            "schema_version": "v1", "run_mode": "DEMO", "dataset_role": "TRAIN",
            "source_ref_id": source, "signal_uid": row["signal_uid"], "deal_ticket": int(row["deal_ticket"]),
            "magic_number": magic, "symbol": symbol, "direction": row["direction"], "signal_action": "EXECUTED",
            "open_time_utc_ms": opened, "close_time_utc_ms": closed,
            "net_profit_usd": finite(row["net_profit_usd"]), "hold_duration_sec": (closed-opened)//1000,
            "extra_features_json": extras,
        }
        uid = row["signal_uid"]
        if uid in unique and unique[uid] != record:
            raise ValueError("conflicting duplicate final trade")
        unique[uid] = record
    return list(unique.values())


def canonical(row: dict) -> str:
    return json.dumps(row, sort_keys=True, separators=(",", ":"), allow_nan=False)


def sync_once(db: sqlite3.Connection, rows: list[dict], source: str, profile: str,
              send: Callable[[dict], dict]) -> int:
    db.execute("CREATE TABLE IF NOT EXISTS binding(source TEXT, profile TEXT)")
    db.execute("CREATE TABLE IF NOT EXISTS sent(uid TEXT PRIMARY KEY, digest TEXT NOT NULL)")
    with db:
        bound = db.execute("SELECT source, profile FROM binding").fetchone()
        if bound is None:
            db.execute("INSERT INTO binding VALUES (?,?)", (source, profile))
        elif bound != (source, profile):
            raise ValueError("state database belongs to a different source/profile")
    pending = []
    for row in rows:
        uid = row["signal_uid"]
        digest = hashlib.sha256(canonical(row).encode()).hexdigest()
        old = db.execute("SELECT digest FROM sent WHERE uid=?", (uid,)).fetchone()
        if old:
            if old[0] != digest:
                raise ValueError("previously delivered trade changed; review required")
        else:
            pending.append((uid, digest, row))
    done = 0
    for start in range(0, len(pending), BATCH):
        batch = pending[start:start+BATCH]
        payload = {
            "runMode": "DEMO", "datasetRole": "TRAIN", "sourceRefId": source,
            "profileId": profile, "format": "JSONL", "content": "\n".join(canonical(x[2]) for x in batch),
        }
        ack = send(payload)
        if (
            ack.get("totalParsed") != len(batch) or ack.get("warnings")
            or not isinstance(ack.get("inserted"), int) or not isinstance(ack.get("skippedDuplicates"), int)
            or ack["inserted"] < 0 or ack["skippedDuplicates"] < 0
            or ack["inserted"] + ack["skippedDuplicates"] != len(batch)
        ):
            raise RuntimeError("API acknowledgment incomplete; no local cursor advancement")
        # Server deduplicates identical source/mode/signal IDs; retries after a lost response are safe.
        with db:
            db.executemany("INSERT INTO sent VALUES (?,?)", [(x[0], x[1]) for x in batch])
        done += len(batch)
    return done


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def local_sender(base: str, token: str) -> Callable[[dict], dict]:
    u = urllib.parse.urlsplit(base)
    if (u.scheme != "http" or u.hostname not in {"127.0.0.1", "::1"} or u.username or u.password
            or u.query or u.fragment or u.path not in {"", "/"} or u.port is None):
        raise ValueError("only explicit local HTTP loopback endpoint allowed")
    if not token or "\n" in token or "\r" in token:
        raise ValueError("local API bearer token required")
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect())
    url = base.rstrip("/") + PATH

    def send(payload: dict) -> dict:
        req = urllib.request.Request(
            url, data=canonical(payload).encode("utf-8"),
            headers={"Content-Type": "application/json", "Authorization": "Bearer " + token}, method="POST",
        )
        with opener.open(req, timeout=15) as response:
            envelope = json.loads(response.read())
        if not isinstance(envelope, dict):
            raise RuntimeError("invalid API response")
        if "code" in envelope:
            if envelope["code"] != 0 or not isinstance(envelope.get("data"), dict):
                raise RuntimeError("API rejected snapshot import")
            return envelope["data"]
        return envelope

    return send


def main() -> None:
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--csv", required=True, type=Path)
    p.add_argument("--state", required=True, type=Path)
    p.add_argument("--source", required=True)
    p.add_argument("--symbol", required=True)
    p.add_argument("--magic", required=True, type=int)
    p.add_argument("--profile", required=True)
    p.add_argument("--endpoint", default="http://127.0.0.1:8088")
    p.add_argument("--send", action="store_true", help="explicitly authorize local import")
    p.add_argument("--watch", action="store_true")
    p.add_argument("--interval", type=int, default=15)
    args = p.parse_args()
    if args.interval < 5 or not args.profile.strip():
        p.error("interval must be >=5 and profile must be selected")
    if args.watch and not args.send:
        p.error("--watch requires --send; default is validation only")
    if not args.send:
        print(f"Validated {len(load_rows(args.csv, args.source, args.symbol, args.magic))} finalized rows; not sent")
        return
    send = local_sender(args.endpoint, os.environ.get("ALPHARSI_DEMO_IMPORT_TOKEN", ""))
    with sqlite3.connect(args.state) as db:
        while True:
            try:
                rows = load_rows(args.csv, args.source, args.symbol, args.magic)
                count = sync_once(db, rows, args.source, args.profile, send)
                if count:
                    print(f"Accepted {count} finalized demo snapshots", flush=True)
            except (OSError, ValueError, RuntimeError, sqlite3.Error, urllib.error.URLError) as exc:
                # Do not log response bodies or any bearer credentials.
                print(f"Import deferred: {type(exc).__name__}", flush=True)
                if not args.watch:
                    raise SystemExit(1) from None
            if not args.watch:
                break
            time.sleep(args.interval)


if __name__ == "__main__":
    main()
