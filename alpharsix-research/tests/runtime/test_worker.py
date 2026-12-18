import hashlib
import json
import os
import tempfile
import unittest
from pathlib import Path
from unittest.mock import Mock

import pytest

import alpharsix_research.runtime.worker as worker


@pytest.mark.parametrize(('queue', 'classification'), [('BLIND', 'SYNTHETIC'), ('DEV', 'HOLDOUT')])
def test_development_worker_refuses_blind_before_opening_input(tmp_path, monkeypatch, queue, classification):
    request = Mock(return_value=dict(queue=queue, classification=classification))
    popen = Mock()
    monkeypatch.setattr(worker, 'request', request)
    monkeypatch.setattr(worker.subprocess, 'Popen', popen)
    with pytest.raises(ValueError, match='only accepts DEV'):
        worker.handle(tmp_path / 'unmounted-input', tmp_path / 'unmounted-output', 'development-key')
    request.assert_called_once_with('development-key', 'claim', queue='DEV')
    popen.assert_not_called()
    assert list(tmp_path.iterdir()) == []


def test_endpoint_accepts_configured_loopback_and_rejects_remote_host(monkeypatch):
    monkeypatch.delenv('ALPHA_WORKER_HOST', raising=False)
    monkeypatch.delenv('ALPHA_WORKER_PORT', raising=False)
    assert worker.endpoint() == ('127.0.0.1', 8089)
    monkeypatch.setenv('ALPHA_WORKER_HOST', '::1')
    monkeypatch.setenv('ALPHA_WORKER_PORT', '18089')
    assert worker.endpoint() == ('::1', 18089)
    monkeypatch.setenv('ALPHA_WORKER_HOST', '192.0.2.5')
    with pytest.raises(ValueError, match='loopback'):
        worker.endpoint()


def test_subprocess_environment_keeps_platform_paths_without_credentials(monkeypatch):
    monkeypatch.setenv('SystemRoot', r'C:\Windows')
    monkeypatch.setenv('ALPHA_WORKER_KEY', 'token')
    process = Mock()
    process.wait.return_value = process.poll.return_value = 0
    popen = Mock(return_value=process)
    monkeypatch.setattr(worker.subprocess, 'Popen', popen)
    worker.run_reconciliation(Path('input'), Path('output'), 'token', {})
    env = {name.upper(): value for name, value in popen.call_args.kwargs['env'].items()}
    assert env['SYSTEMROOT'] == r'C:\Windows'
    assert env['PATH'] == os.environ['PATH']
    assert env['TZ'] == 'UTC'
    assert 'ALPHA_WORKER_KEY' not in env


class WorkerRegistrationTest(unittest.TestCase):
    def test_expected_universe_belongs_to_registered_plan(self):
        doc = dict(plan_file='xauusd-pilot.yaml', config={'xauusd-pilot.yaml': 'pinned'},
                   classification='SYNTHETIC', plan={'symbols': ['XAUUSD']})
        lease = dict(plan='pinned', classification='SYNTHETIC', symbols=['XAUUSD'])
        worker.verify_assignment(doc, lease)
        with self.assertRaisesRegex(ValueError, 'wrong registered universe'):
            worker.verify_assignment(doc, dict(lease, symbols=['XAUUSD', 'EURUSD']))
        with self.assertRaisesRegex(ValueError, 'unauthorized experiment'):
            worker.verify_assignment(doc, dict(lease, plan='wrong'))
        with self.assertRaisesRegex(ValueError, 'unauthorized experiment'):
            worker.verify_assignment(dict(doc, classification='HOLDOUT'), lease)

    def test_legacy_manifest_universe_can_have_different_order(self):
        worker.verify_assignment(
            dict(config={'alpha-001.yaml': 'legacy'}, classification='TRAIN',
                 plan={'symbols': ['XAUUSD', 'EURUSD', 'USDJPY', 'GBPJPY']}),
            dict(plan='legacy', classification='TRAIN', symbols=['EURUSD', 'GBPJPY', 'USDJPY', 'XAUUSD']),
        )


