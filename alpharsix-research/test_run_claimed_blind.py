import hashlib
import json

import pytest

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
