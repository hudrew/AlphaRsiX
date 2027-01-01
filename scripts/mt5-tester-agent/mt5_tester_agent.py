#!/usr/bin/env python3
"""
Windows / WSL2 Local MT5 Strategy Tester Agent (Zero External Dependencies — Python 3 stdlib only).

Supports running natively on Windows Python 3 OR seamlessly inside WSL2 Python 3 via Windows Interop:
  1. Auto-discovers installed MetaTrader 5 terminal64.exe, Data Folder, .ex5 Experts, and .set Presets.
  2. Sends periodic heartbeats to market-alpharsix-web (http://127.0.0.1:8088) and polls queued backtest jobs.
  3. Generates MT5 Strategy Tester .ini & .set files and launches `terminal64.exe /config:...` for
     single runs, forward tests, and genetic/complete optimizations.
  4. Uploads generated HTML/XML/JSON reports + .set back to the web portal for automatic archiving.
  5. Auto-Watcher Mode: monitors MT5 report export directories and `MQL5/Files/alpharsix_bt_outbox/` so
     backtests executed manually inside MT5 GUI are ALSO automatically archived in seconds!
"""

import argparse
import base64
from concurrent.futures import ThreadPoolExecutor
import hashlib
import json
import math
import os
import platform
import queue
import re
import shutil
import socket
import subprocess
import tempfile
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path
from typing import Dict, List, Optional, Set, Tuple

from alpha_rsi_harness import (
    aggregate_wfa_fold_metrics,
    assert_portable_isolated,
    build_artifact_receipt,
    build_wfa_folds,
    compute_core_manifest_sha256,
    execute_alpha_rsi_funnel,
    extract_expert_parameters_filename,
    parse_mt5_html_report_metrics,
    parse_snapshot_csv_returns,
    render_tester_ini,
)

AGENT_VERSION = "1.2.0"

MT5_PERIOD_MAP = {
    "M1": "M1", "M5": "M5", "M10": "M10", "M15": "M15", "M30": "M30",
    "H1": "H1", "H4": "H4", "D1": "D1", "W1": "W1", "MN1": "MN1",
}


def log(msg: str) -> None:
    ts = time.strftime("%Y-%m-%d %H:%M:%S")
    print(f"[{ts}] [MT5-Tester-Agent] {msg}", flush=True)


def prepare_alpha_rsi_tester_bundle(
    *,
    tester_dir: Path,
    live_dirs: List[Path],
    ea_root: Path,
    core_rel_paths: List[str],
    expert_rel_path: str,
    symbol: str,
    period: str,
    train_start_utc_ms: int,
    valid_end_utc_ms: int,
    wfa_folds: int,
    embargo_sec: int,
    set_filename: str,
    report_prefix: str,
) -> dict:
    """Validate portable isolation, lock Core SHA-256, generate WFA folds and Model=4 tester INIs."""
    assert_portable_isolated(tester_dir, live_dirs)
    core_sha = compute_core_manifest_sha256(ea_root, core_rel_paths)
    folds = build_wfa_folds(
        train_start_utc_ms,
        valid_end_utc_ms,
        wfa_folds,
        embargo_sec=embargo_sec,
        align_to_mt5_day=True,
    )
    ini_files: List[dict] = []
    for f in folds:
        report_name = f"{report_prefix}_fold{f.fold_index}"
        ini_text = render_tester_ini(
            expert_rel_path=expert_rel_path,
            symbol=symbol,
            period=period,
            from_utc_ms=f.valid_start_utc_ms,
            to_utc_ms=f.valid_end_utc_ms,
            set_filename=set_filename,
            report_name=report_name,
        )
        ini_files.append({
            "fold_index": f.fold_index,
            "train_start_utc_ms": f.train_start_utc_ms,
            "train_end_utc_ms": f.train_end_utc_ms,
            "valid_start_utc_ms": f.valid_start_utc_ms,
            "valid_end_utc_ms": f.valid_end_utc_ms,
            "report_name": report_name,
            "ini_content": ini_text,
        })
    return {
        "core_manifest_sha256": core_sha,
        "folds": ini_files,
        "receipt_builder": build_artifact_receipt.__name__,
    }


def is_wsl() -> bool:
    if os.name == "nt":
        return False
    try:
        rel = platform.release().lower()
        if "microsoft" in rel or "wsl" in rel:
            return True
        if Path("/proc/version").exists():
            return "microsoft" in Path("/proc/version").read_text(errors="ignore").lower()
    except Exception:
        pass
    return False


def to_windows_path(p: Path) -> str:
    if os.name == "nt":
        return str(p)
    if is_wsl():
        try:
            out = subprocess.check_output(["wslpath", "-w", str(p)], text=True).strip()
            if out:
                return out
        except Exception:
            pass
    return str(p)


def from_user_path(raw: str) -> Path:
    s = raw.strip()
    if is_wsl() and len(s) >= 2 and s[1] == ":":
        try:
            out = subprocess.check_output(["wslpath", "-u", s], text=True).strip()
            if out:
                return Path(out)
        except Exception:
            pass
    return Path(s)


def detect_windows_user_home_in_wsl() -> Optional[Path]:
    # Try querying Windows USERPROFILE via cmd.exe, fallback to scanning /mnt/c/Users
    try:
        win_home = subprocess.check_output(
            ["/mnt/c/Windows/System32/cmd.exe", "/c", "echo %USERPROFILE%"],
            stderr=subprocess.DEVNULL,
            text=True,
            timeout=5,
        ).strip()
        if win_home and "%" not in win_home:
            u = from_user_path(win_home)
            if u.exists():
                return u
    except Exception:
        pass

    users_root = Path("/mnt/c/Users")
    if users_root.exists():
        skip = {"Public", "Default", "Default User", "All Users"}
        for cand in users_root.iterdir():
            try:
                if cand.is_dir() and cand.name not in skip and (cand / "AppData" / "Roaming" / "MetaQuotes").exists():
                    return cand
            except OSError:
                continue
    return None


