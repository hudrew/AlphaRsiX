import { describe, it, expect, beforeEach } from 'vitest';
import { mount } from '@vue/test-utils';
import { defineComponent } from 'vue';
import { useSplitPane } from '@/composables/useSplitPane';
import Mt5DockWorkspace from '@/components/mt5-terminal/Mt5DockWorkspace.vue';
import Mt5MarketWatchPane from '@/components/mt5-terminal/Mt5MarketWatchPane.vue';
import Mt5ArchiveTreePane from '@/components/mt5-backtest/Mt5ArchiveTreePane.vue';

describe('MT5 Dock Workspace & Panes', () => {
  beforeEach(() => {
    window.localStorage.clear();
  });

  it('clamps, persists, and resets split pane sizes', () => {
    let api!: ReturnType<typeof useSplitPane>;
    const Host = defineComponent({
      setup() {
        api = useSplitPane({
          storageKey: 'test:dock',
          defaultLeftWidth: 280,
          minLeftWidth: 200,
          maxLeftWidth: 400,
          defaultBottomHeight: 300,
          minBottomHeight: 150,
          maxBottomHeight: 500,
        });
        return () => null;
      },
    });
    const wrapper = mount(Host);

    expect(api.leftWidth.value).toBe(280);
    expect(api.bottomHeight.value).toBe(300);

    // Drag left splitter beyond maxLeftWidth (400)
    api.startLeftResize(new MouseEvent('mousedown', { clientX: 100 }));
    window.dispatchEvent(new MouseEvent('mousemove', { clientX: 500 }));
    window.dispatchEvent(new MouseEvent('mouseup'));
    expect(api.leftWidth.value).toBe(400);
    expect(window.localStorage.getItem('test:dock:leftW')).toBe('400');

    // Drag bottom splitter beyond minBottomHeight (150)
    api.startBottomResize(new MouseEvent('mousedown', { clientY: 200 }));
    window.dispatchEvent(new MouseEvent('mousemove', { clientY: 500 }));
    window.dispatchEvent(new MouseEvent('mouseup'));
    expect(api.bottomHeight.value).toBe(150);
    expect(window.localStorage.getItem('test:dock:bottomH')).toBe('150');

    // Reset back to defaults
    api.resetLeftWidth();
    api.resetBottomHeight();
    expect(api.leftWidth.value).toBe(280);
    expect(api.bottomHeight.value).toBe(300);

    // Maximize cancels collapsed state
    api.toggleBottomCollapsed();
    expect(api.bottomCollapsed.value).toBe(true);
    api.toggleBottomMaximized();
    expect(api.bottomCollapsed.value).toBe(false);
    expect(api.bottomMaximized.value).toBe(true);

    wrapper.unmount();
  });

  it('supports Alt+M / Alt+T hotkeys and splitter double-click reset in Mt5DockWorkspace', async () => {
    const wrapper = mount(Mt5DockWorkspace, {
      props: {
        storageKey: 'test:workspace',
        defaultLeftWidth: 290,
        defaultBottomHeight: 260,
      },
      slots: {
        sidebar: '<div class="slot-side">side</div>',
        main: '<div class="slot-main">main</div>',
        bottom: '<div class="slot-bottom">bottom</div>',
      },
    });

    const vm = wrapper.vm as unknown as {
      leftCollapsed: boolean;
      bottomCollapsed: boolean;
    };

    expect(vm.leftCollapsed).toBe(false);
    expect(vm.bottomCollapsed).toBe(false);

    window.dispatchEvent(new KeyboardEvent('keydown', { key: 'm', altKey: true }));
    expect(vm.leftCollapsed).toBe(true);

    window.dispatchEvent(new KeyboardEvent('keydown', { key: 't', altKey: true }));
    expect(vm.bottomCollapsed).toBe(true);

    // Restore both via hotkeys
    window.dispatchEvent(new KeyboardEvent('keydown', { key: 'm', altKey: true }));
    window.dispatchEvent(new KeyboardEvent('keydown', { key: 't', altKey: true }));
    expect(vm.leftCollapsed).toBe(false);
    expect(vm.bottomCollapsed).toBe(false);

    // Double-click splitters should not throw
    await wrapper.find('.dock-splitter-v').trigger('dblclick');
    await wrapper.find('.dock-splitter-h').trigger('dblclick');

    wrapper.unmount();
  });

  it('aggregates symbols and emits toggle filter from Mt5MarketWatchPane', async () => {
    const wrapper = mount(Mt5MarketWatchPane, {
      props: {
        strategies: [
          { symbol: 'XAUUSD', symbolAlpharsixs: { MICRO: { alpharsix: 'HIGH_VOL_TREND' } } },
          { symbol: 'EURUSD', symbolAlpharsixs: {} },
        ],
        symbolExposure: [
          { symbol: 'XAUUSD', netLots: 0.3, floatingPnl: 42.5 },
        ],
        selectedSymbol: 'ALL',
      },
    });

    const rows = wrapper.findAll('.mw-row');
    expect(rows.length).toBe(2);
    expect(rows[0].text()).toContain('XAUUSD');
    expect(rows[0].text()).toContain('+0.30');
    expect(rows[0].text()).toContain('+42.50');

    await rows[0].trigger('click');
    expect(wrapper.emitted('select-symbol')?.[0]).toEqual(['XAUUSD']);

    await wrapper.setProps({ selectedSymbol: 'XAUUSD' });
    await rows[0].trigger('click');
    expect(wrapper.emitted('select-symbol')?.[1]).toEqual(['ALL']);
  });

  it('disables 5th archive comparison checkbox in Mt5ArchiveTreePane', async () => {
    const archives = [1, 2, 3, 4, 5].map((n) => ({
      archiveId: `arch_${n}`,
      name: `Archive ${n}`,
      symbol: 'XAUUSD',
      timeframe: 'H1',
      starred: n === 1,
      metrics: { netProfit: n * 100, profitFactor: 1.5 },
    }));

    const wrapper = mount(Mt5ArchiveTreePane, {
      props: {
        jobs: [],
        selectedJobId: '',
        jobStatusLabels: {},
        archives,
        activeArchiveId: 'arch_1',
        selectedCompareIds: ['arch_1', 'arch_2', 'arch_3', 'arch_4'],
        archiveFilter: { q: '', symbol: 'ALL', archiveMode: 'ALL', status: 'ALL', starredOnly: false },
        symbolChoices: ['XAUUSD'],
      },
      global: {
        stubs: {
          'el-button': true,
          'el-input': true,
          'el-select': true,
          'el-option': true,
          'el-checkbox': true,
        },
      },
    });

    const checkboxes = wrapper.findAll<HTMLInputElement>('input.arch-chk');
    expect(checkboxes.length).toBe(5);
    expect(checkboxes[0].element.checked).toBe(true);
    expect(checkboxes[0].element.disabled).toBe(false);
    expect(checkboxes[4].element.checked).toBe(false);
    expect(checkboxes[4].element.disabled).toBe(true);

    await wrapper.findAll('.arch-item')[1].trigger('click');
    expect(wrapper.emitted('select-archive')?.[0]).toEqual(['arch_2']);
  });
});
