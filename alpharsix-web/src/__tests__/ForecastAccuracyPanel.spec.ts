import { beforeEach, describe, expect, it, vi } from 'vitest';
import { flushPromises, mount } from '@vue/test-utils';
import { nextTick } from 'vue';
import ForecastAccuracyPanel from '@/components/ForecastAccuracyPanel.vue';

const { apiRequest } = vi.hoisted(() => ({ apiRequest: vi.fn() }));
vi.mock('@/api/client', () => ({ apiRequest }));

const empty = {
  forecasts: 0, observed: 0, pending: 0, costVerified: 0, costUnverified: 0,
  directionHitRate: null, brierScore: null, levelTouched: 0, levelReversals: 0,
  levelBreakouts: 0, levelInconclusive: 0, reliability: {}
};

describe('forecast accuracy panel', () => {
  beforeEach(() => apiRequest.mockReset());

  it('makes one read-only request and distinguishes an empty ledger', async () => {
    let resolve!: (value: unknown) => void;
    apiRequest.mockReturnValue(new Promise(done => { resolve = done; }));
    const wrapper = mount(ForecastAccuracyPanel);
    await nextTick();
    expect(wrapper.get('[role="status"]').text()).toContain('正在读取');
    resolve({ overall: empty });
    await flushPromises();
    expect(apiRequest).toHaveBeenCalledExactlyOnceWith('/forecast/accuracy');
    expect(wrapper.get('[role="status"]').text()).toContain('暂无预测记录');
    expect(wrapper.text()).not.toContain('%');
  });

  it('does not show rates or calibration if all observations have unverified costs', async () => {
    apiRequest.mockResolvedValue({ overall: { ...empty, forecasts: 3, observed: 2, pending: 1, costUnverified: 2 } });
    const wrapper = mount(ForecastAccuracyPanel);
    await flushPromises();
    expect(wrapper.text()).toContain('2 / 1');
    expect(wrapper.text()).toContain('—（n=0）');
    expect(wrapper.text()).toContain('成本未经验证');
    expect(wrapper.get('[role="status"]').text()).toContain('暂无成本经验证的样本');
    expect(wrapper.text()).not.toContain('%');
  });

  it('uses verified denominators, renders bin samples, and switches groups without extra requests', async () => {
    const overall = {
      ...empty, forecasts: 8, observed: 6, pending: 2, costVerified: 4, costUnverified: 2,
      directionHitRate: .75, brierScore: .25,
      reliability: { BULL: [{ bin: 7, samples: 4, meanProbability: .76, observedFrequency: .75 }] }
    };
    apiRequest.mockResolvedValue({ overall, bySymbol: { XAUUSD: { ...empty, forecasts: 2, pending: 2 } } });
    const wrapper = mount(ForecastAccuracyPanel);
    await flushPromises();
    expect(wrapper.text()).toContain('75.0%（n=4）');
    expect(wrapper.text()).toContain('0.250（n=4）');
    expect(wrapper.get('tbody tr').text()).toMatch(/70%–80%.*4.*76.0%.*75.0%/);
    await wrapper.get('select').setValue('bySymbol');
    expect(wrapper.findAll('select')[1].element.value).toBe('XAUUSD');
    expect(wrapper.get('[role="status"]').text()).toContain('尚无已观测结果');
    expect(wrapper.find('table').exists()).toBe(false);
    expect(apiRequest).toHaveBeenCalledTimes(1);
  });

  it('renders a retryable load failure instead of a zero observation report', async () => {
    apiRequest.mockRejectedValueOnce(new Error('bad gateway')).mockResolvedValueOnce({ overall: empty });
    const wrapper = mount(ForecastAccuracyPanel);
    await flushPromises();
    expect(wrapper.get('[role="alert"]').text()).toContain('暂时无法读取');
    await wrapper.get('button').trigger('click');
    await flushPromises();
    expect(wrapper.find('[role="alert"]').exists()).toBe(false);
    expect(wrapper.get('[role="status"]').text()).toContain('暂无预测记录');
  });
});
