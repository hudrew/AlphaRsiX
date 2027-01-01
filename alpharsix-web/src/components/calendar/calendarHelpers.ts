import type { CalendarEvent } from '@/types/alpharsix';

export type ElTagType = 'primary' | 'success' | 'warning' | 'danger' | 'info';

export interface EventPreset {
  key: string;
  shortLabel: string;
  label: string;
  eventName: string;
  currency: string;
  category: string;
  importance: string;
  goldImpactMode: string;
  forecast: string;
  previous: string;
  scheduleHint: string;
  notes: string;
}

export interface CalendarEventFormState {
  eventName: string;
  currency: string;
  category: string;
  importance: string;
  bjtDateTime: string;
  goldImpactMode: string;
  previous: string;
  forecast: string;
  actual: string;
  notes: string;
}

export interface ManualSimFormState {
  currency: string;
  eventName: string;
  actual: string;
  forecast: string;
}

export interface OutlookTimeframeRow {
  timeframe: string;
  alpharsix: string;
  dir: string;
  emaAlignment: string;
  rsi14: number;
  macdHist: number;
  bollSqueeze: boolean;
  bollWidthPct: number;
}

export interface OutlookScenario {
  key: string;
  title: string;
  tone: string;
  verdictTag: string;
  trigger: string;
  analysis: string;
}

export interface CalendarOutlookData {
  technicalBias?: string;
  technicalBiasScore: number;
  technicalBiasLabel?: string;
  overallAlignmentScore: number;
  squeezeTimeframes?: string[];
  overboughtTimeframes?: string[];
  oversoldTimeframes?: string[];
  hasLiveIndicatorData?: boolean;
  targetEvent?: CalendarEvent | null;
  meetingsWithoutReleaseTime?: Array<{ bank: string; localDate: string }>;
  postEventVerdict?: {
    published?: boolean;
    alignedWithTechnical?: boolean;
    summary?: string;
  } | null;
  keyLevels?: {
    vahResistance?: number;
    pocPivot?: number;
    livePrice?: number;
    valSupport?: number;
  } | null;
  historicalImpact?: {
    status?: string;
    profileName?: string;
    sampleCount?: number;
    median15mPips?: number;
    p9015mPips?: number;
    median1hPips?: number;
    p901hPips?: number;
    dualSweep15mPct?: number;
    dualSweep1hPct?: number;
  } | null;
  timeframeBreakdown?: OutlookTimeframeRow[];
  scenarios?: OutlookScenario[];
}

export interface AiNewsImpactResult {
  severity: string;
  recommendedBlackoutBeforeSec: number;
  recommendedBlackoutAfterSec: number;
  macroBias: string;
  impactSummary: string;
}

export interface AiNewsImpactInput {
  currency?: string;
  country?: string;
  importance?: string;
  eventName?: string;
  eventUtcMs?: number;
  actual?: string;
  forecast?: string;
  previous?: string;
}

export const CALENDAR_PRESETS: EventPreset[] = [
  {
    key: 'NFP',
    shortLabel: '非农 NFP',
    label: '美国非农就业人口 (NFP)',
    eventName: '美国非农就业人口变动 (US Non-Farm Payrolls / NFP)',
    currency: 'USD',
    category: 'NFP',
    importance: 'HIGH',
    goldImpactMode: 'INVERSE_USD',
    forecast: '185K',
    previous: '190K',
    scheduleHint: '每月首个周五 20:30 / 21:30 BJT',
    notes: '黄金第一波动引擎：非农大幅低于预期且失业率上升时，美元与美债收益率跳水，黄金易触发单边拉升。'
  },
  {
    key: 'CPI',
    shortLabel: '美国 CPI',
    label: '美国 CPI / 核心 CPI 通胀数据',
    eventName: '美国 CPI & 核心 CPI 消费者物价指数 (US CPI)',
    currency: 'USD',
    category: 'CPI',
    importance: 'HIGH',
    goldImpactMode: 'INVERSE_USD',
    forecast: '2.6%',
    previous: '2.7%',
    scheduleHint: '每月中旬周三 20:30 / 21:30 BJT',
    notes: '通胀粘性核心锚点：核心 CPI 超预期压制降息定价、短线利空黄金；通胀回落则迅速引爆黄金多头。'
  },
  {
    key: 'FOMC',
    shortLabel: 'FOMC 议息',
    label: '美联储 FOMC 利率决议 & 点阵图',
    eventName: '美联储 FOMC 利率决议与政策声明 (Fed Rate Decision)',
    currency: 'USD',
    category: 'FOMC',
    importance: 'HIGH',
    goldImpactMode: 'INVERSE_USD',
    forecast: '4.25%',
    previous: '4.50%',
    scheduleHint: '议息周四凌晨 02:00 / 03:00 BJT',
    notes: '决议公布瞬间极易出现双向扫损，30 分钟后的鲍威尔新闻发布会往往决定最终趋势方向。'
  },
  {
    key: 'PCE',
    shortLabel: '核心 PCE',
    label: '美国核心 PCE 物价指数',
    eventName: '美国核心 PCE 物价指数 (US Core PCE)',
    currency: 'USD',
    category: 'PCE',
    importance: 'HIGH',
    goldImpactMode: 'INVERSE_USD',
    forecast: '2.5%',
    previous: '2.6%',
    scheduleHint: '每月末周五 20:30 / 21:30 BJT',
    notes: '美联储最核心通胀指标，常在月末收周线时与 H4/D1 指标共振形成趋势延续。'
  },
  {
    key: 'CLAIMS',
    shortLabel: '初请失业金',
    label: '美国当周初请失业金人数',
    eventName: '美国当周初请失业金人数 (Initial Jobless Claims)',
    currency: 'USD',
    category: 'JOBS',
    importance: 'MEDIUM',
    goldImpactMode: 'DIRECT_GOLD',
    forecast: '220K',
    previous: '218K',
    scheduleHint: '每周四 20:30 / 21:30 BJT',
    notes: '高频就业风向标：初请人数超预期上升反映就业降温，利多黄金。'
  },
  {
    key: 'GEO',
    shortLabel: '地缘/避险事件',
    label: '地缘冲突 / 关税 / 央行购金大事件',
    eventName: '全球地缘局势升级与避险资金异动事件',
    currency: 'GEO',
    category: 'GEOPOLITICAL',
    importance: 'HIGH',
    goldImpactMode: 'DIRECT_GOLD',
    forecast: '',
    previous: '',
    scheduleHint: '突发性 / 关键外交与关税节点',
    notes: '避险情绪与主权去美元化买盘驱动：往往打破常规美元负相关，推动黄金无视超买强势上行。'
  }
];

