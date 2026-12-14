"""Usage: uv run --frozen python research.py INPUT NEW_REPORT_DIR"""
import hashlib
import json
import math
import mmap
import re
import struct
import sys
from contextlib import ExitStack, contextmanager
from decimal import Decimal as D, getcontext
from pathlib import Path

import pyarrow as pa
import pyarrow.parquet as pq
from statistics_alpha import analyze, walk_forward

getcontext().prec = 80
PRICE = D('1e-18')
SYMBOL_RE = re.compile(r'^[A-Z0-9._-]{2,24}$')
SUPPORTED_FEE_MODELS = {'PER_LOT', 'BPS_OF_NOTIONAL'}
MONEY = {'entry_px','exit_px','qty','multiplier','fx_rate','entry_fx','gross','slippage',
         'commission','taxes','financing','net','entry_notional','net_return'}


def require(ok, reason):
    if not ok:
        raise ValueError(reason)


def digest(file):
    with file.open('rb') as src:
        return hashlib.file_digest(src, 'sha256').hexdigest()


def unique(rows, *columns):
    out = {}
    for row in rows:
        key = tuple(row[k] for k in columns)
        require(key not in out, f'duplicate {key}')
        out[key] = row
    return out


def write(path, value):
    path.write_text(json.dumps(value, ensure_ascii=False, allow_nan=False, sort_keys=True, indent=2)+'\n')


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


def costs(spec, scenario, plan, direction, entry, exit_px, f0, f1):
    fee_model = plan.get('feeModel') or 'PER_LOT'
    require(fee_model in SUPPORTED_FEE_MODELS, f'unsupported feeModel: {fee_model}')
    qty, multiplier = D(str(plan['quantity'])), D(str(spec['contractSize']))
    units = qty*multiplier
    slip = {'NORMAL':spec['defaultSlippageNormalPips'], 'STRESS':spec['defaultSlippageStressPips'], 'ZERO':0}
    entry_nominal_raw = entry*units*f0
    gross = ((exit_px-entry)*direction*units*f1).quantize(PRICE)
    if fee_model == 'PER_LOT':
        commission = (D(str(spec['commissionPerLotUsd']))*qty).quantize(PRICE)
    else:
        fee_bps = D(str(plan.get('feeBps', 0)))
        require(fee_bps >= 0, 'invalid feeBps')
        commission = ((entry_nominal_raw + exit_px*units*f1)*fee_bps/D('10000')).quantize(PRICE)
    slippage = (units*D(str(slip[scenario]))*D(str(spec['pipSize']))*(f0+f1)).quantize(PRICE)
    net = (gross-slippage-commission).quantize(D('.01'))
    nominal = entry_nominal_raw.quantize(PRICE)
    return dict(entry_px=entry, exit_px=exit_px, qty=qty, multiplier=multiplier, fx_rate=f1,
                entry_fx=f0, gross=gross, commission=commission, slippage=slippage, net=net,
                taxes=D(0), financing=D(0), entry_notional=nominal, net_return=(net/nominal).quantize(PRICE))


