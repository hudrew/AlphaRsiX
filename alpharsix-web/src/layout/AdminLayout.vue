<template>
  <el-container class="admin-container" :class="{ 'compact-workspace-shell': compactWorkspace }">
    <!-- 3-LEVEL COLLAPSIBLE ENTERPRISE ADMIN SIDEBAR -->
    <el-aside v-show="!compactWorkspace || !collapsed" id="workspace-navigation" :width="collapsed ? '64px' : '252px'" class="admin-aside">
      <div class="aside-brand" @click="router.push('/dashboard')">
        <div class="brand-logo">AX</div>
        <div v-if="!collapsed" class="brand-meta">
          <div class="brand-title">AlphaRsiX</div>
          <div class="brand-sub">量化行情与策略管理后台</div>
        </div>
      </div>

      <div v-if="!collapsed" class="aside-search">
        <el-input
          v-model="menuFilter"
          size="small"
          clearable
          placeholder="筛选菜单..."
          prefix-icon="Search"
        />
      </div>

      <div class="aside-nav" :class="{ 'has-fav-gear': showFavoriteGear }" aria-label="主导航">
        <button
          v-if="showFavoriteGear"
          type="button"
          class="fav-config-button"
          aria-label="配置常用菜单"
          aria-haspopup="dialog"
          title="配置常用菜单"
          @click="favoriteStore.openDialog()"
        >
          <el-icon aria-hidden="true"><Setting /></el-icon>
        </button>
        <el-menu
          :default-active="activeMenuKey"
          :default-openeds="openMenuKeys"
          :collapse="collapsed"
          :collapse-transition="false"
          class="admin-tree-menu"
          @select="onMenuSelect"
        >
          <!-- TOP-LEVEL FAVORITES SUB-MENU (ABOVE OVERVIEW) -->
          <el-sub-menu
            v-if="!menuFilter.trim()"
            :index="FAV_SUBMENU_INDEX"
            popper-class="fav-menu-popper"
            class="fav-sub-menu"
          >
            <template #title>
              <el-icon class="fav-star-icon"><Star /></el-icon>
              <span class="menu-item-text">常用</span>
              <span
                v-if="!collapsed && favoriteBadgeCount > 0"
                class="menu-badge mono"
                :class="favoriteBadgeTone"
              >
                {{ formatBadge(favoriteBadgeCount) }}
              </span>
            </template>

            <el-menu-item
              v-for="leaf in favoriteStore.favoriteLeaves"
              :key="toFavMenuIndex(leaf.key)"
              :index="toFavMenuIndex(leaf.key)"
              class="fav-leaf-menu-item"
            >
              <el-icon class="fav-leaf-icon"><component :is="leaf.icon" /></el-icon>
              <span class="menu-item-text">{{ leaf.label }}</span>
              <span
                v-if="leaf.badgeKey && getBadge(leaf.badgeKey) > 0"
                class="menu-badge mono"
                :class="leaf.badgeTone || 'primary'"
              >
                {{ formatBadge(getBadge(leaf.badgeKey)) }}
              </span>
            </el-menu-item>

            <div v-if="favoriteStore.favoriteLeaves.length === 0" class="fav-empty-hint">
              暂无常用菜单
            </div>
          </el-sub-menu>

          <template v-for="domain in filteredMenuTree" :key="domain.key">
            <!-- Single-level direct entry (Overview) -->
            <el-menu-item v-if="domain.leaf" :index="domain.leaf.key">
              <el-icon><component :is="domain.leaf.icon" /></el-icon>
              <template #title>
                <span class="menu-item-text">{{ domain.leaf.label }}</span>
              </template>
            </el-menu-item>

            <!-- Level 1: Business Domain -->
            <el-sub-menu v-else :index="domain.key">
              <template #title>
                <el-icon><component :is="domain.icon" /></el-icon>
                <span class="menu-item-text">{{ domain.label }}</span>
                <span
                  v-if="!collapsed && getDomainBadge(domain) > 0"
                  class="menu-badge mono"
                  :class="getDomainBadgeTone(domain)"
                >
                  {{ formatBadge(getDomainBadge(domain)) }}
                </span>
              </template>

              <!-- Level 2: Direct Leaves (2-level domain) -->
              <el-menu-item
                v-for="leaf in domain.children || []"
                :key="leaf.key"
                :index="leaf.key"
              >
                <el-icon class="branch-icon"><component :is="leaf.icon" /></el-icon>
                <span class="menu-item-text">{{ leaf.label }}</span>
                <span
                  v-if="leaf.badgeKey && getBadge(leaf.badgeKey) > 0"
                  class="menu-badge mono"
                  :class="leaf.badgeTone || 'primary'"
                >
                  {{ formatBadge(getBadge(leaf.badgeKey)) }}
                </span>
              </el-menu-item>

              <!-- Level 2: Functional Module -->
              <el-sub-menu
                v-for="branch in domain.branches || []"
                :key="branch.key"
                :index="branch.key"
              >
                <template #title>
                  <el-icon class="branch-icon"><component :is="branch.icon" /></el-icon>
                  <span class="menu-item-text">{{ branch.label }}</span>
                </template>

                <!-- Level 3: Independent Sub-View -->
                <el-menu-item
                  v-for="leaf in branch.children"
                  :key="leaf.key"
                  :index="leaf.key"
                >
                  <span class="leaf-dot" />
                  <span class="menu-item-text">{{ leaf.label }}</span>
                  <span
                    v-if="leaf.badgeKey && getBadge(leaf.badgeKey) > 0"
                    class="menu-badge mono"
                    :class="leaf.badgeTone || 'primary'"
                  >
                    {{ formatBadge(getBadge(leaf.badgeKey)) }}
                  </span>
                </el-menu-item>
              </el-sub-menu>
            </el-sub-menu>
          </template>
        </el-menu>
      </div>

      <div class="aside-footer">
        <div class="aside-status-row">
          <span class="api-dot" :class="store.apiOnline ? 'up' : 'down'" />
          <span v-if="!collapsed" class="api-text">
            {{ store.apiOnline ? `API 在线 · Java ${store.sysStatus?.javaVersion || 25}` : '离线静态模式' }}
          </span>
        </div>
        <div v-if="!collapsed" class="aside-clock mono">{{ utcClock }}</div>
      </div>
    </el-aside>

    <!-- RIGHT WORKSPACE -->
    <el-container class="right-shell">
      <!-- SLIMMED GLOBAL HEADER -->
      <el-header class="admin-header">
        <div class="hdr-left">
          <button
            class="icon-btn"
            :title="collapsed ? '展开侧边栏' : '收起侧边栏'"
            :aria-expanded="!collapsed"
            aria-controls="workspace-navigation"
            @click="collapsed = !collapsed"
          >
            <el-icon><Expand v-if="collapsed" /><Fold v-else /></el-icon>
          </button>

          <el-breadcrumb separator="/" class="admin-breadcrumb">
            <el-breadcrumb-item v-for="(crumb, idx) in breadcrumbs" :key="idx">
              {{ crumb }}
            </el-breadcrumb-item>
          </el-breadcrumb>

          <button
            type="button"
            class="cmd-trigger-btn"
            title="全局快捷搜索 (Ctrl+K / ⌘K)"
            @click="cmdOpen = true"
          >
            <el-icon><Search /></el-icon>
            <span class="cmd-trigger-text">快捷搜索</span>
            <kbd class="cmd-trigger-kbd">Ctrl K</kbd>
          </button>
        </div>

        <div class="hdr-right">
          <AdminDataSourcePopover />

          <!-- MT5 LIVE PNL MINI PILL -->
          <el-tooltip
            v-if="store.mt5ActiveAccount"
            :content="`MT5 ${store.mt5Online ? '在线' : '失联'} · 点击进入策略开关与实时盈亏`"
            placement="bottom"
          >
            <button
              class="mt5-mini-pill"
              :class="{
                offline: !store.mt5Online,
                pos: store.mt5Online && store.mt5FloatingPnl > 0,
                neg: store.mt5Online && store.mt5FloatingPnl < 0
              }"
              @click="router.push({ path: '/mt5-trading', query: { tab: 'control' } })"
            >
              <span class="mt5-mini-dot" />
              <span>MT5</span>
              <span class="mt5-mini-sep" />
              <span class="mono">{{ store.mt5OpenPositionsCount }}单</span>
              <span class="mono mt5-mini-pnl">
                {{ store.mt5FloatingPnl >= 0 ? '+' : '' }}{{ store.mt5FloatingPnl.toFixed(2) }}
              </span>
            </button>
          </el-tooltip>

          <span class="hdr-sep" />

          <!-- THEME, ALERTS INBOX, AI INBOX -->
          <el-tooltip :content="themeStore.isDark ? '切换至霜白浅色模式' : '切换至深空石墨暗黑模式'" placement="bottom">
            <button class="icon-btn" @click="themeStore.toggleTheme()">
              <el-icon><Sunny v-if="themeStore.isDark" /><Moon v-else /></el-icon>
            </button>
          </el-tooltip>

          <el-tooltip content="实时提醒收件箱" placement="bottom">
            <button class="icon-btn badge-host" @click="openAlertDrawer">
              <el-icon><Bell /></el-icon>
              <span v-if="store.unreadAlertCount > 0" class="icon-badge mono">
                {{ formatBadge(store.unreadAlertCount) }}
              </span>
            </button>
          </el-tooltip>

          <button class="ai-pill-btn" @click="store.aiDrawerOpen = true">
            <span class="ai-spark">✦</span>
            <span>AI</span>
            <span class="ai-count mono">{{ store.totalAiCount }}</span>
          </button>
        </div>
      </el-header>

      <!-- COMPACT TAGSVIEW MULTI-TAB BAR -->
      <AdminTagsBar
        :visited-tabs="visitedTabs"
        :active-tab-key="activeTabKey"
        @activate="activateVisitedTab"
        @close="closeTab"
        @action="onTagAction"
      />

      <el-main class="admin-main">
        <AppErrorBoundary :reset-key="route.fullPath">
          <router-view />
        </AppErrorBoundary>
      </el-main>
    </el-container>

    <!-- CTRL+K COMMAND PALETTE -->
    <CommandPalette v-model="cmdOpen" />

    <!-- FAVORITE MENU CONFIGURATION MODAL -->
    <FavoriteMenuDialog v-model="favoriteStore.dialogOpen" />

    <!-- GLOBAL MODALS & DRAWERS -->
    <AdminGlobalDrawers />
  </el-container>
