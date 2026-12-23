import { describe, expect, it } from 'vitest';
import {
  extractBucketMetricValue,
  formatHeatmapCellLabel,
  resolveHeatmapVisualScale,
  resolveMetricAxisMeta
} from '@/components/alpha-rsi/heatmapUtils';
import { decodeBytesWithBom, formatUtcDateYmd, parseUtcDateStartMs } from '@/utils/fileEncoding';
import type { HeatmapResponse } from '@/types/alphaRsi';

function makeHeatmap(metric: string, val: number): HeatmapResponse {
  return {
    xFactor: 'session_bucket',
    yFactor: 'atr_pct_rank_60m',
    metric,
    lowSampleThreshold: 15,
    xLabels: ['NY_OVERLAP'],
    yLabels: ['N/A'],
    cells: [
      {
        xIndex: 0,
        yIndex: 0,
        xLabel: 'NY_OVERLAP',
        yLabel: 'N/A',
        count: 25,
        lowSample: false,
        metricValue: val,
        expectancyR: 0.2,
        expectancyUsd: 20,
        profitFactor: 1.5,
        winRate: 0.6,
        medianR: 0.15,
        ci95LowR: 0.05,
        ci95HighR: 0.35
      }
    ],
    xSeries: [
      {
        label: 'NY_OVERLAP',
        count: 25,
        lowSample: false,
        expectancyR: 0.2,
        expectancyUsd: 20,
        profitFactor: 1.5,
        winRate: 0.6,
        avgSlippagePips: 0.4
      }
    ],
    computedBy: 'java-local'
  };
}

describe('heatmapUtils metric scales & fileEncoding UTF-16 BOM', () => {
  it('centers profit_factor scale at 1.0 and uses sequential blue scale for count', () => {
    const pfScale = resolveHeatmapVisualScale(makeHeatmap('profit_factor', 1.8));
    expect(pfScale.neutralValue).toBe(1.0);
    expect(pfScale.max).toBeCloseTo(1.8, 2);
    expect(pfScale.min).toBeCloseTo(0.2, 2);

    const cntScale = resolveHeatmapVisualScale(makeHeatmap('count', 42));
    expect(cntScale.min).toBe(0);
    expect(cntScale.max).toBe(42);
    expect(cntScale.colors[0]).toBe('#eff6ff');

    expect(resolveMetricAxisMeta('profit_factor').neutral).toBe(1.0);
    expect(extractBucketMetricValue(makeHeatmap('win_rate', 60).xSeries[0], 'win_rate')).toBe(60);
    expect(formatHeatmapCellLabel(makeHeatmap('profit_factor', 1.5).cells[0], 'profit_factor')).toBe('1.50\n(n=25)');
  });

  it('decodes UTF-16 LE BOM MT5 .set bytes and parses UTC midnight dates cleanly', () => {
    const ascii = 'InpPeriod=14';
    const bytes = new Uint8Array(2 + ascii.length * 2);
    bytes[0] = 0xff;
    bytes[1] = 0xfe;
    for (let i = 0; i < ascii.length; i++) {
      bytes[2 + i * 2] = ascii.charCodeAt(i);
      bytes[2 + i * 2 + 1] = 0;
    }
    expect(decodeBytesWithBom(bytes.buffer)).toBe('InpPeriod=14');

    const utcMs = parseUtcDateStartMs('2026-01-15');
    expect(utcMs).toBe(Date.UTC(2026, 0, 15, 0, 0, 0));
    expect(formatUtcDateYmd(utcMs)).toBe('2026-01-15');
  });
});
