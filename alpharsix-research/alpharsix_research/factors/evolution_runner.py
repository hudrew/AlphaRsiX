"""Review-only DSL campaign. Search on TRAIN-internal fit; validation never feeds proposals."""
from collections import defaultdict
from dataclasses import dataclass
import json
from math import isfinite, log, sqrt
from pathlib import Path
from random import Random

from alpharsix_research.evaluation.deflated_sharpe import deflated_sharpe, sharpe
from alpharsix_research.factors.evolution_audit import AuditLog, WORKFLOW, digest, ledger_lock
from alpharsix_research.factors.evolution_input import FrozenSource, ResearchWindow, assemble, read_calibrations
from alpharsix_research.factors.evolution_judge import (
    BONFERRONI_ALPHA, COLUMNS, MIN_EVENTS, PermutationPlan, day_map, ensemble, max_rank_corr, score,
)
from alpharsix_research.factors.evolution_protocol import EvaluationReceipt, ProposalPacket, ReflectionLesson, propose_llm
from alpharsix_research.factors.formula_dsl import compile_formula
from alpharsix_research.factors.portfolio_combiner import combine_portfolio
from alpharsix_research.research_contracts import causal_perturbation_check

_FAMILIES = {
    'momentum': ('micro_delta_mid_30s_atr', 'quote_imbalance_10s'),
    'reversal': ('vwap_dev_atr', 'micro_pullback_30s'),
    'volatility': ('micro_tick_rate_z', 'micro_vol_pct'),
    'cross_symbol': ('xau_vs_fx_ret_spread', 'usd_sync_align'),
}
_TAGS = set(ReflectionLesson)
_SEED_HYPOTHESES = {
    'momentum': 'Recent directional repricing may persist beyond the spread.',
    'reversal': 'An extreme relative displacement may revert as liquidity refills.',
    'volatility': 'Changes in quote activity may identify stable executable opportunities.',
    'cross_symbol': 'Related markets may confirm price discovery.',
}
_DIRECTIONS = ('BOTH', 'LONG_ONLY', 'SHORT_ONLY')
_BOUNDS = (0.02, 0.05, 0.10, 0.15, 0.20, 0.30)


@dataclass
class Trial:
    packet: ProposalPacket
    formula: object
    factor_id: str
    fit: dict
    daily: dict
    values: dict
    trial_id: str
    tags: list


def _finite_number(n):
    return type(n) in (float, int) and isfinite(n)


def _threshold(packet):
    value = packet.params.get('threshold')
    if set(packet.params) != {'threshold'} or not _finite_number(value) or not 0.001 <= value <= 5.0:
        raise ValueError('Unsupported DSL threshold')
    return float(value)