</template>

<script setup lang="ts">
import { ref, computed, watch, onMounted, onUnmounted } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { useAlpharsixStore } from '@/stores/alpharsixStore';
import { useAlphaRsiStore } from '@/stores/alphaRsiStore';
import { useThemeStore } from '@/stores/themeStore';
import {
  FAV_SUBMENU_INDEX,
  fromFavMenuIndex,
  toFavMenuIndex,
  useFavoriteMenuStore,
} from '@/stores/favoriteMenuStore';
import {
  ADMIN_MENU_TREE,
  buildMenuTarget,
  flattenMenuLeaves,
  resolveActiveMenu,
  type MenuBadgeKey,
  type MenuDomain,
  type MenuLeaf
} from '@/config/adminMenu';
import CommandPalette from '@/components/CommandPalette.vue';
import FavoriteMenuDialog from '@/components/FavoriteMenuDialog.vue';
import AppErrorBoundary from '@/components/AppErrorBoundary.vue';
import AdminDataSourcePopover from '@/components/layout/AdminDataSourcePopover.vue';
import AdminTagsBar, { type VisitedTab } from '@/components/layout/AdminTagsBar.vue';
import AdminGlobalDrawers from '@/components/layout/AdminGlobalDrawers.vue';

const route = useRoute();
const router = useRouter();
const store = useAlpharsixStore();
const alphaRsiStore = useAlphaRsiStore();
const themeStore = useThemeStore();
const favoriteStore = useFavoriteMenuStore();

