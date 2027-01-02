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

    # Also verify real Chinese MT5 Build 6410 localized labels
    zh_html = (
        "<table>"
        "<tr><td>总净盈利:</td><td><b>-65.87</b></td></tr>"
        "<tr><td>毛利:</td><td><b>109.11</b></td></tr>"
        "<tr><td>毛损:</td><td><b>-174.98</b></td></tr>"
        "<tr><td>盈利因子:</td><td><b>0.62</b></td></tr>"
        "<tr><td>预期收益:</td><td><b>-2.44</b></td></tr>"
        "<tr><td>交易总计:</td><td><b>27</b></td></tr>"
        "<tr><td>相对结余亏损:</td><td><b>1.02% (102.32)</b></td></tr>"
        "</table>"
    )
    zh_rep = tmp_path / "report_zh.htm"
    zh_rep.write_text(zh_html, encoding="utf-16")
    zh_metrics = parse_mt5_html_report_metrics(zh_rep)
    assert zh_metrics["oosTrades"] == 27
    assert zh_metrics["oosPf"] == pytest.approx(0.62)
    assert zh_metrics["oosExpectancy"] == pytest.approx(-2.44)
    assert zh_metrics["netProfit"] == pytest.approx(-65.87)
    assert zh_metrics["grossProfit"] == pytest.approx(109.11)
    assert zh_metrics["grossLoss"] == pytest.approx(-174.98)
    assert zh_metrics["maxDrawdownPct"] == pytest.approx(1.02)
    assert zh_metrics["oosCalmar"] == pytest.approx(-0.6458, abs=1e-3)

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


def _write_mt5_html(path: Path, trades: int, pf: float, exp: float, net: float, dd_pct: float) -> Path:
    html = (
        "<table>"
        f"<tr><td>Total Net Profit:</td><td><b>{net:.2f}</b></td></tr>"
        f"<tr><td>Profit Factor:</td><td><b>{pf:.2f}</b></td></tr>"
        f"<tr><td>Expected Payoff:</td><td><b>{exp:.2f}</b></td></tr>"
        f"<tr><td>Total Trades:</td><td><b>{trades}</b></td></tr>"
        f"<tr><td>Balance Drawdown Relative:</td><td><b>{dd_pct:.2f}%</b></td></tr>"
        "</table>"
    )
    path.write_text(html, encoding="utf-16")
    return path


