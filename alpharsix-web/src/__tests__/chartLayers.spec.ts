import { describe, expect, it } from 'vitest';
import { appendKeyLevelsOverlay, type KeyLevelsSnapshotDto } from '@/components/chart/keyLevelsOverlay';
import { buildCapitalBombSeries, buildOrderFlowSubSeries } from '@/components/chart/orderFlowLayer';

describe('components/chart pure overlay helpers', () => {
  it('appendKeyLevelsOverlay safely ignores null snapshots and caps zones/sweeps', () => {
    const markAreas: any[] = [];
    const markLines: any[] = [];
    const fmt = (v: number) => v.toFixed(2);

    appendKeyLevelsOverlay(null, fmt, markAreas, markLines, true);
    expect(markAreas).toHaveLength(0);
    expect(markLines).toHaveLength(0);

    const snapshot: KeyLevelsSnapshotDto = {
      symbol: 'XAUUSD',
      timeframe: 'H1',
      utcMs: 1700000000000,
      referencePrice: 2650,
      bullBearPivot: 2645.5,
      atrEstimate: 6.2,
      confluenceZones: Array.from({ length: 8 }, (_, idx) => ({
        lowPrice: 2600 + idx * 10,
        highPrice: 2602 + idx * 10,
        centerPrice: 2601 + idx * 10,
        role: idx === 0 ? 'RESISTANCE' : idx === 1 ? 'SUPPORT' : 'PIVOT_BAND',
        strength: 80 + idx,
        liquiditySweep: idx === 0,
        summary: 'zone',
        factors: ['PDH', 'POC', 'ROUND', 'EXTRA']
      })),
      sweepZones: Array.from({ length: 6 }, (_, idx) => ({
        code: idx % 2 === 0 ? 'SWEEP_EQH' : 'SWEEP_EQL',
        label: 'sweep',
        price: 2660 + idx,
        role: idx % 2 === 0 ? 'SWEEP_HIGH' : 'SWEEP_LOW',
        weight: 1
      })),
      rawLevels: []
    };

    appendKeyLevelsOverlay(snapshot, fmt, markAreas, markLines, false);

    // 6 confluence zones max
    expect(markAreas).toHaveLength(6);
    expect(markAreas[0][0].label.formatter).toContain('强阻 2601.00 [PDH+POC+ROUND] ⚡扫损 · 80');
    expect(markAreas[1][0].label.formatter).toContain('强撑 2611.00');
    expect(markAreas[2][0].label.formatter).toContain('争夺 2621.00');

    // 1 pivot line + 4 sweep lines max = 5
    expect(markLines).toHaveLength(5);
    expect(markLines[0].yAxis).toBe(2645.5);
    expect(markLines[0].label.formatter()).toBe('分水岭 2645.50');
    expect(markLines[1].label.formatter()).toBe('⚡EQH 2660.00');
  });

  it('buildCapitalBombSeries returns null when empty and anchors bull/bear bubbles with clamped size', () => {
    expect(buildCapitalBombSeries([{ h: 10, l: 8, bombDir: 'NONE' }])).toBeNull();

    const series = buildCapitalBombSeries([
      { h: 2655, l: 2648, bombDir: 'BULLISH', bombInt: 0.5, bombReason: 'absorption' },
      { h: 2662, l: 2654, bombDir: 'NONE' },
      { h: 2670, l: 2661, bombDir: 'BEARISH', bombInt: 10.0, bombReason: 'climax' }
    ], true);

    expect(series).not.toBeNull();
    expect(series.type).toBe('scatter');
    expect(series.data).toHaveLength(2);
    // Bullish anchored at low, size clamped to min 13
    expect(series.data[0].value).toEqual([0, 2648, 0.5, 'absorption']);
    expect(series.data[0].symbolSize).toBe(13);
    // Bearish anchored at high, size clamped to max 26
    expect(series.data[1].value).toEqual([2, 2670, 10.0, 'climax']);
    expect(series.data[1].symbolSize).toBe(26);
  });

  it('buildOrderFlowSubSeries maps bar delta histogram and CVD curve', () => {
    const [barSeries, cvdSeries] = buildOrderFlowSubSeries([
      { ofDelta: 120, ofCvd: 120 },
      { ofDelta: -45, ofCvd: 75 },
      {}
    ], true);

    expect(barSeries.name).toBe('BarDelta');
    expect(barSeries.data.map((d: any) => d.value)).toEqual([120, -45, 0]);
    expect(barSeries.data[0].itemStyle.color).not.toBe(barSeries.data[1].itemStyle.color);

    expect(cvdSeries.name).toBe('CVD');
    expect(cvdSeries.data).toEqual([120, 75, null]);
  });
});
