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
  guardrailPassed: boolean;
  criticVerdict: string;
  mt5JobId: string | null;
  fitnessScore: number | null;
  deflatedPenalty: number | null;
  finalVerdict: string;
  rejectCode: string | null;
  rejectDetail: string | null;
  durationMs: number;
  createdAtUtcMs: number;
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
}
