import { flushPromises, mount } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { reactive } from 'vue';
import ChartView from '@/views/ChartView.vue';
import ChartIndicatorDefaultsDialog from '@/components/chart/ChartIndicatorDefaultsDialog.vue';
import { sanitizeChartIndicatorPrefs } from '@/config/chartIndicators';
import { CHART_INDICATOR_STORAGE_KEY, useChartIndicatorPrefStore } from '@/stores/chartIndicatorPrefStore';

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
  activeSymbols: ['XAUUSD'], calendarEvents: [], apiOnline: false,
});
const candles = (n: number) => ({ bars: Array.from({ length: n }, (_, i) => ({
  t: 1_700_000_000_000 + i * 300000, o: 2000, h: 2002, l: 1999, c: 2001,
})) });
function delayedRead() {
  let finish!: (value: object) => void;
  mocks.api.mockReturnValueOnce(new Promise<object>(resolve => { finish = resolve; }));
  return (values: unknown) => finish({
    chartIndicatorsConfigured: true, chartIndicators: sanitizeChartIndicatorPrefs(values),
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
    ChartIndicatorDefaultsDialog: true, MacroWindBar: true, CustomAlertDialog: true, MultiTfSplitModal: true,
    ElSelect: true, ElOption: true, ElButton: true, ElIcon: true, ElTag: true,
    ElDrawer: true, ElInput: true, ElTooltip: true, ElAlert: true, ElEmpty: true,
  } } });
}
function button(label: string) {
  const match = view!.findAll('button').find(b => b.text() === label);
  if (!match) throw new Error('Missing button: ' + label);
  return match;
}

describe('chart preferences integration', () => {
  beforeEach(() => {
    localStorage.clear();
    vi.resetAllMocks();
    mocks.eventHandlers.clear();
    mocks.data.mockResolvedValue(candles(300));
    Object.assign(state, { selectedChartSymbol: 'XAUUSD', selectedChartTf: 'M5', datasetVersion: 1 });
    pinia = createPinia();
    setActivePinia(pinia);
  });
  afterEach(() => { view?.unmount(); view = undefined; });

  it('renders cache first, then applies server preferences, including all candles and reset', async () => {
    localStorage.setItem(CHART_INDICATOR_STORAGE_KEY, JSON.stringify({
      chartIndicatorsConfigured: true, chartIndicators: { candleWindow: 120, subMode: 'RSI' },
    }));
    const resolve = delayedRead();
    view = open();
    await flushPromises();
    expect(range()).toEqual([180, 299]);
    expect(button('RSI').attributes('aria-pressed')).toBe('true');
    resolve({ overlays: { ema: false }, subMode: 'KDJ', candleWindow: 0 });
    await flushPromises();
    expect(range()).toEqual([0, 299]);
    expect(button('EMA').attributes('aria-pressed')).toBe('false');
    expect(button('KDJ').attributes('aria-pressed')).toBe('true');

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
    await button('RSI').trigger('click');
    await button('高周期带').trigger('click');
    mocks.eventHandlers.get('datazoom')?.({ startValue: 45, endValue: 90 });
    resolve({ overlays: { ribbon: true }, subMode: 'KDJ', candleWindow: 240 });
    await flushPromises();
    expect(button('RSI').attributes('aria-pressed')).toBe('true');
    expect(button('高周期带').attributes('aria-pressed')).toBe('false');
    expect(range()).toEqual([45, 90]);
    state.selectedChartTf = 'H1';
    await flushPromises();
    expect(range()).toEqual([60, 299]);
  });

  it('keeps the current view after save-only but applies an explicit immediate save and double-click reset', async () => {
    const resolve = delayedRead();
    view = open();
    await flushPromises();
    await button('默认指标').trigger('click');
    const dialog = view.getComponent(ChartIndicatorDefaultsDialog);
    expect(dialog.props('modelValue')).toBe(true);
    const saved = sanitizeChartIndicatorPrefs({ overlays: { ema: false }, subMode: 'VOL', candleWindow: 240 });
    useChartIndicatorPrefStore().defaults = saved;
    dialog.vm.$emit('saved', saved);
    resolve(saved);
    await flushPromises();
    expect(range()).toEqual([240, 299]);
    expect(button('MACD').attributes('aria-pressed')).toBe('true');
    dialog.vm.$emit('apply', saved);
    await flushPromises();
    expect(range()).toEqual([60, 299]);
    expect(button('VOL').attributes('aria-pressed')).toBe('true');
    await button('60根').trigger('click');
    await view.get('.canvas-shell').trigger('dblclick');
    expect(mocks.dispatchAction.mock.lastCall?.[0].startValue).toBe(60);
  });
});
