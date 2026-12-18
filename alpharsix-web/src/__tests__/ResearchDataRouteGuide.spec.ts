// @vitest-environment happy-dom
import { flushPromises, mount } from '@vue/test-utils';
import { afterEach, describe, expect, it, vi } from 'vitest';
import Guide from '@/components/ResearchDataRouteGuide.vue';

const stubs = { ElButton: { template: '<button type="button"><slot /></button>' } };
const button = (wrapper: ReturnType<typeof mount>, label: string) =>
  wrapper.findAll('button').find((node) => node.text() === label)!;

describe('offline TRAIN route guide', () => {
  afterEach(() => vi.unstubAllGlobals());

  it('shows all sources and retains the per-route selection when switching', async () => {
    const wrapper = mount(Guide, { global: { stubs } });
    try {
      expect(wrapper.get('select').findAll('option').map((node) => node.text()))
        .toEqual(['Dukascopy', 'Exness', '通用 UTC CSV']);
      await wrapper.get('select').setValue('exness');
      expect(wrapper.text()).toContain('--route external_exness');
      await wrapper.get('input[value="B"]').setValue(true);
      expect(wrapper.get('select').findAll('option').map((node) => node.text()))
        .toEqual(['Python 独立终端', 'MQL5 只读脚本']);
      expect(wrapper.text()).toContain('先试 5 分钟');
      expect(wrapper.text()).toContain('--route mt5_throttled_python');
      expect(wrapper.text()).toContain('--clock "$BROKER_CLOCK"');
      expect(wrapper.text()).toContain('-Clock $BrokerClock');
      expect(wrapper.text()).toContain('uv run --project alpharsix-research --frozen python');
      await wrapper.get('select').setValue('mt5_mql5_readonly');
      expect(wrapper.text()).toContain('research_cli.py export-mt5-train bounds');
      expect(wrapper.text()).toContain('--clock "$BROKER_CLOCK"');
      await wrapper.get('input[value="A"]').setValue(true);
      expect(wrapper.get('select').element.value).toBe('exness');
      expect(wrapper.text()).toContain('--route external_exness');
    } finally { wrapper.unmount(); }
  });

  it('only copies the current route command, with no upload or network call', async () => {
    const copy = vi.fn().mockResolvedValue(undefined);
    const fetch = vi.fn();
    vi.stubGlobal('navigator', { clipboard: { writeText: copy } });
    vi.stubGlobal('fetch', fetch);
    const wrapper = mount(Guide, { global: { stubs } });
    try {
      await wrapper.get('input[value="B"]').setValue(true);
      await button(wrapper, '复制小样本导出命令').trigger('click');
      await button(wrapper, '复制分区命令').trigger('click');
      await flushPromises();
      expect(copy).toHaveBeenCalledTimes(2);
      expect(copy.mock.calls[0][0]).toContain('run_low_priority.ps1');
      expect(copy.mock.calls[0][0]).not.toContain('-LaunchTerminal');
      expect(copy.mock.calls[0][0]).toContain('-Clock ');
      expect(copy.mock.calls[1][0]).toContain('--route mt5_throttled_python');
      expect(copy.mock.calls[1][0]).toContain('--license "$LICENSE_REFERENCE"');
      expect(fetch).not.toHaveBeenCalled();
      expect(wrapper.find('input[type="file"]').exists()).toBe(false);
      expect(wrapper.get('[role="status"]').text()).toContain('已复制');
    } finally { wrapper.unmount(); }
  });

  it('leaves the text available when clipboard permission is denied', async () => {
    vi.stubGlobal('navigator', { clipboard: { writeText: vi.fn().mockRejectedValue(new Error('Not allowed')) } });
    const wrapper = mount(Guide, { global: { stubs } });
    try {
      await button(wrapper, '复制归档命令').trigger('click');
      await flushPromises();
      expect(wrapper.get('[role="status"]').text()).toContain('手动复制');
      expect(wrapper.get('pre').text()).toContain('research_cli.py fetch-ticks --route dukascopy');
    } finally { wrapper.unmount(); }
  });
});
