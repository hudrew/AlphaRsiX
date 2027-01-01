import type { ChartAiAssessment, ChartBarPoint, ChartVpData } from '@/components/chart/buildUnifiedChartOption';
import type { KeyLevelsSnapshotDto } from '@/components/chart/keyLevelsOverlay';
import type { VerifiedVolumeMode } from '@/utils/chartVolumeTools';

export interface ChartBarItem extends ChartBarPoint {
  ct: number;
  conf?: number;
  volPct?: number | null;
  pos?: number | null;
  extra?: number | null;
  halt?: boolean;
  volRatio?: number | null;
  ofMode?: string | null;
  ofDelta?: number | null;
  ofCvd?: number | null;
  ofBuyRatio?: number | null;
  bombDir?: string;
  bombReason?: string;
  closed?: boolean | null;
  volume?: number | null;
  volumeMode?: VerifiedVolumeMode | string | null;
}

export interface HigherTfRibbonSegment {
  startUtcMs: number;
  endUtcMs: number;
  alpharsix: string;
  direction: string;
}

export interface ChartRibbonBlock extends HigherTfRibbonSegment {
  leftPct: number;
  widthPct: number;
}

export interface ChartPayloadDto {
  runId?: string;
  symbol?: string;
  timeframe?: string;
  slice?: string;
  bars?: ChartBarItem[];
  volumeProfile?: ChartVpData | null;
  keyLevels?: KeyLevelsSnapshotDto | null;
  referenceLevels?: unknown;
  higherTfRibbon?: Record<string, HigherTfRibbonSegment[]>;
  aiAssessments?: ChartAiAssessment[];
  [key: string]: unknown;
}

export interface ChartNoteRecord {
  id: string;
  barUtcMs: number;
  price: number;
  tag: string;
  content: string;
}

export interface ChartDiagResult {
  symbol: string;
  timeframe: string;
  utcTimestampMs: number;
  aiAlpharsix: string;
  aiDirection: string;
  aiConfidence: number;
  vetoRecommended?: boolean;
  reasoningSummary?: string;
  keyPatterns?: string[];
  provider?: string;
  model?: string;
  fromCache?: boolean;
  latencyMs?: number;
}

export interface ChartDataZoomEvent {
  start?: number;
  end?: number;
  startValue?: number;
  endValue?: number;
  batch?: Array<{
    start?: number;
    end?: number;
    startValue?: number;
    endValue?: number;
  }>;
}

export interface ChartAxisPointerEvent {
  axesInfo?: Array<{ value?: unknown }>;
}

export interface ChartClickEvent {
  dataIndex?: unknown;
}

export function formatVolumeToolReason(reason: string | null | undefined, fallback: string): string {
  if (!reason) return fallback;
  if (['UNKNOWN_VOLUME_PROVENANCE', 'VOLUME_MODE_MISMATCH', 'MIXED_VOLUME_MODES', 'INVALID_VOLUME'].includes(reason)) {
    return '暂无所选口径的核验量；不使用原有估算量代替';
  }
  if (reason === 'ANCHOR_NOT_COVERED') return '数据未覆盖锚点';
  if (reason === 'INSUFFICIENT_BASELINE') return '预热样本不足';
  if (reason === 'INVALID_ANCHOR') return '请先选一根有效 K 线';
  return '当前区间数据不足或无法核验';
}

export function toChartErrorMessage(err: unknown, fallback = '操作失败'): string {
  if (err instanceof Error && err.message) return err.message;
  if (typeof err === 'string' && err) return err;
  return fallback;
}
