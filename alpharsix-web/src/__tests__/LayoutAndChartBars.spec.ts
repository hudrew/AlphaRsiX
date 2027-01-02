import { describe, expect, it } from 'vitest';
import { mount } from '@vue/test-utils';
import { createPinia } from 'pinia';
import AdminSidebar from '@/components/layout/AdminSidebar.vue';
import AdminTopHeader from '@/components/layout/AdminTopHeader.vue';
import ChartTickerBar from '@/components/chart/ChartTickerBar.vue';
import ChartTimeframeBar from '@/components/chart/ChartTimeframeBar.vue';
import type { MenuBadgeKey, MenuDomain, MenuLeaf } from '@/config/adminMenu';
import type { ChartBarItem } from '@/components/chart/chartTypes';
import type { OverlayKey } from '@/config/chartIndicators';

function makeGlobalMountOptions() {
  const pinia = createPinia();
  return {
    plugins: [pinia],
    stubs: {
      AdminDataSourcePopover: { template: '<div data-test="ds-popover-stub" />' },
      ElTooltip: { template: '<div><slot /></div>' },
      ElDropdown: { template: '<div><slot /><slot name="dropdown" /></div>' },
      ElDropdownMenu: { template: '<div><slot /></div>' },
      ElDropdownItem: { template: '<div><slot /></div>' }
    }
  };
}

const sampleLeaf: MenuLeaf = {
  key: '/alerts?tab=history',
  label: '历史提醒',
  path: '/alerts',
  tab: 'history',
  icon: 'Bell',
  badgeKey: 'unreadAlerts',
  badgeTone: 'danger'
};

const sampleTree: MenuDomain[] = [
  {
    key: 'domain-overview',
    label: '工作台总览',
    icon: 'Odometer',
    leaf: {
      key: '/dashboard',
      label: '工作台总览',
      path: '/dashboard',
      icon: 'Odometer',
      pinned: true
    }
  },
  {
    key: 'domain-alpha-rsi',
    label: 'α-Rsi 自进化',
    icon: 'MagicStick',
    leaf: {
      key: '/alpha-rsi',
      label: 'α-Rsi 自进化',
      path: '/alpha-rsi',
      icon: 'MagicStick',
      badgeKey: 'rsiRunning',
      badgeTone: 'primary',
      extraBadgeKeys: [{ key: 'rsiPendingApprove', tone: 'danger' }]
    }
  },
  {
    key: 'domain-monitor',
    label: '监控预警',
    icon: 'Monitor',
    children: [sampleLeaf]
  }
];

const sampleBadges: Record<MenuBadgeKey, number> = {
  unreadAlerts: 120,
  runningTasks: 2,
  mt5BtRunning: 0,
  imminentGold: 1,
  mt5Positions: 3,
  rsiRunning: 2,
  rsiPendingApprove: 1
};

describe('AdminSidebar', () => {
  it('renders navigation tree, capped badges, extraBadgeKeys danger precedence, favorite gear and emits actions', async () => {
    const wrapper = mount(AdminSidebar, {
      global: makeGlobalMountOptions(),
      props: {
        collapsed: false,
        activeMenuKey: '/dashboard',
        openMenuKeys: ['domain-favorites', 'domain-monitor'],
        menuTree: sampleTree,
        favoriteLeaves: [sampleLeaf],
        badges: sampleBadges,
        apiOnline: true,
        javaVersion: '21',
        utcClock: '2026-06-01 12:00:00 UTC'
      }
    });

    expect(wrapper.find('#workspace-navigation').exists()).toBe(true);
    expect(wrapper.text()).toContain('AlphaRsiX');
    expect(wrapper.text()).toContain('API 在线 · Java 21');
    expect(wrapper.text()).toContain('2026-06-01 12:00:00 UTC');
    expect(wrapper.text()).toContain('99+');
    expect(wrapper.find('input[placeholder="筛选菜单..."]').exists()).toBe(false);

    const alphaItem = wrapper.findAll('.el-menu-item').find((n) => n.text().includes('α-Rsi 自进化'));
    expect(alphaItem).toBeDefined();
    expect(alphaItem!.get('.menu-badge').text()).toBe('3');
    expect(alphaItem!.get('.menu-badge').classes()).toContain('danger');

    const favGear = wrapper.find('button[aria-label="配置常用菜单"]');
    expect(favGear.exists()).toBe(true);
    await favGear.trigger('click');
    expect(wrapper.emitted('open-favorites')).toHaveLength(1);

    await wrapper.find('.aside-brand').trigger('click');
    expect(wrapper.emitted('go-home')).toHaveLength(1);
  });

  it('hides favorite gear and clock when collapsed', () => {
    const wrapper = mount(AdminSidebar, {
      global: makeGlobalMountOptions(),
      props: {
        collapsed: true,
        activeMenuKey: '/dashboard',
        openMenuKeys: [],
        menuTree: sampleTree,
        favoriteLeaves: [],
        badges: sampleBadges,
        apiOnline: false,
        javaVersion: '21',
        utcClock: '2026-06-01 12:00:00 UTC'
      }
    });

    expect(wrapper.find('button[aria-label="配置常用菜单"]').exists()).toBe(false);
    expect(wrapper.find('.aside-clock').exists()).toBe(false);
  });
});

