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


class MetaEditorPortableCompileTest(unittest.TestCase):
    def test_real_metaeditor_exit_code_1_with_zero_errors_and_ex5_passes(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp).resolve()
            terminal = root / "terminal64.exe"
            terminal.touch()
            (root / "MetaEditor64.exe").touch()
            mq5 = root / "MQL5" / "Experts" / "AlphaRsi" / "Core" / "AlphaRsiMain.mq5"
            mq5.parent.mkdir(parents=True)
            mq5.write_text("// stub", encoding="utf-8")
            log_path = root / "compile.log"

            def fake_run(cmd, capture_output, text, timeout):
                self.assertIn("/portable", cmd)
                log_path.write_text(
                    "including source.mqh\n" * 250 + "Result: 0 errors, 0 warnings, 500 ms elapsed\n",
                    encoding="utf-16",
                )
                mq5.with_suffix(".ex5").write_bytes(b"EX5")
                return SimpleNamespace(returncode=1)

            with patch.object(agent, "to_windows_path", side_effect=str), patch.object(
                agent.subprocess, "run", side_effect=fake_run
            ):
                ok, c_log = agent._compile_mql5_portable(terminal, mq5, log_path)
            self.assertTrue(ok)
            self.assertIn("0 errors", c_log)

    def test_real_metaeditor_exit_code_0_with_compile_error_fails_even_with_stale_ex5(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp).resolve()
            terminal = root / "terminal64.exe"
            terminal.touch()
            (root / "MetaEditor64.exe").touch()
            mq5 = root / "MQL5" / "Experts" / "AlphaRsi" / "Core" / "AlphaRsiMain.mq5"
            mq5.parent.mkdir(parents=True)
            mq5.write_text("// broken", encoding="utf-8")
            # Pre-existing stale .ex5 must be deleted before compilation
            mq5.with_suffix(".ex5").write_bytes(b"STALE")
            log_path = root / "compile.log"

            def fake_run(cmd, capture_output, text, timeout):
                log_path.write_bytes("Result: 1 errors, 0 warnings\r\n".encode("utf-16"))
                return SimpleNamespace(returncode=0)

            with patch.object(agent, "to_windows_path", side_effect=str), patch.object(
                agent.subprocess, "run", side_effect=fake_run
            ):
                ok, c_log = agent._compile_mql5_portable(terminal, mq5, log_path)
            self.assertFalse(ok)
            self.assertFalse(mq5.with_suffix(".ex5").exists())
            self.assertIn("1 errors", c_log)

    def test_missing_metaeditor_fails_without_launching(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            with patch.object(agent.subprocess, "run") as compile_run:
                ok, c_log = agent._compile_mql5_portable(root / "terminal64.exe", root / "ea.mq5", root / "compile.log")
            self.assertFalse(ok)
            self.assertIn("not found", c_log)
            compile_run.assert_not_called()

    def test_locked_stale_output_fails_without_launching(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            terminal = root / "terminal64.exe"
            (root / "MetaEditor64.exe").touch()
            mq5 = root / "ea.mq5"
            log_path = root / "compile.log"
            real_unlink = Path.unlink
            for locked_path in (mq5.with_suffix(".ex5"), log_path):
                with self.subTest(locked=locked_path.name):
                    locked_path.touch()

                    def unlink(path, *, missing_ok=False):
                        if path == locked_path:
                            raise PermissionError("file locked")
                        return real_unlink(path, missing_ok=missing_ok)

                    with patch.object(Path, "unlink", unlink), patch.object(agent.subprocess, "run") as compile_run:
                        ok, c_log = agent._compile_mql5_portable(terminal, mq5, log_path)
                    self.assertFalse(ok)
                    self.assertIn("Could not remove stale MetaEditor output", c_log)
                    compile_run.assert_not_called()
                    locked_path.unlink()

    def test_compile_requires_exact_zero_summary_and_nonempty_artifact(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            terminal = root / "terminal64.exe"
            (root / "MetaEditor64.exe").touch()
            mq5 = root / "ea.mq5"
            log_path = root / "compile.log"
            for summary, artifact in (("Result: 10 errors, 0 warnings", b"EX5"),
                                      ("note: 0 errors", b"EX5"),
                                      ("Result: 0 errors, 0 warnings", None),
                                      ("Result: 0 errors, 0 warnings", b"")):
                with self.subTest(summary=summary, artifact=artifact):

                    def fake_run(cmd, capture_output, text, timeout):
                        log_path.write_text(summary, encoding="utf-8")
                        if artifact is not None:
                            mq5.with_suffix(".ex5").write_bytes(artifact)
                        return SimpleNamespace(returncode=0)

                    with patch.object(agent, "to_windows_path", side_effect=str), patch.object(
                        agent.subprocess, "run", side_effect=fake_run
                    ):
                        ok, c_log = agent._compile_mql5_portable(terminal, mq5, log_path)
                    self.assertFalse(ok)
                    self.assertIn(summary, c_log)


if __name__ == "__main__":
    unittest.main()
