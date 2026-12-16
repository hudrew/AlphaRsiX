import { flushPromises, mount } from '@vue/test-utils';
import { defineComponent, h } from 'vue';
import { createMemoryHistory, createRouter, RouterView } from 'vue-router';
import { afterEach, describe, expect, it, vi } from 'vitest';
import RunReplayView from '@/views/RunReplayView.vue';

const snapshot = (runId: string, symbol: string) => ({
  runId,
  frames: [{ utcMs: 120_000, symbols: { [symbol]: {
    utcMs: 120_000, states: { H1: { alpharsix: 'NORMAL_MOMENTUM', dir: 'BULLISH' } }
  } } }]
});
const response = (body: unknown) => new Response(JSON.stringify(body));

describe('historical replay', () => {
  afterEach(() => vi.unstubAllGlobals());

  it('pins requests to the route, ignores late old responses and returns to LIVE without a write', async () => {
    let releaseOld!: (value: Response) => void;
    const fetch = vi.fn()
      .mockReturnValueOnce(new Promise<Response>((resolve) => { releaseOld = resolve; }))
      .mockResolvedValueOnce(response(snapshot('beta', 'EURUSD')));
    vi.stubGlobal('fetch', fetch);
    const router = createRouter({
      history: createMemoryHistory(),
      routes: [
        { path: '/dashboard', name: 'dashboard', component: defineComponent(() => () => h('p', 'LIVE')) },
        { path: '/runs/:runId/replay', name: 'run-replay', component: RunReplayView }
      ]
    });
    await router.push('/runs/alpha/replay');
    const wrapper = mount(RouterView, { global: { plugins: [router] } });
    expect(wrapper.text()).toContain('正在加载');
    await router.push('/runs/beta/replay');
    await flushPromises();
    releaseOld(response(snapshot('alpha', 'XAUUSD')));
    await flushPromises();
    expect(wrapper.text()).toContain('批次：beta');
    expect(wrapper.text()).toContain('EURUSD');
    expect(wrapper.text()).not.toContain('XAUUSD');
    expect(fetch.mock.calls.map(([path, opts]) => [path, opts.method])).toEqual([
      ['/api/runs/alpha/replay', 'GET'],
      ['/api/runs/beta/replay', 'GET']
    ]);
    await wrapper.get('a').trigger('click');
    await flushPromises();
    expect(wrapper.text()).toBe('LIVE');
    expect(fetch).toHaveBeenCalledTimes(2);
    wrapper.unmount();
  });

  it('shows pinned OHLC and indicators, pages backwards, and ignores charts from an old timeframe', async () => {
    let releaseOld!: (value: Response) => void;
    const chart = (timeframe: string, value: number, previousBefore: number | null = null) => ({
      runId: 'alpha', symbol: 'XAUUSD', timeframe, slice: 'all', previousBefore,
      bars: [{ t: 120_000, o: value, h: value + 2, l: value - 1, c: value + 1, rsi: 56.3, ema9: value }]
    });
    const fetch = vi.fn()
      .mockResolvedValueOnce(response({ ...snapshot('alpha', 'XAUUSD'), chartCatalog: { XAUUSD: [] } }))
      .mockReturnValueOnce(new Promise<Response>(resolve => { releaseOld = resolve; }))
      .mockResolvedValueOnce(response(chart('H1', 2150, 120_000)))
      .mockResolvedValueOnce(response(chart('H1', 2140)));
    vi.stubGlobal('fetch', fetch);
    const router = createRouter({
      history: createMemoryHistory(),
      routes: [
        { path: '/dashboard', name: 'dashboard', component: defineComponent(() => () => h('p', 'LIVE')) },
        { path: '/runs/:runId/replay', name: 'run-replay', component: RunReplayView }
      ]
    });
    await router.push('/runs/alpha/replay');
    const wrapper = mount(RouterView, { global: { plugins: [router] } });
    await flushPromises();
    await wrapper.get('[aria-label="历史周期"]').setValue('H1');
    await flushPromises();
    releaseOld(response(chart('M5', 1010)));
    await flushPromises();
    expect(wrapper.findAll('[data-candle]')).toHaveLength(1);
    expect(wrapper.text()).toContain('2150');
    expect(wrapper.text()).toContain('56.3');
    expect(wrapper.text()).not.toContain('1010');
    await wrapper.findAll('button').find(btn => btn.text() === '更早 60 根')!.trigger('click');
    await flushPromises();
    expect(wrapper.text()).toContain('2140');
    expect(fetch.mock.calls.map(([path, opts]) => [path, opts.method])).toEqual([
      ['/api/runs/alpha/replay', 'GET'],
      ['/api/runs/alpha/replay?chartSymbol=XAUUSD&chartTf=M5&chartSlice=all', 'GET'],
      ['/api/runs/alpha/replay?chartSymbol=XAUUSD&chartTf=H1&chartSlice=all', 'GET'],
      ['/api/runs/alpha/replay?chartSymbol=XAUUSD&chartTf=H1&chartSlice=all&before=120000', 'GET']
    ]);
    wrapper.unmount();
  });
});
