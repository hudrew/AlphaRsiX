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