// Keep chart and news workspaces usable on narrow screens.
const desktopCollapsed = ref(false);
const mobileWorkspaceCollapsed = ref(true);
const mobileMedia = typeof window.matchMedia === 'function' ? window.matchMedia('(max-width: 700px)') : undefined;
const narrowViewport = ref(mobileMedia?.matches ?? false);
const compactWorkspace = computed(() => narrowViewport.value
  && (route.path === '/chart' || ((route.path === '/calendar' || route.path === '/external-sources') && route.query.tab === 'news')));
const collapsed = computed({
  get: () => compactWorkspace.value ? mobileWorkspaceCollapsed.value : desktopCollapsed.value,
  set: (value: boolean) => {
    if (compactWorkspace.value) mobileWorkspaceCollapsed.value = value;
    else desktopCollapsed.value = value;
  },
});
function onWorkspaceViewportChange(event: MediaQueryListEvent) { narrowViewport.value = event.matches; }
watch(() => route.fullPath, () => { mobileWorkspaceCollapsed.value = true; });
const menuFilter = ref('');
const cmdOpen = ref(false);
const activeFromFavKey = ref<string | null>(null);
const utcClock = ref('--:--:-- UTC');

const leafIndexMap = new Map(flattenMenuLeaves().map((leaf) => [leaf.key, leaf]));

const rawQueryTab = computed(() => {
  const t = route.query.tab;
  return Array.isArray(t) ? (t[0] || null) : (typeof t === 'string' ? t : null);
});