def window(s, q, fx, spec, p, method, fx_spec=None):
    if s['reason_code']:
        return s['reason_code']
    start = s['signal_available_ms']+p['delayMs']
    end = s['bar_close_ms']+900000
    first = max(s['decision_seq'], q.find(start))
    if first == q.size or q.at(first)[0] > start+p['maxAgeMs'] or q.at(first)[0] >= end:
        return 'MISSING_ENTRY'
    direction = s['direction']
    t0, bid, ask = q.at(first)
    entry = ask if direction == 1 else bid
    prev, mfe, mae = t0, 0, 0
    for k in range(first, q.size):
        t, bid, ask = q.at(k)
        if t-prev > p['gapMs']:
            return 'GAP'
        if t > end+p['maxAgeMs']:
            return 'MISSING_EXIT'
        prev = t
        price = bid if direction == 1 else ask
        move = direction*(price-entry)/s['atr']
        mfe, mae = max(mfe, move), min(mae, move)
        if t >= end or (method == 'BARRIER' and abs(move) >= p['barrierAtr']):
            break
    else:
        return 'INCOMPLETE'
    account_ccy = p.get('accountCurrency') or 'USD'
    if spec['quoteCurrency'] == account_ccy:
        f0, f1 = D(1), D(1)
    else:
        if fx is None:
            return 'MISSING_FX'
        f0, f1 = (fx.fx(spec['quoteCurrency'], ts, p['maxAgeMs'], account_ccy, fx_spec) for ts in [t0, t])
        if None in (f0, f1):
            return 'MISSING_FX'
    return t0, t, entry, price, f0, f1, mfe, mae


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
    fee_model = p.get('feeModel') or 'PER_LOT'
    cost_version = 'linear-v1' if fee_model == 'PER_LOT' else 'linear-bps-v1'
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
        start, end, entry, price, f0, f1, mfe, mae = expected
        ret = (price-entry)/entry
        require(label['status']=='OK' and label['entry_ms']==start and label['exit_ms']==end
                and label['label_available_ms']==end, key)
        for field, v in [('forward_return',ret*direction), ('mfe_atr',mfe), ('mae_atr',mae)]:
            require(math.isclose(label[field],v,rel_tol=1e-10,abs_tol=1e-10), key+' '+field)
        bps = {}
        for scenario in ['NORMAL','STRESS','ZERO']:
            line = ledger.pop((key,'M5x3',method,scenario,cost_version))
            require(line['account_ccy']==account_ccy and line['status']=='OK', key)
            calc = costs(spec, scenario, p, direction, D(str(entry)), D(str(price)), f0, f1)
            for field, value in calc.items():
                require(D(line[field]) == value, f'{key} {method} {scenario} {field}')
            bps[scenario] = float(calc['net_return']*10000)
        if method == 'FIXED':
            result = dict(sample_id=key, group={1:'B',-1:'C',0:'D'}[s['factor_mtf']],
                          rev=s['factor_rev'], market_return=ret, entry_ms=start, exit_ms=end,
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
        elif key in ('forward_return','mfe_atr','mae_atr'):
            columns[key] = pa.array(values, type=pa.float64())
        else:
            columns[key] = pa.array(values)
    pq.write_table(pa.table(columns), path)


def run(root, dest):
    manifest = json.loads((root/'manifest.json').read_text())
    require(manifest['schema']==1 and manifest['classification'] in ['SYNTHETIC','TRAIN'], 'unauthorized split')
    p = manifest['plan']
    symbols = p['symbols']
    require(isinstance(symbols, list) and len(symbols) >= 1 and len(set(symbols)) == len(symbols)
            and all(isinstance(s, str) and SYMBOL_RE.match(s) for s in symbols), 'unexpected universe')
    expected_scope = 'SINGLE_INSTRUMENT_PILOT' if len(symbols) == 1 else 'MULTI_SYMBOL_FAMILY'
    universe_scope = manifest.get('universe_scope', expected_scope)
    require(universe_scope == expected_scope, 'unexpected universe_scope')
    account_ccy = p.get('accountCurrency') or 'USD'
    fee_model = p.get('feeModel') or 'PER_LOT'
    require(fee_model in SUPPORTED_FEE_MODELS, f'unsupported feeModel: {fee_model}')
    names = {'labels.json','ledger.json'} | {s+ext for s in symbols for ext in ['.bin','.features.json']}
    require(set(manifest['files'])==names, 'unexpected files')
    for file in names:
        require(not (root/file).is_symlink() and digest(root/file)==manifest['files'][file], file)
    fx_bindings = {}
    for symbol in symbols:
        fx_sym, fx_spec = resolve_fx_spec(manifest['specs'][symbol], p, manifest['specs'], account_ccy)
        if fx_sym is not None:
            require((root/(fx_sym+'.bin')).is_file(), f'MISSING_FX: missing quote file {fx_sym}.bin')
        fx_bindings[symbol] = (fx_sym, fx_spec)
    raw_labels, raw_ledger = (json.loads((root/file).read_text()) for file in ('labels.json','ledger.json'))
    labels = unique(raw_labels,'sample_id','horizon','method','label_version')
    ledger = unique(raw_ledger,'sample_id','horizon','method','scenario','cost_version')
    rows, excluded, features = {}, {}, []
    with ExitStack() as stack:
        fx_handles = {}
        for fx_sym, _ in fx_bindings.values():
            if fx_sym is not None and fx_sym not in fx_handles:
                fx_handles[fx_sym] = stack.enter_context(quotes(root/(fx_sym+'.bin')))
        for symbol in symbols:
            samples = json.loads((root/(symbol+'.features.json')).read_text())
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
    result, curves = analyze(rows,excluded,p)
    days = sorted({r['day'] for items in rows.values() for r in items})
    write(dest/'folds.json',walk_forward(rows,days))
    for name, data in [('features',features),('labels',raw_labels),('ledger',raw_ledger),
                       ('groups',sum(rows.values(),[])),('curves',curves)]:
        parquet(dest/(name+'.parquet'),data)
    summary = dict(experiment='ALPHA-001', classification=manifest['classification'],
                   universe_scope=universe_scope, symbols=symbols, account_ccy=account_ccy,
                   fee_model=fee_model, input_sha256=digest(root/'manifest.json'),
                   samples=len(features), ledger=len(raw_ledger), verified=True, results=result)
    write(dest/'summary.json',summary)
    lines = ['# ALPHA-001 开发区复核', '',
             f"来源 {summary['classification']} · 范围 {summary['universe_scope']}。证据不足，未执行独立盲测。",
             '常态滑点下按事件等权计算净收益，单位为基点。A 包含 B、C 和 D。', '',
             '|品种|A|同向 B|逆向 C|中性 D|B−C|排除原因|','|---|---:|---:|---:|---:|---:|---|']
    for symbol, v in result.items():
        counts = '|'.join(str(v['counts'][g]) for g in 'ABCD')
        delta = '缺样本' if v['delta_bc'] is None else f"{v['delta_bc']:.4f}"
        lines.append(f"|{symbol}|{counts}|{delta}|{v['excluded']}|")
    (dest/'report.md').write_text('\n'.join(lines)+'\n')
    for file in names:
        require(digest(root/file)==manifest['files'][file], 'input changed: '+file)
    write(dest/'checksums.json',{f.name:digest(f) for f in dest.iterdir()})


if __name__ == '__main__':
    root, dest = map(Path,sys.argv[1:])
    dest.mkdir()
    try:
        run(root,dest)
    except Exception as exc:
        write(dest/'failure.json',dict(status='输入无效',first_difference=str(exc)))
        raise
