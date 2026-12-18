from __future__ import annotations

import csv
import hashlib
from pathlib import Path
import tempfile
import unittest

import pyarrow as pa
import pyarrow.parquet as pq

from alpharsix_research.replay.replay_tick_window import PURPOSE, SCHEMA, parse_utc, run_window

BEGIN = 1_797_388_200_000


class DiagnosticWindow(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.d = Path(self.temp.name)
        self.p = self.d / 'preview.parquet'
        self.out = self.d / 'result'

    def fixture(self, steps=None, seq=None, purpose=PURPOSE):
        steps = steps or [0, 1, 100, 100, 199, 200, 201, 250]
        seq = seq or list(range(len(steps)))
        schema = pa.schema(list(SCHEMA.items()), metadata={
            b'purpose': purpose, b'price_scale': b'100', b'raw_sha256': b'a' * 64})
        f = pa.Table.from_pydict({
            'utc_ms': [BEGIN + x for x in steps], 'sequence': seq,
            'bid_cents': [360000 + i for i in range(len(steps))],
            'ask_cents': [360022 + i for i in range(len(steps))],
        }, schema=schema)
        pq.write_table(f, self.p, row_group_size=2)
        return hashlib.sha256(self.p.read_bytes()).hexdigest()

    def test_half_open_skips_groups_keeps_tie_order_and_exact_cents(self):
        h = self.fixture()
        result = run_window(self.p, h, BEGIN + 100, BEGIN + 200, self.out)
        self.assertEqual(result['row_groups_total'], 4)
        self.assertEqual(result['row_groups_decoded'], [1, 2])
        self.assertFalse(result['java_replayed'])
        with (self.out / 'XAUUSD.csv').open() as f:
            out = list(csv.DictReader(f, delimiter='\t'))
        self.assertEqual([x['<BID>'] for x in out], ['3600.02', '3600.03', '3600.04'])
        self.assertEqual(out[0]['<TIME>'], out[1]['<TIME>'])
        self.assertTrue(out[-1]['<TIME>'].endswith('.199'))

    def test_wrong_hash_fails_before_creating_output(self):
        self.fixture()
        with self.assertRaisesRegex(ValueError, 'SHA-256'):
            run_window(self.p, 'b'*64, BEGIN, BEGIN+100, self.out)
        self.assertFalse(self.out.exists())

    def test_refuses_non_diagnostic_purpose(self):
        h = self.fixture(purpose=b'TRAIN')
        with self.assertRaisesRegex(ValueError, 'not a TRAIN'):
            run_window(self.p, h, BEGIN, BEGIN+100, self.out)

    def test_refuses_over_hour_and_no_ticks(self):
        h = self.fixture()
        with self.assertRaisesRegex(ValueError, 'at most one hour'):
            run_window(self.p, h, BEGIN, BEGIN+3_600_001, self.out)
        with self.assertRaisesRegex(ValueError, 'No diagnostic quotes'):
            run_window(self.p, h, BEGIN+1000, BEGIN+2000, self.out)

    def test_out_of_order_sequence_does_not_publish_csv_or_manifest(self):
        h = self.fixture(seq=[0, 1, 3, 2, 4, 5, 6, 7])
        with self.assertRaisesRegex(ValueError, 'source sequence'):
            run_window(self.p, h, BEGIN+100, BEGIN+200, self.out)
        self.assertFalse((self.out / 'XAUUSD.csv').exists())
        self.assertFalse((self.out / 'window.json').exists())

    def test_utc_parser_rejects_naive_offset_and_sub_ms(self):
        self.assertEqual(parse_utc('2026-12-16T02:30:00Z'), BEGIN)
        for text in ('2026-12-16T02:30:00', '2026-12-16T02:30:00+00:00',
                     '2026-12-16T02:30:00.0001Z'):
            with self.assertRaises(ValueError):
                parse_utc(text)


if __name__ == '__main__':
    unittest.main()
