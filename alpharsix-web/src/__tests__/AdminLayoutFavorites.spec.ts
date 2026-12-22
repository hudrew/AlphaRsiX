import { flushPromises, mount } from '@vue/test-utils';
import { createPinia } from 'pinia';
import { createMemoryHistory, createRouter } from 'vue-router';
import ElementPlus from 'element-plus';
import { Expand, Fold, Setting, Star } from '@element-plus/icons-vue';
import { expect, it, vi } from 'vitest';
import AdminLayout from '@/layout/AdminLayout.vue';
import { useFavoriteMenuStore } from '@/stores/favoriteMenuStore';

vi.mock('@/stores/alpharsixStore', () => ({
  useAlpharsixStore: () => ({
    bootstrap: vi.fn(), dispose: vi.fn(), instruments: [], activeLiveAlerts: [], activeSymbols: [],
    allAiAssessments: {}, unreadAlertCount: 4, mt5OpenPositionsCount: 1,
  }),
}));
vi.mock('@/api/client', async importOriginal => ({
  ...await importOriginal<typeof import('@/api/client')>(),
  apiRequest: vi.fn().mockResolvedValue({ configured: true, favoriteMenus: ['/chart', '/alerts?tab=history'] }),
}));

it('opens the favorites dialog without navigating or toggling the favorites section', async () => {
  localStorage.clear();
  const pinia = createPinia();
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [{ path: '/chart', component: { template: '<div>Chart</div>' } }],
  });
  await router.push('/chart');
  const wrapper = mount(AdminLayout, {
    global: { plugins: [pinia, router, ElementPlus], components: { Expand, Fold, Setting, Star },
      stubs: { FavoriteMenuDialog: true, CommandPalette: true } },
  });
  try {
    await flushPromises();
    const favorites = useFavoriteMenuStore(pinia);
    const gear = () => wrapper.find('button[aria-label="配置常用菜单"]');
    const submenu = wrapper.get('.fav-sub-menu');
    const title = submenu.get('.el-sub-menu__title');
    const wasOpen = submenu.classes('is-opened');

    expect(gear().exists()).toBe(true);
    expect(gear().text()).toBe('');
    expect(gear().find('svg').exists()).toBe(true);
    expect(title.find('.el-sub-menu__icon-arrow').exists()).toBe(true);
    expect(title.get('.menu-badge').text()).toBe('4');
    expect(submenu.text()).not.toContain('配置常用菜单');

    await gear().trigger('click');
    expect(favorites.dialogOpen).toBe(true);
    expect(submenu.classes('is-opened')).toBe(wasOpen);
    expect(router.currentRoute.value.fullPath).toBe('/chart');

    await title.trigger('click');
    expect(submenu.classes('is-opened')).toBe(!wasOpen);
    await wrapper.get('button[title="收起侧边栏"]').trigger('click');
    expect(gear().exists()).toBe(false);
    await wrapper.get('button[title="展开侧边栏"]').trigger('click');
    await wrapper.get('input[placeholder="筛选菜单..."]').setValue('图表');
    expect(gear().exists()).toBe(false);
    await wrapper.get('input[placeholder="筛选菜单..."]').setValue('');
    favorites.favoriteKeys = [];
    await flushPromises();
    expect(gear().exists()).toBe(true);
  } finally {
    wrapper.unmount();
  }
}, 15_000); // Full Element Plus mount in a cold, parallel container build.

it('gives the chart workspace the narrow viewport and still lets the user open navigation', async () => {
  localStorage.clear();
  const media = { matches: true, addEventListener: vi.fn(), removeEventListener: vi.fn() };
  vi.stubGlobal('matchMedia', (query: string) => ({ ...media, matches: query === '(max-width: 700px)' }));
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [{ path: '/chart', component: { template: '<div>Chart</div>' } }],
  });
  await router.push('/chart');
  const wrapper = mount(AdminLayout, {
    global: { plugins: [createPinia(), router, ElementPlus], components: { Expand, Fold, Setting, Star },
      stubs: { FavoriteMenuDialog: true, CommandPalette: true } },
  });
  try {
    await flushPromises();
    expect(wrapper.get('.admin-container').classes()).toContain('compact-workspace-shell');
    const aside = wrapper.get('#workspace-navigation');
    expect((aside.element as HTMLElement).style.display).toBe("none");
    await wrapper.get('button[aria-controls="workspace-navigation"]').trigger('click');
    expect((aside.element as HTMLElement).style.display).not.toBe("none");
    expect(router.currentRoute.value.fullPath).toBe('/chart');
  } finally {
    wrapper.unmount();
    vi.unstubAllGlobals();
  }
}, 15_000);

it('renders α-Rsi 自进化 as a 2-level submenu without a redundant middle branch', async () => {
  localStorage.clear();
  const pinia = createPinia();
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [{ path: '/alpha-rsi', component: { template: '<div>AlphaRsi</div>' } }],
  });
  await router.push({ path: '/alpha-rsi', query: { tab: 'arena' } });
  const wrapper = mount(AdminLayout, {
    global: {
      plugins: [pinia, router, ElementPlus],
      components: { Expand, Fold, Setting, Star },
      stubs: { FavoriteMenuDialog: true, CommandPalette: true },
    },
  });
  try {
    await flushPromises();
    const alphaSubmenu = wrapper.findAll('.el-sub-menu').find((node) => node.text().includes('α-Rsi 自进化'));
    expect(alphaSubmenu).toBeDefined();
    expect(alphaSubmenu!.classes()).toContain('is-opened');
    expect(alphaSubmenu!.findAll('.el-sub-menu')).toHaveLength(0);
    expect(alphaSubmenu!.text()).not.toContain('策略自进化');
    expect(alphaSubmenu!.findAll('.el-menu-item').map((n) => n.text())).toEqual([
      '归因实验室',
      '进化竞技场',
      '策略基因库',
      'Harness 配置',
    ]);
    expect(wrapper.findAll('.el-breadcrumb__inner').map((n) => n.text())).toEqual(['α-Rsi 自进化', '进化竞技场']);
  } finally {
    wrapper.unmount();
  }
}, 15_000);
