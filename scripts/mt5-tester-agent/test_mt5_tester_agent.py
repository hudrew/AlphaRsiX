import base64
import json
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock, patch
from urllib.error import URLError

import mt5_tester_agent as agent


class ReportUploadTest(unittest.TestCase):
    def setUp(self):
        self.root = Path(self.enterContext(tempfile.TemporaryDirectory())).resolve()
        self.terminal = self.root / "terminal64.exe"
        self.terminal.touch()
        self.job = {"jobId": "test-job", "agentId": "test-agent"}
        self.api = Mock()
        self.report_response = {
            "ok": True, "job": {"status": "COMPLETED", "archiveId": "test-archive"},
        }
        self.enterContext(patch.object(agent, "get_default_dropbox_dir", return_value=self.root))
        self.enterContext(patch.object(agent, "to_windows_path", side_effect=str))
        self.enterContext(patch.object(agent, "log"))
        self.enterContext(patch.object(agent.time, "sleep"))
        self.enterContext(patch.object(agent.subprocess, "Popen", side_effect=self.create_fake_report))

    def create_fake_report(self, command):
        config = Path(command[1].removeprefix("/config:"))
        (config.parent / "mr_bt_test-job.htm").write_bytes(b"original report")
        (config.parent / "mr_bt_test-job.png").write_bytes(b"original chart")
        return SimpleNamespace(poll=lambda: 0, returncode=0)

    def run_job(self, report_response):
        def post_json(path, payload, timeout=30):
            if path.endswith("/report"):
                if isinstance(report_response, Exception):
                    raise report_response
                return report_response
            return {"status": "RUNNING"}

        self.api.post_json.side_effect = post_json
        agent.run_mt5_backtest_job(self.api, self.job, "Period=20", self.terminal, None)

    def test_network_failure_keeps_originals_and_allows_retry(self):
        self.run_job(URLError("offline"))

        uploads = [call for call in self.api.post_json.call_args_list if call.args[0].endswith("/report")]
        self.assertEqual(20, len(uploads))
        self.assertEqual("RUNNING", self.api.post_json.call_args.args[1]["status"])
        [pending] = (self.root / "pending-jobs").glob("*/report-upload.json")
        saved = json.loads(pending.read_text(encoding="utf-8"))
        self.assertEqual(uploads[-1].args[1], saved["payload"])
        for original in saved["payload"]["files"]:
            self.assertEqual(base64.b64decode(original["base64"]), (pending.parent / original["filename"]).read_bytes())

        self.api.post_json.side_effect = None
        self.api.post_json.return_value = self.report_response
        agent.retry_report_upload(self.api, pending)
        self.api.post_json.assert_called_with("/api/mt5/backtest/agent/jobs/test-job/report", saved["payload"], timeout=60)
        self.assertFalse(pending.exists())

    def test_archive_confirmation_cleans_job_files(self):
        self.run_job(self.report_response)
        self.assertEqual([], list((self.root / "pending-jobs").iterdir()))

    def test_terminal_server_failure_keeps_pending_report(self):
        self.run_job({"ok": False, "job": {"status": "FAILED"}})
        self.assertEqual(1, len(list((self.root / "pending-jobs").glob("*/report-upload.json"))))


if __name__ == "__main__":
    unittest.main()
