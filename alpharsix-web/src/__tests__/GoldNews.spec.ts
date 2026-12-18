import { describe, expect, it, vi } from 'vitest';
import { flushPromises, mount } from '@vue/test-utils';
import { createMemoryHistory, createRouter } from 'vue-router';
import { defineComponent } from 'vue';
import { getNewsItems, marketOutcomeLabels, marketPrice, newsGroup, safeNewsUrl, searchNews } from '@/api/goldNews';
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
const Link = defineComponent({ template: '<a><slot /></a>' });

describe('gold news', () => {
  it('groups social sources independently of any upstream title and combines filters', () => {
    expect(newsGroup(social)).toBe('social');
    expect(searchNews([social, initial], { group: 'official', source: '', range: 1, language: '', keywords: 'cpi 黄金' }, now)).toEqual([initial]);
    expect(searchNews([initial], { group: '', source: '', range: 1, language: '', keywords: '' }, now + 2 * 86_400_000)).toEqual([]);
  });
  it('rejects unsafe, credential-bearing and relative upstream links', () => {
    for (const raw of ['javascript:alert(1)', 'https://user:secret@foo.invalid/', '/api/foo', 'http://foo.invalid/']) expect(safeNewsUrl(raw)).toBeUndefined();
    expect(safeNewsUrl(initial.url)).toBe(initial.url);
  });
  it('formats Polymarket quotes in cents and never estimates missing or invalid rows', () => {
    expect(marketPrice(0.48)).toBe('48.0¢');
    expect(marketPrice(0)).toBe('0.0¢');
    expect(marketPrice(null)).toBe('未知');
    expect(marketPrice(1.1)).toBe('未知');
    const common = { id: 'gold', title: '黄金', sourceId: 'pred', sourceName: '市场' };
    expect(marketOutcomeLabels({ ...common, kind: 'KALSHI', market: { up: 0.56, down: 0.44, state: 'OPEN', quoteType: 'BID_ASK_MIDPOINT' } })).toEqual(['是', '否']);
    expect(marketOutcomeLabels({ ...common, kind: 'POLYMARKET', market: { up: 0.56, down: 0.44, state: 'OPEN', quoteType: 'OUTCOME_PRICE' } })).toEqual(['涨', '跌']);
  });
  it('renders a news item as text, opens source settings, and clears privileged data after revocation', async () => {
    const fetchMock = vi.fn<typeof fetch>()
      .mockResolvedValueOnce(new Response(JSON.stringify({ items: [initial, { ...social, title: '<b>不可信内容</b>' }],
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
            market: { up: 0.61, down: 0.39, state: 'OPEN', quoteType: 'BID_ASK_MIDPOINT', labelA: 'Yes', labelB: 'No' } },
          { id: 'polymarket-1', title: '黄金预测样例', sourceId: 'pm', sourceName: 'Polymarket',
            market: { up: 0.63, down: 0.38, state: 'OPEN' }, url: 'https://polymarket.com/event/mock-one' },
          { id: 'polymarket-2', title: '黄金已结算样例', sourceId: 'pm', sourceName: 'Polymarket',
            market: { up: 1, down: 0, state: 'RESOLVED' } },
        ] })))
      .mockResolvedValueOnce(new Response(JSON.stringify({ error: 'forbidden' }), { status: 403 }));
    vi.stubGlobal('fetch', fetchMock);
    const page = defineComponent({ template: '<div />' });
    const router = createRouter({ history: createMemoryHistory(), routes: [{ path: '/calendar', component: page }, { path: '/external-sources', component: page }] });
    await router.push('/calendar?tab=news');
    const wrapper = mount(GoldNewsPanel, {
      global: { plugins: [router], directives: { loading: () => {} }, stubs: {
        'el-card': Plain, 'el-button': Button, 'el-select': Plain, 'el-option': Plain, 'el-input': Plain,
        'el-link': Link, 'el-tabs': Tabs, 'el-tab-pane': Pane, 'el-tag': Plain, 'el-empty': Plain, 'el-alert': Alert, 'el-drawer': Drawer,
      } },
    });
    try {
      await flushPromises();
      expect(fetchMock).toHaveBeenNthCalledWith(1, '/api/news/items', expect.objectContaining({ method: 'GET' }));
      expect(wrapper.text()).toContain('CPI 与现货黄金');
      expect(wrapper.text()).toContain('<b>不可信内容</b>');
      expect(wrapper.find('b').exists()).toBe(false);
      const predictions = wrapper.get('ul[aria-label="黄金预测市场列表"]');
      expect(predictions.text()).toContain('63.0¢');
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
    } finally { wrapper.unmount(); vi.unstubAllGlobals(); }
  });
  it('reads only the local API route with a same-origin session', async () => {
    const fetchMock = vi.fn<typeof fetch>().mockResolvedValue(new Response(JSON.stringify({ items: [] })));
    vi.stubGlobal('fetch', fetchMock);
    try {
      await getNewsItems();
      expect(fetchMock).toHaveBeenCalledWith('/api/news/items', expect.objectContaining({ credentials: 'same-origin' }));
    } finally { vi.unstubAllGlobals(); }
  });
});
