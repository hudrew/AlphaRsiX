import { getChartPalette } from '@/styles/chartTheme';

export interface KeyLevelZoneDto {
  lowPrice: number;
  highPrice: number;
  centerPrice: number;
  role: 'RESISTANCE' | 'SUPPORT' | 'PIVOT_BAND' | string;
  strength: number;
  liquiditySweep: boolean;
  summary: string;
  factors: string[];
}

export interface KeyLevelItemDto {
  code: string;
  label: string;
  category?: string;
  price: number;
  role: string;
  weight: number;
}

export interface KeyLevelsSnapshotDto {
  symbol: string;
  timeframe: string;
  utcMs: number;
  referencePrice: number;
  bullBearPivot: number;
  atrEstimate: number;
  confluenceZones: KeyLevelZoneDto[];
  sweepZones: KeyLevelItemDto[];
  rawLevels: KeyLevelItemDto[];
}

const MONO_FONT = '"SF Mono", ui-monospace, SFMono-Regular, Menlo, Consolas, monospace';

/**
 * Pure helper appending Key Levels Confluence Bands, Bull/Bear Pivot Line,
 * and High-Probability Liquidity Sweep Zones onto ECharts candlestick markArea/markLine.
 */
export function appendKeyLevelsOverlay(
  kl: KeyLevelsSnapshotDto | null | undefined,
  formatP: (v: number) => string,
  markAreas: Array<Array<Record<string, unknown>>>,
  mainMarkLines: Array<Record<string, unknown> | [Record<string, unknown>, Record<string, unknown>]>,
  dark = true
): void {
  if (!kl) return;
  const pal = getChartPalette(dark);

  // 1. Bull/Bear Pivot dividing line
  if (kl.bullBearPivot && Number.isFinite(kl.bullBearPivot)) {
    mainMarkLines.push({
      yAxis: kl.bullBearPivot,
      lineStyle: { color: pal.accentPurple, type: 'dashed', width: 1.3 },
      label: {
        show: true,
        position: 'insideStartTop',
        formatter: () => `分水岭 ${formatP(kl.bullBearPivot)}`,
        color: dark ? '#f3e8ff' : '#6b21a8',
        backgroundColor: dark ? 'rgba(94, 42, 132, 0.72)' : 'rgba(175, 82, 222, 0.16)',
        fontFamily: MONO_FONT,
        fontSize: 10,
        padding: [2, 6],
        borderRadius: 4
      }
    });
  }

  // 2. Confluence Support / Resistance Bands
  const zones = (kl.confluenceZones || []).slice(0, 6);
  for (const z of zones) {
    const isRes = z.role === 'RESISTANCE';
    const isSup = z.role === 'SUPPORT';
    const fill = isRes
      ? (dark ? 'rgba(255, 69, 58, 0.11)' : 'rgba(224, 49, 38, 0.08)')
      : isSup
        ? (dark ? 'rgba(48, 209, 88, 0.11)' : 'rgba(36, 161, 72, 0.08)')
        : (dark ? 'rgba(191, 90, 242, 0.11)' : 'rgba(155, 63, 209, 0.08)');
    const borderColor = isRes ? pal.down : isSup ? pal.up : pal.accentPurple;
    const tagPrefix = isRes ? '强阻' : isSup ? '强撑' : '争夺';
    const sweepTag = z.liquiditySweep ? '⚡扫损' : '';
    const factorsText = (z.factors || []).slice(0, 3).join('+');

    markAreas.push([
      {
        yAxis: z.lowPrice,
        itemStyle: {
          color: fill,
          borderColor: borderColor,
          borderWidth: 0.7,
          borderType: 'dashed'
        },
        label: {
          show: true,
          position: 'insideLeft',
          formatter: `${tagPrefix} ${formatP(z.centerPrice)} [${factorsText}]${sweepTag ? ' ' + sweepTag : ''} · ${z.strength}`,
          color: borderColor,
          backgroundColor: dark ? 'rgba(18, 18, 20, 0.78)' : 'rgba(255, 255, 255, 0.88)',
          fontFamily: MONO_FONT,
          fontSize: 9.5,
          padding: [2, 5],
          borderRadius: 4
        }
      },
      { yAxis: z.highPrice }
    ]);
  }

  // 3. Explicit Liquidity Sweep Zones (EQH / EQL / PDH / PDL)
  const sweeps = (kl.sweepZones || []).slice(0, 4);
  for (const sw of sweeps) {
    const isHigh = sw.role === 'SWEEP_HIGH';
    mainMarkLines.push({
      yAxis: sw.price,
      lineStyle: {
        color: isHigh ? pal.accentOrange : pal.accentTeal,
        type: 'dotted',
        width: 1.2
      },
      label: {
        show: true,
        position: 'insideEndTop',
        formatter: () => `⚡${sw.code.replace('SWEEP_', '')} ${formatP(sw.price)}`,
        color: isHigh ? pal.accentOrange : pal.accentTeal,
        backgroundColor: dark ? 'rgba(24, 24, 27, 0.82)' : 'rgba(255, 255, 255, 0.90)',
        fontFamily: MONO_FONT,
        fontSize: 9.5,
        padding: [2, 5],
        borderRadius: 4
      }
    });
  }
}