describe('AdminTopHeader', () => {
  it('renders breadcrumbs, MT5 pill, alert badge and emits header events', async () => {
    const wrapper = mount(AdminTopHeader, {
      global: makeGlobalMountOptions(),
      props: {
        collapsed: false,
        breadcrumbs: ['策略监控', '多周期 K 线'],
        hasMt5ActiveAccount: true,
        mt5Online: true,
        mt5OpenPositionsCount: 2,
        mt5FloatingPnl: 128.45,
        isDark: true,
        unreadAlertCount: 105,
        totalAiCount: 14
      }
    });

    expect(wrapper.text()).toContain('策略监控');
    expect(wrapper.text()).toContain('多周期 K 线');
    expect(wrapper.text()).toContain('2单');
    expect(wrapper.text()).toContain('+128.45');
    expect(wrapper.text()).toContain('99+');
    expect(wrapper.text()).toContain('14');

    const collapseBtn = wrapper.find('button[aria-controls="workspace-navigation"]');
    expect(collapseBtn.attributes('aria-expanded')).toBe('true');
    await collapseBtn.trigger('click');
    expect(wrapper.emitted('toggle-collapse')).toHaveLength(1);

    await wrapper.find('.cmd-trigger-btn').trigger('click');
    expect(wrapper.emitted('open-command')).toHaveLength(1);

    await wrapper.find('.mt5-mini-pill').trigger('click');
    expect(wrapper.emitted('open-mt5')).toHaveLength(1);

    await wrapper.find('button[aria-label="切换至霜白浅色模式"]').trigger('click');
    expect(wrapper.emitted('toggle-theme')).toHaveLength(1);

    await wrapper.find('button[aria-label="实时提醒收件箱"]').trigger('click');
    expect(wrapper.emitted('open-alerts')).toHaveLength(1);

    await wrapper.find('.ai-pill-btn').trigger('click');
    expect(wrapper.emitted('open-ai')).toHaveLength(1);
  });
});