def test_execute_alpha_rsi_funnel_full_three_stages_and_early_exit(tmp_path: Path) -> None:
    from alpha_rsi_harness import execute_alpha_rsi_funnel

    live_dir = tmp_path / "mt5_live"
    tester_dir = tmp_path / "mt5_tester"
    ea_root = tester_dir / "MQL5" / "Experts" / "AlphaRsi"
    core_dir = ea_root / "Core"
    live_dir.mkdir(parents=True)
    core_dir.mkdir(parents=True)
    (core_dir / "FeatureExtractor.mqh").write_text("// core v1\n", encoding="utf-8")

    day = 86_400_000
    t0 = 1750000000000
    set_content = "InpMaxSpreadAtrRatio=0.30\nInpAtrMinPct=0.25\n"
    bounds = {
        "InpMaxSpreadAtrRatio": {"min": 0.10, "max": 0.50, "step": 0.05},
        "InpAtrMinPct": {"min": 0.10, "max": 0.60, "step": 0.05},
    }

    # 1. Full 3-stage funnel (IS+OOS -> Stress -> Plateau)
    stages_seen: list[str] = []

    def _run_ok(ini_text: str, stage_set: str, report_name: str, stage_tag: str):
        stages_seen.append(stage_tag)
        assert "Model=4" in ini_text
        rep = _write_mt5_html(tester_dir / f"{report_name}.htm", trades=60, pf=1.55, exp=12.0, net=720.0, dd_pct=3.5)
        snap = None
        if stage_tag.startswith("OOS_FOLD_"):
            snap = tester_dir / f"{report_name}_snaps.csv"
            snap.write_text("signal_action,r_multiple\nEXECUTED,0.8\nEXECUTED,-0.3\n", encoding="utf-8")
        return rep, snap

    res = execute_alpha_rsi_funnel(
        tester_dir=tester_dir,
        live_dirs=[live_dir],
        ea_root=ea_root,
        core_rel_paths=["Core/FeatureExtractor.mqh"],
        expert_rel_path="AlphaRsi\\Core\\AlphaRsiMain.ex5",
        symbol="XAUUSD",
        period="M1",
        train_start_utc_ms=t0,
        valid_end_utc_ms=t0 + 90 * day,
        wfa_folds=2,
        embargo_sec=3600,
        set_content=set_content,
        set_filename="cand.set",
        report_prefix="rep",
        run_tester_fn=_run_ok,
        min_oos_trades=100,
        mutated_param_keys=["InpMaxSpreadAtrRatio"],
        param_bounds=bounds,
        require_live_dir_guards=True,
    )
    assert res["stageReached"] == "PLATEAU"
    assert res["earlyExited"] is False
    assert res["isExpectancy"] == pytest.approx(12.0)
    assert res["oosTrades"] == 120
    assert res["stressPf"] == pytest.approx(1.55)
    assert res["centerFitness"] > 0.0
    assert res["plateauNeighborAvgFitness"] > 0.0
    assert res["plateauHasCliffLoss"] is False
    assert len(res["oosTradeReturns"]) == 4
    assert any(s == "STRESS" for s in stages_seen)
    assert any(s.startswith("PLATEAU_") for s in stages_seen)

    # 2. Early exit when Stage A has insufficient OOS trades (skips Stress & Plateau)
    early_stages: list[str] = []

    def _run_low_trades(ini_text: str, stage_set: str, report_name: str, stage_tag: str):
        early_stages.append(stage_tag)
        rep = _write_mt5_html(tester_dir / f"{report_name}.htm", trades=15, pf=1.20, exp=4.0, net=60.0, dd_pct=2.0)
        return rep, None

    res_early = execute_alpha_rsi_funnel(
        tester_dir=tester_dir,
        live_dirs=[live_dir],
        ea_root=ea_root,
        core_rel_paths=["Core/FeatureExtractor.mqh"],
        expert_rel_path="AlphaRsi\\Core\\AlphaRsiMain.ex5",
        symbol="XAUUSD",
        period="M1",
        train_start_utc_ms=t0,
        valid_end_utc_ms=t0 + 90 * day,
        wfa_folds=2,
        embargo_sec=3600,
        set_content=set_content,
        set_filename="cand_low.set",
        report_prefix="rep_low",
        run_tester_fn=_run_low_trades,
        min_oos_trades=100,
        require_live_dir_guards=True,
    )
    assert res_early["stageReached"] == "WFA_OOS"
    assert res_early["earlyExited"] is True
    assert not any(s == "STRESS" for s in early_stages)

    # 3. Reject empty live_dirs when require_live_dir_guards=True
    with pytest.raises(ValueError, match="liveDirs"):
        execute_alpha_rsi_funnel(
            tester_dir=tester_dir,
            live_dirs=[],
            ea_root=ea_root,
            core_rel_paths=["Core/FeatureExtractor.mqh"],
            expert_rel_path="AlphaRsi\\Core\\AlphaRsiMain.ex5",
            symbol="XAUUSD",
            period="M1",
            train_start_utc_ms=t0,
            valid_end_utc_ms=t0 + 90 * day,
            wfa_folds=2,
            embargo_sec=3600,
            set_content=set_content,
            set_filename="cand_fail.set",
            report_prefix="rep_fail",
            run_tester_fn=_run_ok,
            require_live_dir_guards=True,
        )

    # 4. skip_plateau=True runs Stage A + Stage B Stress, then skips Stage C Plateau
    skip_stages: list[str] = []

    def _run_skip(ini_text: str, stage_set: str, report_name: str, stage_tag: str):
        skip_stages.append(stage_tag)
        return _run_ok(ini_text, stage_set, report_name, stage_tag)

    res_skip = execute_alpha_rsi_funnel(
        tester_dir=tester_dir,
        live_dirs=[live_dir],
        ea_root=ea_root,
        core_rel_paths=["Core/FeatureExtractor.mqh"],
        expert_rel_path="AlphaRsi\\Core\\AlphaRsiMain.ex5",
        symbol="XAUUSD",
        period="M1",
        train_start_utc_ms=t0,
        valid_end_utc_ms=t0 + 90 * day,
        wfa_folds=2,
        embargo_sec=3600,
        set_content=set_content,
        set_filename="cand_skip.set",
        report_prefix="rep_skip",
        run_tester_fn=_run_skip,
        min_oos_trades=100,
        mutated_param_keys=["InpMaxSpreadAtrRatio"],
        param_bounds=bounds,
        require_live_dir_guards=True,
        skip_plateau=True,
    )
    assert res_skip["stageReached"] == "STRESS"
    assert res_skip["plateauSkipped"] is True
    assert res_skip["centerFitness"] > 0.0
    assert any(s == "STRESS" for s in skip_stages)
    assert not any(s.startswith("PLATEAU_") for s in skip_stages)

    # 5. plateau_floor_fitness skips Stage C automatically when center_fitness < floor
    floor_stages: list[str] = []

    def _run_floor(ini_text: str, stage_set: str, report_name: str, stage_tag: str):
        floor_stages.append(stage_tag)
        return _run_ok(ini_text, stage_set, report_name, stage_tag)

    res_floor = execute_alpha_rsi_funnel(
        tester_dir=tester_dir,
        live_dirs=[live_dir],
        ea_root=ea_root,
        core_rel_paths=["Core/FeatureExtractor.mqh"],
        expert_rel_path="AlphaRsi\\Core\\AlphaRsiMain.ex5",
        symbol="XAUUSD",
        period="M1",
        train_start_utc_ms=t0,
        valid_end_utc_ms=t0 + 90 * day,
        wfa_folds=2,
        embargo_sec=3600,
        set_content=set_content,
        set_filename="cand_floor.set",
        report_prefix="rep_floor",
        run_tester_fn=_run_floor,
        min_oos_trades=100,
        mutated_param_keys=["InpMaxSpreadAtrRatio"],
        param_bounds=bounds,
        require_live_dir_guards=True,
        plateau_floor_fitness=999.0,
    )
    assert res_floor["stageReached"] == "STRESS"
    assert res_floor["plateauSkipped"] is True
    assert not any(s.startswith("PLATEAU_") for s in floor_stages)


