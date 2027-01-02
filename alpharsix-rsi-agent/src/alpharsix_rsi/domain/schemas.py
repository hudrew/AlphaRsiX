from __future__ import annotations

from typing import Any, Literal

from pydantic import BaseModel, Field


class FeatureSnapshot(BaseModel):
    schema_version: str = "v1"
    run_mode: Literal["LIVE", "DEMO", "BACKTEST"]
    dataset_role: str = "UNASSIGNED"
    source_ref_id: str
    signal_uid: str
    deal_ticket: int = 0
    magic_number: int = 0
    symbol: str
    direction: Literal["BUY", "SELL"]
    signal_action: Literal["EXECUTED", "FILTERED_BY_SLOT", "BLOCKED_BY_RISK"] = "EXECUTED"
    open_time_utc_ms: int
    close_time_utc_ms: int | None = None
    session_bucket: str
    hour_utc: int = Field(ge=0, le=23)
    weekday_utc: int = Field(ge=1, le=7)
    atr_m1_pips: float | None = None
    atr_m5_pips: float | None = None
    atr_pct_rank_60m: float | None = Field(default=None, ge=0.0, le=1.0)
    move_5s_atr_ratio: float | None = None
    move_30s_atr_ratio: float | None = None
    spread_atr_ratio: float | None = None
    spread_pips: float | None = None
    dist_ema20_atr: float | None = None
    tick_rate_zscore_30s: float | None = None
    regime_state: str = "UNKNOWN"
    expected_slippage_pips: float | None = None
    net_profit_usd: float | None = None
    r_multiple: float | None = None
    mfe_atr: float | None = None
    mae_atr: float | None = None
    hold_duration_sec: int | None = Field(default=None, ge=0)
    mins_to_high_impact_event: int | None = None
    mins_since_high_impact_event: int | None = None
    shadow_r_multiple: float | None = None
    shadow_mfe_atr: float | None = None
    shadow_mae_atr: float | None = None
    extra_features_json: dict[str, Any] = Field(default_factory=dict)


class AttributionSummary(BaseModel):
    sample_count: int
    executed_count: int
    filtered_count: int
    win_rate: float
    profit_factor: float
    net_profit_usd: float
    expectancy_usd: float
    expectancy_r: float
    max_drawdown_usd: float
    avg_win_usd: float
    avg_loss_usd: float
    payoff_ratio: float
    avg_slippage_pips: float | None = None
    live_vs_backtest_slippage_delta_pips: float | None = None


class BucketStats(BaseModel):
    label: str
    count: int
    low_sample: bool
    expectancy_r: float
    expectancy_usd: float
    profit_factor: float
    win_rate: float
    avg_slippage_pips: float | None = None


class HeatmapCell(BaseModel):
    x_index: int
    y_index: int
    x_label: str
    y_label: str
    count: int
    low_sample: bool
    metric_value: float
    expectancy_r: float
    expectancy_usd: float
    profit_factor: float
    win_rate: float
    median_r: float
    ci95_low_r: float
    ci95_high_r: float


class HeatmapRequest(BaseModel):
    snapshots: list[FeatureSnapshot]
    x_factor: str = "session_bucket"
    y_factor: str = "atr_pct_rank_60m"
    bins: int = Field(default=5, ge=2, le=12)
    metric: Literal["expectancy_r", "expectancy_usd", "profit_factor", "win_rate", "count"] = "expectancy_r"


class HeatmapResponse(BaseModel):
    x_factor: str
    y_factor: str
    metric: str
    low_sample_threshold: int
    x_labels: list[str]
    y_labels: list[str]
    cells: list[HeatmapCell]
    x_series: list[BucketStats]
    value_source: Literal["EXECUTED", "SHADOW"] = "EXECUTED"


class PercentileSummary(BaseModel):
    count: int
    mean: float
    p25: float
    p50: float
    p75: float
    p90: float


