import hashlib
import json
import pytest
from decimal import Decimal as D
from statistics_alpha import analyze, continuous, ranks, training, holm, walk_forward, momentum_baseline, session_baseline
from research import costs, unique, require, Quotes, resolve_fx_spec, run as run_research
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
