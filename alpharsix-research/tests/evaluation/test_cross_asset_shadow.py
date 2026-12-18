import io
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import alpharsix_research.evaluation.cross_asset_shadow as s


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

    def test_full_grid_breakdown_and_unsettled_issue_reserves_window(self):
        p = s.plan(json.dumps(public_plan()))
        p["train"] = [T, T + 50 * M]
        p["stepMinutes"] = 1
        rows = []
        for i in range(50):
            # Break gold after issue 18, before its maturity 23.
            if i != 20:
                rows.append(quote("XAUUSD", i, 2400 + i))
            # A distinct peer outage later removes eligibility once gold rewarms.
            if i != 40:
                rows.append(quote("DXY", i, 103))
        data, *_ = s.load(stream(rows), p)
        rs, cs = s.samples(data, p, "train", 5, {T + 17 * M})
        self.assertEqual(cs["planned_grid"], 50)
        self.assertEqual(cs["right_edge_purged"], 5)
        self.assertEqual(cs["high_event_abstained"], 1)
        self.assertGreater(cs["overlap_purged"], 0)
        self.assertGreater(cs["missing_gold_or_boundary"], 0)
        self.assertGreater(cs["missing_factor_or_boundary"], 0)
        self.assertEqual(cs["unsettled_label_gap_or_boundary"], 1)
        self.assertEqual(cs["planned_grid"], sum(cs[k] for k in s._EXCLUSIONS) + len(rs))
        self.assertEqual(rs[0].t, T + 18 * M)
        self.assertIsNone(rs[0].truth)
        self.assertFalse(any(T + 18 * M < r.t < T + 23 * M for r in rs))
        stats = s.decision_accounting(rs, cs, [(0.05, 0.05, 0.9)] * len(rs), .4)
        self.assertEqual(stats["issued_unsettled"], 1)
        self.assertEqual(stats["issued"], len(rs))
        self.assertEqual(stats["issued_coverage_full_grid"], len(rs) / 50)
        self.assertEqual(stats["confidence_abstentions"], 0)
        stats = s.decision_accounting(rs, cs, [(0.33, 0.34, 0.33)] * len(rs), .4)
        self.assertEqual(stats["confidence_abstentions"], len(rs))
        self.assertEqual(stats["issued"], 0)
        self.assertEqual(s.decision_accounting(rs, cs)["not_run_on_eligible"], len(rs))

    def test_no_run_includes_denominator_and_embargo_grid(self):
        p = s.plan(json.dumps(public_plan()))
        data, *_ = s.load(stream([]), p)
        result = s.run(p, data, {}, set())
        for h in result:
            tc, vc, oc = (h["counts"][k] for k in ("train", "valid", "oos"))
            self.assertEqual(h["status"], "INSUFFICIENT_DATA")
            self.assertEqual(h["full_grid_including_embargo"], tc["planned_grid"] + vc["planned_grid"]
                             + oc["planned_grid"] + sum(h["embargo_grid_slots"].values()))
            self.assertEqual(h["models"]["XAU_ONLY"]["status"], "NOT_RUN")
            self.assertEqual(h["models"]["CROSS_ASSET"]["oos_decision_accounting"]["planned_grid"], oc["planned_grid"])
            self.assertEqual(h["models"]["CROSS_ASSET"]["oos_decision_accounting"]["issued"], 0)

    def test_oos_shortfall_and_future_settlement_do_not_change_frozen_policy(self):
        p = s.plan(json.dumps(public_plan()))

        def replay(censor_valid):
            def fake_samples(data, plan, segment, horizon, blocked, required=None):
                start, end = p[segment]
                rows = []
                for i in range(35):
                    known = segment == "train" or (segment == "valid" and not censor_valid) or i < 10
                    groups = p["groups"] if required is None else required
                    rows.append(s.Sample(start + i * M, (i % 3,), {g: (i % 4,) for g in groups},
                                         i % 3 if known else None, "ASIA_OTHER", False, None, None))
                return rows, {"planned_grid": s.grid_slots(start, end, p["stepMinutes"] * M)}
            with patch.object(s, "samples", side_effect=fake_samples):
                return s.run(p, {}, {}, set())[0]

        before, after = replay(False), replay(True)
        self.assertEqual(after["status"], "INSUFFICIENT_DATA")
        for model in ("XAU_ONLY", "CROSS_ASSET"):
            a, b = before["models"][model], after["models"][model]
            self.assertEqual(a["valid_margin_cutoff"], b["valid_margin_cutoff"])
            self.assertEqual(a["oos_decision_accounting"], b["oos_decision_accounting"])
            self.assertEqual(b["status"], "FROZEN_POLICY_REPLAY")
            self.assertGreater(b["oos_decision_accounting"]["issued_unsettled"], 0)

    def test_no_existing_baseline_issued_late(self):
        p = s.plan(json.dumps(public_plan()))
        with self.assertRaisesRegex(ValueError, "existing"):
            s.load(stream([{"type": "existing", "horizonMinutes": 5, "issuedAtUtcMs": T,
                            "availableAtUtcMs": T + 1, "probabilities": dict(DOWN=.2, FLAT=.1, UP=.7)}]), p)


if __name__ == "__main__":
    unittest.main()
