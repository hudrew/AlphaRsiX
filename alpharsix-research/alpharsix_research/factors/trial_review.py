"""Read-only review of the local offline factor ledger. Does not load research datasets."""
import argparse
from collections import Counter
import json
from pathlib import Path
import re

_SHA256 = re.compile(r'[0-9a-f]{64}')
_RUN_ID = re.compile(r'[0-9a-f]{32}')
_MAX_LINE = 1_048_576
_MAX_ROWS = 100_000
_OUTCOMES = {'REFUSED', 'ERROR', 'REJECTED', 'EVALUATED'}


def _hash(value):
    return isinstance(value, str) and _SHA256.fullmatch(value) is not None


def _small_text(value):
    return isinstance(value, str) and 0 < len(value) <= 128 and value.isprintable()


def _inc(counts, key):
    counts[key] = counts.get(key, 0) + 1


def _reject_json_constant(value):
    raise ValueError(f'invalid JSON numeric constant: {value}')


def review(log_path: Path, input_id: str | None = None) -> dict:
    if input_id is not None and not _hash(input_id):
        raise ValueError('input_id must be a lowercase SHA-256')
    seen = selected = ignored = legacy = 0
    outcomes, reasons, candidates, runs = {}, {}, {}, {}
    with Path(log_path).open('rb') as stream:
        while raw := stream.readline(_MAX_LINE + 1):
            if len(raw) > _MAX_LINE or not raw.endswith(b'\n'):
                raise ValueError('oversized or incomplete ledger row; retry after the writer finishes')
            if not raw.strip():
                continue
            seen += 1
            if seen > _MAX_ROWS:
                raise ValueError('trial review row limit exceeded')
            row = json.loads(raw, parse_constant=_reject_json_constant)
            if (not isinstance(row, dict) or type(row.get('trial_index')) is not int
                    or row['trial_index'] != seen or type(row.get('total_trials_n')) is not int
                    or row['total_trials_n'] != seen):
                raise ValueError(f'inconsistent ledger sequence at record {seen}')
            if not isinstance(row.get('workflow'), str):
                # The general factor harness can share the ledger's cumulative penalty. It is not an evolve run.
                ignored += 1
                continue
            outcome = row.get('outcome')
            if not isinstance(outcome, str) or outcome not in _OUTCOMES:
                raise ValueError(f'invalid offline outcome at record {seen}')
            dataset = row.get('input_id')
            if outcome != 'REFUSED' and not _hash(dataset):
                raise ValueError(f'missing frozen input identity at record {seen}')
            if input_id is not None and dataset != input_id:
                continue
            selected += 1
            _inc(outcomes, outcome)
            reason = row.get('error_type') if outcome == 'ERROR' else row.get('reject_reason')
            if _small_text(reason):
                _inc(reasons, f'{outcome}:{reason}')
            verdicts = row.get('verdicts', {})
            if not isinstance(verdicts, dict) or any(not _small_text(k) or not _small_text(v) for k, v in verdicts.items()):
                raise ValueError(f'invalid offline verdict at record {seen}')
            details = row.get('verdict_reasons', {})
            if (not isinstance(details, dict) or not details.keys() <= verdicts.keys()
                    or any(not isinstance(items, list) or any(not _small_text(item) for item in items)
                           for items in details.values())):
                raise ValueError(f'invalid offline verdict reasons at record {seen}')
            for symbol, verdict in verdicts.items():
                if verdict != 'PASSED':
                    _inc(reasons, f'VERDICT:{verdict}')
                for item in set(details.get(symbol, [])):
                    _inc(reasons, f'DETAIL:{item}')
            rid = row.get('run_id')
            if rid is None:
                legacy += 1
            else:
                if not isinstance(rid, str) or not _RUN_ID.fullmatch(rid):
                    raise ValueError(f'invalid run identity at record {seen}')
                budget = row.get('trial_budget')
                if type(budget) is not int or not 1 <= budget <= 100:
                    raise ValueError(f'invalid run budget at record {seen}')
                run = runs.setdefault(rid, {'input_id': dataset, 'workflow': row['workflow'], 'budget': budget,
                                            'trials': 0, 'errors': 0, 'refused': False})
                if (run['input_id'], run['workflow'], run['budget']) != (dataset, row['workflow'], budget):
                    raise ValueError(f'mixed experiment identity at record {seen}')
                if outcome == 'REFUSED':
                    if run['refused'] or run['trials'] != 0:
                        raise ValueError(f'mixed refused and executed run at record {seen}')
                    run['refused'] = True
                else:
                    ordinal = row.get('ordinal')
                    if (run['refused'] or run['errors'] != 0 or type(ordinal) is not int
                            or ordinal != run['trials'] + 1 or ordinal > budget):
                        raise ValueError(f'inconsistent run sequence at record {seen}')
                    run['trials'] += 1
                    run['errors'] += (outcome == 'ERROR')
            if outcome == 'REFUSED':
                continue
            factor, code = row.get('factor_id'), row.get('code_hash')
            if not _hash(factor) or (code is not None and not _hash(code)):
                raise ValueError(f'invalid factor identity at record {seen}')
            # Prior evaluator errors lacked code_hash. Do not count them as repeats of a known code version.
            key = (dataset, factor, code or '')
            group = candidates.setdefault(key, {'attempts': 0, 'outcomes': {}, 'verdicts': {}, 'reasons': {},
                                                 'first_trial': seen, 'last_trial': seen})
            group['attempts'] += 1
            group['last_trial'] = seen
            _inc(group['outcomes'], outcome)
            if _small_text(reason):
                _inc(group['reasons'], reason)
            for symbol, verdict in verdicts.items():
                _inc(group['verdicts'].setdefault(symbol, {}), verdict)
                for item in set(details.get(symbol, [])):
                    _inc(group['reasons'], item)

    for run in runs.values():
        run['state'] = ('REFUSED' if run.pop('refused') else 'ABORTED' if run['errors'] else
                        'COMPLETE' if run['trials'] == run['budget'] else 'INCOMPLETE')
    return {'disposition': 'HUMAN_REVIEW_ONLY', 'ledger_records': seen, 'selected_records': selected,
            'other_workflow_records': ignored, 'legacy_records_without_run_id': legacy,
            'outcomes': outcomes, 'reasons': reasons,
            'run_states': dict(Counter(run['state'] for run in runs.values())), 'runs': runs,
            'candidates': [dict(candidates[k], input_id=k[0], factor_id=k[1], code_hash=k[2] or None)
                           for k in sorted(candidates)]}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('trials_log', type=Path)
    parser.add_argument('--input-id', help='Only show results for this frozen input SHA-256')
    args = parser.parse_args()
    try:
        result = review(args.trials_log, args.input_id)
    except (OSError, ValueError) as exc:
        parser.exit(1, f'{exc}\n')
    print(json.dumps(result, ensure_ascii=False, allow_nan=False, indent=2, sort_keys=True))


if __name__ == '__main__':
    main()
