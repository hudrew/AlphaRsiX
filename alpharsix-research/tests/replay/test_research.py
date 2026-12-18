import datetime as dt
import hashlib
import json
import pytest
from decimal import Decimal as D
from alpharsix_research.evaluation.statistics_alpha import (
    analyze, continuous, evaluate_verdict, ranks, training, holm, walk_forward,
    momentum_baseline, session_baseline, momentum_filter_baseline, static_session_filter_baseline,
)
from alpharsix_research.replay.research import (
    costs, cost_version_for_plan, count_rollover_days, unique, require, Quotes,
    resolve_fx_spec, run as run_research,
)
from alpharsix_research.evaluation.power_alpha import estimate_power
from alpharsix_research.factors.factor_harness import (
    append_trial_log, causal_perturbation_check, evaluate_factor,
    materialize_wide_tables, plugin_ema_trend_gate, plugin_mtf_01,
    plugin_rev_01, static_safety_check,
)
import struct


def test_correlation():
    assert ranks([2,1,1])==[3,1.5,1.5]
    for direction in [-1,1]:
        r=continuous([(x, direction*x) for x in [2,1,1,5]])
        assert r['ic']==r['rank_ic']==direction
    assert continuous([(1,1),(1,2)])['ic'] is None
    assert continuous([(None,None)])['rank_ic'] is None


def test_continuous_five_bins():
    # Five-quantile split: four cuts produce five bins.
    xs = list(range(10))
    r = continuous(list(zip(xs, xs)))
    assert len(r['cuts']) == 4
    assert len(r['bins']) == 5
    assert sum(b['n'] for b in r['bins']) == 10


def test_continuous_duplicate_cuts_flagged():
    # All-same x values produce fewer than 4 distinct cuts.
    r = continuous([(1, float(i)) for i in range(10)])
    assert r['duplicate_cuts'] is True


def test_folds():
    base = [dict(label_available_ms=5, value=2)]
    assert training(base+[dict(label_available_ms=10,value=1e10)],10)==base
    assert training(base,10,5)==[]
    with pytest.raises(ValueError):
        unique(base*2,'value')
    assert holm({'a':.01,'b':.02,'c':None,'d':.001})['a']==.03


def test_costs():
    spec=dict(contractSize=10, commissionPerLotUsd=.60, defaultSlippageNormalPips=1,
              defaultSlippageStressPips=2, pipSize=.01)
    for d in (1,-1):
        assert costs(spec,'NORMAL',{'quantity':2},d,D('100.10'),
                     D('100.10')+D('.5')*d,D(1),D(1))['net']==D('8.40')
    quotes=Quotes(struct.pack('>qdd',1000,1,3))
    assert quotes.fx('JPY',999,10) is None and quotes.fx('JPY',1011,10) is None
    assert quotes.fx('JPY',1000,10)==D('.5')


def test_blocks_and_groups():
    rows = [dict(day=i,group=g,NORMAL=i+v,STRESS=-1,ZERO=1,sample_id=str((i,g)),
                 rev=i,market_return=v,entry_ms=i,exit_ms=i+1)
            for i in range(5) for g,v in [('B',2),('C',-2),('D',0)]]
    args = ({'s':rows},{'s':['UNKNOWN_H1']},dict(seed=42,draws=500,minimumGroup=2,minimumBlocks=2))
    result, curves = analyze(*args)
    assert result==analyze(*args)[0]
    assert result['s']['counts']==dict(A=15,B=5,C=5,D=5)
    assert result['s']['ci95']==pytest.approx([4,4],abs=1e-10,rel=1e-10) and sum(r['taken'] for r in curves)==5


def test_b_only_curve_independent():
    # B events alternate with C events; the B-exclusive curve must not be blocked by C entries.
    rows = [dict(day=0,group='B',NORMAL=1,STRESS=0,ZERO=0,sample_id='b1',
                 rev=1,market_return=0.01,entry_ms=0,exit_ms=10),
            dict(day=0,group='C',NORMAL=-1,STRESS=0,ZERO=0,sample_id='c1',
                 rev=-1,market_return=-0.01,entry_ms=5,exit_ms=15),
            dict(day=0,group='B',NORMAL=1,STRESS=0,ZERO=0,sample_id='b2',
                 rev=2,market_return=0.02,entry_ms=20,exit_ms=30)]
    result, curves = analyze({'s':rows},{'s':[]},
                             dict(seed=1,draws=50,minimumGroup=1,minimumBlocks=1))
    b_curves = [c for c in curves if c['b_only_taken']]
    assert len(b_curves) == 2


def test_b_negative_conclusion_rejected():
    # delta B−C > 0 but B mean < 0: conclusion must signal rejection.
    rows = [dict(day=i,group=g,NORMAL=v,STRESS=0,ZERO=0,sample_id=f'{i}{g}',
                 rev=float(i),market_return=float(v),entry_ms=i,exit_ms=i+1)
            for i in range(40) for g,v in [('B',-1),('C',-5),('D',0)]]
    result, _ = analyze({'s':rows},{'s':[]},
                        dict(seed=1,draws=200,minimumGroup=10,minimumBlocks=5))
    assert result['s']['conclusion'] == '拒绝（B 为负）'


def test_all_days_includes_zero_event_days():
    # Supplying all_days with extra empty days must not change per-symbol results,
    # but those days should be resampled in bootstrap (no assertion needed beyond no crash).
    rows = [dict(day=i,group=g,NORMAL=float(i),STRESS=0.0,ZERO=0.0,
                 sample_id=f'{i}{g}',rev=float(i),market_return=float(i),
                 entry_ms=i,exit_ms=i+1)
            for i in range(10) for g,v in [('B',1),('C',-1),('D',0)]]
    plan = dict(seed=7,draws=200,minimumGroup=5,minimumBlocks=5)
    result_no_extra, _ = analyze({'s':rows},{'s':[]},plan)
    # Extra days with no events (days 10..19)
    result_extra, _ = analyze({'s':rows},{'s':[]},plan, all_days=list(range(20)))
    # Core statistics must be identical regardless of empty days added.
    assert result_no_extra['s']['counts'] == result_extra['s']['counts']
    assert result_no_extra['s']['delta_bc'] == result_extra['s']['delta_bc']


