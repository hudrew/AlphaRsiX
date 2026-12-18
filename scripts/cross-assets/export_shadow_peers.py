#!/usr/bin/env python3
"""Project display archives to shadow-research peer rows, never native evidence."""
from __future__ import annotations

import argparse
from datetime import datetime, timezone
import json
import os
from pathlib import Path
import re
import sys
import tempfile

from publish_cross_assets import Invalid, private_regular, quote, stdin_lines

KEY = re.compile(r"[A-Za-z0-9][A-Za-z0-9_.:-]{0,63}\Z")


def peer_rows(stream, start, end):
    last = {}
    for row in stdin_lines(stream):
        q = quote(row, end - 1)
        if q["quoteTimeUtcMs"] < start:
            raise Invalid("archive is not already cut to the declared development window")
        # Display-only approximations are intentionally not research-equivalent rates/dollars.
        if q["session"] != "OPEN" or q["kind"] in {"ZN_FUTURES", "DX_FUTURES", "USD_PROXY"}:
            continue
        for k in ("source", "contract", "sessionId"):
            if KEY.fullmatch(q[k]) is None:
                raise Invalid("archive metadata is incompatible with research identifiers")
        aid = q["id"]
        qtime, available = q["quoteTimeUtcMs"], q["availableAtUtcMs"]
        if aid in last:
            previous = last[aid]
            if qtime == previous["quoteTimeUtcMs"] and q == previous:
                continue
            if qtime <= previous["quoteTimeUtcMs"] or available < previous["availableAtUtcMs"]:
                raise Invalid("peer time ordering or duplicate identity conflict")
        last[aid] = q
        yield {"type":"quote", "asset":aid, **{
            k: q[k] for k in ("quoteTimeUtcMs","receivedAtUtcMs","availableAtUtcMs","value","source","contract","sessionId")
        }, "provenance":"DELAYED" if q["latency"] == "DELAYED" else "UNKNOWN"}


def parse_window(value):
    try:
        dt = datetime.fromisoformat(value.replace("Z", "+00:00"))
        if dt.utcoffset() != timezone.utc.utcoffset(dt):
            raise ValueError
        return int(dt.timestamp() * 1000)
    except (ValueError, OverflowError) as exc:
        raise argparse.ArgumentTypeError("use an ISO timestamp with UTC offset") from exc


def main(argv=None):
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--from-utc", required=True, type=parse_window)
    p.add_argument("--to-utc", required=True, type=parse_window)
    p.add_argument("--archive", required=True, type=Path)
    p.add_argument("--output", required=True, type=Path)
    a = p.parse_args(argv)
    if not 0 < a.from_utc < a.to_utc:
        p.error("invalid UTC window")
    temp_path = None
    try:
        private_regular(a.archive, 96 * 1024 * 1024)
        if a.archive.resolve() != a.archive.absolute() or a.output.parent.resolve() != a.output.parent.absolute():
            raise Invalid("symlinked source or destination not supported")
        with a.archive.open("rb") as src, tempfile.NamedTemporaryFile(
                mode="w", encoding="utf-8", newline="\n", dir=a.output.parent,
                prefix=".shadow-peers-", delete=False) as out:
            temp_path = Path(out.name)
            n = 0
            for row in peer_rows(src, a.from_utc, a.to_utc):
                n += 1
                out.write(json.dumps(row, ensure_ascii=False, allow_nan=False, separators=(",", ":")) + "\n")
            if n == 0:
                raise Invalid("no usable peer rows")
            out.flush()
            os.fsync(out.fileno())
        os.link(temp_path, a.output)  # publish atomically and never overwrite
    except (Invalid, OSError, TypeError, ValueError) as exc:
        print("Peer projection refused: " + (str(exc) if isinstance(exc, Invalid) else type(exc).__name__), file=sys.stderr)
        return 2
    finally:
        if temp_path is not None:
            temp_path.unlink(missing_ok=True)
    return 0


if __name__ == "__main__":
    sys.exit(main())
