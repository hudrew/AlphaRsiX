"""Append-only, locally tamper-evident research logs (not a privileged audit store)."""
from contextlib import contextmanager
import json
from pathlib import Path

from alpharsix_research.io_utils import sha256_text
from alpharsix_research.factors.trial_ledger import append_trial_log

WORKFLOW = 'dsl-evolve/v2'


def digest(obj):
    return sha256_text(json.dumps(obj, sort_keys=True, separators=(',', ':'), allow_nan=False))


def _chain(row):
    editor_fields = {'record_sha256', 'logged_at_utc', 'penalized_p', 'total_trials_n', 'trial_index'}
    return digest({k: v for k, v in row.items() if k not in editor_fields})


@contextmanager
def ledger_lock(path):
    import fcntl
    path.parent.mkdir(parents=True, exist_ok=True)
    lock = path.with_suffix(path.suffix + '.lock')
    if path.is_symlink() or lock.is_symlink():
        raise ValueError('Trial ledger must be local, not a symlink')
    with lock.open('a', encoding='utf-8') as stream:
        fcntl.flock(stream, fcntl.LOCK_EX | fcntl.LOCK_NB)
        yield


class AuditLog:
    def __init__(self, path, lock_held=False):
        if not lock_held:
            raise ValueError('Audit log requires the campaign lock')
        self.path = Path(path)
        self.length = 0
        self.tail = '0' * 64
        self.trials = []
        self.context = {}
        if not self.path.exists():
            return
        with self.path.open(encoding='utf-8') as stream:
            for i, line in enumerate(stream, 1):
                item = json.loads(line)
                if (item.get('workflow') != WORKFLOW or item.get('sequence') != i
                        or item.get('trial_index') != i or item.get('previous_sha256') != self.tail
                        or item.get('record_sha256') != _chain(item)):
                    raise ValueError('Invalid or modified DSL trial ledger')
                self.trials.append(item)
                self.tail = item['record_sha256']
                self.length = i

    def append(self, content):
        row = dict(self.context | content, workflow=WORKFLOW, sequence=self.length + 1, previous_sha256=self.tail)
        row.update(record_sha256=_chain(row))
        result = append_trial_log(self.path, row)
        if result['trial_index'] != row['sequence']:
            raise ValueError('Concurrent external ledger change')
        self.length += 1
        self.tail = row['record_sha256']
        self.trials.append(result)
        return result
