import { apiRequest } from '@/api/client';
import type {
  AlphaRsiHealth,
  AttributionSummary,
  CampaignControlResponse,
  CampaignRecord,
  CandidatePromotionRecord,
  CreateCampaignRequest,
  CreateStrategyVersionRequest,
  DiagnosisRecord,
  DriftSnapshotRecord,
  EaProfileRecord,
  EvolutionMemoryRecord,
  ExitDiagnosticsResponse,
  ExportBundleManifest,
  FactorMiningResponse,
  HarnessConfig,
  HeatmapResponse,
  HoldoutSlotRecord,
  ImportSnapshotsRequest,
  ImportSnapshotsResult,
  MonteCarloResponse,
  ParamBoundSpec,
  ReconcileResponse,
  StrategyVersionRecord,
  TransitionCandidateRequest,
  TrialRecord
} from '@/types/alphaRsi';

export interface DimensionlessFactorSpec {
  key: string;
  label: string;
  kind: string;
}

export function fetchAlphaRsiHealth(): Promise<AlphaRsiHealth> {
  return apiRequest<AlphaRsiHealth>('/mt5/alpha-rsi/health');
}

export function fetchDimensionlessFactors(): Promise<DimensionlessFactorSpec[]> {
  return apiRequest<DimensionlessFactorSpec[]>('/mt5/alpha-rsi/factors');
}

export function importAlphaRsiSnapshots(payload: ImportSnapshotsRequest): Promise<ImportSnapshotsResult> {
  return apiRequest<ImportSnapshotsResult>('/mt5/alpha-rsi/snapshots/import', 'POST', payload);
}

export function importAlphaRsiSample(): Promise<ImportSnapshotsResult> {
  return apiRequest<ImportSnapshotsResult>('/mt5/alpha-rsi/snapshots/import-sample', 'POST');
}

export interface Mt5ArchiveLite {
  archiveId: string;
  name?: string;
  eaName?: string;
  symbol?: string;
  timeframe?: string;
  totalTrades?: number;
  profitFactor?: number;
  netProfit?: number;
}

export async function fetchMt5BacktestArchives(symbol?: string): Promise<Mt5ArchiveLite[]> {
  const suffix = symbol ? `?symbol=${encodeURIComponent(symbol)}` : '';
  const res = await apiRequest<{ archives?: Mt5ArchiveLite[] }>(`/mt5/backtest/archives${suffix}`);
  return res?.archives ?? [];
}

export function importAlphaRsiFromMt5Archive(payload: {
  archiveId: string;
  datasetRole?: 'UNASSIGNED' | 'TRAIN' | 'VALID' | 'LIVE_OBS';
  magicNumber?: number | null;
  profileId?: string | null;
}): Promise<ImportSnapshotsResult> {
  return apiRequest<ImportSnapshotsResult>('/mt5/alpha-rsi/snapshots/import-from-mt5-archive', 'POST', payload);
}

export function fetchAttributionSummary(params: {
  symbol?: string;
  runMode?: string;
  magicNumber?: number | null;
  signalAction?: string;
  fromUtcMs?: number | null;
  toUtcMs?: number | null;
}): Promise<AttributionSummary> {
  const q = new URLSearchParams();
  if (params.symbol) q.set('symbol', params.symbol);
  if (params.runMode) q.set('runMode', params.runMode);
  if (params.magicNumber != null) q.set('magicNumber', String(params.magicNumber));
  if (params.signalAction) q.set('signalAction', params.signalAction);
  if (params.fromUtcMs != null) q.set('fromUtcMs', String(params.fromUtcMs));
  if (params.toUtcMs != null) q.set('toUtcMs', String(params.toUtcMs));
  const suffix = q.toString() ? `?${q.toString()}` : '';
  return apiRequest<AttributionSummary>(`/mt5/alpha-rsi/attribution/summary${suffix}`);
}

export function fetchAttributionHeatmap(payload: {
  symbol?: string;
  runMode?: string;
  magicNumber?: number | null;
  signalAction?: string;
  fromUtcMs?: number | null;
  toUtcMs?: number | null;
  xFactor: string;
  yFactor: string;
  bins: number;
  metric: string;
}): Promise<HeatmapResponse> {
  return apiRequest<HeatmapResponse>('/mt5/alpha-rsi/attribution/heatmap', 'POST', payload);
}

