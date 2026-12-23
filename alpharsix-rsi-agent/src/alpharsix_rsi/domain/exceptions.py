from __future__ import annotations


class AlphaRsiError(Exception):
    """Base domain error for α-Rsi."""


class HoldoutAccessDenied(AlphaRsiError):
    """Raised whenever any component attempts to read or feed HOLDOUT data."""


HoldoutIsolationViolationError = HoldoutAccessDenied


class GuardrailViolation(AlphaRsiError):
    """Raised when generated parameters or MQL5 code violate static safety guardrails."""


class UnsupportedFactorError(AlphaRsiError):
    """Raised when a requested factor is not in the dimensionless whitelist."""