export function formatBjtFull(utcMs?: number): string {
  if (!utcMs) return '--';
  return new Date(utcMs + 8 * 3600_000).toISOString().replace('T', ' ').slice(0, 16);
}

export function formatBjtShort(utcMs?: number): string {
  if (!utcMs) return '--';
  return new Date(utcMs + 8 * 3600_000).toISOString().replace('T', ' ').slice(5, 16);
}

export function formatCountdownMini(utcMs: number, nowMs: number): string {
  const diffMin = Math.round((utcMs - nowMs) / 60_000);
  if (Math.abs(diffMin) <= 5) return '⚡ 公布窗口期';
  if (diffMin > 0) {
    if (diffMin < 60) return `${diffMin} 分钟后`;
    const h = Math.floor(diffMin / 60);
    if (h < 24) return `${h} 小时 ${diffMin % 60} 分后`;
    return `${Math.floor(h / 24)} 天 ${h % 24} 小时后`;
  }
  const agoMin = Math.abs(diffMin);
  if (agoMin < 60) return `${agoMin} 分钟前`;
  const h = Math.floor(agoMin / 60);
  if (h < 24) return `${h} 小时前`;
  return `${Math.floor(h / 24)} 天前`;
}

export function formatSymbolPrice(value: unknown, symbol: string): string {
  const n = Number(value);
  if (!Number.isFinite(n) || n <= 0) return '--';
  const dec = symbol.startsWith('XAU') ? 2 : (symbol.endsWith('JPY') ? 3 : 5);
  return n.toFixed(dec);
}

export function rsiColor(v: number): string {
  if (v >= 70) return 'var(--apple-red)';
  if (v <= 30) return 'var(--apple-green)';
  return 'var(--apple-blue)';
}

export function biasColor(bias?: string): string {
  if (bias === 'BULLISH') return 'var(--apple-green)';
  if (bias === 'BEARISH') return 'var(--apple-red)';
  return 'var(--apple-orange)';
}

export function categoryLabel(cat?: string): string {
  const map: Record<string, string> = {
    NFP: '非农就业',
    CPI: '通胀 CPI',
    FOMC: '美联储 FOMC',
    PCE: '核心 PCE',
    JOBS: '就业数据',
    PMI_GDP: 'PMI/增长',
    CENTRAL_BANK: '央行利率',
    GEOPOLITICAL: '地缘避险',
    OTHER: '宏观事件'
  };
  return (cat && map[cat]) || cat || '宏观';
}

export function sensitivityLabel(s?: string): string {
  if (s === 'EXTREME') return '黄金核弹级影响';
  if (s === 'HIGH') return '黄金高敏感';
  if (s === 'MEDIUM') return '黄金中敏感';
  return '一般影响';
}

export function sensitivityTagType(s?: string): ElTagType {
  if (s === 'EXTREME') return 'danger';
  if (s === 'HIGH') return 'warning';
  return 'info';
}

export function goldModeLabel(m?: string): string {
  if (m === 'DIRECT_GOLD') return '实值高/升级 → 利多黄金';
  if (m === 'NEUTRAL_VOLATILITY') return '双向高波（看措辞鹰鸽）';
  return '实值高 → 利多美元/利空黄金';
}

export function goldModeShort(m?: string): string {
  if (m === 'DIRECT_GOLD') return '高值利多金';
  if (m === 'NEUTRAL_VOLATILITY') return '双向高波';
  return '高值利空金';
}

export function goldModeTagType(m?: string): ElTagType {
  if (m === 'DIRECT_GOLD') return 'success';
  if (m === 'NEUTRAL_VOLATILITY') return 'warning';
  return 'info';
}

export function toBjtInputString(utcMs: number): string {
  return new Date(utcMs + 8 * 3600_000).toISOString().replace('T', ' ').slice(0, 19);
}

export function bjtInputToUtcMs(bjtStr: string): number {
  const normalized = bjtStr.trim().replace(' ', 'T') + '+08:00';
  return Date.parse(normalized);
}

export function errorMessageOf(err: unknown): string {
  if (err instanceof Error) return err.message;
  if (typeof err === 'string') return err;
  return String(err ?? '未知错误');
}
