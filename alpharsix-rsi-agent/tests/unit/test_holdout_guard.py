import pytest

from alpharsix_rsi.analytics.bucketing import compute_heatmap, compute_summary
from alpharsix_rsi.domain.exceptions import HoldoutAccessDenied
from alpharsix_rsi.domain.schemas import FeatureSnapshot


def _make_snap(uid: str, role: str = "TRAIN", session: str = "NY_OVERLAP", r: float = 0.5) -> FeatureSnapshot:
    return FeatureSnapshot(
        run_mode="BACKTEST",
        dataset_role=role,
        source_ref_id="arch_001",
        signal_uid=uid,
        symbol="XAUUSD",
        direction="BUY",
        signal_action="EXECUTED",
        open_time_utc_ms=1766000000000,
        session_bucket=session,
        hour_utc=14,
        weekday_utc=3,
        atr_pct_rank_60m=0.65,
        move_5s_atr_ratio=0.45,
        spread_atr_ratio=0.12,
        net_profit_usd=r * 100.0,
        r_multiple=r,
    )


def test_holdout_snapshot_is_physically_blocked() -> None:
    snaps = [_make_snap("s1", role="TRAIN"), _make_snap("s2", role="HOLDOUT")]
    with pytest.raises(HoldoutAccessDenied):
        compute_summary(snaps)
    with pytest.raises(HoldoutAccessDenied):
        compute_heatmap(snaps, "session_bucket", "atr_pct_rank_60m")


def test_low_sample_mask_threshold() -> None:
    snaps = [_make_snap(f"s{i}", session="NY_OVERLAP", r=0.4) for i in range(16)]
    snaps.append(_make_snap("s_asia", session="ASIA", r=-0.5))
    hm = compute_heatmap(snaps, "session_bucket", "atr_pct_rank_60m", bins=2)
    ny_cells = [c for c in hm.cells if c.x_label == "NY_OVERLAP" and c.count > 0]
    asia_cells = [c for c in hm.cells if c.x_label == "ASIA" and c.count > 0]
    assert ny_cells[0].low_sample is False
    assert asia_cells[0].low_sample is True