def test_aggregate_wfa_uses_true_gross_profit_over_gross_loss() -> None:
    from alpha_rsi_harness import aggregate_wfa_fold_metrics

    agg = aggregate_wfa_fold_metrics(
        [
            {"oosTrades": 20, "netProfit": 900.0, "grossProfit": 1000.0, "grossLoss": -100.0, "oosExpectancy": 45.0, "oosPf": 10.0, "maxDrawdownPct": 2.0},
            {"oosTrades": 80, "netProfit": -100.0, "grossProfit": 900.0, "grossLoss": -1000.0, "oosExpectancy": -1.25, "oosPf": 0.9, "maxDrawdownPct": 4.0},
        ],
        deposit=10000.0,
    )
    # True combined PF = (1000 + 900) / (100 + 1000) = 1900 / 1100 = 1.7273 (NOT weighted avg 2.72)
    assert agg["oosPf"] == pytest.approx(1900.0 / 1100.0, rel=1e-3)


def test_slot_plateau_neighbors_and_ini_expert_parameters_parsing(tmp_path: Path) -> None:
    from alpha_rsi_harness import (
        build_slot_plateau_neighbors,
        execute_alpha_rsi_funnel,
        extract_expert_parameters_filename,
    )

    ini = "[Tester]\nExpertParameters=n_InpA_plus_rsi_1.set\nModel=4\n"
    assert extract_expert_parameters_filename(ini, "fallback.set") == "n_InpA_plus_rsi_1.set"
    assert extract_expert_parameters_filename("[Tester]\nModel=4\n", "fallback.set") == "fallback.set"

    slot_src = (
        "bool AlphaAllowEntry(const AlphaMarketFeatures &f, const string direction)\n"
        "{\n"
        "   if(f.spread_atr_ratio > 0.30) return false;\n"
        "   if(f.atr_pct_rank_60m < 0.20) return false;\n"
        "   return true;\n"
        "}\n"
    )
    neighbors = build_slot_plateau_neighbors(slot_src, perturb_ratio=0.10)
    assert len(neighbors) == 4
    assert any("0.27" in src for _, src in neighbors)
    assert any("0.33" in src for _, src in neighbors)

    # End-to-end L2/L3 slot plateau execution restores original slot source after neighbors
    live_dir = tmp_path / "mt5_live"
    tester_dir = tmp_path / "mt5_tester"
    ea_root = tester_dir / "MQL5" / "Experts" / "AlphaRsi"
    core_dir = ea_root / "Core"
    live_dir.mkdir(parents=True)
    core_dir.mkdir(parents=True)
    (core_dir / "FeatureExtractor.mqh").write_text("// core v1\n", encoding="utf-8")

    compiled_sources: list[str] = []

    def _compile_slot(src: str) -> bool:
        compiled_sources.append(src)
        return True

    def _run_ok(ini_text: str, stage_set: str, report_name: str, stage_tag: str):
        rep = _write_mt5_html(tester_dir / f"{report_name}.htm", trades=60, pf=1.50, exp=10.0, net=600.0, dd_pct=3.0)
        return rep, None

    day = 86_400_000
    t0 = 1750000000000
    res = execute_alpha_rsi_funnel(
        tester_dir=tester_dir,
        live_dirs=[live_dir],
        ea_root=ea_root,
        core_rel_paths=["Core/FeatureExtractor.mqh"],
        expert_rel_path="AlphaRsi\\Core\\AlphaRsiMain.ex5",
        symbol="XAUUSD",
        period="M1",
        train_start_utc_ms=t0,
        valid_end_utc_ms=t0 + 90 * day,
        wfa_folds=2,
        embargo_sec=3600,
        set_content="; base\n",
        set_filename="cand_l2.set",
        report_prefix="rep_l2",
        run_tester_fn=_run_ok,
        min_oos_trades=100,
        slot_rel_path="Slots/AlphaEntryFilter.mqh",
        slot_source=slot_src,
        compile_slot_fn=_compile_slot,
        require_live_dir_guards=True,
    )
    assert res["stageReached"] == "PLATEAU"
    assert res["plateauNeighborAvgFitness"] > 0.0
    assert len(compiled_sources) == 5  # 4 neighbors + 1 restore
    assert compiled_sources[-1] == slot_src


