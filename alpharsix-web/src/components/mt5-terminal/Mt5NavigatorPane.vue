<template>
  <div class="nav-pane">
    <div class="pane-hdr">
      <span class="pane-title">导航器 (Navigator)</span>
      <el-button link type="primary" size="small" @click="$emit('add-strategy')">+ 新增 EA</el-button>
    </div>

    <div class="nav-scroll">
      <!-- ACCOUNTS TREE -->
      <div class="tree-group">
        <button type="button" class="tree-hdr" @click="accountsOpen = !accountsOpen">
          <span class="tree-arrow">{{ accountsOpen ? '▾' : '▸' }}</span>
          <span class="tree-label">账户 (Accounts)</span>
          <span class="tree-count mono">{{ accounts.length }}</span>
        </button>
        <div v-show="accountsOpen" class="tree-items">
          <div v-if="accounts.length === 0" class="tree-empty">暂无在线账户</div>
          <button
            v-for="acc in accounts"
            :key="acc.accountId"
            type="button"
            class="tree-row"
            :class="{ active: acc.accountId === selectedAccountId }"
            @click="$emit('select-account', acc.accountId)"
          >
            <span class="status-dot" :class="acc.online ? 'online' : 'offline'" />
            <span class="row-main mono">{{ acc.accountId }}</span>
            <span class="mode-pill" :class="acc.accountMode === 'LIVE' ? 'live' : 'demo'">
              {{ acc.accountMode || 'DEMO' }}
            </span>
          </button>
        </div>
      </div>

      <!-- EXPERT ADVISORS TREE -->
      <div class="tree-group">
        <button type="button" class="tree-hdr" @click="easOpen = !easOpen">
          <span class="tree-arrow">{{ easOpen ? '▾' : '▸' }}</span>
          <span class="tree-label">EA 交易策略 (Expert Advisors)</span>
          <span class="tree-count mono">{{ strategies.length }}</span>
        </button>
        <div v-show="easOpen" class="tree-items">
          <div v-if="strategies.length === 0" class="tree-empty">点击右上角 + 新增 EA 映射</div>
          <div
            v-for="st in strategies"
            :key="st.strategyId"
            class="ea-row"
            :class="{ active: selectedMagic === String(st.magicNumber) }"
            @click="$emit('select-strategy', selectedMagic === String(st.magicNumber) ? 'ALL' : String(st.magicNumber))"
          >
            <div class="ea-top">
              <span class="status-dot" :class="effDotClass(st.effectiveMode)" :title="`生效态: ${st.effectiveMode}`" />
              <span class="ea-name" :title="st.name">{{ st.name }}</span>
              <button
                type="button"
                class="ea-edit-btn"
                title="编辑策略映射"
                @click.stop="$emit('edit-strategy', st)"
              >
                ✎
              </button>
            </div>
            <div class="ea-bottom">
              <span class="ea-meta mono">{{ st.symbol }} · #{{ st.magicNumber }}</span>
              <el-dropdown
                trigger="click"
                size="small"
                :disabled="switchingId === st.strategyId"
                @command="(cmd: string) => $emit('switch-mode', st, cmd)"
              >
                <span class="ea-mode-chip" :class="`m-${st.desiredMode}`" @click.stop>
                  {{ shortMode(st.desiredMode) }} ▾
                </span>
                <template #dropdown>
                  <el-dropdown-menu>
                    <el-dropdown-item command="ON">开启 (ON)</el-dropdown-item>
                    <el-dropdown-item command="PAUSE_NEW">只平不开 (PAUSE_NEW)</el-dropdown-item>
                    <el-dropdown-item command="OFF">关闭 (OFF)</el-dropdown-item>
                    <el-dropdown-item command="AUTO_ALPHARSIX">行情联动 (AUTO)</el-dropdown-item>
                  </el-dropdown-menu>
                </template>
              </el-dropdown>
            </div>
          </div>
        </div>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { ref } from 'vue';
import type { Mt5TradingAccount, Mt5TradingStrategy } from '@/components/mt5/types';

defineProps<{
  accounts: Mt5TradingAccount[];
  selectedAccountId: string;
  strategies: Mt5TradingStrategy[];
  selectedMagic: string;
  switchingId: string;
}>();

defineEmits<{
  (e: 'select-account', accountId: string): void;
  (e: 'select-strategy', magic: string): void;
  (e: 'add-strategy'): void;
  (e: 'edit-strategy', row: Mt5TradingStrategy): void;
  (e: 'switch-mode', row: Mt5TradingStrategy, mode: string): void;
}>();

const accountsOpen = ref(true);
const easOpen = ref(true);

function effDotClass(mode: string): string {
  if (mode === 'ON') return 'online';
  if (mode === 'PAUSE_NEW') return 'warn';
  return 'offline';
}

