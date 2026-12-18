"""Unit tests for short-term native strategy miner and MT5 broker slippage calibrator."""
import json
from pathlib import Path
import pytest

from alpharsix_research.io_utils import sha256_file, write_json_utf8
from alpharsix_research.evaluation.slippage_calibrator import calibrate_from_deals
from alpharsix_research.factors.strategy_miner import (
    PROTOTYPE_FAMILIES,
    compute_eratio,
    compute_orthogonality_corr,
    evaluate_strategy_candidate,
    evaluate_top5_day_exclusion,
    materialize_micro_tables,
    mine_all_families,
    proto_sweep_reversal,
    SWEEP_EVENT_SEMANTICS,
)


def _build_fixture_micro_dir(tmp_path: Path, classification: str = 'TRAIN', n_rows: int = 80) -> Path:
    java_dir = tmp_path / f'java_micro_{classification}'
    java_dir.mkdir(parents=True, exist_ok=True)
    base_ms = 1_736_150_400_000  # 2025-01-06T08:00:00Z
    features = []
    labels = []
    for i in range(n_rows):
        phase = i % 4
        day_offset = (i // 4) * 86_400_000
        ts = base_ms + day_offset + (i % 4) * 900_000
        rid = f'r_{i:04d}'
        features.append(dict(
            row_id=rid,
            instrument_id='XAUUSD',
            trigger_type='RECLAIM_LOW' if phase < 3 else 'QUOTE_REVERSAL_UP',
            feature_set='test-v1',
            bar_open_ms=ts - 60_000,
            bar_close_ms=ts,
            signal_available_ms=ts,
            max_input_available_ms=ts,
            decision_seq=i + 1,
            bid=2650.0,
            ask=2650.1,
            mid=2650.05,
            spread_pips=1.0,
            spread_to_atr1m=0.10,
            spread_slope_30s=0.0,
            execution_halt=False,
            halt_reason='',
            warmup_ready=True,
            atr1m=1.0,
            m5_atr=2.2,
            utc_hour=9,
            utc_minute=0,
            session_code='LONDON',
            adr_usage_ratio=0.30,
            micro_spread_ratio=1.0,
            micro_atr_ratio=1.1,
            micro_ratio=1.0,
            micro_vol_pct=0.5,
            micro_er30s=0.60,
            micro_er5m=0.50,
            micro_delta_mid_30s_atr=0.5,
            micro_pullback_30s=0.40,
            micro_pos15m=0.2,
            micro_pos3m=0.2,
            micro_flip_rate_120s=0.3,
            micro_tick_rate_z=2.0,
            micro_bocpd_prob=0.1,
            quote_imbalance_3s=0.4,
            quote_imbalance_10s=0.55 if phase != 2 else 0.05,
            quote_imbalance_30s=0.35,
            tick_count_10s=15,
            tick_count_30s=40,
            absorption_ratio_10s=0.06,
            absorption_ratio_30s=0.05,
            dist_high15m_atr=-0.05,
            dist_low15m_atr=0.05,
            sweep_reclaim_ratio=1.25 if phase < 3 else 0.0,
            sweep_breach_ms=ts - 5_000 if phase < 3 else None,
            sweep_anchor_px=2650.0 if phase < 3 else None,
            sweep_extreme_px=2649.8 if phase < 3 else None,
            micro_align=60,
            intraday_align=60,
            macro_align=50,
            overall_align=55,
            micro_alpharsix='NORMAL_MOMENTUM',
            micro_direction=1,
            m5_alpharsix='HIGH_VOL_TREND',
            m5_direction=1,
            m5_adx=28.0,
            m5_pos=0.8,
            m10_alpharsix='NORMAL_MOMENTUM',
            m10_direction=1,
            m15_alpharsix='NORMAL_MOMENTUM',
            m15_direction=1,
            m30_alpharsix='NORMAL_MOMENTUM',
            m30_direction=1,
            h1_alpharsix='HIGH_VOL_TREND',
            h1_direction=1,
            h1_adx=30.0,
            h1_pos=0.75,
            h4_alpharsix='NORMAL_MOMENTUM',
            h4_direction=1,
            d1_alpharsix='NORMAL_MOMENTUM',
            d1_direction=1,
            m1_open=2649.8,
            m1_high=2650.3,
            m1_low=2649.7,
            m1_close=2650.05,
            ema9=2649.9,
            ema21=2649.7,
            ema55=2649.5,
            ema_alignment='BULLISH',
            rsi14=55.0,
            boll_width_pct=0.2,
            boll_squeeze=False,
            vwap=2648.0,
            vwap_dev_atr=2.05,
            poc_price=2649.8,
            vah_price=2650.2,
            val_price=2649.4,
            prev_nearest_support=2649.5,
            prev_nearest_resistance=2651.0,
        ))
        for hz in ('S180', 'S300', 'M30', 'SCALP_ASYM', 'INTRADAY_TRAIL', 'LIMIT_PULLBACK_15S', 'LIMIT_PULLBACK_60S'):
            for d in (1, -1):
                win = (d == 1 and phase != 2)
                stress_bps = 4.5 if win else -3.5
                labels.append(dict(
                    row_id=rid,
                    instrument_id='XAUUSD',
                    horizon=hz,
                    method='PATH' if hz in ('S180', 'S300', 'M30') else 'ASYM_MARKET',
                    direction=d,
                    cost_version='linear-v1',
                    account_ccy='USD',
                    filled=True,
                    entry_ms=ts + 250,
                    exit_ms=ts + 180_000,
                    exit_trigger_ms=ts + 179_750 if hz == 'SCALP_ASYM' else ts + 180_000,
                    label_available_ms=ts + 180_000,
                    entry_px=2650.1,
                    exit_px=2651.5 if win else 2649.0,
                    mid_return=0.0005 if win else -0.0004,
                    forward_return=0.0005 if win else -0.0004,
                    mfe_atr=1.6 if win else 0.4,
                    mae_atr=-0.6 if win else -1.3,
                    time_to_mfe_ms=60_000,
                    time_to_mae_ms=20_000,
                    exit_reason='TRAIL_STOP' if win else 'STOP_LOSS',
                    rollover_days=0,
                    zero_bps=stress_bps + 2.0,
                    normal_bps=stress_bps + 1.0,
                    stress_bps=stress_bps,
                    status='OK',
                    reason_code='',
                ))

    feat_path = java_dir / 'micro_features.jsonl'
    lbl_path = java_dir / 'micro_labels.jsonl'
    feat_path.write_text('\n'.join(json.dumps(r) for r in features) + '\n', encoding='utf-8')
    lbl_path.write_text('\n'.join(json.dumps(l) for l in labels) + '\n', encoding='utf-8')
    manifest = dict(
        schema=1,
        kind='MICRO_WIDE_TABLES',
        plan_file='xauusd-pilot.yaml',
        universe_scope='SINGLE_INSTRUMENT_PILOT',
        plan={'symbols': ['XAUUSD']},
        classification=classification,
        session='NY_17_V2',
        trading_days=list(range(base_ms // 86_400_000, base_ms // 86_400_000 + (n_rows + 3) // 4)),
        sweep_event_semantics=SWEEP_EVENT_SEMANTICS,
        execution_cost_evidence={'status': 'UNCALIBRATED', 'scalp_exit_delay_ms': 250},
        horizons=['S180', 'S300', 'M30', 'SCALP_ASYM', 'INTRADAY_TRAIL', 'LIMIT_PULLBACK_15S', 'LIMIT_PULLBACK_60S'],
        feature_rows=len(features),
        label_rows=len(labels),
        files={
            'micro_features.jsonl': sha256_file(feat_path),
            'micro_labels.jsonl': sha256_file(lbl_path),
        },
    )
    write_json_utf8(java_dir / 'micro_manifest.json', manifest)
    return java_dir


def test_holdout_firewall_blocks_materialization_and_mining(tmp_path):
    java_holdout = _build_fixture_micro_dir(tmp_path, classification='HOLDOUT', n_rows=10)
    with pytest.raises(PermissionError, match='HOLDOUT_ACCESS_FORBIDDEN'):
        materialize_micro_tables(java_holdout, tmp_path / 'pq_holdout')


def test_causal_leakage_is_rejected_with_trial_log(tmp_path):
    java_dir = _build_fixture_micro_dir(tmp_path, classification='TRAIN', n_rows=40)
    pq_dir = tmp_path / 'pq_train'
    materialize_micro_tables(java_dir, pq_dir)

    def leaky_strategy(rows, *, threshold=0.1):
        # Deliberate future leakage: uses last row's mid price across all earlier rows
        future_mid = rows[-1]['mid']
        return {r['row_id']: (1 if future_mid > threshold else -1) for r in rows}

    trials_log = tmp_path / 'trials.jsonl'
    res = evaluate_strategy_candidate(
        pq_dir, 'leaky', leaky_strategy, {'threshold': 0.1}, 'S180', 'SCALP_ASYM',
        trials_log=trials_log,
    )
    assert not res['causal_check_passed']
    assert res['reject_reason'] == 'FUTURE_LEAKAGE_DETECTED'
    assert res['verdict'] == 'INVALID_INPUT'
    assert trials_log.is_file()


def test_four_families_mining_gates_and_orthogonality_penalty(tmp_path):
    java_dir = _build_fixture_micro_dir(tmp_path, classification='TRAIN', n_rows=80)
    pq_dir = tmp_path / 'pq_train'
    materialize_micro_tables(java_dir, pq_dir)
    trials_log = tmp_path / 'trials.jsonl'

    # Positive candidate on TRAIN passes E-Ratio, smoothness, top5-day exclusion, walk-forward
    res_pos = evaluate_strategy_candidate(
        pq_dir,
        'sweep_reversal',
        proto_sweep_reversal,
        dict(PROTOTYPE_FAMILIES['sweep_reversal']['default_params']),
        'S180',
        'LIMIT_PULLBACK_15S',
        trials_log=trials_log,
    )
    assert res_pos['causal_check_passed']
    assert res_pos['eratio']['e_ratio'] > 2.0
    assert res_pos['top5_day_exclusion']['passed']
    assert res_pos['neighborhood_smoothness']['passed']
    assert res_pos['walk_forward']['passed']
    assert res_pos['verdict'] == 'CANDIDATE_FOR_HUMAN_REVIEW'

    # Synthetic data MUST NEVER pass promotion even with identical positive returns
    java_syn = _build_fixture_micro_dir(tmp_path, classification='SYNTHETIC', n_rows=80)
    pq_syn = tmp_path / 'pq_syn'
    materialize_micro_tables(java_syn, pq_syn)
    syn_summary = mine_all_families(pq_syn, tmp_path / 'syn_trials.jsonl')
    assert syn_summary['families_evaluated'] == 4
    assert all(r['verdict'] == 'INSUFFICIENT_EVIDENCE' for r in syn_summary['results'])


def test_top5_day_exclusion_catches_single_lucky_day():
    trades = [
        {'day': f'2025-01-{d:02d}', 'stress_bps': -1.0} for d in range(1, 20)
    ] + [{'day': '2025-01-20', 'stress_bps': 50.0}]
    res = evaluate_top5_day_exclusion(trades)
    assert res['dropped_days'] == 1
    assert not res['passed']
    assert res['stress_mean_bps'] == -1.0


def test_orthogonality_correlation_and_slippage_calibrator():
    deals = [
        {'time': '2025-01-06 08:05:00', 'side': 'BUY', 'requested_price': '2650.00', 'fill_price': '2650.06', 'profit': '15.0', 'commission': '-0.7', 'swap': '0'},
        {'time': '2025-01-06 08:15:00', 'side': 'SELL', 'requested_price': '2651.00', 'fill_price': '2650.92', 'profit': '12.0', 'commission': '-0.7', 'swap': '0'},
        {'time': '2025-01-07 09:05:00', 'side': 'BUY', 'requested_price': '2655.00', 'fill_price': '2655.05', 'profit': '-5.0', 'commission': '-0.7', 'swap': '0'},
        {'time': '2025-01-08 09:30:00', 'side': 'BUY', 'requested_price': '2660.00', 'fill_price': '2660.12', 'profit': '22.0', 'commission': '-0.7', 'swap': '0'},
        {'time': '2025-01-09 10:00:00', 'side': 'SELL', 'requested_price': '2658.00', 'fill_price': '2657.85', 'profit': '18.0', 'commission': '-0.7', 'swap': '0'},
    ]
    cal = calibrate_from_deals(deals, pip_size=0.1, min_session_samples=5)
    assert cal['valid_deals'] == 5
    assert cal['last_observed_ms'] > cal['first_observed_ms']
    assert cal['sessions']['LONDON']['source'] == 'EMPIRICAL'
    assert cal['sessions']['LONDON']['normal_pips'] == pytest.approx(0.8, abs=0.05)
    assert cal['sessions']['LONDON']['stress_pips'] >= cal['sessions']['LONDON']['normal_pips']
    assert len(cal['existing_strategy_daily_pnl']) == 4
    scoped_deals = [dict(deal, symbol='XAUUSD.s') for deal in deals]
    scoped_deals += [dict(deals[-1], symbol='EURUSD', slippage_pips=100)]
    scoped_deals += [dict(deals[-1], symbol='XAUUSD.s', side='unknown')]
    scoped = calibrate_from_deals(scoped_deals, venue='test-broker', broker_symbol='XAUUSD.s')
    assert scoped['broker_symbol'] == 'XAUUSD.s' and scoped['slippage_samples'] == 5
    assert scoped['sessions']['LONDON']['source'] == 'CONFIG_DEFAULT'

    cand_trades = [
        {'day': '2025-01-06', 'stress_bps': 5.0},
        {'day': '2025-01-07', 'stress_bps': -2.0},
        {'day': '2025-01-08', 'stress_bps': 6.0},
        {'day': '2025-01-09', 'stress_bps': 4.0},
    ]
    corr = compute_orthogonality_corr(cand_trades, cal['existing_strategy_daily_pnl'])
    assert corr is not None and corr > 0.90


def test_vectorized_neighbor_decisions_match_each_builtin(tmp_path, monkeypatch):
    import pyarrow.parquet as pq
    import alpharsix_research.replay.prototype_arrow as columnar
    from alpharsix_research.factors.strategy_miner import evaluate_neighborhood_smoothness
    from alpharsix_research.replay.wide_arrow import read_label_index

    parquet = tmp_path / 'vector'
    materialize_micro_tables(_build_fixture_micro_dir(tmp_path, classification='SYNTHETIC'), parquet)
    rows = pq.read_table(parquet / 'micro_features.parquet').to_pylist()
    table = pq.read_table(parquet / 'micro_labels.parquet').to_pylist()
    full_index = {(r['row_id'], r['horizon'], r['direction']): r for r in table}
    for spec in PROTOTYPE_FAMILIES.values():
        fn, defaults, horizon = spec['fn'], spec['default_params'], spec['exit_horizon']
        for param in defaults:
            for multiple in (0.85, 1.0, 1.15):
                candidate = defaults | {param: round(defaults[param] * multiple, 6)}
                def no_fallback(*_a, **_kw):
                    pytest.fail('expected Arrow path for valid fixture')
                scorer = columnar.build_neighbor_scorer(fn.__name__, rows, no_fallback, defaults)
                assert scorer(candidate) == fn(rows, **candidate)

        projected = read_label_index(parquet / 'micro_labels.parquet', (horizon,), tuple(
            k for k in table[0] if k not in ('row_id', 'horizon', 'direction')))
        assert projected == {k: v for k, v in full_index.items() if k[1] == horizon}
        with monkeypatch.context() as mp:
            mp.setattr('alpharsix_research.factors.strategy_miner.build_neighbor_scorer',
                       lambda _name, ordered, f, _defaults: lambda params: f(ordered, **params))
            original = evaluate_neighborhood_smoothness(fn, defaults, rows, full_index, horizon)
        assert evaluate_neighborhood_smoothness(fn, defaults, rows, projected, horizon) == original


def test_columnar_eratio_clipping_matches_reference():
    signals = {f'r{i}': 1 for i in range(4)}
    index = {('r0', 'S30', 1): dict(status='OK', mfe_atr=2.0, mae_atr=-1.0),
             ('r1', 'S30', 1): dict(status='OK', mfe_atr=-3.0, mae_atr=0.0),
             ('r2', 'S30', 1): dict(status='OK', mfe_atr=1.0, mae_atr=2.0),
             ('r3', 'S30', 1): dict(status='EXCLUDED', mfe_atr=99.0, mae_atr=1.0)}
    mean_mfe = (2.0 + 0.0 + 1.0) / 3
    mean_mae = (1.0 + 1e-9 + 2.0) / 3
    assert compute_eratio(signals, index, 'S30') == dict(
        samples=3, mean_mfe_atr=round(mean_mfe, 4), mean_mae_atr=round(mean_mae, 4),
        e_ratio=round(mean_mfe / mean_mae, 4))
