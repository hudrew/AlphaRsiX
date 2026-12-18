"""Exercise approved offline HTML fixtures, not terminal/account access."""
import csv
from datetime import datetime, timedelta, timezone

import pytest

from alpharsix_research.evaluation.freeze_ea_baseline import describe, freeze
from alpharsix_research.io_utils import read_json_utf8, sha256_file, write_json_utf8
from alpharsix_research.evaluation.mt5_tester_baseline import adapt
from alpharsix_research.factors.strategy_miner import materialize_micro_tables
from alpharsix_research.evaluation.sweep_validation import run
from tests.evaluation.test_sweep_validation import _case


def _html(start, stress=False, *, usd='USD', tag='Strategy Tester Report', volume='0.5', fee='-0.20'):
    tz = timezone(timedelta(hours=2))
    t = datetime.fromtimestamp((start+1_000) / 1000, tz).strftime('%Y.%m.%d %H:%M:%S')
    u = datetime.fromtimestamp((start+6_000) / 1000, tz).strftime('%Y.%m.%d %H:%M:%S')
    def row(cells):
        return '<tr>' + ''.join(f'<td>{value}</td>' for value in cells) + '</tr>'
    heading = row(['Time','Deal','Symbol','Type','Direction','Volume','Price','Order',
                   'Commission','Swap','Fee','Profit','Balance','Comment'])
    enter = row([t,'1','XAUUSD.s','buy','in','0.5','2000','1','-0.5','0',fee,'0','10000',''])
    close = row([u,'2','XAUUSD.s','sell','out',volume,'2001','2','-0.5','-0.4','-0.10',
                 '4' if stress else '8','10000',''])
    return '<html><table>' + row([tag]) + row(['Currency:', usd]) + row(['Deals']) + heading + enter + close + '</table></html>'


def _fixture(tmp, *, pinned_broker=None):
    java, plan, _ = _case(tmp)
    if pinned_broker is not None:
        source = java / 'micro_manifest.json'
        payload = read_json_utf8(source)
        write_json_utf8(source, dict(payload, execution_cost_evidence=dict(
            payload['execution_cost_evidence'], status='PINNED_SCOPE_MATCHED', broker_symbol=pinned_broker,
        )))
    table = tmp / 'parquet'
    materialize_micro_tables(java, table)
    spec = describe(table, plan)
    sources = tmp / 'tester'
    sources.mkdir()
    pairs = []
    for i, span in enumerate(spec['coverage']):
        n, s = sources / f'normal_{i}.html', sources / f'stress_{i}.html'
        n.write_text(_html(span[0]), encoding='utf-16')
        s.write_text(_html(span[0], True), encoding='utf-8')
        pairs.append(dict(window=span, offset_minutes=120,
                          normal_file=n.name, stress_file=s.name,
                          normal_sha256=sha256_file(n), stress_sha256=sha256_file(s)))
    m = tmp / 'tester.json'
    write_json_utf8(m, dict(spec, schema=1, kind='OFFLINE_TESTER_HTML_PAIRS',
                           account_currency='USD', contract_units_per_lot='100',
                           broker_symbol='XAUUSD.s', ea_sha256='1'*64, settings_sha256='2'*64, pairs=pairs))
    return table, plan, sources, m


def test_html_to_normalized_then_frozen_and_swept(tmp_path):
    table, plan, sources, m = _fixture(tmp_path)
    out = tmp_path / 'normalized'
    src_pin = adapt(table, plan, m, sha256_file(m), sources, out)
    deals = out / 'normalized_deals.csv'
    rows = list(csv.DictReader(deals.read_text().splitlines()))
    first = rows[0]
    assert len(rows) == 2
    assert int(first['entry_ms']) == read_json_utf8(m)['coverage'][0][0] + 1000
    assert float(first['entry_notional_usd']) == 100000
    assert float(first['normal_net_usd']) == 6.3
    assert float(first['stress_net_usd']) == 2.3
    frozen = tmp_path / 'frozen.json'
    digest = freeze(table, plan, out / 'normalized_replay.json', src_pin, deals, frozen)
    report = run(table, plan, tmp_path / 'compare', frozen, digest)
    assert report['existing_ea_oos']['stress_bps']['mean_bps'] == 0.23
    assert report['status'] == 'INSUFFICIENT_EVIDENCE'