def test_validation_spike_cannot_change_training_cuts():
    rows = [dict(rev=float(i),market_return=i/1000,day=0,label_available_ms=i+1) for i in range(4)]
    crossing = dict(rev=1e10,market_return=9,day=0,label_available_ms=86400000)
    future = dict(rev=-1e10,market_return=-10,day=1,label_available_ms=86400001)
    initial = walk_forward({'s':rows},[0,1])[0]
    later = walk_forward({'s':rows+[crossing,future]},[0,1])[0]
    assert initial['cuts']==later['cuts'] and later['train']==4 and later['excluded']==1


def test_walk_forward_five_bins():
    rows = [dict(rev=float(i),market_return=float(i),day=0,
                 label_available_ms=i+1,group='B') for i in range(20)]
    valid = [dict(rev=float(i),market_return=float(i),day=1,
                  label_available_ms=86400000+i,group='B') for i in range(10)]
    fold = walk_forward({'s':rows+valid},[0,1])[0]
    assert fold['cuts'] is not None and len(fold['cuts']) == 4
    assert fold['validation_bins'] is not None and len(fold['validation_bins']) == 5
    assert fold['validation_group_coverage'] is not None


def test_momentum_baseline():
    rows = [dict(rev=1.0, market_return=0.01, entry_ms=0, NORMAL=1, STRESS=0, ZERO=0),
            dict(rev=-1.0, market_return=-0.02, entry_ms=1, NORMAL=-1, STRESS=0, ZERO=0),
            dict(rev=0.0, market_return=0.0, entry_ms=2, NORMAL=0, STRESS=0, ZERO=0)]
    mb = momentum_baseline(rows)
    assert mb['n_up'] == 1 and mb['n_down'] == 1
    assert abs(mb['spread'] - 0.03) < 1e-10


def test_session_baseline():
    rows = [dict(NORMAL=float(h), entry_ms=h*3600000) for h in [0, 8, 12, 16, 20, 0]]
    sb = session_baseline(rows)
    assert sb[0]['n'] == 2
    for h in (8, 12, 16, 20):
        assert sb[h]['n'] == 1


def _sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def _write_single_symbol_bundle(root, symbol, spec, plan, entry_px=2650.0, exit_px=2655.0):
    root.mkdir(parents=True, exist_ok=True)
    # Ticks spaced <= 250s (< gapMs=300s): decision at t_sig (seq 1), entry at t_sig+300, intermediate ticks, exit at t_sig+900_000
    t_sig = 1_000_000
    t_entry = t_sig + 300
    t_exit = t_sig + 900_000
    quote_bytes = b''.join([
        struct.pack('>qdd', t_sig, entry_px - 0.1, entry_px),
        struct.pack('>qdd', t_entry, entry_px - 0.1, entry_px),
        struct.pack('>qdd', t_sig + 250_000, entry_px, entry_px + 0.1),
        struct.pack('>qdd', t_sig + 500_000, entry_px, entry_px + 0.1),
        struct.pack('>qdd', t_sig + 750_000, entry_px, entry_px + 0.1),
        struct.pack('>qdd', t_exit, exit_px, exit_px + 0.1),
    ])
    (root / f'{symbol}.bin').write_bytes(quote_bytes)
    raw_sha = 'generator-v1-24'
    spec_sha = 'a' * 64
    source = 'SYNTHETIC_DEMO'
    sample_id = hashlib.sha256(
        '|'.join([raw_sha, spec_sha, source, symbol, 'M5', plan['version'], str(t_sig), '1']).encode()
    ).hexdigest()
    sample = dict(
        sample_id=sample_id,
        instrument_id=symbol,
        timeframe='M5',
        feature_set=plan['version'],
        alpharsix='HIGH_VOL_TREND',
        direction=1,
        h1_direction=1,
        factor_mtf=1,
        factor_rev=((entry_px + 0.5) - entry_px) / 2.0,
        vwap=entry_px + 0.5,
        close=entry_px,
        atr=2.0,
        bar_close_ms=t_sig,
        h1_close_ms=t_sig,
        signal_available_ms=t_sig,
        max_input_available_ms=t_sig,
        decision_seq=1,
        warmup_ready=True,
        execution_halt=False,
        reason_code='',
    )
    (root / f'{symbol}.features.json').write_text(json.dumps([sample]))
    account_ccy = plan.get('accountCurrency', 'USD')
    fee_model = plan.get('feeModel', 'PER_LOT')
    cost_version = 'linear-v1' if fee_model == 'PER_LOT' else 'linear-bps-v1'
    labels, ledger = [], []
    ret = (exit_px - entry_px) / entry_px
    move = (exit_px - entry_px) / sample['atr']
    init_spread_mae = -0.1 / sample['atr']
    for method in ('FIXED', 'BARRIER'):
        labels.append(dict(
            sample_id=sample_id, horizon='M5x3', method=method, label_version='v1',
            entry_ms=t_entry, exit_ms=t_exit, label_available_ms=t_exit,
            forward_return=ret, mfe_atr=move, mae_atr=init_spread_mae, status='OK', reason_code=''
        ))
        for scenario in ('ZERO', 'NORMAL', 'STRESS'):
            c = costs(spec, scenario, plan, 1, D(str(entry_px)), D(str(exit_px)), D(1), D(1))
            ledger.append(dict(
                sample_id=sample_id, horizon='M5x3', method=method, scenario=scenario,
                cost_version=cost_version, account_ccy=account_ccy,
                **{k: str(v) for k, v in c.items()}, status='OK', reason_code=''
            ))
    (root / 'labels.json').write_text(json.dumps(labels))
    (root / 'ledger.json').write_text(json.dumps(ledger))
    files = {p.name: _sha256_bytes(p.read_bytes()) for p in root.iterdir()}
    manifest = dict(
        schema=1,
        plan_file='pilot.yaml',
        universe_scope='SINGLE_INSTRUMENT_PILOT' if len(plan['symbols']) == 1 else 'MULTI_SYMBOL_FAMILY',
        plan=plan,
        classification='SYNTHETIC',
        config={'pilot.yaml': 'b' * 64, 'instruments.yaml': spec_sha, 'alpharsix-engine-default.yaml': 'c' * 64},
        specs={symbol: spec},
        session=plan.get('calendar', 'NY_17_V2'),
        sources={
            f'{symbol}_proof': dict(
                venue='DEMO', source='SYNTHETIC_DEMO', startMs=-1, endMs=9999999999,
                license='synthetic', clock=plan.get('clock', 'US_DST_EET'),
                calendar=plan.get('calendar', 'NY_17_V2'), instrumentType=plan.get('instrumentType', 'SPOT'),
                rawSha256=raw_sha, specSha256=spec_sha,
            )
        },
        files=files,
    )
    (root / 'manifest.json').write_text(json.dumps(manifest))


