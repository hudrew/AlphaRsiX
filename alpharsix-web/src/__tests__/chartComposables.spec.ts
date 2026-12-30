import { computed, nextTick, ref } from 'vue';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { escapeChartNoteText, useChartNotes } from '@/composables/useChartNotes';
import { useChartData } from '@/composables/useChartData';
import { buildUnifiedChartOption } from '@/components/chart/buildUnifiedChartOption';
import { getChartPalette } from '@/styles/chartTheme';
import { OVERLAY_ITEMS, type OverlayKey } from '@/config/chartIndicators';

vi.mock('@/api/client', async () => {
  const actual = await vi.importActual<typeof import('@/api/client')>('@/api/client');
  return {
    ...actual,
    apiRequest: vi.fn(),
    fetchDataJson: vi.fn()
  };
});

import { apiRequest, fetchDataJson } from '@/api/client';

const apiRequestMock = vi.mocked(apiRequest);
const fetchDataJsonMock = vi.mocked(fetchDataJson);

describe('ChartView extracted composables and option builder (P1-C)', () => {
  beforeEach(() => {
    vi.clearAllMocks();
  });

  it('escapes HTML in chart note tooltips and discards stale note responses across symbol switch', async () => {
    expect(escapeChartNoteText('<img src=x onerror="alert(1)"> & \'q\'')).toBe(
      '&lt;img src=x onerror=&quot;alert(1)&quot;&gt; &amp; &#39;q&#39;'
    );

    const symbol = ref('XAUUSD');
    const timeframe = ref('M5');
    const noteScope = computed(() => JSON.stringify([symbol.value, timeframe.value]));
    const batchCurrent = computed(() => true);
    const onChanged = vi.fn();

    let resolveFirst!: (val: any) => void;
    apiRequestMock.mockImplementationOnce(
      () => new Promise((resolve) => { resolveFirst = resolve; })
    );
    apiRequestMock.mockResolvedValueOnce({ notes: [{ id: 'n2', tag: 'EUR', content: 'fresh' }] });

    const notes = useChartNotes({
      apiOnline: () => true,
      symbol: () => symbol.value,
      timeframe: () => timeframe.value,
      noteScope,
      chartBatchCurrent: batchCurrent,
      anchorBar: () => ({ t: 1_750_000_000_000, c: 2650.5 }),
      onChanged
    });

    const firstLoad = notes.loadChartNotes();
    symbol.value = 'EURUSD';
    await nextTick();
    await nextTick();
    resolveFirst({ notes: [{ id: 'n1', tag: 'XAU', content: 'stale' }] });
    await firstLoad;

    expect(notes.chartNotes.value).toEqual([{ id: 'n2', tag: 'EUR', content: 'fresh' }]);
  });

  it('clears previous instrument candles on symbol change and enforces publication runId match', async () => {
    const symbol = ref('XAUUSD');
    const timeframe = ref('M5');
    const selectedSlice = ref('');
    const microSlices = computed(() => []);
    const manifest = ref<any>({
      runId: 'run-1',
      marketDataBySymbol: { XAUUSD: { source: 'LIVE' } },
      marketDataMaxStaleSec: 120
    });
    const datasetVersion = ref(1);
    const onNewSelectionKey = vi.fn();
    const onClearChart = vi.fn();
    const onDataLoaded = vi.fn();
    const onRender = vi.fn();

    fetchDataJsonMock.mockResolvedValueOnce({
      runId: 'run-1',
      symbol: 'XAUUSD',
      timeframe: 'M5',
      slice: 'all',
      bars: [{ t: 1_750_000_000_000, o: 2650, h: 2655, l: 2648, c: 2652 }]
    });

    const data = useChartData({
      symbol: () => symbol.value,
      timeframe: () => timeframe.value,
      selectedSlice,
      microSlices,
      manifest: () => manifest.value,
      datasetVersion: () => datasetVersion.value,
      onNewSelectionKey,
      onClearChart,
      onDataLoaded,
      onRender
    });

    await data.loadChartData();
    expect(data.chartBatchCurrent.value).toBe(true);
    expect(onDataLoaded).toHaveBeenCalledWith(false, 1, 0);
    expect(onRender).toHaveBeenCalledTimes(1);

    // Switching symbol clears prior payload before fetching the new symbol
    fetchDataJsonMock.mockRejectedValueOnce(new Error('network down'));
    symbol.value = 'EURUSD';
    await data.loadChartData();
    expect(onClearChart).toHaveBeenCalled();
    expect(data.payload.value).toBeNull();
    expect(data.chartRefreshWarning.value).toContain('加载失败');
  });

  it('builds candlestick, EMA/RSI series, and escapes review note HTML in tooltips', () => {
    const overlays = Object.fromEntries(OVERLAY_ITEMS.map((item) => [item.key, false])) as Record<OverlayKey, boolean>;
    overlays.ema = true;

    const bars = [
      { t: 1_750_000_000_000, o: 2650, h: 2655, l: 2648, c: 2653, ema9: 2651, rsi: 58, alpharsix: 'HIGH_VOL_TREND', dir: 'BULLISH' },
      { t: 1_750_000_300_000, o: 2653, h: 2658, l: 2652, c: 2656, ema9: 2653, rsi: 64, alpharsix: 'HIGH_VOL_TREND', dir: 'BULLISH' }
    ];

    const opt = buildUnifiedChartOption({
      symbol: 'XAUUSD',
      bars,
      payload: { bars, aiAssessments: [] },
      palette: getChartPalette(true),
      isDarkCanvas: true,
      priceDecimals: 2,
      cleanChart: false,
      chartBatchCurrent: true,
      visibleOverlays: overlays,
      subMode: 'RSI',
      zoomStartIdx: 0,
      zoomEndIdx: 1,
      vpData: null,
      keyLevelsData: null,
      chartNotes: [{ id: 'n1', barUtcMs: 1_750_000_000_000, price: 2653, tag: '<b>tag</b>', content: '<script>x</script>' }],
      patternMarks: [],
      shownStudyLevels: [],
      drawings: [],
      selectedVwap: null,
      selectedProfile: null,
      trendStudies: [],
      trendLineStudy: false,
      keltnerStudy: false,
      calendarMarkers: [],
      formatP: (v) => v.toFixed(2)
    });

    const names = opt.series.map((s: any) => s.name);
    expect(names).toContain('XAUUSD');
    expect(names).toContain('EMA9');
    expect(names).toContain('RSI14');
    expect(opt.yAxis[1].min).toBe(0);
    expect(opt.yAxis[1].max).toBe(100);

    const noteMarker = opt.series[0].markPoint.data.find((m: any) => m.name === '📝 复盘标注');
    expect(noteMarker).toBeTruthy();
    const html = noteMarker.tooltip.formatter();
    expect(html).not.toContain('<script>');
    expect(html).toContain('&lt;script&gt;x&lt;/script&gt;');
  });
});