class MfeMaeStats(BaseModel):
    all_mfe_atr: PercentileSummary
    all_mae_atr: PercentileSummary
    win_mfe_atr: PercentileSummary
    win_mae_atr: PercentileSummary
    loss_mfe_atr: PercentileSummary
    loss_mae_atr: PercentileSummary
    avg_mfe_capture_ratio: float | None = None
    mfe_capture_unit: Literal["ATR_NORMALIZED", "R_NORMALIZED", "UNAVAILABLE"] = "UNAVAILABLE"


class FilterValueAddStats(BaseModel):
    filtered_count: int
    shadow_populated_count: int
    avoided_loss_count: int
    missed_win_count: int
    avg_shadow_r: float | None = None
    net_value_add_r: float
    avg_shadow_mfe_atr: float | None = None
    avg_shadow_mae_atr: float | None = None


class EventWindowStats(BaseModel):
    window_code: str
    label: str
    count: int
    low_sample: bool
    expectancy_r: float
    profit_factor: float
    win_rate: float


class MfeMaePoint(BaseModel):
    signal_uid: str
    mae_atr: float
    mfe_atr: float
    r_multiple: float
    net_profit_usd: float
    is_win: bool


class ExitDiagnosticsRequest(BaseModel):
    snapshots: list[FeatureSnapshot]


class ExitDiagnosticsResponse(BaseModel):
    sample_count: int
    executed_count: int
    filtered_count: int
    mfe_mae: MfeMaeStats
    filter_value_add: FilterValueAddStats
    event_windows: list[EventWindowStats]
    scatter_points: list[MfeMaePoint] = Field(default_factory=list)


class ReconcileMatch(BaseModel):
    symbol: str
    direction: Literal["BUY", "SELL"]
    live_signal_uid: str
    backtest_signal_uid: str
    live_open_time_utc_ms: int
    backtest_open_time_utc_ms: int
    time_delta_ms: int
    slippage_delta_pips: float | None = None
    pnl_delta_usd: float | None = None
    r_delta: float | None = None


class ReconcileRequest(BaseModel):
    live_snapshots: list[FeatureSnapshot]
    backtest_snapshots: list[FeatureSnapshot]
    tolerance_sec: int = Field(default=5, ge=1, le=60)


class ReconcileResponse(BaseModel):
    tolerance_sec: int
    live_count: int
    backtest_count: int
    matched_count: int
    live_only_count: int
    backtest_only_count: int
    signal_alignment_rate: float
    avg_slippage_delta_pips: float | None = None
    p50_slippage_delta_pips: float | None = None
    p95_slippage_delta_pips: float | None = None
    avg_pnl_delta_usd: float | None = None
    avg_r_delta: float | None = None
    matched_pairs: list[ReconcileMatch]
    unmatched_live_uids: list[str]
    unmatched_backtest_uids: list[str]


class HypothesisSpec(BaseModel):
    title: str
    target_slot: Literal["L1_SET", "L2_DSL", "L3_SLOT_CODE"] = "L1_SET"
    rationale: str
    evidence_summary: str
    proposed_change: str
    falsification_criteria: str


class DiagnosisFindings(BaseModel):
    top_edge_zones: list[str]
    top_bleed_zones: list[str]
    live_backtest_drift: str
    cautions: list[str]


class DiagnosisRequest(BaseModel):
    symbol: str = "XAUUSD"
    snapshots: list[FeatureSnapshot]
    x_factor: str = "session_bucket"
    y_factor: str = "atr_pct_rank_60m"
    provider: str | None = None
    model: str | None = None
    research_mode: Literal["AUTO", "GUIDED"] = "AUTO"
    user_prompt: str | None = Field(default=None, max_length=1200)
    timeframe: str | None = Field(default=None, max_length=16)
    ea_param_names: list[str] = Field(default_factory=list)


class DiagnosisResponse(BaseModel):
    input_stats_sha256: str
    sample_count: int
    provider: str
    model: str
    prompt_version: str
    prompt_sha256: str = ""
    trace_sha256: str = ""
    findings: DiagnosisFindings
    hypotheses: list[HypothesisSpec]
    token_usage: int
    latency_ms: int
    research_mode: Literal["AUTO", "GUIDED"] = "AUTO"
    user_prompt: str | None = None
    timeframe: str | None = None


