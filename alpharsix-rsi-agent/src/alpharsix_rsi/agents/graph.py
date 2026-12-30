from __future__ import annotations

from collections.abc import Callable
from dataclasses import dataclass, field
from typing import Any, Literal, TypedDict

from alpharsix_rsi.agents.nodes.critic import evaluate_hypothesis_critic
from alpharsix_rsi.domain.policies import DEFAULT_MAX_COMPILE_RETRIES, DEFAULT_MAX_GUARDRAIL_RETRIES
from alpharsix_rsi.domain.schemas import BudgetCheckRequest, CriticReviewRequest, HypothesisSpec
from alpharsix_rsi.harness.guardrails.mql5_auditor import audit_mql5_slot_source
from alpharsix_rsi.harness.orchestration.budget import check_campaign_budget


class EvolutionGraphState(TypedDict, total=False):
    """Typed LangGraph-compatible evolution state contract aligned with Doc 19 §4.1."""

    campaign_id: str
    evolution_level: Literal["L1_SET", "L2_DSL", "L3_SLOT_CODE"]
    generation: int
    max_generations: int
    consecutive_no_improve: int
    total_trials_n: int
    best_fitness_score: float
    best_trial_id: str | None
    attribution_brief: dict[str, Any]
    retrieved_lessons: list[dict[str, str]]
    current_hypothesis: dict[str, Any] | None
    current_mutation: dict[str, Any] | None
    guardrail_retries: int
    compile_retries: int
    last_error_feedback: str | None
    current_eval_verdict: dict[str, Any] | None
    token_usage_total: int
    status: Literal["RUNNING", "COMPLETED", "EARLY_STOPPED", "BUDGET_EXCEEDED", "FAILED"]


@dataclass
class DualLoopTraceStep:
    generation: int
    guardrail_retries: int
    compile_retries: int
    critic_verdict: str
    final_status: str
    fitness_score: float | None = None
    note: str = ""
    proposal_id: str = ""
    artifact_sha256: str = ""
    prescreen_passed: bool | None = None


@dataclass
class DualLoopResult:
    final_status: str
    generations_run: int
    best_fitness_score: float
    steps: list[DualLoopTraceStep] = field(default_factory=list)


