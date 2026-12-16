// @vitest-environment happy-dom
import { flushPromises, mount } from '@vue/test-utils';
import { defineComponent } from 'vue';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import Panel from '@/components/ResearchFactorTrainPanel.vue';
import { apiRequest } from '@/api/client';

vi.mock('@/api/client', () => ({ apiRequest: vi.fn(), formatUtc: (value: unknown) => String(value) }));

const select = defineComponent({
  props: ['modelValue'], emits: ['update:modelValue'],
  template: '<select :value="modelValue" @change="$emit(\'update:modelValue\', $event.target.value)"><slot /></select>'
});
const option = defineComponent({
  props: ['label', 'value'], template: '<option :value="value">{{ label }}</option>'
});
const stubs = {
  ElCard: { template: '<div><slot name="header" /><slot /></div>' },
  ElSelect: select, ElOption: option,
  ElAlert: { props: ['title'], template: '<p>{{ title }}</p>' },
  ElButton: { template: '<button><slot /></button>' },
  ElTable: true, ElTableColumn: true, ElPopconfirm: true
};
const training = {
  queueEnabled: true,
  registrations: [{ experiment: 'registered-plan', dataset: 'training-set', symbols: ['XAUUSD'], startMs: 1, endMs: 2 }],
  tasks: []
};
describe('research TRAIN UI', () => {
  beforeEach(() => vi.clearAllMocks());
  it('sends only the selected builtin and frozen experiment and displays the returned training summary', async () => {
    const api = vi.mocked(apiRequest);
    api.mockResolvedValueOnce(training).mockResolvedValueOnce({ ready: true, reason: 'READY' })
      .mockResolvedValueOnce({ id: 'task-1', factor: 'rev_01' })
      .mockResolvedValueOnce({ ...training, tasks: [{ id: 'task-1', state: 'SUCCEEDED',
        summary: { classification: 'TRAIN', samples: 23, results: { XAUUSD: { rankIC: 0.2 } } } }] });
    const wrapper = mount(Panel, { global: { stubs } });
    try {
      await flushPromises();
      await wrapper.get('select[aria-label="内置因子"]').setValue('rev_01');
      await wrapper.get('select[aria-label="已登记训练实验"]').setValue('registered-plan');
      await flushPromises();
      await wrapper.findAll('button').find((b) => b.text() === '提交计算')!.trigger('click');
      await flushPromises();
      expect(api).toHaveBeenNthCalledWith(2, '/research/factor-train/registered-plan/readiness');
      expect(api).toHaveBeenNthCalledWith(3, '/research/factor-train', 'POST', { factor: 'rev_01', experiment: 'registered-plan' });
      expect(wrapper.text()).toContain('REV-01 · VWAP 偏离 · TRAIN');
      expect(wrapper.text()).toContain('候选事件 23');
    } finally { wrapper.unmount(); }
  });
  it('blocks submission if the registered input is not mounted', async () => {
    const api = vi.mocked(apiRequest);
    api.mockResolvedValueOnce(training).mockResolvedValueOnce({ ready: false, reason: 'BUNDLE_NOT_MOUNTED' });
    const wrapper = mount(Panel, { global: { stubs } });
    try {
      await flushPromises();
      await wrapper.get('select[aria-label="已登记训练实验"]').setValue('registered-plan');
      await flushPromises();
      expect(wrapper.text()).toContain('没有找到与登记一致的数据目录');
      expect(wrapper.findAll('button').find((b) => b.text() === '提交计算')!.attributes()).toHaveProperty('disabled');
      expect(api).toHaveBeenCalledTimes(2);
    } finally { wrapper.unmount(); }
  });
  it('shows a safe failure reason and sends the expected attempt only after confirmation', async () => {
    const api = vi.mocked(apiRequest);
    const failed = { ...training, tasks: [{ id: 'task-1', state: 'FAILED', epoch: 3, canRetry: true,
      failureReason: 'ARTIFACT_INVALID', dataset: 'fixture-dataset', experiment: 'registered-plan',
      createdAt: '2026-12-16T00:00:00Z', retryHistory: [] }] };
    api.mockResolvedValueOnce(failed).mockResolvedValueOnce({ id: 'task-1', retryNumber: 1 })
      .mockResolvedValueOnce({ ...training, tasks: [{ ...failed.tasks[0], state: 'QUEUED', canRetry: false,
        retryHistory: [{ seq: 1, priorEpoch: 3, reason: 'ARTIFACT_INVALID', requestedAt: '2026-12-16T00:00:01Z' }] }] });
    const wrapper = mount(Panel, { global: { stubs: {
      ...stubs,
      ElTable: { template: '<div><slot /></div>' },
      ElTableColumn: { template: '<span><slot :row="{id: \'task-1\', dataset: \'fixture-dataset\', experiment: \'registered-plan\'}" /></span>' },
      ElPopconfirm: { emits: ['confirm'], template: '<div><slot name="reference" /><button @click="$emit(\'confirm\')">确认复跑</button></div>' }
    } } });
    try {
      await flushPromises();
      await wrapper.findAll('button').find((b) => b.text() === '查看结果')!.trigger('click');
      expect(wrapper.text()).toContain('结果文件缺失、完整性或摘要核验失败');
      expect(api).toHaveBeenCalledTimes(1);
      await wrapper.findAll('button').find((b) => b.text() === '确认复跑')!.trigger('click');
      await flushPromises();
      expect(api).toHaveBeenNthCalledWith(2, '/research/factor-train/tasks/task-1/retry', 'POST', { epoch: 3 });
      expect(wrapper.text()).toContain('保留第 3 次尝试的失败记录');
    } finally { wrapper.unmount(); }
  });

  it('keeps the frozen experiment and readiness unchanged when switching the preparation route', async () => {
    const api = vi.mocked(apiRequest);
    api.mockResolvedValueOnce(training).mockResolvedValueOnce({ ready: true, reason: 'READY' });
    const wrapper = mount(Panel, { global: { stubs } });
    try {
      await flushPromises();
      const selected = wrapper.get('select[aria-label="已登记训练实验"]');
      await selected.setValue('registered-plan');
      await flushPromises();
      await wrapper.get('input[value="B"]').setValue(true);
      await wrapper.get('input[value="A"]').setValue(true);
      expect((selected.element as HTMLSelectElement).value).toBe('registered-plan');
      expect(wrapper.text()).toContain('数据包已通过完整性检查，可以提交训练');
      expect(api).toHaveBeenCalledTimes(2);
      expect(api).toHaveBeenNthCalledWith(2, '/research/factor-train/registered-plan/readiness');
    } finally { wrapper.unmount(); }
  });

  it('shows the disabled state without exposing a submission action', async () => {
    vi.mocked(apiRequest).mockResolvedValueOnce({ disabled: true });
    const wrapper = mount(Panel, { global: { stubs } });
    try {
      await flushPromises();
      expect(wrapper.text()).toContain('受管研究库未启用');
      expect(wrapper.text()).not.toContain('提交计算');
      expect(wrapper.text()).toContain('路线 A');
    } finally { wrapper.unmount(); }
  });
});
