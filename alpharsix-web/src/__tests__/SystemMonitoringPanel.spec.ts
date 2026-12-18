import { mount } from '@vue/test-utils';
import { describe, expect, it } from 'vitest';
import SystemMonitoringPanel from '@/components/SystemMonitoringPanel.vue';

const status = {
  marketPipeline: {
    publicationState: 'PUBLISHED', generation: 'abc', publishedAtUtcMs: 1700000000000,
    symbols: [{ symbol: 'XAUUSD', state: 'OFFLINE', sourceId: 'csv' }],
  },
};

describe('system monitoring', () => {
  it('only reports generation agreement on a valid current snapshot and successful dataset read', async () => {
    const view = mount(SystemMonitoringPanel, {
      props: { status, current: true, manifest: { generation: 'abc' }, datasetRefreshFailed: false },
      global: { stubs: {
        ElAlert: true, ElCard: { template: '<section><slot name="header"/><slot/></section>' },
        ElTag: { template: '<span><slot/></span>' }, ElTable: true,
        ElTableColumn: true,
      } },
    });
    expect(view.text()).toContain('已加载同一批次');
    await view.setProps({ manifest: { generation: 'old' } });
    expect(view.text()).toContain('与服务端不是同一批次');
    await view.setProps({ manifest: { generation: 'abc' }, datasetRefreshFailed: true });
    expect(view.text()).toContain('最近一次刷新失败');
    expect(view.text()).not.toContain('已加载同一批次');
    await view.setProps({ current: false, datasetRefreshFailed: false });
    expect(view.text()).toContain('服务端批次未确认');
    expect(view.text()).not.toContain('已加载同一批次');
    view.unmount();
  });
});
