from __future__ import annotations

import hmac
from typing import Annotated, Literal

from fastapi import Depends, FastAPI, Header, HTTPException, status

from alpharsix_rsi import __version__
from alpharsix_rsi.agents.graph import run_dual_loop_evolution
from alpharsix_rsi.agents.mutators.l2_dsl_mutator import render_l2_entry_filter_mqh
from alpharsix_rsi.agents.mutators.l3_slot_mutator import render_l3_exit_rule_mqh
from alpharsix_rsi.agents.nodes.analyst import (
    list_configured_providers,
    resolve_provider,
    run_analyst_diagnosis,
)
from alpharsix_rsi.agents.nodes.critic import evaluate_hypothesis_critic
from alpharsix_rsi.agents.nodes.mutator import propose_l1_set_mutation
from alpharsix_rsi.agents.nodes.reflector import reflect_trial_outcome
from alpharsix_rsi.agents.nodes.strategist import propose_strategy_hypothesis
from alpharsix_rsi.analytics.bucketing import compute_heatmap, compute_summary
from alpharsix_rsi.analytics.diagnostics import compute_exit_diagnostics, compute_reconcile
from alpharsix_rsi.analytics.drift import evaluate_drift_radar
from alpharsix_rsi.analytics.optuna_search import suggest_l1_params_with_engine
from alpharsix_rsi.config import Settings, get_settings
from alpharsix_rsi.domain.exceptions import HoldoutAccessDenied, UnsupportedFactorError
from alpharsix_rsi.domain.schemas import (
    AttributionSummary,
    BudgetCheckRequest,
    BudgetCheckResponse,
    CausalCheckRequest,
    CausalCheckResponse,
    CriticReviewRequest,
    CriticReviewResponse,
    DiagnosisRequest,
    DiagnosisResponse,
    DriftEvaluateRequest,
    DriftEvaluateResponse,
    DualLoopRunRequest,
    DualLoopRunResponse,
    DualLoopTraceItem,
    EvaluateGatesRequest,
    ExitDiagnosticsRequest,
    ExitDiagnosticsResponse,
    FeatureSnapshot,
    FunnelDecideRequest,
    FunnelDecideResponse,
    GatesVerdict,
    HeatmapRequest,
    HeatmapResponse,
    HypothesisSpec,
    L1MutationProposalRequest,
    L1MutationProposalResponse,
    L2DslRenderRequest,
    L2DslRenderResponse,
    L3SlotRenderRequest,
    L3SlotRenderResponse,
    MonteCarloRequest,
    MonteCarloResponse,
    Mql5AuditReport,
    ReconcileRequest,
    ReconcileResponse,
    SlotBoundaryCheckRequest,
    SlotBoundaryCheckResponse,
)
from alpharsix_rsi.harness.context.holdout_guard import assert_not_holdout
from alpharsix_rsi.harness.guardrails.causal_check import run_causal_perturbation_check
from alpharsix_rsi.harness.guardrails.mql5_auditor import audit_mql5_slot_source
from alpharsix_rsi.harness.guardrails.slot_boundary import verify_slot_boundary
from alpharsix_rsi.harness.orchestration.budget import check_campaign_budget
from alpharsix_rsi.harness.verification.funnel import decide_funnel_action
from alpharsix_rsi.harness.verification.gates import evaluate_four_gates
from alpharsix_rsi.harness.verification.monte_carlo import run_monte_carlo_bootstrap


def verify_internal_token(
    settings: Annotated[Settings, Depends(get_settings)],
    x_internal_service_token: Annotated[str | None, Header()] = None,
) -> None:
    expected = settings.rsi_internal_token.strip()
    if not expected:
        return
    supplied = (x_internal_service_token or "").strip()
    if not hmac.compare_digest(supplied, expected):
        raise HTTPException(
            status_code=status.HTTP_401_UNAUTHORIZED,
            detail="Invalid X-Internal-Service-Token",
        )


