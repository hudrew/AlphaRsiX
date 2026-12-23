import type { BucketStats, HeatmapCell, HeatmapResponse } from '@/types/alphaRsi';

export interface EChartsHeatmapDatum {
  value: [number, number, number];
  cell: HeatmapCell;
  itemStyle?: {
    color?: string;
    borderColor?: string;
    borderWidth?: number;
  };
}

export interface HeatmapVisualScale {
  min: number;
  max: number;
  colors: string[];
  neutralValue: number;
}

const DIVERGING_RED_GREEN = ['#dc2626', '#f87171', '#e5e7eb', '#34d399', '#059669'];
const SEQUENTIAL_BLUE = ['#eff6ff', '#bfdbfe', '#60a5fa', '#2563eb', '#1d4ed8'];

export function resolveHeatmapVisualScale(heatmap: HeatmapResponse): HeatmapVisualScale {
  const validVals = heatmap.cells
    .filter((c) => !c.lowSample && c.count > 0 && Number.isFinite(c.metricValue))
    .map((c) => c.metricValue);

  if (heatmap.metric === 'count') {
    const maxCnt = validVals.length > 0 ? Math.max(1, ...validVals) : Math.max(1, ...heatmap.cells.map((c) => c.count));
    return { min: 0, max: maxCnt, colors: SEQUENTIAL_BLUE, neutralValue: 0 };
  }
  if (heatmap.metric === 'win_rate') {
    return { min: 0, max: 100, colors: DIVERGING_RED_GREEN, neutralValue: 50 };
  }
  if (heatmap.metric === 'profit_factor') {
    const maxDelta = validVals.length > 0 ? Math.max(0.5, ...validVals.map((v) => Math.abs(v - 1.0))) : 1.0;
    return {
      min: Math.max(0, Number((1.0 - maxDelta).toFixed(2))),
      max: Number((1.0 + maxDelta).toFixed(2)),
      colors: DIVERGING_RED_GREEN,
      neutralValue: 1.0
    };
  }
  const maxAbs = validVals.length > 0 ? Math.max(0.2, ...validVals.map((v) => Math.abs(v))) : 1.0;
  return { min: -maxAbs, max: maxAbs, colors: DIVERGING_RED_GREEN, neutralValue: 0 };
}

export function extractBucketMetricValue(bucket: BucketStats, metric: string): number {
  switch (metric) {
    case 'expectancy_usd':
      return bucket.expectancyUsd;
    case 'profit_factor':
      return bucket.profitFactor;
    case 'win_rate':
      return Number((bucket.winRate * 100).toFixed(1));
    case 'count':
      return bucket.count;
    default:
      return bucket.expectancyR;
  }
}

export function resolveMetricAxisMeta(metric: string): { seriesName: string; yAxisName: string; neutral: number } {
  switch (metric) {
    case 'expectancy_usd':
      return { seriesName: '净期望 ($)', yAxisName: 'USD', neutral: 0 };
    case 'profit_factor':
      return { seriesName: 'Profit Factor', yAxisName: 'PF', neutral: 1.0 };
    case 'win_rate':
      return { seriesName: '胜率 (%)', yAxisName: '%', neutral: 50 };
    case 'count':
      return { seriesName: '样本笔数 (n)', yAxisName: 'n', neutral: 0 };
    default:
      return { seriesName: '净期望 (R)', yAxisName: 'R 倍数', neutral: 0 };
  }
}

export function buildHeatmapSeriesData(heatmap: HeatmapResponse | null): EChartsHeatmapDatum[] {
  if (!heatmap) return [];
  return heatmap.cells.map((cell) => {
    const datum: EChartsHeatmapDatum = {
      value: [cell.xIndex, cell.yIndex, cell.metricValue],
      cell
    };
    if (cell.lowSample) {
      datum.itemStyle = {
        color: 'rgba(148, 163, 184, 0.24)',
        borderColor: 'rgba(148, 163, 184, 0.45)',
        borderWidth: 1
      };
    }
    return datum;
  });
}

export function formatHeatmapCellLabel(cell: HeatmapCell, metric: string): string {
  if (cell.count === 0) return '—';
  let valStr: string;
  if (metric === 'win_rate') {
    valStr = `${cell.metricValue.toFixed(0)}%`;
  } else if (metric === 'count') {
    valStr = `${cell.count}`;
  } else if (metric === 'profit_factor') {
    valStr = cell.metricValue.toFixed(2);
  } else {
    valStr = `${cell.metricValue >= 0 ? '+' : ''}${cell.metricValue.toFixed(2)}`;
  }
  return `${valStr}\n(n=${cell.count})`;
}
