from __future__ import annotations

import re
from pathlib import Path

# Immutable safety & statistical redline constants (aligned with Docs 18 & 19)
FORBIDDEN_DATASET_ROLES: frozenset[str] = frozenset({"HOLDOUT", "BLIND", "TEST_HOLDOUT", "FINAL_TEST"})
FORBIDDEN_ROLE_SUBSTRINGS: tuple[str, ...] = ("HOLDOUT", "BLIND", "FINAL_TEST")
ALLOWED_DATASET_ROLES: frozenset[str] = frozenset(
    {"TRAIN", "VALID", "TRAIN_VALID", "LIVE_OBS", "UNASSIGNED"}
)
LOW_SAMPLE_CELL_THRESHOLD: int = 15
DEFAULT_MIN_OOS_TRADES: int = 100
DEFAULT_MIN_WFA_PROFITABLE_FOLD_RATIO: float = 0.60
DEFAULT_MIN_OOS_IS_EXPECTANCY_RATIO: float = 0.50
DEFAULT_MIN_STRESS_PF: float = 1.15
DEFAULT_MIN_PLATEAU_RETENTION: float = 0.70
DEFAULT_MAX_MUTATED_PARAMS_PER_TRIAL: int = 3
DEFAULT_DEFLATED_TRIAL_ALPHA: float = 0.15
DEFAULT_MAX_CORRELATION_EXISTING: float = 0.70
DEFAULT_TRIM_TOP_FRACTION: float = 0.02
DEFAULT_TRIM_MIN_COUNT: int = 3
DEFAULT_EMBARGO_SEC: int = 3600
DEFAULT_MAX_GENERATIONS: int = 20
DEFAULT_EARLY_STOP_PATIENCE: int = 5
DEFAULT_MAX_GUARDRAIL_RETRIES: int = 3
DEFAULT_MAX_COMPILE_RETRIES: int = 3

_DEFAULT_FACTOR_KEYS: frozenset[str] = frozenset(
    {
        "session_bucket",
        "hour_utc",
        "weekday_utc",
        "atr_pct_rank_60m",
        "atr_m1_pips",
        "atr_m5_pips",
        "move_5s_atr_ratio",
        "move_30s_atr_ratio",
        "spread_atr_ratio",
        "spread_pips",
        "dist_ema20_atr",
        "tick_rate_zscore_30s",
        "regime_state",
        "hold_duration_sec",
        "mins_to_high_impact_event",
        "mins_since_high_impact_event",
        "ema_slope_m5_atr",
        "rsi14_m5_norm",
        "ret_5bar_m5_atr",
        "atr_m1_m5_ratio",
        "bar_body_ratio_m1",
        "wick_rejection_m1",
        "tick_vol_ratio_60",
    }
)

_KEY_LINE_RE = re.compile(r"^\s*-\s*key:\s*([a-z0-9_]+)\s*$")


def load_allowed_factor_keys(registry_path: Path | None = None) -> frozenset[str]:
    """Load dimensionless factor whitelist from repo SSOT config/alpha-rsi-factors.yaml with safe fallback."""
    candidates: list[Path] = []
    if registry_path is not None:
        candidates.append(registry_path)
    else:
        # .../alpharsix-rsi-agent/src/alpharsix_rsi/domain/policies.py -> repo root is 5 levels up
        here = Path(__file__).resolve()
        if len(here.parents) >= 5:
            candidates.append(here.parents[4] / "config" / "alpha-rsi-factors.yaml")
        candidates.append(Path.cwd() / "config" / "alpha-rsi-factors.yaml")

    for path in candidates:
        if path.is_file():
            keys: set[str] = set()
            for line in path.read_text(encoding="utf-8").splitlines():
                m = _KEY_LINE_RE.match(line)
                if m:
                    keys.add(m.group(1))
            if keys:
                return frozenset(keys)
    return _DEFAULT_FACTOR_KEYS


ALLOWED_FACTOR_KEYS: frozenset[str] = load_allowed_factor_keys()
