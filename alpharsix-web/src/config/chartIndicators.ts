export const OVERLAY_ITEMS = [
  { key: 'ema', label: 'EMA', defaultVisible: true },
  { key: 'boll', label: 'BOLL', defaultVisible: false },
  { key: 'vwap', label: 'VWAP', defaultVisible: false },
  { key: 'vpvr', label: 'VPVR筹码', defaultVisible: true },
  { key: 'keyLevels', label: '关键位/扫损', defaultVisible: true },
  { key: 'bombs', label: '资金炸弹', defaultVisible: true },
  { key: 'bands', label: '状态底色', defaultVisible: false },
  { key: 'signals', label: '信号', defaultVisible: true },
  { key: 'calendar', label: '财经事件', defaultVisible: true },
  { key: 'ribbon', label: '高周期带', defaultVisible: true },
] as const;

export const SUB_TABS = [
  { key: 'MACD', label: 'MACD' },
  { key: 'RSI', label: 'RSI' },
  { key: 'KDJ', label: 'KDJ' },
  { key: 'VOL', label: 'VOL' },
  { key: 'ORDERFLOW', label: '订单流CVD' },
  { key: 'ATR', label: 'ATR(14)' },
  { key: 'ALPHARSIX', label: '量化特征' },
] as const;

export const CANDLE_WINDOW_OPTIONS = [
  { value: 60, label: '60根' },
  { value: 120, label: '120根' },
  { value: 240, label: '240根' },
  { value: 0, label: '全部' },
] as const;

export type OverlayKey = typeof OVERLAY_ITEMS[number]['key'];
export type SubMode = typeof SUB_TABS[number]['key'];
export type CandleWindow = typeof CANDLE_WINDOW_OPTIONS[number]['value'];
export interface ChartIndicatorPrefs {
  overlays: Record<OverlayKey, boolean>;
  subMode: SubMode;
  candleWindow: CandleWindow;
}

export const DEFAULT_CHART_INDICATOR_PREFS = Object.freeze({
  overlays: Object.freeze(Object.fromEntries(OVERLAY_ITEMS.map(({key, defaultVisible}) =>
    [key, defaultVisible])) as ChartIndicatorPrefs['overlays']),
  subMode: 'MACD' as SubMode,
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
    subMode: SUB_TABS.find(({key}) => key === raw.subMode)?.key ?? DEFAULT_CHART_INDICATOR_PREFS.subMode,
    candleWindow: CANDLE_WINDOW_OPTIONS.find(({value}) => value === raw.candleWindow)?.value
      ?? DEFAULT_CHART_INDICATOR_PREFS.candleWindow,
  };
}
