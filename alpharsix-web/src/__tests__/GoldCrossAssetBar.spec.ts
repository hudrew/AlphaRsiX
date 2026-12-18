import { flushPromises, mount } from '@vue/test-utils';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import GoldCrossAssetBar from '@/components/GoldCrossAssetBar.vue';
import { isGoldChartSymbol, parseCrossSnapshot } from '@/api/crossAssets';
import { apiRequest } from '@/api/client';

vi.mock('@/api/client', () => ({ apiRequest: vi.fn() }));
const request = vi.mocked(apiRequest);
const NOW = Date.UTC(2026, 11, 18, 12);
const record = (quotes: unknown[] = [], predictions: unknown[] = [], asOfUtcMs = NOW) =>
  ({ asOfUtcMs, generation: 'snapshot-a', quotes, predictions });
const bond = {
  id: 'US10Y', kind: 'NOMINAL_YIELD', value: 4.276, change: 2.5,
  changeUnit: 'bp', unit: '%', quoteTimeUtcMs: NOW - 500,
  receivedAtUtcMs: NOW - 400, availableAtUtcMs: NOW - 100,
  state: 'LIVE', reference: 'PREVIOUS_SESSION_CLOSE', source: 'broker-feed', contract: 'US10Y-CASH',
  windows: { 5: { state: 'LIVE', change: -0.6 } },
};

