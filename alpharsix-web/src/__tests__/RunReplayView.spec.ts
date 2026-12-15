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
});
