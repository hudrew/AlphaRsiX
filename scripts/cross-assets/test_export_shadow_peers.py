import io
import json
import unittest

from export_shadow_peers import peer_rows
from publish_cross_assets import Invalid


def rows(*values):
    return io.BytesIO("".join(json.dumps(v) + "\n" for v in values).encode())


def sample(**updates):
    return {"id": "US10Y", "kind": "NOMINAL_YIELD", "source": "fixture", "contract": "UST10Y", "sessionId": "us-day",
            "value": 4.2, "quoteTimeUtcMs": 1000, "receivedAtUtcMs": 1001, "availableAtUtcMs": 1002,
            "session": "OPEN", "latency": "REALTIME", **updates}


class ExportTest(unittest.TestCase):
    def test_display_input_does_not_claim_native_evidence(self):
        projected = list(peer_rows(rows(sample(), sample()), 1000, 5000))
        self.assertEqual(1, len(projected))
        self.assertEqual("UNKNOWN", projected[0]["provenance"])
        self.assertEqual("US10Y", projected[0]["asset"])
        self.assertNotIn("ask", projected[0])

    def test_skips_proxy_and_non_open(self):
        self.assertFalse(list(peer_rows(rows(sample(kind="ZN_FUTURES", value=110),
            sample(session="UNKNOWN"), sample(id="DXY",kind="USD_PROXY")), 1000, 5000)))

    def test_fails_mixed_data_and_conflicting_quotes(self):
        with self.assertRaises(Invalid):
            list(peer_rows(rows(sample()), 1001, 5000))
        with self.assertRaises(Invalid):
            list(peer_rows(rows(sample(), sample(value=4.4)), 1000, 5000))


if __name__ == "__main__":
    unittest.main()
