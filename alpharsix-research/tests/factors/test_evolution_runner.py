import json
import random
import subprocess
import sys
from pathlib import Path

import pyarrow.parquet as pq
import pytest

from alpharsix_research.evaluation.deflated_sharpe import deflated_sharpe, sharpe
from alpharsix_research.factors.evolution_audit import AuditLog, ledger_lock
from alpharsix_research.factors.evolution_input import FrozenSource, ResearchWindow, assemble
from alpharsix_research.factors.evolution_runner import run_v2
from alpharsix_research.io_utils import sha256_file, write_json_utf8
from alpharsix_research.factors.strategy_miner import materialize_micro_tables
from tests.factors.test_strategy_miner import _build_fixture_micro_dir

DAY = 86_400_000
BASE = 1_736_150_400_000 // DAY * DAY
WINDOW = ResearchWindow(BASE, BASE + 8*DAY, BASE + 9*DAY, BASE + 19*DAY)


def _fixture(tmp_path):
    tmp_path.mkdir()
    original = _build_fixture_micro_dir(tmp_path, classification='SYNTHETIC', n_rows=80)
    labels_path = original / 'micro_labels.jsonl'
    labels = [json.loads(l) for l in labels_path.read_text().splitlines()]
    # Reuse exact MICRO columns and substitute the two fixed PATH horizons.
    labels = [dict(r, horizon={'S180': 'S30', 'S300': 'S60'}[r['horizon']])
              for r in labels if r['horizon'] in {'S180', 'S300'}]
    labels_path.write_text(''.join(json.dumps(r) + '\n' for r in labels))
    manifest_path = original / 'micro_manifest.json'
    m = json.loads(manifest_path.read_text())
    m.update(label_rows=len(labels), horizons=['S30', 'S60'])
    m['files'][labels_path.name] = sha256_file(labels_path)
    write_json_utf8(manifest_path, m)
    out = tmp_path / 'micro'
    materialize_micro_tables(original, out)
    return out


@pytest.mark.parametrize('mode', ['mock', 'genetic'])
def test_cli_offline_multi_generation(tmp_path, monkeypatch, mode):
    monkeypatch.setenv('UV_OFFLINE', '1')
    source = _fixture(tmp_path / 'scope')
    ledger = tmp_path / 'trials_log.jsonl'
    window = tmp_path / 'window.json'
    write_json_utf8(window, vars(WINDOW))
    report = tmp_path / 'result'
    cmd = [sys.executable, str((Path(__file__).resolve().parents[2] / 'tools/research_cli.py')), 'evolve', str(source), '--workflow', 'dsl-evolve/v2',
           '--window', str(window), '--output-dir', str(report), '--campaign-id', 'test',
           '--budget', '12', '--proposer', mode, '--trials-log', str(ledger)]
    result = subprocess.run(cmd, capture_output=True, text=True, check=True)
    payload = json.loads(result.stdout)
    assert payload == json.loads((report / 'campaign.json').read_text())
    assert payload['attempts'] == payload['cumulative_trials'] == 12 and payload['unique_evaluated'] > 2
    assert payload['disposition'] == 'HUMAN_REVIEW_ONLY' and payload['champion_count'] == 0
    assert not (report / 'champions').exists()
    trials = [json.loads(line) for line in ledger.read_text().splitlines()]
    assert [row['generation'] for row in trials] == list(range(1, 13))
    assert len({row['family'] for row in trials}) == 4
    assert any(row.get('receipt', {}).get('proposal', {}).get('parent_trial_id') for row in trials)


def test_holdout_refused_before_any_parquet(tmp_path, monkeypatch):
    d = tmp_path / 'held'
    d.mkdir()
    write_json_utf8(d / 'micro_meta.json', {'classification': 'HOLDOUT'})
    def must_not_read(*args, **kwargs):
        pytest.fail('read frozen parquet before HOLDOUT guard')
    monkeypatch.setattr(pq, 'read_table', must_not_read)
    log = tmp_path / 'log.jsonl'
    with pytest.raises(PermissionError):
        run_v2([d], log, tmp_path / 'out', WINDOW, campaign_id='denied', budget=4)
    record = json.loads(log.read_text())
    assert record['outcome'] == 'REFUSED'
    assert str(d) not in log.read_text() and not (tmp_path / 'out').exists()


