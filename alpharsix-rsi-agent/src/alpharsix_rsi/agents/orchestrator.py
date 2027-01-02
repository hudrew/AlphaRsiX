from __future__ import annotations

import hashlib
import json
import time
import uuid
from dataclasses import dataclass, field

from alpharsix_rsi.agents.graph import run_dual_loop_evolution
from alpharsix_rsi.agents.mutators import (
    DEFAULT_MUTATOR_REGISTRY,
    MutationContext,
    MutationResult,
    MutatorRegistry,
)
from alpharsix_rsi.agents.nodes.reflector import reflect_trial_outcome
from alpharsix_rsi.agents.nodes.strategist import PROMPT_VERSION, propose_strategy_hypothesis
from alpharsix_rsi.config import Settings
from alpharsix_rsi.domain.schemas import (
    CandidateProposalRecord,
    DualLoopRunRequest,
    DualLoopRunResponse,
    DualLoopTraceItem,
    HypothesisSpec,
    L2PrescreenRequest,
    L3PrescreenRequest,
)
from alpharsix_rsi.harness.context.holdout_guard import assert_not_holdout
from alpharsix_rsi.harness.verification.prescreen import prescreen_l2_dsl, prescreen_l3_exit


def compute_candidate_experiment_fingerprint(
    req: DualLoopRunRequest,
    *,
    mutation_type: str,
    artifact_sha256: str,
) -> str:
    """Full experiment fingerprint (Doc 24 P2): binds strategy version, effective artifact, dataset, cost, and policy."""
    payload: dict[str, object] = {
        "schema": "alpha-rsi-experiment-fp-v1",
        "symbol": req.symbol.strip().upper(),
        "dataset_role": req.dataset_role.strip().upper(),
        "mutation_type": mutation_type,
        "strategy_version_id": req.strategy_version_id or "",
        "manifest_sha256": req.manifest_sha256 or "",
        "base_set_sha256": req.base_set_sha256 or "",
        "search_space_sha256": req.search_space_sha256 or "",
        "policy_sha256": req.policy_sha256 or "",
        "dataset_version_sha256": req.dataset_version_sha256 or "",
        "cost_model_sha256": req.cost_model_sha256 or "",
        "artifact_sha256": artifact_sha256,
    }
    if req.timeframe and req.timeframe.strip():
        payload["timeframe"] = req.timeframe.strip().upper()
    if req.target_param_keys:
        payload["target_param_keys"] = sorted(req.target_param_keys)
    raw = json.dumps(payload, sort_keys=True, separators=(",", ":"))
    return hashlib.sha256(raw.encode("utf-8")).hexdigest()


def _detect_duplicate_past_trial(
    past_trials: list[dict[str, object]],
    *,
    artifact_sha256: str,
    mutated_params: dict[str, object],
) -> bool:
    norm_params = {
        str(k): round(float(v), 4)
        for k, v in sorted(mutated_params.items())
        if isinstance(v, (int, float)) and not isinstance(v, bool)
    }
    for tr in past_trials:
        past_sha = str(tr.get("artifact_sha256") or "").strip().lower()
        if past_sha and artifact_sha256 and past_sha == artifact_sha256.lower():
            return True
        p = tr.get("params")
        if norm_params and isinstance(p, dict):
            past_norm = {
                str(k): round(float(v), 4)
                for k, v in sorted(p.items())
                if isinstance(v, (int, float)) and not isinstance(v, bool)
            }
            if past_norm == norm_params:
                return True
    return False


@dataclass
class _FrozenCandidateState:
    current_proposal_id: str = ""
    current_artifact_sha256: str = ""
    current_mutated_count: int = 1
    current_prescreen_passed: bool = True
    current_prescreen_reason: str = ""
    total_token_usage: int = 0
    strategist_ms: float = 0.0
    mutation_ms: float = 0.0
    prescreen_ms: float = 0.0
    by_proposal_id: dict[str, CandidateProposalRecord] = field(default_factory=dict)
    ordered_ids: list[str] = field(default_factory=list)


