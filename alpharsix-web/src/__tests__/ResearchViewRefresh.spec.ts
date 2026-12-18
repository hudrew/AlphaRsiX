import { flushPromises, mount } from '@vue/test-utils';
import { expect, it, vi } from 'vitest';
import { ref } from 'vue';
import ResearchView from '@/views/ResearchView.vue';
import { apiRequest } from '@/api/client';

vi.mock('@/api/client', () => ({ apiRequest: vi.fn(), formatUtc: String }));
vi.mock('@/composables/useUrlTab', () => ({ useUrlTab: () => ({ activeTab: ref('tasks') }) }));
vi.mock('@/composables/useCopilotPageContext', () => ({ useCopilotPageContext: vi.fn() }));
vi.mock('@/stores/alpharsixStore', () => ({ useAlpharsixStore: () => ({ selectedChartSymbol: 'XAUUSD' }) }));

it('keeps the previous task list and selection after a confirmed submit, retries only GET, and clears on 403', async () => {
  const api = vi.mocked(apiRequest);
  const previous = { manage: true, tasks: [{ id: 'existing' }], experiments: ['approved'] };
  api.mockResolvedValueOnce(previous).mockResolvedValueOnce({ id: 'new' })
    .mockRejectedValueOnce(new Error('offline')).mockResolvedValueOnce(previous)
    .mockRejectedValueOnce(Object.assign(new Error('forbidden'), { status: 403 }));
  const view = mount(ResearchView, { global: { stubs: {
    AdminPageHeader: { template: '<header><slot name="tags" /><slot name="actions" /></header>' },
    ElCard: { template: '<section><slot /></section>' },
    ElAlert: { props: ['title'], template: '<div role="alert">{{ title }}</div>' },
    ElTable: { props: ['data'], template: '<div>{{ data.map((row) => row.id).join(",") }}</div>' },
    ElTableColumn: true,
    ElSelect: { props: ['modelValue'], emits: ['update:modelValue'],
      template: '<input :value="modelValue" @input="$emit(\'update:modelValue\', $event.target.value)" />' },
    ElButton: { template: '<button><slot /></button>' },
    ElPopconfirm: true, ElOption: true, ElTag: { template: '<span><slot /></span>' }, ElRadioGroup: true, ElRadioButton: true,
  } } });
  const button = (text: string) => view.findAll('button').find(b => b.text() === text)!;
  try {
    await flushPromises();
    await view.get('input').setValue('approved');
    await button('提交实验').trigger('click');
    await flushPromises();
    expect(view.text()).toContain('实验已提交');
    expect(view.text()).toContain('列表未刷新');
    expect(view.text()).toContain('existing');
    expect(view.get('input').element.value).toBe('approved');
    expect(button('提交实验').attributes()).toHaveProperty('disabled');

    await button('刷新').trigger('click');
    await flushPromises();
    expect(view.text()).not.toContain('列表未刷新');
    expect(api.mock.calls.map(([path, method]) => [path, method])).toEqual([
      ['/research', undefined], ['/research/tasks', 'POST'], ['/research', undefined], ['/research', undefined],
    ]);
    await button('刷新').trigger('click');
    await flushPromises();
    expect(view.text()).not.toContain('existing');
    expect(view.text()).toContain('forbidden');
  } finally {
    view.unmount();
    api.mockReset();
  }
});
