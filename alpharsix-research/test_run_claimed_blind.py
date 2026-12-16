import hashlib
import json

import pytest

from test_frozen_blind_scorer import case, _repin

from run_claimed_blind import run

WS = "00000000-0000-0000-0000-000000000011"
TASK = "00000000-0000-0000-0000-000000000012"


def _files(tmp):
    plan = tmp / 'plan.json'
    frozen = dict(schema=1, kind='BLIND_FROZEN_SWEEP_PLAN', input_sha256='b'*64, start_ms=1000,
                  end_ms=2000, freeze_sha256='c'*64, selection_sha256='d'*64, strategy_sha256='e'*64,
                  cost_evidence_sha256='f'*64, frozen_rule=dict(min_reclaim=.6, max_spread_atr=.25,
                                                              min_imb_10s=.25, min_tick_z=1))
    plan.write_text(json.dumps(frozen), encoding='utf-8')
    plan_sha = hashlib.sha256(plan.read_bytes()).hexdigest()
    approval = tmp / 'approval.json'
    approval.write_text(json.dumps(dict(schema=1, kind='BLIND_FROZEN_SWEEP_APPROVAL', workspace=WS, task=TASK,
                                        plan_sha256=plan_sha, input_sha256='b'*64)), encoding='utf-8')
    pin = hashlib.sha256(approval.read_bytes()).hexdigest()
    env = {'ALPHARSIX_BLIND_EXECUTION_ENABLED':'true', 'ALPHARSIX_BLIND_APPROVAL_SHA256':pin}
    receipt = dict(kind='DB_BLIND_FROZEN_SWEEP_CLAIM', classification='HOLDOUT', queue='BLIND', workspace=WS,
                   task=TASK, epoch=1, plan_sha256=plan_sha, input_sha256='b'*64, approval_sha256=pin)
    return approval, plan, env, receipt


def test_no_open_or_score_before_exact_registry_commit(tmp_path):
    approval, plan, env, receipt = _files(tmp_path)
    events = []

    def claim(path, actual_env):
        assert path == approval and actual_env == env
        events.append('commit')
        return json.dumps(receipt).encode()

    def mount(path):
        assert events == ['commit']
        events.append('mount')

    def scorer(path, frozen, approved, claim_sha):
        assert events == ['commit', 'mount'] and approved['task'] == TASK and len(claim_sha) == 64
        assert frozen['frozen_rule']['min_reclaim'] == .6
        return {'status':'INSUFFICIENT_EVIDENCE'}

    result = run(approval, plan, tmp_path / 'not-opened', env=env, claim=claim, readonly=mount, scorer=scorer)
    assert result['kind'] == 'PRIVATE_BLIND_REVIEW_ONLY'
    assert result['publishable'] is False


@pytest.mark.parametrize('failure', ['disabled','wrong_plan','wrong_task','writable_mount'])
def test_preclaim_or_postclaim_denials_cannot_score(tmp_path, failure):
    approval, plan, env, receipt = _files(tmp_path)
    if failure == 'disabled':
        env = {}
    if failure == 'wrong_plan':
        plan.write_text(plan.read_text() + ' ')
    if failure == 'wrong_task':
        receipt['task'] = WS

    def claim(path, actual_env):
        assert failure in ('wrong_task', 'writable_mount')
        return json.dumps(receipt).encode()

    def mount(path):
        assert failure == 'writable_mount'
        raise ValueError('read-only mount required')

    with pytest.raises(ValueError):
        run(approval, plan, tmp_path / 'never', env=env, claim=claim, readonly=mount,
            scorer=lambda *unused: pytest.fail('opened dataset without proper authority'))



def test_private_bridge_runs_real_scorer_on_generated_privileged_fixture(case, tmp_path):
    # Uses only generated fixture bytes, never a real HOLDOUT mount.
    import dataclasses
    from io_utils import read_json_utf8, write_json_utf8
    root, grant = case
    p = root / 'micro_meta.json'
    data = read_json_utf8(p)
    data['classification'] = 'HOLDOUT'
    data['frozen_strategy_sha256'] = grant.strategy_sha256
    data['execution_cost_evidence'] = {'status':'PINNED_SCOPE_MATCHED',
                                       'coverage_start_ms':grant.start_ms, 'coverage_end_ms':grant.end_ms}
    write_json_utf8(p, data)
    grant = _repin(root, grant)
    approval, plan, env, receipt = _files(tmp_path)
    plan.write_text(json.dumps(dict(read_json_utf8(plan), input_sha256=grant.dataset_sha256,
                                    start_ms=grant.start_ms, end_ms=grant.end_ms,
                                    freeze_sha256=grant.freeze_sha256, selection_sha256=grant.selection_sha256,
                                    strategy_sha256=grant.strategy_sha256,
                                    cost_evidence_sha256=grant.cost_evidence_sha256,
                                    frozen_rule=dataclasses.asdict(grant.frozen_rule))), encoding='utf-8')
    receipt['plan_sha256'] = hashlib.sha256(plan.read_bytes()).hexdigest()
    receipt['input_sha256'] = grant.dataset_sha256
    approval.write_text(json.dumps(dict(read_json_utf8(approval), plan_sha256=receipt['plan_sha256'],
                                        input_sha256=grant.dataset_sha256)), encoding='utf-8')
    env['ALPHARSIX_BLIND_APPROVAL_SHA256'] = receipt['approval_sha256'] = hashlib.sha256(approval.read_bytes()).hexdigest()
    result = run(approval, plan, root, env=env, claim=lambda *_:json.dumps(receipt).encode(), readonly=lambda _:None)
    assert result['review']['status'] == 'AGGREGATE_AWAITING_INDEPENDENT_REVIEW'
    assert result['publishable'] is False
    assert 'entry_ms' not in json.dumps(result)


def test_plan_builder_uses_exact_dev_freeze_and_rejects_overlap(tmp_path):
    from make_frozen_blind_plan import prepare
    from sweep_validation import _digest, FrozenRule
    from dataclasses import asdict
    report, ledger, output = [tmp_path / f for f in ('report.json','ledger.jsonl','plan.new')]
    dev = 'a'*64
    entries, folds = [], []
    for i in (1,2):
        fold = dict(test_start_ms=1000*i,test_end_ms=1000*(i+1))
        row = dict(fold=fold, dataset_sha256=dev, status='RULE_FROZEN', selection_sha256='b'*64,
                   strategy_sha256='c'*64, frozen_rule=asdict(FrozenRule(.6 if i==1 else .75)))
        frozen = _digest(row)
        entries.append(dict(row, freeze_sha256=frozen))
        folds.append(dict(fold=fold, freeze_sha256=frozen))
    report.write_text(json.dumps(dict(classification='TRAIN', scope='DEVELOPMENT_OOS_ONLY',
                                      family='sweep_reversal', dataset_sha256=dev, development_folds=folds)))
    ledger.write_text('\n'.join(json.dumps(r) for r in entries))
    chosen = entries[-1]['freeze_sha256']
    with pytest.raises(ValueError, match='overlaps'):
        prepare(report, ledger, chosen, 'd'*64, 'e'*64, 2999, 4000, output)
    prepare(report, ledger, chosen, 'd'*64, 'e'*64, 3000, 4000, output)
    assert json.loads(output.read_text())['frozen_rule']['min_reclaim'] == .75
