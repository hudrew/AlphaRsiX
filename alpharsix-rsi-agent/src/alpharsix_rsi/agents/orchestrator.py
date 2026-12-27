from __future__ import annotations

from dataclasses import dataclass, field

from alpharsix_rsi.agents.graph import run_dual_loop_evolution
from alpharsix_rsi.agents.mutators import (
    DEFAULT_MUTATOR_REGISTRY,
    MutationContext,
    MutationResult,
    MutatorRegistry,
)
from alpharsix_rsi.agents.nodes.reflector import reflect_trial_outcome
from alpharsix_rsi.agents.nodes.strategist import propose_strategy_hypothesis
from alpharsix_rsi.config import Settings
from alpharsix_rsi.domain.schemas import (
    DualLoopRunRequest,
    DualLoopRunResponse,
    DualLoopTraceItem,
    HypothesisSpec,
    L2PrescreenRequest,
    L3PrescreenRequest,
)
from alpharsix_rsi.harness.context.holdout_guard import assert_not_holdout
from alpharsix_rsi.harness.verification.prescreen import prescreen_l2_dsl, prescreen_l3_exit


@dataclass
class _LoopSessionState:
    artifact_content: str
    diff_text: str = "; no diff"
    artifact_sha256: str = ""
    mutated_count: int = 1
    mutated_keys: list[str] = field(default_factory=list)
    mutated_params: dict[str, object] = field(default_factory=dict)
    hypothesis: dict[str, object] = field(default_factory=dict)
    prescreen_report: dict[str, object] | None = None
    prescreen_passed: bool = True
    trace_sha256: str = ""
    token_usage: int = 0
    llm_used: bool = False
    provider: str = "mock"
    model: str = "deterministic-strategist-v1"
    search_engine: str = "deterministic-sweep"


