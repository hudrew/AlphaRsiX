import { describe, expect, it, vi } from 'vitest';
import { flushPromises, mount } from '@vue/test-utils';
import { createMemoryHistory, createRouter } from 'vue-router';
import { defineComponent } from 'vue';
import { getNewsItems, marketOutcomeLabels, marketPrice, newsGroup, safeNewsUrl, queryForNews, visibleMarketLabels } from '@/api/goldNews';
import GoldNewsPanel from '@/components/GoldNewsPanel.vue';

const now = Date.parse('2026-12-18T12:00:00Z');
const initial = { id: 'p1', sourceId: 'fed', sourceName: '美联储', kind: 'FED_RSS' as const, title: 'CPI 与现货黄金',
  publishedAt: now, receivedAt: now + 1000, category: '宏观驱动', url: 'https://www.federalreserve.gov/feeds/' };
const social = { ...initial, id: 'p2', sourceId: 'x', sourceName: 'X 博主', kind: 'X' as const, title: 'CPI 我的观点' };
const Plain = defineComponent({ template: '<div><slot /></div>' });
const Button = defineComponent({ template: '<button><slot /></button>' });
const Alert = defineComponent({ props: ['title'], template: '<div>{{ title }}</div>' });
const Drawer = defineComponent({ props: ['modelValue'], template: '<div v-if="modelValue"><slot /></div>' });
const Tabs = defineComponent({ template: '<div><slot /></div>' });
const Pane = defineComponent({ props: ['label'], template: '<section><h4>{{ label }}</h4><slot /></section>' });
const Input = defineComponent({
  props: ['modelValue'],
  emits: ['update:modelValue'],
  template: `<input :value="modelValue" @input="$emit('update:modelValue', $event.target.value)" />`,
});
const Empty = defineComponent({ props: ['description'], template: '<div>{{ description }}</div>' });
const Link = defineComponent({ template: '<a><slot /></a>' });

async function mountPanel() {
  const page = defineComponent({ template: '<div />' });
  const router = createRouter({ history: createMemoryHistory(), routes: [{ path: '/calendar', component: page }, { path: '/external-sources', component: page }] });
  await router.push('/calendar?tab=news');
  return { router, wrapper: mount(GoldNewsPanel, {
    global: { plugins: [router], directives: { loading: () => {} }, stubs: {
      'el-card': Plain, 'el-button': Button, 'el-select': Plain, 'el-option': Plain, 'el-input': Input,
      'el-link': Link, 'el-tabs': Tabs, 'el-tab-pane': Pane, 'el-tag': Plain, 'el-empty': Empty, 'el-alert': Alert, 'el-drawer': Drawer,
    } },
  }) };
}
const response = (data: unknown, status = 200) => new Response(JSON.stringify(data), { status });

