import { describe, expect, it } from 'vitest';
import { buildHeatmapSeriesData, formatHeatmapCellLabel } from '@/components/alpha-rsi/heatmapUtils';
import type { HeatmapResponse } from '@/types/alphaRsi';

describe('alpha-rsi/heatmapUtils', () => {
  it('masks low-sample cells (n < 15) with gray itemStyle and formats labels', () => {
    const sample: HeatmapResponse = {
      xFactor: 'session_bucket',
      yFactor: 'atr_pct_rank_60m',
      metric: 'expectancy_r',
      lowSampleThreshold: 15,
      xLabels: ['NY_OVERLAP', 'ROLLOVER'],
      yLabels: ['[0.00, 0.50]'],
      cells: [
        {
          xIndex: 0,
          yIndex: 0,
          xLabel: 'NY_OVERLAP',
          yLabel: '[0.00, 0.50]',
          count: 24,
          lowSample: false,
          metricValue: 0.42,
          expectancyR: 0.42,
          expectancyUsd: 42,
          profitFactor: 1.85,
          winRate: 0.62,
          medianR: 0.35,
          ci95LowR: 0.12,
          ci95HighR: 0.72
        },
        {
          xIndex: 1,
          yIndex: 0,
          xLabel: 'ROLLOVER',
          yLabel: '[0.00, 0.50]',
          count: 6,
          lowSample: true,
          metricValue: -0.5,
          expectancyR: -0.5,
          expectancyUsd: -50,
          profitFactor: 0.4,
          winRate: 0.33,
          medianR: -0.45,
          ci95LowR: -0.9,
          ci95HighR: -0.1
        }
      ],
      xSeries: [],
      computedBy: 'java'
    };

    const data = buildHeatmapSeriesData(sample);
    expect(data).toHaveLength(2);
    expect(data[0].itemStyle).toBeUndefined();
    expect(data[1].itemStyle?.color).toContain('148, 163, 184');
    expect(formatHeatmapCellLabel(sample.cells[0], 'expectancy_r')).toBe('+0.42\n(n=24)');
    expect(formatHeatmapCellLabel(sample.cells[1], 'expectancy_r')).toBe('-0.50\n(n=6)');
  });
});