const resolvedMenu = computed(() => resolveActiveMenu(route.path, rawQueryTab.value));

const resolvedLeafKey = computed(() => {
  if (route.name === 'run-replay') return '/tasks?tab=queue';
  return resolvedMenu.value?.leaf.key || '/dashboard';
});

const activeMenuKey = computed(() => {
  const leafKey = resolvedLeafKey.value;
  if (
    !menuFilter.value.trim() &&
    activeFromFavKey.value === leafKey &&
    favoriteStore.isFavorite(leafKey)
  ) {
    return toFavMenuIndex(leafKey);
  }
  return leafKey;
});

const showFavoriteGear = computed(() => !collapsed.value && !menuFilter.value.trim());

watch([resolvedLeafKey, () => favoriteStore.favoriteKeys], () => {
  if (
    activeFromFavKey.value &&
    (activeFromFavKey.value !== resolvedLeafKey.value ||
      !favoriteStore.isFavorite(activeFromFavKey.value))
  ) {
    activeFromFavKey.value = null;
  }
});

const breadcrumbs = computed<string[]>(() => {
  if (route.name === 'run-replay') {
    return ['量化研究', '引擎评估', `历史回放 (${String(route.params.runId || '')})`];
  }
  const m = resolvedMenu.value;
  if (!m) return [String(route.meta.group || '工作台'), String(route.meta.title || '总览')];
  return m.branch ? [m.domain.label, m.branch.label, m.leaf.label] : [m.domain.label, m.leaf.label];
});

const filteredMenuTree = computed<MenuDomain[]>(() => {
  const q = menuFilter.value.trim().toLowerCase();
  if (!q) return ADMIN_MENU_TREE;
  const out: MenuDomain[] = [];
  for (const domain of ADMIN_MENU_TREE) {
    if (domain.leaf) {
      const hay = `${domain.label} ${domain.leaf.label} ${(domain.leaf.keywords || []).join(' ')}`.toLowerCase();
      if (hay.includes(q)) out.push(domain);
      continue;
    }
    const directChildren = (domain.children || []).filter((leaf) => {
      const hay = `${domain.label} ${leaf.label} ${(leaf.keywords || []).join(' ')}`.toLowerCase();
      return hay.includes(q);
    });
    const branches = (domain.branches || [])
      .map((branch) => {
        const children = branch.children.filter((leaf) => {
          const hay = `${domain.label} ${branch.label} ${leaf.label} ${(leaf.keywords || []).join(' ')}`.toLowerCase();
          return hay.includes(q);
        });
        return children.length ? { ...branch, children } : null;
      })
      .filter((b): b is NonNullable<typeof b> => Boolean(b));
    if (directChildren.length || branches.length) {
      out.push({
        ...domain,
        children: directChildren.length ? directChildren : undefined,
        branches: branches.length ? branches : undefined
      });
    }
  }
  return out;
});

const openMenuKeys = computed<string[]>(() => {
  if (menuFilter.value.trim()) {
    const keys: string[] = [];
    for (const d of filteredMenuTree.value) {
      if (!d.leaf) keys.push(d.key);
      for (const b of d.branches || []) keys.push(b.key);
    }
    return keys;
  }
  const keys: string[] = [FAV_SUBMENU_INDEX];
  const m = resolvedMenu.value;
  if (m && !m.domain.leaf && activeFromFavKey.value !== m.leaf.key) {
    keys.push(m.domain.key);
    if (m.branch) keys.push(m.branch.key);
  }
  return keys;
});

const favoriteBadgeCount = computed(() =>
  favoriteStore.favoriteLeaves.reduce((acc, leaf) => acc + getBadge(leaf.badgeKey), 0)
);

const favoriteBadgeTone = computed<'danger' | 'primary'>(() =>
  favoriteStore.favoriteLeaves.some((leaf) => leaf.badgeTone === 'danger' && getBadge(leaf.badgeKey) > 0)
    ? 'danger'
    : 'primary'
);

function getBadge(key?: MenuBadgeKey): number {
  if (!key) return 0;
  switch (key) {
    case 'mt5Positions': return store.mt5OpenPositionsCount;
    case 'mt5BtRunning': return store.mt5BtRunningCount;
    case 'rsiRunning': return alphaRsiStore.health?.runningCampaigns ?? 0;
    case 'rsiPendingApprove': return alphaRsiStore.health?.pendingApprovals ?? 0;
    case 'imminentGold': return store.imminent24hGoldCount;
    case 'unreadAlerts': return store.unreadAlertCount;
    case 'runningTasks': return store.runningTaskCount;
    default: return 0;
  }
}

