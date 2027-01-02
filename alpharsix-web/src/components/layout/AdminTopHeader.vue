<template>
  <el-header class="admin-header">
    <div class="hdr-left">
      <button
        type="button"
        class="icon-btn"
        :title="collapsed ? '展开侧边栏' : '收起侧边栏'"
        :aria-label="collapsed ? '展开侧边栏' : '收起侧边栏'"
        :aria-expanded="!collapsed"
        aria-controls="workspace-navigation"
        @click="$emit('toggle-collapse')"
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
        @click="$emit('open-command')"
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
        v-if="hasMt5ActiveAccount"
        :content="`MT5 ${mt5Online ? '在线' : '失联'} · 点击进入策略开关与实时盈亏`"
        placement="bottom"
      >
        <button
          type="button"
          class="mt5-mini-pill"
          :class="{
            offline: !mt5Online,
            pos: mt5Online && mt5FloatingPnl > 0,
            neg: mt5Online && mt5FloatingPnl < 0
          }"
          @click="$emit('open-mt5')"
        >
          <span class="mt5-mini-dot" />
          <span>MT5</span>
          <span class="mt5-mini-sep" />
          <span class="mono">{{ mt5OpenPositionsCount }}单</span>
          <span class="mono mt5-mini-pnl">
            {{ mt5FloatingPnl >= 0 ? '+' : '' }}{{ mt5FloatingPnl.toFixed(2) }}
          </span>
        </button>
      </el-tooltip>

      <span class="hdr-sep" />

      <!-- THEME, ALERTS INBOX, AI INBOX -->
      <el-tooltip :content="isDark ? '切换至霜白浅色模式' : '切换至深空石墨暗黑模式'" placement="bottom">
        <button
          type="button"
          class="icon-btn"
          :aria-label="isDark ? '切换至霜白浅色模式' : '切换至深空石墨暗黑模式'"
          @click="$emit('toggle-theme')"
        >
          <el-icon><Sunny v-if="isDark" /><Moon v-else /></el-icon>
        </button>
      </el-tooltip>

      <el-tooltip content="实时提醒收件箱" placement="bottom">
        <button
          type="button"
          class="icon-btn badge-host"
          aria-label="实时提醒收件箱"
          @click="$emit('open-alerts')"
        >
          <el-icon><Bell /></el-icon>
          <span v-if="unreadAlertCount > 0" class="icon-badge mono">
            {{ unreadAlertCount > 99 ? '99+' : String(unreadAlertCount) }}
          </span>
        </button>
      </el-tooltip>

      <button type="button" class="ai-pill-btn" @click="$emit('open-ai')">
        <span class="ai-spark">✦</span>
        <span>AI</span>
        <span class="ai-count mono">{{ totalAiCount }}</span>
      </button>
    </div>
  </el-header>
</template>

<script setup lang="ts">
import AdminDataSourcePopover from '@/components/layout/AdminDataSourcePopover.vue';

defineProps<{
  collapsed: boolean;
  breadcrumbs: string[];
  hasMt5ActiveAccount: boolean;
  mt5Online: boolean;
  mt5OpenPositionsCount: number;
  mt5FloatingPnl: number;
  isDark: boolean;
  unreadAlertCount: number;
  totalAiCount: number;
}>();

defineEmits<{
  'toggle-collapse': [];
  'open-command': [];
  'open-mt5': [];
  'toggle-theme': [];
  'open-alerts': [];
  'open-ai': [];
}>();
</script>

<style scoped>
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
  flex: 1 1 auto;
  overflow: hidden;
}

.admin-breadcrumb {
  display: flex;
  align-items: center;
  flex-wrap: nowrap;
  min-width: 0;
  overflow: hidden;
  white-space: nowrap;
}
.admin-breadcrumb :deep(.el-breadcrumb__item) {
  display: inline-flex;
  align-items: center;
  white-space: nowrap;
  flex-shrink: 0;
}
.admin-breadcrumb :deep(.el-breadcrumb__item:last-child) {
  flex-shrink: 1;
  min-width: 0;
}
.admin-breadcrumb :deep(.el-breadcrumb__inner) {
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

@media (max-width: 700px) {
  .admin-breadcrumb :deep(.el-breadcrumb__item:not(:last-child)) {
    display: none;
  }
}
</style>
