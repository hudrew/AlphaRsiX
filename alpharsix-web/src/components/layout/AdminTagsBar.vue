<template>
  <div class="tags-view-bar" role="tablist" aria-label="已打开视图页签">
    <div class="tags-scroll">
      <button
        v-for="tag in visitedTabs"
        :key="tag.key"
        type="button"
        role="tab"
        class="tag-tab"
        :class="{ active: tag.key === activeTabKey }"
        @click="emit('activate', tag)"
        @click.middle.prevent="!tag.pinned && emit('close', tag.key)"
      >
        <span class="tag-tab-dot" />
        <span class="tag-tab-label">{{ tag.label }}</span>
        <span
          v-if="!tag.pinned"
          class="tag-tab-close"
          title="关闭页签"
          @click.stop="emit('close', tag.key)"
        >
          ×
        </span>
      </button>
    </div>

    <el-dropdown trigger="click" size="small" @command="(cmd: string) => emit('action', cmd)">
      <button type="button" class="tags-more-btn" title="页签操作">
        <el-icon><ArrowDown /></el-icon>
      </button>
      <template #dropdown>
        <el-dropdown-menu>
          <el-dropdown-item command="close-others">关闭其他页签</el-dropdown-item>
          <el-dropdown-item command="close-right">关闭右侧页签</el-dropdown-item>
          <el-dropdown-item command="close-all">关闭全部非固定页签</el-dropdown-item>
        </el-dropdown-menu>
      </template>
    </el-dropdown>
  </div>
</template>

<script setup lang="ts">
export interface VisitedTab {
  key: string;
  label: string;
  path: string;
  tab?: string;
  pinned?: boolean;
}

defineProps<{
  visitedTabs: VisitedTab[];
  activeTabKey: string;
}>();

const emit = defineEmits<{
  (e: 'activate', tag: VisitedTab): void;
  (e: 'close', key: string): void;
  (e: 'action', command: string): void;
}>();
</script>

<style scoped>
.tags-view-bar {
  height: 34px;
  background: var(--bg-card);
  border-bottom: 1px solid var(--border-hairline);
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 0 12px;
  gap: 8px;
  flex-shrink: 0;
}
.tags-scroll {
  display: flex;
  align-items: center;
  gap: 6px;
  overflow-x: auto;
  scrollbar-width: none;
  flex: 1;
  min-width: 0;
}
.tags-scroll::-webkit-scrollbar { display: none; }
.tag-tab {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  height: 24px;
  padding: 0 9px;
  border-radius: 6px;
  border: 1px solid var(--border-hairline);
  background: var(--bg-subtle);
  color: var(--text-secondary);
  font-size: 11.5px;
  font-weight: 500;
  white-space: nowrap;
  cursor: pointer;
  transition: background-color 0.12s ease, border-color 0.12s ease, color 0.12s ease;
}
.tag-tab:hover {
  background: var(--bg-hover);
  color: var(--text-primary);
}
.tag-tab.active {
  background: var(--tint-blue);
  border-color: var(--tint-blue-border);
  color: var(--apple-blue);
  font-weight: 600;
}
.tag-tab-dot {
  width: 5px;
  height: 5px;
  border-radius: 50%;
  background: transparent;
}
.tag-tab.active .tag-tab-dot {
  background: var(--apple-blue);
}
.tag-tab-close {
  font-size: 13px;
  line-height: 1;
  opacity: 0.6;
  padding: 0 2px;
  border-radius: 4px;
}
.tag-tab-close:hover {
  opacity: 1;
  background: var(--bg-hover);
}
.tags-more-btn {
  width: 24px;
  height: 24px;
  border-radius: 6px;
  border: 1px solid var(--border-hairline);
  background: var(--bg-subtle);
  color: var(--text-secondary);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  cursor: pointer;
}
.tags-more-btn:hover {
  background: var(--bg-hover);
  color: var(--text-primary);
}
</style>