class Mql5AuditViolation(BaseModel):
    rule_id: str
    severity: Literal["ERROR", "WARNING"]
    line: int
    message: str


class Mql5AuditReport(BaseModel):
    passed: bool
    violations: list[Mql5AuditViolation]


class HarnessPolicy(BaseModel):
    min_oos_trades: int = 100
    min_wfa_profitable_fold_ratio: float = 0.60
    min_oos_is_expectancy_ratio: float = 0.50
    min_stress_pf: float = 1.15
    min_plateau_retention: float = 0.70
    max_mutated_params: int = 3
    deflated_trial_alpha: float = 0.15
    max_correlation_existing: float = 0.70
    trim_top_fraction: float = 0.02
    trim_min_count: int = 3
    min_embargo_sec: int = 3600
    min_oos_t_stat: float = 0.0


class GateCheckResult(BaseModel):
    gate: str
    passed: bool
    actual: float
    threshold: float
    detail: str


class GatesVerdict(BaseModel):
    passed: bool
    reject_code: str | None = None
    reject_detail: str | None = None
    checks: list[GateCheckResult]
    fitness_score: float
    raw_fitness_score: float = 0.0
    deflated_penalty: float
    oos_t_stat: float | None = None
    deflated_sharpe_ratio: float | None = None


class EvaluateGatesRequest(BaseModel):
    oos_trades: int = Field(ge=0)
    is_expectancy: float
    oos_expectancy: float
    wfa_profitable_fold_ratio: float = Field(ge=0.0, le=1.0)
    stress_expectancy: float
    stress_pf: float = Field(ge=0.0)
    center_fitness: float = Field(ge=0.0)
    plateau_neighbor_avg_fitness: float = Field(ge=0.0)
    plateau_has_cliff_loss: bool = False
    oos_calmar: float = 0.0
    oos_pf: float = Field(default=0.0, ge=0.0)
    dd_penalty: float = Field(default=1.0, ge=0.0, le=1.0)
    total_trials_n: int = Field(default=1, ge=1)
    policy: HarnessPolicy | None = None
    oos_trade_returns: list[float] | None = None
    profile_cumulative_trials_n: int | None = None
    max_corr_existing: float | None = None
    path_smoothness: float | None = Field(default=None, ge=0.0, le=1.0)
    skip_plateau: bool = False
    extra_cost_r_per_trade: float = Field(default=0.0, ge=0.0)
    rule_complexity_count: int = Field(default=1, ge=1)


class ParamChange(BaseModel):
    param: str
    old_value: str
    new_value: str
    min_bound: float
    max_bound: float


class L1MutationProposalRequest(BaseModel):
    symbol: str = "XAUUSD"
    dataset_role: str = "TRAIN_VALID"
    generation: int = Field(default=1, ge=1)
    base_set_content: str
    param_bounds: dict[str, Any] = Field(default_factory=dict)
    max_mutated_params: int = Field(default=3, ge=1, le=10)
    hypothesis: dict[str, Any] | None = None
    past_trials: list[dict[str, Any]] = Field(default_factory=list)
    timeframe: str | None = Field(default=None, max_length=16)
    target_param_keys: list[str] = Field(default_factory=list)
    research_prompt: str | None = Field(default=None, max_length=1000)
    l1_param_targets: dict[str, float] = Field(default_factory=dict)


class L1MutationProposalResponse(BaseModel):
    symbol: str
    generation: int
    mutation_type: Literal["L1_SET"] = "L1_SET"
    mutated_params: list[ParamChange]
    mutation_diff_text: str
    mutated_set_content: str
    artifact_sha256: str
    rationale: str


class PlateauNeighborSet(BaseModel):
    label: str
    param_values: dict[str, float]
    set_content: str


