import { apiRequest } from '@/api/client';
import type {
  AlphaRsiHealth,
  AttributionSummary,
  DiagnosisRecord,
  EaProfileRecord,
  HarnessConfig,
  HeatmapResponse,
  ImportSnapshotsRequest,
  ImportSnapshotsResult
} from '@/types/alphaRsi';

export function fetchAlphaRsiHealth(): Promise<AlphaRsiHealth> {
  return apiRequest<AlphaRsiHealth>('/mt5/alpha-rsi/health');
}

export function importAlphaRsiSnapshots(payload: ImportSnapshotsRequest): Promise<ImportSnapshotsResult> {
  return apiRequest<ImportSnapshotsResult>('/mt5/alpha-rsi/snapshots/import', 'POST', payload);
}

export function importAlphaRsiSample(): Promise<ImportSnapshotsResult> {
  return apiRequest<ImportSnapshotsResult>('/mt5/alpha-rsi/snapshots/import-sample', 'POST');
}

export function fetchAttributionSummary(params: {
  symbol?: string;
  runMode?: string;
  magicNumber?: number | null;
  signalAction?: string;
}): Promise<AttributionSummary> {
  const q = new URLSearchParams();
  if (params.symbol) q.set('symbol', params.symbol);
  if (params.runMode) q.set('runMode', params.runMode);
  if (params.magicNumber != null) q.set('magicNumber', String(params.magicNumber));
  if (params.signalAction) q.set('signalAction', params.signalAction);
  const suffix = q.toString() ? `?${q.toString()}` : '';
  return apiRequest<AttributionSummary>(`/mt5/alpha-rsi/attribution/summary${suffix}`);
}

export function fetchAttributionHeatmap(payload: {
  symbol?: string;
  runMode?: string;
  magicNumber?: number | null;
  signalAction?: string;
  xFactor: string;
  yFactor: string;
  bins: number;
  metric: string;
}): Promise<HeatmapResponse> {
  return apiRequest<HeatmapResponse>('/mt5/alpha-rsi/attribution/heatmap', 'POST', payload);
}

export function triggerAiDiagnosis(payload: {
  symbol?: string;
  runMode?: string;
  magicNumber?: number | null;
  signalAction?: string;
  xFactor: string;
  yFactor: string;
  provider?: string;
  model?: string;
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
  baseSetContent?: string;
}): Promise<EaProfileRecord> {
  return apiRequest<EaProfileRecord>('/mt5/alpha-rsi/profiles', 'POST', payload);
}

export function fetchHarnessConfig(): Promise<HarnessConfig> {
  return apiRequest<HarnessConfig>('/mt5/alpha-rsi/harness-config');
}

export function saveHarnessConfig(payload: HarnessConfig): Promise<HarnessConfig> {
  return apiRequest<HarnessConfig>('/mt5/alpha-rsi/harness-config', 'PUT', payload);
}
