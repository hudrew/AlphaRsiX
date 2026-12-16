"""Usage: uv run --frozen python research.py INPUT NEW_REPORT_DIR"""
import datetime as dt
import hashlib
import json
import math
import mmap
import struct
import sys
from contextlib import ExitStack, contextmanager
from decimal import Decimal as D, localcontext
from pathlib import Path

import pyarrow as pa
import pyarrow.parquet as pq
from io_utils import read_json_utf8, sha256_file as digest, write_json_utf8 as write
from statistics_alpha import analyze, walk_forward
from replay_inputs import InputContractError, read_manifest, replay_file_names, verify_replay_files

DECIMAL_PREC = 80
PRICE = D('1e-18')
M5_MS = 300_000
SUPPORTED_FEE_MODELS = {'PER_LOT', 'BPS_OF_NOTIONAL'}
WEEKDAY_NAMES = ('MONDAY', 'TUESDAY', 'WEDNESDAY', 'THURSDAY', 'FRIDAY', 'SATURDAY', 'SUNDAY')
MONEY = {'entry_px','exit_px','qty','multiplier','fx_rate','entry_fx','gross','slippage',
         'commission','taxes','financing','net','entry_notional','net_return'}


def require(ok, reason):
    if not ok:
        raise ValueError(reason)


def unique(rows, *columns):
    out = {}
    for row in rows:
        key = tuple(row[k] for k in columns)
        require(key not in out, f'duplicate {key}')
        out[key] = row
    return out


def _nth_sunday(year, month, n):
    first = dt.date(year, month, 1)
    offset = (6 - first.weekday()) % 7
    return first + dt.timedelta(days=offset + 7 * (n - 1))


def _is_ny_dst_at_17(local_date):
    """Exact America/New_York DST check at 17:00 local time (2007+ US rules, zero tzdata dependency)."""
    dst_start = _nth_sunday(local_date.year, 3, 2)  # 2nd Sunday in March (DST starts 02:00)
    dst_end = _nth_sunday(local_date.year, 11, 1)   # 1st Sunday in November (DST ends 02:00)
    return dst_start <= local_date < dst_end


def _session_rollover_utc_ms(local_date, calendar):
    if calendar == 'NY_17_V2':
        utc_hour = 21 if _is_ny_dst_at_17(local_date) else 22
    elif calendar == 'UTC_22_V2':
        utc_hour = 22
    elif calendar in ('UTC_00', 'UTC_00_V2'):
        utc_hour = 0
    else:
        raise ValueError(f'Unsupported calendar: {calendar}')
    return int(dt.datetime(local_date.year, local_date.month, local_date.day,
                           utc_hour, 0, tzinfo=dt.timezone.utc).timestamp() * 1000)


def count_rollover_days(entry_ms, exit_ms, calendar='NY_17_V2', triple_day=None):
    """Count session rollover days crossed in (entry_ms, exit_ms], matching Java MarketRuleRegistry."""
    if exit_ms <= entry_ms:
        return 0
    triple = triple_day.strip().upper() if triple_day else None
    base_date = dt.datetime.fromtimestamp(entry_ms / 1000, tz=dt.timezone.utc).date()
    open_date = base_date
    while _session_rollover_utc_ms(open_date, calendar) > entry_ms:
        open_date -= dt.timedelta(days=1)
    while _session_rollover_utc_ms(open_date + dt.timedelta(days=1), calendar) <= entry_ms:
        open_date += dt.timedelta(days=1)
    next_date = open_date + dt.timedelta(days=1)
    days = 0
    while _session_rollover_utc_ms(next_date, calendar) <= exit_ms:
        days += 3 if (triple is not None and WEEKDAY_NAMES[next_date.weekday()] == triple) else 1
        next_date += dt.timedelta(days=1)
    return days


def is_closed_at(ts, closures):
    for c in closures or ():
        if c['startMs'] <= ts < c['endMs']:
            return True
    return False


def overlaps_closure(start_ms, end_ms, closures):
    for c in closures or ():
        if start_ms < c['endMs'] and end_ms > c['startMs']:
            return True
    return False