describe('ChartTickerBar', () => {
  const sampleBar: ChartBarItem = {
    t: 1717200000000,
    ct: 1717200060000,
    o: 2340.1,
    h: 2345.5,
    l: 2338.2,
    c: 2344.25,
    rsi: 62.4,
    alpharsix: 'TREND',
    dir: 'BULLISH'
  };

  it('displays formatted KPIs and emits action toolbar events', async () => {
    const wrapper = mount(ChartTickerBar, {
      global: makeGlobalMountOptions(),
      props: {
        symbol: 'XAUUSD',
        activeSymbols: ['XAUUSD', 'EURUSD'],
        latestBar: sampleBar,
        pinnedBar: null,
        priceChangePct: 0.85,
        priceChangeClass: 'up',
        loadedRange: '06-01 08:00 → 16:00 BJT',
        sessionHigh: 2350.0,
        sessionLow: 2320.5,
        vpPocPrice: 2336.4,
        overallAlignmentScore: 55,
        priceDecimals: 2,
        accentGold: '#f59e0b',
        rsiColor: '#3b82f6',
        alignColor: '#22c55e',
        isGoldChart: true,
        isFullscreen: false,
        showCrossAssets: false,
        showMacroBar: false,
        apiOnline: true,
        notesCount: 3,
        pickingAlertPrice: false,
        chartBatchCurrent: true,
        diagnosing: false,
        chartCanvasDark: true
      }
    });

    expect(wrapper.text()).toContain('2344.25');
    expect(wrapper.text()).toContain('+0.85%');
    expect(wrapper.text()).toContain('2350.00');
    expect(wrapper.text()).toContain('2336.40');
    expect(wrapper.text()).toContain('62.4');
    expect(wrapper.text()).toContain('+55');
    expect(wrapper.text()).toContain('复盘标注 (3)');

    const goldBtn = wrapper.find('button[title="展开或折叠黄金关联行情"]');
    await goldBtn.trigger('click');
    expect(wrapper.emitted('toggle-cross-assets')).toHaveLength(1);

    const exportBtn = wrapper.find('button[title="导出当前 K 线复盘高清 PNG 图"]');
    await exportBtn.trigger('click');
    expect(wrapper.emitted('export-png')).toHaveLength(1);

    const aiBtn = wrapper.find('.apple-ai-btn');
    await aiBtn.trigger('click');
    expect(wrapper.emitted('run-diagnose')).toHaveLength(1);
  });
});

describe('ChartTimeframeBar', () => {
  const defaultOverlays: Record<OverlayKey, boolean> = {
    ema: true,
    boll: false,
    vwap: false,
    vpvr: true,
    keyLevels: true,
    bombs: false,
    bands: true,
    signals: false,
    ribbon: false,
    calendar: false
  };

  it('renders unified fx indicator trigger, active removable chips, presets, reset and defaults events', async () => {
    const wrapper = mount(ChartTimeframeBar, {
      global: makeGlobalMountOptions(),
      props: {
        selectedTf: 'H1',
        selectedSlice: 'ALL',
        microSlices: ['ALL', 'S1'],
        visibleOverlays: defaultOverlays,
        cleanChart: false,
        subMode: 'VOL',
        defaultsConfigured: true
      }
    });

    const tfButtons = wrapper.findAll('.tf-tab');
    expect(tfButtons.length).toBeGreaterThanOrEqual(7);
    await tfButtons[0].trigger('click');
    expect(wrapper.emitted('select-tf')).toBeTruthy();

    const fxBtn = wrapper.find('.fx-btn');
    expect(fxBtn.text()).toContain('指标 (5)');
    await fxBtn.trigger('click');
    expect(wrapper.emitted('open-picker')).toHaveLength(1);

    const overlayChips = wrapper.findAll('.active-chip:not(.sub)');
    expect(overlayChips).toHaveLength(4);
    await overlayChips[0].trigger('click');
    expect(wrapper.emitted('toggle-overlay')).toHaveLength(1);

    const subChip = wrapper.find('.active-chip.sub');
    expect(subChip.text()).toContain('VOL');
    await subChip.trigger('click');
    expect(wrapper.emitted('select-sub-mode')?.[0]).toEqual(['NONE']);

    await wrapper.find('.range-btn.reset').trigger('click');
    expect(wrapper.emitted('reset-view')).toHaveLength(1);

    await wrapper.find('.defaults-btn').trigger('click');
    expect(wrapper.emitted('open-defaults')).toHaveLength(1);
  });

  it('hides active indicator chips when cleanChart is active', () => {
    const wrapper = mount(ChartTimeframeBar, {
      global: makeGlobalMountOptions(),
      props: {
        selectedTf: 'MICRO',
        selectedSlice: 'ALL',
        microSlices: ['ALL', '2026-06-01'],
        visibleOverlays: defaultOverlays,
        cleanChart: true,
        subMode: 'MACD',
        defaultsConfigured: false
      }
    });

    expect(wrapper.findAll('.active-chip')).toHaveLength(0);
    expect(wrapper.find('.fx-btn').exists()).toBe(true);
  });
});