describe('gold news', () => {
  it('maps front-end filters to the server query with fixed UTC window bounds', () => {
    expect(newsGroup(social)).toBe('social');
    expect(queryForNews({ group: 'official', source: 'fed', range: 1, language: 'en', keywords: '  CPI 黄金  ' }, now)).toEqual({
      q: 'CPI 黄金', category: 'OFFICIAL', sourceId: 'fed', after: '2026-12-17T12:00:00.000Z', before: '2026-12-18T12:00:00.000Z', language: 'en', limit: 50,
    });
  });
  it('rejects unsafe, credential-bearing and relative upstream links', () => {
    for (const raw of ['javascript:alert(1)', 'https://user:secret@foo.invalid/', '/api/foo', 'http://foo.invalid/']) expect(safeNewsUrl(raw)).toBeUndefined();
    expect(safeNewsUrl(initial.url)).toBe(initial.url);
    expect(safeNewsUrl(null)).toBeUndefined();
    expect(safeNewsUrl('')).toBeUndefined();
  });
  it('formats Polymarket quotes in cents and never estimates missing or invalid rows', () => {
    expect(marketPrice(0.48)).toBe('48.0¢');
    expect(marketPrice(0)).toBe('0.0¢');
    expect(marketPrice(null)).toBe('未知');
    expect(marketPrice(1.1)).toBe('未知');
    const common = { id: 'gold', title: '黄金', sourceId: 'pred', sourceName: '市场' };
    expect(marketOutcomeLabels({ ...common, kind: 'KALSHI', market: { up: 0.56, down: 0.44, state: 'OPEN', quoteType: 'BID_ASK_MIDPOINT', labelA: 'Yes', labelB: 'No' } })).toEqual(['是', '否']);
    const pm = { ...common, kind: 'POLYMARKET' as const, market: { up: 0.56, down: 0.44, state: 'OPEN', quoteType: 'OUTCOME_PRICE', labelA: 'Up', labelB: 'Down' } };
    expect(marketOutcomeLabels(pm)).toEqual(['涨', '跌']);
    expect(visibleMarketLabels(pm)).toBeNull();
    expect(visibleMarketLabels({ ...pm, market: { ...pm.market, quoteState: 'FRESH' } })).toEqual(['涨', '跌']);
    expect(visibleMarketLabels({ ...pm, market: { ...pm.market, quoteState: 'STALE' } })).toBeNull();
    expect(visibleMarketLabels({ ...pm, market: { ...pm.market, quoteState: 'FRESH', labelA: 'Yes' } })).toBeNull();
  });
  it('renders a news item as text, opens source settings, and clears privileged data after revocation', async () => {
    const fetchMock = vi.fn<typeof fetch>()
      .mockResolvedValueOnce(new Response(JSON.stringify({ items: [initial, { ...social, title: '<b>不可信内容</b>' }, { ...social, id: 'tg', kind: 'TELEGRAM',
        sourceId: 'tg-secret', sourceName: '受限 Telegram', title: '获准但不能跳转的条目', url: null }],
        statuses: [
          { sourceId: 'b', sourceName: '劳工统计局', kind: 'BLS_RSS', status: 'RATE_LIMITED' },
          { sourceId: 'mock', sourceName: '无新条目源', kind: 'RSS', status: 'NO_ITEMS' },
          { sourceId: 'pm', sourceName: 'Polymarket', kind: 'POLYMARKET', status: 'STALE', lastSuccessAt: '2026-12-18T12:00:00Z' },
        ],
        links: [
          { id: 'pred-link', kind: 'PREDICTION_LINK', name: 'CME FedWatch', url: 'https://www.cmegroup.com/markets/interest-rates/cme-fedwatch-tool.html' },
          { id: 'news-link', kind: 'LINK', name: '金十快讯', url: 'https://flash.jin10.com/' },
        ],
        predictions: [
          { id: 'kalshi-1', title: '黄金收盘高于阈值？', sourceId: 'ka', sourceName: 'Kalshi', kind: 'KALSHI',
            market: { up: 0.61, down: 0.39, state: 'OPEN', quoteState: 'FRESH', quoteType: 'BID_ASK_MIDPOINT', labelA: 'Yes', labelB: 'No' } },
          { id: 'polymarket-1', title: '黄金预测样例', sourceId: 'pm', sourceName: 'Polymarket', kind: 'POLYMARKET',
            market: { up: 0.63, down: 0.38, state: 'OPEN', quoteState: 'FRESH', quoteType: 'OUTCOME_PRICE', labelA: 'Up', labelB: 'Down' }, url: 'https://polymarket.com/event/mock-one' },
          { id: 'polymarket-2', title: '黄金已结算样例', sourceId: 'pm', sourceName: 'Polymarket',
            market: { up: 1, down: 0, state: 'RESOLVED' } },
          { id: 'stale', title: '上次读取的报价', sourceId: 'pm', sourceName: 'Polymarket', kind: 'POLYMARKET',
            market: { up: 0.77, down: 0.23, state: 'OPEN', quoteState: 'STALE', quoteType: 'OUTCOME_PRICE', labelA: 'Up', labelB: 'Down' } },
        ] })))
      .mockResolvedValueOnce(new Response(JSON.stringify({ error: 'forbidden' }), { status: 403 }));
    vi.stubGlobal('fetch', fetchMock);
    const { wrapper, router } = await mountPanel();
    try {
      await flushPromises();
      expect(fetchMock).toHaveBeenNthCalledWith(1, '/api/news/items?limit=50', expect.objectContaining({ method: 'GET' }));
      expect(wrapper.text()).toContain('CPI 与现货黄金');
      expect(wrapper.text()).toContain('<b>不可信内容</b>');
      expect(wrapper.find('b').exists()).toBe(false);
      const telegram = wrapper.get('ul[aria-label="黄金资讯列表"]').findAll('li').find(row => row.text().includes('获准但不能跳转的条目'))!;
      expect(telegram.find('a').exists()).toBe(false);
      await telegram.get('button').trigger('click');
      expect(wrapper.text()).not.toContain('查看原文');
      const predictions = wrapper.get('ul[aria-label="黄金预测市场列表"]');
      expect(predictions.text()).toContain('63.0¢');
      expect(predictions.text()).toContain('报价已过期');
      expect(predictions.text()).not.toContain('77.0¢');
      const kalshi = predictions.findAll('li').find(row => row.text().includes('Kalshi'))!;
      expect(kalshi.text()).toContain('买卖价中点');
      expect(kalshi.text()).toMatch(/是\s*61\.0¢/);
      expect(kalshi.text()).toMatch(/否\s*39\.0¢/);
      expect(kalshi.text()).not.toMatch(/涨\s*61\.0¢/);
      const predictionTab = wrapper.findAll('section').find(tab => tab.text().includes('预测市场'))!;
      const articleTab = wrapper.findAll('section').find(tab => tab.text().includes('资讯流'))!;
      expect(predictionTab.text()).toContain('CME FedWatch');
      expect(articleTab.text()).not.toContain('CME FedWatch');
      expect(articleTab.text()).toContain('金十快讯');
      expect(articleTab.text()).toContain('劳工统计局（被限流）');
      expect(articleTab.text()).not.toContain('无新条目源（');
      expect(articleTab.text()).not.toContain('Polymarket（同步已过期');
      expect(predictionTab.text()).toContain('Polymarket（同步已过期，上次成功 2026-12-18 12:00:00 UTC）');
      expect(predictionTab.text()).not.toContain('金十快讯');
      expect(wrapper.get('ul[aria-label="黄金预测市场列表"]').text()).toContain('已结算');
      expect(wrapper.get('ul[aria-label="黄金预测市场列表"]').text()).not.toContain('100.0¢');
      expect(wrapper.get('a[href="https://polymarket.com/event/mock-one"]').text()).toContain('规则');
      await wrapper.get('button[aria-label="配置新闻源"]').trigger('click');
      await flushPromises();
      expect(router.currentRoute.value.fullPath).toBe('/external-sources?tab=news');
      await wrapper.findAll('button').find(x => x.text() === '刷新列表')!.trigger('click');
      await flushPromises();
      expect(wrapper.text()).not.toContain('CPI 与现货黄金');
      expect(wrapper.text()).not.toContain('不可信内容');
      expect(wrapper.text()).not.toContain('黄金预测样例');
      expect(wrapper.text()).not.toContain('同步已过期');
      expect(wrapper.text()).not.toContain('受限 Telegram');
      expect(wrapper.text()).not.toContain('此筛选条件下暂无资讯');
    } finally { wrapper.unmount(); vi.unstubAllGlobals(); }
  });
  it('debounces server filtering, discards aborted replies, and keeps opaque cursor bound to the same query', async () => {
    vi.useFakeTimers();
    let finishFirst: (r: Response) => void = () => {};
    const next = 'cursor+signature/with=padding';
    const filtered = { ...initial, id: 'server', title: '服务端命中（标题没有搜索词）' };
    const later = { ...initial, id: 'page2', title: '第二页服务器结果' };
    const fetchMock = vi.fn<typeof fetch>()
      .mockImplementationOnce(() => new Promise(resolve => { finishFirst = resolve; }))
      .mockResolvedValueOnce(response({ items: [filtered], nextCursor: next }))
      .mockResolvedValueOnce(response({ items: [filtered, later], nextCursor: 'next2' }))
      .mockResolvedValueOnce(response({ error: 'expired' }, 410))
      .mockResolvedValueOnce(response({ items: [later] }));
    vi.stubGlobal('fetch', fetchMock);
    const { wrapper } = await mountPanel();
    try {
      const input = wrapper.get('input[aria-label="搜索资讯关键词"]');
      await input.setValue('黄');
      await input.setValue('黄金');
      expect(fetchMock).toHaveBeenCalledTimes(1);
      expect(fetchMock.mock.calls[0][1]?.signal?.aborted).toBe(true);
      await vi.advanceTimersByTimeAsync(250);
      await flushPromises();
      finishFirst(response({ items: [{ ...initial, title: '已经过期的查询' }] }));
      await flushPromises();
      const url = (idx: number) => new URL(String(fetchMock.mock.calls[idx][0]), 'https://example.invalid').searchParams;
      expect(url(1).get('q')).toBe('黄金');
      expect(url(1).has('cursor')).toBe(false);
      expect(wrapper.text()).toContain('服务端命中（标题没有搜索词）');
      expect(wrapper.text()).not.toContain('已经过期的查询');
      await wrapper.findAll('button').find(button => button.text() === '加载更多')!.trigger('click');
      await flushPromises();
      expect(url(2).get('cursor')).toBe(next);
      expect(url(2).get('q')).toBe('黄金');
      expect(wrapper.get('ul[aria-label="黄金资讯列表"]').findAll('li')).toHaveLength(2);
      await wrapper.findAll('button').find(button => button.text() === '加载更多')!.trigger('click');
      await flushPromises();
      expect(url(3).get('cursor')).toBe('next2');
      expect(url(4).has('cursor')).toBe(false);
      expect(wrapper.text()).toContain('分页已失效');
      expect(wrapper.text()).not.toContain('服务端命中（标题没有搜索词）');
      expect(wrapper.text()).toContain('第二页服务器结果');
    } finally { wrapper.unmount(); vi.unstubAllGlobals(); vi.useRealTimers(); }
  });
  it('checks for new news after loading another page without replacing rows, cursor or detail', async () => {
    vi.useFakeTimers();
    const later = { ...initial, id: 'old-2', title: '较早分页条目', receivedAt: now - 1000 };
    const newItem = { ...initial, id: 'arrived', title: '新入库条目', receivedAt: now + 2000 };
    const request = vi.fn<typeof fetch>()
      .mockResolvedValueOnce(response({ items: [initial], nextCursor: 'old-page-2' }))
      .mockResolvedValueOnce(response({ items: [later], nextCursor: 'old-page-3' }))
      .mockResolvedValueOnce(response({ items: [newItem, initial], nextCursor: 'new-page-2' }))
      .mockResolvedValueOnce(response({ items: [newItem, initial], nextCursor: 'new-page-2' }));
    vi.stubGlobal('fetch', request);
    const { wrapper } = await mountPanel();
    try {
      await flushPromises();
      const button = (title: string) => wrapper.findAll('button').find(el => el.text() === title)!;
      await button('加载更多').trigger('click');
      await flushPromises();
      const oldButton = button('较早分页条目');
      await oldButton.trigger('click');
      const checkedUrl = (i: number) => new URL(String(request.mock.calls[i][0]), 'https://example.invalid');
      await vi.advanceTimersByTimeAsync(30_000);
      await flushPromises();
      expect(checkedUrl(1).searchParams.get('cursor')).toBe('old-page-2');
      expect(checkedUrl(2).searchParams.has('cursor')).toBe(false);
      expect(wrapper.get('ul[aria-label="黄金资讯列表"]').findAll('li')).toHaveLength(2);
      expect(button('较早分页条目').element).toBe(oldButton.element);
      expect(wrapper.get('h3').text()).toBe('较早分页条目');
      expect(wrapper.text()).not.toContain('新入库条目');
      expect(button('加载更多')).toBeTruthy();
      await button('有新资讯，点击更新').trigger('click');
      await flushPromises();
      expect(checkedUrl(3).searchParams.has('cursor')).toBe(false);
      expect(wrapper.text()).toContain('新入库条目');
      expect(wrapper.text()).not.toContain('较早分页条目');
      expect(wrapper.text()).not.toContain('有新资讯，点击更新');
    } finally { wrapper.unmount(); vi.unstubAllGlobals(); vi.useRealTimers(); }
  });
  it('fails closed on permission loss discovered by a background check', async () => {
    vi.useFakeTimers();
    const privateItem = { ...initial, id: 'private', kind: 'TELEGRAM', sourceId: 'private-tg', title: '授权私聊资讯' };
    vi.stubGlobal('fetch', vi.fn<typeof fetch>()
      .mockResolvedValueOnce(response({ items: [privateItem], nextCursor: 'limited-cursor' }))
      .mockResolvedValueOnce(response({ error: 'forbidden' }, 403)));
    const { wrapper } = await mountPanel();
    try {
      await flushPromises();
      await wrapper.findAll('button').find(el => el.text() === '授权私聊资讯')!.trigger('click');
      expect(wrapper.get('h3').text()).toContain('授权私聊资讯');
      await vi.advanceTimersByTimeAsync(30_000);
      await flushPromises();
      expect(wrapper.text()).not.toContain('授权私聊资讯');
      expect(wrapper.text()).not.toContain('加载更多');
      expect(wrapper.text()).toContain('没有资讯读取权限');
    } finally { wrapper.unmount(); vi.unstubAllGlobals(); vi.useRealTimers(); }
  });
  it('does not show an empty-success message when querying the server fails', async () => {
    vi.stubGlobal('fetch', vi.fn<typeof fetch>().mockResolvedValue(response({ error: 'unavailable' }, 503)));
    const { wrapper } = await mountPanel();
    try {
      await flushPromises();
      expect(wrapper.text()).toContain('暂时无法读取资讯');
      expect(wrapper.text()).not.toContain('此筛选条件下暂无资讯');
    } finally { wrapper.unmount(); vi.unstubAllGlobals(); }
  });
  it('reads only the local API route with a same-origin session', async () => {
    const fetchMock = vi.fn<typeof fetch>().mockResolvedValue(new Response(JSON.stringify({ items: [] })));
    vi.stubGlobal('fetch', fetchMock);
    try {
      await getNewsItems();
      expect(fetchMock).toHaveBeenCalledWith('/api/news/items?limit=50', expect.objectContaining({ credentials: 'same-origin' }));
    } finally { vi.unstubAllGlobals(); }
  });
});
