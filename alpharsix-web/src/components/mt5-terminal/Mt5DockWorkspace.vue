<template>
  <div
    class="mt5-dock-shell"
    :class="{
      'is-dragging': Boolean(dragging),
      'drag-col': dragging === 'left',
      'drag-row': dragging === 'bottom',
    }"
  >
    <!-- TOP COMPACT TOOLBAR -->
    <header class="dock-toolbar">
      <div class="dock-toolbar-left">
        <button
          type="button"
          class="dock-icon-btn"
          :class="{ active: !leftCollapsed }"
          :title="leftCollapsed ? '展开左侧停靠栏 (Alt+M)' : '收起左侧停靠栏 (Alt+M)'"
          @click="toggleLeftCollapsed"
        >
          <span class="dock-glyph">◧</span>
        </button>
        <button
          type="button"
          class="dock-icon-btn"
          :class="{ active: !bottomCollapsed }"
          :title="bottomCollapsed ? '展开底部工作台 (Alt+T)' : '收起底部工作台 (Alt+T)'"
          @click="toggleBottomCollapsed"
        >
          <span class="dock-glyph">⬓</span>
        </button>
        <span class="dock-vsep" />
        <slot name="toolbar-left" />
      </div>
      <div class="dock-toolbar-right">
        <slot name="toolbar-right" />
      </div>
    </header>

    <!-- OPTIONAL ALERT BANNER -->
    <div v-if="$slots.banner" class="dock-banner">
      <slot name="banner" />
    </div>

    <!-- MAIN BODY: LEFT SIDEBAR + CENTER WORKSPACE -->
    <div class="dock-body">
      <!-- LEFT DOCK PANE -->
      <aside
        v-show="!leftCollapsed && !bottomMaximized"
        class="dock-left"
        :style="{ width: `${leftWidth}px` }"
      >
        <slot name="sidebar" />
      </aside>

      <!-- VERTICAL SPLITTER -->
      <div
        v-show="!leftCollapsed && !bottomMaximized"
        class="dock-splitter-v"
        title="拖拽调整左侧宽度，双击复位默认宽度"
        @mousedown="startLeftResize"
        @dblclick="resetLeftWidth"
      />

      <!-- RIGHT COLUMN: CENTER VIEWPORT + BOTTOM WORKBENCH -->
      <div class="dock-right">
        <!-- CENTER MAIN VIEWPORT -->
        <section v-show="!bottomMaximized" class="dock-main">
          <slot name="main" />
        </section>

        <!-- HORIZONTAL SPLITTER -->
        <div
          v-show="!bottomCollapsed && !bottomMaximized"
          class="dock-splitter-h"
          title="拖拽调整底部面板高度，双击复位默认高度"
          @mousedown="startBottomResize"
          @dblclick="resetBottomHeight"
        />

        <!-- BOTTOM MULTI-TAB WORKBENCH (TOOLBOX / TESTER) -->
        <section
          v-show="!bottomCollapsed"
          class="dock-bottom"
          :class="{ maximized: bottomMaximized }"
          :style="bottomMaximized ? undefined : { height: `${bottomHeight}px` }"
        >
          <div class="dock-bottom-content">
            <slot name="bottom" />
          </div>
          <div class="dock-bottom-tabbar">
            <div class="dock-bottom-tabs-left">
              <slot name="bottom-tabs" />
            </div>
            <div class="dock-bottom-tabs-right">
              <slot name="bottom-tabs-extra" />
              <button
                type="button"
                class="dock-mini-btn"
                :title="bottomMaximized ? '还原面板高度' : '最大化底部面板'"
                @click="toggleBottomMaximized"
              >
                {{ bottomMaximized ? '❐' : '□' }}
              </button>
              <button
                type="button"
                class="dock-mini-btn"
                title="最小化底部面板"
                @click="toggleBottomCollapsed"
              >
                —
              </button>
            </div>
          </div>
        </section>
      </div>
    </div>

    <!-- BOTTOM STATUS BAR -->
    <footer class="dock-statusbar">
      <div class="dock-status-left">
        <slot name="status-left" />
      </div>
      <div class="dock-status-right">
        <slot name="status-right" />
      </div>
    </footer>
  </div>
</template>

<script setup lang="ts">
import { onMounted, onUnmounted } from 'vue';
import { useSplitPane } from '@/composables/useSplitPane';

const props = withDefaults(
  defineProps<{
    storageKey: string;
    defaultLeftWidth?: number;
    minLeftWidth?: number;
    maxLeftWidth?: number;
    defaultBottomHeight?: number;
    minBottomHeight?: number;
    maxBottomHeight?: number;
  }>(),
  {
    defaultLeftWidth: 290,
    minLeftWidth: 220,
    maxLeftWidth: 460,
    defaultBottomHeight: 300,
    minBottomHeight: 160,
    maxBottomHeight: 560,
  }
);

const {
  leftWidth,
  bottomHeight,
  leftCollapsed,
  bottomCollapsed,
  bottomMaximized,
  dragging,
  startLeftResize,
  startBottomResize,
  toggleLeftCollapsed,
  toggleBottomCollapsed,
  toggleBottomMaximized,
  resetLeftWidth,
  resetBottomHeight,
} = useSplitPane(props);

