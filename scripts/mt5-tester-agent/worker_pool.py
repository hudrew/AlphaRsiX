"""Isolated Portable MT5 worker pool and report directory auto-watcher."""
from __future__ import annotations

from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
import queue
import threading
import time
from typing import Callable, Dict, List, Optional, Set, Tuple

from alpha_rsi_harness import assert_portable_isolated
from mt5_env import ApiClient, encode_file_b64, file_sha256, from_user_path, to_windows_path


class DirectoryAutoWatcher(threading.Thread):
    """Watches report export folders & MQL5/Files/alpharsix_bt_outbox for new MT5 backtest reports."""

    def __init__(
        self,
        api: ApiClient,
        watch_dirs: List[Path],
        interval_sec: float = 4.0,
        log_fn: Optional[Callable[[str], None]] = None,
    ):
        super().__init__(daemon=True)
        self.api = api
        self.watch_dirs = watch_dirs
        self.interval_sec = interval_sec
        self._log = log_fn or (lambda msg: print(f"[MT5-Tester-Agent] {msg}", flush=True))
        self.seen_hashes: Set[str] = set()
        self.file_sizes: Dict[Path, Tuple[int, float]] = {}
        self.enabled = True
        self._stop_evt = threading.Event()
        for d in watch_dirs:
            if d.exists():
                for p in self._iter_candidates(d):
                    try:
                        self.seen_hashes.add(file_sha256(p))
                    except Exception:
                        pass

    def stop(self) -> None:
        self._stop_evt.set()

    def _iter_candidates(self, folder: Path) -> List[Path]:
        out: List[Path] = []
        for ext in ("*.htm", "*.html", "*.xml", "*.json"):
            out.extend(folder.glob(ext))
        return out

    def run(self) -> None:
        while not self._stop_evt.is_set():
            if self.enabled:
                stale_paths = [p for p in list(self.file_sizes) if not p.exists()]
                for sp in stale_paths:
                    self.file_sizes.pop(sp, None)
                if len(self.seen_hashes) > 5000:
                    self.seen_hashes = set(list(self.seen_hashes)[-2500:])
                for d in self.watch_dirs:
                    if not d.exists():
                        continue
                    for p in self._iter_candidates(d):
                        try:
                            stat = p.stat()
                            if stat.st_size < 120:
                                continue
                            prev = self.file_sizes.get(p)
                            now = time.time()
                            if prev is None or prev[0] != stat.st_size:
                                self.file_sizes[p] = (stat.st_size, now)
                                continue
                            if (now - prev[1]) < 2.0:
                                continue
                            h = file_sha256(p)
                            if h in self.seen_hashes:
                                continue

                            set_b64 = ""
                            sibling_set = p.with_suffix(".set")
                            if sibling_set.exists():
                                set_b64 = encode_file_b64(sibling_set)

                            source = "MQL5_HOOK" if p.suffix.lower() == ".json" else "WATCHER_AUTO"
                            self._log(f"[Auto-Watcher] Detected new report: {p.name} ({source}), uploading...")
                            resp = self.api.post_json("/api/mt5/backtest/archives/auto-ingest", {
                                "reportFilename": p.name,
                                "reportBase64": encode_file_b64(p),
                                "setBase64": set_b64,
                                "source": source,
                                "notes": f"自动监听归档自 {to_windows_path(p)}",
                            }, timeout=60)
                            self.seen_hashes.add(h)
                            self._log(f"[Auto-Watcher] Archived {p.name} -> {resp.get('archiveId', 'skipped')}")
                        except Exception as exc:
                            self._log(f"[Auto-Watcher] Upload failed for {p.name}: {exc}")
            self._stop_evt.wait(self.interval_sec)


class PortableWorkerPool:
    """Controlled multi-instance Portable MT5 worker pool (Doc 24 §4.2 P2).

    Enforces strict 1:1 exclusive lease between each active job and a physically separate
    Portable MT5 directory so concurrent runs never share INI, .set, or report files.
    """

    def __init__(self, slots: List[Tuple[Optional[Path], Optional[Path]]], max_workers: int = 1) -> None:
        if not slots:
            raise ValueError("PortableWorkerPool requires at least 1 worker slot")
        effective_max = max(1, min(int(max_workers), len(slots)))
        selected = slots[:effective_max]
        resolved_dirs: List[Path] = []
        for term, ddir in selected:
            base = ddir or (term.parent if term else None)
            if base is None:
                continue
            assert_portable_isolated(base, resolved_dirs)
            resolved_dirs.append(base.resolve())
        self.max_workers = effective_max
        self._slots: "queue.Queue[Tuple[Optional[Path], Optional[Path]]]" = queue.Queue()
        for slot in selected:
            self._slots.put(slot)
        self._lock = threading.Lock()
        self._active = 0
        self._executor = ThreadPoolExecutor(max_workers=effective_max, thread_name_prefix="mt5-worker")

    def active_count(self) -> int:
        with self._lock:
            return self._active

    def has_idle_slot(self) -> bool:
        with self._lock:
            return self._active < self.max_workers

    def submit(self, fn, *args):
        """Lease one exclusive Portable MT5 slot and run fn(*args, terminal_path, data_dir)."""
        slot = self._slots.get(block=False)
        with self._lock:
            self._active += 1

        def _wrapped():
            term, ddir = slot
            try:
                return fn(*args, term, ddir)
            finally:
                with self._lock:
                    self._active -= 1
                self._slots.put(slot)

        return self._executor.submit(_wrapped)

    def shutdown(self, wait: bool = True) -> None:
        self._executor.shutdown(wait=wait)


def build_worker_slots(
    primary_terminal: Optional[Path],
    primary_data_dir: Optional[Path],
    worker_dirs_raw: List[str],
) -> List[Tuple[Optional[Path], Optional[Path]]]:
    """Parse --worker-dirs into isolated (terminal64.exe, data_dir) tuples."""
    parsed_dirs: List[Path] = []
    for raw in worker_dirs_raw:
        for item in str(raw).split(","):
            s = item.strip()
            if s:
                parsed_dirs.append(from_user_path(s))
    if not parsed_dirs:
        return [(primary_terminal, primary_data_dir)]
    slots: List[Tuple[Optional[Path], Optional[Path]]] = []
    for d in parsed_dirs:
        term = d / "terminal64.exe"
        slots.append((term if term.exists() else primary_terminal, d))
    return slots
