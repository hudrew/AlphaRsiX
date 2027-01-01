import { flushPromises, mount } from '@vue/test-utils';
import { createPinia } from 'pinia';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import WhatIf from './Mt5WhatIfSimulatorPanel.vue';
import Portfolio from './Mt5PortfolioCorrelationPanel.vue';
import { apiRequest } from '@/api/client';

vi.mock('@/api/client', () => ({apiRequest: vi.fn()}));
vi.mock('@/composables/useECharts', () => ({useECharts: () => ({render: vi.fn(), dispose: vi.fn()})}));
beforeEach(() => vi.resetAllMocks());

describe('offline MT5 diagnostics panels', () => {
  it('submits only the scenario filter for an encoded job and renders missing metrics', async () => {
    const metric = {tradeCount: 2,netProfitUsd: 10,maxDrawdownUsd: 5,curve:[]};
    vi.mocked(apiRequest).mockResolvedValue({disposition:'HUMAN_REVIEW_ONLY',baseline:metric,
      scenario:{...metric, tradeCount:1},excludedTradeCount:1});
    const w=mount(WhatIf,{props:{jobs:[{jobId:'job / 1'}]},global:{plugins:[createPinia()]}});
    expect(w.get('button').attributes('disabled')).toBeDefined();
    await w.get('select').setValue('job / 1');
    await w.findAll('select')[2].setValue(['1','3']);
    await w.get('input[type=text], input:not([type])').setValue('low_vol_range');
    await w.get('form').trigger('submit');
    await flushPromises();
    expect(apiRequest).toHaveBeenCalledWith('/mt5/backtest/jobs/job%20%2F%201/what-if','POST',{
      excludeSessions:[],excludeWeekdays:[1,3],excludeRegimes:['LOW_VOL_RANGE'],
      extraSlippageUsdPerLot:undefined,dailyStopLossUsd:undefined});
    expect(w.text()).toContain('跳过 1 笔');
    expect(w.text()).toContain('不可用');
  });

  it('reports backend errors without reporting zero as a result', async () => {
    vi.mocked(apiRequest).mockRejectedValue(new Error('缺少归档成交记录'));
    const w=mount(WhatIf,{props:{jobs:[{jobId:'x'}]},global:{plugins:[createPinia()]}});
    await w.get('select').setValue('x');
    await w.get('form').trigger('submit');
    await flushPromises();
    expect(w.get('[role=alert]').text()).toContain('缺少归档');
    expect(w.find('table').exists()).toBe(false);
  });

  it('does not submit portfolio risk recommendations or coerce unavailable correlations', async () => {
    vi.mocked(apiRequest).mockResolvedValue({archiveIds:['a','b'],correlationMatrix:[[1,null],[null,1]],
      alignedDays:5, netProfitUsd:90,maxDrawdownUsd:23,weights:{a:.5,b:.5},
      riskMultipliers:{a:.7,b:1},marginalDrawdownUsd:{}});
    const writeText=vi.fn().mockResolvedValue(undefined);
    const spy=vi.spyOn(navigator,'clipboard','get').mockReturnValue({writeText} as unknown as Clipboard);
    try {
      const w=mount(Portfolio,{props:{archives:[{archiveId:'a'},{archiveId:'b'}]},global:{plugins:[createPinia()]}});
      await w.get('select').setValue(['a','b']);
      await w.get('form').trigger('submit');
      await flushPromises();
      expect(apiRequest).toHaveBeenCalledWith('/mt5/backtest/portfolio-analysis','POST',{archiveIds:['a','b']});
      expect(w.text()).toContain('空白表示不可用');
      await w.get('button[type=button]').trigger('click');
      await flushPromises();
      expect(writeText).toHaveBeenCalledWith(expect.stringContaining('"a": 0.7000'));
      expect(apiRequest).toHaveBeenCalledTimes(1);
    } finally { spy.mockRestore(); }
  });
});

describe('scenario archive normalization', () => {
  it('warns for a linked legacy report and lists concrete prerequisites without changing the job', async () => {
    const w = mount(WhatIf, {props:{
      jobs:[{jobId:'legacy-job',archiveId:'old'},{jobId:'new-job',archiveId:'new'}],
      archives:[{archiveId:'old',formatDetected:'MT5_HTML'},{archiveId:'new',formatDetected:'MQL5_JSON'}]
    }, global:{plugins:[createPinia()]}});
    expect(w.text()).toContain('旧格式，需规范化');
    expect(w.text()).toContain('JSON，待校验');
    expect(w.get('details').attributes('open')).toBeUndefined();
    await w.get('select').setValue('legacy-job');
    expect(w.get('details').attributes('open')).toBeDefined();
    for (const field of ['currency: USD','openTimeUtcMs','closeTimeUtcMs','UTC 起止','periodRange','逐笔净收益']) {
      expect(w.get('details').text()).toContain(field);
    }
    expect(apiRequest).not.toHaveBeenCalled();
    await w.get('select').setValue('new-job');
    expect(w.get('details').attributes('open')).toBeUndefined();
  });

  it('expands normalization requirements on authoritative rejection but not generic request errors', async () => {
    const w = mount(Portfolio,{props:{archives:[
      {archiveId:'a',formatDetected:'MQL5_JSON'},{archiveId:'b'}
    ]}, global:{plugins:[createPinia()]}});
    await w.get('select').setValue(['a','b']);
    vi.mocked(apiRequest).mockRejectedValueOnce(new Error('HTTP 503'));
    await w.get('form').trigger('submit');
    await flushPromises();
    expect(w.get('[role=alert]').text()).toContain('HTTP 503');
    expect(w.get('details').attributes('open')).toBeUndefined();

    vi.mocked(apiRequest).mockRejectedValueOnce(new Error('逐笔净收益与报告汇总不一致（Trace ID 123）'));
    await w.get('form').trigger('submit');
    await flushPromises();
    expect(w.get('[role=alert]').text()).toContain('Trace ID 123');
    expect(w.get('details').attributes('open')).toBeDefined();
    expect(w.get('.legacy-note').text()).toContain('未通过分析校验');
    expect(w.find('table').exists()).toBe(false);
    expect(apiRequest).toHaveBeenCalledTimes(2);
  });
});
