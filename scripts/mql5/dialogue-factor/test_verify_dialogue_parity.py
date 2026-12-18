"""Exercises comparator behavior with invented CSVs, not MQL5 runtime output."""
import hashlib
import json
import pathlib
import subprocess
import sys
import tempfile
import unittest

from verify_dialogue_parity import HEADER, compare, read

SCRIPT = pathlib.Path(__file__).with_name("verify_dialogue_parity.py")
FIXTURE = ",".join(HEADER) + "\n13,1730000000001,HIGH,LONG,100\n14,1730000000001,HIGH,SHORT,100\n"


class ComparatorTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.directory = pathlib.Path(self.temp.name)

    def write(self, name, body):
        path = self.directory / name
        path.write_text(body, encoding="ascii")
        return path

    def test_detects_single_millisecond_or_source_row_difference(self):
        first = read(self.write("java.csv", FIXTURE))[0]
        compare(first, read(self.write("fixture.csv", FIXTURE))[0])
        for altered in (FIXTURE.replace("0000001", "0000002"), FIXTURE.replace("\n14,", "\n15,")):
            with self.assertRaisesRegex(ValueError, "trigger row"):
                compare(first, read(self.write("fixture.csv", altered))[0])

    def test_empty_duplicate_and_out_of_order_are_rejected(self):
        for invalid in (",".join(HEADER) + "\n", FIXTURE.replace("\n14,", "\n13,"),
                        FIXTURE.replace("14,1730000000001", "14,1730000000000"),
                        FIXTURE.replace("SHORT,100", "SHORT,200")):
            with self.assertRaises(ValueError):
                read(self.write("invalid.csv", invalid))

    def test_receipt_is_explicitly_unsigned_and_never_overwritten(self):
        reference = self.write("reference.csv", FIXTURE)
        candidate = self.write("candidate.csv", FIXTURE)
        report = self.directory / "proof.json"
        command = [sys.executable, str(SCRIPT), str(reference), str(candidate), "--report", str(report),
                   "--observation", "5", "--outcome", "10", "--quote-age-ms", "1000", "--band", "HIGH"]
        first = subprocess.run(command, check=False, capture_output=True)
        self.assertEqual(first.returncode, 0, first.stderr)
        receipt = json.loads(report.read_bytes())
        self.assertEqual(receipt["schema"], "ALPHARSIX_DIALOGUE_PARITY_V1")
        self.assertEqual(receipt["evidenceKind"], "UNSIGNED_CSV_COMPARISON_ONLY")
        self.assertEqual(receipt["candidateCsvSha256"], hashlib.sha256(candidate.read_bytes()).hexdigest())
        self.assertEqual(receipt["frozen"]["thresholdCents"], 100)
        self.assertNotEqual(subprocess.run(command, check=False, capture_output=True).returncode, 0)
        self.assertNotEqual(subprocess.run(command[:3] + [str(reference)], check=False, capture_output=True).returncode, 0)


if __name__ == "__main__":
    unittest.main()
