"""Prepare a frozen blind plan from the already produced development artifacts only."""
from __future__ import annotations

import argparse
import json
from pathlib import Path

from run_claimed_blind import _is_sha, _sha, _strict_json, RULE_FIELDS
from sweep_validation import _digest

MAX_DEV_ARTIFACT = 512 * 1024


def _snapshot(path):
    if path.is_symlink() or not path.is_file():
        raise ValueError('Expected a regular development artifact')
    with path.open('rb') as handle:
        data = handle.read(MAX_DEV_ARTIFACT + 1)
    if not 0 < len(data) <= MAX_DEV_ARTIFACT:
        raise ValueError('Development artifact size invalid')
    return data


def prepare(report, ledger, freeze_sha, holdout_digest, cost_digest, start_ms, end_ms, output):
    if not all(_is_sha(value) for value in (freeze_sha, holdout_digest, cost_digest)):
        raise ValueError('Need exact freeze, custodian dataset and cost SHA-256 digests')
    if not all(type(x) is int for x in (start_ms, end_ms)) or not 0 < start_ms < end_ms:
        raise ValueError('Invalid blind window')
    doc = _strict_json(_snapshot(report))
    if (not isinstance(doc, dict) or doc.get('classification') != 'TRAIN'
            or doc.get('scope') != 'DEVELOPMENT_OOS_ONLY' or doc.get('family') != 'sweep_reversal'):
        raise ValueError('Formal plan requires the sweep development report on TRAIN, not a synthetic result')
    dev_data = doc.get('dataset_sha256')
    if not _is_sha(dev_data) or holdout_digest == dev_data:
        raise ValueError('Blind data must be a distinct registered dataset')
    folds = doc.get('development_folds')
    entries = [_strict_json(row) for row in _snapshot(ledger).splitlines() if row.strip()]
    if not isinstance(folds, list) or not 2 <= len(folds) == len(entries) <= 12:
        raise ValueError('Development report and ledger disagree')
    selected = None
    last_oos_end = 0
    for fold, row in zip(folds, entries, strict=True):
        if not isinstance(fold, dict) or not isinstance(row, dict):
            raise ValueError('Malformed development freeze')
        saved = row.pop('freeze_sha256', None)
        window = row.get('fold')
        if (not _is_sha(saved) or _digest(row) != saved or saved != fold.get('freeze_sha256')
                or row.get('dataset_sha256') != dev_data or not isinstance(window, dict)
                or window != fold.get('fold') or type(window.get('test_start_ms')) is not int
                or type(window.get('test_end_ms')) is not int
                or not last_oos_end <= window['test_start_ms'] < window['test_end_ms']):
            raise ValueError('Development ledger SHA or ordered window mismatch')
        last_oos_end = window['test_end_ms']
        if saved == freeze_sha:
            if selected is not None or row.get('status') != 'RULE_FROZEN':
                raise ValueError('Ambiguous or unfrozen candidate')
            selected = row
    if start_ms < last_oos_end or selected is None:
        raise ValueError('Blind window overlaps development, or candidate freeze is missing')
    rule = selected.get('frozen_rule')
    if (not isinstance(rule, dict) or set(rule) != RULE_FIELDS
            or not all(_is_sha(selected.get(k)) for k in ('selection_sha256', 'strategy_sha256'))):
        raise ValueError('Invalid frozen candidate code or rule identity')
    result = {
        'schema': 1, 'kind': 'BLIND_FROZEN_SWEEP_PLAN', 'input_sha256': holdout_digest,
        'start_ms': start_ms, 'end_ms': end_ms, 'freeze_sha256': freeze_sha,
        'selection_sha256': selected['selection_sha256'], 'strategy_sha256': selected['strategy_sha256'],
        'cost_evidence_sha256': cost_digest, 'frozen_rule': rule,
    }
    raw = (json.dumps(result, sort_keys=True, indent=2, allow_nan=False) + '\n').encode()
    with output.open('xb') as handle:
        handle.write(raw)
    return _sha(raw)


def main(argv=None):
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('development_report', type=Path)
    p.add_argument('development_ledger', type=Path)
    p.add_argument('freeze_sha256')
    p.add_argument('custodian_dataset_sha256')
    p.add_argument('custodian_cost_evidence_sha256')
    p.add_argument('start_ms', type=int)
    p.add_argument('end_ms', type=int)
    p.add_argument('output_plan', type=Path)
    a = p.parse_args(argv)
    print(prepare(a.development_report, a.development_ledger, a.freeze_sha256, a.custodian_dataset_sha256,
                  a.custodian_cost_evidence_sha256, a.start_ms, a.end_ms, a.output_plan))
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
