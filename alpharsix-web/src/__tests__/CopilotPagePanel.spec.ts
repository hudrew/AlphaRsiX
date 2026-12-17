import { mount, flushPromises } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import Panel from '@/components/CopilotPagePanel.vue';
import { useCopilotContextStore, approvedTrainId } from '@/stores/copilotContextStore';
import { apiRequest } from '@/api/client';

vi.mock('@/api/client', () => ({apiRequest:vi.fn()}));
beforeEach(() => vi.resetAllMocks());

describe('current page AI scope', () => {
  it('only selects completed approved development TRAIN IDs', () => {
    const t={id:'84e69e5e-21fa-4ca1-852f-5aee9f8b11b9',queue_code:'DEV',state:'COMPLETED',summary:{classification:'TRAIN'}};
    expect(approvedTrainId(t)).toBe('84e69e5e-21fa-4ca1-852f-5aee9f8b11b9');
    for (const bad of [{...t,queue_code:'BLIND'},{...t,summary:{classification:'HOLDOUT'}},
      {...t,state:'RUNNING'},{...t,summary:{classification:'SYNTHETIC'}},{...t,id:'../../raw'}]) {
      expect(approvedTrainId(bad)).toBeUndefined();
    }
  });

  it('sends only the allowlisted reference and displays human-review guidance', async () => {
    const pinia=createPinia();setActivePinia(pinia);
    const store=useCopilotContextStore();
    const owner=Symbol();
    const raw={page:'research' as const,symbol:'XAUUSD',timeframe:'M5',trialId:'84e69e5e-21fa-4ca1-852f-5aee9f8b11b9',
      jobId:'j_999', rawPath:'/raw/do-not-send'};
    store.publish(owner,raw);
    const panel=mount(Panel,{props:{routeName:'research'},global:{plugins:[pinia]}});
    vi.mocked(apiRequest).mockResolvedValue({disposition:'HUMAN_REVIEW_ONLY',status:'EVIDENCE_ONLY',hints:['多看价格上下文']});
    await panel.get('button').trigger('click');
    await flushPromises();
    expect(apiRequest).toHaveBeenCalledWith('/ai/diagnose','POST',{
      symbol:'XAUUSD',timeframe:'M5',pageContext:{page:'research',intent:'SUGGEST_FACTORS',trialId:'84e69e5e-21fa-4ca1-852f-5aee9f8b11b9'}});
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
