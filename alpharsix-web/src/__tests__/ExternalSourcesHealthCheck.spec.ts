import { flushPromises, mount } from '@vue/test-utils';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { ref } from 'vue';
import { ElMessageBox } from 'element-plus';
import { apiRequest } from '@/api/client';
import ExternalSourcesView from '@/views/ExternalSourcesView.vue';

const refreshSystemStatus = vi.hoisted(() => vi.fn());
vi.mock('vue-router', () => ({ useRouter: () => ({ push: vi.fn() }) }));
vi.mock('@/composables/useUrlTab', () => ({ useUrlTab: () => ({ activeTab: ref('kline') }) }));
vi.mock('@/stores/alpharsixStore', () => ({ useAlpharsixStore: () => ({ refreshSystemStatus }) }));
vi.mock('@/api/client', () => ({ apiRequest: vi.fn(), formatBjt: String }));
vi.mock('element-plus', async importOriginal => ({
  ...await importOriginal<typeof import('element-plus')>(),
  ElMessage: { success: vi.fn(), error: vi.fn(), warning: vi.fn() },
  ElMessageBox: { confirm: vi.fn() },
}));

const api = vi.mocked(apiRequest);
const confirm = vi.mocked(ElMessageBox.confirm);

function render() {
  const view = mount(ExternalSourcesView, { global: { stubs: {
    ElButton: { props: ['loading', 'disabled'],
      template: '<button :disabled="loading || disabled"><slot /></button>' },
    ElCard: { template: '<section><slot /></section>' },
    ElTag: true,
    ElTabs: true,
    ElDialog: true,
  } } });
  return {
    view,
    button: (label: string) => view.findAll('button').find(button => button.text() === label)!,
  };
}

afterEach(() => vi.resetAllMocks());

describe('external source health check', () => {
  it('never grants source-switch permission on the primary check', async () => {
    api.mockResolvedValueOnce({}).mockResolvedValueOnce({ elapsedMs: 12 });
    const { view, button } = render();
    try {
      await flushPromises();
      await button('仅检查，不切源').trigger('click');
      await flushPromises();
      expect(api).toHaveBeenLastCalledWith('/external-sources/health-check', 'POST', { allowAutoSwitch: false });
      expect(confirm).not.toHaveBeenCalled();
      expect(view.get('[role=status]').text()).toContain('未授权自动切源');
    } finally { view.unmount(); }
  });

  it('makes no check request when switch permission is declined', async () => {
    api.mockResolvedValueOnce({});
    confirm.mockRejectedValueOnce('cancel');
    const { view, button } = render();
    try {
      await flushPromises();
      await button('检查并允许切源').trigger('click');
      await flushPromises();
      expect(confirm).toHaveBeenCalledOnce();
      expect(api.mock.calls).toEqual([['/external-sources/overview']]);
      expect(button('仅检查，不切源').attributes('disabled')).toBeUndefined();
    } finally { view.unmount(); }
  });

  it('reports the actual switched domains separately from status refresh', async () => {
    confirm.mockResolvedValueOnce('confirm' as any);
    refreshSystemStatus.mockRejectedValueOnce(new Error('offline'));
    api.mockResolvedValueOnce({}).mockResolvedValueOnce({
      kline: { autoSwitched: true, switchOutcome: { activeSourceName: '备用行情源' } },
      macro: { autoSwitched: false },
      calendar: { autoSwitched: true, activeSourceId: 'secondary-calendar' },
    });
    const { view, button } = render();
    try {
      await flushPromises();
      await button('检查并允许切源').trigger('click');
      await flushPromises();
      expect(api).toHaveBeenLastCalledWith('/external-sources/health-check', 'POST', { allowAutoSwitch: true });
      expect(view.get('[role=status]').text()).toContain('K 线 → 备用行情源、财经日历 → secondary-calendar');
    } finally { view.unmount(); }
  });
});