class FunnelDecideRequest(BaseModel):
    stage: Literal["STAGE1_SCREEN", "STAGE2_WFA_STRESS"] = "STAGE1_SCREEN"
    oos_trades: int = Field(default=0, ge=0)
    oos_expectancy: float = 0.0
    candidate_fitness: float = 0.0
    best_fitness_score: float | None = None
    top_k_floor_fitness: float | None = None
    candidate_set_content: str | None = None
    mutated_params: dict[str, float] = Field(default_factory=dict)
    param_bounds: dict[str, Any] = Field(default_factory=dict)
    delta_ratio: float = Field(default=0.10, ge=0.01, le=0.50)
    max_neighbor_points: int = Field(default=6, ge=2, le=12)
    seed: int = 42
    policy: HarnessPolicy | None = None


class FunnelDecideResponse(BaseModel):
    stage: str
    proceed: bool
    next_stage: str
    reason: str
    neighbor_sets: list[PlateauNeighborSet] = Field(default_factory=list)


class MonteCarloRequest(BaseModel):
    oos_trade_returns_pct: list[float]
    iterations: int = Field(default=1000, ge=100, le=5000)
    block_size: int = Field(default=5, ge=1, le=50)
    missed_fill_prob: float = Field(default=0.05, ge=0.0, le=0.50)
    daily_loss_limit_pct: float = Field(default=3.0, gt=0.0)
    base_risk_per_trade_pct: float = Field(default=1.0, gt=0.0)
    target_dd99_pct: float = Field(default=12.0, gt=0.0)
    approx_trades_per_day: int = Field(default=4, ge=1, le=200)
    seed: int = 42


class MonteCarloResponse(BaseModel):
    iterations: int
    sample_trades: int
    block_size: int
    missed_fill_prob: float
    dd50_pct: float
    dd95_pct: float
    dd99_pct: float
    max_dd_pct: float
    daily_loss_breach_prob: float
    prob_profitable: float
    recommended_risk_per_trade_pct: float


class BudgetCheckRequest(BaseModel):
    current_generation: int = Field(ge=0)
    max_generations: int = Field(default=20, ge=1)
    token_usage_total: int = Field(default=0, ge=0)
    max_total_tokens: int = Field(default=200000, ge=1)
    elapsed_min: float = Field(default=0.0, ge=0.0)
    max_wall_time_min: int = Field(default=120, ge=0)
    consecutive_no_improve: int = Field(default=0, ge=0)
    early_stop_patience: int = Field(default=5, ge=1)


class BudgetCheckResponse(BaseModel):
    should_stop: bool
    status: Literal["RUNNING", "COMPLETED", "EARLY_STOPPED", "BUDGET_EXCEEDED"]
    reason: str


class L2DslRule(BaseModel):
    feature: str
    op: Literal["<", "<=", ">", ">=", "==", "!="]
    threshold: float
    action: Literal["ALLOW", "BLOCK"] = "BLOCK"
    direction: Literal["ALL", "BUY", "SELL"] = "ALL"
    abs_value: bool = False
    ratio_to_feature: str | None = None


class L2CompositeRule(BaseModel):
    combinator: Literal["ALL", "ANY"] = "ALL"
    action: Literal["ALLOW", "BLOCK"] = "BLOCK"
    direction: Literal["ALL", "BUY", "SELL"] = "ALL"
    conditions: list[L2DslRule] = Field(default_factory=list, min_length=1, max_length=4)


class L2DslRenderRequest(BaseModel):
    blocked_sessions: list[str] = Field(default_factory=list)
    allowed_regimes: list[str] = Field(default_factory=list)
    event_cooldown_before_min: int | None = Field(default=None, ge=0, le=240)
    event_cooldown_after_min: int | None = Field(default=None, ge=0, le=240)
    rules: list[L2DslRule] = Field(default_factory=list)
    composite_rules: list[L2CompositeRule] = Field(default_factory=list)
    preserve_base_params: bool = False


class L2DslRenderResponse(BaseModel):
    slot_file: str
    rendered_source: str
    artifact_sha256: str
    audit_report: Mql5AuditReport


class CriticReviewRequest(BaseModel):
    hypothesis: HypothesisSpec
    mutated_param_count: int = Field(default=1, ge=0)
    max_mutated_params: int = Field(default=3, ge=1)
    failed_lessons: list[dict[str, str]] = Field(default_factory=list)


