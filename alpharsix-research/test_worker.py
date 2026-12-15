import os
from pathlib import Path
from unittest.mock import Mock

import pytest

import worker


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