class WorkerOutputTest(unittest.TestCase):
    def setUp(self):
        fixture = tempfile.TemporaryDirectory()
        self.addCleanup(fixture.cleanup)
        self.dest = Path(fixture.name)
        self.checksums = {}
        for name in worker.OUTPUT_FILES:
            payload = b'{"results":{}}' if name == 'summary.json' else bytes(name, 'ascii')
            (self.dest/name).write_bytes(payload)
            self.checksums[name] = hashlib.sha256(payload).hexdigest()
        self.write_checksums()

    def write_checksums(self):
        (self.dest/worker.CHECKSUM_FILE).write_text(json.dumps(self.checksums))

    def test_exact_local_outputs(self):
        self.assertEqual(worker.verify_outputs(self.dest), {'results': {}})

    def test_tampered_parquet_not_accepted_even_if_summary_is_intact(self):
        (self.dest/'features.parquet').write_bytes(b'altered')
        with self.assertRaisesRegex(ValueError, 'digest mismatch: features.parquet'):
            worker.verify_outputs(self.dest)

    def test_missing_output_and_unexpected_output(self):
        (self.dest/'report.md').unlink()
        with self.assertRaisesRegex(ValueError, 'missing output'):
            worker.verify_outputs(self.dest)
        (self.dest/'report.md').write_bytes(b'report.md')
        (self.dest/'extra.txt').touch()
        with self.assertRaisesRegex(ValueError, 'unexpected or missing output'):
            worker.verify_outputs(self.dest)

    def test_wrong_checksum_names(self):
        self.checksums['../labels.parquet'] = self.checksums.pop('labels.parquet')
        self.write_checksums()
        with self.assertRaisesRegex(ValueError, 'missing checksum'):
            worker.verify_outputs(self.dest)

    def test_duplicate_checksum_name(self):
        raw = json.dumps(self.checksums)
        (self.dest/worker.CHECKSUM_FILE).write_text(raw[:-1] + ', "summary.json": "0"}')
        with self.assertRaisesRegex(ValueError, 'duplicate checksum'):
            worker.verify_outputs(self.dest)

    def test_symlink_is_rejected_even_with_matching_file_contents(self):
        with tempfile.TemporaryDirectory() as other:
            target = Path(other)/'labels.parquet'
            target.write_bytes((self.dest/'labels.parquet').read_bytes())
            (self.dest/'labels.parquet').unlink()
            (self.dest/'labels.parquet').symlink_to(target)
            with self.assertRaises(OSError):
                worker.verify_outputs(self.dest)

    def test_malformed_digest_rejected(self):
        self.checksums['report.md'] = '00'
        self.write_checksums()
        with self.assertRaisesRegex(ValueError, 'invalid digest: report.md'):
            worker.verify_outputs(self.dest)

def test_sealed_worker_handoff_never_submits_summary_or_allows_unverified_output(tmp_path, monkeypatch):
    root = tmp_path / 'input'
    root.mkdir()
    manifest = json.dumps(dict(config={'alpha-001.yaml': 'test'}, plan={'symbols': ['XAUUSD']},
                               classification='SYNTHETIC')).encode()
    (root / 'manifest.json').write_bytes(manifest)
    digest = hashlib.sha256(manifest).hexdigest()
    lease = dict(queue='DEV', classification='SYNTHETIC', symbols=['XAUUSD'], plan='test', input=digest,
                 workspace='9826004b-3469-45f4-8340-a17add50d6f1', id='09668038-c591-4a04-bfd3-300475912083', epoch=7)
    monkeypatch.setattr(worker, 'run_reconciliation', Mock())
    monkeypatch.setattr(worker, 'verify_outputs', Mock(return_value=dict(input_sha256=digest, results={'XAUUSD': {}})))
    request = Mock(side_effect=[lease, {}])
    monkeypatch.setattr(worker, 'request', request)
    staging = tmp_path / 'staging'
    staging.mkdir()
    assert worker.handle(root, staging, 'secret', sealed_handoff=True) == {
        'state': 'pending_independent_receipt', 'workspace': lease['workspace'], 'task': lease['id'], 'epoch': 7}
    assert [call.args[1] for call in request.call_args_list] == ['claim', 'renew']
    assert 'summary' not in request.call_args.kwargs

    request.reset_mock(side_effect=True)
    request.side_effect = [lease, {}]
    worker.verify_outputs.side_effect = ValueError('tampered bundle')
    with pytest.raises(ValueError, match='tampered'):
        worker.handle(root, staging, 'secret', sealed_handoff=True)
    assert [call.args[1] for call in request.call_args_list] == ['claim', 'fail']


