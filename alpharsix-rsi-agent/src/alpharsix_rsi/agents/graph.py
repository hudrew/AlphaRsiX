from __future__ import annotations

from dataclasses import dataclass, field
from typing import Callable

from alpharsix_rsi.agents.nodes.critic import evaluate_hypothesis_critic
from alpharsix_rsi.domain.policies import DEFAULT_MAX_COMPILE_RETRIES, DEFAULT_MAX_GUARDRAIL_RETRIES
from alpharsix_rsi.domain.schemas import CriticReviewRequest, HypothesisSpec
from alpharsix_rsi.harness.guardrails.mql5_auditor import audit_mql5_slot_source
from alpharsix_rsi.harness.orchestration.budget import check_campaign_budget
from alpharsix_rsi.domain.schemas import BudgetCheckRequest


@dataclass
class DualLoopTraceStep:
    generation: int
    guardrail_retries: int
    compile_retries: int
    critic_verdict: str
    final_status: str
    fitness_score: float | None = None
    note: str = ""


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
    compile_fn: Callable[[str, int], tuple[bool, str]],
    eval_fn: Callable[[str, int], tuple[bool, float]],
) -> DualLoopResult:
    """
    Deterministic dual-loop orchestration (Doc 19 §4):
    - Inner loop 1: Guardrail static audit retry (<= 3)
    - Inner loop 2: MT5 compile self-heal retry (<= 3)
    - Outer loop: Critic -> Eval -> Memory -> Budget/Early-stop
    """
    best_fitness = 0.0
    no_improve = 0
    failed_lessons: list[dict[str, str]] = []
    steps: list[DualLoopTraceStep] = []
    status = "RUNNING"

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

        if not guard_ok or hyp is None:
            no_improve += 1
            steps.append(DualLoopTraceStep(gen, guard_retries, 0, "SKIPPED", "REJECTED_GUARDRAIL", note=feedback or ""))
            continue

        # Critic red-team gate
        critic = evaluate_hypothesis_critic(
            CriticReviewRequest(hypothesis=hyp, mutated_param_count=1, failed_lessons=failed_lessons)
        )
        if critic.verdict == "REJECTED":
            no_improve += 1
            steps.append(
                DualLoopTraceStep(gen, guard_retries, 0, "REJECTED", "REJECTED_CRITIC", note="; ".join(critic.reasons))
            )
            continue

        # Inner Loop 2: Compile self-heal
        compiled = False
        compile_err = ""
        while compile_retries < DEFAULT_MAX_COMPILE_RETRIES:
            ok, log_msg = compile_fn(source, compile_retries)
            if ok:
                compiled = True
                break
            compile_retries += 1
            compile_err = log_msg
            _, source = propose_fn(gen, compile_retries, f"Compile error: {log_msg}")
            if not audit_mql5_slot_source(source).passed:
                break

        if not compiled:
            no_improve += 1
            failed_lessons.append({"target_slot": hyp.target_slot, "summary_text": hyp.title, "actionable_rule": hyp.proposed_change})
            steps.append(DualLoopTraceStep(gen, guard_retries, compile_retries, "APPROVED", "FAILED_COMPILE", note=compile_err))
            continue

        passed_eval, fit = eval_fn(source, gen)
        if passed_eval and fit > best_fitness:
            best_fitness = fit
            no_improve = 0
            steps.append(DualLoopTraceStep(gen, guard_retries, compile_retries, "APPROVED", "PASSED", fitness_score=fit))
        else:
            no_improve += 1
            failed_lessons.append({"target_slot": hyp.target_slot, "summary_text": hyp.title, "actionable_rule": hyp.proposed_change})
            steps.append(DualLoopTraceStep(gen, guard_retries, compile_retries, "APPROVED", "REJECTED_GATES", fitness_score=fit))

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

    return DualLoopResult("COMPLETED", max_generations, best_fitness, steps)