def test_single_instrument_xauusd_without_usdjpy(tmp_path):
    spec = dict(symbol='XAUUSD', baseCurrency='XAU', quoteCurrency='USD', pipSize=0.10,
                contractSize=100.0, commissionPerLotUsd=7.0,
                defaultSlippageNormalPips=3.0, defaultSlippageStressPips=6.0)
    plan = dict(symbols=['XAUUSD'], version='alpha-001-xauusd-pilot-v1', hours=24,
                delayMs=250, maxAgeMs=5000, gapMs=300000, quantity=1, barrierAtr=10.0,
                accountCurrency='USD', feeModel='PER_LOT', clock='US_DST_EET',
                calendar='NY_17_V2', instrumentType='SPOT', seed=1729, draws=200,
                minimumBlocks=2, minimumGroup=2, minimumCoverage=0.1)
    src, dest = tmp_path / 'in', tmp_path / 'out'
    _write_single_symbol_bundle(src, 'XAUUSD', spec, plan)
    assert not (src / 'USDJPY.bin').exists()
    dest.mkdir()
    run_research(src, dest)
    summary = json.loads((dest / 'summary.json').read_text())
    assert summary['universe_scope'] == 'SINGLE_INSTRUMENT_PILOT'
    assert summary['symbols'] == ['XAUUSD']
    assert summary['verified'] is True
    assert 'SINGLE_INSTRUMENT_PILOT' in (dest / 'report.md').read_text()
    for artifact in ('report.md', 'summary.json', 'folds.json', 'checksums.json', 'ledger.parquet'):
        assert (dest / artifact).is_file()


def test_non_six_letter_symbol_and_bps_of_notional(tmp_path):
    # BTCUSDT long/short hand-calculated fixtures matching Java AlphaReplayGeneralizationTest
    btc_spec = dict(symbol='BTCUSDT', baseCurrency='BTC', quoteCurrency='USDT', pipSize=0.01,
                    contractSize=1.0, commissionPerLotUsd=0.0,
                    defaultSlippageNormalPips=0.0, defaultSlippageStressPips=0.0)
    btc_plan = dict(symbols=['BTCUSDT'], version='crypto-v1', hours=24, delayMs=250, maxAgeMs=5000,
                    gapMs=300000, quantity=1, barrierAtr=1000.0, accountCurrency='USDT',
                    feeModel='BPS_OF_NOTIONAL', feeBps=10, clock='UTC', calendar='UTC_00',
                    instrumentType='PERP', seed=42, draws=200, minimumBlocks=2, minimumGroup=2,
                    minimumCoverage=0.1)
    long_calc = costs(btc_spec, 'ZERO', btc_plan, 1, D('50000'), D('50500'), D(1), D(1))
    assert long_calc['commission'] == D('100.500000000000000000')
    assert long_calc['net'] == D('399.50')
    short_calc = costs(btc_spec, 'ZERO', btc_plan, -1, D('50000'), D('49500'), D(1), D(1))
    assert short_calc['commission'] == D('99.500000000000000000')
    assert short_calc['net'] == D('400.50')

    # AU2606 futures with slippage + FX: gross=28, slip=2.80, comm=1.694, net=23.51
    au_spec = dict(symbol='AU2606', baseCurrency='AU', quoteCurrency='CNY', pipSize=0.5,
                   contractSize=10.0, commissionPerLotUsd=0.0,
                   defaultSlippageNormalPips=1.0, defaultSlippageStressPips=2.0)
    au_plan = dict(quantity=2, feeModel='BPS_OF_NOTIONAL', feeBps=5)
    au_calc = costs(au_spec, 'NORMAL', au_plan, 1, D('600'), D('610'), D('0.14'), D('0.14'))
    assert au_calc['commission'] == D('1.694000000000000000')
    assert au_calc['net'] == D('23.51')

    # End-to-end research.run on non-6-letter BTCUSDT with BPS_OF_NOTIONAL
    src, dest = tmp_path / 'btc_in', tmp_path / 'btc_out'
    _write_single_symbol_bundle(src, 'BTCUSDT', btc_spec, btc_plan, entry_px=50000.0, exit_px=50500.0)
    dest.mkdir()
    run_research(src, dest)
    summary = json.loads((dest / 'summary.json').read_text())
    assert summary['fee_model'] == 'BPS_OF_NOTIONAL'
    assert summary['account_ccy'] == 'USDT'
    assert summary['universe_scope'] == 'SINGLE_INSTRUMENT_PILOT'


