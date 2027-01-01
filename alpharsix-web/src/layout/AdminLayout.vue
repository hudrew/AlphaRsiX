<template>
  <el-container class="admin-container" :class="{ 'compact-workspace-shell': compactWorkspace }">
    <!-- 3-LEVEL COLLAPSIBLE ENTERPRISE ADMIN SIDEBAR -->
    <AdminSidebar
      v-show="!compactWorkspace || !collapsed"
      :collapsed="collapsed"
      :menu-filter="menuFilter"
      :active-menu-key="activeMenuKey"
      :open-menu-keys="openMenuKeys"
      :filtered-menu-tree="filteredMenuTree"
      :favorite-leaves="favoriteStore.favoriteLeaves"
      :badges="sidebarBadges"
      :api-online="Boolean(store.apiOnline)"
      :java-version="store.sysStatus?.javaVersion || 25"
      :utc-clock="utcClock"
      @update:menu-filter="(v) => (menuFilter = v)"
      @open-favorites="favoriteStore.openDialog()"
      @go-home="router.push('/dashboard')"
      @select="onMenuSelect"
    />

    <!-- RIGHT WORKSPACE -->
    <el-container class="right-shell">
      <!-- SLIMMED GLOBAL HEADER -->
      <AdminTopHeader
        :collapsed="collapsed"
        :breadcrumbs="breadcrumbs"
        :has-mt5-active-account="Boolean(store.mt5ActiveAccount)"
        :mt5-online="Boolean(store.mt5Online)"
        :mt5-open-positions-count="Number(store.mt5OpenPositionsCount ?? 0)"
        :mt5-floating-pnl="Number(store.mt5FloatingPnl ?? 0)"
        :is-dark="Boolean(themeStore.isDark)"
        :unread-alert-count="Number(store.unreadAlertCount ?? 0)"
        :total-ai-count="Number(store.totalAiCount ?? 0)"
        @toggle-collapse="collapsed = !collapsed"
        @open-command="cmdOpen = true"
        @open-mt5="router.push({ path: '/mt5-trading', query: { tab: 'control' } })"
        @toggle-theme="themeStore.toggleTheme()"
        @open-alerts="openAlertDrawer"
        @open-ai="store.aiDrawerOpen = true"
      />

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
} from '@/config/adminMenu';
import CommandPalette from '@/components/CommandPalette.vue';
import FavoriteMenuDialog from '@/components/FavoriteMenuDialog.vue';
import AppErrorBoundary from '@/components/AppErrorBoundary.vue';
import AdminSidebar from '@/components/layout/AdminSidebar.vue';
import AdminTopHeader from '@/components/layout/AdminTopHeader.vue';
import AdminTagsBar, { type VisitedTab } from '@/components/layout/AdminTagsBar.vue';
import AdminGlobalDrawers from '@/components/layout/AdminGlobalDrawers.vue';

const route = useRoute();
const router = useRouter();
const store = useAlpharsixStore();
const alphaRsiStore = useAlphaRsiStore();
const themeStore = useThemeStore();
const favoriteStore = useFavoriteMenuStore();

// Keep all admin workspaces usable on narrow screens by collapsing navigation into an overlay drawer.
const desktopCollapsed = ref(false);
const mobileWorkspaceCollapsed = ref(true);
const mobileMedia = typeof window.matchMedia === 'function' ? window.matchMedia('(max-width: 700px)') : undefined;
const narrowViewport = ref(mobileMedia?.matches ?? false);
const compactWorkspace = computed(() => narrowViewport.value);
const collapsed = computed({
  get: () => (compactWorkspace.value ? mobileWorkspaceCollapsed.value : desktopCollapsed.value),
  set: (value: boolean) => {
    if (compactWorkspace.value) mobileWorkspaceCollapsed.value = value;
    else desktopCollapsed.value = value;
  },
});
function onWorkspaceViewportChange(event: MediaQueryListEvent) {
  narrowViewport.value = event.matches;
}
watch(() => route.fullPath, () => {
  mobileWorkspaceCollapsed.value = true;
});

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
        branches: branches.length ? branches : undefined,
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

const sidebarBadges = computed<Record<MenuBadgeKey, number>>(() => ({
  mt5Positions: store.mt5OpenPositionsCount,
  mt5BtRunning: store.mt5BtRunningCount,
  rsiRunning: alphaRsiStore.health?.runningCampaigns ?? 0,
  rsiPendingApprove: alphaRsiStore.health?.pendingApprovals ?? 0,
  imminentGold: store.imminent24hGoldCount,
  unreadAlerts: store.unreadAlertCount,
  runningTasks: store.runningTaskCount,
}));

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
  { key: '/dashboard', label: '工作台总览', path: '/dashboard', pinned: true },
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
        path: route.path,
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
      pinned: leaf.pinned,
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

.right-shell {
  min-width: 0;
  display: flex;
  flex-direction: column;
  background: var(--bg-canvas);
}

.admin-main {
  background: var(--bg-canvas);
  padding: 16px 20px;
  overflow-y: auto;
}

.compact-workspace-shell :deep(.admin-aside) {
  position: fixed;
  inset: 52px auto 0 0;
  z-index: 21;
  max-width: calc(100vw - 36px);
  box-shadow: var(--shadow-card);
}
.compact-workspace-shell .admin-main { padding: 10px; }
.compact-workspace-shell :deep(.admin-header) { padding: 0 8px; gap: 6px; }
.compact-workspace-shell :deep(.hdr-left),
.compact-workspace-shell :deep(.hdr-right) { gap: 4px; }
.compact-workspace-shell :deep(.status-cluster),
.compact-workspace-shell :deep(.mt5-mini-pill) { display: none; }
.compact-workspace-shell :deep(.admin-breadcrumb) { min-width: 0; }
.compact-workspace-shell :deep(.hdr-left > .icon-btn),
.compact-workspace-shell :deep(.cmd-trigger-btn) { flex-shrink: 0; }
</style>
