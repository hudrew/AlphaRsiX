#!/usr/bin/env python3
"""Read-only cross-asset quote publisher. Default input is normalized JSONL on stdin."""
from __future__ import annotations

import argparse
from contextlib import contextmanager
import json
import math
import os
from pathlib import Path
import re
import stat
import sys
import tempfile
import time
import uuid

KINDS = {
    "DXY": {"CASH_INDEX", "DX_FUTURES", "USD_PROXY"},
    "US10Y": {"NOMINAL_YIELD", "ZN_FUTURES"},
    "XAGUSD": {"SPOT", "XAGUSD_CFD", "SI_FUTURES"},
    "WTI": {"CL_FUTURES", "WTI_CFD"},
    "NASDAQ": {"NDX_INDEX", "NQ_FUTURES", "NAS100_CFD"},
}
MAX_INPUT = 32_768
MAX_SNAPSHOT = 524_288
SCHEMA = "alpharsix.cross-assets.v1"
META = ("kind", "source", "contract", "sessionId")
TIMES = ("quoteTimeUtcMs", "receivedAtUtcMs", "availableAtUtcMs")
KEY = re.compile(r"[A-Za-z0-9][A-Za-z0-9_.:-]{0,63}\Z")
SESSION = {"OPEN", "CLOSED", "UNKNOWN"}
LATENCY = {"REALTIME", "DELAYED", "UNKNOWN"}


class Invalid(ValueError):
    pass


def utc_ms() -> int:
    return time.time_ns() // 1_000_000


def unique(pairs):
    d = {}
    for k, v in pairs:
        if k in d:
            raise Invalid("duplicate key")
        d[k] = v
    return d


def decode(raw):
    return json.loads(raw, object_pairs_hook=unique, parse_constant=lambda _: _invalid("non-finite JSON"))


def _invalid(reason):
    raise Invalid(reason)


def require_keys(obj, required, optional=()):
    if not isinstance(obj, dict) or not set(required) <= obj.keys() or obj.keys() - set(required) - set(optional):
        _invalid("unsupported fields")


def token(value):
    if not isinstance(value, str) or KEY.fullmatch(value) is None:
        _invalid("invalid identifier")
    return value


def finite(number):
    return type(number) in (int, float) and -1e12 <= number <= 1e12 and math.isfinite(number)


def point(d, kind, ceiling):
    require_keys(d, ("value", *TIMES, *META))
    for k in META:
        token(d[k])
    if d["kind"] != kind or not finite(d["value"]):
        _invalid("invalid value or instrument identity")
    if kind != "NOMINAL_YIELD" and d["value"] <= 0:
        _invalid("non-positive price")
    if kind == "NOMINAL_YIELD" and not (-15 <= d["value"] <= 50):
        _invalid("yield must be percentage units, not basis points")
    q, r, a = (d[k] for k in TIMES)
    if any(type(x) is not int for x in (q, r, a)) or not (0 < q <= r <= a <= ceiling):
        _invalid("invalid quote/received/available order")
    return {k: d[k] for k in (*META, "value", *TIMES)}


def quote(d, now):
    require_keys(d, ("id", "value", *META, *TIMES, "session", "latency"), ("reference",))
    if d["id"] not in KINDS or d["kind"] not in KINDS[d["id"]]:
        _invalid("unsupported canonical asset or instrument kind")
    if d["session"] not in SESSION or d["latency"] not in LATENCY:
        _invalid("unknown state vocabulary")
    p = point({k: d[k] for k in (*META, "value", *TIMES)}, d["kind"], now)
    out = {"id": d["id"], "session": d["session"], "latency": d["latency"], **p}
    if "reference" in d:
        ref = d["reference"]
        require_keys(ref, ("basis", "sessionId", "point"))
        if ref["basis"] not in {"PREVIOUS_SESSION_CLOSE", "PREVIOUS_SETTLEMENT"}:
            _invalid("unsupported session reference")
        pp = point(ref["point"], d["kind"], now)
        if (
            token(ref["sessionId"]) != pp["sessionId"]
            or pp["sessionId"] == p["sessionId"]
            or any(pp[k] != p[k] for k in ("kind", "source", "contract"))
            or pp["quoteTimeUtcMs"] >= p["quoteTimeUtcMs"]
            or pp["availableAtUtcMs"] > p["quoteTimeUtcMs"]
        ):
            _invalid("inconsistent or future session reference")
        out["reference"] = {"basis": ref["basis"], "sessionId": ref["sessionId"], "point": pp}
    return out


def private_regular(path: Path, size, *, absent=False):
    try:
        info = path.lstat()
    except FileNotFoundError:
        if absent:
            return False
        raise
    if not stat.S_ISREG(info.st_mode) or info.st_size > size or info.st_nlink != 1:
        _invalid("expected bounded regular file; no links")
    return True


def trusted_dir(path: Path):
    if not path.is_absolute() or path.resolve() != path or not path.is_dir():
        _invalid("use an existing canonical, non-symlinked absolute directory")


