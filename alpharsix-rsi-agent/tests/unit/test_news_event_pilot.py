import unittest

from alpharsix_rsi.analytics.news_event_pilot import Event, Policy, Quote, replay


class NewsEventPilotTest(unittest.TestCase):
    def setUp(self):
        self.event = Event("test", "CPI", 10_000, 10_100)
        self.policy = Policy(3000, 3000, 4, 3, 1000, 1000, 0.25, 0.5)

    def quotes(self, sign=1, gap=False):
        data = []
        for t in range(9000, 19000, 1000):
            if gap and t == 11000:
                continue
            mid = 2000 + sign * max(0, (t - 10_000) / 1000)
            data.append(Quote(t, mid - 0.1, mid + 0.1))
        return data

    def test_three_second_momentum_buy_and_cost(self):
        row = replay(self.quotes(), [self.event], self.policy)[0]
        self.assertEqual(row["status"], "MODELED_CLOSED")
        self.assertEqual(row["direction"], "BUY")
        self.assertEqual(row["decision_utc_ms"], 13000)
        self.assertEqual(row["entry_utc_ms"], 14000)
        self.assertEqual(row["exit_utc_ms"], 17000)
        self.assertLess(row["net_return_bps"], 15)
        self.assertGreater(row["net_return_bps"], 0)

    def test_sell_uses_executable_sides(self):
        row = replay(self.quotes(-1), [self.event], self.policy)[0]
        self.assertEqual(row["direction"], "SELL")
        self.assertGreater(row["net_return_bps"], 0)

    def test_low_move_skips_and_keeps_zero(self):
        policy = Policy(3000, 3000, 100, 3, 1000, 1000, 0.25, 0.5)
        row = replay(self.quotes(), [self.event], policy)[0]
        self.assertEqual((row["status"], row["net_return_bps"]), ("SKIPPED", 0.0))

    def test_gap_is_not_zero(self):
        row = replay(self.quotes(gap=True), [self.event], self.policy)[0]
        self.assertEqual((row["reason"], row["net_return_bps"]), ("OBSERVATION_GAP", None))

    def test_delayed_news_ignored(self):
        event = Event("late", "CPI", 10_000, 14_000)
        row = replay(self.quotes(), [event], self.policy)[0]
        self.assertEqual(row["reason"], "EVENT_NOT_AVAILABLE_AT_DECISION")

    def test_missing_exit_is_unknown(self):
        row = replay(self.quotes()[:6], [self.event], self.policy)[0]
        self.assertEqual(row["reason"], "MISSING_EXIT_OR_GAP")
        self.assertIsNone(row["net_return_bps"])

    def test_simultaneous_releases_not_independent(self):
        event2 = Event("other", "NFP", 10_000, 10_200)
        rows = replay(self.quotes(), [self.event, event2], self.policy)
        self.assertTrue(all(r["reason"] == "OVERLAPPING_EVENTS" for r in rows))

    def test_invalid_quote_rejected(self):
        with self.assertRaises(ValueError):
            replay([Quote(9000, 2000, 1999)], [self.event], self.policy)

    def test_prefix_determines_signal_not_future(self):
        base = replay(self.quotes(), [self.event], self.policy)[0]
        quotes = self.quotes()
        quotes[-2] = Quote(quotes[-2].utc_ms, 1990, 1991)
        changed = replay(quotes, [self.event], self.policy)[0]
        self.assertEqual(base["direction"], changed["direction"])
        self.assertEqual(base["decision_utc_ms"], changed["decision_utc_ms"])
        self.assertNotEqual(base["net_return_bps"], changed["net_return_bps"])
