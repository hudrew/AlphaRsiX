"""Synthetic tests for managed worker registration checks. No subprocesses or network."""
import hashlib
import json
from pathlib import Path
import tempfile
import unittest

from worker import CHECKSUM_FILE, OUTPUT_FILES, verify_assignment, verify_outputs


class WorkerRegistrationTest(unittest.TestCase):
    def test_expected_universe_belongs_to_registered_plan(self):
        doc = dict(plan_file='xauusd-pilot.yaml', config={'xauusd-pilot.yaml': 'pinned'},
                   classification='SYNTHETIC', plan={'symbols': ['XAUUSD']})
        lease = dict(plan='pinned', symbols=['XAUUSD'])
        verify_assignment(doc, lease)
        with self.assertRaisesRegex(ValueError, 'wrong registered universe'):
            verify_assignment(doc, dict(lease, symbols=['XAUUSD', 'EURUSD']))
        with self.assertRaisesRegex(ValueError, 'unauthorized experiment'):
            verify_assignment(doc, dict(lease, plan='wrong'))
        with self.assertRaisesRegex(ValueError, 'unauthorized experiment'):
            verify_assignment(dict(doc, classification='HOLDOUT'), lease)

    def test_legacy_manifest_universe_can_have_different_order(self):
        verify_assignment(
            dict(config={'alpha-001.yaml': 'legacy'}, classification='TRAIN',
                 plan={'symbols': ['XAUUSD', 'EURUSD', 'USDJPY', 'GBPJPY']}),
            dict(plan='legacy', symbols=['EURUSD', 'GBPJPY', 'USDJPY', 'XAUUSD']),
        )


class WorkerOutputTest(unittest.TestCase):
    def setUp(self):
        fixture = tempfile.TemporaryDirectory()
        self.addCleanup(fixture.cleanup)
        self.dest = Path(fixture.name)
        self.checksums = {}
        for name in OUTPUT_FILES:
            payload = b'{"results":{}}' if name == 'summary.json' else bytes(name, 'ascii')
            (self.dest/name).write_bytes(payload)
            self.checksums[name] = hashlib.sha256(payload).hexdigest()
        self.write_checksums()

    def write_checksums(self):
        (self.dest/CHECKSUM_FILE).write_text(json.dumps(self.checksums))

    def test_exact_local_outputs(self):
        self.assertEqual(verify_outputs(self.dest), {'results': {}})

    def test_tampered_parquet_not_accepted_even_if_summary_is_intact(self):
        (self.dest/'features.parquet').write_bytes(b'altered')
        with self.assertRaisesRegex(ValueError, 'digest mismatch: features.parquet'):
            verify_outputs(self.dest)

    def test_missing_output_and_unexpected_output(self):
        (self.dest/'report.md').unlink()
        with self.assertRaisesRegex(ValueError, 'missing output'):
            verify_outputs(self.dest)
        (self.dest/'report.md').write_bytes(b'report.md')
        (self.dest/'extra.txt').touch()
        with self.assertRaisesRegex(ValueError, 'unexpected or missing output'):
            verify_outputs(self.dest)

    def test_wrong_checksum_names(self):
        self.checksums['../labels.parquet'] = self.checksums.pop('labels.parquet')
        self.write_checksums()
        with self.assertRaisesRegex(ValueError, 'missing checksum'):
            verify_outputs(self.dest)

    def test_duplicate_checksum_name(self):
        raw = json.dumps(self.checksums)
        (self.dest/CHECKSUM_FILE).write_text(raw[:-1] + ', "summary.json": "0"}')
        with self.assertRaisesRegex(ValueError, 'duplicate checksum'):
            verify_outputs(self.dest)

    def test_symlink_is_rejected_even_with_matching_file_contents(self):
        with tempfile.TemporaryDirectory() as other:
            target = Path(other)/'labels.parquet'
            target.write_bytes((self.dest/'labels.parquet').read_bytes())
            (self.dest/'labels.parquet').unlink()
            (self.dest/'labels.parquet').symlink_to(target)
            with self.assertRaises(OSError):
                verify_outputs(self.dest)

    def test_malformed_digest_rejected(self):
        self.checksums['report.md'] = '00'
        self.write_checksums()
        with self.assertRaisesRegex(ValueError, 'invalid digest: report.md'):
            verify_outputs(self.dest)
