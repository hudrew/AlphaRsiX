export type OverlayGroupKey = 'trend' | 'volume' | 'signal';

export const OVERLAY_GROUPS: ReadonlyArray<{ key: OverlayGroupKey; label: string }> = [
  { key: 'trend', label: '均线与通道' },
  { key: 'volume', label: '筹码与关键位' },
  { key: 'signal', label: '信号与标注' },
];

export const OVERLAY_ITEMS = [
  { key: 'ema', label: 'EMA', group: 'trend', desc: 'EMA 9/21/55/200 多周期均线', defaultVisible: false },
  { key: 'boll', label: 'BOLL', group: 'trend', desc: '布林带 (20, 2) 波动率通道', defaultVisible: false },
  { key: 'vwap', label: 'VWAP', group: 'trend', desc: '盘口成交量加权均价', defaultVisible: false },
  { key: 'vpvr', label: 'VPVR筹码', group: 'volume', desc: '右侧价位成交分布与控盘价 POC', defaultVisible: false },
  { key: 'keyLevels', label: '关键位/扫损', group: 'volume', desc: '支撑阻力共振带与扫损流动性区', defaultVisible: false },
  { key: 'signals', label: '信号', group: 'signal', desc: '多周期状态切态与 AI 复核标记', defaultVisible: false },
  { key: 'bombs', label: '资金炸弹', group: 'signal', desc: '放量突破与扫损吸收资金炸弹', defaultVisible: false },
  { key: 'bands', label: '状态底色', group: 'signal', desc: '行情状态背景色带', defaultVisible: false },
  { key: 'calendar', label: '财经事件', group: 'signal', desc: '高危财经事件时间竖线', defaultVisible: false },
  { key: 'ribbon', label: '高周期带', group: 'signal', desc: '顶部 M15/H1/H4 高周期状态带', defaultVisible: false },
] as const;

export const SUB_TABS = [
  { key: 'NONE', label: '关闭副图', desc: '隐藏副图，主图蜡烛视野最大化' },
  { key: 'MACD', label: 'MACD', desc: '指数平滑异同移动平均线 (12,26,9)' },
  { key: 'RSI', label: 'RSI', desc: '相对强弱指标 (14)，70/30 超买超卖' },
  { key: 'KDJ', label: 'KDJ', desc: '随机摆动指标 (9,3,3)' },
  { key: 'VOL', label: 'VOL', desc: '成交量柱状图与量能变化' },
  { key: 'ORDERFLOW', label: '订单流CVD', desc: '近似主动买卖 Delta 与日内累计 CVD' },
  { key: 'ATR', label: 'ATR(14)', desc: 'Wilder 平均真实波幅（绝对波动尺度）' },
  { key: 'ALPHARSIX', label: '量化特征', desc: 'R_ATR / ER / ADX / CHOP 引擎特征曲线' },
] as const;

export const CANDLE_WINDOW_OPTIONS = [
  { value: 60, label: '60根' },
  { value: 120, label: '120根' },
  { value: 240, label: '240根' },
  { value: 0, label: '全部' },
] as const;

export const MAX_CHART_PRESETS = 8;

export type OverlayKey = typeof OVERLAY_ITEMS[number]['key'];
export type SubMode = typeof SUB_TABS[number]['key'];
export type CandleWindow = typeof CANDLE_WINDOW_OPTIONS[number]['value'];

export interface ChartIndicatorPrefs {
  overlays: Record<OverlayKey, boolean>;
  subMode: SubMode;
  candleWindow: CandleWindow;
}

export interface ChartIndicatorPreset {
  id: string;
  name: string;
  prefs: ChartIndicatorPrefs;
  builtin?: boolean;
}

export const DEFAULT_CHART_INDICATOR_PREFS = Object.freeze({
  overlays: Object.freeze(Object.fromEntries(OVERLAY_ITEMS.map(({ key, defaultVisible }) =>
    [key, defaultVisible])) as ChartIndicatorPrefs['overlays']),
  subMode: 'NONE' as SubMode,
  candleWindow: 60 as CandleWindow,
});

function asRecord(value: unknown): Record<string, unknown> {
  return value !== null && typeof value === 'object' && !Array.isArray(value)
    ? value as Record<string, unknown> : {};
}

export function sanitizeChartIndicatorPrefs(value?: unknown): ChartIndicatorPrefs {
  const raw = asRecord(value);
  const rawOverlays = asRecord(raw.overlays);
  const overlays = { ...DEFAULT_CHART_INDICATOR_PREFS.overlays };
  for (const { key } of OVERLAY_ITEMS) {
    if (typeof rawOverlays[key] === 'boolean') overlays[key] = rawOverlays[key];
  }
  return {
    overlays,
    subMode: SUB_TABS.find(({ key }) => key === raw.subMode)?.key ?? DEFAULT_CHART_INDICATOR_PREFS.subMode,
    candleWindow: CANDLE_WINDOW_OPTIONS.find(({ value }) => value === raw.candleWindow)?.value
      ?? DEFAULT_CHART_INDICATOR_PREFS.candleWindow,
  };
}

export function countActiveIndicators(prefs: Pick<ChartIndicatorPrefs, 'overlays' | 'subMode'>): number {
  let count = 0;
  for (const { key } of OVERLAY_ITEMS) {
    if (prefs.overlays[key]) count++;
  }
  if (prefs.subMode !== 'NONE') count++;
  return count;
}

export function sanitizeChartIndicatorPresets(raw: unknown): ChartIndicatorPreset[] {
  if (!Array.isArray(raw)) return [];
  const out: ChartIndicatorPreset[] = [];
  const seen = new Set<string>();
  for (const item of raw) {
    const rec = asRecord(item);
    const id = typeof rec.id === 'string' ? rec.id.trim() : '';
    const name = typeof rec.name === 'string' ? rec.name.trim() : '';
    if (!id || id.length > 64 || !name || name.length > 40 || seen.has(id)) continue;
    seen.add(id);
    out.push({ id, name, prefs: sanitizeChartIndicatorPrefs(rec.prefs) });
    if (out.length >= MAX_CHART_PRESETS) break;
  }
  return out;
}

export const BUILTIN_CHART_PRESETS: readonly ChartIndicatorPreset[] = [
  {
    id: 'builtin-bare',
    name: '纯裸 K (0 指标)',
    builtin: true,
    prefs: sanitizeChartIndicatorPrefs({}),
  },
  {
    id: 'builtin-trend',
    name: '趋势均线 (EMA + MACD)',
    builtin: true,
    prefs: sanitizeChartIndicatorPrefs({
      overlays: { ema: true },
      subMode: 'MACD',
      candleWindow: 120,
    }),
  },
  {
    id: 'builtin-gold-scalp',
    name: '黄金短线 (VPVR + 关键位 + ATR)',
    builtin: true,
    prefs: sanitizeChartIndicatorPrefs({
      overlays: { vpvr: true, keyLevels: true },
      subMode: 'ATR',
      candleWindow: 60,
    }),
  },
];
