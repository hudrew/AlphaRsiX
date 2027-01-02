import { flushPromises, mount } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { reactive } from 'vue';
import ChartView from '@/views/ChartView.vue';
import { sanitizeChartIndicatorPrefs } from '@/config/chartIndicators';
import { CHART_INDICATOR_STORAGE_KEY } from '@/stores/chartIndicatorPrefStore';

const mocks = vi.hoisted(() => ({
  api: vi.fn(),
  data: vi.fn(),
  setOption: vi.fn(),
  dispatchAction: vi.fn(),
  eventHandlers: new Map<string, (event: unknown) => void>(),
}));
vi.mock('@/api/client', async importOriginal => ({
  ...await importOriginal<typeof import('@/api/client')>(),
  apiRequest: mocks.api,
  fetchDataJson: mocks.data,
}));
vi.mock('vue-router', () => ({
  useRoute: () => ({ path: '/chart', query: {}, params: {}, fullPath: '/chart' }),
  useRouter: () => ({ push: vi.fn(), replace: vi.fn() })
}));
vi.mock('element-plus', () => ({ ElMessage: { success: vi.fn(), warning: vi.fn(), error: vi.fn() } }));
vi.mock('@/stores/alpharsixStore', () => ({ useAlpharsixStore: () => state }));
vi.mock('@/utils/echarts', () => ({
  init: () => ({
    setOption: mocks.setOption,
    dispatchAction: mocks.dispatchAction,
    on: (name: string, cb: (event: unknown) => void) => mocks.eventHandlers.set(name, cb),
    getZr: () => ({ on: vi.fn() }),
    clear: vi.fn(), resize: vi.fn(), dispose: vi.fn(),
  }),
}));
const state = reactive({
  selectedChartSymbol: 'XAUUSD', selectedChartTf: 'M5', datasetVersion: 1,
  activeSymbols: ['XAUUSD', 'EURUSD'], calendarEvents: [] as Array<Record<string, unknown>>, apiOnline: false,
  manifest: { runId: 'run-a' } as { runId: string; generation?: string },
  matrixData: { runId: 'run-a', latestBySymbol: { XAUUSD: { overallAlignmentScore: 37 } } },
});
const candles = (n: number, runId = state.manifest.runId) => ({
  runId, symbol: state.selectedChartSymbol, timeframe: state.selectedChartTf, slice: 'all',
  bars: Array.from({ length: n }, (_, i) => ({
    t: 1_700_000_000_000 + i * 300000, o: 2000, h: 2002, l: 1999, c: 2001,
  }))
});
function delayedRead() {
  let finish!: (value: object) => void;
  mocks.api.mockReturnValueOnce(new Promise<object>(resolve => { finish = resolve; }));
  return (values: unknown) => finish({
    chartIndicatorsConfigured: true, chartIndicators: sanitizeChartIndicatorPrefs(values), chartPresets: [],
  });
}
const range = () => {
  const zoom = mocks.setOption.mock.lastCall?.[0].dataZoom[0];
  return [zoom?.startValue, zoom?.endValue];
};
let view: ReturnType<typeof open> | undefined;
let pinia: ReturnType<typeof createPinia>;
function open() {
  return mount(ChartView, { global: { plugins: [pinia], stubs: {
    MacroWindBar: true, GoldCrossAssetBar: true, CustomAlertDialog: true, MultiTfSplitModal: true,
    ElDialog: { props: ['modelValue', 'title'], template: '<section v-if="modelValue" :data-dialog="title"><slot /><slot name="footer" /></section>' },
    ElButton: { template: '<button><slot /></button>' },
    ElDropdown: { template: '<div><slot /><slot name="dropdown" /></div>' },
    ElDropdownMenu: { template: '<div><slot /></div>' },
    ElDropdownItem: { template: '<div><slot /></div>' },
    ElSelect: true, ElOption: true, ElIcon: true, ElTag: true,
    ElDrawer: true, ElInput: true, ElTooltip: true, ElCheckbox: true, ElPopover: true,
    ElAlert: { props: ['title'], template: '<div role="alert">{{ title }}</div>' }, ElEmpty: true,
  } } });
}
function button(label: string) {
  const match = view!.findAll('button').find(b => b.text().trim() === label);
  if (!match) throw new Error('Missing button: ' + label);
  return match;
}
function buttonContaining(text: string) {
  const match = view!.findAll('button').find(b => b.text().includes(text));
  if (!match) throw new Error('Missing button containing: ' + text);
  return match;
}