def test_missing_fx_pairs_rejected(tmp_path):
    spec = dict(symbol='GBPJPY', baseCurrency='GBP', quoteCurrency='JPY', pipSize=0.01,
                contractSize=100000.0, commissionPerLotUsd=7.0,
                defaultSlippageNormalPips=0.8, defaultSlippageStressPips=1.6)
    plan = dict(symbols=['GBPJPY'], version='jpy-missing-fx', hours=24, delayMs=250, maxAgeMs=5000,
                gapMs=300000, quantity=1, barrierAtr=10.0, accountCurrency='USD', fxPairs={},
                feeModel='PER_LOT', clock='US_DST_EET', calendar='NY_17_V2', instrumentType='SPOT',
                seed=1729, draws=200, minimumBlocks=2, minimumGroup=2, minimumCoverage=0.1)
    src, dest = tmp_path / 'jpy_in', tmp_path / 'jpy_out'
    _write_single_symbol_bundle(src, 'GBPJPY', spec, plan, entry_px=193.0, exit_px=193.5)
    dest.mkdir()
    with pytest.raises(ValueError, match='MISSING_FX'):
        run_research(src, dest)


def test_direct_and_inverted_fx_conversion():
    gbpusd = dict(baseCurrency='GBP', quoteCurrency='USD')
    usdjpy = dict(baseCurrency='USD', quoteCurrency='JPY')
    q_gbp = Quotes(struct.pack('>qdd', 1000, 1.24, 1.26))
    q_jpy = Quotes(struct.pack('>qdd', 1000, 149.0, 151.0))
    assert q_gbp.fx('GBP', 1000, 10, account_ccy='USD', fx_spec=gbpusd) == D('1.250000000000000000')
    assert q_jpy.fx('JPY', 1000, 10, account_ccy='USD', fx_spec=usdjpy) == (D(1) / D('150')).quantize(D('1e-18'))
    assert resolve_fx_spec(dict(symbol='XAUUSD', quoteCurrency='USD'), {}, {}, 'USD') == (None, None)
    fx_sym, fx_spec = resolve_fx_spec(
        dict(symbol='EURGBP', quoteCurrency='GBP'),
        dict(fxPairs={'GBP': 'GBPUSD'}),
        {'GBPUSD': gbpusd},
        'USD',
    )
    assert fx_sym == 'GBPUSD' and fx_spec == gbpusd


def test_rollover_days_matches_java_dst_and_triple_day():
    def ms(iso):
        return int(dt.datetime.fromisoformat(iso.replace('Z', '+00:00')).timestamp() * 1000)

    wed_before = ms('2026-01-07T21:55:00Z')
    wed_after = ms('2026-01-07T22:05:00Z')
    assert count_rollover_days(wed_before, wed_before + 60_000, 'NY_17_V2', 'WEDNESDAY') == 0
    assert count_rollover_days(wed_before, wed_after, 'NY_17_V2', 'WEDNESDAY') == 3
    assert count_rollover_days(wed_before, wed_after, 'NY_17_V2', None) == 1

    tue_edt_before = ms('2026-07-07T20:55:00Z')
    tue_edt_after = ms('2026-07-07T21:05:00Z')
    assert count_rollover_days(tue_edt_before, tue_edt_after, 'NY_17_V2', 'WEDNESDAY') == 1
    assert count_rollover_days(tue_edt_before, tue_edt_after, 'UTC_22_V2', 'WEDNESDAY') == 0

    utc_before = ms('2026-01-07T23:55:00Z')
    utc_after = ms('2026-01-08T00:05:00Z')
    assert count_rollover_days(utc_before, utc_after, 'UTC_00_V2', None) == 1


def test_taxes_and_signed_financing_costs():
    spec = dict(contractSize=10, commissionPerLotUsd=0.60, defaultSlippageNormalPips=0,
                defaultSlippageStressPips=0, pipSize=0.01)
    plan = dict(quantity=2, feeModel='PER_LOT', taxBps=5,
                financingLongPerLotPerDayUsd=3.50, financingShortPerLotPerDayUsd=-1.50)
    assert cost_version_for_plan(plan) == 'linear-v2'

    long_c = costs(spec, 'ZERO', plan, 1, D('100'), D('102'), D(1), D(1), rollover_days=3)
    assert long_c['taxes'] == D('2.020000000000000000')
    assert long_c['financing'] == D('21.000000000000000000')
    assert long_c['net'] == D('15.78')

    short_c = costs(spec, 'ZERO', plan, -1, D('100'), D('98'), D(1), D(1), rollover_days=3)
    assert short_c['taxes'] == D('1.980000000000000000')
    assert short_c['financing'] == D('-9.000000000000000000')
    assert short_c['net'] == D('45.82')


