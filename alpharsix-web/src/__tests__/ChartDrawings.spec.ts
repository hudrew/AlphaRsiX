import { flushPromises, mount } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import { defineComponent, reactive } from 'vue';
import { describe, it, expect, afterEach, vi } from 'vitest';
import ChartDrawingToolbar from '@/components/chart/ChartDrawingToolbar.vue';
import {
  chartDrawingStorageKey, drawingSegments, loadChartDrawings, saveChartDrawings, validChartDrawingPoint,
  type ChartDrawing,
} from '@/utils/chartDrawings';

const apiMocks = vi.hoisted(() => ({
  apiRequest: vi.fn(),
  storeState: { apiOnline: false },
}));
vi.mock('@/api/client', async importOriginal => ({
  ...await importOriginal<typeof import('@/api/client')>(),
  apiRequest: apiMocks.apiRequest,
}));
vi.mock('@/stores/alpharsixStore', () => ({
  useAlpharsixStore: () => apiMocks.storeState,
}));

const from = { timeMs: 1_800_000_000_000, price: 3000 };
const to = { timeMs: from.timeMs + 60_000, price: 3010 };
const trend: ChartDrawing = { id: 'test-trend', kind: 'trend', from, to };
const fib: ChartDrawing = { id: 'test-fib', kind: 'fib', from: to, to: from, levels: [0, 0.5, 1] };

const Button = defineComponent({ template: '<button><slot /></button>' });
const Popover = defineComponent({ template: '<div><slot name="reference" /><slot /></div>' });
const Placeholder = defineComponent({ template: '<div><slot /></div>' });
const Check = defineComponent({
  props: { modelValue: Boolean },
  emits: ['change'],
  template: `<label><input type="checkbox" :checked="modelValue" @change="$emit('change', $event.target.checked)"><slot /></label>`,
});
function toolbar() {
  return mount(ChartDrawingToolbar, {
    props: { symbol: 'XAUUSD.s', timeframe: 'MICRO' },
    global: { stubs: { ElButton: Button, ElPopover: Popover, ElSelect: Placeholder, ElOption: true, ElCheckbox: Check } },
  });
}

afterEach(() => {
  localStorage.clear();
  apiMocks.apiRequest.mockReset();
  apiMocks.storeState.apiOnline = false;
  setActivePinia(undefined);
});

describe('drawing geometry and scoped browser storage', () => {
  it('maps trend endpoints and only enabled Fib levels while retaining the swing direction', () => {
    const segments = drawingSegments([trend, fib]);
    expect(segments[0]).toEqual({ id: trend.id, kind: 'trend', from, to, label: '趋势线' });
    expect(segments.slice(1).map(segment => [segment.label, segment.from.price])).toEqual([
      ['0%', 3000], ['50%', 3005], ['100%', 3010],
    ]);
    expect(segments.slice(1).every(segment => segment.from.timeMs === from.timeMs && segment.to.timeMs === to.timeMs)).toBe(true);
  });
  it('rejects malformed anchors and foreign or malformed persisted data', () => {
    expect(validChartDrawingPoint({ timeMs: NaN, price: 4 })).toBe(false);
    expect(validChartDrawingPoint({ timeMs: 1.5, price: 4 })).toBe(false);
    expect(validChartDrawingPoint({ timeMs: 1, price: Infinity })).toBe(false);
    expect(chartDrawingStorageKey('bad/symbol', 'M5')).toBeNull();
    expect(saveChartDrawings(localStorage, 'XAUUSD.s', 'MICRO', [trend, trend])).toBe(true);
    expect(loadChartDrawings(localStorage, 'XAUUSD.s', 'MICRO')).toEqual([trend]);
    expect(loadChartDrawings(localStorage, 'XAUUSD.s', 'M1')).toEqual([]);
    expect(loadChartDrawings(localStorage, 'xauusd.s', 'MICRO')).toEqual([]);
    expect(loadChartDrawings(localStorage, 'EURUSD', 'MICRO')).toEqual([]);
    const key = chartDrawingStorageKey('XAUUSD.s', 'MICRO')!;
    localStorage.setItem(key, JSON.stringify({ version: 2, symbol: 'XAUUSD.s', timeframe: 'MICRO', drawings: [trend] }));
    expect(loadChartDrawings(localStorage, 'XAUUSD.s', 'MICRO')).toEqual([]);
    localStorage.setItem(key, JSON.stringify({ version: 1, symbol: 'XAUUSD.s', timeframe: 'H1', drawings: [trend] }));
    expect(loadChartDrawings(localStorage, 'XAUUSD.s', 'MICRO')).toEqual([]);
    expect(saveChartDrawings({ setItem: () => { throw Error('quota'); } }, 'XAUUSD.s', 'MICRO', [trend])).toBe(false);
  });
});