def auto_detect_mt5_terminal() -> Optional[Path]:
    roots: List[Path] = []
    if os.name == "nt":
        for env_key in ("PROGRAMFILES", "PROGRAMFILES(X86)"):
            v = os.environ.get(env_key, "")
            if v:
                roots.append(Path(v))
    elif is_wsl():
        roots.extend([Path("/mnt/c/Program Files"), Path("/mnt/c/Program Files (x86)")])

    candidates: List[Path] = []
    for r in roots:
        if not r.exists():
            continue
        direct = r / "MetaTrader 5" / "terminal64.exe"
        if direct.exists():
            return direct
        try:
            for child in r.iterdir():
                if child.is_dir():
                    exe = child / "terminal64.exe"
                    if exe.exists():
                        candidates.append(exe)
        except Exception:
            pass
    return candidates[0] if candidates else None


def auto_detect_mt5_data_dir() -> Optional[Path]:
    bases: List[Path] = []
    if os.name == "nt":
        appdata = os.environ.get("APPDATA", "")
        if appdata:
            bases.append(Path(appdata) / "MetaQuotes" / "Terminal")
    elif is_wsl():
        wh = detect_windows_user_home_in_wsl()
        if wh:
            bases.append(wh / "AppData" / "Roaming" / "MetaQuotes" / "Terminal")
        users_root = Path("/mnt/c/Users")
        if users_root.exists():
            for cand in users_root.iterdir():
                try:
                    mq = cand / "AppData" / "Roaming" / "MetaQuotes" / "Terminal"
                    if mq.exists() and mq not in bases:
                        bases.append(mq)
                except OSError:
                    continue

    best: Optional[Tuple[float, Path]] = None
    for base in bases:
        if not base.exists():
            continue
        try:
            for sub in base.iterdir():
                if sub.is_dir() and (sub / "MQL5" / "Experts").exists():
                    mtime = (sub / "MQL5" / "Experts").stat().st_mtime
                    if best is None or mtime > best[0]:
                        best = (mtime, sub)
        except Exception:
            pass
    return best[1] if best else None


def get_default_dropbox_dir() -> Path:
    if os.name == "nt":
        return Path.home() / "Documents" / "MT5-Backtest-AutoArchive"
    if is_wsl():
        wh = detect_windows_user_home_in_wsl()
        if wh:
            return wh / "Documents" / "MT5-Backtest-AutoArchive"
    return Path.home() / "MT5-Backtest-AutoArchive"


def discover_mt5_assets(data_dir: Optional[Path]) -> Tuple[List[str], List[str]]:
    experts: List[str] = []
    presets: List[str] = []
    if not data_dir or not data_dir.exists():
        return experts, presets

    exp_root = data_dir / "MQL5" / "Experts"
    if exp_root.exists():
        for p in sorted(exp_root.rglob("*.ex5")):
            rel = str(p.relative_to(exp_root)).replace("/", "\\")
            experts.append(rel)

    preset_root = data_dir / "MQL5" / "Profiles" / "Tester"
    if preset_root.exists():
        for p in sorted(preset_root.rglob("*.set")):
            rel = str(p.relative_to(preset_root)).replace("/", "\\")
            presets.append(rel)
    return experts[:200], presets[:200]


class ApiClient:
    def __init__(self, base_url: str, token: str = ""):
        self.base_url = base_url.rstrip("/")
        self.token = token.strip()
        host = urllib.parse.urlparse(self.base_url).hostname or ""
        self._opener = (
            urllib.request.build_opener(urllib.request.ProxyHandler({}))
            if host in ("127.0.0.1", "localhost", "::1")
            else urllib.request.build_opener()
        )

    def post_json(self, path: str, payload: dict, timeout: int = 30) -> dict:
        url = f"{self.base_url}{path}"
        data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        headers = {"Content-Type": "application/json; charset=utf-8"}
        if self.token:
            headers["X-MT5-Bridge-Token"] = self.token
        req = urllib.request.Request(url, data=data, headers=headers, method="POST")
        with self._opener.open(req, timeout=timeout) as resp:
            raw = resp.read().decode("utf-8", errors="replace")
            return json.loads(raw) if raw.strip() else {}


def encode_file_b64(path: Path) -> str:
    return base64.b64encode(path.read_bytes()).decode("ascii")


