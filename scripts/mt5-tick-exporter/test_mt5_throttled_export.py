"""Deterministic route B tests; no MT5 package, process, credentials, or network."""
import csv
from pathlib import Path
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch

import mt5_throttled_export as tool


BASE = 1_735_689_600_000


def tick(ms, **changes):
    return dict(dict(time=ms // 1_000, time_msc=ms, bid=2600.5, ask=2600.6, last=0,
                     flags=2, volume=0), **changes)


class Reader:
    def __init__(self, fail_once=None):
        self.fail_once, self.calls = fail_once, []

    def read(self, symbol, left, right):
        self.calls.append((symbol, left, right))
        if left == self.fail_once:
            self.fail_once = None
            raise ValueError('Unfinished chunk')
        if left == BASE + tool.HOUR_MS:
            return []
        return [tick(left), tick(left + 123), tick(right)]


class ExportTest(unittest.TestCase):
    def opts(self, root, **kwargs):
        return dict(dict(out=root / 'archive', symbol='XAUUSD', broker_symbol='XAUUSD.s',
                         venue='Bybit-Live-2', clock='UTC', start=BASE, end=BASE + 3 * tool.HOUR_MS,
                         chunk_hours=1, sleep_ms=300, sleeper=lambda _: None), **kwargs)

    def test_resume_validates_hash_and_keeps_empty_window(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            opts = self.opts(root)
            reader = Reader(fail_once=BASE + tool.HOUR_MS)
            with self.assertRaisesRegex(ValueError, 'Unfinished'):
                tool.export(reader, **opts)
            self.assertFalse((opts['out'] / 'raw_archive_manifest.json').exists())
            manifest = tool.export(reader, **dict(opts, resume=True))
            self.assertEqual((manifest['clock'], manifest['rows'], manifest['empty_chunks']), ('UTC', 4, 1))
            self.assertEqual([call[1] for call in reader.calls],
                             [BASE, BASE + tool.HOUR_MS, BASE + tool.HOUR_MS, BASE + 2 * tool.HOUR_MS])
            with (opts['out'] / manifest['chunks'][0]['file']).open(newline='') as source:
                rows = list(csv.reader(source, dialect='excel-tab'))
            self.assertEqual(rows[0], list(tool.HEADER))
            self.assertEqual(rows[2][:2], ['2025.01.01', '00:00:00.123'])
            from alpharsix_research.data.ingest_ticks import audit_raw_csv
            shards = [opts['out'] / chunk['file'] for chunk in manifest['chunks']]
            audit = audit_raw_csv(shards, 'XAUUSD', 'UTC', root / 'audit')
            self.assertEqual(audit['total_rows'], 4)
            self.assertTrue(audit['clean_original_bid_ask'])
            (opts['out'] / manifest['chunks'][0]['file']).write_text('modified', encoding='utf-8')
            with self.assertRaisesRegex(ValueError, 'SHA-256'):
                tool.export(reader, **dict(opts, resume=True))

    def test_rejects_wrong_scope_crossed_quote_and_output_in_git(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            opts = self.opts(root)
            with self.assertRaisesRegex(ValueError, 'Invalid original'):
                tool.export(SimpleNamespace(read=lambda *_: [tick(BASE, bid=9999)]), **opts)
            self.assertFalse((opts['out'] / 'raw_archive_manifest.json').exists())
            with self.assertRaisesRegex(ValueError, 'must match'):
                tool.export(Reader(), **dict(opts, resume=True, venue='Other'))
            (root / '.git').mkdir()
            with self.assertRaisesRegex(ValueError, 'outside Git'):
                tool.export(Reader(), **dict(opts, out=root / 'second'))

    def test_server_clock_roundtrip_and_dst_boundaries(self):
        cases = [('US_DST_EET', '2025-03-10T00:00:00Z', 3),
                 ('EU_DST_EET', '2025-03-10T00:00:00Z', 2),
                 ('EU_DST_EET', '2025-04-01T00:00:00Z', 3)]
        from alpharsix_research.data.ingest_ticks import audit_raw_csv
        for clock, start, hour in cases:
            with self.subTest(clock=clock, start=start), tempfile.TemporaryDirectory() as temp:
                root = Path(temp)
                left = tool.utc_whole_second(start)
                def fetch(symbol, sdk_start, sdk_end, flags):
                    self.assertEqual((sdk_start.hour, sdk_end.hour), (hour, hour))
                    self.assertEqual(sdk_start.tzname(), 'UTC')
                    return [tick(int(sdk_start.timestamp()) * 1000 + 123),
                            tick(int(sdk_end.timestamp()) * 1000)]
                mt5 = SimpleNamespace(COPY_TICKS_ALL=1, symbol_info=lambda _: SimpleNamespace(select=True),
                                      last_error=lambda: (1, 'OK'), copy_ticks_range=fetch)
                reader = tool.TerminalReader(mt5, root / 'terminal64.exe', 'Demo-test', clock)
                reader._check = lambda: None
                options = self.opts(root, clock=clock, start=left, end=left + 1000)
                manifest = tool.export(reader, **options)
                self.assertEqual((manifest['clock'], manifest['start_ms'], manifest['rows']), (clock, left, 1))
                path = options['out'] / manifest['chunks'][0]['file']
                self.assertIn(f'{hour:02}:00:00.123', path.read_text())
                audit = audit_raw_csv([path], 'XAUUSD', clock, root / 'audit')
                self.assertTrue(audit['clean_original_bid_ask'])
                self.assertEqual(audit['total_rows'], 1)
                with self.assertRaisesRegex(ValueError, 'must match'):
                    tool.export(reader, **dict(options, resume=True, clock='UTC'))

        spring = tool.utc_whole_second('2025-03-09T00:00:00Z')
        ranges = list(tool._sdk_ranges(spring - 1000, spring + 1000, 'US_DST_EET'))
        self.assertEqual([(item[2].hour, item[3].hour) for item in ranges], [(1, 2), (3, 3)])

    def test_wait_for_new_terminal_before_enforcing_permissions(self):
        with tempfile.TemporaryDirectory() as temp, patch.object(tool.time, 'sleep') as sleep:
            root = Path(temp)
            ready = SimpleNamespace(connected=True, trade_allowed=False, path=str(root), data_path=str(root))
            sdk = SimpleNamespace(initialize=Mock(side_effect=[False, True, True]), shutdown=Mock(),
                                  terminal_info=Mock(side_effect=[SimpleNamespace(connected=False), ready, ready]),
                                  account_info=Mock(return_value=SimpleNamespace(
                                      trade_allowed=False, server='Demo-test', login=123)))
            with tool.TerminalReader(sdk, root / 'terminal64.exe', 'Demo-test', 'UTC', startup_attempts=3):
                self.assertEqual(sdk.initialize.call_count, 3)
                self.assertEqual(sleep.call_count, 2)
                self.assertEqual(sdk.account_info.call_count, 1)
            self.assertEqual(sdk.shutdown.call_count, 3)

    def test_portable_terminal_account_checks_no_trading_api(self):
        class MT5:
            COPY_TICKS_ALL = 42

            def initialize(self, path, *, portable, timeout):
                self.seen = (path, portable, timeout)
                return True

            def shutdown(self):
                self.closed = True

            def terminal_info(self):
                return SimpleNamespace(connected=True, trade_allowed=False, path=str(root), data_path=str(root))

            def account_info(self):
                return SimpleNamespace(trade_allowed=self.trading, login=1, server='Demo-test')

            def symbol_info(self, symbol):
                return SimpleNamespace(select=True)

            def copy_ticks_range(self, symbol, start, end, flags):
                assert start.tzname() == end.tzname() == 'UTC'
                assert flags == self.COPY_TICKS_ALL
                return [tick(BASE)]

            def last_error(self):
                return (1, 'OK')

        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            mt5 = MT5()
            mt5.trading = True
            with self.assertRaisesRegex(ValueError, 'both account and terminal read-only'):
                with tool.TerminalReader(mt5, root / 'terminal64.exe', 'Demo-test', 'UTC'):
                    self.fail('A write-enabled account was accepted')
            self.assertTrue(mt5.closed)
            mt5.trading = False
            with tool.TerminalReader(mt5, root / 'terminal64.exe', 'Demo-test', 'UTC') as reader:
                self.assertEqual(reader.read('XAUUSD.s', BASE, BASE + 1000), [tick(BASE)])
                self.assertTrue(mt5.seen[1])
                mt5.last_error = lambda: (-1, 'error')
                with self.assertRaisesRegex(ValueError, 'incomplete'):
                    reader.read('XAUUSD.s', BASE, BASE + 1000)


if __name__ == '__main__':
    unittest.main()
