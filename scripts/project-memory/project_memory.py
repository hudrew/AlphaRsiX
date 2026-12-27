#!/usr/bin/env python3
"""Read-only change detection for agents sharing a Git repository."""
from __future__ import annotations

import argparse
import os
import subprocess
import sys
import time
from dataclasses import dataclass
from pathlib import Path

HEADS = "refs/heads/"
TRACKING = "refs/remotes/origin/"


class GitError(RuntimeError):
    """A failed or timed-out Git query; no remote state is assumed."""


def git(repo: Path, *args: str, allow_detached: bool = False) -> str:
    env = {**os.environ, "GIT_TERMINAL_PROMPT": "0", "GIT_OPTIONAL_LOCKS": "0"}
    try:
        result = subprocess.run(
            ["git", "-C", str(repo), *args],
            capture_output=True, text=True, encoding="utf-8", errors="replace",
            timeout=20, env=env, check=False,
        )
    except (OSError, subprocess.TimeoutExpired):
        raise GitError(f"git {args[0]} unavailable or timed out") from None
    if allow_detached and result.returncode == 1:
        return ""
    if result.returncode != 0:
        # Remote errors may include credentials from URL or helpers.
        raise GitError(f"git {args[0]} failed (exit {result.returncode})")
    return result.stdout


def parse_refs(output: str, prefix: str) -> dict[str, str]:
    refs = {}
    for line in output.splitlines():
        sha, sep, ref = line.partition("\t")
        if not sep or not ref.startswith(prefix):
            continue
        name = ref[len(prefix):]
        if prefix == TRACKING and name == "HEAD":
            continue
        if len(sha) not in (40, 64) or any(c not in "0123456789abcdef" for c in sha):
            raise GitError("invalid ref object id")
        refs[name] = sha
    return refs


def remote_refs(repo: Path) -> dict[str, str]:
    return parse_refs(git(repo, "ls-remote", "--heads", "origin"), HEADS)


def tracking_refs(repo: Path) -> dict[str, str]:
    return parse_refs(git(repo, "for-each-ref",
                          "--format=%(objectname)%09%(refname)", TRACKING), TRACKING)


@dataclass(frozen=True)
class Change:
    branch: str
    previous: str | None
    current: str | None


def changes(before: dict[str, str], after: dict[str, str]) -> list[Change]:
    names = sorted(before.keys() | after.keys(), key=lambda name: (name != "main", name))
    return [Change(name, before.get(name), after.get(name))
            for name in names if before.get(name) != after.get(name)]


def report_changes(before: dict[str, str], after: dict[str, str], limit: int) -> None:
    delta = changes(before, after)
    if not delta:
        print("No branch changes.", flush=True)
        return
    for row in delta[:limit]:
        kind = "ADDED" if row.previous is None else "DELETED" if row.current is None else "UPDATED"
        print(f"{kind} {row.branch} {row.previous or '-'} -> {row.current or '-'}", flush=True)
    if len(delta) > limit:
        print(f"{len(delta) - limit} other changes omitted; inspect remote branches.", flush=True)


def initial(repo: Path, limit: int) -> dict[str, str]:
    branch = git(repo, "symbolic-ref", "--quiet", "--short", "HEAD", allow_detached=True).strip()
    local = git(repo, "rev-parse", "--verify", "HEAD").strip()
    dirty = bool(git(repo, "status", "--porcelain", "--untracked-files=normal"))
    known = tracking_refs(repo)
    remote = remote_refs(repo)
    print(f"Local: {branch or '(detached)'} {local}; worktree={'DIRTY' if dirty else 'clean'}")
    print(f"Remote main: {remote.get('main', 'MISSING')}; local origin/main: {known.get('main', 'MISSING')}")
    print("Changes versus local remote-tracking refs:")
    report_changes(known, remote, limit)
    if remote.get("main") != known.get("main"):
        print("Remote main differs; inspect/fetch before editing. No files were changed.", flush=True)
    return remote


def watch(repo: Path, interval: int, limit: int) -> None:
    last: dict[str, str] | None = None
    while True:
        try:
            if last is None:
                last = initial(repo, limit)
                print(f"Watching origin every {interval}s; Ctrl+C to stop.", flush=True)
            else:
                current = remote_refs(repo)
                if current != last:
                    report_changes(last, current, limit)
                    last = current
        except GitError as exc:
            print(f"Remote state UNKNOWN: {exc}; retrying (last good snapshot retained).",
                  file=sys.stderr, flush=True)
        time.sleep(interval)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=("check", "watch"))
    parser.add_argument("--repo", type=Path, default=Path.cwd())
    parser.add_argument("--interval", type=int, default=30)
    parser.add_argument("--limit", type=int, default=20)
    args = parser.parse_args()
    if args.interval < 10 or not 1 <= args.limit <= 200:
        parser.error("interval must be >= 10 seconds; limit must be 1..200")
    try:
        if args.mode == "check":
            initial(args.repo, args.limit)
        else:
            watch(args.repo, args.interval, args.limit)
    except KeyboardInterrupt:
        return 0
    except GitError as exc:
        print(f"Remote/local state UNKNOWN: {exc}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
