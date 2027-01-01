"""Platform/WSL path helpers, MT5 asset discovery, HTTP API client, and report/curve transport."""
from __future__ import annotations

import base64
import hashlib
import json
import math
import os
import platform
import subprocess
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path
from typing import Dict, List, Optional, Tuple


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


def get_mt5_common_files_dir() -> Optional[Path]:
    """Return MetaQuotes Common\\Files directory where MQL5 FILE_COMMON writers output CSVs."""
    if os.name == "nt":
        appdata = os.environ.get("APPDATA", "")
        if appdata:
            return Path(appdata) / "MetaQuotes" / "Terminal" / "Common" / "Files"
    elif is_wsl():
        wh = detect_windows_user_home_in_wsl()
        if wh:
            return wh / "AppData" / "Roaming" / "MetaQuotes" / "Terminal" / "Common" / "Files"
    return None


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
