export interface ConfiguredProviderInfo {
  id: string;
  label: string;
  configured: boolean;
  defaultModel: string;
}

export interface AlphaRsiHealth {
  aiHarnessOnline: boolean;
  aiHarnessStatus: string;
  aiHarnessProvider: string;
  aiHarnessModel: string;
  aiHarnessError: string | null;
  mt5WorkerOnline: boolean;
  storageMode: string;
  totalSnapshots: number;
  totalProfiles: number;
  runningCampaigns: number;
  pendingApprovals: number;
  holdoutIsolated: boolean;
  checkedAtUtcMs: number;
  configuredProviders?: ConfiguredProviderInfo[];
  currentRole?: 'ADMIN' | 'VIEWER' | string;
}

export interface ImportSnapshotsRequest {
  runMode: 'LIVE' | 'DEMO' | 'BACKTEST';
  datasetRole: 'UNASSIGNED' | 'TRAIN' | 'VALID' | 'LIVE_OBS';
  sourceRefId: string;
  profileId?: string | null;
  format?: 'CSV' | 'JSONL';
  content: string;
}

export interface ImportSnapshotsResult {
  totalParsed: number;
  inserted: number;
  skippedDuplicates: number;
  warnings: string[];
}

export interface AttributionSummary {
  sampleCount: number;
  executedCount: number;
  filteredCount: number;
  winRate: number;
  profitFactor: number;
  netProfitUsd: number;
  expectancyUsd: number;
  expectancyR: number;
  maxDrawdownUsd: number;
  avgWinUsd: number;
  avgLossUsd: number;
  payoffRatio: number;
  avgSlippagePips: number | null;
  liveVsBacktestSlippageDeltaPips: number | null;
  computedBy: string;
  breakdownByRunMode?: Record<
    string,
    {
      executedCount: number;
      netProfitUsd: number;
      winRate: number;
      profitFactor: number;
      expectancyR: number;
    }
  >;
}

export interface HeatmapCell {
  xIndex: number;
  yIndex: number;
  xLabel: string;
  yLabel: string;
  count: number;
  lowSample: boolean;
  metricValue: number;
  expectancyR: number;
  expectancyUsd: number;
  profitFactor: number;
  winRate: number;
  medianR: number;
  ci95LowR: number;
  ci95HighR: number;
}

export interface BucketStats {
  label: string;
  count: number;
  lowSample: boolean;
  expectancyR: number;
  expectancyUsd: number;
  profitFactor: number;
  winRate: number;
  avgSlippagePips: number | null;
}

export interface HeatmapResponse {
  xFactor: string;
  yFactor: string;
  metric: string;
  lowSampleThreshold: number;
  xLabels: string[];
  yLabels: string[];
  cells: HeatmapCell[];
  xSeries: BucketStats[];
  computedBy: string;
  valueSource?: 'EXECUTED' | 'SHADOW';
}

export interface PercentileSummary {
  count: number;
  mean: number;
  p25: number;
  p50: number;
  p75: number;
  p90: number;
}

export interface MfeMaeStats {
  allMfeAtr: PercentileSummary;
  allMaeAtr: PercentileSummary;
  winMfeAtr: PercentileSummary;
  winMaeAtr: PercentileSummary;
  lossMfeAtr: PercentileSummary;
  lossMaeAtr: PercentileSummary;
  avgMfeCaptureRatio: number | null;
  mfeCaptureUnit?: 'ATR_NORMALIZED' | 'R_NORMALIZED' | 'UNAVAILABLE';
}

export interface FilterValueAddStats {
  filteredCount: number;
  shadowPopulatedCount: number;
  avoidedLossCount: number;
  missedWinCount: number;
  avgShadowR: number | null;
  netValueAddR: number;
  avgShadowMfeAtr: number | null;
  avgShadowMaeAtr: number | null;
}

export interface EventWindowStats {
  windowCode: string;
  label: string;
  count: number;
  lowSample: boolean;
  expectancyR: number;
  profitFactor: number;
  winRate: number;
}

export interface MfeMaePoint {
  signalUid: string;
  maeAtr: number;
  mfeAtr: number;
  rMultiple: number;
  netProfitUsd: number;
  isWin: boolean;
}

export interface ExitDiagnosticsResponse {
  sampleCount: number;
  executedCount: number;
  filteredCount: number;
  mfeMae: MfeMaeStats;
  filterValueAdd: FilterValueAddStats;
  eventWindows: EventWindowStats[];
  scatterPoints: MfeMaePoint[];
  computedBy: string;
}

export type AlphaRsiTimeframe = 'M1' | 'M5' | 'M10' | 'M15' | 'M30' | 'H1' | 'H4' | 'D1';

