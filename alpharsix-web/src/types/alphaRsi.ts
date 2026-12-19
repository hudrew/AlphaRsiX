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

export interface EaProfileRecord {
  profileId: string;
  eaName: string;
  symbol: string;
  magicNumber: number | null;
  baseMq5Path: string;
  coreManifestSha256: string;
  coreFiles: string[];
  evolvableSlots: string[];
  paramBounds: Record<string, unknown>;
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
}
