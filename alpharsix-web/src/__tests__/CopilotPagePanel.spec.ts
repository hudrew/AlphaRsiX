import { mount, flushPromises } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import Panel from '@/components/CopilotPagePanel.vue';
import { useCopilotContextStore } from '@/stores/copilotContextStore';
import { apiRequest } from '@/api/client';

vi.mock('@/api/client', () => ({apiRequest:vi.fn()}));
beforeEach(() => vi.resetAllMocks());

describe('current page AI scope', () => {
  it('sends only the allowlisted reference and displays human-review guidance', async () => {
    const pinia=createPinia();setActivePinia(pinia);
    const store=useCopilotContextStore();
    const owner=Symbol();
    const raw={page:'mt5-backtest' as const,symbol:'XAUUSD',timeframe:'M5',
      jobId:'j_999', rawPath:'/raw/do-not-send'};
    store.publish(owner,raw);
    const panel=mount(Panel,{props:{routeName:'mt5-backtest'},global:{plugins:[pinia]}});
    vi.mocked(apiRequest).mockResolvedValue({disposition:'HUMAN_REVIEW_ONLY',status:'EVIDENCE_ONLY',hints:['多看价格上下文']});
    await panel.get('button').trigger('click');
    await flushPromises();
    expect(apiRequest).toHaveBeenCalledWith('/ai/diagnose','POST',{
      symbol:'XAUUSD',timeframe:'M5',pageContext:{page:'mt5-backtest',intent:'DIAGNOSE_DRAWDOWN',jobId:'j_999'}});
    expect(panel.text()).toContain('完整分析暂不可用');
    expect(panel.text()).toContain('多看价格上下文');
  });

  it('ignores results for old pages or drawer sessions and does not leak stale context', async () => {
    const pinia=createPinia();setActivePinia(pinia);
    const store=useCopilotContextStore();
    const first=Symbol(), second=Symbol();
    store.publish(first,{page:'chart',symbol:'XAUUSD',timeframe:'M5'});
    const panel=mount(Panel,{props:{routeName:'chart'},global:{plugins:[pinia]}});
    let settle!: (value: unknown) => void;
    vi.mocked(apiRequest).mockImplementation(() => new Promise(resolve => {settle=resolve;}));
    await panel.get('button').trigger('click');
    await panel.setProps({routeName:'matrix'});
    expect(panel.find('button').exists()).toBe(false);
    store.publish(second,{page:'matrix',symbol:'EURUSD',timeframe:'H1'});
    store.clear(first);
    settle({disposition:'HUMAN_REVIEW_ONLY',status:'READY',hints:['STALE-REPLY']});
    await flushPromises();
    expect(panel.text()).toContain('EURUSD');
    expect(panel.text()).not.toContain('STALE-REPLY');
    await panel.setProps({active:false});
    expect(panel.find('button').exists()).toBe(false);
  });
});
