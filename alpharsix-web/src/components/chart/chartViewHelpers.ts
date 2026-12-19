import { formatBjt } from '@/api/client';

export interface ChartOhlcBar {
  o: number;
  h: number;
  l: number;
  c: number;
}

export interface ChartPaletteColors {
  axisLabel: string;
  up: string;
  down: string;
  accentBlue: string;
}

export function formatPrice(value: number, decimals: number): string {
  return Number(value).toFixed(decimals);
}

export function formatOptionalPrice(value: number | null | undefined, decimals: number): string {
  return value == null || Number.isNaN(value) ? '--' : Number(value).toFixed(decimals);
}

export function formatDecimal(value: number | null | undefined, decimals: number): string {
  return value == null || Number.isNaN(value) ? '--' : Number(value).toFixed(decimals);
}

export function formatBjtShort(ms: number): string {
  return formatBjt(ms).slice(6, 11);
}

export function barDirectionClass(bar: Pick<ChartOhlcBar, 'o' | 'c'>): 'up' | 'down' {
  return bar.c >= bar.o ? 'up' : 'down';
}

export function resolveRsiColor(value: number | undefined, palette: ChartPaletteColors): string {
  if (value == null) return palette.axisLabel;
  if (value >= 70) return palette.down;
  if (value <= 30) return palette.up;
  return palette.accentBlue;
}

export function formatBarDeltaValue(bar: Pick<ChartOhlcBar, 'o' | 'c'>, decimals: number): string {
  const diff = bar.c - bar.o;
  const pct = bar.o ? (diff / bar.o) * 100 : 0;
  const sign = diff >= 0 ? '+' : '';
  return `${sign}${diff.toFixed(decimals)} (${sign}${pct.toFixed(2)}%)`;
}

export function formatBarAmplitude(bar: Pick<ChartOhlcBar, 'h' | 'l'>): string {
  const amp = bar.l ? ((bar.h - bar.l) / bar.l) * 100 : 0;
  return `${amp.toFixed(2)}%`;
}

export function resolveAlignColor(value: number | undefined, palette: ChartPaletteColors): string {
  if (value == null) return palette.axisLabel;
  if (value >= 35) return palette.up;
  if (value <= -35) return palette.down;
  return palette.axisLabel;
}
