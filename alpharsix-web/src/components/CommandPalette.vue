<template>
  <el-dialog
    :model-value="modelValue"
    width="min(580px, 92vw)"
    :show-close="false"
    class="cmd-dialog"
    @update:model-value="$emit('update:modelValue', $event)"
    @opened="onOpened"
  >
    <div class="cmd-input-wrap">
      <el-icon class="cmd-search-icon"><Search /></el-icon>
      <input
        ref="inputRef"
        v-model="query"
        type="text"
        class="cmd-input"
        placeholder="搜索页面、品种 K 线或快捷工作流..."
        @keydown.down.prevent="moveSelection(1)"
        @keydown.up.prevent="moveSelection(-1)"
        @keydown.enter.prevent="executeSelected"
        @keydown.esc.prevent="$emit('update:modelValue', false)"
      />
      <kbd class="cmd-kbd">ESC</kbd>
    </div>

    <div class="cmd-list">
      <div v-if="results.length === 0" class="cmd-empty">未找到匹配的菜单或快捷操作</div>
      <button
        v-for="(item, idx) in results"
        :key="item.id"
        type="button"
        class="cmd-item"
        :class="{ active: idx === activeIdx }"
        @mouseenter="activeIdx = idx"
        @click="runItem(item)"
      >
        <el-icon class="cmd-item-icon"><component :is="item.icon" /></el-icon>
        <div class="cmd-item-body">
          <div class="cmd-item-title">{{ item.title }}</div>
          <div class="cmd-item-sub">{{ item.subtitle }}</div>
        </div>
        <span class="cmd-item-tag">{{ item.kind }}</span>
      </button>
    </div>

    <div class="cmd-footer">
      <span>↑↓ 选择</span>
      <span>Enter 打开</span>
      <span>Ctrl+K / ⌘K 唤起</span>
    </div>
  </el-dialog>
</template>

<script setup lang="ts">
import { computed, nextTick, ref, watch } from 'vue';
import { useRouter } from 'vue-router';
import { buildMenuTarget, flattenMenuLeaves } from '@/config/adminMenu';
import { useAlpharsixStore } from '@/stores/alpharsixStore';
import { useFavoriteMenuStore } from '@/stores/favoriteMenuStore';
import { useThemeStore } from '@/stores/themeStore';

interface CommandItem {
  id: string;
  title: string;
  subtitle: string;
  icon: string;
  kind: string;
  searchText: string;
  run: () => void;
}

const props = defineProps<{ modelValue: boolean }>();
const emit = defineEmits<{ (e: 'update:modelValue', v: boolean): void }>();

const router = useRouter();
const store = useAlpharsixStore();
const favoriteStore = useFavoriteMenuStore();
const themeStore = useThemeStore();

const inputRef = ref<HTMLInputElement | null>(null);
const query = ref('');
const activeIdx = ref(0);

const menuLeaves = flattenMenuLeaves();

const allItems = computed<CommandItem[]>(() => {
  const items: CommandItem[] = [];

  for (const leaf of menuLeaves) {
    const breadcrumb = leaf.branchLabel ? `${leaf.domainLabel} / ${leaf.branchLabel}` : leaf.domainLabel;
    items.push({
      id: `menu:${leaf.key}`,
      title: leaf.label,
      subtitle: breadcrumb,
      icon: leaf.icon,
      kind: '菜单',
      searchText: `${leaf.label} ${breadcrumb} ${leaf.path} ${(leaf.keywords || []).join(' ')}`.toLowerCase(),
      run: () => void router.push(buildMenuTarget(leaf))
    });
  }

  for (const sym of store.activeSymbols) {
    items.push({
      id: `sym:${sym}`,
      title: `${sym} K 线复盘`,
      subtitle: '跳转到 K 线终端并定位该品种',
      icon: 'TrendCharts',
      kind: '品种',
      searchText: `${sym} chart k线 复盘`.toLowerCase(),
      run: () => {
        store.selectedChartSymbol = sym;
        void router.push('/chart');
      }
    });
  }

  items.push(
    {
      id: 'wf:alpha-rsi-arena',
      title: 'α-Rsi 自进化实验场',
      subtitle: '快捷工作流 · α-Rsi 自进化 / ③ 自进化实验场',
      icon: 'Cpu',
      kind: '工作流',
      searchText: 'α-rsi alpha-rsi 自进化 实验场 战役 harness arena'.toLowerCase(),
      run: () => void router.push({ path: '/alpha-rsi', query: { tab: 'arena' } })
    },
    {
      id: 'wf:mt5-archives',
      title: 'MT5 回测存档库',
      subtitle: '快捷工作流 · 策略回测 / 存档库与对比',
      icon: 'Collection',
      kind: '工作流',
      searchText: 'mt5 回测 存档 库 archives report 报告'.toLowerCase(),
      run: () => void router.push({ path: '/mt5-backtest', query: { tab: 'archives' } })
    },
    {
      id: 'wf:ds-health',
      title: '数据源全链路排查',
      subtitle: '快捷工作流 · 系统设置 / 数据与通道',
      icon: 'Connection',
      kind: '工作流',
      searchText: '数据源 排查 健康 k线 webhook 代理 external sources'.toLowerCase(),
      run: () => void router.push({ path: '/external-sources', query: { tab: 'kline' } })
    },
    {
      id: 'wf:gold-news',
      title: '黄金资讯与财经日历',
      subtitle: '快捷工作流 · 财经日历与资讯 / 黄金资讯',
      icon: 'Document',
      kind: '工作流',
      searchText: '黄金 资讯 快讯 新闻 日历 gold news calendar'.toLowerCase(),
      run: () => void router.push({ path: '/calendar', query: { tab: 'news' } })
    },
    {
      id: 'act:favorite-menus',
      title: '配置常用菜单',
      subtitle: '自定义侧边栏顶部常用快捷入口与排序',
      icon: 'Star',
      kind: '动作',
      searchText: '常用 收藏 快捷菜单 配置 favorites menu pin'.toLowerCase(),
      run: () => favoriteStore.openDialog()
    },
    {
      id: 'act:new-task',
      title: '新建引擎离线回测任务',
      subtitle: '提交多品种全 8 周期 Java 引擎评估任务',
      icon: 'Plus',
      kind: '动作',
      searchText: '新建回测 引擎回测 任务 task backtest'.toLowerCase(),
      run: () => {
        store.newTaskDialogOpen = true;
      }
    },
    {
      id: 'act:sync-live',
      title: '立即拉取实时行情',
      subtitle: '从当前活跃 K 线数据源同步最新行情快照',
      icon: 'Refresh',
      kind: '动作',
      searchText: '同步行情 拉取 k线 sync live'.toLowerCase(),
      run: () => void store.syncFreeApiNow()
    },
    {
      id: 'act:theme',
      title: themeStore.isDark ? '切换为浅色主题' : '切换为暗黑主题',
      subtitle: '在深空石墨与霜白浅色主题之间切换',
      icon: themeStore.isDark ? 'Sunny' : 'Moon',
      kind: '外观',
      searchText: '主题 暗黑 浅色 theme dark light'.toLowerCase(),
      run: () => themeStore.toggleTheme()
    }
  );

  return items;
});

