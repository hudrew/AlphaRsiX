import type { HeatmapCell, HeatmapResponse } from '@/types/alphaRsi';

export interface EChartsHeatmapDatum {
  value: [number, number, number];
  cell: HeatmapCell;
  itemStyle?: {
    color?: string;
    borderColor?: string;
    borderWidth?: number;
  };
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
  const valStr =
    metric === 'win_rate'
      ? `${cell.metricValue.toFixed(0)}%`
      : metric === 'count'
        ? `${cell.count}`
        : `${cell.metricValue >= 0 ? '+' : ''}${cell.metricValue.toFixed(2)}`;
  return `${valStr}\n(n=${cell.count})`;
}