def run_dual_loop_evolution(
    *,
    max_generations: int,
    early_stop_patience: int,
    propose_fn: Callable[[int, int, str | None], tuple[HypothesisSpec, str]],
    compile_fn: Callable[[str, int], tuple[bool, str]] | None = None,
    eval_fn: Callable[[str, int], tuple[bool, float]] | None = None,
    initial_failed_lessons: list[dict[str, str]] | None = None,
    max_mutated_params: int = 3,
    mutated_param_count_fn: Callable[[], int] | None = None,
    causal_check_fn: Callable[[str, int], tuple[bool, str]] | None = None,
    prescreen_fn: Callable[[HypothesisSpec, str, int], tuple[bool, str]] | None = None,
    proposal_only: bool = False,
    candidate_id_fn: Callable[[], tuple[str, str]] | None = None,
) -> DualLoopResult:
    """
    Deterministic dual-loop orchestration (Doc 19 §4 & Doc 24 P0-B):
    - Inner loop 1: Guardrail static audit retry (<= 3)
    - Critic red-team review (always re-run on any regenerated candidate hash)
    - Explicit Stage-0 prescreen (distinct REJECTED_PRESCREEN, never disguised as compile failure)
    - When proposal_only=True: emits AWAITING_MT5_HARNESS with fitness_score=None without fake eval
    - When proposal_only=False: runs compile self-heal (with full re-audit & Critic re-review on
      every regenerated candidate), optional causal check, and eval_fn.
    """
    best_fitness = 0.0
    no_improve = 0
    failed_lessons: list[dict[str, str]] = [dict(item) for item in (initial_failed_lessons or [])]
    steps: list[DualLoopTraceStep] = []
    status = "RUNNING"

    def _current_ids() -> tuple[str, str]:
        return candidate_id_fn() if candidate_id_fn is not None else ("", "")

    def _review_critic(h: HypothesisSpec) -> tuple[bool, str]:
        mutated_count = mutated_param_count_fn() if mutated_param_count_fn is not None else 1
        critic = evaluate_hypothesis_critic(
            CriticReviewRequest(
                hypothesis=h,
                mutated_param_count=mutated_count,
                max_mutated_params=max_mutated_params,
                failed_lessons=failed_lessons,
            )
        )
        if critic.verdict == "REJECTED":
            return False, "; ".join(critic.reasons)
        return True, ""

    for gen in range(1, max_generations + 1):
        guard_retries = 0
        compile_retries = 0
        feedback: str | None = None
        source = ""
        hyp: HypothesisSpec | None = None

        # Inner Loop 1: Guardrail static audit
        guard_ok = False
        while guard_retries < DEFAULT_MAX_GUARDRAIL_RETRIES:
            hyp, source = propose_fn(gen, guard_retries, feedback)
            report = audit_mql5_slot_source(source)
            if report.passed:
                guard_ok = True
                break
            guard_retries += 1
            feedback = "; ".join(v.message for v in report.violations)

        pid, asha = _current_ids()

        if not guard_ok or hyp is None:
            no_improve += 1
            steps.append(
                DualLoopTraceStep(
                    gen,
                    guard_retries,
                    0,
                    "SKIPPED",
                    "REJECTED_GUARDRAIL",
                    note=feedback or "",
                    proposal_id=pid,
                    artifact_sha256=asha,
                )
            )
        else:
            critic_ok, critic_note = _review_critic(hyp)
            if not critic_ok:
                no_improve += 1
                steps.append(
                    DualLoopTraceStep(
                        gen,
                        guard_retries,
                        0,
                        "REJECTED",
                        "REJECTED_CRITIC",
                        note=critic_note,
                        proposal_id=pid,
                        artifact_sha256=asha,
                    )
                )
            else:
                # Explicit Stage-0 prescreen (strictly separate from compile / eval)
                prescreen_ok = True
                prescreen_note = ""
                if prescreen_fn is not None:
                    prescreen_ok, prescreen_note = prescreen_fn(hyp, source, gen)

                if not prescreen_ok:
                    no_improve += 1
                    steps.append(
                        DualLoopTraceStep(
                            gen,
                            guard_retries,
                            0,
                            "APPROVED",
                            "REJECTED_PRESCREEN",
                            fitness_score=None,
                            note=prescreen_note,
                            proposal_id=pid,
                            artifact_sha256=asha,
                            prescreen_passed=False,
                        )
                    )
                elif proposal_only:
                    # Audited proposal ready for isolated Windows MT5 Tester Harness (no fabricated score)
                    steps.append(
                        DualLoopTraceStep(
                            gen,
                            guard_retries,
                            0,
                            "APPROVED",
                            "AWAITING_MT5_HARNESS",
                            fitness_score=None,
                            note="Audited candidate ready for isolated MT5 Tester execution",
                            proposal_id=pid,
                            artifact_sha256=asha,
                            prescreen_passed=True,
                        )
                    )
                else:
                    # Inner Loop 2: Real compile self-heal with mandatory full re-audit & Critic re-review
                    compiled = False
                    compile_err = ""
                    regen_reject_status: str | None = None
                    regen_reject_note = ""
                    while compile_retries < DEFAULT_MAX_COMPILE_RETRIES:
                        ok, log_msg = (
                            compile_fn(source, compile_retries)
                            if compile_fn is not None
                            else (True, "NO_COMPILER")
                        )
                        if ok:
                            compiled = True
                            break
                        compile_retries += 1
                        compile_err = log_msg
                        if compile_retries >= DEFAULT_MAX_COMPILE_RETRIES:
                            break
                        # Regenerated candidate MUST NOT reuse prior hypothesis or prior Critic approval
                        hyp, source = propose_fn(gen, compile_retries, f"Compile error: {log_msg}")
                        pid, asha = _current_ids()
                        re_audit = audit_mql5_slot_source(source)
                        if not re_audit.passed:
                            regen_reject_status = "REJECTED_GUARDRAIL"
                            regen_reject_note = "; ".join(v.message for v in re_audit.violations)
                            break
                        re_critic_ok, re_critic_note = _review_critic(hyp)
                        if not re_critic_ok:
                            regen_reject_status = "REJECTED_CRITIC"
                            regen_reject_note = re_critic_note
                            break
                        if prescreen_fn is not None:
                            re_ps_ok, re_ps_note = prescreen_fn(hyp, source, gen)
                            if not re_ps_ok:
                                regen_reject_status = "REJECTED_PRESCREEN"
                                regen_reject_note = re_ps_note
                                break

                    if regen_reject_status is not None:
                        no_improve += 1
                        steps.append(
                            DualLoopTraceStep(
                                gen,
                                guard_retries,
                                compile_retries,
                                "REJECTED" if regen_reject_status == "REJECTED_CRITIC" else "SKIPPED",
                                regen_reject_status,
                                note=regen_reject_note,
                                proposal_id=pid,
                                artifact_sha256=asha,
                                prescreen_passed=False if regen_reject_status == "REJECTED_PRESCREEN" else None,
                            )
                        )
                    elif not compiled:
                        no_improve += 1
                        failed_lessons.append(
                            {
                                "target_slot": hyp.target_slot,
                                "summary_text": hyp.title,
                                "actionable_rule": hyp.proposed_change,
                            }
                        )
                        steps.append(
                            DualLoopTraceStep(
                                gen,
                                guard_retries,
                                compile_retries,
                                "APPROVED",
                                "FAILED_COMPILE",
                                note=compile_err,
                                proposal_id=pid,
                                artifact_sha256=asha,
                                prescreen_passed=True,
                            )
                        )
                    else:
                        causal_ok = True
                        causal_note = ""
                        if causal_check_fn is not None:
                            causal_ok, causal_note = causal_check_fn(source, gen)
                        if not causal_ok:
                            no_improve += 1
                            failed_lessons.append(
                                {
                                    "target_slot": hyp.target_slot,
                                    "summary_text": hyp.title,
                                    "actionable_rule": f"Causal check failed: {causal_note}",
                                }
                            )
                            steps.append(
                                DualLoopTraceStep(
                                    gen,
                                    guard_retries,
                                    compile_retries,
                                    "APPROVED",
                                    "REJECTED_GUARDRAIL",
                                    note=causal_note,
                                    proposal_id=pid,
                                    artifact_sha256=asha,
                                    prescreen_passed=True,
                                )
                            )
                        else:
                            passed_eval, fit = (
                                eval_fn(source, gen) if eval_fn is not None else (False, 0.0)
                            )
                            if passed_eval:
                                if fit > best_fitness:
                                    best_fitness = fit
                                    no_improve = 0
                                else:
                                    no_improve += 1
                                steps.append(
                                    DualLoopTraceStep(
                                        gen,
                                        guard_retries,
                                        compile_retries,
                                        "APPROVED",
                                        "PASSED",
                                        fitness_score=fit,
                                        proposal_id=pid,
                                        artifact_sha256=asha,
                                        prescreen_passed=True,
                                    )
                                )
                            else:
                                no_improve += 1
                                failed_lessons.append(
                                    {
                                        "target_slot": hyp.target_slot,
                                        "summary_text": hyp.title,
                                        "actionable_rule": hyp.proposed_change,
                                    }
                                )
                                steps.append(
                                    DualLoopTraceStep(
                                        gen,
                                        guard_retries,
                                        compile_retries,
                                        "APPROVED",
                                        "REJECTED_GATES",
                                        fitness_score=fit,
                                        proposal_id=pid,
                                        artifact_sha256=asha,
                                        prescreen_passed=True,
                                    )
                                )

        if not proposal_only:
            b = check_campaign_budget(
                BudgetCheckRequest(
                    current_generation=gen,
                    max_generations=max_generations,
                    consecutive_no_improve=no_improve,
                    early_stop_patience=early_stop_patience,
                )
            )
            if b.should_stop:
                status = b.status
                return DualLoopResult(status, gen, best_fitness, steps)

    if proposal_only:
        has_awaiting = any(s.final_status == "AWAITING_MT5_HARNESS" for s in steps)
        final_proposal_status = (
            "AWAITING_MT5_HARNESS"
            if has_awaiting
            else (steps[-1].final_status if steps else "COMPLETED")
        )
        return DualLoopResult(final_proposal_status, len(steps), best_fitness, steps)

    return DualLoopResult("COMPLETED", max_generations, best_fitness, steps)