def test_registered_root_resolves_only_exact_assignment(tmp_path):
    import hashlib
    import json
    from unittest.mock import Mock, patch

    registry = tmp_path / 'registry'
    registry.mkdir()
    staging = tmp_path / 'staging'
    staging.mkdir()
    manifest = json.dumps(dict(config={'alpha-001.yaml': 'plan'}, plan={'symbols': ['XAUUSD']},
                               classification='TRAIN')).encode()
    digest = hashlib.sha256(manifest).hexdigest()
    child = registry / digest
    child.mkdir()
    (child / 'manifest.json').write_bytes(manifest)
    lease = dict(queue='DEV', classification='TRAIN', symbols=['XAUUSD'], plan='plan', input=digest,
                 workspace='01234567-0123-0123-0123-0123456789ab', id='abcdef00-0123-0123-0123-0123456789ab', epoch=1)
    request = Mock(side_effect=[lease, {'id': lease['id']}])
    runner = Mock()
    summary = {'input_sha256': digest, 'results': {'XAUUSD': {}}}
    with patch.object(worker, 'request', request), patch.object(worker, 'run_reconciliation', runner), \
            patch.object(worker, 'verify_outputs', return_value=summary):
        assert worker.handle(registry, staging, 'fixture', registered_root=True) == {'id': lease['id']}
    assert runner.call_args.args[0] == child
    for value in ('../holdout', '/tmp/fake', None):
        with pytest.raises(ValueError, match='invalid registered input digest'):
            worker.resolve_registered_input(registry, dict(input=value))
    with pytest.raises(FileNotFoundError):
        worker.resolve_registered_input(registry, dict(input='0' * 64))


def test_failure_reports_only_classified_reason(tmp_path, monkeypatch):
    root = tmp_path / 'in'
    root.mkdir()
    manifest = json.dumps(dict(config={'alpha-001.yaml': 'plan'}, plan={'symbols': ['XAUUSD']},
                               classification='SYNTHETIC')).encode()
    (root/'manifest.json').write_bytes(manifest)
    tid = 'abcdef00-0123-0123-0123-0123456789ab'
    lease = dict(queue='DEV', classification='SYNTHETIC', symbols=['XAUUSD'], plan='plan',
                 input=hashlib.sha256(manifest).hexdigest(), id=tid, epoch=2,
                 workspace='01234567-0123-0123-0123-0123456789ab')
    staging = tmp_path / 'out'
    staging.mkdir()
    request = Mock(side_effect=[lease, {'id': tid}])
    monkeypatch.setattr(worker, 'request', request)
    monkeypatch.setattr(worker, 'run_reconciliation', Mock(side_effect=TimeoutError('private path')))
    with pytest.raises(TimeoutError):
        worker.handle(root, staging, 'fixture')
    assert request.call_args.args == ('fixture', 'fail')
    assert request.call_args.kwargs == {'id': tid, 'epoch': 2, 'reason': 'RECONCILIATION_TIMEOUT'}
