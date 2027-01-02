<template>
  <el-aside
    id="workspace-navigation"
    :width="collapsed ? '64px' : '252px'"
    class="admin-aside"
  >
    <div class="aside-brand" @click="$emit('go-home')">
      <div class="brand-logo">AX</div>
      <div v-if="!collapsed" class="brand-meta">
        <div class="brand-title">AlphaRsiX</div>
        <div class="brand-sub">量化行情与策略管理后台</div>
      </div>
    </div>

    <div class="aside-nav" :class="{ 'has-fav-gear': showFavoriteGear }" aria-label="主导航">
      <button
        v-if="showFavoriteGear"
        type="button"
        class="fav-config-button"
        aria-label="配置常用菜单"
        aria-haspopup="dialog"
        title="配置常用菜单"
        @click="$emit('open-favorites')"
      >
        <el-icon aria-hidden="true"><Setting /></el-icon>
      </button>
      <el-menu
        :default-active="activeMenuKey"
        :default-openeds="openMenuKeys"
        :collapse="collapsed"
        :collapse-transition="false"
        class="admin-tree-menu"
        @select="(index: string) => $emit('select', index)"
      >
        <!-- TOP-LEVEL FAVORITES SUB-MENU (ABOVE OVERVIEW) -->
        <el-sub-menu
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
            v-for="leaf in favoriteLeaves"
            :key="toFavMenuIndex(leaf.key)"
            :index="toFavMenuIndex(leaf.key)"
            class="fav-leaf-menu-item"
          >
            <el-icon class="fav-leaf-icon"><component :is="leaf.icon" /></el-icon>
            <span class="menu-item-text">{{ leaf.label }}</span>
            <span
              v-if="getLeafBadgeCount(leaf) > 0"
              class="menu-badge mono"
              :class="getLeafBadgeTone(leaf)"
            >
              {{ formatBadge(getLeafBadgeCount(leaf)) }}
            </span>
          </el-menu-item>

          <div v-if="favoriteLeaves.length === 0" class="fav-empty-hint">
            暂无常用菜单
          </div>
        </el-sub-menu>

        <template v-for="domain in menuTree" :key="domain.key">
          <!-- Level 1: Direct entry (Overview, α-Rsi 自进化, 预警中心) -->
          <el-menu-item v-if="domain.leaf" :index="domain.leaf.key">
            <el-icon><component :is="domain.leaf.icon" /></el-icon>
            <template #title>
              <span class="menu-item-text">{{ domain.leaf.label }}</span>
              <span
                v-if="!collapsed && getLeafBadgeCount(domain.leaf) > 0"
                class="menu-badge mono"
                :class="getLeafBadgeTone(domain.leaf)"
              >
                {{ formatBadge(getLeafBadgeCount(domain.leaf)) }}
              </span>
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
                v-if="getLeafBadgeCount(leaf) > 0"
                class="menu-badge mono"
                :class="getLeafBadgeTone(leaf)"
              >
                {{ formatBadge(getLeafBadgeCount(leaf)) }}
              </span>
            </el-menu-item>

            <!-- Level 2: Functional Module (3-level domain only: 系统设置) -->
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
                  v-if="getLeafBadgeCount(leaf) > 0"
                  class="menu-badge mono"
                  :class="getLeafBadgeTone(leaf)"
                >
                  {{ formatBadge(getLeafBadgeCount(leaf)) }}
                </span>
              </el-menu-item>
            </el-sub-menu>
          </el-sub-menu>
        </template>
      </el-menu>
    </div>

    <div class="aside-footer">
      <div class="aside-status-row">
        <span class="api-dot" :class="apiOnline ? 'up' : 'down'" />
        <span v-if="!collapsed" class="api-text">
          {{ apiOnline ? `API 在线 · Java ${javaVersion}` : '离线静态模式' }}
        </span>
      </div>
      <UtcClock v-if="!collapsed" :override-text="utcClock" />
    </div>
  </el-aside>
</template>

<script setup lang="ts">
import { computed } from 'vue';
import { FAV_SUBMENU_INDEX, toFavMenuIndex } from '@/stores/favoriteMenuStore';
import type { MenuBadgeKey, MenuDomain, MenuLeaf } from '@/config/adminMenu';
import UtcClock from '@/components/layout/UtcClock.vue';

const props = defineProps<{
  collapsed: boolean;
  activeMenuKey: string;
  openMenuKeys: string[];
  menuTree: MenuDomain[];
  favoriteLeaves: MenuLeaf[];
  badges: Record<MenuBadgeKey, number>;
  apiOnline: boolean;
  javaVersion: string | number;
  utcClock?: string;
}>();

defineEmits<{
  'open-favorites': [];
  'go-home': [];
  select: [index: string];
}>();

const showFavoriteGear = computed(() => !props.collapsed);

function getBadge(key?: MenuBadgeKey): number {
  if (!key) return 0;
  return props.badges[key] ?? 0;
}

function getLeafBadges(leaf: MenuLeaf): Array<{ key: MenuBadgeKey; tone: 'danger' | 'primary' }> {
  const list: Array<{ key: MenuBadgeKey; tone: 'danger' | 'primary' }> = [];
  if (leaf.badgeKey) {
    list.push({ key: leaf.badgeKey, tone: leaf.badgeTone || 'primary' });
  }
  for (const extra of leaf.extraBadgeKeys || []) {
    list.push({ key: extra.key, tone: extra.tone || 'primary' });
  }
  return list;
}

function getLeafBadgeCount(leaf: MenuLeaf): number {
  return getLeafBadges(leaf).reduce((sum, item) => sum + getBadge(item.key), 0);
}

function getLeafBadgeTone(leaf: MenuLeaf): 'danger' | 'primary' {
  return getLeafBadges(leaf).some((item) => item.tone === 'danger' && getBadge(item.key) > 0)
    ? 'danger'
    : 'primary';
}

function getDomainLeaves(domain: MenuDomain): MenuLeaf[] {
  return [
    ...(domain.leaf ? [domain.leaf] : []),
    ...(domain.children || []),
    ...(domain.branches || []).flatMap((b) => b.children)
  ];
}

function getDomainBadge(domain: MenuDomain): number {
  return getDomainLeaves(domain).reduce((total, leaf) => total + getLeafBadgeCount(leaf), 0);
}

function getDomainBadgeTone(domain: MenuDomain): 'danger' | 'primary' {
  for (const leaf of getDomainLeaves(domain)) {
    if (getLeafBadgeTone(leaf) === 'danger' && getLeafBadgeCount(leaf) > 0) return 'danger';
  }
  return 'primary';
}

const favoriteBadgeCount = computed(() =>
  props.favoriteLeaves.reduce((acc, leaf) => acc + getLeafBadgeCount(leaf), 0)
);

const favoriteBadgeTone = computed<'danger' | 'primary'>(() =>
  props.favoriteLeaves.some((leaf) => getLeafBadgeTone(leaf) === 'danger' && getLeafBadgeCount(leaf) > 0)
    ? 'danger'
    : 'primary'
);

function formatBadge(n: number): string {
  return n > 99 ? '99+' : String(n);
}
</script>

<style scoped>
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