class CriticReviewResponse(BaseModel):
    verdict: Literal["APPROVED", "REJECTED"]
    fingerprint: str
    duplicate_similarity: float
    reasons: list[str] = Field(default_factory=list)


class DriftEvaluateRequest(BaseModel):
    oos_baseline_expectancy_r: float
    live_r_multiples: list[float]
    baseline_feature_values: list[float] = Field(default_factory=list)
    live_feature_values: list[float] = Field(default_factory=list)
    expected_slippage_pips: float = Field(default=0.5, ge=0.0)
    live_avg_slippage_pips: float | None = None


class DriftEvaluateResponse(BaseModel):
    window_trades: int
    psi_score: float
    cusum_stat: float
    live_expectancy_r: float
    oos_baseline_expectancy_r: float
    slippage_overrun_ratio: float
    drift_state: Literal["HEALTHY", "WARN", "RETIRE_SUGGESTED"]
    reasons: list[str] = Field(default_factory=list)
    recommended_action: str
    auto_live_change_allowed: bool = False


class DualLoopTraceItem(BaseModel):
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


class CandidateProposalRecord(BaseModel):
    proposal_id: str
    generation: int
    mutation_type: Literal["L1_SET", "L2_DSL", "L3_SLOT_CODE"]
    artifact_content: str
    diff_text: str
    artifact_sha256: str
    candidate_fingerprint: str = ""
    duplicate_of_past_trial: bool = False
    mutated_param_keys: list[str] = Field(default_factory=list)
    mutated_params: dict[str, Any] = Field(default_factory=dict)
    hypothesis: dict[str, Any] = Field(default_factory=dict)
    prescreen_report: dict[str, Any] | None = None
    final_status: str = "PROPOSED"
    search_engine: str = "deterministic-sweep"
    llm_used: bool = False
    provider: str = "mock"
    model: str = "deterministic-strategist-v1"
    llm_error_kind: str = "NONE"
    fallback_reason: str | None = None
    llm_trace_sha256: str = ""


class DualLoopRunRequest(BaseModel):
    symbol: str = "XAUUSD"
    dataset_role: str = "TRAIN_VALID"
    evolution_level: Literal["L1", "L2", "L3", "L1_SET", "L2_DSL", "L3_SLOT_CODE"] = "L1_SET"
    current_generation: int = Field(default=0, ge=0)
    max_generations: int = Field(default=1, ge=1, le=20)
    early_stop_patience: int = Field(default=5, ge=1, le=20)
    base_set_content: str = ""
    param_bounds: dict[str, Any] = Field(default_factory=dict)
    max_mutated_params: int = Field(default=3, ge=1, le=10)
    l2_dsl: L2DslRenderRequest | None = None
    l3_exit: L3SlotRenderRequest | None = None
    l2_dsl_context: dict[str, Any] | None = None
    l3_slot_context: dict[str, Any] | None = None
    hypothesis: HypothesisSpec | None = None
    failed_lessons: list[dict[str, str]] = Field(default_factory=list)
    past_trials: list[dict[str, Any]] = Field(default_factory=list)
    seed_diagnosis: dict[str, Any] | None = None
    budget_remaining: dict[str, Any] | None = None
    compile_error_feedback: str | None = None
    compile_retry_count: int = Field(default=0, ge=0, le=10)
    prescreen_snapshots: list[FeatureSnapshot] = Field(default_factory=list)
    provider: str | None = None
    role_models: dict[str, str] = Field(default_factory=dict)
    strategy_version_id: str | None = None
    manifest_sha256: str | None = None
    base_set_sha256: str | None = None
    search_space_sha256: str | None = None
    policy_sha256: str | None = None
    dataset_version_sha256: str | None = None
    cost_model_sha256: str | None = None
    timeframe: str | None = Field(default=None, max_length=16)
    target_param_keys: list[str] = Field(default_factory=list)
    research_prompt: str | None = Field(default=None, max_length=1000)
    research_mode: Literal["AUTO", "GUIDED"] = "AUTO"