def test_pinned_cost_broker_scope_must_match_report_contract(tmp_path):
    table, plan, sources, m = _fixture(tmp_path, pinned_broker='XAUUSD.Other')
    assert describe(table, plan)['broker_symbol'] == 'XAUUSD.Other'
    with pytest.raises(ValueError, match='same data, costs and development windows'):
        adapt(table, plan, m, sha256_file(m), sources, tmp_path / 'never')


@pytest.mark.parametrize(('variant', 'pattern'), [('partial','partial close'), ('not_usd','explicitly declare USD'),
                         ('account','not a trading account report'), ('tamper','SHA-256 mismatch')])
def test_ambiguous_or_out_of_scope_reports_are_rejected_before_output(tmp_path, variant, pattern):
    table, plan, sources, m = _fixture(tmp_path)
    doc = read_json_utf8(m)
    start = doc['coverage'][0][0]
    p = sources / doc['pairs'][0]['stress_file']
    options = {'partial': dict(volume='0.25'), 'not_usd': dict(usd='USDx'),
               'account': dict(tag='Account History Report'), 'tamper': {}}
    p.write_text(_html(start, stress=(variant != 'tamper'), **options[variant]), encoding='utf-8')
    if variant != 'tamper':
        doc['pairs'][0]['stress_sha256'] = sha256_file(p)
        write_json_utf8(m, doc)
    target = tmp_path / 'never'
    with pytest.raises(ValueError, match=pattern):
        adapt(table, plan, m, sha256_file(m), sources, target)
    assert not target.exists()




def test_legacy_english_format_with_grouped_amounts_and_reconciled_footer():
    from alpharsix_research.evaluation.mt5_tester_baseline import _trades

    start = 1_736_150_400_000
    raw = (
        '<table><tr><td>Strategy Tester Report</td></tr><tr><td>Currency:</td><td>USD</td></tr>'
        '<tr>' + ''.join(f'<td>{name}</td>' for name in (
            'Time','Trade','Symbol','Type','Direction','Volume','Price','Order',
            'Commission','Swap','Profit Column','Balance','Comment')) + '</tr>'
        '<tr><td>2025.01.06 10:00:01</td><td>1</td><td></td><td>balance</td><td></td><td></td><td></td>'
        '<td></td><td>0</td><td>0</td><td>1 000.00</td><td>1 000.00</td><td></td></tr>'
        '<tr><td>2025.01.06 10:00:02</td><td>2</td><td>XAUUSD.s</td><td>buy</td><td>in</td><td>0.5</td>'
        '<td>2&nbsp;000.00</td><td>2</td><td>-0.50</td><td>0.00</td><td>0.00</td><td>999.50</td><td></td></tr>'
        '<tr><td>2025.01.06 10:00:06</td><td>3</td><td>XAUUSD.s</td><td>sell</td><td>out</td><td>0.5</td>'
        '<td>2 001.00</td><td>3</td><td>-0.50</td><td>-0.40</td><td>8.00</td><td>1 006.60</td><td></td></tr>'
        '<tr><td colspan="8"></td><td>-1.00</td><td>-0.40</td><td>8.00</td><td>1 006.60</td><td></td></tr></table>'
    )
    closed = _trades(raw.encode(), 'XAUUSD.s', 120, [start - 86_400_000, start + 86_400_000])
    assert len(closed) == 1
    assert float(closed[0].entry_price) == 2000
    assert float(closed[0].net) == 6.6
    invalid = raw.replace('<td>-1.00</td>', '<td>-2.00</td>')
    with pytest.raises(ValueError, match='totals do not reconcile'):
        _trades(invalid.encode(), 'XAUUSD.s', 120, [start - 86_400_000, start + 86_400_000])
