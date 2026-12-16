"""Synthetic end-to-end tests for the EA comparison input."""
import json

import pytest

from freeze_ea_baseline import describe, freeze, main
from io_utils import read_json_utf8, sha256_file, write_json_utf8
from strategy_miner import materialize_micro_tables
from sweep_validation import run
from test_sweep_validation import _case

HEADER = 'entry_ms,exit_ms,entry_notional_usd,normal_net_usd,stress_net_usd\n'


def _inputs(tmp_path):
    java, fold_plan, folds = _case(tmp_path)
    table = tmp_path / 'table'
    materialize_micro_tables(java, table)
    claims = describe(table, fold_plan)
    start = folds[0]['test_start_ms']
    csv = tmp_path / 'closed.csv'
    csv.write_text(HEADER + f'{start},{start+1000},10000,5,-2\n', encoding='utf-8')
    source = tmp_path / 'replay.json'
    write_json_utf8(source, dict(claims, schema=1, source_kind='OFFLINE_TESTER_NORMALIZED',
                                ea_sha256='1'*64, settings_sha256='2'*64,
                                source_report_sha256='3'*64, deals_csv_sha256=sha256_file(csv)))
    result = tmp_path / 'baseline.json'
    return table, fold_plan, folds, csv, source, result


def test_freeze_existing_ea_baseline_and_replay_does_not_claim_independent_proof(tmp_path, capsys):
    table, plan, folds, csv, source, out = _inputs(tmp_path)
    assert main(['describe', str(table), str(plan)]) == 0
    description = json.loads(capsys.readouterr().out)
    assert description['coverage'] == [[f['test_start_ms'], f['test_end_ms']] for f in folds]
    assert main(['freeze', str(table), str(plan), str(source), sha256_file(source), str(csv), str(out)]) == 0
    assert capsys.readouterr().out.strip() == sha256_file(out)
    packed = read_json_utf8(out)
    assert packed['trades'][0]['normal_bps'] == 5
    assert packed['trades'][0]['stress_bps'] == -2
    assert packed['provenance']['status'] == 'OPERATOR_DECLARED_OFFLINE_NOT_INDEPENDENTLY_VERIFIED'
    report = run(table, plan, tmp_path / 'comparison', out, sha256_file(out))
    assert report['existing_ea_oos']['stress_bps']['mean_bps'] == -2
    assert report['status'] == 'INSUFFICIENT_EVIDENCE'
    with pytest.raises(FileExistsError):
        freeze(table, plan, source, sha256_file(source), csv, out)


def test_rejects_csv_tamper_and_replay_manifest_mismatch(tmp_path):
    table, plan, _, csv, source, out = _inputs(tmp_path)
    with pytest.raises(ValueError, match='manifest SHA-256'):
        freeze(table, plan, source, 'f'*64, csv, out)
    csv.write_text(HEADER, encoding='utf-8')
    with pytest.raises(ValueError, match='CSV SHA-256'):
        freeze(table, plan, source, sha256_file(source), csv, out)
    m = read_json_utf8(source)
    for field in ('dataset_sha256', 'cost_evidence_sha256', 'classification', 'coverage'):
        write_json_utf8(source, dict(m, **{field: 'wrong'}))
        with pytest.raises(ValueError, match='Replay claim'):
            freeze(table, plan, source, sha256_file(source), csv, out)
    assert not out.exists()


@pytest.mark.parametrize('scenario', ['overlap', 'out-of-window', 'stress', 'zero-notional'])
def test_invalid_trade_never_produces_a_baseline(tmp_path, scenario):
    table, plan, folds, csv, source, out = _inputs(tmp_path)
    start = folds[0]['test_start_ms']
    end = folds[0]['test_end_ms']
    rows = {
        'overlap': f'{start},{start+1000},10000,5,-2\n{start+999},{start+2000},10000,1,0\n',
        'out-of-window': f'{end-1},{end},10000,5,-2\n',
        'stress': f'{start},{start+1000},10000,1,10\n',
        'zero-notional': f'{start},{start+1000},0,1,-1\n',
    }
    csv.write_text(HEADER + rows[scenario], encoding='utf-8')
    write_json_utf8(source, dict(read_json_utf8(source), deals_csv_sha256=sha256_file(csv)))
    with pytest.raises(ValueError, match='Invalid replay CSV'):
        freeze(table, plan, source, sha256_file(source), csv, out)
    assert not out.exists()