def atomic_snapshot(dest: Path, snapshot, group_readable=False):
    private_regular(dest, MAX_SNAPSHOT, absent=True)
    raw = (json.dumps(snapshot, allow_nan=False, ensure_ascii=False, separators=(",", ":")) + "\n").encode()
    if len(raw) > MAX_SNAPSHOT:
        _invalid("snapshot exceeds file budget")
    tmp = None
    try:
        fd, tmp = tempfile.mkstemp(prefix=".cross-assets-", dir=dest.parent)
        with os.fdopen(fd, "wb") as writer:
            if group_readable and os.name == "posix":
                os.fchmod(writer.fileno(), 0o640)
            writer.write(raw)
            writer.flush()
            os.fsync(writer.fileno())
        os.replace(tmp, dest)
        tmp = None
    finally:
        if tmp is not None:
            os.unlink(tmp)


@contextmanager
def owned_output(path):
    # Adjacent lock survives as a marker; the OS releases the file lock on exit/crash.
    lock = path.with_name(path.name + ".lock")
    private_regular(lock, 32, absent=True)
    with lock.open("a+b") as handle:
        if os.name == "nt":
            import msvcrt

            if handle.tell() == 0:
                handle.write(b"1")
                handle.flush()
            handle.seek(0)
            msvcrt.locking(handle.fileno(), msvcrt.LK_NBLCK, 1)
        else:
            import fcntl

            fcntl.flock(handle, fcntl.LOCK_EX | fcntl.LOCK_NB)
        yield