def execute_dual_loop_request(
    req: DualLoopRunRequest,
    *,
    settings: Settings | None = None,
    mutator_registry: MutatorRegistry = DEFAULT_MUTATOR_REGISTRY,
) -> DualLoopRunResponse:
    """Orchestrate a bounded proposal-only dual-loop pass with frozen per-candidate identity (Doc 24 P0-B)."""
    assert_not_holdout(req.dataset_role)
    t_total_start = time.perf_counter()

    proposal_type = mutator_registry.normalize_level(req.evolution_level)
    mutator = mutator_registry.get(proposal_type)
    state = _FrozenCandidateState()

    def _propose(gen: int, retry_idx: int, feedback: str | None) -> tuple[HypothesisSpec, str]:
        eff_gen = req.current_generation + gen + retry_idx
        t0 = time.perf_counter()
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
            timeframe=req.timeframe,
            target_param_keys=req.target_param_keys,
            research_prompt=req.research_prompt,
            research_mode=req.research_mode,
        )
        state.strategist_ms += (time.perf_counter() - t0) * 1000.0
        state.total_token_usage += strat.token_usage
        hyp = strat.hypothesis

        t1 = time.perf_counter()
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
                timeframe=req.timeframe,
                target_param_keys=list(req.target_param_keys),
                research_prompt=req.research_prompt,
                l1_param_targets=dict(strat.l1_param_targets),
            )
        )
        state.mutation_ms += (time.perf_counter() - t1) * 1000.0

        t2 = time.perf_counter()
        prescreen_report: dict[str, object] | None = None
        prescreen_passed = True
        prescreen_reason = ""
        if proposal_type == "L2_DSL" and strat.l2_dsl is not None and len(req.prescreen_snapshots) >= 10:
            ps = prescreen_l2_dsl(
                L2PrescreenRequest(
                    snapshots=req.prescreen_snapshots,
                    l2_dsl=strat.l2_dsl,
                )
            )
            prescreen_report = ps.model_dump()
            prescreen_passed = ps.passed
            prescreen_reason = ps.reason
        elif proposal_type == "L3_SLOT_CODE" and strat.l3_exit is not None and len(req.prescreen_snapshots) >= 10:
            ps3 = prescreen_l3_exit(
                L3PrescreenRequest(
                    snapshots=req.prescreen_snapshots,
                    l3_exit=strat.l3_exit,
                )
            )
            prescreen_report = ps3.model_dump()
            prescreen_passed = ps3.passed
            prescreen_reason = ps3.reason
        state.prescreen_ms += (time.perf_counter() - t2) * 1000.0

        proposal_id = f"prop_{uuid.uuid4().hex[:12]}"
        cand_fp = compute_candidate_experiment_fingerprint(
            req,
            mutation_type=proposal_type,
            artifact_sha256=mut_res.artifact_sha256,
        )
        is_dup = _detect_duplicate_past_trial(
            req.past_trials,
            artifact_sha256=mut_res.artifact_sha256,
            mutated_params=dict(mut_res.mutated_params),
        )
        frozen_rec = CandidateProposalRecord(
            proposal_id=proposal_id,
            generation=eff_gen,
            mutation_type=proposal_type,
            artifact_content=mut_res.artifact_content,
            diff_text=mut_res.diff_text,
            artifact_sha256=mut_res.artifact_sha256,
            candidate_fingerprint=cand_fp,
            duplicate_of_past_trial=is_dup,
            mutated_param_keys=list(mut_res.mutated_keys),
            mutated_params=dict(mut_res.mutated_params),
            hypothesis=hyp.model_dump(),
            prescreen_report=prescreen_report,
            final_status="PROPOSED",
            search_engine=mut_res.search_engine,
            llm_used=strat.llm_used,
            provider=strat.provider,
            model=strat.model,
            llm_error_kind=strat.llm_error_kind,
            fallback_reason=strat.fallback_reason,
            llm_trace_sha256=strat.trace_sha256,
        )
        state.by_proposal_id[proposal_id] = frozen_rec
        state.ordered_ids.append(proposal_id)
        state.current_proposal_id = proposal_id
        state.current_artifact_sha256 = mut_res.artifact_sha256
        state.current_mutated_count = mut_res.mutated_count
        state.current_prescreen_passed = prescreen_passed
        state.current_prescreen_reason = prescreen_reason
        return hyp, mut_res.audit_source

    def _prescreen(_hyp: HypothesisSpec, _source: str, _gen: int) -> tuple[bool, str]:
        if not state.current_prescreen_passed:
            return False, f"Stage0_Prescreen_Rejected: {state.current_prescreen_reason}"
        return True, ""

    result = run_dual_loop_evolution(
        max_generations=req.max_generations,
        early_stop_patience=req.early_stop_patience,
        propose_fn=_propose,
        prescreen_fn=_prescreen,
        proposal_only=True,
        initial_failed_lessons=req.failed_lessons,
        max_mutated_params=req.max_mutated_params,
        mutated_param_count_fn=lambda: state.current_mutated_count,
        candidate_id_fn=lambda: (state.current_proposal_id, state.current_artifact_sha256),
    )

    # Bind each step's final status back onto its exact frozen CandidateProposalRecord
    finalized_candidates: list[CandidateProposalRecord] = []
    step_by_pid: dict[str, str] = {}
    for step in result.steps:
        if step.proposal_id:
            step_by_pid[step.proposal_id] = step.final_status
        if step.final_status in ("REJECTED_GUARDRAIL", "REJECTED_CRITIC", "REJECTED_PRESCREEN", "FAILED_COMPILE"):
            rec = state.by_proposal_id.get(step.proposal_id)
            proposed_change = str(rec.hypothesis.get("proposed_change", "")) if rec is not None else ""
            reflected = reflect_trial_outcome(
                target_slot=proposal_type,
                final_verdict=step.final_status,
                reject_code=step.final_status,
                reject_detail=step.note,
                proposed_change=proposed_change,
                settings=settings,
                provider=req.provider,
                role_models=req.role_models,
            )
            state.total_token_usage += reflected.token_usage

    for pid in state.ordered_ids:
        rec = state.by_proposal_id[pid]
        if pid in step_by_pid:
            rec = rec.model_copy(update={"final_status": step_by_pid[pid]})
            state.by_proposal_id[pid] = rec
        finalized_candidates.append(rec)

    trace = [
        DualLoopTraceItem(
            generation=req.current_generation + s.generation,
            guardrail_retries=s.guardrail_retries,
            compile_retries=s.compile_retries,
            critic_verdict=s.critic_verdict,
            final_status=s.final_status,
            fitness_score=s.fitness_score,
            note=s.note,
            proposal_id=s.proposal_id,
            artifact_sha256=s.artifact_sha256,
            prescreen_passed=s.prescreen_passed,
        )
        for s in result.steps
    ]

    # Select the exact frozen candidate that is AWAITING_MT5_HARNESS (never let a later rejected
    # generation overwrite the awaiting candidate's artifact in multi-generation calls)
    selected: CandidateProposalRecord | None = None
    for t in trace:
        if t.final_status == "AWAITING_MT5_HARNESS" and t.proposal_id in state.by_proposal_id:
            selected = state.by_proposal_id[t.proposal_id]
            break
    has_candidate = selected is not None
    if selected is None and finalized_candidates:
        selected = finalized_candidates[-1]

    final_status = "AWAITING_MT5_HARNESS" if has_candidate else result.final_status
    total_ms = (time.perf_counter() - t_total_start) * 1000.0
    timings = {
        "strategist_ms": round(state.strategist_ms, 2),
        "mutation_ms": round(state.mutation_ms, 2),
        "prescreen_ms": round(state.prescreen_ms, 2),
        "total_ms": round(total_ms, 2),
    }

    return DualLoopRunResponse(
        final_status=final_status,
        generations_run=result.generations_run,
        best_fitness_score=result.best_fitness_score,
        proposed_mutation_type=proposal_type,
        proposed_artifact_content=selected.artifact_content if selected else req.base_set_content,
        proposed_diff_text=selected.diff_text if selected else "; no diff",
        artifact_sha256=selected.artifact_sha256 if selected else "",
        mutated_param_keys=selected.mutated_param_keys if selected else [],
        mutated_params=selected.mutated_params if selected else {},
        hypothesis=selected.hypothesis if selected else {},
        prescreen_report=selected.prescreen_report if selected else None,
        token_usage=state.total_token_usage,
        llm_used=any(c.llm_used for c in finalized_candidates),
        provider=selected.provider if selected else "mock",
        model=selected.model if selected else "deterministic-strategist-v1",
        llm_trace_sha256=selected.llm_trace_sha256 if selected else "",
        search_engine=selected.search_engine if selected else "deterministic-sweep",
        awaiting_mt5_harness=has_candidate,
        steps=trace,
        proposal_id=selected.proposal_id if selected else "",
        candidate_fingerprint=selected.candidate_fingerprint if selected else "",
        duplicate_of_past_trial=selected.duplicate_of_past_trial if selected else False,
        fallback_reason=selected.fallback_reason if selected else None,
        llm_error_kind=selected.llm_error_kind if selected else "NONE",
        prompt_version=PROMPT_VERSION,
        stage_timings_ms=timings,
        candidates=finalized_candidates,
    )