def file_sha256(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


def format_mt5_date(iso_date: str) -> str:
    return (iso_date or "").strip().replace("-", ".")


class CurveUpload:
    def __init__(self, path: Path, endpoint: str, agent_id: str):
        self.path = path
        self.endpoint = endpoint
        self.agent_id = agent_id
        self.offset = 0

    def send_batch(self, api: ApiClient) -> int:
        points = []
        first_seq = 0
        try:
            stream = self.path.open("rb")
        except FileNotFoundError:
            return 0
        with stream:
            stream.seek(self.offset)
            while len(points) < 1024:
                line = stream.readline(256)
                if not line.endswith(b"\n"):
                    break
                seq, stamp, balance, equity = line.decode("ascii").strip().split(",")
                seq = int(seq)
                if not points:
                    first_seq = seq
                money = (float(balance), float(equity))
                if seq != first_seq + len(points) or not all(map(math.isfinite, money)):
                    raise ValueError("Invalid Tester curve sample")
                points.append([int(stamp), *money])
                end_offset = stream.tell()
        if not points:
            return 0
        ack = api.post_json(self.endpoint, {
            "agentId": self.agent_id, "firstSeq": first_seq, "points": points,
        }, timeout=4)
        if ack.get("status") in ("CANCELLED", "FAILED", "COMPLETED", "PARSING"):
            return 0
        if int(ack.get("nextSeq", 0)) < first_seq + len(points) - 1:
            raise ValueError("Tester curve batch was not acknowledged")
        self.offset = end_offset
        return len(points)


def report_bundle(dirs: List[Path], basename: str, preset: Path, optimization: bool) -> List[dict]:
    reports: Dict[str, Path] = {}
    for directory in dirs:
        for path in sorted(directory.glob(f"{basename}*")):
            suffix = path.name[len(basename):].lower()
            allowed = suffix in (".htm", ".html", ".xml", ".forward.htm", ".forward.html", ".forward.xml")
            chart = suffix.startswith((".", "-", "_")) and path.suffix.lower() in (".png", ".gif", ".jpg")
            if (allowed or chart) and path.is_file() and path.stat().st_size > 0:
                reports.setdefault(suffix, path)
    extensions = (".xml", ".htm", ".html") if optimization else (".htm", ".html", ".xml")
    primary = next((reports.pop(ext) for ext in extensions if ext in reports), None)
    if primary is None:
        return []
    files = [("REPORT", primary), ("SET", preset)]
    files.extend(("FORWARD" if suffix.startswith(".forward.") and path.suffix.lower() in (".xml", ".htm", ".html")
                  else "CHART", path) for suffix, path in reports.items()
                 if suffix.startswith(".forward.") or path.suffix.lower() in (".png", ".gif", ".jpg"))
    result = []
    for kind, path in files:
        data = path.read_bytes()
        result.append({"kind": kind, "filename": path.name, "sha256": hashlib.sha256(data).hexdigest(),
                       "base64": base64.b64encode(data).decode("ascii")})
    return result


def finish_upload(api: ApiClient, job_id: str, payload: dict, max_attempts: int = 20) -> None:
    endpoint = f"/api/mt5/backtest/agent/jobs/{urllib.parse.quote(job_id, safe='')}/report"
    last_result = "No archive acknowledgement"
    for attempt in range(1, max_attempts + 1):
        try:
            result = api.post_json(endpoint, payload, timeout=60)
            job = result.get("job", {})
            status = job.get("status")
            if result.get("ok") is True and status == "COMPLETED" and job.get("archiveId"):
                log(f"Job {job_id}: archived as {job['archiveId']}.")
                return
            if status in ("FAILED", "CANCELLED"):
                raise ValueError(f"Job {job_id} is {status}: {job.get('errorMessage') or 'report not archived'}")
            last_result = f"Server returned job status {status or 'unknown'} without archive acknowledgement"
        except urllib.error.HTTPError as exc:
            if exc.code not in (502, 503, 504):
                raise
            last_result = f"HTTP {exc.code}"
        except (urllib.error.URLError, OSError) as exc:
            last_result = str(exc)
        if attempt < max_attempts:
            log(f"Report upload retry ({attempt}/{max_attempts}): {last_result}")
            time.sleep(3)
    raise RuntimeError(f"Report upload failed after {max_attempts} attempts: {last_result}")


def retry_report_upload(api: ApiClient, pending_report: Path) -> None:
    pending = json.loads(pending_report.read_text(encoding="utf-8"))
    finish_upload(api, pending["jobId"], pending["payload"])
    pending_report.unlink()


def _resolve_metaeditor_exe(terminal_path: Path) -> Optional[Path]:
    for name in ("MetaEditor64.exe", "metaeditor64.exe"):
        candidate = terminal_path.parent / name
        if candidate.is_file():
            return candidate
    return None


def _compile_mql5_portable(
    terminal_path: Path,
    main_mq5: Path,
    compile_log_path: Path,
    timeout_sec: int = 120,
) -> tuple[bool, str]:
    """Require a fresh zero-error compile summary and a fresh EX5 in Portable mode."""
    metaeditor = _resolve_metaeditor_exe(terminal_path)
    if metaeditor is None:
        return False, "MetaEditor64.exe not found beside the Portable terminal"
    ex5_path = main_mq5.with_suffix(".ex5")
    try:
        ex5_path.unlink(missing_ok=True)
        compile_log_path.unlink(missing_ok=True)
    except OSError as exc:
        return False, f"Could not remove stale MetaEditor output: {exc}"
    try:
        cmd = [
            str(metaeditor),
            "/portable",
            f"/compile:{to_windows_path(main_mq5)}",
            f"/log:{to_windows_path(compile_log_path)}",
        ]
        proc = subprocess.run(cmd, capture_output=True, text=True, timeout=timeout_sec)
        if not compile_log_path.is_file():
            return False, f"MetaEditor (exit {proc.returncode}) did not write a compile log"
        raw = compile_log_path.read_bytes()
        encoding = "utf-16" if raw.startswith((b"\xff\xfe", b"\xfe\xff")) else "utf-8-sig"
        compile_log = raw.decode(encoding, errors="replace")
        summaries = re.findall(r"^[ \t]*Result:[ \t]*(\d+)[ \t]+errors?\b", compile_log, re.I | re.M)
        diagnostics = compile_log.strip()[-4000:]
        # Windows MetaEditor can return 1 on success and 0 on failure.
        if proc.returncode not in (0, 1) or not summaries or int(summaries[-1]) != 0:
            return False, f"MetaEditor compile failed (exit {proc.returncode})\n{diagnostics}"
        if not ex5_path.is_file() or ex5_path.stat().st_size == 0:
            return False, f"MetaEditor (exit {proc.returncode}) did not write a nonempty EX5\n{diagnostics}"
        return True, diagnostics
    except (OSError, subprocess.SubprocessError) as exc:
        return False, f"MetaEditor compile exception: {exc}"


def _normalize_expert_ex5_rel_path(raw_path: str) -> str:
    """Normalize an EA relative path from Java profile/job metadata to MT5 INI Expert=... (.ex5, backslashes)."""
    cleaned = str(raw_path or "").strip().replace("/", "\\").lstrip("\\")
    for prefix in ("MQL5\\Experts\\", "mql5\\experts\\"):
        if cleaned.lower().startswith(prefix.lower()):
            cleaned = cleaned[len(prefix):]
            break
    if not cleaned:
        return "AlphaRsi\\Core\\AlphaRsiMain.ex5"
    if cleaned.lower().endswith(".mq5"):
        cleaned = cleaned[:-4] + ".ex5"
    return cleaned


def _resolve_alpha_rsi_ea_root(tester_dir: Path, job: dict, core_rel_paths: List[str]) -> Path:
    """Resolve the EA root directory containing Core/ files inside an isolated Portable MT5 directory."""
    explicit = str(job.get("eaRoot") or "").strip()
    if explicit:
        return from_user_path(explicit)
    default_root = tester_dir / "MQL5" / "Experts" / "AlphaRsi"
    experts_root = tester_dir / "MQL5" / "Experts"
    cleaned_cores = [str(p).replace("\\", "/") for p in core_rel_paths if str(p).strip()]
    if cleaned_cores:
        if default_root.is_dir() and all((default_root / rel).is_file() for rel in cleaned_cores):
            return default_root
        if experts_root.is_dir() and all((experts_root / rel).is_file() for rel in cleaned_cores):
            return experts_root
    if default_root.is_dir():
        return default_root
    return experts_root if experts_root.is_dir() else default_root


def run_alpha_rsi_compile_and_backtest_job(
    api: ApiClient,
    job: dict,
    set_content: str,
    terminal_path: Optional[Path],
    data_dir: Optional[Path],
) -> None:
    """Isolated α-Rsi compile + WFA Model=4 backtest job with SHA-256 verifiable receipt."""
    t_job_start = time.perf_counter()
    job_id = job["jobId"]
    agent_id = job.get("agentId", "")
    campaign_id = str(job.get("campaignId") or "").strip()
    job_endpoint = f"/api/mt5/backtest/agent/jobs/{job_id}"
    receipt_endpoint = f"/api/mt5/alpha-rsi/campaigns/{campaign_id}/receipt" if campaign_id else ""

    if not terminal_path or not terminal_path.exists():
        err = "未检测到隔离 MT5 terminal64.exe，无法执行 α-Rsi 编译回测"
        log(f"ERROR: {err}")
        api.post_json(f"{job_endpoint}/progress", {"agentId": agent_id, "status": "FAILED", "error": err})
        return

    tester_dir = from_user_path(str(job.get("portableTesterDir") or (data_dir or terminal_path.parent)))
    live_dirs_raw = job.get("liveDirGuards") or job.get("liveDirs") or []
    live_dirs = [from_user_path(str(p)) for p in live_dirs_raw if str(p).strip()]
    core_rel_paths = [str(p) for p in (job.get("coreFiles") or [])]
    ea_root = _resolve_alpha_rsi_ea_root(tester_dir, job, core_rel_paths)

    try:
        assert_portable_isolated(tester_dir, live_dirs)
        core_sha = compute_core_manifest_sha256(ea_root, core_rel_paths)
    except Exception as exc:
        err = f"α-Rsi 安全隔离预检失败: {exc}"
        log(f"ERROR: {err}")
        api.post_json(f"{job_endpoint}/progress", {"agentId": agent_id, "status": "FAILED", "error": err})
        return

    compile_passed = True
    compile_log = ""
    compile_ms = 0
    slot_rel = str(job.get("slotRelPath") or "").strip()
    slot_source = job.get("slotSource")

    def _write_and_compile_slot(candidate_slot_source: str) -> tuple[bool, str]:
        if not slot_rel or not isinstance(candidate_slot_source, str) or not candidate_slot_source.strip():
            return True, ""
        slot_path = (ea_root / slot_rel).resolve()
        if not slot_path.is_relative_to(ea_root.resolve()) or "Core" in slot_path.parts:
            return False, f"红线拦截：禁止修改受保护 Core 或越界路径: {slot_rel}"
        slot_path.parent.mkdir(parents=True, exist_ok=True)
        slot_path.write_text(candidate_slot_source, encoding="utf-8")
        compile_log_path = tester_dir / f"compile_{job_id}.log"
        raw_ea = str(job.get("eaPath") or "").strip().replace("\\", "/")
        main_mq5 = ea_root / "Core" / "AlphaRsiMain.mq5"
        if raw_ea.lower().endswith(".mq5"):
            cand_under_root = ea_root / raw_ea
            cand_under_experts = tester_dir / "MQL5" / "Experts" / raw_ea
            if cand_under_root.is_file():
                main_mq5 = cand_under_root
            elif cand_under_experts.is_file():
                main_mq5 = cand_under_experts
        return _compile_mql5_portable(
            terminal_path,
            main_mq5,
            compile_log_path,
            timeout_sec=int(job.get("compileTimeoutSec", 120)),
        )

    if slot_rel and isinstance(slot_source, str) and slot_source.strip():
        slot_path = (ea_root / slot_rel).resolve()
        if not slot_path.is_relative_to(ea_root.resolve()) or "Core" in slot_path.parts:
            err = f"红线拦截：禁止修改受保护 Core 或越界路径: {slot_rel}"
            log(f"ERROR: {err}")
            api.post_json(f"{job_endpoint}/progress", {"agentId": agent_id, "status": "FAILED", "error": err})
            return
        t_compile = time.perf_counter()
        compile_passed, compile_log = _write_and_compile_slot(slot_source)
        compile_ms = int(round((time.perf_counter() - t_compile) * 1000))

    tester_profiles_dir = tester_dir / "MQL5" / "Profiles" / "Tester"
    tester_profiles_dir.mkdir(parents=True, exist_ok=True)
    set_filename = f"rsi_{job_id}.set"
    set_path = tester_profiles_dir / set_filename
    effective_set = set_content or "; default parameters\n"
    set_path.write_bytes(effective_set.encode("utf-16"))

    snapshot_csv_rel = str(job.get("snapshotCsvRelPath") or job.get("snapshotCsvPath") or "").strip()
    deposit = float(job.get("deposit") or 10000.0)
    funnel_result: dict = {}

    if compile_passed and bool(job.get("executeBacktest", True)):
        def _run_portable_stage(ini_text: str, stage_set_text: str, report_name: str, stage_tag: str):
            target_set_name = extract_expert_parameters_filename(ini_text, set_filename)
            stage_set_path = tester_profiles_dir / target_set_name
            stage_set_path.write_bytes((stage_set_text or effective_set).encode("utf-16"))
            ini_path = tester_dir / f"{report_name}.ini"
            ini_path.write_text(ini_text, encoding="utf-8")
            cmd = [str(terminal_path), "/portable", f"/config:{to_windows_path(ini_path)}"]
            try:
                subprocess.run(cmd, timeout=int(job.get("timeoutSec", 600)), check=False)
            except Exception as exc:
                log(f"Stage {stage_tag} execution warning: {exc}")
            rep = tester_dir / f"{report_name}.htm"
            snap: Optional[Path] = None
            if snapshot_csv_rel:
                cand = from_user_path(snapshot_csv_rel) if os.path.isabs(snapshot_csv_rel) else (tester_dir / snapshot_csv_rel)
                if cand.is_file():
                    snap = cand
            return (rep if rep.is_file() else None), snap

        funnel_result = execute_alpha_rsi_funnel(
            tester_dir=tester_dir,
            live_dirs=live_dirs,
            ea_root=ea_root,
            core_rel_paths=core_rel_paths,
            expert_rel_path=_normalize_expert_ex5_rel_path(str(job.get("eaPath") or "AlphaRsi\\Core\\AlphaRsiMain.ex5")),
            symbol=str(job.get("symbol") or "XAUUSD"),
            period=MT5_PERIOD_MAP.get(str(job.get("timeframe", "M1")).upper(), "M1"),
            train_start_utc_ms=int(job.get("trainStartUtcMs", 0)),
            valid_end_utc_ms=int(job.get("validEndUtcMs", 0)),
            wfa_folds=max(1, int(job.get("wfaFolds", 3))),
            embargo_sec=max(0, int(job.get("embargoSec", 3600))),
            set_content=effective_set,
            set_filename=set_filename,
            report_prefix=f"rsi_{job_id}",
            run_tester_fn=_run_portable_stage,
            deposit=deposit,
            min_oos_trades=max(1, int(job.get("minOosTrades", 100))),
            base_execution_mode_ms=max(0, int(job.get("executionMode", 50))),
            slippage_stress_multiplier=float(job.get("slippageStressMultiplier", 1.5)),
            plateau_perturb_ratio=float(job.get("plateauPerturbRatio", 0.10)),
            mutated_param_keys=list(job.get("mutatedParamKeys") or []),
            param_bounds=job.get("paramBounds") if isinstance(job.get("paramBounds"), dict) else {},
            skip_plateau=bool(job.get("skipPlateau", False)),
            plateau_floor_fitness=(
                float(job["plateauFloorFitness"])
                if job.get("plateauFloorFitness") is not None
                else None
            ),
            slot_rel_path=slot_rel,
            slot_source=slot_source if isinstance(slot_source, str) else "",
            compile_slot_fn=(lambda src: _write_and_compile_slot(src)[0]) if (slot_rel and isinstance(slot_source, str) and slot_source.strip()) else None,
            run_causal_check=bool(slot_rel and isinstance(slot_source, str) and slot_source.strip()),
        )

    report_path: Optional[Path] = funnel_result.get("lastReportPath")
    snapshot_csv_path: Optional[Path] = funnel_result.get("lastSnapshotPath")
    receipt = build_artifact_receipt(
        set_path=set_path,
        report_path=report_path,
        snapshot_csv_path=snapshot_csv_path,
        core_manifest_sha256=core_sha,
    )
    # Match Java CampaignExecutionCoordinator's frozen expectedArtifactSha256 (UTF-8 SHA-256 of executed candidate artifact)
    executed_candidate_text = (
        slot_source if (slot_rel and isinstance(slot_source, str) and slot_source.strip()) else effective_set
    )
    candidate_artifact_sha256 = hashlib.sha256(executed_candidate_text.encode("utf-8")).hexdigest()
    total_job_ms = max(1, int(round((time.perf_counter() - t_job_start) * 1000)))
    stage_timings: dict = {}
    if isinstance(funnel_result.get("stageTimingsMs"), dict):
        stage_timings.update(funnel_result["stageTimingsMs"])
    stage_timings["compileMs"] = compile_ms
    stage_timings["totalJobMs"] = total_job_ms
    payload = {
        "jobId": job_id,
        "trialId": job.get("trialId"),
        "artifactSha256": candidate_artifact_sha256,
        "coreManifestSha256": receipt["core_manifest_sha256"],
        "reportSha256": receipt["report_sha256"],
        "compilePassed": compile_passed,
        "compileLog": compile_log,
        "wfaFoldCount": int(funnel_result.get("wfaFoldCount") or max(1, int(job.get("wfaFolds", 3)))),
        "stageTimingsMs": stage_timings,
    }
    for k in (
        "isExpectancy",
        "oosTrades",
        "oosExpectancy",
        "oosPf",
        "oosCalmar",
        "wfaProfitableFoldRatio",
        "stressExpectancy",
        "stressPf",
        "centerFitness",
        "plateauNeighborAvgFitness",
        "plateauHasCliffLoss",
    ):
        if k in funnel_result:
            payload[k] = funnel_result[k]
    if funnel_result.get("plateauSkipped"):
        payload["skipPlateau"] = True
    if "causalCheckPassed" in funnel_result:
        payload["causalCheckPassed"] = bool(funnel_result["causalCheckPassed"])
    if funnel_result.get("oosTradeReturns"):
        payload["oosTradeReturns"] = funnel_result["oosTradeReturns"]
    if snapshot_csv_path and snapshot_csv_path.is_file():
        try:
            # Trade-level feature snapshots only (never raw tick streams); cap upload at 2 MB
            if snapshot_csv_path.stat().st_size <= 2 * 1024 * 1024:
                payload["oosSnapshotCsv"] = snapshot_csv_path.read_text(encoding="utf-8", errors="replace")
        except OSError as exc:
            log(f"Snapshot CSV attach warning: {exc}")
    if isinstance(job.get("metrics"), dict):
        payload.update(job["metrics"])
    if receipt_endpoint:
        try:
            api.post_json(receipt_endpoint, payload, timeout=30)
        except Exception as exc:
            log(f"Receipt upload error ({receipt_endpoint}): {exc}")
    api.post_json(f"{job_endpoint}/progress", {
        "agentId": agent_id,
        "status": "COMPLETED" if compile_passed else "FAILED",
        "progressPct": 100,
        "log": (
            f"α-Rsi funnel receipt generated (stage={funnel_result.get('stageReached', 'COMPILE')}, "
            f"sha={candidate_artifact_sha256[:12]}, total={total_job_ms}ms)"
        ),
    })


def run_mt5_backtest_job(
    api: ApiClient,
    job: dict,
    set_content: str,
    terminal_path: Optional[Path],
    data_dir: Optional[Path],
) -> None:
    job_type = str(job.get("jobType") or "").upper()
    if job_type == "ALPHA_RSI_EVOLUTION":
        run_alpha_rsi_compile_and_backtest_job(api, job, set_content, terminal_path, data_dir)
        return
    if job_type == "ALPHA_RSI_HOLDOUT" and terminal_path and terminal_path.exists():
        # Verify portable isolation + Core integrity and compile champion L2/L3 slot before one-shot HOLDOUT run
        tester_dir = from_user_path(str(job.get("portableTesterDir") or (data_dir or terminal_path.parent)))
        live_dirs = [from_user_path(str(p)) for p in (job.get("liveDirGuards") or job.get("liveDirs") or []) if str(p).strip()]
        ea_root = from_user_path(str(job.get("eaRoot") or (tester_dir / "MQL5" / "Experts" / "AlphaRsi")))
        core_rel_paths = [str(p) for p in (job.get("coreFiles") or [])]
        try:
            assert_portable_isolated(tester_dir, live_dirs)
            if core_rel_paths:
                compute_core_manifest_sha256(ea_root, core_rel_paths)
        except Exception as exc:
            err = f"α-Rsi HOLDOUT 安全隔离预检失败: {exc}"
            log(f"ERROR: {err}")
            api.post_json(f"/api/mt5/backtest/agent/jobs/{job['jobId']}/progress", {
                "agentId": job.get("agentId", ""), "status": "FAILED", "error": err
            })
            return
        slot_rel = str(job.get("slotRelPath") or "").strip()
        slot_source = job.get("slotSource")
        if slot_rel and isinstance(slot_source, str) and slot_source.strip():
            slot_path = (ea_root / slot_rel).resolve()
            if not slot_path.is_relative_to(ea_root.resolve()) or "Core" in slot_path.parts:
                err = f"红线拦截：HOLDOUT 禁止修改 Core 或越界路径: {slot_rel}"
                api.post_json(f"/api/mt5/backtest/agent/jobs/{job['jobId']}/progress", {
                    "agentId": job.get("agentId", ""), "status": "FAILED", "error": err
                })
                return
            slot_path.parent.mkdir(parents=True, exist_ok=True)
            slot_path.write_text(slot_source, encoding="utf-8")
            compile_log_path = tester_dir / f"compile_holdout_{job['jobId']}.log"
            compile_ok, c_log = _compile_mql5_portable(
                terminal_path,
                ea_root / "Core" / "AlphaRsiMain.mq5",
                compile_log_path,
                timeout_sec=int(job.get("compileTimeoutSec", 120)),
            )
            if not compile_ok:
                api.post_json(f"/api/mt5/backtest/agent/jobs/{job['jobId']}/progress", {
                    "agentId": job.get("agentId", ""), "status": "FAILED", "error": f"HOLDOUT 冠军插槽编译失败: {c_log[:300]}"
                })
                return

    job_id = job["jobId"]
    agent_id = job.get("agentId", "")
    job_endpoint = f"/api/mt5/backtest/agent/jobs/{job_id}"
    curve_upload = None
    log(f"Starting job {job_id}: {job.get('eaPath')} | {job.get('symbol')} {job.get('timeframe')}")

    if not terminal_path or not terminal_path.exists():
        err = "未检测到本机 MT5 terminal64.exe，请通过 --mt5-exe 指定路径"
        log(f"ERROR: {err}")
        api.post_json(f"{job_endpoint}/progress", {"agentId": agent_id, "status": "FAILED", "error": err})
        return

    status = api.post_json(f"{job_endpoint}/progress", {
        "agentId": agent_id,
        "status": "RUNNING",
        "progressPct": 15,
        "log": f"正在生成 MT5 Strategy Tester 配置 ({terminal_path.name})..."
    })
    if status.get("status") == "CANCELLED":
        return

    pending_dir = get_default_dropbox_dir() / "pending-jobs"
    pending_dir.mkdir(parents=True, exist_ok=True)
    work_dir = Path(tempfile.mkdtemp(prefix="mt5_bt_", dir=pending_dir)).resolve()
    pending_report = work_dir / "report-upload.json"
    cleanup = False
    report_rel_name = f"mr_bt_{job_id}"
    set_file_name = f"mr_bt_{job_id}.set"

    tester_profiles_dir = (data_dir / "MQL5" / "Profiles" / "Tester") if data_dir else work_dir
    set_path = tester_profiles_dir / set_file_name
    try:
        set_path.parent.mkdir(parents=True, exist_ok=True)
        set_content = set_content or "; default parameters\n"
        if job.get("liveCurve"):
            if data_dir:
                samples = data_dir.parent / "Common" / "Files" / f"{job_id}.curve.csv"
                curve_upload = CurveUpload(samples, f"{job_endpoint}/curve", agent_id)
                reserved = {"MrBacktestCurveJobId", "MrBacktestCurveSampleSec"}
                lines = [line for line in set_content.splitlines() if line.partition("=")[0].strip() not in reserved]
                lines.extend([f"MrBacktestCurveJobId={job_id}", f"MrBacktestCurveSampleSec={job.get('sampleIntervalSec', 60)}"])
                set_content = "\r\n".join(lines) + "\r\n"
            else:
                log("MT5 data directory unavailable, running without live samples")
        set_path.write_bytes(set_content.encode("utf-16"))

        ea_path = str(job.get("eaPath") or job.get("eaName") or "").replace("/", "\\")
        if ea_path.lower().startswith("experts\\"):
            ea_path = ea_path[len("experts\\"):]

        ini_lines = [
            "[Tester]",
            f"Expert={ea_path}",
            f"ExpertParameters={set_file_name}",
            f"Symbol={job.get('symbol', 'XAUUSD')}",
            f"Period={MT5_PERIOD_MAP.get(str(job.get('timeframe', 'H1')).upper(), 'H1')}",
            f"Model={int(job.get('model', 4))}",
            f"ExecutionMode={int(job.get('executionMode', 0))}",
            f"Optimization={int(job.get('optimization', 0))}",
            f"OptimizationCriterion={int(job.get('optimizationCriterion', 6))}",
            f"FromDate={format_mt5_date(job.get('fromDate', '2025.01.01'))}",
            f"ToDate={format_mt5_date(job.get('toDate', '2025.12.31'))}",
            f"ForwardMode={int(job.get('forwardMode', 0))}",
        ]
        if int(job.get("forwardMode", 0)) == 4 and job.get("forwardDate"):
            ini_lines.append(f"ForwardDate={format_mt5_date(job.get('forwardDate'))}")
        ini_lines.extend([
            f"Deposit={job.get('deposit', 10000)}",
            f"Currency={job.get('currency', 'USD')}",
            f"Leverage={job.get('leverage', '1:100')}",
            f"Spread={int(job.get('spread', 0))}",
            f"Visual={1 if job.get('visual') else 0}",
            f"Report={report_rel_name}",
            "ReplaceReport=1",
            "ShutdownTerminal=1",
        ])
        if curve_upload:
            ini_lines.extend(["UseLocal=1", "UseRemote=0", "UseCloud=0"])
        ini_path = work_dir / f"{job_id}.ini"
        ini_path.write_text("\r\n".join(ini_lines) + "\r\n", encoding="utf-8")
        win_ini_arg = to_windows_path(ini_path)

        status = api.post_json(f"{job_endpoint}/progress", {
            "agentId": agent_id,
            "status": "RUNNING",
            "progressPct": 30,
            "log": f"已启动 MT5 Strategy Tester: {ea_path} ({job.get('symbol')} {job.get('timeframe')})"
        })
        if status.get("status") == "CANCELLED":
            cleanup = True
            return

        proc = subprocess.Popen([str(terminal_path), f"/config:{win_ini_arg}"])
        progress_due = 0.0
        while proc.poll() is None:
            now = time.monotonic()
            if now >= progress_due:
                progress_due = now + 4
                try:
                    state = api.post_json(f"{job_endpoint}/progress", {"agentId": agent_id, "status": "RUNNING"}, timeout=3)
                    if state.get("status") == "CANCELLED":
                        if proc.poll() is None:
                            proc.terminate()
                            try:
                                proc.wait(timeout=8)
                            except subprocess.TimeoutExpired:
                                proc.kill()
                                proc.wait()
                        log(f"Job {job_id} cancelled.")
                        cleanup = True
                        return
                except (urllib.error.URLError, TimeoutError, OSError) as exc:
                    log(f"Job heartbeat warning: {exc}")
            if curve_upload:
                try:
                    curve_upload.send_batch(api)
                except (urllib.error.URLError, TimeoutError, OSError, ValueError) as exc:
                    log(f"Curve upload deferred: {exc}")
            time.sleep(1.5)

        if curve_upload and curve_upload.path.is_file():
            drain_failures = 0
            while drain_failures < 10:
                try:
                    if not curve_upload.send_batch(api):
                        break
                    drain_failures = 0
                except (urllib.error.URLError, TimeoutError, OSError, ValueError) as exc:
                    if isinstance(exc, ValueError) or (
                        isinstance(exc, urllib.error.HTTPError) and exc.code < 500
                    ):
                        log(f"Final curve batch skipped: {exc}")
                        break
                    drain_failures += 1
                    log(f"Waiting to upload final curve samples ({drain_failures}/10): {exc}")
                    time.sleep(3)

        report_dirs = [data_dir, data_dir / "MQL5" / "Files" if data_dir else None,
                       terminal_path.parent, work_dir]
        search_dirs = [directory for directory in report_dirs if directory and directory.is_dir()]
        files = report_bundle(search_dirs, report_rel_name, set_path, bool(job.get("optimization")))
        if not files:
            err = f"MT5 退出(code={proc.returncode})但未找到报告文件 {report_rel_name}.htm/.xml，请检查 EA 路径与历史数据是否完整"
            raise RuntimeError(err)

        payload = {"agentId": agent_id, "files": files}
        staged_report = pending_report.with_suffix(".tmp")
        with staged_report.open("w", encoding="utf-8") as stream:
            json.dump({"jobId": job_id, "payload": payload}, stream, ensure_ascii=False)
        staged_report.replace(pending_report)
        log(f"Uploading {len(files)} original files for {job_id}...")
        finish_upload(api, job_id, payload)
        cleanup = True
    except Exception as exc:
        if pending_report.is_file():
            message = f"Report retained. Retry with --retry-report \"{pending_report}\": {exc}"
            progress = {"status": "RUNNING", "log": message}
        else:
            message = f"Job {job_id} failed: {exc}. Local files: {work_dir}"
            progress = {"status": "FAILED", "error": message}
        log(message)
        try:
            api.post_json(f"{job_endpoint}/progress", {"agentId": agent_id, **progress})
        except Exception:
            pass
    finally:
        if cleanup and work_dir.parent == pending_dir.resolve():
            try:
                set_path.unlink(missing_ok=True)
                shutil.rmtree(work_dir)
            except OSError as exc:
                log(f"Could not clean up job {job_id} files: {exc}")


class DirectoryAutoWatcher(threading.Thread):
    """Watches report export folders & MQL5/Files/alpharsix_bt_outbox for new MT5 backtest reports."""

    def __init__(self, api: ApiClient, watch_dirs: List[Path], interval_sec: float = 4.0):
        super().__init__(daemon=True)
        self.api = api
        self.watch_dirs = watch_dirs
        self.interval_sec = interval_sec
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
                # Prune stale file_sizes entries & cap seen_hashes to prevent unbounded growth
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
                            log(f"[Auto-Watcher] Detected new report: {p.name} ({source}), uploading...")
                            resp = self.api.post_json("/api/mt5/backtest/archives/auto-ingest", {
                                "reportFilename": p.name,
                                "reportBase64": encode_file_b64(p),
                                "setBase64": set_b64,
                                "source": source,
                                "notes": f"自动监听归档自 {to_windows_path(p)}",
                            }, timeout=60)
                            self.seen_hashes.add(h)
                            log(f"[Auto-Watcher] Archived {p.name} -> {resp.get('archiveId', 'skipped')}")
                        except Exception as exc:
                            log(f"[Auto-Watcher] Upload failed for {p.name}: {exc}")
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
        # Fail-closed: reject duplicate or overlapping Portable MT5 directories across concurrent slots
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


def main() -> None:
    parser = argparse.ArgumentParser(description="Windows/WSL2 Local MT5 Strategy Tester Agent")
    parser.add_argument("--server", default=os.environ.get("MR_SERVER_URL", "http://127.0.0.1:8088"),
                        help="Web portal URL (default: http://127.0.0.1:8088)")
    parser.add_argument("--token", default=os.environ.get("MT5_BRIDGE_TOKEN", ""),
                        help="Optional X-MT5-Bridge-Token")
    parser.add_argument("--mt5-exe", default=os.environ.get("MT5_TERMINAL_EXE", ""),
                        help="Path to MT5 terminal64.exe (auto-detected if omitted)")
    parser.add_argument("--mt5-data-dir", default=os.environ.get("MT5_DATA_DIR", ""),
                        help="Path to MT5 Data Directory (auto-detected if omitted)")
    parser.add_argument("--worker-dirs", action="append", default=[],
                        help="Comma-separated or repeatable isolated Portable MT5 directories for P2 multi-instance concurrency")
    parser.add_argument("--max-workers", type=int, default=int(os.environ.get("MT5_MAX_WORKERS", "1")),
                        help="Maximum concurrent Portable MT5 workers (default: 1; capped to isolated worker directories)")
    parser.add_argument("--watch-dir", action="append", default=[],
                        help="Extra folder(s) to watch for manual MT5 GUI report exports (auto-archive)")
    parser.add_argument("--agent-id", default=f"win-{socket.gethostname().lower()}",
                        help="Unique Agent ID")
    parser.add_argument("--retry-report", type=Path, help="Upload a saved report-upload.json for its original job")
    parser.add_argument("--poll-sec", type=float, default=3.0, help="Job poll interval in seconds")
    args = parser.parse_args()

    api = ApiClient(args.server, args.token)
    if args.retry_report:
        try:
            retry_report_upload(api, from_user_path(str(args.retry_report)))
        except (KeyError, OSError, RuntimeError, ValueError) as exc:
            parser.exit(1, f"Report retry failed: {exc}\n")
        return

    terminal_path = from_user_path(args.mt5_exe) if args.mt5_exe else auto_detect_mt5_terminal()
    data_dir = from_user_path(args.mt5_data_dir) if args.mt5_data_dir else auto_detect_mt5_data_dir()
    worker_slots = build_worker_slots(terminal_path, data_dir, args.worker_dirs)
    worker_pool = PortableWorkerPool(worker_slots, max_workers=args.max_workers)

    watch_dirs: List[Path] = [from_user_path(w) for w in args.watch_dir if w.strip()]
    if data_dir and data_dir.exists():
        mql_outbox = data_dir / "MQL5" / "Files" / "alpharsix_bt_outbox"
        mql_outbox.mkdir(parents=True, exist_ok=True)
        watch_dirs.append(mql_outbox)
    default_dropbox = get_default_dropbox_dir()
    default_dropbox.mkdir(parents=True, exist_ok=True)
    if default_dropbox not in watch_dirs:
        watch_dirs.append(default_dropbox)

    mode_str = "WSL2->Windows Interop" if is_wsl() else f"{platform.system()} {platform.release()}"
    log(f"Server URL      : {args.server}")
    log(f"Agent ID        : {args.agent_id} ({mode_str})")
    log(f"MT5 Terminal    : {to_windows_path(terminal_path) if terminal_path else '未自动发现'}")
    log(f"MT5 Data Dir    : {to_windows_path(data_dir) if data_dir else '未自动发现'}")
    log(f"Worker Pool     : max_workers={worker_pool.max_workers}, slots={len(worker_slots)}")
    log(f"Auto-Watch Dirs : {[to_windows_path(d) for d in watch_dirs]}")

    watcher = DirectoryAutoWatcher(api, watch_dirs)
    watcher.start()

    last_hb = 0.0
    try:
        while True:
            now = time.time()
            if now - last_hb >= 10.0:
                experts, presets = discover_mt5_assets(data_dir)
                try:
                    ack = api.post_json("/api/mt5/backtest/agent/heartbeat", {
                        "agentId": args.agent_id,
                        "hostName": socket.gethostname(),
                        "version": AGENT_VERSION,
                        "mt5TerminalPath": to_windows_path(terminal_path) if terminal_path else "",
                        "mt5DataDir": to_windows_path(data_dir) if data_dir else "",
                        "watchDirs": [to_windows_path(d) for d in watch_dirs],
                        "discoveredExperts": experts,
                        "discoveredPresets": presets,
                        "maxWorkers": worker_pool.max_workers,
                        "activeWorkers": worker_pool.active_count(),
                    })
                    watcher.enabled = bool(ack.get("autoArchiveFromWatcher", True))
                    last_hb = now
                except Exception as exc:
                    log(f"Heartbeat warning ({args.server}): {exc}")
                    time.sleep(5.0)
                    continue

            if worker_pool.has_idle_slot():
                try:
                    polled = api.post_json("/api/mt5/backtest/agent/poll", {"agentId": args.agent_id})
                    if polled.get("hasJob") and polled.get("job"):
                        if worker_pool.max_workers <= 1:
                            run_mt5_backtest_job(
                                api,
                                polled["job"],
                                polled.get("setContent", ""),
                                worker_slots[0][0],
                                worker_slots[0][1],
                            )
                        else:
                            worker_pool.submit(
                                run_mt5_backtest_job,
                                api,
                                polled["job"],
                                polled.get("setContent", ""),
                            )
                except queue.Empty:
                    pass
                except urllib.error.URLError as exc:
                    log(f"Poll connection error: {exc}")
                except Exception as exc:
                    log(f"Poll error: {exc}")

            time.sleep(max(1.5, args.poll_sec))
    except KeyboardInterrupt:
        log("Shutting down MT5 Tester Agent...")
        watcher.stop()
        worker_pool.shutdown(wait=True)


if __name__ == "__main__":
    main()
