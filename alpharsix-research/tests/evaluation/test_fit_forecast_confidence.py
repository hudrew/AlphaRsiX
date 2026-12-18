import contextlib
import hashlib
import io
import json
from pathlib import Path
import tempfile
import unittest

from alpharsix_research.evaluation.fit_forecast_confidence import fit, main


class FitForecastConfidenceTest(unittest.TestCase):
    HORIZON = 60_000
    BEGIN = 1_700_000_000_000

    def setUp(self):
        root = tempfile.TemporaryDirectory()
        self.addCleanup(root.cleanup)
        self.root = Path(root.name)
        self.review = self.root / "review.json"
        self.evidence = self.root / "oos.jsonl"
        self.output = self.root / "disabled.yaml"
        begin = self.BEGIN
        interval = self.HORIZON
        self.manifest = {
            "schema": "alpharsix-confidence-oos-review-v1",
            "split": "OOS", "source": "BROKER_NATIVE_REAL", "approved": True,
            "reviewer": "fixture-reviewer", "producer": "fixture-producer", "reviewId": "fixture-review",
            "symbol": "XAUUSD", "modelSource": "QUANT_V1", "confidenceSource": "FSM_V1",
            "trainUtcMs": [begin - 10 * interval, begin - interval],
            "oosUtcMs": [begin, begin + 150 * interval],
            "holdoutUtcMs": [begin + 151 * interval, begin + 200 * interval],
            "reviewedAtUtcMs": begin + 150 * interval,
            "horizonMs": interval,
        }
        # Deliberately non-monotonic hits in the three deciles: pools at 50%, 50%, and 75%.
        self.rows = [
            {"forecastId": f"{i:064x}", "createdAtUtcMs": begin + i * interval,
             "maturityUtcMs": begin + (i + 1) * interval, "confidence": (.25, .55, .85)[i // 40],
             "hit": i % 40 < (24, 16, 30)[i // 40], "costVerified": True,
             "source": "BROKER_NATIVE_REAL", "symbol": "XAUUSD",
             "modelSource": "QUANT_V1", "confidenceSource": "FSM_V1"}
            for i in range(120)
        ]

    def write_evidence(self):
        data = "".join(json.dumps(row) + "\n" for row in self.rows).encode()
        self.evidence.write_bytes(data)
        self.manifest["observationsSha256"] = hashlib.sha256(data).hexdigest()
        self.review.write_text(json.dumps(self.manifest), encoding="utf-8")

    def args(self):
        return ["--review-manifest", str(self.review), "--observations", str(self.evidence),
                "--output", str(self.output)]

    def test_missing_review_and_unapproved_opt_in_are_refused(self):
        with self.assertRaises(FileNotFoundError):
            fit(self.review, self.evidence)
        with contextlib.redirect_stderr(io.StringIO()), self.assertRaises(SystemExit):
            main(self.args())
        self.manifest["approved"] = False
        self.write_evidence()
        with self.assertRaisesRegex(ValueError, "approval required"):
            fit(self.review, self.evidence)
        self.assertFalse(self.output.exists())

    def test_insufficient_oos_evidence_is_refused(self):
        self.rows = self.rows[:70]
        self.write_evidence()
        with self.assertRaisesRegex(ValueError, "insufficient OOS"):
            fit(self.review, self.evidence)

    def test_overlap_and_blind_holdout_crossing_are_refused(self):
        self.rows[1]["createdAtUtcMs"] -= 500
        self.rows[1]["maturityUtcMs"] -= 500
        self.write_evidence()
        with self.assertRaisesRegex(ValueError, "overlapping"):
            fit(self.review, self.evidence)
        self.manifest["holdoutUtcMs"][0] = self.manifest["oosUtcMs"][1] - 1
        self.write_evidence()
        with self.assertRaisesRegex(ValueError, "embargo"):
            fit(self.review, self.evidence)

    def test_verified_bytes_and_cohort_are_required(self):
        self.write_evidence()
        with self.evidence.open("ab") as output:
            output.write(b" ")
        with self.assertRaisesRegex(ValueError, "SHA-256 mismatch"):
            fit(self.review, self.evidence)
        self.rows[0]["source"] = "SYNTHETIC_FROM_M1"
        self.write_evidence()
        with self.assertRaisesRegex(ValueError, "cohort"):
            fit(self.review, self.evidence)

    def test_deterministic_monotonic_disabled_yaml_and_no_overwrite(self):
        self.write_evidence()
        direct = fit(self.review, self.evidence)
        self.assertEqual(direct, fit(self.review, self.evidence))
        self.assertEqual([.5, .5, .75], [row["mappedConfidence"] for row in direct["bins"]])
        self.assertEqual([2, 5, 8], [row["bin"] for row in direct["bins"]])
        self.assertEqual(0, main([*self.args(), "--write-review-artifact"]))
        original = self.output.read_bytes()
        self.assertIn(b"active: false", original)
        self.assertIn(b"reviewOnly: true", original)
        self.assertIn(self.manifest["observationsSha256"].encode(), original)
        with contextlib.redirect_stderr(io.StringIO()), self.assertRaises(SystemExit):
            main([*self.args(), "--write-review-artifact"])
        self.assertEqual(original, self.output.read_bytes())


if __name__ == "__main__":
    unittest.main()