def has_explicit_taxes_or_financing(plan):
    tax_bps = D(str(plan.get('taxBps') or 0))
    fin_l = plan.get('financingLongPerLotPerDayUsd')
    fin_s = plan.get('financingShortPerLotPerDayUsd')
    return (
        tax_bps != 0
        or (fin_l is not None and D(str(fin_l)) != 0)
        or (fin_s is not None and D(str(fin_s)) != 0)
    )


def cost_version_for_plan(plan):
    fee_model = plan.get('feeModel') or 'PER_LOT'
    explicit_v2 = has_explicit_taxes_or_financing(plan)
    if fee_model == 'PER_LOT':
        return 'linear-v2' if explicit_v2 else 'linear-v1'
    return 'linear-bps-v2' if explicit_v2 else 'linear-bps-v1'


class Quotes:
    def __init__(self, data):
        self.data = data
        self.size = len(data)//24
        require(len(data)%24 == 0, 'truncated quote file')

    def at(self, k):
        return struct.unpack_from('>qdd', self.data, k*24)

    def find(self, ms):
        lo, hi = 0, self.size
        while lo < hi:
            m = (lo+hi)//2
            if self.at(m)[0] >= ms:
                hi = m
            else:
                lo = m+1
        return lo

    def has_quote_in_interval(self, start_inclusive, end_exclusive):
        idx = self.find(start_inclusive)
        return idx < self.size and self.at(idx)[0] < end_exclusive

    def last_mid_in_interval(self, start_inclusive, end_exclusive):
        idx = self.find(end_exclusive) - 1
        if idx < 0:
            return None
        ts, bid, ask = self.at(idx)
        if ts < start_inclusive:
            return None
        return (bid + ask) / 2.0

    def fx(self, ccy, ms, age, account_ccy='USD', fx_spec=None):
        if ccy == account_ccy:
            return D(1)
        k = self.find(ms+1)-1
        if k < 0:
            return None
        ts, bid, ask = self.at(k)
        if ms-ts > age:
            return None
        mid = D(str((bid+ask)/2))
        if mid <= 0:
            return None
        with localcontext() as ctx:
            ctx.prec = DECIMAL_PREC
            if fx_spec is not None and fx_spec.get('baseCurrency') == ccy and fx_spec.get('quoteCurrency') == account_ccy:
                return mid.quantize(PRICE)
            return (D(1)/mid).quantize(PRICE)


@contextmanager
def quotes(file):
    with file.open('rb') as f, mmap.mmap(f.fileno(), 0, access=mmap.ACCESS_READ) as data:
        yield Quotes(data)


def resolve_fx_spec(spec, plan, specs, account_ccy):
    quote_ccy = spec['quoteCurrency']
    if quote_ccy == account_ccy:
        return None, None
    fx_pairs = plan.get('fxPairs') or {}
    fx_sym = fx_pairs.get(quote_ccy) or plan.get('fxSymbol')
    require(bool(fx_sym), f"MISSING_FX: no FX pair configured for {spec['symbol']} ({quote_ccy}->{account_ccy})")
    require(fx_sym in specs, f"MISSING_FX: missing FX spec {fx_sym} for {quote_ccy}->{account_ccy}")
    fx_spec = specs[fx_sym]
    valid_pair = (
        (fx_spec.get('baseCurrency') == account_ccy and fx_spec.get('quoteCurrency') == quote_ccy)
        or (fx_spec.get('baseCurrency') == quote_ccy and fx_spec.get('quoteCurrency') == account_ccy)
    )
    require(valid_pair, f"MISSING_FX: invalid FX pair {fx_sym} for {quote_ccy}->{account_ccy}")
    return fx_sym, fx_spec


def costs(spec, scenario, plan, direction, entry, exit_px, f0, f1, rollover_days=0):
    with localcontext() as ctx:
        ctx.prec = DECIMAL_PREC
        return _costs_impl(spec, scenario, plan, direction, entry, exit_px, f0, f1, rollover_days=rollover_days)


