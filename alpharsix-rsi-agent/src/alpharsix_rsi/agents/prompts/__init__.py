from __future__ import annotations

import hashlib
from dataclasses import dataclass
from functools import lru_cache
from pathlib import Path

_PROMPTS_DIR = Path(__file__).resolve().parent


@dataclass(frozen=True)
class VersionedPrompt:
    name: str
    version: str
    content: str
    sha256: str


@lru_cache(maxsize=16)
def load_versioned_prompt(version_name: str) -> VersionedPrompt:
    """Load a repository-versioned prompt markdown file and return its SHA-256 fingerprint."""
    safe = version_name.strip().replace("\\", "/").split("/")[-1]
    if not safe.endswith(".md"):
        filename = f"{safe}.md"
        version = safe
    else:
        filename = safe
        version = safe[:-3]
    path = _PROMPTS_DIR / filename
    if not path.is_file():
        raise FileNotFoundError(f"Versioned prompt not found: {filename}")
    text = path.read_text(encoding="utf-8").strip()
    digest = hashlib.sha256(text.encode("utf-8")).hexdigest()
    role = version.split("_", 1)[0]
    return VersionedPrompt(name=role, version=version, content=text, sha256=digest)