describe('cross asset chart panel', () => {
  beforeEach(() => { vi.useFakeTimers(); vi.setSystemTime(NOW); request.mockReset(); });
  afterEach(() => vi.useRealTimers());

  it('only matches recognized broker gold aliases, not unrelated instruments', () => {
    expect(['XAUUSD', 'XAUUSD.s', 'XAUUSD-PRO', 'XAUUSDm'].every(isGoldChartSymbol)).toBe(true);
    expect(['XAU', 'XAUEUR', 'XAGUSD', 'XAUUSDxxx'].some(isGoldChartSymbol)).toBe(false);
  });

  it('separates yield bp from futures price and never paints a missing window as flat', async () => {
    request.mockResolvedValue(record([bond]));
    const w = mount(GoldCrossAssetBar, { global: { stubs: { ElButton: true } } });
    await flushPromises();
    const us = w.get('[data-asset="US10Y"]');
    expect(us.text()).toContain('↑ +2.50 bp');
    expect(us.text()).toContain('4.276%');
    expect(us.find('.quote-move').classes()).toContain('quote-up');
    expect(w.findAll('[data-asset]').length).toBe(5);
    await w.get('select').setValue('5');
    expect(us.text()).toContain('↓ -0.60 bp');
    await w.get('select').setValue('15');
    expect(us.get('.quote-move').text()).toBe('—');
    w.unmount();
    expect(parseCrossSnapshot(record([{ ...bond, kind: 'ZN_FUTURES', changeUnit: 'bp' }])).quotes[0].change).toBeNull();
    expect(parseCrossSnapshot(record([{ ...bond, kind: 'ZN_FUTURES', changeUnit: 'pct', unit: 'points' }])).quotes[0].changeUnit).toBe('%');
  });

  it('renders an authorized empty snapshot or macro cache without implying live quote lineage', async () => {
    request.mockResolvedValueOnce({ asOfUtcMs: null, generation: null, quotes: [], predictions: [
      { horizonMinutes: 5, state: 'INSUFFICIENT_DATA' },
    ] }).mockResolvedValueOnce({ ...record([{ ...bond, kind: 'MACRO_CACHE', state: 'DELAYED',
      quoteTimeUtcMs: null, receivedAtUtcMs: null, availableAtUtcMs: null, change: null, windows: {} }]),
      generation: 'macro-cache-old' });
    const w = mount(GoldCrossAssetBar, { global: { stubs: { ElButton: true } } });
    await flushPromises();
    expect(w.text()).toContain('尚无可信报价源');
    expect(w.text()).not.toContain('无法读取关联行情');
    await vi.advanceTimersByTimeAsync(3000);
    expect(w.get('[data-asset="US10Y"]').text()).toContain('延迟');
    expect(w.get('[data-asset="US10Y"]').text()).toContain('4.276%');
    expect(w.get('[data-asset="US10Y"]').text()).toContain('报价时间未知');
    w.unmount();
  });

  it('shows sanitized ingress reasons separately from market quote status and clears old diagnostics', async () => {
    request.mockResolvedValueOnce({
      ...record([bond]),
      ingress: { state: 'AVAILABLE', publicationAgeMs: 2500, rejectedRows: 1, quotes: [
        { id: 'US10Y', state: 'REJECTED', reason: 'IDENTITY_MISMATCH', quoteAgeMs: 800 },
        { id: 'DXY', state: '/private/provider.csv', reason: '/private/quotes.json', quoteAgeMs: -9 },
      ] },
    }).mockRejectedValueOnce(new Error('timeout'));
    const w = mount(GoldCrossAssetBar, { global: { stubs: { ElButton: true } } });
    await flushPromises();
    const panel = w.get('[aria-label="跨资产采集状态"]');
    expect(panel.text()).toContain('已收到采集发布');
    expect(panel.text()).toContain('2 秒');
    expect(panel.text()).toContain('1 项未通过校验');
    const us10y = w.get('[data-asset="US10Y"]');
    expect(us10y.get('.quote-status').text()).toBe('实时');
    expect(us10y.get('.quote-details').text()).toContain('报价来源或合约不一致');
    expect(w.get('[data-asset="DXY"] .quote-details').text()).toContain('原因未知');
    expect(w.text()).not.toContain('/private/');
    await vi.advanceTimersByTimeAsync(3000);
    expect(panel.text()).toBe('采集：状态未知');
    expect(us10y.get('.quote-details').text()).toContain('暂不可用');
    w.unmount();
  });

  it('demotes old snapshot on failed poll and clears it when unauthorized', async () => {
    request.mockResolvedValueOnce(record([bond])).mockRejectedValueOnce(new Error('timeout'))
      .mockRejectedValueOnce(Object.assign(new Error('forbidden'), { status: 403 }));
    const w = mount(GoldCrossAssetBar, { global: { stubs: { ElButton: true } } });
    await flushPromises();
    expect(w.text()).toContain('实时');
    await vi.advanceTimersByTimeAsync(3000);
    expect(w.get('[data-asset="US10Y"]').text()).toContain('过期');
    expect(w.get('[data-asset="US10Y"] .quote-move').classes()).not.toContain('quote-up');
    expect(w.text()).toContain('仅保留上次快照');
    await vi.advanceTimersByTimeAsync(3000);
    expect(w.text()).not.toContain('4.276%');
    expect(w.text()).toContain('已清除上次快照');
    w.unmount();
  });

  it('aborts a pending request when the user exits and ignores malformed live times', async () => {
    let signal: AbortSignal | undefined;
    request.mockImplementation((_p, _m, _b, _h, current) => {
      signal = current;
      return new Promise(() => {});
    });
    const w = mount(GoldCrossAssetBar, { global: { stubs: { ElButton: true } } });
    expect(signal?.aborted).toBe(false);
    w.unmount();
    expect(signal?.aborted).toBe(true);
    const bad = parseCrossSnapshot(record([{ ...bond, quoteTimeUtcMs: NOW + 500 }])).quotes[0];
    expect(bad.value).toBeNull();
    expect(bad.state).toBe('UNKNOWN');
  });

  it('only shows timestamped shadow direction, not probabilities or a pending directional bias', async () => {
    request.mockResolvedValue(record([], [
      { horizonMinutes: 5, state: 'SHADOW_PENDING', bias: 'BULLISH', probability: 0.99 },
      { horizonMinutes: 15, state: 'SHADOW_READY', bias: 'BEARISH', issuedAtUtcMs: NOW - 1000,
        maturityUtcMs: NOW - 1000 + 15 * 60000, reason: '模拟数据', probability: 0.96 },
      { horizonMinutes: 60, state: 'SHADOW_READY', bias: 'BULLISH', issuedAtUtcMs: NOW + 5000, maturityUtcMs: NOW + 60000 },
    ]));
    const w = mount(GoldCrossAssetBar, { global: { stubs: { ElButton: true } } });
    await flushPromises();
    expect(w.get('[data-horizon="5"]').text()).toContain('未开始');
    expect(w.get('[data-horizon="15"]').text()).toContain('观察偏空');
    expect(w.get('[data-horizon="60"]').text()).toContain('证据不足');
    expect(w.text()).not.toMatch(/96%|99%|观察偏多/);
    w.unmount();
  });
});