const results = computed(() => {
  const q = query.value.trim().toLowerCase();
  if (!q) return allItems.value.slice(0, 14);
  const tokens = q.split(/\s+/).filter(Boolean);
  return allItems.value
    .filter((item) => tokens.every((tk) => item.searchText.includes(tk)))
    .slice(0, 18);
});

watch(results, () => {
  activeIdx.value = 0;
});

function onOpened() {
  query.value = '';
  activeIdx.value = 0;
  void nextTick(() => inputRef.value?.focus());
}

function moveSelection(delta: number) {
  if (!results.value.length) return;
  activeIdx.value = (activeIdx.value + delta + results.value.length) % results.value.length;
}

function runItem(item: CommandItem) {
  emit('update:modelValue', false);
  item.run();
}

function executeSelected() {
  const item = results.value[activeIdx.value];
  if (item) runItem(item);
}
</script>

<style scoped>
.cmd-input-wrap {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 2px 4px 12px;
  border-bottom: 1px solid var(--border-hairline);
}
.cmd-search-icon {
  font-size: 16px;
  color: var(--text-tertiary);
}
.cmd-input {
  flex: 1;
  border: none;
  outline: none;
  background: transparent;
  color: var(--text-primary);
  font-size: 14px;
}
.cmd-kbd {
  font-size: 10.5px;
  padding: 2px 6px;
  border-radius: 5px;
  background: var(--bg-subtle);
  border: 1px solid var(--border-hairline);
  color: var(--text-tertiary);
}
.cmd-list {
  max-height: 340px;
  overflow-y: auto;
  padding: 8px 0;
  display: flex;
  flex-direction: column;
  gap: 2px;
}
.cmd-empty {
  padding: 28px 12px;
  text-align: center;
  font-size: 13px;
  color: var(--text-tertiary);
}
.cmd-item {
  display: flex;
  align-items: center;
  gap: 10px;
  width: 100%;
  border: none;
  background: transparent;
  border-radius: 8px;
  padding: 8px 10px;
  text-align: left;
  cursor: pointer;
  color: var(--text-primary);
  transition: background-color 0.12s ease;
}
.cmd-item.active {
  background: var(--bg-active);
}
.cmd-item-icon {
  font-size: 15px;
  color: var(--apple-blue);
  flex-shrink: 0;
}
.cmd-item-body {
  flex: 1;
  min-width: 0;
}
.cmd-item-title {
  font-size: 13px;
  font-weight: 600;
  color: var(--text-primary);
}
.cmd-item-sub {
  font-size: 11px;
  color: var(--text-tertiary);
  margin-top: 1px;
}
.cmd-item-tag {
  font-size: 10.5px;
  padding: 2px 7px;
  border-radius: 999px;
  background: var(--bg-subtle);
  border: 1px solid var(--border-hairline);
  color: var(--text-secondary);
}
.cmd-footer {
  display: flex;
  gap: 16px;
  padding-top: 10px;
  border-top: 1px solid var(--border-hairline);
  font-size: 11px;
  color: var(--text-tertiary);
}
</style>