function shortMode(mode: string): string {
  if (mode === 'ON') return '开启';
  if (mode === 'PAUSE_NEW') return '只平不开';
  if (mode === 'OFF') return '关闭';
  if (mode === 'AUTO_ALPHARSIX') return '联动';
  return mode || '--';
}
</script>

<style scoped>
.nav-pane {
  display: flex;
  flex-direction: column;
  min-height: 0;
  flex: 1 1 58%;
  overflow: hidden;
}

.pane-hdr {
  display: flex;
  align-items: center;
  justify-content: space-between;
  height: 28px;
  padding: 0 10px;
  background: var(--bg-card-2);
  border-bottom: 1px solid var(--border-hairline);
  flex-shrink: 0;
}

.pane-title {
  font-size: 11.5px;
  font-weight: 600;
  color: var(--text-primary);
}

.nav-scroll {
  flex: 1;
  overflow-y: auto;
  min-height: 0;
  padding: 4px 0;
}

.tree-group {
  margin-bottom: 4px;
}

.tree-hdr {
  display: flex;
  align-items: center;
  gap: 5px;
  width: 100%;
  padding: 5px 10px;
  border: 0;
  background: transparent;
  color: var(--text-secondary);
  font-size: 11.5px;
  font-weight: 600;
  cursor: pointer;
  text-align: left;
}
.tree-hdr:hover {
  background: var(--bg-hover);
  color: var(--text-primary);
}

.tree-arrow {
  width: 10px;
  font-size: 10px;
}

.tree-label {
  flex: 1;
}

.tree-count {
  font-size: 10.5px;
  color: var(--text-tertiary);
}

.tree-empty {
  padding: 6px 24px;
  font-size: 11.5px;
  color: var(--text-tertiary);
}

.tree-row {
  display: flex;
  align-items: center;
  gap: 6px;
  width: 100%;
  padding: 5px 10px 5px 22px;
  border: 0;
  background: transparent;
  color: var(--text-primary);
  font-size: 12px;
  cursor: pointer;
  text-align: left;
}
.tree-row:hover {
  background: var(--bg-hover);
}
.tree-row.active {
  background: var(--bg-active);
}

.row-main {
  flex: 1;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.status-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  flex-shrink: 0;
}
.status-dot.online {
  background: var(--apple-green);
}
.status-dot.warn {
  background: var(--apple-orange);
}
.status-dot.offline {
  background: var(--apple-gray);
}

.mode-pill {
  font-size: 10px;
  padding: 1px 5px;
  border-radius: 4px;
  font-weight: 600;
}
.mode-pill.live {
  background: var(--tint-red);
  color: var(--apple-red);
}
.mode-pill.demo {
  background: var(--tint-gray);
  color: var(--text-secondary);
}

.ea-row {
  padding: 6px 10px 6px 20px;
  border-bottom: 1px solid var(--border-hairline);
  cursor: pointer;
  transition: background 0.12s;
}
.ea-row:hover {
  background: var(--bg-hover);
}
.ea-row.active {
  background: var(--bg-active);
}

.ea-top {
  display: flex;
  align-items: center;
  gap: 6px;
}

.ea-name {
  flex: 1;
  font-size: 12px;
  font-weight: 500;
  color: var(--text-primary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.ea-edit-btn {
  border: 0;
  background: transparent;
  color: var(--text-tertiary);
  cursor: pointer;
  font-size: 12px;
  padding: 0 3px;
}
.ea-edit-btn:hover {
  color: var(--apple-blue);
}

.ea-bottom {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-top: 3px;
  padding-left: 13px;
}

.ea-meta {
  font-size: 10.5px;
  color: var(--text-tertiary);
}

.ea-mode-chip {
  display: inline-flex;
  align-items: center;
  padding: 1px 6px;
  border-radius: 4px;
  font-size: 10.5px;
  font-weight: 600;
  cursor: pointer;
  background: var(--bg-subtle);
  color: var(--text-secondary);
  border: 1px solid var(--border-hairline);
}
.ea-mode-chip.m-ON {
  background: var(--tint-green);
  border-color: var(--tint-green-border);
  color: var(--apple-green);
}
.ea-mode-chip.m-PAUSE_NEW {
  background: var(--tint-orange);
  border-color: var(--tint-orange-border);
  color: var(--apple-orange);
}
.ea-mode-chip.m-OFF {
  background: var(--tint-red);
  border-color: var(--tint-red-border);
  color: var(--apple-red);
}
.ea-mode-chip.m-AUTO_ALPHARSIX {
  background: var(--tint-blue);
  border-color: var(--tint-blue-border);
  color: var(--apple-blue);
}

.mono {
  font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
  font-variant-numeric: tabular-nums;
}
</style>
