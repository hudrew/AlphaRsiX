"""Tests use disposable local repositories, never a real remote."""
import contextlib
import importlib.util
import io
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

SCRIPT = Path(__file__).resolve().parents[1] / "project_memory.py"
spec = importlib.util.spec_from_file_location("project_memory", SCRIPT)
memory = importlib.util.module_from_spec(spec)
sys.modules[spec.name] = memory
spec.loader.exec_module(memory)


def git(repo, *args):
    return subprocess.check_output(["git", "-C", str(repo), *args],
                                   text=True, stderr=subprocess.DEVNULL).strip()


class ChangeTests(unittest.TestCase):
    def test_changes_are_sorted_and_distinguish_branch_lifecycle(self):
        self.assertEqual(
            memory.changes({"main": "a", "removed": "b", "same": "c"},
                           {"main": "d", "new": "e", "same": "c"}),
            [memory.Change("main", "a", "d"), memory.Change("new", None, "e"),
             memory.Change("removed", "b", None)],
        )

    def test_tracking_head_excluded(self):
        sha = "a" * 40
        self.assertEqual(memory.parse_refs(
            f"{sha}\trefs/remotes/origin/HEAD\n{sha}\trefs/remotes/origin/main\n",
            memory.TRACKING), {"main": sha})

    def test_invalid_oid_fails_closed(self):
        with self.assertRaises(memory.GitError):
            memory.parse_refs("broken\trefs/heads/main", memory.HEADS)

    def test_watch_deduplicates_and_keeps_baseline_on_error(self):
        baseline = {"main": "a"}
        changed = {"main": "b", "feature": "c"}
        with patch.object(memory, "initial", return_value=baseline), \
                patch.object(memory, "remote_refs", side_effect=[
                    baseline, memory.GitError("offline"), changed, changed, KeyboardInterrupt
                ]), patch.object(memory.time, "sleep"), \
                patch.object(memory, "report_changes") as report, \
                contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
            with self.assertRaises(KeyboardInterrupt):
                memory.watch(Path("."), 10, 20)
            report.assert_called_once_with(baseline, changed, 20)


class GitIntegrationTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.remote = self.root / "remote.git"
        self.writer = self.root / "writer"
        self.reader = self.root / "reader"
        git(self.root, "init", "--bare", "--initial-branch=main", str(self.remote))
        git(self.root, "clone", str(self.remote), str(self.writer))
        git(self.writer, "config", "user.email", "test@example.invalid")
        git(self.writer, "config", "user.name", "Fixture")
        (self.writer / "a.txt").write_text("a", encoding="utf-8")
        git(self.writer, "add", ".")
        git(self.writer, "commit", "-m", "initial")
        git(self.writer, "push", "origin", "main")
        git(self.root, "clone", str(self.remote), str(self.reader))

    def check(self):
        return subprocess.run([sys.executable, str(SCRIPT), "check", "--repo", str(self.reader)],
                              capture_output=True, text=True, check=False)

    def test_remote_push_and_unmerged_branch_detected_without_fetch(self):
        before = git(self.reader, "rev-parse", "origin/main")
        self.assertIn("No branch changes", self.check().stdout)
        git(self.writer, "checkout", "-b", "feature")
        (self.writer / "a.txt").write_text("b", encoding="utf-8")
        git(self.writer, "add", ".")
        git(self.writer, "commit", "-m", "feature")
        git(self.writer, "push", "origin", "feature")
        git(self.writer, "push", "origin", "HEAD:main")
        dirty_file = self.reader / "local.txt"
        dirty_file.write_text("keep", encoding="utf-8")
        status = git(self.reader, "status", "--porcelain")
        checked = self.check()
        self.assertEqual(checked.returncode, 0, checked.stderr)
        self.assertIn("UPDATED main", checked.stdout)
        self.assertIn("ADDED feature", checked.stdout)
        self.assertIn("DIRTY", checked.stdout)
        self.assertEqual(git(self.reader, "rev-parse", "origin/main"), before)
        self.assertEqual(git(self.reader, "status", "--porcelain"), status)
        self.assertEqual(dirty_file.read_text(encoding="utf-8"), "keep")

    def test_remote_removed_is_reported(self):
        git(self.writer, "push", "origin", "HEAD:refs/heads/temporary")
        git(self.reader, "fetch", "origin")
        git(self.writer, "push", "origin", "--delete", "temporary")
        self.assertIn("DELETED temporary", self.check().stdout)

    def test_unreachable_remote_returns_unknown(self):
        git(self.reader, "remote", "set-url", "origin", str(self.root / "missing"))
        result = self.check()
        self.assertEqual(result.returncode, 1)
        self.assertIn("UNKNOWN", result.stderr)
        self.assertNotIn("No branch changes", result.stdout)


if __name__ == "__main__":
    unittest.main()
