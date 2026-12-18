import json

import pytest

import alpharsix_research.factors.evolution_protocol as protocol


def packet():
    return dict(campaign_id='campaign', generation=0, parent_trial_id=None, family='momentum',
                economic_hypothesis='Momentum after consistent pressure.', dsl_formula='delay(x, 2)',
                params={'window': 2}, direction_mode='BOTH')


def ask():
    return protocol.propose_llm(campaign_id='private-campaign', generation=7, parent_trial_id='private-parent',
                                family='momentum', columns=['x'], lessons=['FAIL_HIGH_CORR'], safe_columns={'x'})


def test_protocol_strict_and_immutable():
    p = protocol.ProposalPacket.from_dict(packet())
    assert p.to_dict() == packet()
    with pytest.raises(TypeError):
        p.params['window'] = 3
    with pytest.raises(ValueError):
        protocol.ProposalPacket.from_dict(packet() | {'unknown': True})
    for patch in ({'params': {'x': float('nan')}}, {'economic_hypothesis': 'Read HOLDOUT'},
                  {'generation': True}, {'direction_mode': []}):
        with pytest.raises(ValueError):
            protocol.ProposalPacket.from_dict(packet() | patch)
    r = protocol.EvaluationReceipt(p, {'XAUUSD': {'stress_net': 1.5, 'normal_net': None}}, 2)
    assert json.loads(json.dumps(r.to_dict(), allow_nan=False))['disposition'] == 'HUMAN_REVIEW_ONLY'
    with pytest.raises(ValueError):
        protocol.EvaluationReceipt(p, {'XAUUSD': {'stress_net': float('inf')}}, 2)


def test_no_network_when_offline(monkeypatch):
    monkeypatch.setenv('UV_OFFLINE', '1')
    monkeypatch.setattr(protocol, 'build_opener', lambda *_: pytest.fail('offline must not create client'))
    with pytest.raises(RuntimeError, match='OFFLINE'):
        ask()


def test_provider_payload_and_auth(monkeypatch):
    for key in ('UV_OFFLINE', 'ALPHA_OFFLINE'):
        monkeypatch.delenv(key, raising=False)
    monkeypatch.setenv('ALPHARSIX_LLM_BASE_URL', 'https://example.test/v1')
    monkeypatch.setenv('ALPHARSIX_LLM_MODEL', 'model')
    monkeypatch.setenv('ALPHARSIX_LLM_API_KEY', 'secret')

    class Mock:
        def open(self, request, timeout):
            assert request.full_url == 'https://example.test/v1/chat/completions'
            assert timeout == 15.0 and request.get_header('Authorization') == 'Bearer secret'
            payload = json.loads(request.data)
            projection = json.loads(payload['messages'][1]['content'])
            assert projection == {'family': 'momentum', 'allowed_columns': ['x'], 'lesson_tags': ['FAIL_HIGH_CORR']}
            return self

        def read(self, size):
            assert size == protocol._MAX_BYTES + 1
            result = {k: packet()[k] for k in ('economic_hypothesis', 'dsl_formula', 'params', 'direction_mode')}
            return json.dumps({'choices': [{'message': {'content': json.dumps(result)}}]}).encode()

        def __enter__(self):
            return self

        def __exit__(self, *_exc):
            return False

    monkeypatch.setattr(protocol, 'build_opener', lambda handler: Mock() if isinstance(handler, protocol._NoRedirect) else None)
    assert ask().campaign_id == 'private-campaign'
    assert protocol._NoRedirect().redirect_request(None, None, 302, None, None, 'https://redirect.test') is None


def test_projection_rejects_untrusted_fields():
    with pytest.raises(ValueError):
        protocol.provider_projection('momentum', ['holdout'], [], {'holdout'})
    with pytest.raises(ValueError):
        protocol.provider_projection('momentum', ['x'], ['2026-12-17'], {'x'})


def _provider_env(monkeypatch):
    for key in ('UV_OFFLINE', 'ALPHA_OFFLINE'):
        monkeypatch.delenv(key, raising=False)
    monkeypatch.setenv('ALPHARSIX_LLM_BASE_URL', 'https://example.test/v1')
    monkeypatch.setenv('ALPHARSIX_LLM_MODEL', 'model')
    monkeypatch.setenv('ALPHARSIX_LLM_API_KEY', 'secret')


@pytest.mark.parametrize('setting', ['0', '61', 'nan', 'inf', 'invalid'])
def test_timeout_rejects_outside_finite_limits_before_network(monkeypatch, setting):
    _provider_env(monkeypatch)
    monkeypatch.setenv('ALPHARSIX_LLM_TIMEOUT_SEC', setting)
    monkeypatch.setattr(protocol, 'build_opener', lambda *_: pytest.fail('invalid timeout must not connect'))
    with pytest.raises(ValueError, match='INVALID_LLM_PROPOSER_SETTINGS'):
        ask()


def test_parent_history_projection_and_custom_timeout(monkeypatch):
    _provider_env(monkeypatch)
    monkeypatch.setenv('ALPHARSIX_LLM_TIMEOUT_SEC', '60')
    parent = 'delta( x , 3) # path/2026-01-01'
    valid = dict(formula='ts_mean(x, 4)', direction_mode='BOTH', lesson_tags=['FAIL_HIGH_CORR'])
    other = dict(formula='clip(x, 0, 2.68e3)', direction_mode='SHORT_ONLY', lesson_tags=[])
    tagged = dict(formula=None, direction_mode=None, lesson_tags=['FAIL_CAUSAL_LEAK'])
    malformed = valid | {'score': 4321, 'trial_id': 'private'}
    history = [valid, valid, other, malformed, tagged]

    def fake_response(url, model, key, projection, timeout):
        assert timeout == 60.0
        assert projection == dict(family='momentum', allowed_columns=['x'], lesson_tags=[],
                                  parent_formula='delta(x, 3)',
                                  recent_attempts=[valid, tagged])
        return {k: packet()[k] for k in ('economic_hypothesis', 'dsl_formula', 'params', 'direction_mode')}

    monkeypatch.setattr(protocol, '_provider_response', fake_response)
    values = dict(campaign_id='private-campaign', generation=2, parent_trial_id='private-parent',
                  family='momentum', columns=['x'], lessons=[], safe_columns={'x'}, recent_attempts=history)
    assert protocol.propose_llm(**values, parent_formula=parent).parent_trial_id == 'private-parent'
    monkeypatch.setattr(protocol, '_provider_response', lambda *_: pytest.fail('invalid parent must not connect'))
    with pytest.raises(ValueError):
        protocol.propose_llm(**values, parent_formula=other['formula'])