function getDomainLeaves(domain: MenuDomain): MenuLeaf[] {
  return [
    ...(domain.children || []),
    ...(domain.branches || []).flatMap((b) => b.children)
  ];
}

function getDomainBadge(domain: MenuDomain): number {
  return getDomainLeaves(domain).reduce((total, leaf) => total + getBadge(leaf.badgeKey), 0);
}

function getDomainBadgeTone(domain: MenuDomain): 'danger' | 'primary' {
  for (const leaf of getDomainLeaves(domain)) {
    if (leaf.badgeTone === 'danger' && getBadge(leaf.badgeKey) > 0) return 'danger';
  }
  return 'primary';
}

function formatBadge(n: number): string {
  return n > 99 ? '99+' : String(n);
}

function onMenuSelect(index: string) {
  const favKey = fromFavMenuIndex(index);
  if (favKey) {
    const leaf = leafIndexMap.get(favKey);
    if (leaf) {
      activeFromFavKey.value = favKey;
      void router.push(buildMenuTarget(leaf));
    }
    return;
  }
  activeFromFavKey.value = null;
  const leaf = leafIndexMap.get(index);
  if (leaf) {
    void router.push(buildMenuTarget(leaf));
  }
}

// TagsView state
const visitedTabs = ref<VisitedTab[]>([
  { key: '/dashboard', label: '工作台总览', path: '/dashboard', pinned: true }
]);

const activeTabKey = computed(() => {
  if (route.name === 'run-replay') return route.fullPath;
  return resolvedMenu.value?.leaf.key || route.path;
});

function recordCurrentTab() {
  if (route.name === 'run-replay') {
    const key = route.fullPath;
    if (!visitedTabs.value.some((t) => t.key === key)) {
      visitedTabs.value.push({
        key,
        label: `回放 ${String(route.params.runId || '').slice(0, 14)}`,
        path: route.path
      });
    }
    return;
  }
  const m = resolvedMenu.value;
  if (!m) return;
  const leaf = m.leaf;
  if (!visitedTabs.value.some((t) => t.key === leaf.key)) {
    visitedTabs.value.push({
      key: leaf.key,
      label: leaf.label,
      path: leaf.path,
      tab: leaf.tab,
      pinned: leaf.pinned
    });
  }
}

watch(() => [route.path, route.query.tab, route.params.runId], recordCurrentTab, { immediate: true });

function activateVisitedTab(tag: VisitedTab) {
  void router.push(tag.tab ? { path: tag.path, query: { tab: tag.tab } } : { path: tag.path });
}

function closeTab(key: string) {
  const idx = visitedTabs.value.findIndex((t) => t.key === key);
  if (idx < 0 || visitedTabs.value[idx].pinned) return;
  const closingActive = activeTabKey.value === key;
  visitedTabs.value.splice(idx, 1);
  if (closingActive) {
    const fallback = visitedTabs.value[Math.max(0, idx - 1)] || visitedTabs.value[0];
    if (fallback) activateVisitedTab(fallback);
  }
}

function onTagAction(cmd: string) {
  const currKey = activeTabKey.value;
  const currIdx = visitedTabs.value.findIndex((t) => t.key === currKey);
  if (cmd === 'close-others') {
    visitedTabs.value = visitedTabs.value.filter((t) => t.pinned || t.key === currKey);
  } else if (cmd === 'close-right' && currIdx >= 0) {
    visitedTabs.value = visitedTabs.value.filter((t, i) => t.pinned || i <= currIdx);
  } else if (cmd === 'close-all') {
    visitedTabs.value = visitedTabs.value.filter((t) => t.pinned);
    if (visitedTabs.value[0] && activeTabKey.value !== visitedTabs.value[0].key) {
      activateVisitedTab(visitedTabs.value[0]);
    }
  }
}

function openAlertDrawer() {
  store.alertDrawerOpen = true;
  store.markAlertsRead();
}

function onGlobalKeydown(e: KeyboardEvent) {
  if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === 'k') {
    e.preventDefault();
    cmdOpen.value = !cmdOpen.value;
  }
}

let clockTimer: number | null = null;
let rsiHealthTimer: number | null = null;
const refreshRsiBadgeHealth = () => {
  if (typeof document !== 'undefined' && document.hidden) return;
  void alphaRsiStore.refreshHealth(true);
};
const onVisibilityChange = () => {
  if (typeof document !== 'undefined' && !document.hidden) {
    void alphaRsiStore.refreshHealth(true);
  }
};

