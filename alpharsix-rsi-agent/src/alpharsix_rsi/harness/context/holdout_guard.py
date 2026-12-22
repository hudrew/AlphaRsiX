from __future__ import annotations

from collections.abc import Iterable

from alpharsix_rsi.domain.exceptions import HoldoutAccessDenied
from alpharsix_rsi.domain.policies import FORBIDDEN_DATASET_ROLES
from alpharsix_rsi.domain.schemas import FeatureSnapshot


def assert_not_holdout(dataset_role: str | None) -> None:
    """Layer 1 firewall: physically forbid HOLDOUT dataset_role from entering analytics or evolution."""
    if dataset_role and dataset_role.strip().upper() in FORBIDDEN_DATASET_ROLES:
        raise HoldoutAccessDenied(f"Access to forbidden dataset_role '{dataset_role}' is blocked.")


def assert_no_holdout(snapshots: Iterable[FeatureSnapshot], dataset_role: str | None = None) -> None:
    """Layer 1 firewall: physically forbid HOLDOUT data from entering analytics or LLM prompts."""
    assert_not_holdout(dataset_role)
    for snap in snapshots:
        role = (snap.dataset_role or "").strip().upper()
        if role in FORBIDDEN_DATASET_ROLES:
            raise HoldoutAccessDenied(
                f"Snapshot '{snap.signal_uid}' belongs to forbidden dataset_role '{role}'."
            )
