"""Regression checks for native MT5 quote-change flags (no terminal or credentials)."""
import tempfile
import unittest
from pathlib import Path

from alpharsix_research.data.ingest_ticks import audit_raw_csv, main

HEADER = '<DATE>\t<TIME>\t<BID>\t<ASK>\t<LAST>\t<VOLUME>\t<FLAGS>\n'


def row(t, bid, ask, flag):
    return f'2026.12.16\t{t}\t{bid}\t{ask}\t\t\t{flag}\n'


class NativeMt5FlagsTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.seed = row('04:30:00.000', '3673.69', '3673.91', 6)

    def raw(self, name, content):
        p = self.root / name
        p.write_text(HEADER + content, encoding='utf-8')
        return p

    def audit(self, *paths):
        return audit_raw_csv(list(paths), 'XAUUSD', 'UTC', self.root / 'out', verify_mt5_flags=True)

    def test_verified_native_updates_remain_diagnostic_only(self):
        first = self.seed + row('04:30:00.050', '3673.70', '', 2)
        first += row('04:30:00.050', '', '3673.92', 4)
        p = self.raw('a.csv', first)
        report = self.audit(p)
        self.assertEqual(report['valid_rows'], 3)
        self.assertEqual(report['same_ms_rows'], 1)
        self.assertFalse(report['clean_original_bid_ask'])
        self.assertEqual(report['native_mt5_flags'], {
            'passed': True, 'verified_single_sided_updates': 2, 'rejected_rows': 0,
            'scope': 'diagnostic_only_not_train_admission',
        })
        self.assertEqual(p.read_text(encoding='utf-8'), HEADER + first)
        self.assertFalse((self.root / 'out' / 'XAUUSD.json').exists())

    def test_mismatch_and_following_delta_rejected_until_reseeded(self):
        p = self.raw('a.csv', self.seed + row('04:30:00.050', '3673.70', '', 6)
                     + row('04:30:00.100', '', '3673.92', 4)
                     + row('04:30:00.150', '3673.71', '3673.92', 6))
        report = self.audit(p)
        self.assertEqual(report['valid_rows'], 2)
        self.assertEqual(report['native_mt5_flags']['rejected_rows'], 2)
        self.assertFalse(report['native_mt5_flags']['passed'])

    def test_no_carry_between_files(self):
        a = self.raw('a.csv', self.seed)
        b = self.raw('b.csv', row('04:30:00.050', '', '3673.92', 4))
        self.assertEqual(self.audit(a, b)['native_mt5_flags']['rejected_rows'], 1)

    def test_no_carry_after_long_gap(self):
        p = self.raw('a.csv', self.seed + row('04:35:00.001', '', '3673.92', 4))
        self.assertEqual(self.audit(p)['native_mt5_flags']['rejected_rows'], 1)

    def test_reject_absent_flags_bad_quote_and_earlier_tick(self):
        cases = [
            row('04:30:00.100', '3673.70', '', ''),
            row('04:30:00.100', '3674.00', '', 2),
            row('04:29:59.999', '3673.70', '3673.92', 6),
            row('04:30:00.100', '', '', 8),
        ]
        for body in cases:
            with self.subTest(body=body):
                self.assertEqual(self.audit(self.raw('a.csv', self.seed + body))['native_mt5_flags']['rejected_rows'], 1)

    def test_incorrect_header_fails_closed(self):
        p = self.root / 'a.csv'
        p.write_text(HEADER.replace('<FLAGS>', '<UNVERIFIED>') + self.seed, encoding='utf-8')
        with self.assertRaisesRegex(ValueError, 'exact FLAGS header'):
            self.audit(p)

    def test_cli_failure_exit_and_default_unchanged(self):
        p = self.raw('a.csv', self.seed + row('04:30:00.050', '3673.70', '', 6))
        args = ['audit', str(p), '--symbol', 'XAUUSD', '--clock', 'UTC', '--out', str(self.root / 'cli')]
        self.assertEqual(main(args), 0)
        self.assertEqual(main(args + ['--verify-mt5-flags']), 2)


if __name__ == '__main__':
    unittest.main()
