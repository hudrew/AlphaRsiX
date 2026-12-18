"""Offline, bounded Stage 2 factor proposals. Never loads user-supplied code."""
import argparse
from functools import partial
from hashlib import sha256
from inspect import getsource
import json
from pathlib import Path
from uuid import uuid4

from alpharsix_research.factors.factor_harness import evaluate_factor, plugin_ema_trend_gate
from alpharsix_research.research_contracts import ALLOWED_CLASSIFICATIONS
from alpharsix_research.factors.trial_ledger import append_trial_log
from alpharsix_research.io_utils import read_json_utf8, sha256_file, sha256_text

REGISTRY_ID = 'ema-adx-grid/v1'
ADX_GRID = (25, 22, 28, 20, 30)
HORIZON = 'M5x3'
FROZEN_FILES = ('wide_meta.json', 'base_features.parquet', 'base_labels.parquet')


def _freeze_identity(wide_dir: Path, manifest_hash: str) -> str:
    expected = read_json_utf8(wide_dir / 'wide_checksums.json')
    if not isinstance(expected, dict) or set(expected) != set(FROZEN_FILES):
        raise ValueError('INVALID_WIDE_CHECKSUMS')
    actual = {name: sha256_file(wide_dir / name) for name in FROZEN_FILES}
    if actual != expected or actual['wide_meta.json'] != manifest_hash:
        raise ValueError('WIDE_CHECKSUM_MISMATCH')
    return sha256_text(json.dumps(actual, sort_keys=True))


def run(wide_dir: Path, trials_log: Path, budget: int) -> dict:
    if type(budget) is not int or not 1 <= budget <= len(ADX_GRID):
        raise ValueError(f'budget must be in 1..{len(ADX_GRID)}')
    wide_dir, trials_log = wide_dir.resolve(), trials_log.resolve()
    if trials_log.is_relative_to(wide_dir):
        raise ValueError('TRIALS_LOG_MUST_BE_OUTSIDE_WIDE_DIRECTORY')

    # Inspect only metadata until the classification gate has passed.
    meta_path = wide_dir / 'wide_meta.json'
    if meta_path.is_symlink():
        raise ValueError('WIDE_INPUT_MUST_BE_LOCAL_FILES')
    meta_text = meta_path.read_bytes()
    meta = json.loads(meta_text)
    classification = meta.get('classification')
    context = dict(workflow=REGISTRY_ID, classification=classification, trial_budget=budget, run_id=uuid4().hex)
    if classification not in ALLOWED_CLASSIFICATIONS:
        append_trial_log(trials_log, dict(context, outcome='REFUSED', reject_reason='HOLDOUT_ACCESS_FORBIDDEN'))
        raise PermissionError('HOLDOUT_ACCESS_FORBIDDEN')
    if HORIZON not in meta.get('horizons', []):
        raise ValueError('REQUIRED_HORIZON_NOT_AVAILABLE')
    if any((wide_dir / name).is_symlink() for name in (*FROZEN_FILES, 'wide_checksums.json')):
        raise ValueError('WIDE_INPUT_MUST_BE_LOCAL_FILES')
    context['input_id'] = _freeze_identity(wide_dir, sha256(meta_text).hexdigest())
    trials = [_trial(wide_dir, trials_log, context, index, threshold)
              for index, threshold in enumerate(ADX_GRID[:budget], 1)]
    # Historical records retain their as-logged p-values. This run's summary uses
    # the final ledger index so earlier rows don't get a smaller trial penalty.
    total_trials = trials[-1]['trial_record']['total_trials_n']
    for trial in trials:
        p = trial.get('best_raw_p')
        trial['exploratory_run_end_p'] = None if p is None else min(1.0, p * total_trials)
    return dict(context, disposition='HUMAN_REVIEW_ONLY', trials=trials)


def _trial(wide_dir, trials_log, context, ordinal, threshold):
    descriptor = dict(registry=REGISTRY_ID, adx_min=threshold, horizon=HORIZON)
    factor_id = sha256_text(json.dumps(descriptor, sort_keys=True))
    source = getsource(plugin_ema_trend_gate)
    identity = dict(context, ordinal=ordinal, factor_id=factor_id, parameters={'adx_min': threshold},
                    factor_name=f'ema_trend_gate/adx>{threshold}', horizon=HORIZON,
                    code_hash=sha256_text(source))
    try:
        result = evaluate_factor(wide_dir, partial(plugin_ema_trend_gate, adx_min=threshold),
                                 identity['factor_name'], horizon=HORIZON, parent_id='ema_trend_gate',
                                 source_code=source, require_causal_cutpoints=True)
    except Exception as exc:
        append_trial_log(trials_log, dict(identity, outcome='ERROR', error_type=type(exc).__name__))
        raise
    result.update(identity, outcome='REJECTED' if result['reject_reason'] else 'EVALUATED')
    ledger = {k: v for k, v in result.items() if k != 'results'}
    ledger['verdicts'] = {symbol: stats['verdict']['code']
                          for symbol, stats in result.get('results', {}).items()}
    ledger['verdict_reasons'] = {symbol: stats['verdict'].get('reasons', [])
                                 for symbol, stats in result.get('results', {}).items()}
    result['trial_record'] = append_trial_log(trials_log, ledger)
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('parquet_dir', type=Path)
    parser.add_argument('--budget', type=int, required=True)
    parser.add_argument('--trials-log', type=Path, required=True)
    parser.add_argument('--workflow', choices=(REGISTRY_ID, 'dsl-evolve/v2'), default=REGISTRY_ID)
    parser.add_argument('--proposer', choices=('mock', 'genetic', 'llm'), default='mock')
    parser.add_argument('--campaign-id')
    parser.add_argument('--seed', type=int, default=0)
    parser.add_argument('--peer-dir', type=Path, action='append', default=[])
    parser.add_argument('--window', type=Path)
    parser.add_argument('--output-dir', type=Path)
    parser.add_argument('--input-pin', action='append')
    parser.add_argument('--calibration', type=Path, action='append')
    args = parser.parse_args()
    try:
        if args.workflow == REGISTRY_ID:
            result = run(args.parquet_dir, args.trials_log, args.budget)
        else:
            from alpharsix_research.factors.evolution_input import ResearchWindow
            from alpharsix_research.factors.evolution_runner import run_v2
            if args.window is None or args.output_dir is None or args.campaign_id is None:
                parser.error('dsl-evolve/v2 requires --window, --output-dir and --campaign-id')
            result = run_v2(
                [args.parquet_dir, *args.peer_dir], args.trials_log, args.output_dir,
                ResearchWindow(**read_json_utf8(args.window)), campaign_id=args.campaign_id,
                budget=args.budget, proposer=args.proposer, seed=args.seed, pins=args.input_pin,
                calibrations=args.calibration,
            )
    except (OSError, ValueError, TypeError) as exc:
        parser.exit(1, f'{exc}\n')
    print(json.dumps(result, ensure_ascii=False, allow_nan=False, indent=2, sort_keys=True))


if __name__ == '__main__':
    main()
