import io
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest

from publish_cross_assets import Invalid, Publisher, decode, mt5_rows, stdin_lines, utc_ms


class PublisherTest(unittest.TestCase):
    def setUp(self):
        self.tm = TemporaryDirectory()
        self.addCleanup(self.tm.cleanup)
        self.root = Path(self.tm.name).resolve()
        self.dest = self.root / "snapshot.json"
        self.archive = self.root / "archives"
        self.archive.mkdir()
        self.now = utc_ms() - 180_000
        self.identity = {"kind": "NOMINAL_YIELD", "source": "authorized-fixture", "contract": "UST10Y"}
        self.allow = {"US10Y": self.identity}
        self.pub = Publisher(self.dest, self.allow, self.archive)

    def row(self, offset=0, **changes):
        t = self.now + offset
        return {"id":"US10Y", **self.identity, "sessionId": "session-1", "session": "OPEN", "latency": "REALTIME",
                "value": 4.25, "quoteTimeUtcMs": t, "receivedAtUtcMs": t+1, "availableAtUtcMs": t+2, **changes}

    def read(self):
        return json.loads(self.dest.read_text(encoding="utf-8"))

    def test_causal_publication_restart_and_no_duplicate_samples(self):
        for offset in (0, 60_000, 120_000):
            self.assertTrue(self.pub.publish(self.row(offset), self.now + offset + 3))
        original = self.read()
        restarted = Publisher(self.dest, self.allow, self.archive)
        self.assertFalse(restarted.publish(self.row(120_000), self.now + 130_000))
        self.assertEqual(original, self.read())
        self.assertEqual(2, len(original["quotes"][0]["history"]))
        archives = list(self.archive.glob("*.jsonl"))
        self.assertEqual(3, sum(len(p.read_bytes().splitlines()) for p in archives))

    def test_bad_time_conflicts_and_wrong_sources_are_not_published(self):
        self.pub.publish(self.row(), self.now + 3)
        good = self.dest.read_bytes()
        for invalid in (self.row(value=500), self.row(source="not-approved"),
                        self.row(1, quoteTimeUtcMs=self.now+10),
                        self.row(-1), self.row(value=4.61), self.row(1, receivedAtUtcMs=self.now+300)):
            with self.assertRaises(Invalid):
                self.pub.publish(invalid, self.now+4)
            self.assertEqual(good, self.dest.read_bytes())

    def test_session_boundary_freshness_and_reference(self):
        self.pub.publish(self.row(), self.now+3)
        q = self.row(60_000, sessionId="session-2")
        ref_keys = ("kind", "source", "contract", "sessionId", "value", "quoteTimeUtcMs", "receivedAtUtcMs", "availableAtUtcMs")
        ref = {k: self.row()[k] for k in ref_keys}
        q["reference"] = {"basis":"PREVIOUS_SESSION_CLOSE","point":ref,"sessionId":"session-1"}
        self.pub.publish(q,self.now+60_003)
        x = self.read()["quotes"][0]
        self.assertFalse(x["history"])
        self.assertEqual("session-1",x["reference"]["sessionId"])
        q["session"] = "CLOSED"
        q["receivedAtUtcMs"] = self.now+60_010
        q["availableAtUtcMs"] = self.now+60_011
        self.pub.publish(q,self.now+60_012)
        self.assertEqual(self.now+60_002, self.read()["quotes"][0]["availableAtUtcMs"])

    def test_rejects_symlink_and_unexpected_json(self):
        victim = self.root / "victim"
        victim.write_bytes(b"unchanged")
        self.dest.symlink_to(victim)
        with self.assertRaises(Invalid):
            self.pub.publish(self.row(),self.now+3)
        self.assertEqual(b"unchanged",victim.read_bytes())
        with self.assertRaises(Invalid):
            decode('{"x":1,"x":2}')
        with self.assertRaises(Invalid):
            list(stdin_lines(io.BytesIO(b"x" * 40000)))

    def test_mt5_quote_path_uses_only_top_of_book_without_claiming_live(self):
        class OnlyQuote:
            def symbol_info_tick(self,symbol):
                self.assertion = symbol
                return type("Tick",(),{"bid":4.2,"ask":4.3,"time_msc":utc_ms()-10})()
        mt = OnlyQuote()
        q, = mt5_rows({"assets":{"US10Y":{**self.identity,"symbol":".samples.10Y"}}}, mt)
        self.assertEqual(".samples.10Y", mt.assertion)
        self.assertAlmostEqual(4.25,q["value"])
        self.assertEqual("UNKNOWN", q["session"])
        self.assertEqual("UNKNOWN", q["latency"])


if __name__ == "__main__":
    unittest.main()