def test_dynamic_causal_prefix_invariance_passes_and_catches_leakage(tmp_path: Path) -> None:
    from alpha_rsi_harness import verify_causal_prefix_invariance

    cutoff = 1_750_005_000_000
    full_csv = tmp_path / "full.csv"
    trunc_ok = tmp_path / "trunc_ok.csv"
    trunc_leak = tmp_path / "trunc_leak.csv"

    header = "signal_uid,open_time_utc_ms,signal_action,direction,session_bucket,atr_pct_rank_60m,move_5s_atr_ratio,spread_atr_ratio,dist_ema20_atr\n"
    full_csv.write_text(
        header
        + "s1,1750001000000,EXECUTED,BUY,NY_OVERLAP,0.45,0.20,0.15,0.50\n"
        + "s2,1750003000000,FILTERED_BY_SLOT,SELL,NY_OVERLAP,0.80,1.20,0.42,-0.80\n"
        + "s3,1750009000000,EXECUTED,BUY,NY_LATE,0.50,0.10,0.12,0.10\n",
        encoding="utf-8",
    )
    trunc_ok.write_text(
        header
        + "s1,1750001000000,EXECUTED,BUY,NY_OVERLAP,0.45,0.20,0.15,0.50\n"
        + "s2,1750003000000,FILTERED_BY_SLOT,SELL,NY_OVERLAP,0.80,1.20,0.42,-0.80\n",
        encoding="utf-8",
    )
    trunc_leak.write_text(
        header
        + "s1,1750001000000,FILTERED_BY_SLOT,BUY,NY_OVERLAP,0.45,0.20,0.15,0.50\n"
        + "s2,1750003000000,FILTERED_BY_SLOT,SELL,NY_OVERLAP,0.80,1.20,0.42,-0.80\n",
        encoding="utf-8",
    )

    ok, msg = verify_causal_prefix_invariance(full_csv, trunc_ok, cutoff)
    assert ok is True
    assert "2 signals invariant" in msg

    bad, bad_msg = verify_causal_prefix_invariance(full_csv, trunc_leak, cutoff)
    assert bad is False
    assert "Causal leakage" in bad_msg


