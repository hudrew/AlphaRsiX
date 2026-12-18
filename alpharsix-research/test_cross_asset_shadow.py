import io
import json
from pathlib import Path
import tempfile
import unittest

import cross_asset_shadow as s


T = 1_750_000_020_000
M = s.MINUTE


def public_plan():
    return {
        "schema": "cross-asset-shadow-plan-v1", "train": [T, T + 2_460 * M],
        "valid": [T + 2_520 * M, T + 4_980 * M], "oos": [T + 5_040 * M, T + 7_500 * M],
        "groups": ["dollar"], "thresholdBp": {"5": 1.0, "15": 1.0, "60": 1.0},
        "coverage": .5, "stepMinutes": 5,
    }


def quote(asset, minute, price, *, available=None, source="SIM_FIXTURE", contract=None, provenance="SYNTHETIC"):
    t = T + minute * M
    a = t if available is None else available
    return {"type": "quote", "asset": asset, "quoteTimeUtcMs": t, "receivedAtUtcMs": a,
            "availableAtUtcMs": a, "source": source, "contract": contract or asset,
            "sessionId": "SIM_FIXTURE_SESSION", "provenance": provenance, "value": price}


def stream(rows):
    return io.BytesIO("".join(json.dumps(r) + "\n" for r in rows).encode())


class ShadowTest(unittest.TestCase):
    def test_malformed_partition_and_impostor_metadata_fail_closed(self):
        p = public_plan()
        p["valid"][0] -= 1
        with self.assertRaisesRegex(ValueError, "embargo"):
            s.plan(json.dumps(p))
        p = s.plan(json.dumps(public_plan()))
        with self.assertRaisesRegex(ValueError, "unexpected"):
            s.load(stream([dict(quote("XAUUSD", 0, 2400), split="HOLDOUT")]), p)
        with self.assertRaisesRegex(ValueError, "timestamps"):
            s.load(stream([quote("XAUUSD", 1, 2400, available=T)]), p)
        with self.assertRaisesRegex(ValueError, "outside"):
            s.load(stream([quote("XAUUSD", 7_501, 2400)]), p)
        with self.assertRaisesRegex(ValueError, "symlink|forbidden"):
            s.evaluate(Path("HOLDOUT") / "manifest.json", Path("normal.jsonl"))

    def test_causal_history_preserves_missingness_and_rejects_source_changes(self):
        p = s.plan(json.dumps(public_plan()))
        # At T+30, the latest quote has been sent but not yet observable.
        rows = [quote("XAUUSD", 27, 2400), quote("XAUUSD", 28, 2401),
                quote("XAUUSD", 30, 2410, available=T + 31 * M),
                quote("XAUUSD", 31, 2420, available=T + 32 * M, contract="OTHER")]
        data, *_ = s.load(stream(rows), p)
        gold = data["XAUUSD"]
        self.assertIsNone(gold.at(T + 30 * M, 90_000))
        self.assertEqual(gold.at(T + 31 * M, 90_000).value, 2410)
        self.assertFalse(gold.unbroken(gold.rows[-2], gold.rows[-1]))
        self.assertFalse(gold.unbroken(gold.rows[0], gold.rows[-2]))  # gap between constituents
        with self.assertRaisesRegex(ValueError, "sequence"):
            s.load(stream(rows[::-1]), p)

    def test_abstention_not_flat_and_same_count_with_conflicting_classes(self):
        def sample(i, y):
            return s.Sample(i * M, (), {}, y, "ASIA_OTHER", False, None, None)
        rs = [sample(1, 0), sample(2, 1), sample(3, 2)]
        scores = [(0.95, .02, .03), (.05, .93, .02), (.1, .2, .7)]
        m = s.metrics(rs, scores, s.equal_mask(scores, rs, 1))
        self.assertEqual(m["covered"], 1)
        self.assertEqual(m["abstained"], 2)
        self.assertEqual(m["classes"]["FLAT"]["predicted"], 0)
        self.assertEqual(m["classes"]["FLAT"]["recall_including_abstention"], 0)
        self.assertIsNone(m["execution_diagnostic"]["mean_bp"])
        self.assertIsNone(s.ci(rs, scores, scores, 3)["interval"])

    def test_reproducible_model_and_all_three_horizons_inactive(self):
        # Minute history with repeated trends and flat periods, plus a synthetic dollar stream.
        p = public_plan()
        rows = []
        gold = 2400
        usd = 103
        for i in range(7_500):
            phase = i // 151 % 3
            drift = (-.08, 0.0, .08)[phase]
            gold += drift
            usd -= .1 * drift
            rows.extend((quote("XAUUSD", i, gold), quote("DXY", i, usd)))
        with tempfile.TemporaryDirectory() as td:
            d = Path(td)
            (d / "plan.json").write_text(json.dumps(p))
            (d / "input.jsonl").write_bytes(stream(rows).getvalue())
            report = s.evaluate(d / "plan.json", d / "input.jsonl")
        self.assertFalse(report["active"])
        self.assertFalse(report["promotionAllowed"])
        self.assertEqual([h["horizonMinutes"] for h in report["horizons"]], [5, 15, 60])
        for h in report["horizons"]:
            self.assertEqual(h["status"], "SYNTHETIC_OR_UNVERIFIED")
            self.assertFalse(h["promotionAllowed"])
            self.assertEqual(h["models"]["CROSS_ASSET"]["oos_equal_count_retrospective"]["covered"],
                             h["models"]["XAU_ONLY"]["oos_equal_count_retrospective"]["covered"])
            self.assertGreater(h["counts"]["oos"]["sample"], 30)
            self.assertGreater(h["counts"]["oos"]["warmup_purged"], 0)
            self.assertEqual(h["existing_baseline"]["status"], "MISSING_POINT_IN_TIME_OUTPUT")

    def test_no_existing_baseline_issued_late(self):
        p = s.plan(json.dumps(public_plan()))
        with self.assertRaisesRegex(ValueError, "existing"):
            s.load(stream([{"type": "existing", "horizonMinutes": 5, "issuedAtUtcMs": T,
                            "availableAtUtcMs": T + 1, "probabilities": dict(DOWN=.2, FLAT=.1, UP=.7)}]), p)


if __name__ == "__main__":
    unittest.main()
