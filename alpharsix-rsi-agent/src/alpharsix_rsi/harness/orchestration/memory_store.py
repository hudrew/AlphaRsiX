from __future__ import annotations

import hashlib
import re

_LATIN_RE = re.compile(r"[a-zA-Z0-9_]+")
_CJK_RE = re.compile(r"[\u4e00-\u9fff]+")


def _tokenize(text: str) -> set[str]:
    """Tokenize mixed English/numeric words + Chinese character 2-grams and 3-grams."""
    raw = text or ""
    tokens: set[str] = {t.lower() for t in _LATIN_RE.findall(raw) if len(t) >= 2}
    for run in _CJK_RE.findall(raw):
        n = len(run)
        if n == 1:
            tokens.add(run)
            continue
        for i in range(n - 1):
            tokens.add(run[i : i + 2])
        for i in range(n - 2):
            tokens.add(run[i : i + 3])
    return tokens


def compute_hypothesis_fingerprint(target_slot: str, title: str, proposed_change: str) -> str:
    tokens = sorted(_tokenize(f"{title} {proposed_change}"))
    canonical = f"{target_slot.upper()}|{' '.join(tokens)}"
    return hashlib.sha256(canonical.encode("utf-8")).hexdigest()


def jaccard_similarity(a: set[str], b: set[str]) -> float:
    if not a or not b:
        return 0.0
    union = a | b
    return len(a & b) / len(union)


def find_duplicate_failed_lesson(
    *,
    target_slot: str,
    title: str,
    proposed_change: str,
    failed_lessons: list[dict[str, str]],
    threshold: float = 0.72,
) -> tuple[bool, float, str | None]:
    """Detect whether a new hypothesis semantically repeats a previously failed lesson."""
    cand_tokens = _tokenize(f"{title} {proposed_change}")
    cand_fp = compute_hypothesis_fingerprint(target_slot, title, proposed_change)
    best_sim = 0.0
    matched_summary: str | None = None

    for lesson in failed_lessons:
        lesson_slot = str(lesson.get("target_slot") or "").upper()
        if lesson_slot and lesson_slot != target_slot.upper():
            continue
        lesson_text = f"{lesson.get('summary_text', '')} {lesson.get('actionable_rule', '')}"
        lesson_fp = lesson.get("fingerprint") or compute_hypothesis_fingerprint(
            target_slot, str(lesson.get("summary_text", "")), str(lesson.get("actionable_rule", ""))
        )
        if lesson_fp == cand_fp:
            return True, 1.0, str(lesson.get("summary_text") or lesson_text[:80])
        sim = jaccard_similarity(cand_tokens, _tokenize(lesson_text))
        if sim > best_sim:
            best_sim = sim
            matched_summary = str(lesson.get("summary_text") or lesson_text[:80])

    return best_sim >= threshold, round(best_sim, 4), matched_summary if best_sim >= threshold else None