class DualLoopRunResponse(BaseModel):
    final_status: str
    generations_run: int
    best_fitness_score: float
    proposed_mutation_type: Literal["L1_SET", "L2_DSL", "L3_SLOT_CODE"]
    proposed_artifact_content: str
    proposed_diff_text: str
    artifact_sha256: str
    mutated_param_keys: list[str] = Field(default_factory=list)
    mutated_params: dict[str, Any] = Field(default_factory=dict)
    hypothesis: dict[str, Any] = Field(default_factory=dict)
    prescreen_report: dict[str, Any] | None = None
    token_usage: int = 0
    llm_used: bool = False
    provider: str = "mock"
    model: str = "deterministic-strategist-v1"
    llm_trace_sha256: str = ""
    search_engine: str = "deterministic-local-fallback"
    awaiting_mt5_harness: bool = True
    steps: list[DualLoopTraceItem] = Field(default_factory=list)
    proposal_id: str = ""
    candidate_fingerprint: str = ""
    duplicate_of_past_trial: bool = False
    fallback_reason: str | None = None
    llm_error_kind: str = "NONE"
    prompt_version: str = "strategist_v1"
    stage_timings_ms: dict[str, float] = Field(default_factory=dict)
    candidates: list[CandidateProposalRecord] = Field(default_factory=list)


class CausalMismatch(BaseModel):
    signal_uid: str
    field: str
    baseline_value: str
    perturbed_value: str
    detail: str


class CausalCheckRequest(BaseModel):
    cutoff_utc_ms: int
    baseline_snapshots: list[dict[str, Any]]
    perturbed_snapshots: list[dict[str, Any]]
    abs_tol: float = Field(default=1e-9, ge=0.0)
    max_mismatches: int = Field(default=20, ge=1, le=200)


class CausalCheckResponse(BaseModel):
    passed: bool
    cutoff_utc_ms: int
    checked_count: int
    reject_code: str | None = None
    first_mismatch_uid: str | None = None
    first_mismatch_field: str | None = None
    mismatches: list[CausalMismatch] = Field(default_factory=list)


class L3ExitCondition(BaseModel):
    feature: str
    op: Literal["<", "<=", ">", ">=", "==", "!="]
    threshold: float


class L3ExitRule(BaseModel):
    combinator: Literal["ALL", "ANY"] = "ALL"
    conditions: list[L3ExitCondition] = Field(default_factory=list, min_length=1)
    action: Literal["ALPHA_EXIT_HOLD", "ALPHA_EXIT_TRAIL_BE", "ALPHA_EXIT_CLOSE_NOW"] = "ALPHA_EXIT_TRAIL_BE"
    comment: str = ""


class L3SlotRenderRequest(BaseModel):
    rules: list[L3ExitRule] = Field(default_factory=list)


class L3SlotRenderResponse(BaseModel):
    slot_file: str
    rendered_source: str
    artifact_sha256: str
    audit_report: Mql5AuditReport


class SlotBoundaryCheckRequest(BaseModel):
    modified_files: list[str] = Field(default_factory=list)
    allowed_slots: list[str] = Field(default_factory=list)
    expected_core_manifest_sha256: str | None = None
    actual_core_manifest_sha256: str | None = None
    mutated_param_count: int = Field(default=0, ge=0)
    max_mutated_params: int = Field(default=3, ge=1, le=10)


class SlotBoundaryCheckResponse(BaseModel):
    passed: bool
    violations: list[str] = Field(default_factory=list)


class FactorScoreItem(BaseModel):
    factor: str
    source: Literal["BUILTIN", "EXTRA_JSON"] = "BUILTIN"
    kind: Literal["numeric", "categorical"] = "numeric"
    sample_count: int
    rank_ic: float
    buy_rank_ic: float | None = None
    sell_rank_ic: float | None = None
    effective_abs_ic: float
    directional_asymmetry: bool = False
    t_stat: float
    p_value: float
    q_value: float
    fdr_significant: bool = False
    top_bottom_spread_r: float
    monotonicity_score: float
    best_bucket_label: str = ""
    worst_bucket_label: str = ""
    orthogonal_selected: bool = True
    redundant_with: str | None = None