def _costs_impl(spec, scenario, plan, direction, entry, exit_px, f0, f1, rollover_days=0):
    fee_model = plan.get('feeModel') or 'PER_LOT'
    require(fee_model in SUPPORTED_FEE_MODELS, f'unsupported feeModel: {fee_model}')
    qty, multiplier = D(str(plan['quantity'])), D(str(spec['contractSize']))
    units = qty*multiplier
    slip = {'NORMAL':spec['defaultSlippageNormalPips'], 'STRESS':spec['defaultSlippageStressPips'], 'ZERO':0}
    entry_nominal_raw = entry*units*f0
    exit_nominal_raw = exit_px*units*f1
    gross = ((exit_px-entry)*direction*units*f1).quantize(PRICE)
    if fee_model == 'PER_LOT':
        commission = (D(str(spec['commissionPerLotUsd']))*qty).quantize(PRICE)
    else:
        fee_bps = D(str(plan.get('feeBps', 0)))
        require(fee_bps >= 0, 'invalid feeBps')
        commission = ((entry_nominal_raw + exit_nominal_raw)*fee_bps/D('10000')).quantize(PRICE)
    tax_bps = D(str(plan.get('taxBps') or 0))
    require(tax_bps >= 0, 'invalid taxBps')
    taxes = D(0) if tax_bps == 0 else ((entry_nominal_raw + exit_nominal_raw)*tax_bps/D('10000')).quantize(PRICE)
    fin_key = 'financingLongPerLotPerDayUsd' if direction > 0 else 'financingShortPerLotPerDayUsd'
    fin_rate_raw = plan.get(fin_key)
    fin_rate = D(str(fin_rate_raw)) if fin_rate_raw is not None else D(0)
    financing = D(0) if (rollover_days == 0 or fin_rate == 0) else (qty*fin_rate*D(rollover_days)).quantize(PRICE)
    slippage = (units*D(str(slip[scenario]))*D(str(spec['pipSize']))*(f0+f1)).quantize(PRICE)
    net = (gross-slippage-commission-taxes-financing).quantize(D('.01'))
    nominal = entry_nominal_raw.quantize(PRICE)
    return dict(entry_px=entry, exit_px=exit_px, qty=qty, multiplier=multiplier, fx_rate=f1,
                entry_fx=f0, gross=gross, commission=commission, slippage=slippage, net=net,
                taxes=taxes, financing=financing, entry_notional=nominal, net_return=(net/nominal).quantize(PRICE))