def create_app() -> FastAPI:
    app = FastAPI(title="AlphaRsiX α-Rsi AI Harness Sidecar", version=__version__)

    @app.get("/internal/rsi/health")
    def health(settings: Annotated[Settings, Depends(get_settings)]) -> dict[str, object]:
        target = resolve_provider(settings)
        return {
            "status": "UP",
            "version": __version__,
            "activeProvider": target.provider,
            "activeModel": target.model,
            "holdoutIsolated": True,
            "configuredProviders": list_configured_providers(settings),
        }

    @app.post(
        "/internal/rsi/attribution/summary",
        response_model=AttributionSummary,
        dependencies=[Depends(verify_internal_token)],
    )
    def post_summary(snapshots: list[FeatureSnapshot]) -> AttributionSummary:
        try:
            return compute_summary(snapshots)
        except HoldoutAccessDenied as exc:
            raise HTTPException(status_code=403, detail=str(exc)) from exc

    @app.post(
        "/internal/rsi/attribution/heatmap",
        response_model=HeatmapResponse,
        dependencies=[Depends(verify_internal_token)],
    )
    def post_heatmap(req: HeatmapRequest) -> HeatmapResponse:
        try:
            return compute_heatmap(req.snapshots, req.x_factor, req.y_factor, req.bins, req.metric)
        except HoldoutAccessDenied as exc:
            raise HTTPException(status_code=403, detail=str(exc)) from exc
        except UnsupportedFactorError as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc

    @app.post(
        "/internal/rsi/attribution/exit-diagnostics",
        response_model=ExitDiagnosticsResponse,
        dependencies=[Depends(verify_internal_token)],
    )
    def post_exit_diagnostics(req: ExitDiagnosticsRequest) -> ExitDiagnosticsResponse:
        try:
            return compute_exit_diagnostics(req.snapshots)
        except HoldoutAccessDenied as exc:
            raise HTTPException(status_code=403, detail=str(exc)) from exc

    @app.post(
        "/internal/rsi/attribution/reconcile",
        response_model=ReconcileResponse,
        dependencies=[Depends(verify_internal_token)],
    )
    def post_reconcile(req: ReconcileRequest) -> ReconcileResponse:
        try:
            return compute_reconcile(req.live_snapshots, req.backtest_snapshots, req.tolerance_sec)
        except HoldoutAccessDenied as exc:
            raise HTTPException(status_code=403, detail=str(exc)) from exc

    @app.post(
        "/internal/rsi/attribution/ai-diagnose",
        response_model=DiagnosisResponse,
        dependencies=[Depends(verify_internal_token)],
    )
    async def post_diagnose(
        req: DiagnosisRequest,
        settings: Annotated[Settings, Depends(get_settings)],
    ) -> DiagnosisResponse:
        try:
            return await run_analyst_diagnosis(req, settings)
        except HoldoutAccessDenied as exc:
            raise HTTPException(status_code=403, detail=str(exc)) from exc
        except UnsupportedFactorError as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc

    @app.post(
        "/internal/rsi/guardrails/audit-mql5",
        response_model=Mql5AuditReport,
        dependencies=[Depends(verify_internal_token)],
    )
    def post_audit_mql5(payload: dict[str, str]) -> Mql5AuditReport:
        return audit_mql5_slot_source(payload.get("source", ""))

    @app.post(
        "/internal/rsi/guardrails/causal-check",
        response_model=CausalCheckResponse,
        dependencies=[Depends(verify_internal_token)],
    )
    def post_causal_check(req: CausalCheckRequest) -> CausalCheckResponse:
        return run_causal_perturbation_check(req)

    @app.post(
        "/internal/rsi/guardrails/verify-slot-boundary",
        response_model=SlotBoundaryCheckResponse,
        dependencies=[Depends(verify_internal_token)],
    )
    def post_verify_slot_boundary(req: SlotBoundaryCheckRequest) -> SlotBoundaryCheckResponse:
        return verify_slot_boundary(req)

    @app.post(
        "/internal/rsi/verification/evaluate-gates",
        response_model=GatesVerdict,
        dependencies=[Depends(verify_internal_token)],
    )
    def post_evaluate_gates(req: EvaluateGatesRequest) -> GatesVerdict:
        return evaluate_four_gates(
            oos_trades=req.oos_trades,
            is_expectancy=req.is_expectancy,
            oos_expectancy=req.oos_expectancy,
            wfa_profitable_fold_ratio=req.wfa_profitable_fold_ratio,
            stress_expectancy=req.stress_expectancy,
            stress_pf=req.stress_pf,
            center_fitness=req.center_fitness,
            plateau_neighbor_avg_fitness=req.plateau_neighbor_avg_fitness,
            plateau_has_cliff_loss=req.plateau_has_cliff_loss,
            oos_calmar=req.oos_calmar,
            oos_pf=req.oos_pf,
            dd_penalty=req.dd_penalty,
            total_trials_n=req.total_trials_n,
            policy=req.policy,
            oos_trade_returns=req.oos_trade_returns,
            profile_cumulative_trials_n=req.profile_cumulative_trials_n,
            max_corr_existing=req.max_corr_existing,
            path_smoothness=req.path_smoothness,
            skip_plateau=req.skip_plateau,
        )

    @app.post(
        "/internal/rsi/evolution/propose-l1",
        response_model=L1MutationProposalResponse,
        dependencies=[Depends(verify_internal_token)],
    )
    def post_propose_l1(req: L1MutationProposalRequest) -> L1MutationProposalResponse:
        try:
            return propose_l1_set_mutation(req)
        except HoldoutAccessDenied as exc:
            raise HTTPException(status_code=403, detail=str(exc)) from exc

    @app.post(
        "/internal/rsi/verification/funnel-decide",
        response_model=FunnelDecideResponse,
        dependencies=[Depends(verify_internal_token)],
    )
    def post_funnel_decide(req: FunnelDecideRequest) -> FunnelDecideResponse:
        return decide_funnel_action(req)

    @app.post(
        "/internal/rsi/verification/monte-carlo",
        response_model=MonteCarloResponse,
        dependencies=[Depends(verify_internal_token)],
    )
    def post_monte_carlo(req: MonteCarloRequest) -> MonteCarloResponse:
        return run_monte_carlo_bootstrap(req)

    @app.post(
        "/internal/rsi/orchestration/budget-check",
        response_model=BudgetCheckResponse,
        dependencies=[Depends(verify_internal_token)],
    )
    def post_budget_check(req: BudgetCheckRequest) -> BudgetCheckResponse:
        return check_campaign_budget(req)

    @app.post(
        "/internal/rsi/evolution/render-l2-dsl",
        response_model=L2DslRenderResponse,
        dependencies=[Depends(verify_internal_token)],
    )
    def post_render_l2_dsl(req: L2DslRenderRequest) -> L2DslRenderResponse:
        try:
            return render_l2_entry_filter_mqh(req)
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc

    @app.post(
        "/internal/rsi/evolution/render-l3-exit",
        response_model=L3SlotRenderResponse,
        dependencies=[Depends(verify_internal_token)],
    )
    def post_render_l3_exit(req: L3SlotRenderRequest) -> L3SlotRenderResponse:
        try:
            return render_l3_exit_rule_mqh(req)
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc

    @app.post(
        "/internal/rsi/agents/critic-review",
        response_model=CriticReviewResponse,
        dependencies=[Depends(verify_internal_token)],
    )
    def post_critic_review(req: CriticReviewRequest) -> CriticReviewResponse:
        return evaluate_hypothesis_critic(req)

    @app.post(
        "/internal/rsi/monitoring/evaluate-drift",
        response_model=DriftEvaluateResponse,
        dependencies=[Depends(verify_internal_token)],
    )
    def post_evaluate_drift(req: DriftEvaluateRequest) -> DriftEvaluateResponse:
        return evaluate_drift_radar(req)

    @app.post(
        "/internal/rsi/evolution/run-dual-loop",
        response_model=DualLoopRunResponse,
        dependencies=[Depends(verify_internal_token)],
    )
    def post_run_dual_loop(req: DualLoopRunRequest) -> DualLoopRunResponse:
        try:
            assert_not_holdout(req.dataset_role)
        except HoldoutAccessDenied as exc:
            raise HTTPException(status_code=403, detail=str(exc)) from exc

        level_norm = req.evolution_level.upper()
        proposal_type: Literal["L1_SET", "L2_DSL", "L3_SLOT_CODE"]
        if level_norm in ("L2", "L2_DSL"):
            proposal_type = "L2_DSL"
        elif level_norm in ("L3", "L3_SLOT_CODE"):
            proposal_type = "L3_SLOT_CODE"
        else:
            proposal_type = "L1_SET"

        latest_content = req.base_set_content
        latest_diff = "; no diff"
        latest_sha = ""
        latest_mutated_count = 1
        latest_mutated_keys: list[str] = []
        latest_hypothesis: dict[str, object] = {}
        latest_trace_sha = ""
        total_tokens = 0
        search_engine = "deterministic-sweep"

        def _propose(gen: int, retry_idx: int, feedback: str | None) -> tuple[HypothesisSpec, str]:
            nonlocal latest_content, latest_diff, latest_sha, latest_mutated_count
            nonlocal latest_mutated_keys, latest_hypothesis, latest_trace_sha, total_tokens, search_engine
            eff_gen = req.current_generation + gen + retry_idx
            strat = propose_strategy_hypothesis(
                symbol=req.symbol,
                evolution_level=proposal_type,
                generation=eff_gen,
                feedback=feedback,
                seed_diagnosis=req.seed_diagnosis,
                past_trials=req.past_trials,
                failed_lessons=req.failed_lessons,
                l2_dsl_context=req.l2_dsl_context,
                l3_slot_context=req.l3_slot_context,
                explicit_hypothesis=req.hypothesis,
                explicit_l2_dsl=req.l2_dsl,
                explicit_l3_exit=req.l3_exit,
            )
            hyp = strat.hypothesis
            latest_hypothesis = hyp.model_dump()
            latest_trace_sha = strat.trace_sha256
            total_tokens += strat.token_usage

            if proposal_type == "L2_DSL" and strat.l2_dsl is not None:
                rendered_l2 = render_l2_entry_filter_mqh(strat.l2_dsl)
                latest_content = rendered_l2.rendered_source
                latest_diff = rendered_l2.rendered_source
                latest_sha = rendered_l2.artifact_sha256
                latest_mutated_count = max(1, len(strat.l2_dsl.rules))
                latest_mutated_keys = [r.feature for r in strat.l2_dsl.rules[:3]]
                search_engine = "l2-dsl-strategist"
                return hyp, rendered_l2.rendered_source
            if proposal_type == "L3_SLOT_CODE" and strat.l3_exit is not None:
                rendered_l3 = render_l3_exit_rule_mqh(strat.l3_exit)
                latest_content = rendered_l3.rendered_source
                latest_diff = rendered_l3.rendered_source
                latest_sha = rendered_l3.artifact_sha256
                latest_mutated_count = max(1, len(strat.l3_exit.rules))
                latest_mutated_keys = [
                    c.feature for r in strat.l3_exit.rules for c in r.conditions
                ][:3]
                search_engine = "l3-slot-strategist"
                return hyp, rendered_l3.rendered_source
            if req.past_trials:
                _, search_engine = suggest_l1_params_with_engine(
                    req.param_bounds,
                    req.past_trials,
                    max_mutated_params=req.max_mutated_params,
                    seed=42 + eff_gen,
                )
            mut = propose_l1_set_mutation(
                L1MutationProposalRequest(
                    symbol=req.symbol,
                    dataset_role=req.dataset_role,
                    generation=eff_gen,
                    base_set_content=req.base_set_content,
                    param_bounds=req.param_bounds,
                    max_mutated_params=req.max_mutated_params,
                    hypothesis=hyp.model_dump(),
                    past_trials=req.past_trials,
                )
            )
            latest_content = mut.mutated_set_content
            latest_diff = mut.mutation_diff_text
            latest_sha = mut.artifact_sha256
            latest_mutated_count = len(mut.mutated_params)
            latest_mutated_keys = [ch.param for ch in mut.mutated_params]
            return hyp, "// L1 parameter mutation only (no executable MQL5 logic)\n"

        def _compile_stub(_source: str, _retry_idx: int) -> tuple[bool, str]:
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
            mutated_param_count_fn=lambda: latest_mutated_count,
        )
        for s in result.steps:
            if s.final_status in ("REJECTED_GUARDRAIL", "REJECTED_CRITIC", "FAILED_COMPILE"):
                reflected = reflect_trial_outcome(
                    target_slot=proposal_type,
                    final_verdict=s.final_status,
                    reject_code=s.final_status,
                    reject_detail=s.note,
                    proposed_change=str(latest_hypothesis.get("proposed_change", "")),
                )
                total_tokens += reflected.token_usage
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
            proposed_artifact_content=latest_content,
            proposed_diff_text=latest_diff,
            artifact_sha256=latest_sha,
            mutated_param_keys=latest_mutated_keys,
            hypothesis=latest_hypothesis,
            token_usage=total_tokens,
            llm_trace_sha256=latest_trace_sha,
            search_engine=search_engine,
            awaiting_mt5_harness=has_candidate,
            steps=trace,
        )

    return app


app = create_app()
