import csv
import sqlite3
import tempfile
import unittest
from pathlib import Path

from demo_news_snapshot_sync import HEADER, load_rows, local_sender, sync_once


class DemoSnapshotSyncTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.csv = Path(self.tmp.name) / "demo.csv"
        self.base = [
            "v1", "DEMO", "demo-source", "demo-source_12", "99", "26024001", "XAUUSD.s",
            "BUY", "EXECUTED", "14000", "17000", "10.50", "88", "12", "10000", "10100",
            "13100", "15", "2003.5", "2003.6", "2005.0", "1", ".5", ".01",
        ]
        self.db = sqlite3.connect(":memory:")

    def tearDown(self):
        self.db.close()
        self.tmp.cleanup()

    def write_rows(self, rows):
        with self.csv.open("w", newline="") as f:
            writer = csv.writer(f)
            writer.writerow(HEADER)
            writer.writerows(rows)

    def rows(self):
        return load_rows(self.csv, "demo-source", "XAUUSD.s", 26024001)

    def test_complete_demo_only_and_no_invented_features(self):
        self.write_rows([self.base])
        row = self.rows()[0]
        self.assertEqual(row["net_profit_usd"], 10.5)
        self.assertNotIn("r_multiple", row)
        self.assertNotIn("expected_slippage_pips", row)
        self.assertEqual(row["extra_features_json"]["news_move_bps"], 15)

    def test_reject_live_and_unclosed(self):
        for index, value in [(1, "LIVE"), (10, ""), (5, "102"), (9, "12000")]:
            row = self.base.copy()
            row[index] = value
            self.write_rows([row])
            with self.assertRaises(ValueError):
                self.rows()

    def test_partial_tail_ignored(self):
        self.write_rows([self.base])
        with self.csv.open("ab") as f:
            f.write(b"v1,DEMO,partial")
        self.assertEqual(len(self.rows()), 1)

    def test_duplicate_and_conflict(self):
        self.write_rows([self.base, self.base])
        self.assertEqual(len(self.rows()), 1)
        altered = self.base.copy()
        altered[11] = "99"
        self.write_rows([self.base, altered])
        with self.assertRaises(ValueError):
            self.rows()

    def test_restart_retry(self):
        self.write_rows([self.base])
        rows = self.rows()

        def lost(_payload):
            raise OSError("connection lost")

        with self.assertRaises(OSError):
            sync_once(self.db, rows, "demo-source", "profile", lost)

        def already_sent(payload):
            self.assertEqual(payload["runMode"], "DEMO")
            self.assertEqual(payload["datasetRole"], "TRAIN")
            return {"totalParsed": 1, "inserted": 0, "skippedDuplicates": 1, "warnings": []}

        self.assertEqual(sync_once(self.db, rows, "demo-source", "profile", already_sent), 1)
        self.assertEqual(sync_once(self.db, rows, "demo-source", "profile", already_sent), 0)
        with self.assertRaises(ValueError):
            sync_once(self.db, rows, "demo-source", "another-profile", already_sent)

    def test_partial_ack_not_committed(self):
        self.write_rows([self.base])
        with self.assertRaises(RuntimeError):
            sync_once(self.db, self.rows(), "demo-source", "profile", lambda _: {
                "totalParsed": 1, "inserted": 0, "skippedDuplicates": 0, "warnings": [],
            })
        self.assertEqual(self.db.execute("SELECT count(*) FROM sent").fetchone()[0], 0)

    def test_no_remote_endpoint(self):
        for endpoint in ["http://example.com:8088", "https://127.0.0.1:8088", "http://127.0.0.1:80/other"]:
            with self.assertRaises(ValueError):
                local_sender(endpoint, "token")