describe('chart drawing toolbar', () => {
  it('arms only an explicit tool, stores its two points, and clears capture on context changes', async () => {
    const w = toolbar();
    try {
      const vm = w.vm as unknown as { addPoint: (point: typeof from) => boolean };
      const click = (text: string) => w.findAll('button').find(b => b.text() === text)!.trigger('click');
      expect(vm.addPoint(from)).toBe(false);
      await click('趋势线');
      expect(w.emitted('capture')?.at(-1)).toEqual([true]);
      expect(vm.addPoint(from)).toBe(true);
      expect(vm.addPoint(from)).toBe(false);
      expect(vm.addPoint(to)).toBe(true);
      expect(w.emitted('capture')?.at(-1)).toEqual([false]);
      expect(loadChartDrawings(localStorage, 'XAUUSD.s', 'MICRO')).toHaveLength(1);
      await click('趋势线');
      expect(vm.addPoint(from)).toBe(true);
      await w.setProps({ timeframe: 'H1' });
      expect(vm.addPoint(to)).toBe(false);
      expect(w.emitted('change')?.at(-1)).toEqual([[]]);
      await w.setProps({ timeframe: 'MICRO' });
      expect((w.emitted('change')?.at(-1)?.[0] as ChartDrawing[])).toHaveLength(1);
      await click('删除所选');
      expect(loadChartDrawings(localStorage, 'XAUUSD.s', 'MICRO')).toEqual([]);
    } finally { w.unmount(); }
  });
  it('persists drawing level toggles, supports undo and lets Escape cancel without saving', async () => {
    const w = toolbar();
    try {
      const vm = w.vm as unknown as { addPoint: (point: typeof from) => boolean };
      const click = (text: string) => w.findAll('button').find(b => b.text() === text)!.trigger('click');
      await click('斐波那契回撤');
      expect(vm.addPoint(from)).toBe(true);
      window.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape' }));
      expect(vm.addPoint(to)).toBe(false);
      expect(loadChartDrawings(localStorage, 'XAUUSD.s', 'MICRO')).toEqual([]);
      await click('斐波那契回撤');
      expect(vm.addPoint(from)).toBe(true);
      expect(vm.addPoint({ ...to, price: from.price })).toBe(false);
      expect(vm.addPoint(to)).toBe(true);
      await w.vm.$nextTick();
      const level = w.findAll('label').find(row => row.text() === '50%')!;
      await level.get('input').setValue(false);
      expect(drawingSegments(loadChartDrawings(localStorage, 'XAUUSD.s', 'MICRO')).some(seg => seg.label === '50%')).toBe(false);
      await click('撤销');
      expect(loadChartDrawings(localStorage, 'XAUUSD.s', 'MICRO')).toEqual([]);
    } finally { w.unmount(); }
  });

  it('syncs with server only when Pinia is active and apiOnline is true', async () => {
    const storeState = reactive({ apiOnline: false });
    apiMocks.storeState = storeState as { apiOnline: boolean };
    const pinia = createPinia();
    setActivePinia(pinia);
    apiMocks.apiRequest.mockResolvedValueOnce({
      drawings: [trend],
      storageBackend: 'POSTGRESQL',
    });

    const w = mount(ChartDrawingToolbar, {
      props: { symbol: 'XAUUSD.s', timeframe: 'MICRO' },
      global: {
        plugins: [pinia],
        stubs: { ElButton: Button, ElPopover: Popover, ElSelect: Placeholder, ElOption: true, ElCheckbox: Check },
      },
    });
    try {
      await flushPromises();
      expect(apiMocks.apiRequest).not.toHaveBeenCalled();

      storeState.apiOnline = true;
      await flushPromises();
      expect(apiMocks.apiRequest).toHaveBeenCalledWith(
        '/chart/drawings?symbol=XAUUSD.s&timeframe=MICRO',
        'GET',
        undefined,
        undefined,
        expect.any(AbortSignal),
      );
      expect(loadChartDrawings(localStorage, 'XAUUSD.s', 'MICRO')).toEqual([trend]);
      expect(w.text()).toContain('已同步数据库');

      apiMocks.apiRequest.mockResolvedValueOnce({ storageBackend: 'POSTGRESQL' });
      const click = (text: string) => w.findAll('button').find(b => b.text() === text)!.trigger('click');
      await click('删除所选');
      await flushPromises();
      expect(apiMocks.apiRequest).toHaveBeenLastCalledWith('/chart/drawings', 'PUT', {
        symbol: 'XAUUSD.s',
        timeframe: 'MICRO',
        drawings: [],
      });
      expect(w.text()).toContain('已同步至数据库');
    } finally {
      w.unmount();
    }
  });
});