function onKeydown(ev: KeyboardEvent) {
  if (!ev.altKey || ev.ctrlKey || ev.metaKey) return;
  const tag = (ev.target as HTMLElement | null)?.tagName;
  if (tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT') return;
  const key = ev.key.toLowerCase();
  if (key === 'm') {
    ev.preventDefault();
    toggleLeftCollapsed();
  } else if (key === 't') {
    ev.preventDefault();
    toggleBottomCollapsed();
  }
}

onMounted(() => {
  window.addEventListener('keydown', onKeydown);
});

onUnmounted(() => {
  window.removeEventListener('keydown', onKeydown);
});

defineExpose({
  leftCollapsed,
  bottomCollapsed,
  bottomMaximized,
  toggleLeftCollapsed,
  toggleBottomCollapsed,
  toggleBottomMaximized,
  resetLeftWidth,
  resetBottomHeight,
});
</script>

<style scoped>
.mt5-dock-shell {
  display: flex;
  flex-direction: column;
  height: calc(100vh - 96px);
  min-height: 620px;
  background: var(--bg-card);
  border: 1px solid var(--border-strong);
  border-radius: var(--radius-md);
  overflow: hidden;
  box-shadow: var(--shadow-card);
}

.mt5-dock-shell.is-dragging {
  user-select: none;
}
.mt5-dock-shell.drag-col {
  cursor: col-resize;
}
.mt5-dock-shell.drag-row {
  cursor: row-resize;
}

.dock-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  min-height: 40px;
  padding: 5px 10px;
  background: var(--bg-card-2);
  border-bottom: 1px solid var(--border-hairline);
  flex-wrap: wrap;
  flex-shrink: 0;
}

.dock-toolbar-left,
.dock-toolbar-right {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.dock-icon-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 26px;
  height: 26px;
  border: 1px solid var(--border-hairline);
  border-radius: 6px;
  background: var(--bg-subtle);
  color: var(--text-secondary);
  cursor: pointer;
  font-size: 13px;
  transition: background 0.15s, color 0.15s, border-color 0.15s;
}
.dock-icon-btn:hover {
  background: var(--bg-hover);
  color: var(--text-primary);
}
.dock-icon-btn.active {
  background: var(--tint-blue);
  border-color: var(--tint-blue-border);
  color: var(--apple-blue);
}

.dock-glyph {
  line-height: 1;
}

.dock-vsep {
  width: 1px;
  height: 18px;
  background: var(--border-strong);
  margin: 0 2px;
}

.dock-banner {
  flex-shrink: 0;
  border-bottom: 1px solid var(--border-hairline);
}
.dock-banner :deep(.el-alert) {
  border-radius: 0;
  padding: 6px 12px;
}

.dock-body {
  display: flex;
  flex: 1;
  min-height: 0;
  overflow: hidden;
}

.dock-left {
  display: flex;
  flex-direction: column;
  flex-shrink: 0;
  min-height: 0;
  overflow: hidden;
  background: var(--bg-card);
}

.dock-splitter-v {
  width: 4px;
  flex-shrink: 0;
  cursor: col-resize;
  background: var(--border-hairline);
  transition: background 0.15s;
}
.dock-splitter-v:hover {
  background: var(--apple-blue);
}

.dock-right {
  display: flex;
  flex-direction: column;
  flex: 1;
  min-width: 0;
  min-height: 0;
  overflow: hidden;
}

.dock-main {
  display: flex;
  flex-direction: column;
  flex: 1;
  min-height: 0;
  overflow: hidden;
  background: var(--bg-card);
}

.dock-splitter-h {
  height: 4px;
  flex-shrink: 0;
  cursor: row-resize;
  background: var(--border-hairline);
  transition: background 0.15s;
}
.dock-splitter-h:hover {
  background: var(--apple-blue);
}

.dock-bottom {
  display: flex;
  flex-direction: column;
  flex-shrink: 0;
  min-height: 0;
  overflow: hidden;
  background: var(--bg-card);
}
.dock-bottom.maximized {
  flex: 1;
  height: auto !important;
}

.dock-bottom-content {
  display: flex;
  flex-direction: column;
  flex: 1;
  min-height: 0;
  overflow: hidden;
}

.dock-bottom-tabbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  height: 30px;
  padding: 0 8px;
  background: var(--bg-card-2);
  border-top: 1px solid var(--border-hairline);
  flex-shrink: 0;
}

.dock-bottom-tabs-left,
.dock-bottom-tabs-right {
  display: flex;
  align-items: center;
  gap: 2px;
  height: 100%;
}

.dock-mini-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 22px;
  height: 20px;
  border: 1px solid transparent;
  border-radius: 4px;
  background: transparent;
  color: var(--text-secondary);
  cursor: pointer;
  font-size: 11px;
}
.dock-mini-btn:hover {
  background: var(--bg-hover);
  color: var(--text-primary);
}

.dock-statusbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  height: 24px;
  padding: 0 10px;
  background: var(--bg-card-2);
  border-top: 1px solid var(--border-hairline);
  font-size: 11px;
  color: var(--text-secondary);
  flex-shrink: 0;
  white-space: nowrap;
  overflow: hidden;
}

.dock-status-left,
.dock-status-right {
  display: flex;
  align-items: center;
  gap: 10px;
  min-width: 0;
}

@media (max-width: 1080px) {
  .mt5-dock-shell {
    height: auto;
    min-height: 0;
    overflow: visible;
  }
  .dock-body {
    flex-direction: column;
    overflow: visible;
  }
  .dock-left {
    width: 100% !important;
    max-height: 360px;
    border-bottom: 1px solid var(--border-hairline);
  }
  .dock-splitter-v,
  .dock-splitter-h {
    display: none;
  }
  .dock-bottom {
    height: 360px !important;
  }
}
</style>