export type AiResearchMode = 'AUTO' | 'GUIDED';

export interface SeedCampaignDraft {
  diagnosisId: string;
  campaignName: string;
  evolutionLevel: 'L1_SET' | 'L2_DSL' | 'L3_SLOT_CODE';
  symbol: string;
  profileId?: string;
  strategyVersionId?: string;
  timeframe?: AlphaRsiTimeframe | string;
  targetParamKeys?: string[];
  researchPrompt?: string;
  proposedChangeSummary?: string;
}

export interface CampaignControlResponse {
  campaignId: string;
  status: string;
  message: string;
  updatedAtUtcMs: number;
}

export interface MonteCarloResponse {
  iterations: number;
  sampleTrades: number;
  blockSize: number;
  missedFillProb: number;
  dd50Pct: number;
  dd95Pct: number;
  dd99Pct: number;
  maxDdPct: number;
  dailyLossBreachProb: number;
  probProfitable: number;
  recommendedRiskPerTradePct: number;
  computedBy: string;
}

export interface HoldoutSlotRecord {
  holdoutSlotId: string;
  symbol: string;
  windowStartUtcMs: number;
  windowEndUtcMs: number;
  datasetSha256: string;
  status: 'AVAILABLE' | 'CONSUMED' | string;
  consumedByPromotionId: string | null;
  consumedAtUtcMs: number | null;
  createdAtUtcMs: number;
}

export interface DriftSnapshotRecord {
  driftId: string;
  promotionId: string;
  accountId: string;
  runMode: 'DEMO' | 'LIVE' | string;
  windowTrades: number;
  psiScore: number;
  cusumStat: number;
  liveExpectancyR: number;
  oosBaselineExpectancyR: number;
  slippageOverrunRatio: number;
  driftState: 'HEALTHY' | 'WARN' | 'RETIRE_SUGGESTED' | string;
  evaluatedAtUtcMs: number;
}

export interface ReconcilePair {
  symbol: string;
  direction: 'BUY' | 'SELL' | string;
  liveSignalUid: string;
  backtestSignalUid: string;
  liveOpenTimeUtcMs: number;
  backtestOpenTimeUtcMs: number;
  timeDeltaMs: number;
  slippageDeltaPips: number | null;
  pnlDeltaUsd: number | null;
  rDelta: number | null;
}

export interface ReconcileResponse {
  toleranceSec: number;
  liveCount: number;
  backtestCount: number;
  matchedCount: number;
  liveOnlyCount: number;
  backtestOnlyCount: number;
  signalAlignmentRate: number;
  avgSlippageDeltaPips: number | null;
  p50SlippageDeltaPips: number | null;
  p95SlippageDeltaPips: number | null;
  avgPnlDeltaUsd: number | null;
  avgRDelta: number | null;
  matchedPairs: ReconcilePair[];
  unmatchedLiveUids: string[];
  unmatchedBacktestUids: string[];
  computedBy: string;
}

export interface FactorScoreItem {
  factor: string;
  source: 'BUILTIN' | 'EXTRA_JSON' | string;
  kind: 'numeric' | 'categorical' | string;
  sample_count: number;
  rank_ic: number;
  buy_rank_ic?: number | null;
  sell_rank_ic?: number | null;
  effective_abs_ic: number;
  directional_asymmetry: boolean;
  t_stat: number;
  p_value: number;
  q_value: number;
  fdr_significant: boolean;
  top_bottom_spread_r: number;
  monotonicity_score: number;
  best_bucket_label?: string;
  worst_bucket_label?: string;
  orthogonal_selected?: boolean;
  redundant_with?: string | null;
}

export interface MinedRuleCondition {
  feature: string;
  op: string;
  threshold: number;
  abs_value?: boolean;
}

export interface MinedRuleCandidate {
  rule_id: string;
  action: 'ALLOW' | 'BLOCK' | string;
  direction: 'ALL' | 'BUY' | 'SELL' | string;
  conditions: MinedRuleCondition[];
  matched_count: number;
  matched_expectancy_r: number;
  expectancy_gain_r: number;
  net_value_add_r: number;
  p_value: number;
  q_value?: number;
  fdr_significant?: boolean;
  rule_kind?: '1D_TAIL' | '1D_ABS' | '1D_BAND' | '2D_INTERACTION' | string;
  confirm_matched_count?: number;
  confirm_value_add_r?: number | null;
  confirm_passed?: boolean;
  l2_compilable?: boolean;
  rationale?: string;
}

export interface FactorMiningResponse {
  symbol: string;
  sample_count: number;
  executed_count: number;
  baseline_expectancy_r: number;
  factors_scanned: number;
  extra_factors_scanned?: number;
  fdr_significant_count: number;
  fdr_alpha?: number;
  min_bucket_samples?: number;
  purged_overlap_count?: number;
  shadow_filter_net_value_add_r?: number | null;
  ranked_factors: FactorScoreItem[];
  mined_rules: MinedRuleCandidate[];
  computed_by?: string;
  warning?: string;
}