class MinedRuleCondition(BaseModel):
    feature: str
    op: Literal["<", "<=", ">", ">=", "==", "!="]
    threshold: float
    abs_value: bool = False


class MinedRuleCandidate(BaseModel):
    rule_id: str
    action: Literal["ALLOW", "BLOCK"] = "BLOCK"
    direction: Literal["ALL", "BUY", "SELL"] = "ALL"
    conditions: list[MinedRuleCondition] = Field(default_factory=list)
    matched_count: int
    matched_expectancy_r: float
    expectancy_gain_r: float
    net_value_add_r: float
    p_value: float
    q_value: float = 1.0
    fdr_significant: bool = False
    rule_kind: Literal["1D_TAIL", "1D_ABS", "1D_BAND", "2D_INTERACTION"] = "1D_TAIL"
    confirm_matched_count: int = 0
    confirm_value_add_r: float | None = None
    confirm_passed: bool = True
    l2_compilable: bool = True
    rationale: str = ""


class FactorMiningRequest(BaseModel):
    symbol: str = "XAUUSD"
    snapshots: list[FeatureSnapshot]
    quantile_bins: int = Field(default=5, ge=3, le=10)
    min_bucket_samples: int = Field(default=15, ge=5, le=200)
    fdr_alpha: float = Field(default=0.10, gt=0.0, le=0.50)
    max_rules: int = Field(default=6, ge=1, le=20)
    embargo_sec: int = Field(default=3600, ge=0, le=604800)


class FactorMiningResponse(BaseModel):
    symbol: str
    sample_count: int
    executed_count: int
    baseline_expectancy_r: float
    factors_scanned: int
    extra_factors_scanned: int = 0
    fdr_significant_count: int
    fdr_alpha: float
    min_bucket_samples: int
    purged_overlap_count: int = 0
    shadow_filter_net_value_add_r: float | None = None
    ranked_factors: list[FactorScoreItem] = Field(default_factory=list)
    mined_rules: list[MinedRuleCandidate] = Field(default_factory=list)
    recommended_l2_dsl: L2DslRenderRequest | None = None


class ReflectTrialRequest(BaseModel):
    target_slot: str
    final_verdict: str
    reject_code: str | None = None
    reject_detail: str | None = None
    proposed_change: str = ""
    mutated_params: dict[str, Any] = Field(default_factory=dict)
    provider: str | None = None
    role_models: dict[str, str] = Field(default_factory=dict)


class ReflectTrialResponse(BaseModel):
    lesson_type: str
    summary_text: str
    actionable_rule: str
    token_usage: int = 0
    llm_used: bool = False


class L2PrescreenRequest(BaseModel):
    snapshots: list[FeatureSnapshot]
    l2_dsl: L2DslRenderRequest
    min_kept_ratio: float = Field(default=0.35, gt=0.0, lt=1.0)
    min_kept_trades: int = Field(default=30, ge=5)
    require_non_trivial_filter: bool = True


class L2PrescreenResponse(BaseModel):
    passed: bool
    reject_code: str | None = None
    reason: str
    total_executed: int
    kept_count: int
    blocked_count: int
    kept_ratio: float
    baseline_expectancy_r: float
    kept_expectancy_r: float
    blocked_expectancy_r: float
    filter_value_add_r: float
    trimmed_kept_expectancy_r: float
    pseudo_oos_profitable_fold_ratio: float
    rule_atoms: int
    complexity_penalty: float


class L3PrescreenRequest(BaseModel):
    snapshots: list[FeatureSnapshot]
    l3_exit: L3SlotRenderRequest
    min_triggered_trades: int = Field(default=3, ge=1)


class L3PrescreenResponse(BaseModel):
    passed: bool
    reject_code: str | None = None
    reason: str
    total_executed: int
    triggered_count: int
    baseline_expectancy_r: float
    simulated_expectancy_r: float
    expectancy_delta_r: float
    saved_losses_count: int
    clipped_wins_count: int
    rule_atoms: int
    complexity_penalty: float