class Publisher:
    def __init__(self, destination: Path, allowed, archive: Path | None = None, group_readable=False):
        trusted_dir(destination.parent)
        if archive is not None:
            trusted_dir(archive)
            if archive == destination.parent:
                _invalid("archive directory must be separate from the serving mount")
        self.dest, self.archive, self.allowed = destination, archive, allowed
        self.group_readable = group_readable
        self.quotes = {}
        if private_regular(destination, MAX_SNAPSHOT, absent=True):
            prior = decode(destination.read_bytes())
            if isinstance(prior, dict) and prior.get("schema") == SCHEMA:
                now = utc_ms()
                for q in prior.get("quotes", []):
                    base = quote({k: v for k, v in q.items() if k != "history"}, now)
                    if self.matches(base):
                        history = []
                        for p in q.get("history", [])[-91:]:
                            a = point(p, base["kind"], now)
                            if all(a[k] == base[k] for k in META) and a[TIMES[0]] < base[TIMES[0]]:
                                history.append(a)
                        base["history"] = sorted(history, key=lambda p: p[TIMES[0]])
                        self.quotes[base["id"]] = base

    def matches(self, row):
        item = self.allowed.get(row["id"])
        return item is not None and all(item[name] == row[name] for name in ("kind", "source", "contract"))

    def publish(self, raw, now=None):
        now = utc_ms() if now is None else now
        row = quote(raw, now)
        if not self.matches(row):
            _invalid("source/kind/contract does not match deployment allowlist")
        i = row["id"]
        old = self.quotes.get(i)
        # Never replace a later quote with an older message or redate the same market event.
        if old and old[TIMES[0]] > row[TIMES[0]]:
            _invalid("regressing instrument quote")
        if old and old[TIMES[0]] == row[TIMES[0]]:
            if any(row[k] != old[k] for k in (*META, "value")):
                _invalid("conflicting same-time quote")
            # A trusted relay may update session/latency state without a new market quote.
            if (row["session"], row["latency"]) == (old["session"], old["latency"]):
                return False
            for k in TIMES:
                row[k] = old[k]
            row["history"] = old.get("history", [])
            if old.get("reference"):
                row["reference"] = old["reference"]
            else:
                row.pop("reference", None)
            fresh = False
        else:
            fresh = True
            window = {}
            if old and all(row[k] == old[k] for k in META):
                for x in [*old.get("history", []), {k: old[k] for k in (*META, "value", *TIMES)}]:
                    if row[TIMES[0]] - 91 * 60_000 <= x[TIMES[0]] < row[TIMES[0]]:
                        window[x[TIMES[0]] // 60_000] = x
                if "reference" not in row and "reference" in old:
                    row["reference"] = old["reference"]
            row["history"] = [window[k] for k in sorted(window)][-91:]
        to_publish = {**self.quotes, i: row}
        if fresh and self.archive is not None:
            # Archive canonical metadata only, never credentials or complete provider responses.
            self._record({k: v for k, v in row.items() if k != "history"})
        snap = {"schema": SCHEMA, "generation": uuid.uuid4().hex,
                "asOfUtcMs": now, "quotes": [to_publish[k] for k in sorted(to_publish)]}
        atomic_snapshot(self.dest, snap, self.group_readable)
        self.quotes = to_publish
        return True

    def _record(self, row):
        day = time.strftime("%Y-%m-%d", time.gmtime(row["availableAtUtcMs"] / 1000))
        p = self.archive / f"cross-assets-{day}.jsonl"
        # Enforce a shard ceiling; fail closed rather than silently stop capturing.
        max_bytes = 96 * 1024 * 1024
        private_regular(p, max_bytes, absent=True)
        with p.open("ab", buffering=0) as handle:
            raw = (json.dumps(row, allow_nan=False, ensure_ascii=False, separators=(",", ":")) + "\n").encode()
            if handle.tell() + len(raw) > max_bytes:
                _invalid("daily archive full")
            handle.write(raw)


def config(path):
    private_regular(path, MAX_INPUT)
    data = decode(path.read_bytes())
    require_keys(data, ("assets",), ("mt5",))
    assets = data["assets"]
    if not isinstance(assets, dict) or not assets or len(assets) > len(KINDS):
        _invalid("invalid mapping")
    for i, x in assets.items():
        require_keys(x, ("kind", "source", "contract"), ("symbol", "scale"))
        for k in ("kind", "source", "contract"):
            token(x[k])
        if i not in KINDS or x["kind"] not in KINDS[i]:
            _invalid("invalid mapping kind")
        if "symbol" in x and (not isinstance(x["symbol"], str) or not re.fullmatch(r"[A-Za-z0-9._:/#-]{1,64}", x["symbol"])):
            _invalid("invalid exact broker symbol")
        if "scale" in x and (not finite(x["scale"]) or not (0 < x["scale"] <= 100)):
            _invalid("invalid configured scale")
    return data


def mt5_rows(data, mt5):
    # Optional SDK uses an already configured read-only terminal; no passwords/order functions.
    for i, item in data["assets"].items():
        tick = mt5.symbol_info_tick(item["symbol"])
        seen = utc_ms()
        if tick is None or not (finite(tick.bid) and finite(tick.ask) and tick.ask >= tick.bid > 0):
            continue
        stamp = tick.time_msc
        if type(stamp) is not int or not 0 < stamp <= seen:
            continue
        yield {"id": i, **{k: item[k] for k in ("kind", "source", "contract")}, "sessionId": "broker-session-unverified",
               "session": "UNKNOWN", "latency": "UNKNOWN", "value": (tick.bid + tick.ask) / 2 * item.get("scale", 1),
               "quoteTimeUtcMs": stamp, "receivedAtUtcMs": seen, "availableAtUtcMs": seen}


def run_mt5(args, data, p):
    conf = data.get("mt5")
    require_keys(conf, ("terminalPath", "confirmedUtcEpoch"))
    terminal = Path(conf["terminalPath"])
    if os.name != "nt" or conf["confirmedUtcEpoch"] is not True or not terminal.is_absolute() or not terminal.is_file():
        _invalid("MT5 mode needs Windows, an explicit terminal and verified UTC quote epoch")
    if any("symbol" not in row for row in data["assets"].values()):
        _invalid("broker symbol mapping required for MT5 mode")
    try:
        import MetaTrader5 as mt5
    except ImportError as exc:
        raise Invalid("optional MetaTrader5 SDK not installed") from exc
    if not mt5.initialize(str(terminal), timeout=5000):
        _invalid("configured read-only terminal could not initialize")
    try:
        while True:
            for row in mt5_rows(data, mt5):
                p.publish(row)
            if args.once:
                break
            time.sleep(args.interval)
    finally:
        mt5.shutdown()


def stdin_lines(stream):
    while line := stream.readline(MAX_INPUT + 1):
        if len(line) > MAX_INPUT:
            _invalid("oversized JSONL record")
        if line.strip():
            yield decode(line)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--config", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--archive-dir", type=Path)
    parser.add_argument("--group-readable", action="store_true", help="give the serving OS group read-only access (POSIX)")
    parser.add_argument("--mt5", action="store_true", help="read quotes from an existing dedicated Windows terminal")
    parser.add_argument("--interval", default=2.0, type=float)
    parser.add_argument("--once", action="store_true", help="one polling pass in MT5 mode")
    args = parser.parse_args(argv)
    if not finite(args.interval) or not 1 <= args.interval <= 30:
        parser.error("interval must be 1 to 30 seconds")
    try:
        data = config(args.config)
        trusted_dir(args.output.parent)
        with owned_output(args.output):
            pub = Publisher(args.output, data["assets"], args.archive_dir, args.group_readable)
            if args.mt5:
                run_mt5(args, data, pub)
            else:
                for row in stdin_lines(sys.stdin.buffer):
                    pub.publish(row)
    except (Invalid, OSError, ValueError, TypeError) as exc:
        # Do not print provider values, credentials or raw JSON.
        print("Cross-assets publication stopped: " + (str(exc) if isinstance(exc, Invalid) else type(exc).__name__),
              file=sys.stderr)
        return 2
    except KeyboardInterrupt:
        return 0
    return 0


if __name__ == "__main__":
    sys.exit(main())
