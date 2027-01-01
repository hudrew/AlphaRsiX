import { computed, nextTick, ref, type ComputedRef, type Ref } from 'vue';
import { fetchDataJson } from '@/api/client';
import type { ChartPayloadDto } from '@/components/chart/chartTypes';
import { dashboardAsset } from '@/utils/dashboardPublication';
import type { MarketFeedQuote } from '@/utils/marketFeed';

export interface ChartManifestLike {
  runId?: string;
  generation?: string;
  updatedAtUtcMs?: number;
  createdAtUtcMs?: number;
  marketDataBySymbol?: Record<string, MarketFeedQuote>;
  marketDataMaxStaleSec?: number;
  symbols?: Array<{ symbol: string; microSlices?: string[]; pipSize?: number; [key: string]: unknown }>;
  [key: string]: unknown;
}

export interface UseChartDataOptions {
  symbol: () => string;
  timeframe: () => string;
  selectedSlice: Ref<string>;
  microSlices: ComputedRef<string[]>;
  manifest: () => ChartManifestLike | null | undefined;
  datasetVersion: () => number;
  onNewSelectionKey: () => void;
  onClearChart: () => void;
  onDataLoaded: (sameView: boolean, newLength: number, previousLength: number) => void;
  onRender: () => void;
}

export function useChartData(options: UseChartDataOptions) {
  const payload = ref<ChartPayloadDto | null>(null);
  const displayMarketFeed = ref<MarketFeedQuote>();
  const displayMarketThreshold = ref<number>();
  const feedClock = ref(Date.now());
  const chartRefreshWarning = ref('');

  let activeChartKey = '';
  let lastLoadedKey = '';
  let pendingChart: { key: string; controller: AbortController } | undefined;

  const chartSlice = computed(() => (options.timeframe() === 'MICRO' ? options.selectedSlice.value : 'all'));
  const publication = computed(() => options.manifest()?.runId);
  const chartBatchCurrent = computed(
    () =>
      !!publication.value
      && payload.value?.runId === publication.value
      && payload.value.symbol === options.symbol()
      && payload.value.timeframe === options.timeframe()
      && payload.value.slice === chartSlice.value
  );

  function cancelChartRequest() {
    pendingChart?.controller.abort();
    pendingChart = undefined;
  }

  function hasPendingRequest() {
    return !!pendingChart;
  }

  async function fetchAndRender() {
    const sym = options.symbol();
    const tf = options.timeframe();
    if (!sym) return;
    const slice = chartSlice.value;
    const runId = publication.value;
    const key = JSON.stringify([sym, tf, slice]);
    const version = options.datasetVersion();
    const requestKey = JSON.stringify([runId, version, key]);
    if (pendingChart?.key === requestKey) return;
    cancelChartRequest();
    if (key !== activeChartKey) {
      activeChartKey = key;
      options.onNewSelectionKey();
    }
    if (lastLoadedKey && key !== lastLoadedKey) {
      // Never show candles from the preceding selection under the new instrument label.
      lastLoadedKey = '';
      payload.value = null;
      displayMarketFeed.value = undefined;
      displayMarketThreshold.value = undefined;
      options.onClearChart();
      chartRefreshWarning.value = '';
    }

    if (!runId) return;
    if (payload.value && !chartBatchCurrent.value) {
      chartRefreshWarning.value = '正在同步行情批次，当前仍显示上一批 K 线。';
    }
    const manifest = options.manifest();
    const file = dashboardAsset(manifest, `${sym}/${tf}_bars_${slice}.json`);
    const request = { key: requestKey, controller: new AbortController() };
    pendingChart = request;
    const isCurrent = () =>
      pendingChart === request
      && runId === publication.value
      && version === options.datasetVersion()
      && sym === options.symbol()
      && tf === options.timeframe()
      && slice === chartSlice.value;
    const signal = request.controller.signal;
    const matches = (next: unknown): next is ChartPayloadDto & { bars: NonNullable<ChartPayloadDto['bars']> } => {
      if (!next || typeof next !== 'object') return false;
      const candidate = next as ChartPayloadDto;
      return candidate.runId === runId
        && candidate.symbol === sym
        && candidate.timeframe === tf
        && candidate.slice === slice
        && Array.isArray(candidate.bars);
    };
    try {
      let next: unknown = await fetchDataJson(file, signal);
      if (!isCurrent()) return;
      if (!matches(next)) {
        chartRefreshWarning.value = 'K 线与行情批次不一致，正在重试。';
        await new Promise((resolve) => window.setTimeout(resolve, 500));
        if (!isCurrent()) return;
        next = await fetchDataJson(file, signal);
        if (!isCurrent()) return;
        if (!matches(next)) {
          chartRefreshWarning.value = payload.value
            ? 'K 线批次未同步，仍显示上一批 K 线。'
            : '当前 K 线批次未同步，请稍后重试。';
          return;
        }
      }
      const sameView = key === lastLoadedKey;
      const prevLen = Array.isArray(payload.value?.bars) ? payload.value.bars.length : 0;
      lastLoadedKey = key;
      payload.value = next;
      displayMarketFeed.value = options.manifest()?.marketDataBySymbol?.[sym];
      displayMarketThreshold.value = options.manifest()?.marketDataMaxStaleSec;
      feedClock.value = Date.now();
      chartRefreshWarning.value = '';
      options.onDataLoaded(sameView, next.bars.length, prevLen);
      await nextTick();
      if (isCurrent()) options.onRender();
    } catch {
      if (!isCurrent()) return;
      chartRefreshWarning.value = payload.value
        ? 'K 线刷新失败，仍显示上次成功加载的数据。'
        : '当前品种和周期的 K 线加载失败，请稍后重试。';
    } finally {
      if (pendingChart === request) pendingChart = undefined;
    }
  }

  async function loadChartData() {
    if (!options.symbol() || (options.timeframe() === 'MICRO' && !options.microSlices.value.length)) {
      cancelChartRequest();
      lastLoadedKey = '';
      activeChartKey = '';
      payload.value = null;
      displayMarketFeed.value = undefined;
      displayMarketThreshold.value = undefined;
      options.onClearChart();
      chartRefreshWarning.value = '当前品种和周期暂无可用的 K 线数据。';
      return;
    }
    if (options.timeframe() === 'MICRO') {
      const slices = options.microSlices.value;
      if (!slices.includes(options.selectedSlice.value)) {
        options.selectedSlice.value = slices[slices.length - 1];
      }
    }
    await fetchAndRender();
  }

  return {
    payload,
    displayMarketFeed,
    displayMarketThreshold,
    feedClock,
    chartSlice,
    publication,
    chartBatchCurrent,
    chartRefreshWarning,
    hasPendingRequest,
    cancelChartRequest,
    loadChartData,
    fetchAndRender
  };
}