onMounted(() => {
  store.bootstrap();
  void favoriteStore.loadFromServer();
  void alphaRsiStore.refreshHealth(true);
  rsiHealthTimer = window.setInterval(refreshRsiBadgeHealth, 30_000);
  if (typeof document !== 'undefined') {
    document.addEventListener('visibilitychange', onVisibilityChange);
  }
  const updateClock = () => {
    utcClock.value = new Date().toISOString().slice(11, 19) + ' UTC';
  };
  updateClock();
  clockTimer = window.setInterval(updateClock, 1000);
  window.addEventListener('keydown', onGlobalKeydown);
  mobileMedia?.addEventListener('change', onWorkspaceViewportChange);
});

onUnmounted(() => {
  if (clockTimer) clearInterval(clockTimer);
  if (rsiHealthTimer) clearInterval(rsiHealthTimer);
  if (typeof document !== 'undefined') {
    document.removeEventListener('visibilitychange', onVisibilityChange);
  }
  window.removeEventListener('keydown', onGlobalKeydown);
  mobileMedia?.removeEventListener('change', onWorkspaceViewportChange);
  store.dispose();
});
</script>

<style scoped>
.admin-container {
  height: 100vh;
  width: 100vw;
  overflow: hidden;
  background: var(--bg-canvas);
}

/* Enterprise 3-Level Collapsible Sidebar */
.admin-aside {
  background: var(--bg-sidebar);
  backdrop-filter: var(--blur-vibrancy);
  -webkit-backdrop-filter: var(--blur-vibrancy);
  border-right: 1px solid var(--border-hairline);
  display: flex;
  flex-direction: column;
  transition: width 0.2s cubic-bezier(0.25, 0.8, 0.25, 1), background-color 0.2s ease;
  user-select: none;
}

.aside-brand {
  height: 52px;
  padding: 0 14px;
  display: flex;
  align-items: center;
  gap: 10px;
  flex-shrink: 0;
  border-bottom: 1px solid var(--border-hairline);
  cursor: pointer;
}

.brand-logo {
  width: 30px;
  height: 30px;
  border-radius: 8px;
  flex-shrink: 0;
  background: linear-gradient(145deg, var(--apple-blue), var(--apple-indigo));
  color: #ffffff;
  font-weight: 700;
  font-size: 12px;
  letter-spacing: -0.02em;
  display: flex;
  align-items: center;
  justify-content: center;
  box-shadow: 0 2px 6px rgba(10, 132, 255, 0.28);
}

.brand-meta { min-width: 0; }
.brand-title {
  font-size: 13.5px;
  font-weight: 700;
  letter-spacing: -0.015em;
  color: var(--text-primary);
  white-space: nowrap;
}
.brand-sub {
  font-size: 10.5px;
  color: var(--text-tertiary);
  white-space: nowrap;
  margin-top: 1px;
}

.aside-search {
  padding: 8px 10px 4px;
  flex-shrink: 0;
}

.aside-nav {
  --nav-top-pad: 4px;
  --nav-row-height: 38px;
  --fav-gear-size: 28px;
  --fav-gear-end: 35px;
  position: relative;
  flex: 1;
  overflow-y: auto;
  overflow-x: hidden;
  padding: var(--nav-top-pad) 0 10px;
}

.admin-tree-menu {
  border-right: none !important;
  background: transparent !important;
  --el-menu-bg-color: transparent;
  --el-menu-hover-bg-color: var(--bg-hover);
  --el-menu-text-color: var(--text-secondary);
  --el-menu-active-color: var(--apple-blue);
  --el-menu-item-height: var(--nav-row-height);
  --el-menu-sub-item-height: 34px;
  --el-menu-base-level-padding: 14px;
  --el-menu-level-padding: 14px;
}

.admin-tree-menu :deep(.el-sub-menu__title) {
  font-size: 13px;
  font-weight: 600;
  color: var(--text-primary);
  height: var(--nav-row-height);
  line-height: var(--nav-row-height);
}

.admin-tree-menu :deep(.el-sub-menu .el-sub-menu__title) {
  font-size: 12.5px;
  font-weight: 500;
  color: var(--text-secondary);
  height: 34px;
  line-height: 34px;
}

.admin-tree-menu :deep(.el-menu-item) {
  font-size: 12.5px;
  font-weight: 500;
  position: relative;
  height: 34px;
  line-height: 34px;
}

