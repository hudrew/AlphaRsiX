#!/usr/bin/env python3
"""Read-only AlphaRsiX process/edge watchdog. Run on a separate host."""
import argparse
from dataclasses import dataclass
from datetime import datetime, timezone
from http.client import HTTPException
import json
import logging
from logging.handlers import RotatingFileHandler
import math
import os
import time
from urllib.error import HTTPError, URLError
from urllib.parse import urlsplit
from urllib.request import HTTPRedirectHandler, ProxyHandler, Request, build_opener


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


# Do not leak to a proxy inherited from the operator's shell.
OPENER = build_opener(ProxyHandler({}), NoRedirect())
MAX_HEALTH_BYTES = 8192
NOTIFY_ATTEMPTS = 3


def checked_url(value, webhook=False):
    # Do not echo invalid URLs: they can contain webhook credentials.
    try:
        parsed = urlsplit(value)
        valid = (
            parsed.scheme in ({"https"} if webhook else {"http", "https"})
            and parsed.hostname and parsed.username is None and parsed.password is None
            and parsed.fragment == "" and all(c not in value for c in "\r\n\t ")
        )
        _ = parsed.port
    except ValueError:
        valid = False
    if not valid or (not webhook and (parsed.path != "/actuator/health" or parsed.query)):
        raise ValueError("invalid watchdog URL; see scripts/monitoring/README.md")
    return value


def probe(url, timeout, *, opener=OPENER):
    try:
        request = Request(url, headers={"Accept": "application/json"}, method="GET")
        with opener.open(request, timeout=timeout) as resp:
            if resp.status != 200:
                return False, "HTTP_" + str(resp.status)
            raw = resp.read(MAX_HEALTH_BYTES + 1)
        if len(raw) > MAX_HEALTH_BYTES:
            return False, "HEALTH_RESPONSE_TOO_LARGE"
        doc = json.loads(raw)
        if not isinstance(doc, dict) or not isinstance(doc.get("status"), str):
            return False, "INVALID_HEALTH_RESPONSE"
        return (True, "UP") if doc["status"] == "UP" else (False, "HEALTH_NOT_UP")
    except HTTPError as exc:
        exc.close()
        return False, "HTTP_" + str(exc.code)
    except (URLError, OSError, HTTPException):
        return False, "UNREACHABLE"
    except (ValueError, RecursionError):
        return False, "INVALID_HEALTH_RESPONSE"


@dataclass
class CheckState:
    down: bool = False
    failures: int = 0
    successes: int = 0

    def observe(self, healthy, failure_threshold, recovery_threshold):
        if healthy:
            self.failures = 0
            self.successes = min(recovery_threshold, self.successes + 1)
            if self.down and self.successes >= recovery_threshold:
                self.down = False
                return "RECOVERED"
        else:
            self.successes = 0
            self.failures = min(failure_threshold, self.failures + 1)
            if not self.down and self.failures >= failure_threshold:
                self.down = True
                return "DOWN"
        return None


def record(check, state, reason):
    return {"check": check, "state": state, "reason": reason,
            "utc": datetime.now(timezone.utc).isoformat(timespec="seconds")}


class IncidentLog(RotatingFileHandler):
    def handleError(self, _record):
        if not getattr(self, "_warned", False):
            self._warned = True
            # Keep stdout usable for the service supervisor; never echo the path or payload.
            print(json.dumps(record("watchdog", "EVENT_LOG_WRITE_FAILED", "LOCAL_IO")), flush=True)


def emit(event, event_log=None):
    line = json.dumps(event, ensure_ascii=True)
    print(line, flush=True)
    if event_log is not None:
        event_log.handle(logging.makeLogRecord({"msg": line, "levelno": logging.INFO}))


def deliver(url, event, timeout, *, opener=OPENER, sleep=time.sleep):
    body = json.dumps(event).encode("utf-8")
    for attempt in range(NOTIFY_ATTEMPTS):
        try:
            request = Request(url, data=body, method="POST", headers={"Content-Type": "application/json"})
            with opener.open(request, timeout=timeout) as resp:
                if 200 <= resp.status < 300:
                    return True
                retryable = resp.status in (408, 429) or resp.status >= 500
        except HTTPError as exc:
            retryable = exc.code in (408, 429) or exc.code >= 500
            exc.close()
        except (URLError, OSError, HTTPException, ValueError):
            retryable = True
        if not retryable:
            break
        if attempt + 1 < NOTIFY_ATTEMPTS:
            sleep(0.5 * (2 ** attempt))
    return False


def watch(checks, opts, webhook, *, sleep=time.sleep, now=time.monotonic, event_log=None):
    states = {name: CheckState() for name in checks}
    while True:
        started = now()
        transitions = []
        all_healthy = True
        for name, url in checks.items():
            healthy, reason = probe(url, opts.timeout)
            all_healthy = all_healthy and healthy
            state = ("UP" if healthy else "DOWN") if opts.once else states[name].observe(
                healthy, opts.failure_threshold, opts.recovery_threshold
            )
            if state:
                event = record(name, state, reason)
                emit(event, event_log)
                transitions.append(event)
        if opts.once:
            return 0 if all_healthy else 1
        if webhook:
            for event in transitions:
                if not deliver(webhook, event, opts.timeout):
                    emit(record(event["check"], "DELIVERY_FAILED", event["state"]), event_log)
        sleep(max(0.0, opts.interval - (now() - started)))


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--admin-url", required=True, metavar="URL", help="Admin Actuator health URL")
    ap.add_argument("--edge-url", required=True, metavar="URL", help="Dashboard reverse-proxy health URL")
    ap.add_argument("--interval", type=float, default=30, help="Target seconds between check cycles (default: 30)")
    ap.add_argument("--timeout", type=float, default=3, help="Per-operation network timeout in seconds (default: 3)")
    ap.add_argument("--failure-threshold", type=int, default=3, help="Consecutive failures before DOWN (default: 3)")
    ap.add_argument("--recovery-threshold", type=int, default=2, help="Consecutive successes before RECOVERED (default: 2)")
    ap.add_argument("--event-log", metavar="PATH", help="Optional rotating JSONL incident log (ignored by --once)")
    ap.add_argument("--once", action="store_true", help="Print one sample and exit 1 if any check fails; no webhook")
    args = ap.parse_args(argv)
    if not all(math.isfinite(x) for x in [args.timeout, args.interval]) or not (
        0.2 <= args.timeout <= 15 and 1 <= args.interval <= 3600
        and 1 <= args.failure_threshold <= 30 and 1 <= args.recovery_threshold <= 30
    ):
        ap.error("timeout, interval or thresholds out of range")
    try:
        checks = {"admin": checked_url(args.admin_url), "dashboard_edge": checked_url(args.edge_url)}
        configured = "" if args.once else os.environ.get("ALPHARSIX_WATCHDOG_WEBHOOK", "")
        webhook = checked_url(configured, webhook=True) if configured else None
    except ValueError as exc:
        ap.error(str(exc))
    event_log = None
    try:
        if args.event_log and not args.once:
            try:
                event_log = IncidentLog(args.event_log, maxBytes=1024 * 1024, backupCount=3, encoding="utf-8")
            except (OSError, ValueError):
                ap.error("unable to open watchdog incident log")
        if event_log is not None:
            return watch(checks, args, webhook, event_log=event_log)
        return watch(checks, args, webhook)
    except KeyboardInterrupt:
        return 0
    finally:
        if event_log is not None:
            event_log.close()


if __name__ == "__main__":
    raise SystemExit(main())