describe('chart preferences integration (0-indicator default)', () => {
  beforeEach(() => {
    localStorage.clear();
    vi.resetAllMocks();
    mocks.eventHandlers.clear();
    Object.assign(state, {
      selectedChartSymbol: 'XAUUSD', selectedChartTf: 'M5', datasetVersion: 1,
      apiOnline: false, calendarEvents: [], manifest: { runId: 'run-a' },
      matrixData: { runId: 'run-a', latestBySymbol: { XAUUSD: { overallAlignmentScore: 37 } } }
    });
    mocks.data.mockImplementation(async () => candles(300));
    pinia = createPinia();
    setActivePinia(pinia);
  });
  afterEach(() => { view?.unmount(); view = undefined; });

  it('boots with 0 loaded indicators, single grid, and bare candlestick series', async () => {
    view = open();
    await flushPromises();
    const option = mocks.setOption.mock.lastCall?.[0];
    expect(option.grid).toHaveLength(1);
    expect(option.series.map((s: { type: string }) => s.type)).toEqual(['candlestick']);
    expect(view.find('.ribbon-strip').exists()).toBe(false);
    expect(view.find('.sub-hud-bar').exists()).toBe(false);
    expect(view.text()).toContain('纯裸 K (0 指标)');
  });

  it('labels movement over the loaded dataset and shows no fake zero for unavailable candles', async () => {
    view = open();
    expect(view.get('.pct-pill').text()).toBe('已加载区间 —');
    expect(view.get('.pct-pill').classes()).not.toContain('up');
    await flushPromises();
    expect(view.get('.pct-pill').text()).toBe('已加载区间 +0.05%');
    expect(view.get('.range-time').text()).toMatch(/2023-11-15 .* 至 .* BJT/);
    await button('240根').trigger('click');
    expect(view.get('.pct-pill').text()).toBe('已加载区间 +0.05%');
    mocks.data.mockResolvedValue(candles(0));
    state.datasetVersion++;
    await flushPromises();
    expect(view.get('.pct-pill').text()).toBe('已加载区间 —');
    expect(view.find('.range-time').exists()).toBe(false);
  });

  it('opens fx picker to toggle overlays and sub-charts, and restores them after clean chart without refetching', async () => {
    view = open();
    await flushPromises();
    await buttonContaining('指标').trigger('click');
    const picker = view.get('[data-dialog="指标管理器 (fx)"]');
    await picker.findAll('button').find(b => b.text().includes('EMA'))!.trigger('click');
    await picker.findAll('button').find(b => b.text().includes('高周期带'))!.trigger('click');
    await picker.findAll('button').find(b => b.text().includes('RSI'))!.trigger('click');
    expect(mocks.setOption.mock.lastCall?.[0].grid).toHaveLength(2);
    expect(view.find('.ribbon-strip').exists()).toBe(true);
    expect(view.find('.sub-hud-bar').exists()).toBe(true);

    const before = range();
    mocks.data.mockClear();
    mocks.api.mockClear();
    await button('净图').trigger('click');
    expect(button('净图').attributes('aria-pressed')).toBe('true');
    expect(view.find('.ribbon-strip').exists()).toBe(false);
    expect(mocks.setOption.mock.lastCall?.[0].series.filter((series: { xAxisIndex: number }) => series.xAxisIndex === 0)
      .map((series: { type: string }) => series.type)).toEqual(['candlestick']);
    expect(range()).toEqual(before);
    await button('净图').trigger('click');
    expect(button('净图').attributes('aria-pressed')).toBe('false');
    expect(view.find('.ribbon-strip').exists()).toBe(true);
    expect(mocks.data).not.toHaveBeenCalled();
    expect(mocks.api).not.toHaveBeenCalled();
  });

  it('keeps the gold context above the chart and independent of candle rendering', async () => {
    view = open();
    await flushPromises();
    expect(view.get('gold-cross-asset-bar-stub').element.compareDocumentPosition(view.get('.terminal-shell').element) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
    const canvas = view.get('.canvas-shell').element;
    await button('收起关联行情').trigger('click');
    expect(view.find('gold-cross-asset-bar-stub').exists()).toBe(false);
    await button('黄金关联行情').trigger('click');
    expect(view.find('gold-cross-asset-bar-stub').exists()).toBe(true);
    expect(view.get('.canvas-shell').element).toBe(canvas);
    state.selectedChartSymbol = 'EURUSD';
    await flushPromises();
    expect(view.find('gold-cross-asset-bar-stub').exists()).toBe(false);
    expect(button('宏观风向').exists()).toBe(true);
  });

  it('renders cache first, then applies server preferences, including all candles and reset', async () => {
    localStorage.setItem(CHART_INDICATOR_STORAGE_KEY, JSON.stringify({
      chartIndicatorsConfigured: true, chartIndicators: { candleWindow: 120, subMode: 'RSI' },
    }));
    const resolve = delayedRead();
    view = open();
    await flushPromises();
    expect(range()).toEqual([180, 299]);
    expect(view.get('.sub-hud-bar').text()).toContain('RSI(14)');
    resolve({ overlays: { ema: false }, subMode: 'KDJ', candleWindow: 0 });
    await flushPromises();
    expect(range()).toEqual([0, 299]);
    expect(view.get('.sub-hud-bar').text()).toContain('KDJ');

    mocks.data.mockResolvedValue(candles(320));
    state.datasetVersion++;
    await flushPromises();
    expect(range()).toEqual([0, 319]);
    await button('60根').trigger('click');
    expect(mocks.dispatchAction.mock.lastCall).toEqual([
      { type: 'dataZoom', startValue: 260, endValue: 319 }, { silent: true },
    ]);
    await button('复位').trigger('click');
    expect(mocks.dispatchAction.mock.lastCall?.[0].startValue).toBe(0);
    expect(view.get('.zoom-presets').findAll('button').at(-1)?.text()).toBe('默认指标');
  });

  it('does not override manually selected indicators or dragged zoom when a delayed GET finishes', async () => {
    const resolve = delayedRead();
    view = open();
    await flushPromises();
    await buttonContaining('指标').trigger('click');
    const picker = view.get('[data-dialog="指标管理器 (fx)"]');
    await picker.findAll('button').find(b => b.text().includes('RSI'))!.trigger('click');
    await picker.findAll('button').find(b => b.text().includes('高周期带'))!.trigger('click');
    mocks.eventHandlers.get('datazoom')?.({ startValue: 45, endValue: 90 });
    resolve({ overlays: { ribbon: false }, subMode: 'KDJ', candleWindow: 240 });
    await flushPromises();
    expect(view.get('.sub-hud-bar').text()).toContain('RSI(14)');
    expect(view.find('.ribbon-strip').exists()).toBe(true);
    expect(range()).toEqual([45, 90]);
    state.selectedChartTf = 'H1';
    await flushPromises();
    expect(range()).toEqual([60, 299]);
  });

  it('applies a confirmed dialog save immediately, ignores a late GET, and resets to the saved window', async () => {
    const resolve = delayedRead();
    mocks.api.mockRejectedValueOnce(new Error('HTTP 403'));
    view = open();
    await flushPromises();
    await button('默认指标').trigger('click');
    await view.get('input[value="VOL"]').setValue(true);
    await view.get('input[name="default-candle-window"][value="240"]').setValue(true);
    await button('保存默认配置').trigger('click');
    await flushPromises();
    expect(range()).toEqual([240, 299]);
    expect(view.find('.sub-hud-bar').exists()).toBe(false);
    expect(view.get('[role="alert"]').text()).toContain('403');

    const saved = sanitizeChartIndicatorPrefs({ subMode: 'VOL', candleWindow: 240 });
    mocks.api.mockResolvedValueOnce({ saved: true, chartIndicatorsConfigured: true, chartIndicators: saved });
    await button('保存默认配置').trigger('click');
    resolve({ subMode: 'RSI', candleWindow: 120 });
    await flushPromises();
    expect(mocks.api).toHaveBeenLastCalledWith('/ui/preferences', 'PUT', { chartIndicators: saved });
    expect(range()).toEqual([60, 299]);
    expect(view.get('.sub-hud-bar').text()).toContain('VOL');
    await button('60根').trigger('click');
    await view.get('.canvas-shell').trigger('dblclick');
    expect(mocks.dispatchAction.mock.lastCall?.[0].startValue).toBe(60);
  });

  it('recovers a failed immutable candle GET without a new manifest', async () => {
    vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] });
    try {
      view = open();
      await flushPromises();
      expect(range()[1]).toBe(299);
      const generation = 'b'.repeat(32);
      mocks.data.mockRejectedValueOnce(new Error('offline')).mockResolvedValueOnce(candles(321, 'run-b'));
      state.manifest = { runId: 'run-b', generation };
      state.matrixData.runId = 'run-b';
      state.datasetVersion++;
      await flushPromises();
      expect(range()[1]).toBe(299);
      expect(view.text()).toContain('K 线刷新失败');
      await vi.advanceTimersByTimeAsync(5000);
      await flushPromises();
      expect(range()[1]).toBe(320);
      expect(view.text()).not.toContain('K 线刷新失败');
      expect(mocks.data.mock.lastCall?.[0]).toBe(`generations/${generation}/XAUUSD/M5_bars_all.json`);
    } finally {
      vi.useRealTimers();
    }
  });

  it('keeps the confirmed candles across a mismatched batch, then replaces them on retry', async () => {
    view = open();
    await flushPromises();
    expect(range()[1]).toBe(299);
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] });
    try {
      expect(view.text()).toContain('+37');
      state.manifest.runId = 'run-b';
      state.matrixData = { runId: 'run-b', latestBySymbol: { XAUUSD: { overallAlignmentScore: 87 } } };
      mocks.data.mockResolvedValueOnce(candles(500, 'run-c')).mockResolvedValueOnce(candles(321));
      state.datasetVersion++;
      await flushPromises();
      expect(range()[1]).toBe(299);
      expect(view.text()).toContain('K 线与行情批次不一致');
      expect(view.text()).not.toContain('+87');
      expect(view.text()).not.toContain('+37');
      await vi.advanceTimersByTimeAsync(500);
      await flushPromises();
      expect(range()[1]).toBe(320);
      expect(view.text()).not.toContain('批次不一致');
      expect(view.text()).toContain('+87');
    } finally {
      vi.useRealTimers();
    }
  });

  it('passes review note tag and content to the chart tooltip as literal text', async () => {
    state.apiOnline = true;
    const tag = '复盘 < 3000 & "回踩"';
    const content = "价格 > 2990，'观察' & 等待";
    mocks.api.mockImplementation(async (path: string) => path.startsWith('/chart/notes?')
      ? { notes: [{ id: 'literal-note', barUtcMs: 1_700_000_000_000, price: 2001, tag, content }] }
      : {});
    view = open();
    await flushPromises();
    const option = mocks.setOption.mock.lastCall?.[0];
    const chartNote = option.series.find((series: { type: string }) => series.type === 'candlestick')
      .markPoint.data.find((marker: { value: string }) => marker.value === '📝');
    expect(chartNote.name).toBe('📝 复盘标注');
    expect(option.tooltip.formatter()).toBe('');
    const tooltip = document.createElement('div');
    tooltip.innerHTML = chartNote.tooltip.formatter();
    expect(tooltip.querySelector('b')?.textContent).toBe('📝 ' + tag);
    expect(tooltip.textContent).toContain(content);
    expect(tooltip.querySelector('span')?.textContent).toContain('BJT · 2001');
    expect([...tooltip.querySelectorAll('*')].map(element => element.tagName)).toEqual(['B', 'BR', 'BR', 'SPAN']);
  });

  it('ignores delayed notes and diagnosis after changing instruments', async () => {
    const replies = new Map<string, (value: object) => void>();
    state.apiOnline = true;
    mocks.api.mockImplementation((path: string) => {
      if (path.includes('symbol=XAUUSD') || path === '/ai/diagnose') {
        return new Promise<object>(resolve => { replies.set(path, resolve); });
      }
      if (path.includes('symbol=EURUSD')) return Promise.resolve({ notes: [{ id: 'eur', barUtcMs: 0 }] });
      return Promise.resolve({});
    });
    view = open();
    await flushPromises();
    await view.get('.apple-ai-btn').trigger('click');
    expect(replies.has('/ai/diagnose')).toBe(true);
    state.selectedChartSymbol = 'EURUSD';
    await flushPromises();
    expect(view.text()).toContain('复盘标注 (1)');
    replies.get('/chart/notes?symbol=XAUUSD&timeframe=M5')?.({ notes: [{ id: 'old1' }, { id: 'old2' }] });
    replies.get('/ai/diagnose')?.({ symbol: 'XAUUSD', timeframe: 'M5', reasoningSummary: 'OLD DIAGNOSIS' });
    await flushPromises();
    expect(view.text()).toContain('复盘标注 (1)');
    expect(view.find('.diag-banner').exists()).toBe(false);
  });

  it('aborts an obsolete candle download on timeframe change and aborts on unmount', async () => {
    mocks.data.mockImplementation(() => new Promise(() => {}));
    view = open();
    await flushPromises();
    expect(mocks.data).toHaveBeenCalledTimes(1);
    const original = mocks.data.mock.calls[0][1] as AbortSignal;
    state.selectedChartTf = 'H1';
    await flushPromises();
    expect(original.aborted).toBe(true);
    expect(mocks.data.mock.calls.map(([path]) => path)).toEqual([
      'XAUUSD/M5_bars_all.json', 'XAUUSD/H1_bars_all.json',
    ]);
    const current = mocks.data.mock.calls[1][1] as AbortSignal;
    expect(current.aborted).toBe(false);
    view.unmount();
    view = undefined;
    expect(current.aborted).toBe(true);
  });

  it('redraws updated calendar marks without downloading candles again', async () => {
    view = open();
    await flushPromises();
    await buttonContaining('指标').trigger('click');
    const picker = view.get('[data-dialog="指标管理器 (fx)"]');
    await picker.findAll('button').find(b => b.text().includes('财经事件'))!.trigger('click');
    const requests = mocks.data.mock.calls.length;
    const draws = mocks.setOption.mock.calls.length;
    state.calendarEvents = [{
      eventId: 'nfp', eventUtcMs: 1_700_000_300_000, importance: 'HIGH',
      category: 'NFP', affectedSymbols: ['XAUUSD'], actual: '123K'
    }];
    await flushPromises();
    expect(mocks.setOption.mock.calls.length).toBeGreaterThan(draws);
    expect(mocks.data).toHaveBeenCalledTimes(requests);
  });
});