def test_market_closure_and_missing_financing_reconciled(tmp_path):
    def ms(iso):
        return int(dt.datetime.fromisoformat(iso.replace('Z', '+00:00')).timestamp() * 1000)

    spec = dict(symbol='XAUUSD', baseCurrency='XAU', quoteCurrency='USD', pipSize=0.10,
                contractSize=100.0, commissionPerLotUsd=7.0,
                defaultSlippageNormalPips=3.0, defaultSlippageStressPips=6.0)
    t_sig = ms('2026-01-07T21:55:00Z')
    for reason, extra_plan in [
        ('MARKET_CLOSED', dict(marketClosures=[dict(startMs=ms('2026-01-07T22:00:00Z'),
                                                    endMs=ms('2026-01-07T23:00:00Z'), reason='EARLY_CLOSE')])),
        ('MISSING_FINANCING', dict(financingTripleDay='WEDNESDAY', requireExplicitFinancingOnRollover=True)),
    ]:
        plan = dict(symbols=['XAUUSD'], version='p02-v1', hours=24, delayMs=250, maxAgeMs=5000,
                    gapMs=300000, quantity=1, barrierAtr=10.0, accountCurrency='USD',
                    feeModel='PER_LOT', clock='US_DST_EET', calendar='NY_17_V2', instrumentType='SPOT',
                    seed=1729, draws=200, minimumBlocks=2, minimumGroup=2, minimumCoverage=0.1, **extra_plan)
        src = tmp_path / f'{reason}_in'
        dest = tmp_path / f'{reason}_out'
        src.mkdir()
        dest.mkdir()
        quote_bytes = b''.join([
            struct.pack('>qdd', t_sig, 2649.9, 2650.0),
            struct.pack('>qdd', t_sig + 300, 2649.9, 2650.0),
            struct.pack('>qdd', t_sig + 250_000, 2650.0, 2650.1),
            struct.pack('>qdd', t_sig + 500_000, 2650.0, 2650.1),
            struct.pack('>qdd', t_sig + 750_000, 2650.0, 2650.1),
            struct.pack('>qdd', t_sig + 900_000, 2652.0, 2652.1),
        ])
        (src / 'XAUUSD.bin').write_bytes(quote_bytes)
        raw_sha, spec_sha = 'generator-v1-24', 'a' * 64
        sample_id = hashlib.sha256(
            '|'.join([raw_sha, spec_sha, 'SYNTHETIC_DEMO', 'XAUUSD', 'M5', plan['version'], str(t_sig), '1']).encode()
        ).hexdigest()
        sample = dict(sample_id=sample_id, instrument_id='XAUUSD', timeframe='M5', feature_set=plan['version'],
                      alpharsix='HIGH_VOL_TREND', direction=1, h1_direction=1, factor_mtf=1,
                      factor_rev=0.25, vwap=2650.5, close=2650.0, atr=2.0, bar_close_ms=t_sig,
                      h1_close_ms=t_sig, signal_available_ms=t_sig, max_input_available_ms=t_sig,
                      decision_seq=1, warmup_ready=True, execution_halt=False, reason_code='')
        (src / 'XAUUSD.features.json').write_text(json.dumps([sample]))
        labels = [dict(sample_id=sample_id, horizon='M5x3', method=m, label_version='v1',
                       entry_ms=None, exit_ms=None, label_available_ms=None,
                       forward_return=None, mfe_atr=None, mae_atr=None,
                       status='EXCLUDED', reason_code=reason) for m in ('FIXED', 'BARRIER')]
        (src / 'labels.json').write_text(json.dumps(labels))
        (src / 'ledger.json').write_text('[]')
        files = {p.name: _sha256_bytes(p.read_bytes()) for p in src.iterdir()}
        manifest = dict(schema=1, plan_file='pilot.yaml', universe_scope='SINGLE_INSTRUMENT_PILOT',
                        plan=plan, classification='SYNTHETIC',
                        config={'pilot.yaml': 'b'*64, 'instruments.yaml': spec_sha, 'alpharsix-engine-default.yaml': 'c'*64},
                        specs={'XAUUSD': spec}, session='NY_17_V2', trading_days=[t_sig // 86400000, t_sig // 86400000 + 1],
                        sources={'XAUUSD_proof': dict(venue='DEMO', source='SYNTHETIC_DEMO', startMs=-1,
                                                      endMs=9999999999, license='synthetic', clock='US_DST_EET',
                                                      calendar='NY_17_V2', instrumentType='SPOT',
                                                      rawSha256=raw_sha, specSha256=spec_sha)},
                        files=files)
        (src / 'manifest.json').write_text(json.dumps(manifest))
        run_research(src, dest)
        summary = json.loads((dest / 'summary.json').read_text())
        assert summary['results']['XAUUSD']['excluded'][reason] == 1
        assert summary['calendar_days'] == 2


def test_rev01_mid_return_direction_agnostic_and_baselines_wired(tmp_path):
    spec = dict(symbol='XAUUSD', baseCurrency='XAU', quoteCurrency='USD', pipSize=0.10,
                contractSize=100.0, commissionPerLotUsd=7.0,
                defaultSlippageNormalPips=3.0, defaultSlippageStressPips=6.0)
    plan = dict(symbols=['XAUUSD'], version='alpha-001-xauusd-pilot-v1', hours=24,
                delayMs=250, maxAgeMs=5000, gapMs=300000, quantity=1, barrierAtr=10.0,
                accountCurrency='USD', feeModel='PER_LOT', clock='US_DST_EET',
                calendar='NY_17_V2', instrumentType='SPOT', seed=1729, draws=200,
                minimumBlocks=2, minimumGroup=2, minimumCoverage=0.1,
                staticSessionUtcHours=[0, 8, 12, 16])
    src, dest = tmp_path / 'mid_in', tmp_path / 'mid_out'
    _write_single_symbol_bundle(src, 'XAUUSD', spec, plan)
    # Inject trading_days with an extra zero-event calendar day
    manifest = json.loads((src / 'manifest.json').read_text())
    manifest['trading_days'] = [0, 1, 2]
    (src / 'manifest.json').write_text(json.dumps(manifest))
    dest.mkdir()
    run_research(src, dest)
    summary = json.loads((dest / 'summary.json').read_text())
    res = summary['results']['XAUUSD']
    assert summary['calendar_days'] == 3
    assert res['calendar_days'] == 3
    assert res['rev']['return_basis'] == 'MID_PRICE_UNIFIED'
    assert res['rev_exec']['return_basis'] == 'EXECUTION_SIDE'
    assert 'momentum' in res['baselines'] and 'static_session' in res['baselines']
    assert set(res['executable'].keys()) == {'A', 'B', 'momentum', 'static_session'}
    assert res['verdict']['code'] == 'INSUFFICIENT_EVIDENCE'


def test_formal_four_verdict_fixtures():
    plan = dict(minimumGroup=30, minimumBlocks=20, minimumCoverage=0.15,
                minEconomicDeltaBp=1.5, alphaLevel=0.05, minValidBootstrapRatio=0.95)
    base_stats = dict(
        counts=dict(A=100, B=50, C=35, D=15),
        bps=dict(B=dict(NORMAL=dict(mean=3.5), STRESS=dict(mean=1.2))),
        delta_bc=2.8, delta_ba=1.1, coverage=0.50, blocks=25,
        bootstrap_valid_ratio=0.99, ci95=[0.8, 4.9], holm=0.012,
        executable=dict(B=dict(mean_normal_bps=2.4)),
    )
    # 1. INVALID_INPUT takes highest priority even when all metrics look passing
    v_invalid = evaluate_verdict(base_stats, plan, classification='HOLDOUT',
                                 input_valid=False, invalid_reasons=['TIMESTAMP_TRAVEL'])
    assert v_invalid['code'] == 'INVALID_INPUT' and v_invalid['label'] == '输入无效'

    # 2. INSUFFICIENT_EVIDENCE for TRAIN/SYNTHETIC or small group/power
    v_dev = evaluate_verdict(base_stats, plan, classification='TRAIN')
    assert v_dev['code'] == 'INSUFFICIENT_EVIDENCE'
    v_small_c = evaluate_verdict({**base_stats, 'counts': dict(A=80, B=50, C=10, D=20)},
                                 plan, classification='HOLDOUT')
    assert v_small_c['code'] == 'INSUFFICIENT_EVIDENCE' and 'GROUP_C_BELOW_MIN' in v_small_c['reasons']
    v_low_power = evaluate_verdict(base_stats, plan, classification='HOLDOUT', power_sufficient=False)
    assert v_low_power['code'] == 'INSUFFICIENT_EVIDENCE' and 'POWER_INSUFFICIENT' in v_low_power['reasons']

    # 3. FAILED on B < 0 (even if B−C > 0), stress <= 0, low coverage, or non-significant Holm p
    v_b_neg = evaluate_verdict(
        {**base_stats, 'bps': dict(B=dict(NORMAL=dict(mean=-0.5), STRESS=dict(mean=-1.5)))},
        plan, classification='HOLDOUT',
    )
    assert v_b_neg['code'] == 'FAILED' and 'B_NORMAL_NON_POSITIVE' in v_b_neg['reasons']
    v_low_cov = evaluate_verdict({**base_stats, 'coverage': 0.08}, plan, classification='HOLDOUT')
    assert v_low_cov['code'] == 'FAILED' and 'COVERAGE_BELOW_MIN' in v_low_cov['reasons']
    v_high_p = evaluate_verdict({**base_stats, 'holm': 0.08}, plan, classification='HOLDOUT')
    assert v_high_p['code'] == 'FAILED' and 'HOLM_P_NOT_SIGNIFICANT' in v_high_p['reasons']

    # 4. PASSED when HOLDOUT meets every frozen condition
    v_pass = evaluate_verdict(base_stats, plan, classification='HOLDOUT', power_sufficient=True)
    assert v_pass['code'] == 'PASSED' and v_pass['label'] == '通过' and v_pass['reasons'] == []


def test_momentum_and_static_session_filter_baselines():
    rows = [
        dict(group='B', direction=1, mom_sign=1, entry_ms=8*3600000, exit_ms=8*3600000+900_000,
             decision_seq=1, NORMAL=4.0, STRESS=2.0, ZERO=5.0),
        dict(group='C', direction=1, mom_sign=-1, entry_ms=8*3600000+1000, exit_ms=8*3600000+901_000,
             decision_seq=2, NORMAL=-2.0, STRESS=-3.0, ZERO=-1.0),
        dict(group='D', direction=-1, mom_sign=0, entry_ms=2*3600000, exit_ms=2*3600000+900_000,
             decision_seq=3, NORMAL=0.5, STRESS=-0.5, ZERO=1.0),
        dict(group='B', direction=1, mom_sign=None, entry_ms=2*3600000+1000, exit_ms=2*3600000+901_000,
             decision_seq=4, NORMAL=1.0, STRESS=0.0, ZERO=2.0),
    ]
    mf = momentum_filter_baseline(rows)
    assert mf['n_aligned'] == 1 and mf['n_opposed'] == 1 and mf['n_zero'] == 1 and mf['n_missing'] == 1
    assert mf['coverage'] == pytest.approx(0.25)
    assert mf['single_occupancy']['taken'] == 1

    sf = static_session_filter_baseline(rows, active_utc_hours=[7, 8, 9])
    assert sf['in_session']['n'] == 2 and sf['out_of_session']['n'] == 2
    assert sf['in_session']['delta_bc'] == pytest.approx(6.0)
    assert sf['in_session']['single_occupancy']['taken'] == 1


def test_power_estimation_null_and_alternative():
    # Construct 30 days of synthetic balanced B/C observations with small day-to-day noise
    rows = []
    for day in range(30):
        noise = (day % 5 - 2) * 0.15
        for k in range(3):
            rows.append(dict(day=day, group='B', NORMAL=1.0 + noise + k * 0.05))
            rows.append(dict(day=day, group='C', NORMAL=1.0 - noise - k * 0.05))
    report = estimate_power(
        {'XAUUSD': rows},
        delta_bp=3.0,
        horizon_days_list=(20, 40),
        all_days=list(range(30)),
        simulations=40,
        bootstrap_draws=80,
        alpha=0.05,
        target_power=0.80,
        seed=1729,
    )
    # Deterministic on identical seed
    again = estimate_power(
        {'XAUUSD': rows}, delta_bp=3.0, horizon_days_list=(20, 40),
        all_days=list(range(30)), simulations=40, bootstrap_draws=80,
        alpha=0.05, target_power=0.80, seed=1729,
    )
    assert report == again
    # Under H0 false-positive rate stays bounded; under H1 (delta=3.0 bp) power is high
    h40 = report['horizons'][1]
    assert h40['family_false_positive_rate'] <= 0.20
    assert h40['per_symbol']['XAUUSD']['power'] >= 0.85
    assert report['recommendation']['sufficient'] is True
    assert report['recommendation']['recommended_min_group'] >= 2
    assert report['recommendation']['recommended_min_blocks'] >= 2


def _write_synthetic_wide_bundle(root, classification='TRAIN', n_bars=12):
    root.mkdir(parents=True, exist_ok=True)
    base_ms = 1_767_571_200_000  # 2026-01-05T00:00:00Z
    features, labels = [], []
    prev_close = 2649.0
    for idx in range(n_bars):
        bar_close = base_ms + (idx + 1) * 300_000
        sig_ms = bar_close + 100
        close = 2650.0 + idx * 0.5
        rid = f'row-{idx:03d}'
        is_hvt = (idx % 2 == 0)
        h1_dir = 1 if idx % 4 != 2 else -1
        features.append(dict(
            row_id=rid, instrument_id='XAUUSD', timeframe='M5', feature_set='wide-v1',
            bar_open_ms=bar_close - 300_000, bar_close_ms=bar_close,
            signal_available_ms=sig_ms, max_input_available_ms=sig_ms,
            decision_seq=idx + 1, spread_pips=2.0, execution_halt=False, halt_reason='',
            warmup_ready=True, is_first_hvt_entry=is_hvt, alpha001_reason_code='',
            open=prev_close, high=close + 0.5, low=prev_close - 0.5, close=close,
            prev_m5_close=prev_close, tick_count=50, m5_atr=2.0,
            micro_align=50, intraday_align=40, macro_align=30, overall_align=40,
            micro_alpharsix='NORMAL_MOMENTUM', micro_direction=1, micro_atr_ratio=1.1,
            micro_vol_pct=0.5, micro_er=0.6, micro_pos=0.7,
            m5_alpharsix='HIGH_VOL_TREND' if is_hvt else 'NORMAL_MOMENTUM',
            m5_direction=1, m5_atr_ratio=1.5, m5_vol_pct=0.7, m5_er=0.7, m5_pos=0.85,
            m5_adx=32.0, m5_chop=40.0,
            m10_alpharsix='NORMAL_MOMENTUM', m10_direction=1, m10_age_ms=100,
            m15_alpharsix='NORMAL_MOMENTUM', m15_direction=1, m15_age_ms=100,
            m30_alpharsix='NORMAL_MOMENTUM', m30_direction=1, m30_age_ms=100,
            h1_alpharsix='HIGH_VOL_TREND', h1_direction=h1_dir, h1_close_ms=bar_close,
            h1_age_ms=100, h1_atr_ratio=1.2, h1_adx=28.0, h1_pos=0.8,
            h4_alpharsix='NORMAL_MOMENTUM', h4_direction=1, h4_age_ms=100,
            d1_alpharsix='NORMAL_MOMENTUM', d1_direction=1, d1_age_ms=100,
            ema9=close - 0.2, ema21=close - 0.5, ema55=close - 1.0, ema200=close - 2.0,
            ema_alignment='BULLISH', macd_line=0.4, macd_signal=0.2, macd_hist=0.2,
            rsi14=60.0, kdj_k=70.0, kdj_d=65.0, kdj_j=80.0,
            boll_upper=close + 3.0, boll_mid=close, boll_lower=close - 3.0,
            boll_width_pct=0.2, boll_squeeze=False, vwap=close + 0.4, volume_ratio=1.2,
            poc_price=close, vah_price=close + 1.0, val_price=close - 1.0,
            prev_nearest_support=close - 2.0, prev_nearest_resistance=close + 2.0,
            bar_delta=10.0, session_cvd=50.0, buy_ratio=0.6, volume_mode='TICK_PROXY',
            factor_mtf=1 * h1_dir, factor_rev=0.2,
        ))
        prev_close = close
        for d in (1, -1):
            net_bps = 4.0 * d * h1_dir
            labels.append(dict(
                row_id=rid, instrument_id='XAUUSD', horizon='M5x3', method='FIXED',
                direction=d, cost_version='linear-v1', account_ccy='USD',
                entry_ms=sig_ms + 250, exit_ms=bar_close + 900_000, label_available_ms=bar_close + 900_000,
                entry_px=close, exit_px=close + 0.5 * d, mid_return=0.0005 * h1_dir,
                forward_return=0.0005 * d * h1_dir, mfe_atr=0.5, mae_atr=-0.2,
                rollover_days=0, zero_bps=net_bps + 1.0, normal_bps=net_bps, stress_bps=net_bps - 1.0,
                status='OK', reason_code='',
            ))
    feat_path = root / 'base_features.jsonl'
    lbl_path = root / 'base_labels.jsonl'
    feat_path.write_text('\n'.join(json.dumps(r) for r in features) + '\n')
    lbl_path.write_text('\n'.join(json.dumps(r) for r in labels) + '\n')
    manifest = dict(
        schema=1, kind='WIDE_BASE_TABLES', plan_file='xauusd-pilot.yaml',
        universe_scope='SINGLE_INSTRUMENT_PILOT', classification=classification,
        plan=dict(symbols=['XAUUSD'], version='wide-v1', seed=1729, draws=200,
                  minimumBlocks=2, minimumGroup=2, minimumCoverage=0.1),
        session='NY_17_V2', trading_days=[base_ms // 86_400_000, base_ms // 86_400_000 + 1],
        horizons=['M5x3'], feature_rows=len(features), label_rows=len(labels),
        files={'base_features.jsonl': _sha256_bytes(feat_path.read_bytes()),
               'base_labels.jsonl': _sha256_bytes(lbl_path.read_bytes())},
    )
    (root / 'wide_manifest.json').write_text(json.dumps(manifest))
    return features


def test_wide_table_materialize_and_holdout_firewall(tmp_path):
    java_dir = tmp_path / 'wide_train'
    pq_dir = tmp_path / 'pq_train'
    _write_synthetic_wide_bundle(java_dir, classification='TRAIN')
    meta = materialize_wide_tables(java_dir, pq_dir)
    assert meta['feature_rows'] == 12 and meta['label_rows'] == 24
    assert (pq_dir / 'base_features.parquet').is_file()
    assert (pq_dir / 'base_labels.parquet').is_file()

    # Holdout / BLIND classification must be 100% blocked at both materialization & evaluation
    blind_dir = tmp_path / 'wide_blind'
    _write_synthetic_wide_bundle(blind_dir, classification='HOLDOUT')
    with pytest.raises(PermissionError, match='HOLDOUT_ACCESS_FORBIDDEN'):
        materialize_wide_tables(blind_dir, tmp_path / 'pq_blind')


def test_causal_perturbation_check_intercepts_future_leakage(tmp_path):
    features = _write_synthetic_wide_bundle(tmp_path / 'wide_causal', n_bars=12)

    # Strictly causal built-in plugins must pass
    assert causal_perturbation_check(plugin_mtf_01, features)['passed'] is True
    assert causal_perturbation_check(plugin_rev_01, features)['passed'] is True
    assert causal_perturbation_check(plugin_ema_trend_gate, features)['passed'] is True

    # 1. Next-row lookahead (shift(-1) equivalent) -> 100% intercepted
    def leaky_next_close(rows):
        return {rows[i]['row_id']: rows[i + 1]['close'] - rows[i]['close'] for i in range(len(rows) - 1)}

    chk1 = causal_perturbation_check(leaky_next_close, features)
    assert chk1['passed'] is False and chk1['reason'] == 'FUTURE_LEAKAGE_DETECTED'

    # 2. Full-table mean standardization -> 100% intercepted
    def leaky_full_mean(rows):
        mean_c = sum(r['close'] for r in rows) / len(rows)
        return {r['row_id']: r['close'] - mean_c for r in rows}

    chk2 = causal_perturbation_check(leaky_full_mean, features)
    assert chk2['passed'] is False and chk2['reason'] == 'FUTURE_LEAKAGE_DETECTED'

    # 3. Future-max normalization -> 100% intercepted
    def leaky_future_max(rows):
        max_h = max(r['high'] for r in rows)
        return {r['row_id']: r['close'] / max_h for r in rows}

    chk3 = causal_perturbation_check(leaky_future_max, features)
    assert chk3['passed'] is False and chk3['reason'] == 'FUTURE_LEAKAGE_DETECTED'


def test_static_safety_check_blocks_unsafe_code():
    assert static_safety_check('def f(rows):\n    return {r["row_id"]: r["close"] for r in rows}')['passed'] is True
    bad = static_safety_check('import os\ndef f(df):\n    open("/etc/passwd")\n    return df.shift(-1).bfill()')
    assert bad['passed'] is False
    assert 'FORBIDDEN_IMPORT:os' in bad['violations']
    assert 'FORBIDDEN_CALL:open' in bad['violations']
    assert 'FORBIDDEN_NEGATIVE_SHIFT' in bad['violations']
    assert 'FORBIDDEN_LOOKAHEAD_ATTR:bfill' in bad['violations']


def test_factor_harness_eval_and_append_only_trials_log(tmp_path):
    java_dir, pq_dir = tmp_path / 'wide_eval', tmp_path / 'pq_eval'
    _write_synthetic_wide_bundle(java_dir, classification='TRAIN', n_bars=12)
    materialize_wide_tables(java_dir, pq_dir)
    trials_log = tmp_path / 'experiments' / 'trials_log.jsonl'

    # Trial 1: EVENT plugin (mtf_01)
    r1 = evaluate_factor(pq_dir, plugin_mtf_01, 'mtf_01', mode='EVENT', horizon='M5x3', trials_log=trials_log)
    assert r1['causal_check_passed'] is True
    assert r1['results']['XAUUSD']['counts']['A'] == 6
    assert r1['elapsed_ms'] < 5000
    assert r1['trial_record']['trial_index'] == 1

    # Trial 2: CONTINUOUS plugin (rev_01) with correlation check against existing factor
    r2 = evaluate_factor(pq_dir, plugin_rev_01, 'rev_01', mode='CONTINUOUS', horizon='M5x3',
                         trials_log=trials_log,
                         existing_factor_scores={'dummy': {f'row-{i:03d}': float(i) for i in range(12)}})
    assert r2['causal_check_passed'] is True
    assert r2['results']['XAUUSD']['continuous']['return_basis'] == 'MID_PRICE_UNIFIED'
    assert r2['trial_record']['trial_index'] == 2

    # Trial 3: Leaking factor -> rejected BEFORE metrics and still appended to trials_log
    def leaky(rows):
        mean_c = sum(r['close'] for r in rows) / len(rows)
        return {r['row_id']: r['close'] - mean_c for r in rows}

    r3 = evaluate_factor(pq_dir, leaky, 'bad_leak', mode='CONTINUOUS', horizon='M5x3', trials_log=trials_log)
    assert r3['causal_check_passed'] is False
    assert r3['reject_reason'] == 'FUTURE_LEAKAGE_DETECTED'
    assert 'results' not in r3
    assert r3['trial_record']['trial_index'] == 3

    # Verify append-only ledger has all 3 records intact
    lines = [json.loads(line) for line in trials_log.read_text().splitlines() if line.strip()]
    assert len(lines) == 3
    assert [x['trial_index'] for x in lines] == [1, 2, 3]
    assert [x['causal_check_passed'] for x in lines] == [True, True, False]