def window(s, q, fx, spec, p, method, fx_spec=None):
    if s['reason_code']:
        return s['reason_code']
    start = s['signal_available_ms']+p['delayMs']
    end = s['bar_close_ms']+3*M5_MS
    closures = p.get('marketClosures') or []
    if method == 'FIXED' and overlaps_closure(s['bar_close_ms'], end, closures):
        return 'MARKET_CLOSED'
    first = max(s['decision_seq'], q.find(start))
    if first == q.size or q.at(first)[0] > start+p['maxAgeMs'] or q.at(first)[0] >= end:
        return 'MISSING_ENTRY'
    direction = s['direction']
    t0, bid0, ask0 = q.at(first)
    if is_closed_at(t0, closures):
        return 'MARKET_CLOSED'
    entry = ask0 if direction == 1 else bid0
    entry_mid = (bid0 + ask0) / 2.0
    prev, mfe, mae = t0, 0, 0
    for k in range(first, q.size):
        t, bid, ask = q.at(k)
        if t-prev > p['gapMs']:
            return 'GAP'
        if t > end+p['maxAgeMs']:
            return 'MISSING_EXIT'
        prev = t
        price = bid if direction == 1 else ask
        exit_mid = (bid + ask) / 2.0
        move = direction*(price-entry)/s['atr']
        mfe, mae = max(mfe, move), min(mae, move)
        if t >= end or (method == 'BARRIER' and abs(move) >= p['barrierAtr']):
            break
    else:
        return 'INCOMPLETE'
    if is_closed_at(t, closures) or overlaps_closure(s['bar_close_ms'], t, closures):
        return 'MARKET_CLOSED'
    required_bars = 3 if method == 'FIXED' else min(3, max(1, ((t - s['bar_close_ms']) // M5_MS) + 1))
    for b_idx in range(required_bars):
        bar_start = s['bar_close_ms'] + b_idx * M5_MS
        if not q.has_quote_in_interval(bar_start, bar_start + M5_MS):
            return 'MISSING_M5_BAR'
    account_ccy = p.get('accountCurrency') or 'USD'
    if spec['quoteCurrency'] == account_ccy:
        f0, f1 = D(1), D(1)
    else:
        if fx is None:
            return 'MISSING_FX'
        f0, f1 = (fx.fx(spec['quoteCurrency'], ts, p['maxAgeMs'], account_ccy, fx_spec) for ts in [t0, t])
        if None in (f0, f1):
            return 'MISSING_FX'
    calendar = p.get('calendar') or 'NY_17_V2'
    rollover_days = count_rollover_days(t0, t, calendar, p.get('financingTripleDay'))
    fin_key = 'financingLongPerLotPerDayUsd' if direction > 0 else 'financingShortPerLotPerDayUsd'
    if rollover_days > 0 and p.get(fin_key) is None and p.get('requireExplicitFinancingOnRollover'):
        return 'MISSING_FINANCING'
    return t0, t, entry, price, f0, f1, mfe, mae, rollover_days, entry_mid, exit_mid


def verify_identity(s, manifest, symbol):
    proof = manifest['sources'][symbol+'_proof']
    source = 'SYNTHETIC_DEMO' if manifest['classification']=='SYNTHETIC' else proof['venue']+'/'+proof['source']
    require(proof['specSha256']==manifest['config']['instruments.yaml'], 'wrong specification')
    identity = '|'.join([proof['rawSha256'], proof['specSha256'], source, symbol, 'M5',
                         manifest['plan']['version'], str(s['signal_available_ms']), str(s['decision_seq'])])
    require(s['sample_id']==hashlib.sha256(identity.encode()).hexdigest(), 'unexpected sample identity')
    require(s['alpharsix']=='HIGH_VOL_TREND' and s['timeframe']=='M5'
            and s['feature_set']==manifest['plan']['version'], 'unexpected sample definition')


def check(s, q, fx, spec, p, labels, ledger, fx_spec=None):
    key = s['sample_id']
    available = s['signal_available_ms']
    direction = s['direction']
    account_ccy = p.get('accountCurrency') or 'USD'
    cost_version = cost_version_for_plan(p)
    require(s['max_input_available_ms'] <= available and s['h1_close_ms'] <= available
            and s['bar_close_ms'] <= available and q.at(s['decision_seq']-1)[0] == available
            and direction in (-1,0,1) and s['h1_direction'] in (-1,0,1), key)
    require(s['factor_mtf'] == direction*s['h1_direction'] and math.isclose(
        s['factor_rev'], (s['vwap']-s['close'])/s['atr'], abs_tol=1e-10, rel_tol=1e-10), key)
    if not s['reason_code']:
        require(direction and s['warmup_ready'] and not s['execution_halt']
                and 0 <= available-s['h1_close_ms'] < 3600000 and available-s['bar_close_ms'] <= p['maxAgeMs'], key)
    result = None
    for method in ['FIXED','BARRIER']:
        label = labels.pop((key,'M5x3',method,'v1'))
        expected = window(s, q, fx, spec, p, method, fx_spec=fx_spec)
        if isinstance(expected,str):
            require(label['status']=='EXCLUDED' and label['reason_code']==expected, key)
            if method == 'FIXED':
                result = expected
            continue
        start, end, entry, price, f0, f1, mfe, mae, rollover_days, entry_mid, exit_mid = expected
        ret = (price-entry)/entry
        mid_ret = (exit_mid-entry_mid)/entry_mid
        require(label['status']=='OK' and label['entry_ms']==start and label['exit_ms']==end
                and label['label_available_ms']==end, key)
        for field, v in [('forward_return',ret*direction), ('mfe_atr',mfe), ('mae_atr',mae)]:
            require(math.isclose(label[field],v,rel_tol=1e-10,abs_tol=1e-10), key+' '+field)
        bps = {}
        for scenario in ['NORMAL','STRESS','ZERO']:
            line = ledger.pop((key,'M5x3',method,scenario,cost_version))
            require(line['account_ccy']==account_ccy and line['status']=='OK', key)
            calc = costs(spec, scenario, p, direction, D(str(entry)), D(str(price)), f0, f1,
                         rollover_days=rollover_days)
            for field, value in calc.items():
                require(D(line[field]) == value, f'{key} {method} {scenario} {field}')
            bps[scenario] = float(calc['net_return']*10000)
        if method == 'FIXED':
            prev_m5_close = q.last_mid_in_interval(s['bar_close_ms'] - 2*M5_MS, s['bar_close_ms'] - M5_MS)
            if prev_m5_close is None:
                mom_sign = None
            else:
                diff = s['close'] - prev_m5_close
                mom_sign = 1 if diff > 0 else (-1 if diff < 0 else 0)
            result = dict(sample_id=key, group={1:'B',-1:'C',0:'D'}[s['factor_mtf']],
                          direction=direction, decision_seq=s['decision_seq'],
                          mom_sign=mom_sign, rev=s['factor_rev'],
                          mid_return=mid_ret, market_return=ret,
                          entry_ms=start, exit_ms=end,
                          label_available_ms=end, day=available//86400000, **bps)
    return result


def parquet(path, rows):
    if not rows:
        return
    columns = {}
    for key in rows[0]:
        values = [r[key] for r in rows]
        if key in MONEY:
            columns[key] = pa.array([D(v) for v in values], type=pa.decimal128(38,18))
        elif key.endswith('_ms') or key == 'decision_seq':
            columns[key] = pa.array(values, type=pa.int64())
        elif key in ('forward_return','mfe_atr','mae_atr','mid_return','market_return'):
            columns[key] = pa.array(values, type=pa.float64())
        else:
            columns[key] = pa.array(values)
    pq.write_table(pa.table(columns), path)


def prepare_input(root, *, expected_sha256=None):
    source = read_manifest(root, expected_sha256=expected_sha256)
    manifest = source.document
    symbols, names = replay_file_names(manifest)
    plan = manifest['plan']
    account_ccy = plan.get('accountCurrency') or 'USD'
    fee_model = plan.get('feeModel') or 'PER_LOT'
    if not isinstance(fee_model, str) or fee_model not in SUPPORTED_FEE_MODELS:
        raise InputContractError('UNSUPPORTED_FEE_MODEL')
    specs = manifest.get('specs')
    if not isinstance(specs, dict) or any(not isinstance(specs.get(symbol), dict) for symbol in symbols):
        raise InputContractError('MISSING_INSTRUMENT_SPEC')
    fx_bindings = {}
    for symbol in symbols:
        try:
            fx_sym, fx_spec = resolve_fx_spec(specs[symbol], plan, specs, account_ccy)
        except (KeyError, AttributeError, TypeError, ValueError) as exc:
            raise InputContractError('MISSING_FX' if 'MISSING_FX' in str(exc) else 'INVALID_INSTRUMENT_SPEC') from exc
        if fx_sym is not None and fx_sym + '.bin' not in names:
            raise InputContractError('MISSING_FX')
        fx_bindings[symbol] = (fx_sym, fx_spec)
    verify_replay_files(root, source, names)
    return source, symbols, names, account_ccy, fee_model, fx_bindings


def run(root, dest):
    source, symbols, names, account_ccy, fee_model, fx_bindings = prepare_input(root)
    input_manifest = root / 'manifest.json'
    manifest, manifest_bytes, manifest_sha = source.document, source.raw, source.sha256
    p = manifest['plan']
    expected_scope = 'SINGLE_INSTRUMENT_PILOT' if len(symbols) == 1 else 'MULTI_SYMBOL_FAMILY'
    universe_scope = manifest.get('universe_scope', expected_scope)
    raw_labels, raw_ledger = (read_json_utf8(root/file) for file in ('labels.json','ledger.json'))
    labels = unique(raw_labels,'sample_id','horizon','method','label_version')
    ledger = unique(raw_ledger,'sample_id','horizon','method','scenario','cost_version')
    rows, excluded, features = {}, {}, []
    with ExitStack() as stack:
        fx_handles = {}
        for fx_sym, _ in fx_bindings.values():
            if fx_sym is not None and fx_sym not in fx_handles:
                fx_handles[fx_sym] = stack.enter_context(quotes(root/(fx_sym+'.bin')))
        for symbol in symbols:
            samples = read_json_utf8(root/(symbol+'.features.json'))
            rows[symbol], excluded[symbol] = [], []
            last = 0
            fx_sym, fx_spec = fx_bindings[symbol]
            fx = fx_handles.get(fx_sym) if fx_sym is not None else None
            with quotes(root/(symbol+'.bin')) as q:
                for s in samples:
                    require(s['instrument_id']==symbol and last < s['decision_seq'] <= q.size, symbol)
                    last = s['decision_seq']
                    verify_identity(s,manifest,symbol)
                    row = check(s,q,fx,manifest['specs'][symbol],p,labels,ledger,fx_spec=fx_spec)
                    if isinstance(row,str):
                        excluded[symbol].append(row)
                    else:
                        rows[symbol].append(row)
            features.extend(samples)
    unique(features,'sample_id')
    require(not labels and not ledger,'orphan labels or costs')
    all_days = manifest.get('trading_days')
    result, curves = analyze(rows, excluded, p, all_days=all_days, classification=manifest['classification'])
    event_days = sorted({r['day'] for items in rows.values() for r in items})
    days = sorted(set(all_days) | set(event_days)) if all_days else event_days
    write(dest/'folds.json',walk_forward(rows,days))
    for name, data in [('features',features),('labels',raw_labels),('ledger',raw_ledger),
                       ('groups',sum(rows.values(),[])),('curves',curves)]:
        parquet(dest/(name+'.parquet'),data)
    summary = dict(experiment='ALPHA-001', classification=manifest['classification'],
                   universe_scope=universe_scope, symbols=symbols, account_ccy=account_ccy,
                   fee_model=fee_model, cost_version=cost_version_for_plan(p),
                   calendar_days=len(days), input_sha256=manifest_sha,
                   samples=len(features), ledger=len(raw_ledger), verified=True, results=result)
    write(dest/'summary.json',summary)
    lines = ['# ALPHA-001 开发区复核', '',
             f"来源 {summary['classification']} · 范围 {summary['universe_scope']} · 成本口径 {summary['cost_version']} · 交易日 {len(days)}。证据不足，未执行独立盲测。",
             '常态滑点下按事件等权计算净收益，单位为基点。A 包含 B、C 和 D；REV-01 采用统一中间价前瞻收益（MID_PRICE_UNIFIED）。', '',
             '|品种|A|同向 B|逆向 C|中性 D|B−C|动量基线覆盖|静态时段覆盖|结论|排除原因|',
             '|---|---:|---:|---:|---:|---:|---:|---:|---|---|']
    for symbol, v in result.items():
        counts = '|'.join(str(v['counts'][g]) for g in 'ABCD')
        delta = '缺样本' if v['delta_bc'] is None else f"{v['delta_bc']:.4f}"
        mom_cov = v['baselines']['momentum']['coverage']
        sess_cov = v['baselines']['static_session']['in_session']['coverage']
        mom_str = '-' if mom_cov is None else f"{mom_cov*100:.1f}%"
        sess_str = '-' if sess_cov is None else f"{sess_cov*100:.1f}%"
        lines.append(f"|{symbol}|{counts}|{delta}|{mom_str}|{sess_str}|{v['conclusion']}|{v['excluded']}|")
    (dest/'report.md').write_text('\n'.join(lines)+'\n', encoding='utf-8')
    for file in names:
        require(digest(root/file)==manifest['files'][file], 'input changed: '+file)
    require(not input_manifest.is_symlink() and digest(input_manifest) == manifest_sha, 'input manifest changed')
    (dest / 'manifest.json').write_bytes(manifest_bytes)
    write(dest/'checksums.json',{f.name:digest(f) for f in dest.iterdir()})


if __name__ == '__main__':
    root, dest = map(Path,sys.argv[1:])
    dest.mkdir()
    try:
        run(root,dest)
    except Exception as exc:
        write(dest/'failure.json',dict(status='输入无效',first_difference=str(exc)))
        raise