def test_exact_trade_and_label_purge_and_calendar(tmp_path):
    dataset = _fixture(tmp_path / 'scope')
    source = FrozenSource.inspect(dataset)
    train, val = assemble([source], WINDOW, [None], [None])
    assert all(r['signal_available_ms'] < WINDOW.train_end_ms for r in train[0])
    assert all(r['signal_available_ms'] >= WINDOW.validation_start_ms for r in val[0])
    assert all(r['label_available_ms'] < WINDOW.train_end_ms for r in train[1].values())
    assert len(train[2]) == 8 and len(val[2]) == 10
    labels = dataset / 'micro_labels.parquet'
    with labels.open('ab') as f:
        f.write(b'bad')
    with pytest.raises(ValueError, match='checksum mismatch'):
        assemble([source], WINDOW, [None], [None])


def test_audited_noise_trials_and_tamper_detection(tmp_path):
    rng = random.Random(218)
    log = tmp_path / 'noise.jsonl'
    winner, maximum = [], -100
    trial_sharpes = []
    with ledger_lock(log):
        audit = AuditLog(log, lock_held=True)
        for i in range(1, 1001):
            sample = [rng.gauss(0, 1) for _ in range(50)]
            stat = sharpe(sample)
            trial_sharpes.append(stat)
            if stat > maximum:
                maximum, winner = stat, sample
            audit.append(dict(campaign_id='noise', outcome='EVALUATED', period_sharpe=stat, best_raw_p=.01))
        assert audit.length == 1000 and audit.trials[-1]['penalized_p'] == 1.0
        reopened = AuditLog(log, lock_held=True)
        assert audit.tail == reopened.tail and len(reopened.trials) == 1000
        assert deflated_sharpe(winner, trial_sharpes, total_attempts=1000) < .95
        log.write_text(log.read_text().replace('"noise"', '"edited"', 1))
        with pytest.raises(ValueError, match='modified'):
            AuditLog(log, lock_held=True)


def test_forward_receipt_gates_never_release_synthetic_and_cost_slippage(monkeypatch):
    import alpharsix_research.factors.evolution_runner as runner
    from alpharsix_research.factors.evolution_protocol import ProposalPacket

    packet = ProposalPacket('demo', 1, None, 'momentum', 'Repricing is persistent.', 'sign(m5_direction)',
                            {'threshold': .05}, 'BOTH')
    happy = dict(trades=60, opportunities=100, normal_mean_bps=1.5, stress_mean_bps=1.0,
                 delta_vs_momentum_bps=.5, delta_vs_session_bps=.6, e_ratio=1.5,
                 neighborhood_min_stress_bps=.8, top5_trimmed_stress_bps=.7, raw_p=.001)
    metrics = {'EURUSD': happy, 'XAUUSD': happy}
    t = runner.Trial(packet, object(), 'c', metrics, {'EURUSD': [0, 1, 0, 1], 'XAUUSD': [1, 0, 1, 0]},
                     {}, 'id', [])
    monkeypatch.setattr(runner, 'deflated_sharpe', lambda *_a, **_kw: .99)
    shortlist = runner._select([t], [.1, .2], 10)
    assert len(shortlist) == 1
    monkeypatch.setattr(runner, 'score', lambda *_a, **_kw: (metrics, t.daily, {}))
    winners, receipts = runner._validate_winners(shortlist, None, [.1, .2], 10, 'SYNTHETIC')
    assert not winners and receipts[0]['corrected_p'] == .01
    winners, _ = runner._validate_winners(shortlist, None, [.1, .2], 10, 'TRAIN')
    assert winners[0][0].factor_id == 'c'
    metrics = metrics | {'XAUUSD': happy | {'stress_mean_bps': -.1}}
    assert runner._validate_winners(shortlist, None, [.1, .2], 10, 'TRAIN')[0] == []


