import json

import pytest

from alpharsix_research.factors.evolve import run
from alpharsix_research.factors.factor_harness import materialize_wide_tables
from tests.replay.test_research import _write_synthetic_wide_bundle
from alpharsix_research.factors.trial_review import review


def _write(log, records):
    log.write_text(''.join(json.dumps(dict(row, trial_index=i, total_trials_n=i)) + '\n'
                           for i, row in enumerate(records, 1)), encoding='utf-8')


def _trial(run_id, ordinal=1, **changes):
    return dict(dict(run_id=run_id, ordinal=ordinal, factor_id='b' * 64, code_hash='c' * 64,
                     input_id='a' * 64, trial_budget=2, workflow='ema-adx-grid/v1', outcome='EVALUATED',
                     verdicts={'XAUUSD': 'INSUFFICIENT_EVIDENCE'},
                     verdict_reasons={'XAUUSD': ['TOO_FEW_DAYS']}), **changes)


def test_summary_uses_input_factor_and_code_without_recomputing_trials(tmp_path):
    log = tmp_path / 'trial.jsonl'
    run1, run2, run3, run4 = (n * 32 for n in '1234')
    _write(log, [
        {'factor_name': 'manual-harness'},
        _trial(run1),
        _trial(run2, trial_budget=1),
        _trial(run1, ordinal=2, outcome='ERROR', error_type='RuntimeError', verdicts={}, verdict_reasons={}),
        _trial(run3, code_hash='d' * 64, trial_budget=1, verdicts={'XAUUSD': 'PASSED'}, verdict_reasons={}),
        _trial(run4, input_id='e' * 64, trial_budget=1),
        _trial(None),
    ])
    before = log.read_bytes()
    result = review(log)
    assert result['ledger_records'] == 7
    assert result['other_workflow_records'] == result['legacy_records_without_run_id'] == 1
    assert result['run_states'] == {'ABORTED': 1, 'COMPLETE': 3}
    assert result['reasons'] == {'DETAIL:TOO_FEW_DAYS': 4, 'ERROR:RuntimeError': 1, 'VERDICT:INSUFFICIENT_EVIDENCE': 4}
    assert [group['attempts'] for group in result['candidates']] == [4, 1, 1]
    assert result['candidates'][0]['reasons'] == {'RuntimeError': 1, 'TOO_FEW_DAYS': 3}
    assert review(log, 'e' * 64)['selected_records'] == 1
    assert log.read_bytes() == before


def test_real_evolve_run_has_reviewable_identity_and_rejection(tmp_path):
    source, wide, log = tmp_path / 'source', tmp_path / 'wide', tmp_path / 'trial.jsonl'
    _write_synthetic_wide_bundle(source, classification='TRAIN', n_bars=3)
    materialize_wide_tables(source, wide)
    record = run(wide, log, 1)
    assert review(log)['runs'][record['run_id']]['state'] == 'COMPLETE'
    assert review(log)['reasons'] == {'REJECTED:INSUFFICIENT_CAUSAL_CUTPOINTS': 1}


def test_refusal_and_early_stop_are_not_complete(tmp_path):
    log = tmp_path / 'trial.jsonl'
    _write(log, [_trial('1' * 32),
                 dict(run_id='2' * 32, workflow='ema-adx-grid/v1', trial_budget=2,
                      outcome='REFUSED', reject_reason='HOLDOUT_ACCESS_FORBIDDEN')])
    result = review(log)
    assert result['run_states'] == {'INCOMPLETE': 1, 'REFUSED': 1}
    assert result['reasons']['REFUSED:HOLDOUT_ACCESS_FORBIDDEN'] == 1


@pytest.mark.parametrize('tail', ['{', '{"trial_index":8,"total_trials_n":8}\n'])
def test_partial_or_corrupt_ledger_fails_closed(tmp_path, tail):
    log = tmp_path / 'trial.jsonl'
    _write(log, [_trial('1' * 32)])
    with log.open('a', encoding='utf-8') as f:
        f.write(tail)
    with pytest.raises(ValueError):
        review(log)


def test_mixed_or_out_of_sequence_run_is_not_relabelled_complete(tmp_path):
    log = tmp_path / 'trial.jsonl'
    _write(log, [_trial('1' * 32), _trial('1' * 32, ordinal=2, input_id='e' * 64)])
    with pytest.raises(ValueError, match='mixed experiment identity'):
        review(log)
    _write(log, [_trial('1' * 32), _trial('1' * 32, ordinal=1)])
    with pytest.raises(ValueError, match='inconsistent run sequence'):
        review(log)