export interface DiagnosisFindings {
  top_edge_zones?: string[];
  top_bleed_zones?: string[];
  live_backtest_drift?: string;
  cautions?: string[];
}

export interface DiagnosisHypothesis {
  title: string;
  target_slot: string;
  rationale: string;
  evidence_summary: string;
  proposed_change: string;
  falsification_criteria: string;
}

export interface DiagnosisRecord {
  diagnosisId: string;
  profileId: string | null;
  symbol: string;
  queryFilter: Record<string, unknown>;
  inputStatsSha256: string;
  sampleCount: number;
  provider: string;
  model: string;
  promptVersion: string;
  findings: DiagnosisFindings;
  hypotheses: DiagnosisHypothesis[];
  tokenUsage: number;
  latencyMs: number;
  createdBy: string;
  createdAtUtcMs: number;
}

export interface ParamBoundSpec {
  min: number;
  max: number;
  step?: number;
  integer?: boolean;
  description?: string;
  category?: string;
  group?: string;
}

export interface EaProfileRecord {
  profileId: string;
  eaName: string;
  symbol: string;
  magicNumber: number | null;
  baseMq5Path: string;
  coreManifestSha256: string;
  coreFiles: string[];
  evolvableSlots: string[];
  paramBounds: Record<string, ParamBoundSpec | Record<string, unknown>>;
  baseSetContent: string;
  baseSetSha256: string;
  status: string;
  createdAtUtcMs: number;
  updatedAtUtcMs: number;
  activeVersionId?: string | null;
  supportedTimeframes?: string[];
  defaultTimeframe?: string;
}

export interface CreateStrategyVersionRequest {
  eaName?: string;
  symbol?: string;
  magicNumber?: number | null;
  baseMq5Path?: string;
  coreFiles?: string[];
  evolvableSlots?: string[];
  paramBounds?: Record<string, ParamBoundSpec | Record<string, unknown>>;
  baseSetContent?: string;
  coreManifestSha256?: string;
  parentVersionId?: string | null;
  originTrialId?: string | null;
  changeReason?: string;
  setAsActive?: boolean;
  supportedTimeframes?: string[];
  defaultTimeframe?: string;
}

export interface StrategyVersionRecord {
  versionId: string;
  profileId: string;
  versionNo: number;
  parentVersionId: string | null;
  originTrialId: string | null;
  eaName: string;
  symbol: string;
  magicNumber: number | null;
  baseMq5Path: string;
  coreManifestSha256: string;
  coreFiles: string[];
  evolvableSlots: string[];
  paramBounds: Record<string, ParamBoundSpec | Record<string, unknown>>;
  baseSetContent: string;
  baseSetSha256: string;
  searchSpaceSha256: string;
  manifest: Record<string, unknown>;
  manifestSha256: string;
  contentFingerprint: string;
  changeReason: string | null;
  legacyUnverified: boolean;
  createdAtUtcMs: number;
  supportedTimeframes?: string[];
  defaultTimeframe?: string;
}

export interface HarnessConfig {
  minOosTrades: number;
  minWfaProfitableFoldRatio: number;
  minOosIsExpectancyRatio: number;
  minStressPf: number;
  minPlateauRetention: number;
  maxMutatedParams: number;
  maxGenerations: number;
  earlyStopPatience: number;
  maxTotalTokens: number;
  defaultProvider: string;
  defaultModel: string;
  trimTopFraction: number;
  trimMinCount: number;
  maxCorrelationExisting: number;
  minEmbargoSec: number;
  maxWallTimeMin: number;
  slippageStressMultiplier?: number;
  plateauPerturbRatio?: number;
  roleModels?: Record<string, string>;
}

export interface CampaignRecord {
  campaignId: string;
  campaignName: string;
  profileId: string;
  seedDiagnosisId: string | null;
  symbol: string;
  evolutionLevel: 'L1_SET' | 'L2_DSL' | 'L3_SLOT_CODE' | string;
  datasetRole: string;
  trainStartUtcMs: number;
  trainEndUtcMs: number;
  validStartUtcMs: number;
  validEndUtcMs: number;
  embargoSec: number;
  wfaFolds: number;
  harnessPolicy: Record<string, unknown>;
  budgetConfig: Record<string, unknown>;
  maxGenerations: number;
  currentGeneration: number;
  totalTrialsN: number;
  tokenUsageTotal: number;
  bestTrialId: string | null;
  bestFitnessScore: number | null;
  status: string;
  stopReason: string | null;
  createdBy: string;
  createdAtUtcMs: number;
  updatedAtUtcMs: number;
  datasetVersionSha256?: string | null;
  regimeFilter?: string | null;
  activeMt5JobId?: string | null;
  strategyVersionId?: string | null;
  frozenProfileSnapshot?: Record<string, unknown> | null;
  manifestSha256?: string | null;
  baseSetSha256?: string | null;
  searchSpaceSha256?: string | null;
  policySha256?: string | null;
  legacyUnverified?: boolean;
  timeframe?: string | null;
  targetParamKeys?: string[];
  researchPrompt?: string | null;
  researchMode?: AiResearchMode | null;
}

