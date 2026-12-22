"""Layer 2 slot-boundary and parameter-DoF guardrail (Doc 19 §3)."""
from __future__ import annotations

from alpharsix_rsi.domain.schemas import SlotBoundaryCheckRequest, SlotBoundaryCheckResponse


def _normalize_rel(raw: str) -> str:
    return raw.strip().replace("\\", "/").lstrip("/")


def verify_slot_boundary(req: SlotBoundaryCheckRequest) -> SlotBoundaryCheckResponse:
    """Enforce Core/ immutability, Slots/ allowlist, path-traversal block, and max_mutated_params."""
    violations: list[str] = []
    allowed_slots = {_normalize_rel(p).lower() for p in req.allowed_slots if p.strip()}

    for raw_path in req.modified_files:
        norm = _normalize_rel(raw_path)
        lower = norm.lower()
        if not norm or ".." in norm.split("/"):
            violations.append(f"PATH_TRAVERSAL: illegal path '{raw_path}'")
            continue
        if lower.startswith("core/") or "/core/" in lower:
            violations.append(f"IMMUTABLE_CORE_VIOLATION: modifying Core/ is forbidden ('{raw_path}')")
            continue
        if not lower.startswith("slots/"):
            violations.append(f"OUTSIDE_SLOTS_BOUNDARY: '{raw_path}' is outside Slots/")
            continue
        if allowed_slots and lower not in allowed_slots:
            violations.append(f"UNLISTED_SLOT_FILE: '{raw_path}' is not in declared evolvable_slots")

    if (
        req.expected_core_manifest_sha256
        and req.actual_core_manifest_sha256
        and req.expected_core_manifest_sha256.strip().lower() != req.actual_core_manifest_sha256.strip().lower()
    ):
        violations.append("CORE_MANIFEST_HASH_MISMATCH: Core/ SHA-256 changed from campaign baseline")

    if req.mutated_param_count > req.max_mutated_params:
        violations.append(
            f"PARAM_DOF_EXCEEDED: mutated_param_count={req.mutated_param_count} > max={req.max_mutated_params}"
        )

    return SlotBoundaryCheckResponse(passed=len(violations) == 0, violations=violations)
