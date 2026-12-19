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


class DiagnosisResponse(BaseModel):
    input_stats_sha256: str
    sample_count: int
    provider: str
    model: str
    prompt_version: str
    findings: DiagnosisFindings
    hypotheses: list[HypothesisSpec]
    token_usage: int
    latency_ms: int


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
    deflated_penalty: float