def test_validation_window_cannot_be_recycled_in_same_ledger(tmp_path):
    from alpharsix_research.factors.evolution_runner import _refuse_reused_validation
    log = tmp_path / 'validation.jsonl'
    with ledger_lock(log):
        audit = AuditLog(log, lock_held=True)
        audit.append(dict(campaign_id='prior', outcome='EVALUATED', classification='TRAIN',
                          validation_start_ms=WINDOW.validation_start_ms,
                          validation_end_ms=WINDOW.validation_end_ms))
        with pytest.raises(ValueError, match='overlaps a prior'):
            _refuse_reused_validation(audit, WINDOW, 'TRAIN', 'second')
        assert audit.trials[-1]['reason'] == 'VALIDATION_WINDOW_ALREADY_USED'
        _refuse_reused_validation(audit, WINDOW, 'SYNTHETIC', 'demo')


def test_peer_holdout_rejected_and_calibration_access_waits_for_admission(tmp_path, monkeypatch):
    d = tmp_path / 'held'
    d.mkdir()
    write_json_utf8(d / 'micro_meta.json', {'classification': 'HOLDOUT'})
    source = _fixture(tmp_path / 'scope')
    monkeypatch.setattr(pq, 'read_table', lambda *_a, **_k: pytest.fail('read a peer before admission'))
    log = tmp_path / 'trials.jsonl'
    with pytest.raises(PermissionError):
        run_v2([source, d], log, tmp_path / 'out', WINDOW, campaign_id='mixed', budget=4,
               calibrations=[tmp_path / 'missing', tmp_path / 'also-missing'])
    assert json.loads(log.read_text())['outcome'] == 'REFUSED'


def test_recent_provider_history_family_classification_and_bound():
    from alpharsix_research.factors.evolution_runner import _recent_family_attempts
    rows = [dict(family='momentum', classification='TRAIN', outcome='EVALUATED',
                 receipt=dict(proposal=dict(family='momentum', dsl_formula=f'delta(x, {n})',
                                            direction_mode='BOTH', params={'threshold': 5})),
                 trial_id='secret', lesson_tags=['FAIL_HIGH_CORR', 'HOLDOUT'])
            for n in range(1, 6)]
    rows += [rows[-1] | {'classification': 'HOLDOUT'}, rows[-1] | {'family': 'reversal'},
             dict(family='momentum', classification='TRAIN', outcome='REJECTED',
                  lesson_tags=['FAIL_CAUSAL_LEAK'])]
    expected = [dict(formula=f'delta(x, {n})', direction_mode='BOTH', lesson_tags=['FAIL_HIGH_CORR'])
                for n in (3, 4, 5)]
    expected.append(dict(formula=None, direction_mode=None, lesson_tags=['FAIL_CAUSAL_LEAK']))
    assert _recent_family_attempts(rows, 'momentum', 'TRAIN') == expected


def test_precision_budget_includes_other_campaigns_and_refusals(tmp_path):
    source = _fixture(tmp_path / 'scope')
    ledger = tmp_path / 'trials.jsonl'
    with ledger_lock(ledger):
        audit = AuditLog(ledger, lock_held=True)
        for i in range(999):
            outcome = ('REFUSED', 'DUPLICATE', 'REJECTED')[i % 3]
            audit.append(dict(campaign_id='old', outcome=outcome))
    out = tmp_path / 'out'
    result = run_v2([source], ledger, out, WINDOW, campaign_id='new', budget=1)
    assert result['attempts'] == 1 and result['cumulative_trials'] == 1000
    assert result['permutation_plan']['max_trials'] == 1000
    assert result['permutation_plan']['mc_draws'] == 199_999
    with ledger_lock(ledger):
        latest = AuditLog(ledger, lock_held=True).trials[-1]
    assert latest['permutation_plan'] == result['permutation_plan']
    assert result['champion_count'] == 0 and not (out / 'champions').exists()
