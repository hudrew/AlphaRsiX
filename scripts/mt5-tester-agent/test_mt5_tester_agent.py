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


class AlphaRsiP0CContractTest(unittest.TestCase):
    def test_normalize_expert_ex5_rel_path_converts_mq5_and_slashes(self):
        self.assertEqual(
            "AlphaRsiX-Tester-SmaCross\\AlphaRsiX-Tester-SmaCross.ex5",
            agent._normalize_expert_ex5_rel_path("AlphaRsiX-Tester-SmaCross/AlphaRsiX-Tester-SmaCross.mq5"),
        )
        self.assertEqual(
            "AlphaRsi\\Core\\AlphaRsiMain.ex5",
            agent._normalize_expert_ex5_rel_path("MQL5/Experts/AlphaRsi/Core/AlphaRsiMain.MQ5"),
        )
        self.assertEqual(
            "AlphaRsi\\Core\\AlphaRsiMain.ex5",
            agent._normalize_expert_ex5_rel_path(""),
        )

    def test_resolve_ea_root_falls_back_to_experts_dir_for_standalone_ea(self):
        with tempfile.TemporaryDirectory() as tmp:
            tester_dir = Path(tmp)
            ea_file = tester_dir / "MQL5" / "Experts" / "AlphaRsiX-Tester-SmaCross" / "AlphaRsiX-Tester-SmaCross.mq5"
            ea_file.parent.mkdir(parents=True)
            ea_file.write_text("// ea", encoding="utf-8")
            resolved = agent._resolve_alpha_rsi_ea_root(
                tester_dir,
                {},
                ["AlphaRsiX-Tester-SmaCross/AlphaRsiX-Tester-SmaCross.mq5"],
            )
            self.assertEqual(tester_dir / "MQL5" / "Experts", resolved)

    def test_alpha_rsi_receipt_posts_utf8_candidate_artifact_sha256_matching_java(self):
        import hashlib

        with tempfile.TemporaryDirectory() as tmp:
            tester_dir = Path(tmp).resolve()
            terminal = tester_dir / "terminal64.exe"
            terminal.touch()
            ea_file = tester_dir / "MQL5" / "Experts" / "AlphaRsiX-Tester-SmaCross" / "AlphaRsiX-Tester-SmaCross.mq5"
            ea_file.parent.mkdir(parents=True)
            ea_file.write_text("// test ea\n", encoding="utf-8")

            set_content = "InpFastPeriod=14\nInpSlowPeriod=34\n"
            expected_utf8_sha = hashlib.sha256(set_content.encode("utf-8")).hexdigest()
            api = Mock()
            job = {
                "jobId": "job-p0c-1",
                "agentId": "agent-p0c",
                "campaignId": "camp-p0c",
                "eaPath": "AlphaRsiX-Tester-SmaCross/AlphaRsiX-Tester-SmaCross.mq5",
                "coreFiles": ["AlphaRsiX-Tester-SmaCross/AlphaRsiX-Tester-SmaCross.mq5"],
                "symbol": "XAUUSD.s",
                "timeframe": "M15",
                "executeBacktest": False,
            }
            with patch.object(agent, "log"):
                agent.run_alpha_rsi_compile_and_backtest_job(api, job, set_content, terminal, tester_dir)

            receipt_calls = [c for c in api.post_json.call_args_list if c.args[0].endswith("/receipt")]
            self.assertEqual(1, len(receipt_calls))
            payload = receipt_calls[0].args[1]
            self.assertEqual(expected_utf8_sha, payload["artifactSha256"])
            self.assertEqual(64, len(payload["coreManifestSha256"]))
            self.assertIn("stageTimingsMs", payload)
            self.assertGreaterEqual(payload["stageTimingsMs"]["totalJobMs"], 1)

    def test_portable_worker_pool_rejects_overlapping_dirs_and_leases_exclusively(self):
        import threading
        import time

        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp).resolve()
            d1 = root / "portable_1"
            d2 = root / "portable_2"
            d1.mkdir()
            d2.mkdir()
            (d1 / "terminal64.exe").touch()
            (d2 / "terminal64.exe").touch()

            # Reject duplicate/overlapping Portable directories
            with self.assertRaises(ValueError):
                agent.PortableWorkerPool([(d1 / "terminal64.exe", d1), (d1 / "terminal64.exe", d1)], max_workers=2)
            nested = d1 / "child"
            nested.mkdir()
            with self.assertRaises(ValueError):
                agent.PortableWorkerPool([(d1 / "terminal64.exe", d1), (nested / "terminal64.exe", nested)], max_workers=2)

            # Verify 2 concurrent jobs receive distinct exclusive directories
            slots = agent.build_worker_slots(d1 / "terminal64.exe", d1, [f"{d1},{d2}"])
            pool = agent.PortableWorkerPool(slots, max_workers=2)
            barrier = threading.Barrier(2, timeout=5)
            leased_dirs = []
            lock = threading.Lock()

            def _job(label, term, ddir):
                barrier.wait()
                with lock:
                    leased_dirs.append(ddir.resolve())
                time.sleep(0.05)
                return label

            f1 = pool.submit(_job, "j1")
            f2 = pool.submit(_job, "j2")
            self.assertEqual(["j1", "j2"], [f1.result(timeout=5), f2.result(timeout=5)])
            self.assertEqual({d1, d2}, set(leased_dirs))
            self.assertEqual(0, pool.active_count())
            self.assertTrue(pool.has_idle_slot())
            pool.shutdown(wait=True)

    def test_snapshot_csv_resolves_from_file_common_and_compile_failure_restores_slot(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp).resolve()
            tester_dir = root / "portable"
            common_files = root / "Common" / "Files"
            common_files.mkdir(parents=True)
            ea_root = tester_dir / "MQL5" / "Experts" / "AlphaRsi"
            (ea_root / "Core").mkdir(parents=True)
            (ea_root / "Slots").mkdir(parents=True)
            terminal = tester_dir / "terminal64.exe"
            terminal.touch()
            (tester_dir / "MetaEditor64.exe").touch()
            (ea_root / "Core" / "AlphaRsiMain.mq5").write_text("// core\n", encoding="utf-8")
            slot_file = ea_root / "Slots" / "AlphaEntryFilter.mqh"
            original_slot = "bool AlphaAllowEntry() { return true; }\n"
            slot_file.write_text(original_slot, encoding="utf-8")

            # 1. FILE_COMMON fallback resolution
            common_csv = common_files / "alpha_rsi_snapshots_XAUUSD.s.csv"
            common_csv.write_text("signal_action,r_multiple\nEXECUTED,1.25\n", encoding="utf-8")
            with patch.object(agent, "get_mt5_common_files_dir", return_value=common_files):
                resolved = agent._resolve_snapshot_csv_path(tester_dir, "MQL5/Files/alpha_rsi_snapshots_XAUUSD.s.csv")
            self.assertEqual(common_csv, resolved)

            # 2. Failed compile restores prior slot source and posts compilePassed=False receipt
            api = Mock()
            job = {
                "jobId": "job-bad-slot",
                "agentId": "agent-p1b",
                "campaignId": "camp-p1b",
                "eaPath": "AlphaRsi/Core/AlphaRsiMain.mq5",
                "coreFiles": ["Core/AlphaRsiMain.mq5"],
                "slotRelPath": "Slots/AlphaEntryFilter.mqh",
                "slotSource": "bool AlphaAllowEntry() { BROKEN_SYNTAX",
                "symbol": "XAUUSD.s",
                "timeframe": "M15",
                "executeBacktest": True,
            }
            with patch.object(agent, "_compile_mql5_portable", return_value=(False, "Result: 1 errors")), patch.object(
                agent, "log"
            ):
                agent.run_alpha_rsi_compile_and_backtest_job(api, job, "", terminal, tester_dir)

            # Original slot restored so broken candidate doesn't poison later runs
            self.assertEqual(original_slot, slot_file.read_text(encoding="utf-8"))
            receipt_calls = [c for c in api.post_json.call_args_list if c.args[0].endswith("/receipt")]
            self.assertEqual(1, len(receipt_calls))
            self.assertFalse(receipt_calls[0].args[1]["compilePassed"])

    def test_snapshot_csv_legacy_fallback_and_receipt_upload_failure_posts_failed_progress(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp).resolve()
            tester_dir = root / "portable"
            files_dir = tester_dir / "MQL5" / "Files"
            files_dir.mkdir(parents=True)
            legacy_csv = files_dir / "alpharsix_rsi_snapshots.csv"
            legacy_csv.write_text("signal_action,r_multiple\nEXECUTED,0.5\n", encoding="utf-8")
            with patch.object(agent, "get_mt5_common_files_dir", return_value=None):
                resolved = agent._resolve_snapshot_csv_path(tester_dir, "MQL5/Files/alpha_rsi_snapshots_XAUUSD.csv")
            self.assertEqual(legacy_csv, resolved)

            ea_root = tester_dir / "MQL5" / "Experts" / "AlphaRsi"
            (ea_root / "Core").mkdir(parents=True)
            terminal = tester_dir / "terminal64.exe"
            terminal.touch()
            (ea_root / "Core" / "AlphaRsiMain.mq5").write_text("// core\n", encoding="utf-8")

            api = Mock()

            def _post(path, payload, timeout=30):
                if path.endswith("/receipt"):
                    raise RuntimeError("server 500")
                return {"ok": True}

            api.post_json.side_effect = _post
            job = {
                "jobId": "job-rcpt-fail",
                "agentId": "agent-p0",
                "campaignId": "camp-p0",
                "eaPath": "AlphaRsi/Core/AlphaRsiMain.mq5",
                "coreFiles": ["Core/AlphaRsiMain.mq5"],
                "symbol": "XAUUSD",
                "timeframe": "M15",
                "executeBacktest": False,
            }
            with patch.object(agent, "log"):
                agent.run_alpha_rsi_compile_and_backtest_job(api, job, "InpA=1\n", terminal, tester_dir)

            progress_calls = [c for c in api.post_json.call_args_list if c.args[0].endswith("/progress")]
            self.assertEqual(1, len(progress_calls))
            body = progress_calls[0].args[1]
            self.assertEqual("FAILED", body["status"])
            self.assertIn("Receipt upload failed", body["error"])

    def test_alpha_rsi_holdout_uses_ex5_and_portable_flag(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            tester_dir = root / "portable"
            dropbox_dir = root / "dropbox"
            ea_root = tester_dir / "MQL5" / "Experts" / "AlphaRsi"
            (ea_root / "Core").mkdir(parents=True)
            terminal = tester_dir / "terminal64.exe"
            terminal.touch()
            (ea_root / "Core" / "AlphaRsiMain.mq5").write_text("// core\n", encoding="utf-8")

            report_file = tester_dir / "mr_bt_ho-1.htm"
            report_file.write_text("<html>ok</html>", encoding="utf-8")

            captured_cmd = []
            captured_ini = []

            class FakeProc:
                returncode = 0

                def poll(self):
                    return 0

            def fake_popen(cmd, *args, **kwargs):
                captured_cmd.append(list(cmd))
                for arg in cmd:
                    if arg.startswith("/config:"):
                        ini_p = agent.from_user_path(arg[len("/config:"):])
                        if ini_p.is_file():
                            captured_ini.append(ini_p.read_text(encoding="utf-8"))
                return FakeProc()

            api = Mock()
            api.post_json.return_value = {"status": "RUNNING", "ok": True}
            job = {
                "jobId": "ho-1",
                "jobType": "ALPHA_RSI_HOLDOUT",
                "agentId": "agent-ho",
                "eaPath": "AlphaRsi/Core/AlphaRsiMain.mq5",
                "coreFiles": ["Core/AlphaRsiMain.mq5"],
                "symbol": "XAUUSD.s",
                "timeframe": "M15",
                "fromDate": "2026.12.26",
                "toDate": "2026.12.30",
                "model": 4,
            }
            with (
                patch.object(agent, "get_default_dropbox_dir", return_value=dropbox_dir),
                patch.object(agent.subprocess, "Popen", side_effect=fake_popen),
                patch.object(agent, "log"),
            ):
                agent.run_mt5_backtest_job(api, job, "InpFastPeriod=10\n", terminal, tester_dir)

            terminal_cmds = [c for c in captured_cmd if c and c[0] == str(terminal)]
            self.assertEqual(1, len(terminal_cmds))
            self.assertIn("/portable", terminal_cmds[0])
            self.assertEqual(1, len(captured_ini))
            self.assertIn("Expert=AlphaRsi\\Core\\AlphaRsiMain.ex5", captured_ini[0])
            self.assertNotIn("Expert=AlphaRsi\\Core\\AlphaRsiMain.mq5", captured_ini[0])


if __name__ == "__main__":
    unittest.main()
