import pytest

from alpharsix_rsi.analytics.bucketing import compute_heatmap, compute_summary
from alpharsix_rsi.analytics.diagnostics import compute_exit_diagnostics
from alpharsix_rsi.domain.schemas import FeatureSnapshot


def _snap(
    uid: str,
    *,
    action: str = "EXECUTED",
    r: float | None = 1.0,
    mfe_atr: float | None = 2.0,
    atr_pct: float | None = 0.5,
    shadow_r: float | None = None,
    extra: dict | None = None,
) -> FeatureSnapshot:
    return FeatureSnapshot(
        run_mode="BACKTEST",
        dataset_role="TRAIN",
        source_ref_id="src_1",
        signal_uid=uid,
        symbol="XAUUSD",
        direction="BUY",
        signal_action=action,  # type: ignore[arg-type]
        open_time_utc_ms=1766000000000,
        session_bucket="NY_OVERLAP",
        hour_utc=14,
        weekday_utc=3,
        atr_pct_rank_60m=atr_pct,
        net_profit_usd=(r * 100.0) if r is not None else 0.0,
        r_multiple=r,
        mfe_atr=mfe_atr,
        mae_atr=0.4,
        shadow_r_multiple=shadow_r,
        extra_features_json=extra or {},
    )


def test_mfe_capture_ratio_uses_unified_units_or_unavailable() -> None:
    # With sl_atr: realized_atr = r_multiple * sl_atr = 1.0 * 1.5 = 1.5; mfe_atr = 3.0 -> 0.5
    d1 = compute_exit_diagnostics([_snap("s1", r=1.0, mfe_atr=3.0, extra={"sl_atr": 1.5})])
    assert d1.mfe_mae.avg_mfe_capture_ratio == pytest.approx(0.5)
    assert d1.mfe_mae.mfe_capture_unit == "ATR_NORMALIZED"

    # With mfe_r fallback: 1.2 / 2.0 = 0.6
    d2 = compute_exit_diagnostics([_snap("s2", r=1.2, mfe_atr=3.0, extra={"mfe_r": 2.0})])
    assert d2.mfe_mae.avg_mfe_capture_ratio == pytest.approx(0.6)
    assert d2.mfe_mae.mfe_capture_unit == "R_NORMALIZED"

    # Without sl_atr or mfe_r: must return None and UNAVAILABLE (never r_multiple / mfe_atr)
    d3 = compute_exit_diagnostics([_snap("s3", r=1.5, mfe_atr=2.0)])
    assert d3.mfe_mae.avg_mfe_capture_ratio is None
    assert d3.mfe_mae.mfe_capture_unit == "UNAVAILABLE"


def test_heatmap_missing_na_bucket_r_count_and_shadow_source() -> None:
    # Missing atr_pct must land in trailing "N/A" bucket, and r_multiple=None must not dilute expectancy_r
    snaps = [
        _snap("a1", r=1.0, atr_pct=0.2),
        _snap("a2", r=None, atr_pct=0.8),
        _snap("a3", r=0.5, atr_pct=None),
    ]
    summary = compute_summary(snaps)
    assert summary.expectancy_r == pytest.approx(0.75)

    hm = compute_heatmap(snaps, "session_bucket", "atr_pct_rank_60m", bins=2)
    assert hm.value_source == "EXECUTED"
    assert hm.y_labels[-1] == "N/A"
    na_cells = [c for c in hm.cells if c.y_label == "N/A" and c.count > 0]
    assert len(na_cells) == 1
    assert na_cells[0].count == 1

    # FILTERED_BY_SLOT-only heatmap aggregates shadow_r_multiple and reports value_source="SHADOW"
    flt_snaps = [
        _snap("f1", action="FILTERED_BY_SLOT", r=None, atr_pct=0.2, shadow_r=-0.8),
        _snap("f2", action="FILTERED_BY_SLOT", r=None, atr_pct=0.8, shadow_r=0.4),
    ]
    hm_shadow = compute_heatmap(flt_snaps, "session_bucket", "atr_pct_rank_60m", bins=2)
    assert hm_shadow.value_source == "SHADOW"
    assert sum(c.count for c in hm_shadow.cells) == 2
