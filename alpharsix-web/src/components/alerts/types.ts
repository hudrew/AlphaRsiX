import type { LiveAlert } from '@/types/alpharsix';

export interface AlertFormState {
  enabled: boolean;
  cooldownSec: number;
  minSeverity: string;
  monitoredSymbols: string[];
  monitoredTimeframes: string[];
  enableEmaCross: boolean;
  enableMacdCross: boolean;
  enableRsiExtreme: boolean;
  enableKdjCross: boolean;
  enableBollBreakout: boolean;
  enableBollSqueeze: boolean;
  enablePocBreakout: boolean;
  enableVolumeSpike: boolean;
  enableAlpharsixResonance: boolean;
  enableCapitalBomb: boolean;
  enableKeyLevelBreakout: boolean;
  enableLiquiditySweep: boolean;
  keyLevelMinStrength: number;
  quietHoursEnabled: boolean;
  quietHoursStartBjt: number;
  quietHoursEndBjt: number;
  quietHoursAllowHigh: boolean;
  webhookEnabled: boolean;
  webhookUrl: string;
}

export interface AlertInstrumentRow {
  symbol: string;
  assetClass: string;
  profile: string;
  hasLiveData: boolean;
  alertCount: number;
  highCount: number;
  latestAlert: LiveAlert | null;
}

export interface WebhookChannelSummary {
  id: string;
  name: string;
  type?: string;
  provider?: string;
  enabled: boolean;
}

export interface CustomAlertRuleItem {
  id: string;
  enabled?: boolean;
  symbol: string;
  conditionType: string;
  targetAlpharsix?: string;
  threshold?: number | string;
  timeframe?: string;
  oneShot?: boolean;
  cooldownSec?: number;
  triggerCount?: number;
  note?: string;
}

export interface AlertQualityEntry {
  alertType: string;
  category: string;
  evaluatedCount: number;
  winRate: number;
  avgForwardRetAtr: number;
  avgMfeAtr: number;
  avgMaeAtr: number;
  alignedCount: number;
  unalignedCount: number;
  alignedWinRate: number;
  alpharsixFilterLift: number;
  qualityGrade: string;
}

export interface AlertQualityReport {
  totalAlertsEvaluated: number;
  overallWinRate: number;
  overallAlignedWinRate: number;
  overallUnalignedWinRate: number;
  byAlertType?: AlertQualityEntry[];
}

export interface AlertLifecycleState {
  status?: 'ACTIVE' | 'ACKNOWLEDGED' | 'DISMISSED' | string;
}

export function customCondLabel(type: string): string {
  const map: Record<string, string> = {
    PRICE_ABOVE: '价格上破',
    PRICE_BELOW: '价格跌破',
    ALIGNMENT_ABOVE: '多头共振达标',
    ALIGNMENT_BELOW: '空头共振达标',
    ALPHARSIX_ENTER: '进入指定状态',
    HALT_EXIT: '解除熔断'
  };
  return map[type] || type;
}

export function assetClassLabel(ac: string): string {
  if (ac === 'METAL') return '贵金属';
  if (ac === 'FX_MAJOR') return '主流直盘';
  if (ac === 'FX_CROSS') return '交叉盘';
  return ac || '其他';
}

export function severityLabel(sev: string): string {
  if (sev === 'HIGH') return '仅高优先级 (HIGH)';
  if (sev === 'MEDIUM') return '中及以上 (MEDIUM+)';
  return '全部级别 (INFO+)';
}

export function getAlertErrorMessage(err: unknown, fallback = '操作失败'): string {
  if (err instanceof Error && err.message) return err.message;
  if (typeof err === 'string' && err) return err;
  return fallback;
}