export function fetchExitDiagnostics(payload: {
  symbol?: string;
  runMode?: string;
  magicNumber?: number | null;
  fromUtcMs?: number | null;
  toUtcMs?: number | null;
}): Promise<ExitDiagnosticsResponse> {
  return apiRequest<ExitDiagnosticsResponse>('/mt5/alpha-rsi/attribution/exit-diagnostics', 'POST', payload);
}

export function fetchReconcile(payload: {
  symbol?: string;
  liveSourceRefId?: string;
  backtestSourceRefId?: string;
  magicNumber?: number | null;
  fromUtcMs?: number | null;
  toUtcMs?: number | null;
  toleranceSec?: number;
}): Promise<ReconcileResponse> {
  return apiRequest<ReconcileResponse>('/mt5/alpha-rsi/attribution/reconcile', 'POST', payload);
}

export function fetchFactorMining(payload: {
  symbol?: string;
  runMode?: string;
  magicNumber?: number | null;
  fromUtcMs?: number | null;
  toUtcMs?: number | null;
  quantileBins?: number;
  minBucketSamples?: number;
  fdrAlpha?: number;
  maxRules?: number;
}): Promise<FactorMiningResponse> {
  return apiRequest<FactorMiningResponse>('/mt5/alpha-rsi/attribution/factor-mining', 'POST', payload);
}

export function triggerAiDiagnosis(payload: {
  symbol?: string;
  runMode?: string;
  magicNumber?: number | null;
  signalAction?: string;
  fromUtcMs?: number | null;
  toUtcMs?: number | null;
  xFactor: string;
  yFactor: string;
  provider?: string;
  model?: string;
  profileId?: string | null;
  strategyVersionId?: string | null;
  timeframe?: string | null;
  researchMode?: 'AUTO' | 'GUIDED';
  userPrompt?: string | null;
  eaParamNames?: string[];
}): Promise<DiagnosisRecord> {
  return apiRequest<DiagnosisRecord>('/mt5/alpha-rsi/attribution/ai-diagnose', 'POST', payload);
}

export function fetchDiagnoses(symbol?: string, limit = 20): Promise<DiagnosisRecord[]> {
  const q = new URLSearchParams({ limit: String(limit) });
  if (symbol) q.set('symbol', symbol);
  return apiRequest<DiagnosisRecord[]>(`/mt5/alpha-rsi/diagnoses?${q.toString()}`);
}

export function fetchEaProfiles(): Promise<EaProfileRecord[]> {
  return apiRequest<EaProfileRecord[]>('/mt5/alpha-rsi/profiles');
}

export function saveEaProfile(payload: {
  profileId?: string;
  eaName: string;
  symbol: string;
  magicNumber?: number | null;
  baseMq5Path: string;
  coreFiles?: string[];
  evolvableSlots?: string[];
  paramBounds?: Record<string, ParamBoundSpec>;
  baseSetContent?: string;
  status?: 'ACTIVE' | 'ARCHIVED';
  coreManifestSha256?: string;
  supportedTimeframes?: string[];
  defaultTimeframe?: string;
}): Promise<EaProfileRecord> {
  return apiRequest<EaProfileRecord>('/mt5/alpha-rsi/profiles', 'POST', payload);
}

export function fetchStrategyVersions(profileId: string): Promise<StrategyVersionRecord[]> {
  return apiRequest<StrategyVersionRecord[]>(`/mt5/alpha-rsi/profiles/${encodeURIComponent(profileId)}/versions`);
}

export function createStrategyVersion(
  profileId: string,
  payload: CreateStrategyVersionRequest
): Promise<StrategyVersionRecord> {
  return apiRequest<StrategyVersionRecord>(
    `/mt5/alpha-rsi/profiles/${encodeURIComponent(profileId)}/versions`,
    'POST',
    payload
  );
}

export function fetchHarnessConfig(): Promise<HarnessConfig> {
  return apiRequest<HarnessConfig>('/mt5/alpha-rsi/harness-config');
}

export function saveHarnessConfig(payload: HarnessConfig): Promise<HarnessConfig> {
  return apiRequest<HarnessConfig>('/mt5/alpha-rsi/harness-config', 'PUT', payload);
}

export function fetchCampaigns(): Promise<CampaignRecord[]> {
  return apiRequest<CampaignRecord[]>('/mt5/alpha-rsi/campaigns');
}

