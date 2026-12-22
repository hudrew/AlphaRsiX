from pathlib import Path
import pytest

from alpha_rsi_harness import (
    assert_portable_isolated,
    build_artifact_receipt,
    build_wfa_folds,
    compute_core_manifest_sha256,
    render_tester_ini,
)


def test_portable_isolation_rejects_overlap(tmp_path: Path) -> None:
    live = tmp_path / "mt5_live"
    tester_ok = tmp_path / "mt5_tester_portable"
    live.mkdir()
    tester_ok.mkdir()
    assert_portable_isolated(tester_ok, [live])

    with pytest.raises(ValueError, match="overlaps live MT5"):
        assert_portable_isolated(live, [live])

    nested = live / "MQL5"
    nested.mkdir()
    with pytest.raises(ValueError, match="overlaps live MT5"):
        assert_portable_isolated(nested, [live])


def test_core_manifest_detects_tampering(tmp_path: Path) -> None:
    core = tmp_path / "Core"
    core.mkdir()
    f1 = core / "FeatureExtractor.mqh"
    f1.write_text("// v1\n", encoding="utf-8")
    h1 = compute_core_manifest_sha256(tmp_path, ["Core/FeatureExtractor.mqh"])
    assert len(h1) == 64

    f1.write_text("// tampered\n", encoding="utf-8")
    h2 = compute_core_manifest_sha256(tmp_path, ["Core/FeatureExtractor.mqh"])
    assert h1 != h2


def test_wfa_folds_enforce_embargo_and_ini_locks_model_4(tmp_path: Path) -> None:
    day = 86_400_000
    t0 = 1750000000000
    folds = build_wfa_folds(t0, t0 + 100 * day, folds=4, embargo_sec=3600)
    assert len(folds) == 4
    for f in folds:
        assert f.valid_start_utc_ms == f.train_end_utc_ms + 3600 * 1000
        assert f.valid_end_utc_ms > f.valid_start_utc_ms

    ini = render_tester_ini(
        expert_rel_path="AlphaRsi\\Core\\AlphaRsiMain.ex5",
        symbol="XAUUSD",
        period="M1",
        from_utc_ms=folds[0].valid_start_utc_ms,
        to_utc_ms=folds[0].valid_end_utc_ms,
        set_filename="cand_01.set",
        report_name="rep_01",
    )
    assert "Model=4" in ini
    assert "ShutdownTerminal=1" in ini

    set_file = tmp_path / "cand_01.set"
    set_file.write_text("InpMaxSpread=0.30\n", encoding="utf-8")
    receipt = build_artifact_receipt(
        set_path=set_file,
        report_path=None,
        snapshot_csv_path=None,
        core_manifest_sha256="a" * 64,
    )
    assert len(receipt["artifact_sha256"] or "") == 64


def test_parse_mt5_html_report_metrics_and_snapshot_csv(tmp_path: Path) -> None:
    from alpha_rsi_harness import parse_mt5_html_report_metrics, parse_snapshot_csv_returns

    html = (
        "<table>"
        "<tr><td>Total Net Profit:</td><td><b>1 250.50</b></td></tr>"
        "<tr><td>Profit Factor:</td><td><b>1.62</b></td></tr>"
        "<tr><td>Expected Payoff:</td><td><b>8.45</b></td></tr>"
        "<tr><td>Total Trades:</td><td><b>148</b></td></tr>"
        "<tr><td>Balance Drawdown Relative:</td><td><b>4.20%</b></td></tr>"
        "</table>"
    )
    rep = tmp_path / "report.htm"
    rep.write_text(html, encoding="utf-16")
    metrics = parse_mt5_html_report_metrics(rep)
    assert metrics["oosTrades"] == 148
    assert metrics["oosPf"] == pytest.approx(1.62)
    assert metrics["oosExpectancy"] == pytest.approx(8.45)
    assert metrics["netProfit"] == pytest.approx(1250.50)
    assert metrics["maxDrawdownPct"] == pytest.approx(4.20)

    csv_file = tmp_path / "snapshots.csv"
    csv_file.write_text(
        "signal_action,r_multiple\n"
        "EXECUTED,1.5\n"
        "FILTERED_BY_SLOT,-0.8\n"
        "EXECUTED,-0.5\n"
        "EXECUTED,bad_val\n"
        "EXECUTED,2.0\n",
        encoding="utf-8",
    )
    returns = parse_snapshot_csv_returns(csv_file)
    assert returns == [1.5, -0.5, 2.0]


def test_aggregate_wfa_fold_metrics_combines_all_folds() -> None:
    from alpha_rsi_harness import aggregate_wfa_fold_metrics

    agg = aggregate_wfa_fold_metrics(
        [
            {"oosTrades": 60, "netProfit": 600.0, "oosExpectancy": 10.0, "oosPf": 1.6, "maxDrawdownPct": 3.0},
            {"oosTrades": 40, "netProfit": -100.0, "oosExpectancy": -2.5, "oosPf": 0.8, "maxDrawdownPct": 5.0},
            {"oosTrades": 50, "netProfit": 500.0, "oosExpectancy": 10.0, "oosPf": 1.5, "maxDrawdownPct": 4.0},
        ],
        deposit=10000.0,
    )
    assert agg["oosTrades"] == 150
    assert agg["netProfit"] == pytest.approx(1000.0)
    assert agg["wfaProfitableFoldRatio"] == pytest.approx(2 / 3, rel=1e-3)
    assert agg["oosExpectancy"] == pytest.approx((600.0 - 100.0 + 500.0) / 150.0, rel=1e-3)
    assert agg["oosCalmar"] == pytest.approx((1000.0 / 10000.0 * 100.0) / 5.0, rel=1e-3)


def test_wfa_folds_align_to_mt5_day_prevents_same_day_ini_overlap() -> None:
    from alpha_rsi_harness import _fmt_mt5_date

    day = 86_400_000
    t0 = 1750000000000  # mid-day UTC timestamp
    folds = build_wfa_folds(t0, t0 + 120 * day, folds=4, embargo_sec=3600, align_to_mt5_day=True)
    assert len(folds) == 4
    for f in folds:
        assert f.valid_start_utc_ms >= f.train_end_utc_ms + day
        assert _fmt_mt5_date(f.valid_start_utc_ms) > _fmt_mt5_date(f.train_end_utc_ms)
        assert f.valid_end_utc_ms > f.valid_start_utc_ms