def test_build_wfa_folds_anchored_respects_train_end_and_valid_start_and_dedups_is(tmp_path: Path) -> None:
    from alpha_rsi_harness import _fmt_mt5_date, execute_alpha_rsi_funnel

    day = 86_400_000
    t0 = 1_750_000_000_000
    t_end = t0 + 60 * day
    v_start = t0 + 62 * day
    v_end = t0 + 122 * day
    folds = build_wfa_folds(
        t0,
        v_end,
        folds=3,
        embargo_sec=3600,
        align_to_mt5_day=True,
        train_end_utc_ms=t_end,
        valid_start_utc_ms=v_start,
    )
    assert len(folds) == 3
    for i, f in enumerate(folds):
        assert f.train_start_utc_ms == t0
        assert _fmt_mt5_date(f.valid_start_utc_ms) > _fmt_mt5_date(f.train_end_utc_ms)
        if i > 0:
            assert f.valid_start_utc_ms >= folds[i - 1].valid_end_utc_ms

    # Verify execute_alpha_rsi_funnel runs the shared anchored IS window ONLY ONCE
    live_dir = tmp_path / "mt5_live"
    tester_dir = tmp_path / "mt5_tester"
    ea_root = tester_dir / "MQL5" / "Experts" / "AlphaRsi"
    core_dir = ea_root / "Core"
    live_dir.mkdir(parents=True)
    core_dir.mkdir(parents=True)
    (core_dir / "FeatureExtractor.mqh").write_text("// core v1\n", encoding="utf-8")

    is_runs = 0
    oos_runs = 0

    def _run(ini_text: str, stage_set: str, report_name: str, stage_tag: str):
        nonlocal is_runs, oos_runs
        if stage_tag.startswith("IS_FOLD_"):
            is_runs += 1
        elif stage_tag.startswith("OOS_FOLD_"):
            oos_runs += 1
        rep = _write_mt5_html(tester_dir / f"{report_name}.htm", trades=40, pf=1.45, exp=8.0, net=320.0, dd_pct=3.0)
        return rep, None

    execute_alpha_rsi_funnel(
        tester_dir=tester_dir,
        live_dirs=[live_dir],
        ea_root=ea_root,
        core_rel_paths=["Core/FeatureExtractor.mqh"],
        expert_rel_path="AlphaRsi\\Core\\AlphaRsiMain.ex5",
        symbol="XAUUSD",
        period="M15",
        train_start_utc_ms=t0,
        train_end_utc_ms=t_end,
        valid_start_utc_ms=v_start,
        valid_end_utc_ms=v_end,
        wfa_folds=3,
        embargo_sec=3600,
        set_content="InpFast=10\n",
        set_filename="cand.set",
        report_prefix="rep_anc",
        run_tester_fn=_run,
        min_oos_trades=100,
        skip_plateau=True,
        require_live_dir_guards=True,
    )
    assert is_runs == 1
    assert oos_runs == 3
