import { getChartPalette } from '@/styles/chartTheme';

/**
 * Builds ECharts scatter series rendering "Capital Bomb" bubbles directly on the main candlestick chart.
 */
export function buildCapitalBombSeries(bars: any[], dark = true): any | null {
  const pal = getChartPalette(dark);
  const pts: any[] = [];
  for (let i = 0; i < bars.length; i++) {
    const b = bars[i];
    if (!b.bombDir || b.bombDir === 'NONE') continue;
    const isBull = b.bombDir === 'BULLISH';
    const intensity = Number(b.bombInt || 2.0);
    const size = Math.max(13, Math.min(26, 9 + intensity * 4.2));
    const yPrice = isBull ? b.l : b.h;
    pts.push({
      value: [i, yPrice, intensity, b.bombReason || ''],
      symbolSize: size,
      itemStyle: {
        color: isBull ? 'rgba(48, 209, 88, 0.28)' : 'rgba(255, 69, 58, 0.28)',
        borderColor: isBull ? pal.up : pal.down,
        borderWidth: 1.8,
        shadowBlur: 10,
        shadowColor: isBull ? 'rgba(48, 209, 88, 0.45)' : 'rgba(255, 69, 58, 0.45)'
      },
      label: {
        show: true,
        formatter: '⚡',
        color: isBull ? (dark ? '#bbf7d0' : '#14532d') : (dark ? '#fecdd3' : '#7f1d1d'),
        fontSize: 9.5,
        position: 'inside'
      }
    });
  }
  if (!pts.length) return null;
  return {
    name: '资金炸弹',
    type: 'scatter',
    xAxisIndex: 0,
    yAxisIndex: 0,
    z: 9,
    silent: true,
    data: pts
  };
}

/**
 * Builds ECharts sub-chart series for approximate Order Flow:
 * - Per-bar Buy/Sell Delta histogram
 * - Cumulative Volume Delta (CVD) curve (reset daily at NY close)
 */
export function buildOrderFlowSubSeries(bars: any[], dark = true): any[] {
  const pal = getChartPalette(dark);
  return [
    {
      name: 'BarDelta',
      type: 'bar',
      xAxisIndex: 1,
      yAxisIndex: 1,
      barMaxWidth: 9,
      data: bars.map((b) => {
        const d = b.ofDelta ?? 0;
        return {
          value: d,
          itemStyle: {
            color: d >= 0 ? pal.upFade : pal.downFade
          }
        };
      })
    },
    {
      name: 'CVD',
      type: 'line',
      xAxisIndex: 1,
      yAxisIndex: 1,
      showSymbol: false,
      lineStyle: { width: 1.5, color: pal.accentGold },
      data: bars.map((b) => b.ofCvd ?? null)
    }
  ];
}