.admin-tree-menu :deep(.el-menu-item.is-active) {
  background: var(--bg-active);
  color: var(--apple-blue);
  font-weight: 600;
}

.admin-tree-menu :deep(.el-menu-item.is-active::before) {
  content: '';
  position: absolute;
  left: 0;
  top: 6px;
  bottom: 6px;
  width: 3px;
  border-radius: 0 3px 3px 0;
  background: var(--apple-blue);
}

.branch-icon {
  font-size: 14px !important;
  opacity: 0.85;
}

.leaf-dot {
  width: 5px;
  height: 5px;
  border-radius: 50%;
  background: currentColor;
  opacity: 0.45;
  margin-right: 8px;
  flex-shrink: 0;
}

.admin-tree-menu :deep(.el-menu-item.is-active) .leaf-dot {
  opacity: 1;
}

.fav-star-icon {
  color: var(--apple-orange, #ff9f0a);
}

.fav-leaf-icon {
  font-size: 14px !important;
  opacity: 0.85;
}

.fav-empty-hint {
  padding: 6px 16px 8px 38px;
  font-size: 11.5px;
  color: var(--text-tertiary);
}

.has-fav-gear :deep(.fav-sub-menu > .el-sub-menu__title) {
  padding-inline-end: calc(var(--fav-gear-end) + var(--fav-gear-size) + 4px);
}

.fav-config-button {
  position: absolute;
  z-index: 1;
  inset-block-start: calc(var(--nav-top-pad) + (var(--nav-row-height) - var(--fav-gear-size)) / 2);
  inset-inline-end: var(--fav-gear-end);
  display: grid;
  place-items: center;
  width: var(--fav-gear-size);
  height: var(--fav-gear-size);
  padding: 0;
  border: 0;
  border-radius: 6px;
  background: transparent;
  color: var(--text-secondary);
  cursor: pointer;
}
.fav-config-button .el-icon { font-size: 14px; }
.fav-config-button:hover,
.fav-config-button:focus-visible {
  background: var(--bg-hover);
  color: var(--apple-blue);
}
.fav-config-button:focus-visible { outline: 2px solid currentColor; outline-offset: -2px; }

.menu-item-text {
  flex: 1;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.menu-badge {
  font-size: 10px;
  font-weight: 600;
  line-height: 1;
  padding: 2px 6px;
  border-radius: 999px;
  margin-left: 6px;
  margin-right: 14px;
}
.menu-badge.danger {
  background: var(--tint-red);
  color: var(--apple-red);
}
.menu-badge.primary {
  background: var(--tint-blue);
  color: var(--apple-blue);
}

.aside-footer {
  padding: 9px 14px 11px;
  border-top: 1px solid var(--border-hairline);
  display: flex;
  flex-direction: column;
  gap: 3px;
  flex-shrink: 0;
}
.aside-status-row {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 11.5px;
  color: var(--text-secondary);
}
.aside-clock {
  font-size: 11px;
  color: var(--text-tertiary);
  padding-left: 16px;
}
.api-dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  flex-shrink: 0;
}
.api-dot.up {
  background: var(--apple-green);
  box-shadow: 0 0 8px var(--tint-green-border);
}
.api-dot.down { background: var(--apple-red); }
.api-text { white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }

/* Right Workspace & Header */
.right-shell {
  min-width: 0;
  display: flex;
  flex-direction: column;
  background: var(--bg-canvas);
}

.admin-header {
  height: 52px;
  background: var(--bg-toolbar);
  backdrop-filter: var(--blur-vibrancy);
  -webkit-backdrop-filter: var(--blur-vibrancy);
  border-bottom: 1px solid var(--border-hairline);
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 0 16px;
  z-index: 20;
}

.hdr-left {
  display: flex;
  align-items: center;
  gap: 10px;
  min-width: 0;
}

.admin-breadcrumb {
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.cmd-trigger-btn {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  height: 28px;
  padding: 0 9px;
  border-radius: 8px;
  border: 1px solid var(--border-hairline);
  background: var(--bg-subtle);
  color: var(--text-tertiary);
  font-size: 12px;
  cursor: pointer;
  margin-left: 4px;
  transition: background-color 0.14s ease, border-color 0.14s ease, color 0.14s ease;
}
.cmd-trigger-btn:hover {
  background: var(--bg-hover);
  border-color: var(--border-strong);
  color: var(--text-primary);
}
.cmd-trigger-kbd {
  font-size: 10px;
  padding: 1px 5px;
  border-radius: 4px;
  background: var(--bg-card);
  border: 1px solid var(--border-hairline);
  color: var(--text-tertiary);
}

.hdr-right {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-shrink: 0;
}

.hdr-sep {
  width: 1px;
  height: 18px;
  background: var(--border-hairline);
  margin: 0 2px;
}

.icon-btn {
  position: relative;
  width: 30px;
  height: 30px;
  border-radius: 8px;
  border: 1px solid var(--border-hairline);
  background: var(--bg-subtle);
  color: var(--text-secondary);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  cursor: pointer;
  font-size: 15px;
  transition: background-color 0.15s ease, color 0.15s ease, border-color 0.15s ease, transform 0.1s ease;
}
.icon-btn:hover {
  background: var(--bg-hover);
  color: var(--text-primary);
  border-color: var(--border-strong);
}
.icon-btn:active { transform: scale(0.95); }

.icon-badge {
  position: absolute;
  top: -5px;
  right: -5px;
  min-width: 16px;
  height: 16px;
  padding: 0 4px;
  border-radius: 999px;
  background: var(--apple-red);
  color: #ffffff;
  font-size: 10px;
  font-weight: 700;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  line-height: 1;
}

.ai-pill-btn {
  height: 30px;
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 0 11px;
  border-radius: 8px;
  background: var(--tint-purple);
  border: 1px solid var(--tint-purple-border);
  color: var(--apple-purple);
  font-size: 12px;
  font-weight: 600;
  cursor: pointer;
  transition: filter 0.15s ease, transform 0.1s ease;
}
.ai-pill-btn:hover { filter: brightness(1.1); }
.ai-pill-btn:active { transform: scale(0.97); }
.ai-spark { font-size: 12px; }
.ai-count { font-size: 11px; opacity: 0.85; }

.compact-workspace-shell .admin-aside {
  position: fixed;
  inset: 52px auto 0 0;
  z-index: 21;
  max-width: calc(100vw - 36px);
  box-shadow: var(--shadow-card);
}
.compact-workspace-shell .admin-main { padding: 10px; }
.compact-workspace-shell .admin-header { padding: 0 8px; gap: 6px; }
.compact-workspace-shell .hdr-left,
.compact-workspace-shell .hdr-right { gap: 4px; }
.compact-workspace-shell :deep(.status-cluster),
.compact-workspace-shell .mt5-mini-pill { display: none; }
.compact-workspace-shell .admin-breadcrumb { min-width: 0; }
.compact-workspace-shell .hdr-left > .icon-btn,
.compact-workspace-shell .cmd-trigger-btn { flex-shrink: 0; }

.admin-main {
  background: var(--bg-canvas);
  padding: 16px 20px;
  overflow-y: auto;
}

.mt5-mini-pill {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  height: 28px;
  padding: 0 10px;
  border-radius: var(--radius-pill);
  border: 1px solid var(--border-color);
  background: var(--bg-subtle);
  color: var(--text-primary);
  font-size: 11.5px;
  font-weight: 600;
  cursor: pointer;
  transition: background-color 0.14s ease, border-color 0.14s ease;
}
.mt5-mini-pill:hover { background: var(--bg-hover); border-color: var(--border-strong); }
.mt5-mini-dot { width: 7px; height: 7px; border-radius: 50%; background: var(--apple-green); }
.mt5-mini-pill.offline { border-color: var(--tint-red-border); background: var(--tint-red); }
.mt5-mini-pill.offline .mt5-mini-dot { background: var(--apple-red); }
.mt5-mini-sep { width: 1px; height: 11px; background: var(--border-strong); }
.mt5-mini-pill.pos .mt5-mini-pnl { color: var(--apple-green); }
.mt5-mini-pill.neg .mt5-mini-pnl { color: var(--apple-red); }

@media (max-width: 1180px) {
  .cmd-trigger-text,
  .cmd-trigger-kbd { display: none; }
}
</style>

<style>
.fav-menu-popper .fav-empty-hint {
  padding: 8px 16px;
  font-size: 12px;
  color: var(--text-tertiary);
}

.fav-menu-popper .fav-leaf-icon {
  font-size: 14px;
  margin-right: 8px;
}

.fav-menu-popper .menu-badge {
  font-size: 10px;
  font-weight: 600;
  line-height: 1;
  padding: 2px 6px;
  border-radius: 999px;
  margin-left: 8px;
}

.fav-menu-popper .menu-badge.danger {
  background: var(--tint-red);
  color: var(--apple-red);
}

.fav-menu-popper .menu-badge.primary {
  background: var(--tint-blue);
  color: var(--apple-blue);
}
</style>
