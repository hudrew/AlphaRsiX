from __future__ import annotations

from collections.abc import Iterable

from alpharsix_rsi.domain.exceptions import HoldoutAccessDenied
from alpharsix_rsi.domain.policies import (
    ALLOWED_DATASET_ROLES,
    FORBIDDEN_DATASET_ROLES,
    FORBIDDEN_ROLE_SUBSTRINGS,
)
from alpharsix_rsi.domain.schemas import FeatureSnapshot


def _contains_forbidden_keyword(text: str | None) -> str | None:
    if not text:
        return None
    upper = text.strip().upper()
    for kw in FORBIDDEN_ROLE_SUBSTRINGS:
        if kw in upper:
            return kw
    return None


def assert_not_holdout(dataset_role: str | None, *, source_ref_id: str | None = None) -> None:
    """Layer 1 Fail-Closed firewall: allowlist + keyword blacklist forbidding HOLDOUT/BLIND variants."""
    if dataset_role is not None and str(dataset_role).strip() != "":
        role = str(dataset_role).strip().upper()
        matched_kw = _contains_forbidden_keyword(role)
        if role in FORBIDDEN_DATASET_ROLES or matched_kw is not None:
            raise HoldoutAccessDenied(
                f"Access to forbidden dataset_role '{dataset_role}' is blocked (matched '{matched_kw or role}')."
            )
        if role not in ALLOWED_DATASET_ROLES:
            raise HoldoutAccessDenied(
                f"Fail-Closed: unrecognized dataset_role '{dataset_role}' is not in allowlist {sorted(ALLOWED_DATASET_ROLES)}."
            )
    if source_ref_id:
        matched_ref = _contains_forbidden_keyword(source_ref_id)
        if matched_ref is not None:
            raise HoldoutAccessDenied(
                f"Access to forbidden source_ref_id/path '{source_ref_id}' is blocked (matched '{matched_ref}')."
            )


def assert_no_holdout(snapshots: Iterable[FeatureSnapshot], dataset_role: str | None = None) -> None:
    """Layer 1 Fail-Closed firewall: physically forbid HOLDOUT/BLIND data from entering analytics or LLM prompts."""
    assert_not_holdout(dataset_role)
    for snap in snapshots:
        assert_not_holdout(snap.dataset_role, source_ref_id=snap.source_ref_id)