def execute_dual_loop_request(
    req: DualLoopRunRequest,
    *,
    settings: Settings | None = None,
    mutator_registry: MutatorRegistry = DEFAULT_MUTATOR_REGISTRY,
) -> DualLoopRunResponse:
    """Orchestrate a bounded dual-loop candidate generation pass using pluggable StrategyMutators."""
    assert_not_holdout(req.dataset_role)

    proposal_type = mutator_registry.normalize_level(req.evolution_level)
    mutator = mutator_registry.get(proposal_type)
    state = _LoopSessionState(artifact_content=req.base_set_content)

    def _propose(gen: int, retry_idx: int, feedback: str | None) -> tuple[HypothesisSpec, str]:
        eff_gen = req.current_generation + gen + retry_idx
        strat = propose_strategy_hypothesis(
            symbol=req.symbol,
            evolution_level=proposal_type,
            generation=eff_gen,
            feedback=feedback,
            compile_error_feedback=req.compile_error_feedback if retry_idx == 0 else None,
            compile_retry_count=req.compile_retry_count,
            seed_diagnosis=req.seed_diagnosis,
            past_trials=req.past_trials,
            failed_lessons=req.failed_lessons,
            l2_dsl_context=req.l2_dsl_context,
            l3_slot_context=req.l3_slot_context,
            prescreen_snapshots=req.prescreen_snapshots,
            explicit_hypothesis=req.hypothesis,
            explicit_l2_dsl=req.l2_dsl,
            explicit_l3_exit=req.l3_exit,
            settings=settings,
            provider=req.provider,
            role_models=req.role_models,
        )
        hyp = strat.hypothesis
        state.hypothesis = hyp.model_dump()
        state.trace_sha256 = strat.trace_sha256
        state.token_usage += strat.token_usage
        state.llm_used = state.llm_used or strat.llm_used
        state.provider = strat.provider
        state.model = strat.model

        mut_res: MutationResult = mutator.mutate(
            MutationContext(
                symbol=req.symbol,
                dataset_role=req.dataset_role,
                generation=eff_gen,
                base_set_content=req.base_set_content,
                param_bounds=req.param_bounds,
                max_mutated_params=req.max_mutated_params,
                hypothesis=hyp,
                past_trials=req.past_trials,
                l2_dsl=strat.l2_dsl,
                l3_exit=strat.l3_exit,
            )
        )
        state.artifact_content = mut_res.artifact_content
        state.diff_text = mut_res.diff_text
        state.artifact_sha256 = mut_res.artifact_sha256
        state.mutated_count = mut_res.mutated_count
        state.mutated_keys = mut_res.mutated_keys
        state.mutated_params = dict(mut_res.mutated_params)
        state.search_engine = mut_res.search_engine

        if proposal_type == "L2_DSL" and strat.l2_dsl is not None and len(req.prescreen_snapshots) >= 10:
            ps = prescreen_l2_dsl(
                L2PrescreenRequest(
                    snapshots=req.prescreen_snapshots,
                    l2_dsl=strat.l2_dsl,
                )
            )
            state.prescreen_report = ps.model_dump()
            state.prescreen_passed = ps.passed
        elif proposal_type == "L3_SLOT_CODE" and strat.l3_exit is not None and len(req.prescreen_snapshots) >= 10:
            ps3 = prescreen_l3_exit(
                L3PrescreenRequest(
                    snapshots=req.prescreen_snapshots,
                    l3_exit=strat.l3_exit,
                )
            )
            state.prescreen_report = ps3.model_dump()
            state.prescreen_passed = ps3.passed
        else:
            state.prescreen_report = None
            state.prescreen_passed = True
        return hyp, mut_res.audit_source

    def _compile_stub(_source: str, _retry_idx: int) -> tuple[bool, str]:
        if not state.prescreen_passed and state.prescreen_report is not None:
            return False, f"Stage0_Prescreen_Rejected: {state.prescreen_report.get('reason', '')}"
        # Actual compilation is strictly delegated to isolated Windows MT5 Tester Harness.
        return True, "DELEGATED_TO_MT5_HARNESS"

    def _eval_stub(_source: str, _gen: int) -> tuple[bool, float]:
        # Never fabricate passing Tester metrics; require real MT5 Tester evidence.
        return False, 0.0

    result = run_dual_loop_evolution(
        max_generations=req.max_generations,
        early_stop_patience=req.early_stop_patience,
        propose_fn=_propose,
        compile_fn=_compile_stub,
        eval_fn=_eval_stub,
        initial_failed_lessons=req.failed_lessons,
        max_mutated_params=req.max_mutated_params,
        mutated_param_count_fn=lambda: state.mutated_count,
    )

    for step in result.steps:
        if step.final_status in ("REJECTED_GUARDRAIL", "REJECTED_CRITIC", "FAILED_COMPILE"):
            reflected = reflect_trial_outcome(
                target_slot=proposal_type,
                final_verdict=step.final_status,
                reject_code=step.final_status,
                reject_detail=step.note,
                proposed_change=str(state.hypothesis.get("proposed_change", "")),
                settings=settings,
                provider=req.provider,
                role_models=req.role_models,
            )
            state.token_usage += reflected.token_usage

    trace = [
        DualLoopTraceItem(
            generation=req.current_generation + s.generation,
            guardrail_retries=s.guardrail_retries,
            compile_retries=s.compile_retries,
            critic_verdict=s.critic_verdict,
            final_status="AWAITING_MT5_HARNESS" if s.final_status == "REJECTED_GATES" else s.final_status,
            fitness_score=s.fitness_score,
            note=s.note or "Audited candidate ready for isolated MT5 Tester execution",
        )
        for s in result.steps
    ]
    has_candidate = any(t.final_status == "AWAITING_MT5_HARNESS" for t in trace)
    final_status = "AWAITING_MT5_HARNESS" if has_candidate else result.final_status
    return DualLoopRunResponse(
        final_status=final_status,
        generations_run=result.generations_run,
        best_fitness_score=result.best_fitness_score,
        proposed_mutation_type=proposal_type,
        proposed_artifact_content=state.artifact_content,
        proposed_diff_text=state.diff_text,
        artifact_sha256=state.artifact_sha256,
        mutated_param_keys=state.mutated_keys,
        mutated_params=state.mutated_params,
        hypothesis=state.hypothesis,
        prescreen_report=state.prescreen_report,
        token_usage=state.token_usage,
        llm_used=state.llm_used,
        provider=state.provider,
        model=state.model,
        llm_trace_sha256=state.trace_sha256,
        search_engine=state.search_engine,
        awaiting_mt5_harness=has_candidate,
        steps=trace,
    )
