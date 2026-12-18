import contextlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from io import BytesIO, StringIO
import json
import os
from pathlib import Path
from tempfile import TemporaryDirectory
from threading import Thread
import unittest
from unittest.mock import patch
from urllib.error import HTTPError

import watchdog


@contextlib.contextmanager
def fixture_server(responses):
    class Handler(BaseHTTPRequestHandler):
        def do_GET(self):
            calls.append(self.path)
            code, body, redirect = next(response)
            self.send_response(code)
            if redirect:
                self.send_header("Location", "/secret")
            self.end_headers()
            self.wfile.write(body)

        def log_message(self, *_):
            pass

    response = iter(responses)
    calls = []
    with ThreadingHTTPServer(("127.0.0.1", 0), Handler) as server:
        thread = Thread(target=server.serve_forever, args=(0.01,), daemon=True)
        thread.start()
        try:
            yield f"http://127.0.0.1:{server.server_port}/actuator/health", calls
        finally:
            server.shutdown()
            thread.join()


class WatchdogTest(unittest.TestCase):
    def test_once_uses_two_read_only_health_routes_and_returns_nonzero_on_failure(self):
        output = StringIO()
        with fixture_server([(200, b'{"status":"UP"}', False), (503, b"secret account data", False)]) as (url, calls):
            with contextlib.redirect_stdout(output), patch.dict(os.environ, {"ALPHARSIX_WATCHDOG_WEBHOOK": "unused-secret"}):
                rc = watchdog.main(["--admin-url", url, "--edge-url", url, "--once"])
        self.assertEqual(rc, 1)
        self.assertEqual(calls, ["/actuator/health"] * 2)
        events = [json.loads(line) for line in output.getvalue().splitlines()]
        self.assertEqual([(e["check"], e["state"], e["reason"]) for e in events],
                         [("admin", "UP", "UP"), ("dashboard_edge", "DOWN", "HTTP_503")])
        self.assertNotIn("secret", output.getvalue())

    def test_redirect_never_followed_and_html_never_healthy(self):
        with fixture_server([(302, b"", True), (200, b"<html></html>", False)]) as (url, calls):
            self.assertEqual(watchdog.probe(url, 1), (False, "HTTP_302"))
            self.assertEqual(watchdog.probe(url, 1), (False, "INVALID_HEALTH_RESPONSE"))
        self.assertEqual(calls, ["/actuator/health", "/actuator/health"])

    def test_full_loop_debounces_failure_and_recovery_and_delivers_only_transitions(self):
        up = (200, b'{"status":"UP"}', False)
        down = (200, b'{"status":"OUT_OF_SERVICE"}', False)
        admin = [down, up, down, down, down, down, up, down, up, up, up]
        with fixture_server(admin) as (admin_url, _), fixture_server([up] * len(admin)) as (edge_url, _):
            output = StringIO()
            with contextlib.redirect_stdout(output), patch("watchdog.time.monotonic", return_value=0.0), \
                 patch.dict(os.environ, {"ALPHARSIX_WATCHDOG_WEBHOOK": "https://webhook.example/token"}), \
                 patch("watchdog.deliver", side_effect=[False, True]) as notify:
                cycles = 0
                def sleep(_):
                    nonlocal cycles
                    cycles += 1
                    if cycles == len(admin):
                        raise KeyboardInterrupt
                # Run the same CLI entry point while injecting only its loop clock.
                real_watch = watchdog.watch
                with patch("watchdog.watch", side_effect=lambda *args: real_watch(*args, sleep=sleep)):
                    rc = watchdog.main(["--admin-url", admin_url, "--edge-url", edge_url,
                                        "--failure-threshold", "3", "--recovery-threshold", "2"])
            self.assertEqual(rc, 0)
        events = [json.loads(line) for line in output.getvalue().splitlines()]
        self.assertEqual([e["state"] for e in events], ["DOWN", "DELIVERY_FAILED", "RECOVERED"])
        self.assertTrue(all(e["check"] == "admin" for e in events))
        self.assertEqual(notify.call_count, 2)
        self.assertNotIn("token", output.getvalue())

    def test_delivery_retry_budget_and_no_retry_on_permanent_failure(self):
        class Opener:
            def __init__(self, code):
                self.code = code
                self.calls = 0

            def open(self, req, timeout):
                self.calls += 1
                self.request = req
                raise HTTPError(req.full_url, self.code, "private", None, BytesIO(b"secret"))

        for error, attempts, delays in [(503, 3, [0.5, 1.0]), (403, 1, []), (302, 1, [])]:
            opener = Opener(error)
            waits = []
            event = watchdog.record("admin", "DOWN", "UNREACHABLE")
            self.assertFalse(watchdog.deliver("https://example.com/token", event, 1, opener=opener, sleep=waits.append))
            self.assertEqual(opener.calls, attempts)
            self.assertEqual(waits, delays)
            self.assertEqual(json.loads(opener.request.data), event)

    def test_event_log_survives_reopen_and_once_does_not_write_it(self):
        with TemporaryDirectory() as temp, contextlib.redirect_stdout(StringIO()):
            path = Path(temp) / "watchdog.jsonl"
            for state in ("DOWN", "RECOVERED"):
                with fixture_server([(200, b'{"status":"UP"}', False)] * 2) as (url, _):
                    watchdog.main(["--admin-url", url, "--edge-url", url,
                                   "--event-log", str(path), "--once"])
                self.assertEqual(path.exists(), state == "RECOVERED")
                log = watchdog.IncidentLog(path, maxBytes=1024, backupCount=3, encoding="utf-8")
                try:
                    watchdog.emit(watchdog.record("admin", state, "TEST"), log)
                finally:
                    log.close()
            self.assertEqual([json.loads(line)["state"] for line in path.read_text().splitlines()],
                             ["DOWN", "RECOVERED"])

    def test_secret_not_echoed_when_configuration_is_rejected(self):
        output = StringIO()
        with contextlib.redirect_stderr(output), self.assertRaises(SystemExit) as exc, \
             patch.dict(os.environ, {"ALPHARSIX_WATCHDOG_WEBHOOK": "http://private.example/secret"}):
            watchdog.main(["--admin-url", "http://127.0.0.1:8089/actuator/health",
                           "--edge-url", "http://127.0.0.1:8088/actuator/health"])
        self.assertEqual(exc.exception.code, 2)
        self.assertNotIn("secret", output.getvalue())


if __name__ == "__main__":
    unittest.main()