export function createCampaign(payload: CreateCampaignRequest): Promise<CampaignRecord> {
  return apiRequest<CampaignRecord>('/mt5/alpha-rsi/campaigns', 'POST', payload);
}

export function startCampaign(campaignId: string): Promise<CampaignControlResponse> {
  return apiRequest<CampaignControlResponse>(
    `/mt5/alpha-rsi/campaigns/${encodeURIComponent(campaignId)}/start`,
    'POST'
  );
}

export function stopCampaign(campaignId: string): Promise<CampaignControlResponse> {
  return apiRequest<CampaignControlResponse>(
    `/mt5/alpha-rsi/campaigns/${encodeURIComponent(campaignId)}/stop`,
    'POST'
  );
}

export function runMonteCarlo(payload: {
  oosTradeReturnsPct: number[];
  iterations?: number;
  blockSize?: number;
  missedFillProb?: number;
}): Promise<MonteCarloResponse> {
  return apiRequest<MonteCarloResponse>('/mt5/alpha-rsi/verification/monte-carlo', 'POST', payload);
}

export function fetchCampaignTrials(campaignId: string): Promise<TrialRecord[]> {
  return apiRequest<TrialRecord[]>(`/mt5/alpha-rsi/campaigns/${encodeURIComponent(campaignId)}/trials`);
}

export function fetchCampaignMemories(campaignId: string, limit = 30): Promise<EvolutionMemoryRecord[]> {
  return apiRequest<EvolutionMemoryRecord[]>(
    `/mt5/alpha-rsi/campaigns/${encodeURIComponent(campaignId)}/memories?limit=${limit}`
  );
}

export function fetchCandidates(): Promise<CandidatePromotionRecord[]> {
  return apiRequest<CandidatePromotionRecord[]>('/mt5/alpha-rsi/candidates');
}

export function transitionCandidate(
  promotionId: string,
  payload: TransitionCandidateRequest
): Promise<CandidatePromotionRecord> {
  return apiRequest<CandidatePromotionRecord>(
    `/mt5/alpha-rsi/candidates/${encodeURIComponent(promotionId)}/transition`,
    'POST',
    payload
  );
}

export function fetchHoldoutSlots(symbol?: string): Promise<HoldoutSlotRecord[]> {
  const suffix = symbol ? `?symbol=${encodeURIComponent(symbol)}` : '';
  return apiRequest<HoldoutSlotRecord[]>(`/mt5/alpha-rsi/holdout-slots${suffix}`);
}

export function registerHoldoutSlot(payload: {
  symbol: string;
  windowStartUtcMs: number;
  windowEndUtcMs: number;
  datasetSha256: string;
}): Promise<HoldoutSlotRecord> {
  return apiRequest<HoldoutSlotRecord>('/mt5/alpha-rsi/holdout-slots', 'POST', payload);
}

export function consumeHoldoutSlot(
  slotId: string,
  promotionId: string
): Promise<HoldoutSlotRecord> {
  return apiRequest<HoldoutSlotRecord>(
    `/mt5/alpha-rsi/holdout-slots/${encodeURIComponent(slotId)}/consume`,
    'POST',
    { promotionId }
  );
}

export function fetchDriftSnapshots(promotionId?: string, limit = 30): Promise<DriftSnapshotRecord[]> {
  const q = new URLSearchParams({ limit: String(limit) });
  if (promotionId) q.set('promotionId', promotionId);
  return apiRequest<DriftSnapshotRecord[]>(`/mt5/alpha-rsi/drift-snapshots?${q.toString()}`);
}

export function evaluateDrift(payload: {
  promotionId: string;
  accountId?: string;
  runMode?: 'DEMO' | 'LIVE';
  oosBaselineExpectancyR?: number;
  liveRMultiples?: number[];
  baselineFeatureValues?: number[];
  liveFeatureValues?: number[];
  expectedSlippagePips?: number | null;
  liveAvgSlippagePips?: number | null;
}): Promise<DriftSnapshotRecord> {
  return apiRequest<DriftSnapshotRecord>('/mt5/alpha-rsi/drift-snapshots/evaluate', 'POST', payload);
}

export function fetchCandidateExportManifest(promotionId: string): Promise<ExportBundleManifest> {
  return apiRequest<ExportBundleManifest>(
    `/mt5/alpha-rsi/candidates/${encodeURIComponent(promotionId)}/export-manifest`
  );
}