def _family(ordinal, counts, rewards):
    options = list(_FAMILIES)
    if ordinal <= len(options):
        return options[ordinal - 1]
    if ordinal % 5 == 0:
        # Reserve at least every fifth local attempt for round-robin exploration.
        return options[(ordinal // 5 - 1) % len(options)]
    return max(options, key=lambda f: rewards[f] / counts[f] + sqrt(2 * log(ordinal) / counts[f]))


def _recent_family_attempts(trials, family, classification):
    out = []
    for row in reversed(trials):
        if (row.get('family') != family or row.get('classification') != classification
                or row.get('outcome') not in {'EVALUATED', 'REJECTED', 'ERROR'}):
            continue
        receipt = row.get('receipt')
        proposal = receipt.get('proposal') if isinstance(receipt, dict) else None
        proposal = proposal if isinstance(proposal, dict) and proposal.get('family') == family else {}
        tags = row.get('lesson_tags')
        tags = [t for t in tags if isinstance(t, str) and t in _TAGS] if isinstance(tags, list) else []
        out.append(dict(formula=proposal.get('dsl_formula'), direction_mode=proposal.get('direction_mode'),
                        lesson_tags=tags))
        if len(out) == 4:
            break
    return out[::-1]


def _proposal(campaign, ordinal, family, parents, proposer, rng, lessons, history=()):
    parent = parents.get(family)
    identity = dict(campaign_id=campaign, generation=ordinal, parent_trial_id=parent.trial_id if parent else None,
                    family=family)
    if proposer == 'llm':
        parent_formula = parent.packet.dsl_formula if parent is not None else None
        return propose_llm(**identity, columns=_FAMILIES[family], lessons=lessons, safe_columns=COLUMNS,
                           parent_formula=parent_formula, recent_attempts=history)
    cols = _FAMILIES[family]
    if proposer == 'genetic' and parent is not None and rng.random() < .65:
        threshold = max(.002, min(4.0, round(_threshold(parent.packet) * rng.choice((.85, 1.15)), 6)))
        formula = parent.packet.dsl_formula
        direction = rng.choice(_DIRECTIONS)
    else:
        col = cols[(ordinal // len(_FAMILIES)) % len(cols)] if proposer == 'mock' else rng.choice(cols)
        width = (2, 3, 5, 8)[(ordinal // len(_FAMILIES)) % 4] if proposer == 'mock' else rng.choice((2, 3, 5, 8))
        op = ('delta', 'ts_zscore')[(ordinal // 4) % 2] if proposer == 'mock' else rng.choice(('delta', 'ts_zscore', 'ema'))
        formula = f'{op}({col}, {width})'
        if family == 'reversal':
            formula = f'safe_div({formula}, -1)'
        threshold = _BOUNDS[(ordinal - 1) % len(_BOUNDS)] if proposer == 'mock' else rng.choice(_BOUNDS)
        direction = 'BOTH'
    return ProposalPacket(**identity, economic_hypothesis=_SEED_HYPOTHESES[family],
                          dsl_formula=formula, params={'threshold': threshold}, direction_mode=direction)


def _lessons(fit):
    tags = []
    positive = lambda x: x is not None and x > 0.0
    good = [m for m in fit.values() if m['trades'] >= MIN_EVENTS and positive(m['stress_mean_bps'])]
    if len(good) < 2 or len(good) != len(fit):
        tags.append(ReflectionLesson.FAIL_SINGLE_SYMBOL)
    if any(not positive(m['normal_mean_bps']) or not positive(m['stress_mean_bps']) for m in fit.values()):
        tags.append(ReflectionLesson.FAIL_STRESS_SLIPPAGE)
    if any(not positive(m['top5_trimmed_stress_bps']) for m in fit.values()):
        tags.append(ReflectionLesson.FAIL_TOP5_DEPENDENCY)
    return tags


def _merit(metrics):
    deficits = [v for m in metrics.values() for v in (
        m['normal_mean_bps'], m['stress_mean_bps'], m['delta_vs_momentum_bps'],
        m['delta_vs_session_bps'], m['neighborhood_min_stress_bps'],
        None if m['e_ratio'] is None else m['e_ratio'] - 1.12,
    )]
    if not deficits or any(v is None for v in deficits):
        return float('-inf')
    return min(deficits)


def _competent(metrics):
    return not _lessons(metrics) and _merit(metrics) > 0


def _register_attempt(ordinal, campaign, family, provider, parents, rng, train, audit, seen, tags, trial_sharpes, plan):
    trial_id = digest({'campaign_id': campaign, 'ordinal': ordinal})
    identity = dict(campaign_id=campaign, trial_id=trial_id, generation=ordinal, family=family)
    try:
        history = (_recent_family_attempts(audit.trials, family, audit.context['classification'])
                   if provider == 'llm' else ())
        packet = _proposal(campaign, ordinal, family, parents, provider, rng, tags, history)
        formula = compile_formula(packet.dsl_formula, COLUMNS)
        threshold = _threshold(packet)
        if formula.dof + len(packet.params) > 4:
            raise ValueError('CAMPAIGN_DOF_EXCEEDED')
    except (ValueError, RuntimeError) as exc:
        # No raw provider bodies, URLs, repr, file paths or credentials in audit.
        msg = str(exc)
        reason = msg if msg.isascii() and msg.replace('_', '').isalnum() and len(msg) <= 80 else 'PROPOSAL_REJECTED'
        tags = ([ReflectionLesson.FAIL_DOF_EXCEEDED] if 'DOF' in msg else
                [ReflectionLesson.FAIL_CAUSAL_LEAK] if reason.startswith(('STATIC_', 'INVALID_CAUSAL_')) else [])
        audit.append(identity | dict(outcome='REJECTED', reason=reason, lesson_tags=tags))
        return None, tags
    factor_id = digest({'ast': formula.factor_ast_hash, 'direction': packet.direction_mode, 'threshold': threshold})
    if factor_id in seen:
        audit.append(identity | dict(outcome='DUPLICATE', factor_id=factor_id))
        return None, []
    seen.add(factor_id)
    try:
        check = causal_perturbation_check(formula.evaluate, train[0], require_cutpoints=True)
        declared_symbols = set(r['instrument_id'] for r in train[0])
        if not check['passed'] or check['cutpoints_checked'] < 3 * len(declared_symbols):
            tag = ReflectionLesson.FAIL_CAUSAL_LEAK
            audit.append(identity | dict(outcome='REJECTED', reason='CAUSAL_TEST_FAILED',
                                         factor_id=factor_id, lesson_tags=[tag]))
            return None, [tag]
        fit, daily, values = score(train, formula, packet.direction_mode, threshold, plan=plan)
        lesson_tags = _lessons(fit)
        p = _worst_p(fit)
        if p is not None:
            correction = min(1.0, p * (audit.length + 1))
        else:
            correction = None
        fit_returns = ensemble(daily)
        estimate = sharpe(fit_returns)
        trial_sharpes.append(estimate)
        dsr = deflated_sharpe(fit_returns, trial_sharpes, total_attempts=audit.length + 1)
        receipt = EvaluationReceipt(packet, fit, audit.length + 1, dsr=dsr, corrected_p=correction)
        audit.append(identity | dict(outcome='EVALUATED', factor_id=factor_id, best_raw_p=p,
                                     period_sharpe=estimate, receipt=receipt.to_dict(),
                                     lesson_tags=lesson_tags))
    except Exception as exc:
        audit.append(identity | dict(outcome='ERROR', error_type=type(exc).__name__, factor_id=factor_id))
        raise
    return Trial(packet, formula, factor_id, fit, daily, values, trial_id, lesson_tags), lesson_tags


def _worst_p(rows):
    values = [x['raw_p'] for x in rows.values()]
    return max(values) if values and None not in values else None


def _freeze_json(path, obj):
    """Publish a new complete artifact, without overwriting earlier freezes."""
    import os
    from tempfile import NamedTemporaryFile
    path.parent.mkdir(parents=True, exist_ok=True)
    with NamedTemporaryFile(mode='w', encoding='utf-8', dir=path.parent, prefix='.route-a-',
                            delete=False) as f:
        tmp = Path(f.name)
        try:
            f.write(json.dumps(obj, ensure_ascii=False, allow_nan=False, sort_keys=True, indent=2) + '\n')
            f.flush()
            os.fsync(f.fileno())
            os.link(tmp, path)
        finally:
            tmp.unlink(missing_ok=True)


def _search(train, campaign, provider, budget, seed, audit, history, lesson_history, plan):
    rng = Random(seed)
    parents, counts, rewards, tested = {}, defaultdict(int), defaultdict(int), []
    tags = [tag for t in lesson_history[-16:] for tag in t.get('lesson_tags', []) if tag in _TAGS]
    # A new campaign may reassess the same formula on a new frozen scope, not for free.
    seen = {t['factor_id'] for t in history if t.get('outcome') == 'EVALUATED'}
    trial_sharpes = [t.get('period_sharpe') for t in history]
    for n in range(1, budget + 1):
        family = _family(n, counts, rewards)
        counts[family] += 1
        t, lesson = _register_attempt(n, campaign, family, provider, parents, rng, train, audit,
                                      seen, tags, trial_sharpes, plan)
        tags.extend(lesson)
        if t is not None:
            tested.append(t)
            if _merit(t.fit) > 0:
                rewards[family] += 1
            if family not in parents or _merit(t.fit) > _merit(parents[family].fit):
                parents[family] = t
    return tested, sorted(parents.values(), key=lambda t: (-_merit(t.fit), t.factor_id)), trial_sharpes


def _select(finalists, all_sharpes, total_n, fit_reflections=None):
    shortlist, used_scores = [], []
    for trial in finalists:
        if not _competent(trial.fit):
            continue
        fit_dsr = deflated_sharpe(ensemble(trial.daily), all_sharpes, total_attempts=total_n)
        p_fit = _worst_p(trial.fit)
        if fit_dsr is None or fit_dsr < .95 or p_fit is None or p_fit * total_n > BONFERRONI_ALPHA:
            continue
        corr = max_rank_corr(trial.values, used_scores)
        if corr is not None and corr >= .70:
            if fit_reflections is not None:
                fit_reflections.append(dict(family=trial.packet.family, tag=ReflectionLesson.FAIL_HIGH_CORR))
            continue
        shortlist.append((trial, fit_dsr, corr))
        used_scores.append(trial.values)
    return shortlist


def _validate_winners(shortlist, validation, all_sharpes, total_n, classification, *, plan=None):
    plan = plan or PermutationPlan(total_n)
    winners, reported = [], []
    for trial, fit_dsr, corr in shortlist:
        m, daily, _ = score(validation, trial.formula, trial.packet.direction_mode,
                            _threshold(trial.packet), plan=plan)
        p = _worst_p(m)
        adjusted = min(1.0, p * total_n) if p is not None else None
        val_dsr = deflated_sharpe(ensemble(daily), all_sharpes, total_attempts=total_n)
        receipt = EvaluationReceipt(trial.packet, m, total_n, dsr=val_dsr, corrected_p=adjusted).to_dict()
        receipt.update(fit_dsr=fit_dsr, max_rank_correlation=corr, factor_id=trial.factor_id,
                       validation='TRAIN_INTERNAL_FORWARD_ONLY')
        reported.append(receipt)
        if (classification != 'TRAIN' or not _competent(m) or adjusted is None or adjusted > BONFERRONI_ALPHA
                or val_dsr is None or val_dsr < .95 or set(m) != set(trial.fit)):
            continue
        winners.append((trial, daily, receipt))
    return winners, reported


def run_v2(inputs, trials_log, output_dir, window, *, campaign_id, budget, seed=0,
           proposer='mock', pins=None, calibrations=None):
    if type(budget) is not int or not 1 <= budget <= 1000 or type(seed) is not int:
        raise ValueError('Budget must be 1..1000 and seed must be an integer')
    if proposer not in {'mock', 'genetic', 'llm'} or not 1 <= len(inputs) <= 12:
        raise ValueError('Invalid proposer or number of research inputs')
    ProposalPacket(campaign_id, 0, None, 'momentum', _SEED_HYPOTHESES['momentum'],
                   'sign(m5_direction)', {'threshold': .05}, 'BOTH')
    if not isinstance(window, ResearchWindow):
        raise ValueError('Expected a predeclared UTC research window')
    originals = [Path(p) for p in inputs]
    output_input = Path(output_dir)
    output = output_input.resolve()
    log_path = Path(trials_log).absolute()
    if (any(output.is_relative_to(p.resolve()) or log_path.resolve().is_relative_to(p.resolve())
            or p.resolve().is_relative_to(output) for p in originals)
            or output_input.is_symlink() or log_path.is_symlink()):
        raise ValueError('Output and trial log must be outside the frozen inputs')
    with ledger_lock(log_path):
        audit = AuditLog(log_path, lock_held=True)
        if any(t['campaign_id'] == campaign_id for t in audit.trials):
            raise ValueError('Campaign ID is already logged; never overwrite a run')
        try:
            sources = [FrozenSource.inspect(p) for p in originals]
            classes = {s.meta['classification'] for s in sources}
            if len(classes) != 1:
                raise PermissionError('MIXED_INPUT_CLASSIFICATIONS')
        except PermissionError:
            audit.append(dict(campaign_id=campaign_id, outcome='REFUSED', reason='HOLDOUT_OR_MIXED_SCOPE'))
            raise
        classification = classes.pop()
        _refuse_reused_validation(audit, window, classification, campaign_id)
        n = len(sources)
        try:
            train, validation = assemble(sources, window, [None]*n if pins is None else pins,
                                         read_calibrations(calibrations, n))
        except PermissionError:
            audit.append(dict(campaign_id=campaign_id, outcome='REFUSED', reason='INPUT_CLASSIFICATION_DENIED'))
            raise
        except (OSError, ValueError) as exc:
            audit.append(dict(campaign_id=campaign_id, outcome='INVALID_INPUT', reason=type(exc).__name__))
            raise
        output.mkdir(parents=True, exist_ok=False)
        input_id = digest(sorted(s.digest for s in sources))
        evaluation_id = digest({'input_id': input_id, 'window': vars(window), 'workflow': WORKFLOW})
        history = [t for t in audit.trials if t.get('evaluation_id') == evaluation_id]
        lesson_history = [t for t in audit.trials if t.get('classification') == classification]
        audit.context = dict(input_id=input_id, evaluation_id=evaluation_id, classification=classification,
                             validation_start_ms=window.validation_start_ms,
                             validation_end_ms=window.validation_end_ms)
        before = audit.length
        # Predeclare resolution from the full ledger and budget, before any trial scores.
        plan = PermutationPlan(before + budget)
        audit.context['permutation_plan'] = plan.to_dict()
        tested, finalists, comparable = _search(
            train, campaign_id, proposer, budget, seed, audit, history, lesson_history, plan)
        trials = audit.trials[before:]
        fit_reflections = []
        shortlist = _select(finalists, comparable, audit.length, fit_reflections)
        _freeze_json(output / 'frozen_shortlist.json', dict(
            evaluation_id=evaluation_id, classification=classification, disposition='HUMAN_REVIEW_ONLY',
            candidates=[dict(factor_id=t.factor_id, proposal=t.packet.to_dict(), fit_dsr=dsr,
                             fit_max_rank_correlation=corr) for t, dsr, corr in shortlist]))
        winners, receipts = _validate_winners(shortlist, validation, comparable, audit.length, classification, plan=plan)
        sleeves = _export_winners(winners, train, validation, classification, output)
        if sleeves:
            report = combine_portfolio(sleeves, classification=classification,
                                       train_days=list(sleeves[0]['train_by_symbol'].values())[0],
                                       validation_days=list(sleeves[0]['validation_by_symbol'].values())[0])
        else:
            report = dict(schema=1, kind='PORTFOLIO_CANDIDATE', disposition='HUMAN_REVIEW_ONLY',
                          classification=classification, status='INSUFFICIENT_ORTHOGONAL_FACTORS', weights={})
        _freeze_json(output / 'portfolio_candidate.json', report)
        with (output / 'lessons_rag.jsonl').open('x', encoding='utf-8') as lessons_file:
            for lesson in fit_reflections:
                lessons_file.write(json.dumps(lesson) + '\n')
            for t in trials:
                for tag in t.get('lesson_tags', []):
                    if tag in _TAGS:
                        lessons_file.write(json.dumps(dict(family=t['family'], tag=tag)) + '\n')
        summary = dict(workflow=WORKFLOW, campaign_id=campaign_id, classification=classification,
                       disposition='HUMAN_REVIEW_ONLY', input_id=input_id,
                       status='DEVELOPMENT_ONLY' if sleeves else 'INSUFFICIENT_EVIDENCE',
                       evaluation_id=evaluation_id, attempts=len(trials), unique_evaluated=len(tested), cumulative_trials=audit.length,
                       ledger_head_sha256=audit.tail, permutation_plan=plan.to_dict(),
                       receipts=receipts, champion_count=len(sleeves))
        _freeze_json(output / 'campaign.json', summary)
        return summary


def _refuse_reused_validation(audit, window, classification, campaign_id):
    if classification != 'TRAIN':
        return
    used = [r for r in audit.trials if r.get('classification') == 'TRAIN']
    if any(window.validation_start_ms < r['validation_end_ms'] and
           r['validation_start_ms'] < window.validation_end_ms for r in used):
        audit.append(dict(campaign_id=campaign_id, outcome='REFUSED', reason='VALIDATION_WINDOW_ALREADY_USED'))
        raise ValueError('TRAIN validation window overlaps a prior campaign in this ledger')


def _export_winners(winners, train, validation, classification, output):
    sleeves = []
    for trial, daily, receipt in winners:
        sleeve = dict(factor_id=trial.factor_id, classification=classification,
                      train_by_symbol=day_map(trial.daily, train[2]), validation_by_symbol=day_map(daily, validation[2]))
        _freeze_json(output / 'champions' / (trial.factor_id + '.json'),
                     sleeve | {'receipt': receipt, 'review_tag': ReflectionLesson.PROMOTED_CANDIDATE,
                       'disposition': 'HUMAN_REVIEW_ONLY'})
        sleeves.append(sleeve)
    return sleeves