export interface CreateCampaignRequest {
  campaignName: string;
  profileId: string;
  seedDiagnosisId?: string | null;
  symbol?: string;
  evolutionLevel?: 'L1_SET' | 'L2_DSL' | 'L3_SLOT_CODE';
  datasetRole?: 'TRAIN_VALID';
  trainStartUtcMs: number;
  trainEndUtcMs: number;
  validStartUtcMs: number;
  validEndUtcMs: number;
  embargoSec?: number;
  wfaFolds?: number;
  maxGenerations?: number;
  budgetConfig?: Record<string, unknown>;
  datasetVersionSha256?: string | null;
  regimeFilter?: string | null;
  strategyVersionId?: string | null;
  timeframe?: string | null;
  targetParamKeys?: string[];
  paramBoundsOverride?: Record<string, ParamBoundSpec>;
  researchPrompt?: string | null;
  researchMode?: AiResearchMode | null;
}

export interface TrialRecord {
  trialId: string;
  campaignId: string;
  generation: number;
  trialSeqNo: number;
  parentTrialId: string | null;
  hypothesis: Record<string, unknown>;
  mutationType: string;
  mutationDiffText: string;
  artifactSha256: string;
  artifactRelPath?: string | null;
  guardrailPassed: boolean;
  guardrailReport?: Record<string, unknown>;
  criticVerdict: string;
  criticReason?: string | null;
  compilePassed?: boolean | null;
  compileRetries?: number;
  mt5JobId: string | null;
  isMetrics?: Record<string, unknown>;
  oosMetrics?: Record<string, unknown>;
  stressMetrics?: Record<string, unknown>;
  plateauMetrics?: Record<string, unknown>;
  gatesVerdict?: Record<string, unknown>;
  fitnessScore: number | null;
  deflatedPenalty: number | null;
  finalVerdict: string;
  rejectCode: string | null;
  rejectDetail: string | null;
  llmTraceSha256?: string | null;
  tokenUsage?: number;
  durationMs: number;
  createdAtUtcMs: number;
  mutatedParams?: Record<string, unknown>;
  artifactContent?: string | null;
  slotRelPath?: string | null;
  strategyVersionId?: string | null;
  manifestSha256?: string | null;
}

export interface EvolutionMemoryRecord {
  memoryId: string;
  campaignId: string;
  trialId: string;
  symbol: string;
  lessonType: string;
  factorTags: string[];
  summaryText: string;
  actionableRule: string;
  confidence: number;
  createdAtUtcMs: number;
}

export interface CandidatePromotionRecord {
  promotionId: string;
  trialId: string;
  profileId: string;
  symbol: string;
  stage: string;
  holdoutPreregId: string | null;
  holdoutPass: boolean | null;
  holdoutSummary: Record<string, unknown>;
  demoAccountId: string | null;
  demoStartUtcMs: number | null;
  demoTradesCount: number;
  exportBundleSha256: string | null;
  reviewerNote: string | null;
  approvedBy: string | null;
  approvedAtUtcMs: number | null;
  createdAtUtcMs: number;
  updatedAtUtcMs: number;
  holdoutSlotId?: string | null;
  exportManifestJson?: string | null;
  strategyVersionId?: string | null;
}

export interface ExportBundleManifest {
  promotionId: string;
  trialId: string;
  profileId: string;
  symbol: string;
  stage: string;
  holdoutPreregId: string;
  coreManifestSha256: string;
  baseSetSha256: string;
  exportBundleSha256: string;
  autoLiveDeployAllowed: boolean;
  generatedAtUtcMs: number;
  generatedBy: string;
  manifestJson: string;
}

export interface TransitionCandidateRequest {
  targetStage: string;
  holdoutPreregId?: string;
  holdoutPass?: boolean;
  holdoutSummary?: Record<string, unknown>;
  demoAccountId?: string;
  demoTradesCount?: number;
  exportBundleSha256?: string;
  reviewerNote?: string;
  holdoutSlotId?: string;
  holdoutReportSha256?: string;
  demoStartUtcMs?: number;
}
