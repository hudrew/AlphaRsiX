"""Shared UTF-8 JSON and SHA-256 I/O utilities for alpharsix-research."""
from __future__ import annotations

import hashlib
import json
from pathlib import Path
from typing import Any


def sha256_file(path: Path) -> str:
    with Path(path).open('rb') as src:
        return hashlib.file_digest(src, 'sha256').hexdigest()


def sha256_text(text: str) -> str:
    return hashlib.sha256(text.encode('utf-8')).hexdigest()


def read_json_utf8(path: Path) -> Any:
    return json.loads(Path(path).read_text(encoding='utf-8'))


def write_json_utf8(path: Path, value: Any) -> None:
    Path(path).write_text(
        json.dumps(value, ensure_ascii=False, allow_nan=False, sort_keys=True, indent=2) + '\n',
        encoding='utf-8',
    )
