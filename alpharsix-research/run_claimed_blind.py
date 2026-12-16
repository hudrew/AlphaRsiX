"""Private one-shot coordinator for a registry-approved frozen sweep.
No development or synthetic shortcut; no live orders or automatic publication.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import subprocess
import sys
import time
from pathlib import Path
from uuid import UUID

SHA = re.compile(r'[0-9a-f]{64}')
APPROVAL_FIELDS = {'schema', 'kind', 'workspace', 'task', 'plan_sha256', 'input_sha256'}
PLAN_FIELDS = {'schema', 'kind', 'input_sha256', 'start_ms', 'end_ms', 'freeze_sha256', 'selection_sha256',
               'strategy_sha256', 'cost_evidence_sha256', 'frozen_rule'}
HASH_FIELDS = {'input_sha256', 'freeze_sha256', 'selection_sha256', 'strategy_sha256', 'cost_evidence_sha256'}
RULE_FIELDS = {'min_reclaim', 'max_spread_atr', 'min_imb_10s', 'min_tick_z'}
JAVA_CLASS = 'com.quant.alpharsix.server.service.BlindValidationClaimCli'


def _sha(raw):
    return hashlib.sha256(raw).hexdigest()


def _strict_json(raw):
    def pairs(items):
        out = {}
        for key, value in items:
            if key in out:
                raise ValueError('Duplicate private approval key')
            out[key] = value
        return out
    def reject_constant(_):
        raise ValueError('Nonfinite number in private approval')
    return json.loads(raw, object_pairs_hook=pairs, parse_constant=reject_constant)


def _read(path):
    if path.is_symlink() or not path.is_file():
        raise ValueError('Expected regular approval input')
    with path.open('rb') as handle:
        raw = handle.read(16_385)
    if not 0 < len(raw) <= 16_384:
        raise ValueError('Private input too large')
    return raw


def _is_sha(value):
    return isinstance(value, str) and SHA.fullmatch(value) is not None


def _is_uuid(value):
    try:
        return isinstance(value, str) and str(UUID(value)) == value
    except ValueError:
        return False


def _check_plan(approval_raw, plan_raw, expected_approval):
    if not _is_sha(expected_approval) or _sha(approval_raw) != expected_approval:
        raise ValueError('Approval bytes do not match the externally pinned digest')
    approval, plan = _strict_json(approval_raw), _strict_json(plan_raw)
    if (not isinstance(approval, dict) or set(approval) != APPROVAL_FIELDS
            or type(approval['schema']) is not int or approval['schema'] != 1
            or approval['kind'] != 'BLIND_FROZEN_SWEEP_APPROVAL'
            or not all(_is_uuid(approval[k]) for k in ('workspace', 'task'))
            or not all(_is_sha(approval[k]) for k in ('plan_sha256', 'input_sha256'))):
        raise ValueError('Unexpected private approval schema')
    if (not isinstance(plan, dict) or set(plan) != PLAN_FIELDS or type(plan['schema']) is not int
            or plan['schema'] != 1 or plan['kind'] != 'BLIND_FROZEN_SWEEP_PLAN'
            or _sha(plan_raw) != approval['plan_sha256'] or plan['input_sha256'] != approval['input_sha256']
            or not all(_is_sha(plan[key]) for key in HASH_FIELDS)
            or not all(type(plan[k]) is int for k in ('start_ms', 'end_ms'))
            or not 0 < plan['start_ms'] < plan['end_ms']
            or not isinstance(plan['frozen_rule'], dict) or set(plan['frozen_rule']) != RULE_FIELDS):
        raise ValueError('Plan does not match the registry-approved dataset or frozen scope')
    return approval, plan


def _claim(approval_file, env):
    java = env.get('ALPHARSIX_BLIND_JAVA', '')
    classpath = env.get('ALPHARSIX_BLIND_CLASSPATH', '')
    if not java or not Path(java).is_absolute() or not classpath:
        raise ValueError('Private Java runtime and classpath must be explicitly configured')
    clean_env = {k: v for k, v in env.items() if k.startswith('ALPHARSIX_BLIND_')
                 or k in {'HOME', 'LANG', 'LC_ALL', 'PATH', 'TMPDIR', 'TZ'}}
    proc = subprocess.run([java, '-cp', classpath, JAVA_CLASS, str(approval_file)],
                          env=clean_env, capture_output=True, timeout=25, check=False)
    if proc.returncode or not 0 < len(proc.stdout) <= 4096:
        raise ValueError('Registry did not issue a usable BLIND claim')
    return proc.stdout


def _readonly_partition(path):
    # Linux custodian mount; never accept an accessible writable staging directory.
    if sys.platform != 'linux' or path.is_symlink() or not path.is_dir():
        raise ValueError('Require a private Linux read-only dataset mount')
    if not os.statvfs(path).f_flag & os.ST_RDONLY:
        raise ValueError('Authorized dataset must be mounted read-only')


def _scorer(root, plan, approval, receipt_sha):
    from frozen_blind_scorer import BlindScoreGrant, score_claimed_partition
    from sweep_validation import FrozenRule
    grant = BlindScoreGrant(
        mode='PRIVILEGED_CLAIM', task_id=approval['task'], claim_receipt_sha256=receipt_sha,
        plan_sha256=approval['plan_sha256'], dataset_sha256=approval['input_sha256'],
        start_ms=plan['start_ms'], end_ms=plan['end_ms'], freeze_sha256=plan['freeze_sha256'],
        selection_sha256=plan['selection_sha256'], strategy_sha256=plan['strategy_sha256'],
        cost_evidence_sha256=plan['cost_evidence_sha256'], frozen_rule=FrozenRule(**plan['frozen_rule']))
    return score_claimed_partition(root, grant, enable_real_holdout=True)


def _archive(archive_dir, receipt, result):
    archive_dir.mkdir(mode=0o700, exist_ok=False)
    for name, data in [('claim.json', receipt),
                       ('private_review.json', (json.dumps(result, sort_keys=True, allow_nan=False) + '\n').encode())]:
        fd = os.open(archive_dir / name, os.O_CREAT | os.O_EXCL | os.O_WRONLY | os.O_NOFOLLOW, 0o600)
        with os.fdopen(fd, 'wb') as handle:
            handle.write(data)


def run(approval_file, frozen_plan_file, root, *, env=None, claim=None, scorer=None, readonly=None,
        archive_dir=None, custody_files=None):
    env = os.environ if env is None else env
    if env.get('ALPHARSIX_BLIND_EXECUTION_ENABLED') != 'true':
        raise ValueError('Private BLIND executor is disabled')
    production_claim = claim is None
    claim = _claim if production_claim else claim
    scorer = _scorer if scorer is None else scorer
    readonly = _readonly_partition if readonly is None else readonly
    if archive_dir is not None and (sys.platform != 'linux' or archive_dir.exists()
                                    or archive_dir.is_symlink()):
        raise ValueError('Require an unused private Linux archive directory')
    expected_approval = env.get('ALPHARSIX_BLIND_APPROVAL_SHA256')
    approval, plan = _check_plan(_read(approval_file), _read(frozen_plan_file), expected_approval)
    if production_claim or custody_files is not None:
        if custody_files is None or len(custody_files) != 3:
            raise ValueError('Independent signed custody declaration is required before registry claim')
        from register_blind_custody import verify
        d = verify(*custody_files, custodian=env.get('ALPHARSIX_BLIND_CUSTODIAN_ID'),
                   key_pin=env.get('ALPHARSIX_BLIND_CUSTODIAN_KEY_SHA256'), plan=plan)
        env = {**env, 'ALPHARSIX_BLIND_CUSTODY_FAMILY_ID': d['family_id'],
               'ALPHARSIX_BLIND_CUSTODY_START_MS': str(d['start_ms']),
               'ALPHARSIX_BLIND_CUSTODY_END_MS': str(d['end_ms'])}
    # Consume the global registry interval before even asking the scorer to inspect the data.
    began = time.monotonic()
    receipt_raw = claim(approval_file, env)
    receipt = _strict_json(receipt_raw)
    if (not isinstance(receipt, dict) or receipt != {
            'kind': 'DB_BLIND_FROZEN_SWEEP_CLAIM', 'classification': 'HOLDOUT', 'queue': 'BLIND',
            'workspace': approval['workspace'], 'task': approval['task'], 'epoch': 1,
            'plan_sha256': approval['plan_sha256'], 'input_sha256': approval['input_sha256'],
            'approval_sha256': expected_approval} or type(receipt['epoch']) is not int):
        raise ValueError('Registry claim does not bind the exact approved task')
    readonly(root)
    score = scorer(root, plan, approval, _sha(receipt_raw))
    if time.monotonic() - began >= 45:
        raise TimeoutError('Blind lease margin exhausted; no result emitted and interval remains consumed')
    # The scorer returns aggregates only. Keep it private and require a separate sealed publication flow.
    result = {'kind': 'PRIVATE_BLIND_REVIEW_ONLY', 'publishable': False, 'task': approval['task'],
              'claim_receipt_sha256': _sha(receipt_raw), 'review': score}
    if archive_dir is not None:
        _archive(archive_dir, receipt_raw, result)
    return result


def main(argv=None):
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('approval', type=Path)
    p.add_argument('frozen_plan', type=Path)
    p.add_argument('holdout_mount', type=Path)
    p.add_argument('--private-archive', type=Path,
                   help='New private directory to preserve claim bytes and aggregate for independent review')
    p.add_argument('--custody-declaration', type=Path, required=True)
    p.add_argument('--custody-signature', type=Path, required=True)
    p.add_argument('--custody-public-key', type=Path, required=True)
    a = p.parse_args(argv)
    try:
        result = run(a.approval, a.frozen_plan, a.holdout_mount, archive_dir=a.private_archive,
                     custody_files=(a.custody_declaration, a.custody_signature, a.custody_public_key))
        if a.private_archive is not None:
            print(json.dumps({'status': 'PRIVATE_BLIND_ARCHIVED', 'publishable': False}, sort_keys=True))
        else:
            print(json.dumps(result, sort_keys=True, allow_nan=False))
    except Exception as error:
        print(f'Private BLIND review unavailable ({type(error).__name__}); check restricted operator logs.',
              file=sys.stderr)
        return 2
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
