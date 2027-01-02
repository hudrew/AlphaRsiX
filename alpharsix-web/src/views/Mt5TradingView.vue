<template>
  <div class="mt5-terminal-page">
    <Mt5DockWorkspace
      storage-key="alpharsix:mt5-trading-dock"
      :default-left-width="285"
      :default-bottom-height="295"
    >
      <!-- TOP STANDARD TOOLBAR -->
      <template #toolbar-left>
        <div class="conn-badge" :class="connStatusClass">
          <span class="conn-dot" :class="{ pulsing: isOnline }" />
          <span class="conn-text">{{ connStatusLabel }}</span>
        </div>

        <el-select
          v-if="accounts.length > 0"
          :model-value="selectedAccountId"
          size="small"
          style="width: 195px"
          placeholder="选择 MT5 账户"
          @change="onSelectAccount"
        >
          <el-option
            v-for="acc in accounts"
            :key="acc.accountId"
            :value="acc.accountId"
            :label="`${acc.accountId} (${acc.accountMode})`"
          >
            <div class="acc-opt-row">
              <span class="mono">{{ acc.accountId }}</span>
              <el-tag size="small" :type="acc.accountMode === 'LIVE' ? 'danger' : 'info'" effect="dark">
                {{ acc.accountMode }}
              </el-tag>
            </div>
          </el-option>
        </el-select>

        <el-tag
          v-if="activeAccount"
          :type="activeAccount.accountMode === 'LIVE' ? 'danger' : 'info'"
          size="small"
          effect="dark"
        >
          {{ activeAccount.accountMode === 'LIVE' ? 'LIVE' : 'DEMO' }}
        </el-tag>

        <span class="toolbar-sep" />

        <!-- MT5 ALGO TRADING GLOBAL SWITCH -->
        <div class="algo-switch-wrap">
          <span class="algo-lbl">Algo</span>
          <el-radio-group
            :model-value="globalMode"
            size="small"
            :disabled="savingGlobal"
            @change="onGlobalModeChange"
          >
            <el-radio-button value="ON">全部运行</el-radio-button>
            <el-radio-button value="PAUSE_NEW">只平不开</el-radio-button>
            <el-radio-button value="OFF">全局关闭</el-radio-button>
          </el-radio-group>
          <el-tooltip v-if="cfg?.controlRearmRequired" content="桥接首次连接或失联恢复后需要在线确认" placement="bottom">
            <span>
              <el-button
                size="small"
                type="warning"
                plain
                :loading="savingGlobal"
                :disabled="!cfg?.controlRearmAvailable || globalMode !== 'ON'"
                @click="onGlobalModeChange('ON', true)"
              >
                重新授权开仓
              </el-button>
            </span>
          </el-tooltip>
        </div>
      </template>

      <template #toolbar-right>
        <el-tooltip content="开启内置模拟 MT5 心跳与实时盈亏，用于未连接真机时联调体验" placement="bottom">
          <div class="mock-toggle-pill">
            <span>模拟器</span>
            <el-switch
              :model-value="mockEnabled"
              size="small"
              :loading="togglingMock"
              @change="(v: string | number | boolean) => onToggleMock(Boolean(v))"
            />
          </div>
        </el-tooltip>
        <el-button size="small" @click="openRiskDialog">风控</el-button>
        <el-button size="small" type="primary" plain @click="$router.push('/mt5-backtest')">策略回测</el-button>
        <el-button size="small" plain @click="openGuideDrawer">接入指南</el-button>
        <el-button size="small" :loading="store.mt5Loading" @click="store.refreshMt5Overview(undefined, false)">
          刷新
        </el-button>
      </template>

      <!-- OPTIONAL RISK / OFFLINE BANNER -->
      <template v-if="activeAccount?.dailyLossBreached || !activeAccount || !isOnline" #banner>
        <el-alert
          v-if="activeAccount?.dailyLossBreached"
          type="error"
          show-icon
          :closable="false"
          title="已触发账户日内亏损保护红线：所有运行中策略的有效权限已自动降级为「只平不开 (PAUSE_NEW)」，原有持仓止损与移盈管理不受影响。"
        />
        <el-alert
          v-else-if="!activeAccount"
          type="info"
          show-icon
          :closable="false"
          title="尚未收到本机 MT5 Bridge 心跳。点击右上角「接入指南」部署 AlpharsixBridgeEA.mq5，或打开「模拟器」立即体验。"
        />
        <el-alert
          v-else-if="!isOnline"
          type="warning"
          show-icon
          :closable="false"
          :title="`MT5 终端 ${activeAccount.accountId} 已失联（超过 ${cfg.heartbeatTimeoutSec || 12} 秒未收到心跳）。恢复后保持只平不开，等待在线重新授权。`"
        />
      </template>

      <!-- LEFT SIDEBAR: MARKET WATCH + NAVIGATOR -->
      <template #sidebar>
        <Mt5MarketWatchPane
          :strategies="strategies"
          :symbol-exposure="symbolExposure"
          :selected-symbol="posSymbolFilter"
          @select-symbol="onMarketWatchSelect"
        />
        <Mt5NavigatorPane
          :accounts="accounts"
          :selected-account-id="selectedAccountId"
          :strategies="strategies"
          :selected-magic="posStrategyFilter"
          :switching-id="switchingId"
          @select-account="onSelectAccount"
          @select-strategy="onNavigatorSelectStrategy"
          @add-strategy="openStrategyDialog(null)"
          @edit-strategy="openStrategyDialog"
          @switch-mode="onStrategyModeChange"
        />
      </template>

      <!-- CENTER MAIN VIEWPORT: STRATEGY MATRIX & EQUITY CHART -->
      <template #main>
        <div class="main-pane">
          <div class="main-tab-strip">
            <div class="main-tab-group">
              <button
                type="button"
                class="mt5-view-tab"
                :class="{ active: mainView === 'matrix' }"
                @click="mainView = 'matrix'"
              >
                策略开关矩阵 ({{ strategies.length }})
              </button>
              <button
                type="button"
                class="mt5-view-tab"
                :class="{ active: mainView === 'chart' }"
                @click="mainView = 'chart'"
              >
                日内净值曲线 ({{ equityCurve.length }})
              </button>
            </div>
            <div class="main-tab-actions">
              <template v-if="mainView === 'matrix'">
                <el-input
                  v-model="strategyKeyword"
                  size="small"
                  clearable
                  placeholder="筛选策略 / Magic / 品种"
                  style="width: 185px"
                />
                <el-button size="small" type="primary" @click="openStrategyDialog(null)">+ 新增映射</el-button>
              </template>
              <template v-else>
                <span class="mono sub-info">
                  今日已实现
                  <b :class="pnlClass(activeAccount?.todayRealizedPnl)">
                    {{ activeAccount ? fmtSignedMoney(activeAccount.todayRealizedPnl) : '--' }}
                  </b>
                  · 浮盈
                  <b :class="pnlClass(activeAccount?.floatingPnl)">
                    {{ activeAccount ? fmtSignedMoney(activeAccount.floatingPnl) : '--' }}
                  </b>
                </span>
              </template>
            </div>
          </div>

          <!-- MAIN VIEW 1: STRATEGY SWITCH MATRIX -->
          <div v-show="mainView === 'matrix'" class="main-body">
            <Mt5StrategyMatrixTable
              :strategies="filteredStrategies"
              :switching-id="switchingId"
              @switch-mode="onStrategyModeChange"
              @edit="openStrategyDialog"
              @delete="onDeleteStrategy"
            />
          </div>

          <!-- MAIN VIEW 2: INTRADAY EQUITY CURVE -->
          <div v-show="mainView === 'chart'" class="main-body chart-body">
            <div v-if="equityCurve.length === 0" class="empty-chart-box">
              <el-empty description="收到 MT5 实时心跳后将自动绘制当日浮动盈亏与累计盈亏曲线" :image-size="72" />
            </div>
            <div v-show="equityCurve.length > 0" ref="curveChartEl" class="equity-chart-box" />
          </div>
        </div>
      </template>

      <!-- BOTTOM TOOLBOX CONTENT -->
      <template #bottom>
        <Mt5ToolboxPane
          :toolbox-tab="toolboxTab"
          :filtered-positions="filteredPositions"
          :total-positions-count="positions.length"
          :strategies="strategies"
          :position-symbols="positionSymbols"
          :pos-strategy-filter="posStrategyFilter"
          :pos-symbol-filter="posSymbolFilter"
          :pos-side-filter="posSideFilter"
          :active-account="activeAccount"
          :currency="currency"
          :max-daily-loss-usd="cfg.maxDailyLossUsd"
          :symbol-exposure="symbolExposure"
          :closed-deals="closedDeals"
          :audit-log="auditLog"
          @update:pos-strategy-filter="(v: string) => (posStrategyFilter = v)"
          @update:pos-symbol-filter="(v: string) => (posSymbolFilter = v)"
          @update:pos-side-filter="(v: string) => (posSideFilter = v)"
        />
      </template>

      <!-- BOTTOM TOOLBOX TABS (MT5 STYLE AT BOTTOM) -->
      <template #bottom-tabs>
        <button
          type="button"
          class="mt5-bottom-tab"
          :class="{ active: toolboxTab === 'trade' }"
          @click="selectToolboxTab('trade')"
        >
          交易 ({{ positions.length }})
        </button>
        <button
          type="button"
          class="mt5-bottom-tab"
          :class="{ active: toolboxTab === 'exposure' }"
          @click="selectToolboxTab('exposure')"
        >
          敞口 ({{ symbolExposure.length }})
        </button>
        <button
          type="button"
          class="mt5-bottom-tab"
          :class="{ active: toolboxTab === 'history' }"
          @click="selectToolboxTab('history')"
        >
          历史 ({{ closedDeals.length }})
        </button>
        <button
          type="button"
          class="mt5-bottom-tab"
          :class="{ active: toolboxTab === 'journal' }"
          @click="selectToolboxTab('journal')"
        >
          日志 ({{ auditLog.length }})
        </button>
      </template>

      <!-- STATUS BAR -->
      <template #status-left>
        <span class="mono">配置 v{{ cfg.configVersion || 1 }}</span>
        <span v-if="activeAccount" class="mono">
          {{ activeAccount.broker || activeAccount.server }} · Bridge v{{ activeAccount.bridgeVersion || '1.0' }}
        </span>
        <span>仅控启停权限 · 零远程下单风险</span>
      </template>
      <template #status-right>
        <span class="mono">
          持仓 {{ activeAccount?.openPositionsCount ?? 0 }}单 / {{ Number(activeAccount?.totalLots || 0).toFixed(2) }}手
        </span>
        <span class="mono" :class="isOnline ? 'pnl-pos' : 'pnl-neg'">
          {{ isOnline ? '● Bridge 已连接' : '○ Bridge 未连接' }}
        </span>
      </template>
    </Mt5DockWorkspace>

    <!-- DIALOGS: STRATEGY MAPPING & GLOBAL RISK -->
    <Mt5TradingDialogs
      v-model:strategy-dialog-open="strategyDialogOpen"
      v-model:risk-dialog-open="riskDialogOpen"
      :editing-strategy-id="editingStrategyId"
      :strategy-form="strategyForm"
      :available-symbols="availableSymbols"
      :saving-strategy="savingStrategy"
      :risk-form="riskForm"
      :saving-global="savingGlobal"
      @submit-strategy="submitStrategyForm"
      @submit-risk="submitRiskForm"
    />

    <!-- DRAWER: MQL5 ZERO-DLL INTEGRATION GUIDE -->
    <Mt5GuideDrawer v-model="guideDrawerOpen" :snippet-data="snippetData" />
  </div>
</template>

<script setup lang="ts">
defineOptions({ name: 'Mt5TradingView' });
import { reportClientIssue } from '@/utils/diagnostics';
import { ref, reactive, computed, watch, onMounted, nextTick } from 'vue';
import type * as echarts from '@/utils/echarts';
import { ElMessage, ElMessageBox } from 'element-plus';
import { useAlpharsixStore } from '@/stores/alpharsixStore';
import { useThemeStore } from '@/stores/themeStore';
import { apiRequest, formatBjt } from '@/api/client';
import { useUrlTab } from '@/composables/useUrlTab';
import { useECharts } from '@/composables/useECharts';
import { usePolling } from '@/composables/usePolling';
import Mt5DockWorkspace from '@/components/mt5-terminal/Mt5DockWorkspace.vue';
import Mt5MarketWatchPane from '@/components/mt5-terminal/Mt5MarketWatchPane.vue';
import Mt5NavigatorPane from '@/components/mt5-terminal/Mt5NavigatorPane.vue';
import Mt5GuideDrawer, { type Mt5SnippetData } from '@/components/mt5/Mt5GuideDrawer.vue';
import Mt5StrategyMatrixTable from '@/components/mt5/Mt5StrategyMatrixTable.vue';
import Mt5ToolboxPane from '@/components/mt5/Mt5ToolboxPane.vue';
import Mt5TradingDialogs from '@/components/mt5/Mt5TradingDialogs.vue';
import {
  filterMt5Positions,
  filterMt5Strategies,
  fmtSignedMoney,
  modeLabel,
  pnlClass,
  toMt5ErrorMessage
} from '@/components/mt5/mt5Formatters';
import type {
  Mt5AuditEntry,
  Mt5ClosedDeal,
  Mt5EquityPoint,
  Mt5OpenPosition,
  Mt5RiskFormState,
  Mt5StrategyFormState,
  Mt5SymbolExposure,
  Mt5ToolboxTab,
  Mt5TradingAccount,
  Mt5TradingConfig,
  Mt5TradingOverview,
  Mt5TradingStrategy
} from '@/components/mt5/types';

const store = useAlpharsixStore();
const themeStore = useThemeStore();

const strategyKeyword = ref('');
const posStrategyFilter = ref('ALL');
const posSymbolFilter = ref('ALL');
const posSideFilter = ref('ALL');

const mainView = ref<'matrix' | 'chart'>('matrix');
const toolboxTab = ref<Mt5ToolboxTab>('trade');

const { activeTab } = useUrlTab(['control', 'deals', 'audit'] as const, 'control', (tab) => {
  applyUrlTab(tab);
});

function applyUrlTab(tab: string) {
  if (tab === 'deals') {
    mainView.value = 'chart';
    toolboxTab.value = 'history';
  } else if (tab === 'audit') {
    toolboxTab.value = 'journal';
  } else {
    mainView.value = 'matrix';
    toolboxTab.value = 'trade';
  }
}

function selectToolboxTab(tab: Mt5ToolboxTab) {
  toolboxTab.value = tab;
  if (tab === 'history') activeTab.value = 'deals';
  else if (tab === 'journal') activeTab.value = 'audit';
  else activeTab.value = 'control';
}

function onMarketWatchSelect(sym: string) {
  posSymbolFilter.value = sym;
  toolboxTab.value = 'trade';
}

function onNavigatorSelectStrategy(magic: string) {
  posStrategyFilter.value = magic;
  toolboxTab.value = 'trade';
}

const savingGlobal = ref(false);
const togglingMock = ref(false);
const switchingId = ref('');
const savingStrategy = ref(false);

const strategyDialogOpen = ref(false);
const editingStrategyId = ref<string | null>(null);
const riskDialogOpen = ref(false);
const guideDrawerOpen = ref(false);
const snippetData = ref<Mt5SnippetData | null>(null);

const curveChartEl = ref<HTMLElement | null>(null);

const strategyForm = reactive<Mt5StrategyFormState>({
  name: '',
  magicNumber: 1003,
  symbol: 'XAUUSD',
  accountId: '',
  desiredMode: 'ON',
  haltAutoPause: true,
  alpharsixTimeframe: 'H1',
  allowedAlpharsixs: ['HIGH_VOL_TREND', 'NORMAL_MOMENTUM'],
  dailyLossLimitUsd: 200,
  notes: ''
});

const riskForm = reactive<Mt5RiskFormState>({
  maxDailyLossUsd: 500,
  maxDailyLossPct: 0,
  autoPauseOnDailyLoss: true,
  heartbeatTimeoutSec: 12,
  bridgeToken: ''
});

const overview = computed<Mt5TradingOverview>(() => (store.mt5Overview as Mt5TradingOverview | null) || {});
const cfg = computed<Mt5TradingConfig>(() => overview.value.config || {});
const accounts = computed<Mt5TradingAccount[]>(() => overview.value.accounts || []);
const activeAccount = computed<Mt5TradingAccount | null>(() => overview.value.activeAccount || null);
const selectedAccountId = computed(() => store.mt5SelectedAccountId || activeAccount.value?.accountId || '');
const strategies = computed<Mt5TradingStrategy[]>(() => overview.value.strategies || []);
const positions = computed<Mt5OpenPosition[]>(() => overview.value.positions || []);
const symbolExposure = computed<Mt5SymbolExposure[]>(() => overview.value.symbolExposure || []);
const closedDeals = computed<Mt5ClosedDeal[]>(() => overview.value.closedDealsToday || []);
const equityCurve = computed<Mt5EquityPoint[]>(() => overview.value.equityCurve || []);
const auditLog = computed<Mt5AuditEntry[]>(() => overview.value.auditLog || []);

const isOnline = computed(() => Boolean(activeAccount.value?.online));
const globalMode = computed(() => cfg.value.globalMode || 'ON');
const mockEnabled = computed(() => Boolean(cfg.value.mockEnabled));
const currency = computed(() => activeAccount.value?.currency || 'USD');

const connStatusClass = computed(() => {
  if (!activeAccount.value) return 'conn-idle';
  return isOnline.value ? 'conn-online' : 'conn-offline';
});

const connStatusLabel = computed(() => {
  if (!activeAccount.value) return '等待 Bridge';
  const age = activeAccount.value.heartbeatAgeSec ?? -1;
  if (isOnline.value) return `在线 · ${age >= 0 ? `${age}s` : '实时'}`;
  return `失联 · ${age >= 0 ? `${age}s` : '超时'}`;
});

const availableSymbols = computed<string[]>(() => {
  const fromInst = (store.instruments || []).map((i) => i.symbol);
  const base = fromInst.length > 0 ? fromInst : ['XAUUSD', 'XAGUSD', 'EURUSD', 'GBPUSD', 'USDJPY', 'GBPJPY'];
  return Array.from(new Set(base));
});

const filteredStrategies = computed(() => filterMt5Strategies(strategies.value, strategyKeyword.value));

const positionSymbols = computed<string[]>(() =>
  Array.from(new Set(positions.value.map((p) => String(p.symbol || ''))))
);

const filteredPositions = computed(() =>
  filterMt5Positions(positions.value, posStrategyFilter.value, posSymbolFilter.value, posSideFilter.value)
);

async function onSelectAccount(accountId: string) {
  await store.refreshMt5Overview(accountId, false);
}

async function onGlobalModeChange(val: string | number | boolean | undefined, rearm = false) {
  const next = String(val);
  if (!rearm && next === globalMode.value) return;
  if (next === 'ON' || next === 'OFF') {
    try {
      await ElMessageBox.confirm(
        next === 'ON'
          ? '是否按当前策略配置为已同步的在线账户恢复开仓权限？'
          : '是否关闭所有策略的开仓权限？已有持仓保护继续执行。',
        next === 'ON' ? '确认授权开仓' : '确认全局关闭',
        { type: 'warning', confirmButtonText: '确认', cancelButtonText: '取消' }
      );
    } catch {
      return;
    }
  }
  savingGlobal.value = true;
  try {
    await store.updateMt5GlobalSettings({
      globalMode: next,
      reason: rearm ? '控制台确认已同步终端重新授权开仓' : `控制台将全局总开关切换为 ${next}`
    });
    ElMessage.success(`全局开关已更新为 ${modeLabel(next)}，等待 MT5 Bridge 1~2 秒内同步`);
  } catch (e: unknown) {
    ElMessage.error(`切换失败: ${toMt5ErrorMessage(e)}`);
  } finally {
    savingGlobal.value = false;
  }
}

async function onStrategyModeChange(row: Mt5TradingStrategy, nextMode: string) {
  if (nextMode === row.desiredMode) return;
  switchingId.value = row.strategyId;
  try {
    await store.setMt5StrategyMode(row.strategyId, nextMode, `切换 ${row.name} 为 ${nextMode}`);
    ElMessage.success(`已下发 ${row.name} (Magic ${row.magicNumber}) → ${nextMode}`);
  } catch (e: unknown) {
    ElMessage.error(`策略切换失败: ${toMt5ErrorMessage(e)}`);
  } finally {
    switchingId.value = '';
  }
}

function openStrategyDialog(row: Mt5TradingStrategy | null) {
  if (row) {
    editingStrategyId.value = row.strategyId;
    strategyForm.name = row.name || '';
    strategyForm.magicNumber = Number(row.magicNumber || 1001);
    strategyForm.symbol = row.symbol || 'XAUUSD';
    strategyForm.accountId = row.accountId || '';
    strategyForm.desiredMode = row.desiredMode || 'ON';
    strategyForm.haltAutoPause = row.haltAutoPause !== false;
    strategyForm.alpharsixTimeframe = row.alpharsixTimeframe || 'H1';
    strategyForm.allowedAlpharsixs = Array.isArray(row.allowedAlpharsixs) ? [...row.allowedAlpharsixs] : ['HIGH_VOL_TREND'];
    strategyForm.dailyLossLimitUsd = Number(row.dailyLossLimitUsd || 0);
    strategyForm.notes = row.notes || '';
  } else {
    editingStrategyId.value = null;
    const maxMagic = strategies.value.reduce((m, s) => Math.max(m, Number(s.magicNumber || 1000)), 1000);
    strategyForm.name = '';
    strategyForm.magicNumber = maxMagic + 1;
    strategyForm.symbol = 'XAUUSD';
    strategyForm.accountId = '';
    strategyForm.desiredMode = 'ON';
    strategyForm.haltAutoPause = true;
    strategyForm.alpharsixTimeframe = 'H1';
    strategyForm.allowedAlpharsixs = ['HIGH_VOL_TREND', 'NORMAL_MOMENTUM'];
    strategyForm.dailyLossLimitUsd = 200;
    strategyForm.notes = '';
  }
  strategyDialogOpen.value = true;
}

async function submitStrategyForm() {
  if (!strategyForm.name.trim()) {
    ElMessage.warning('请填写策略名称');
    return;
  }
  savingStrategy.value = true;
  try {
    await store.saveMt5Strategy({ ...strategyForm }, editingStrategyId.value || undefined);
    strategyDialogOpen.value = false;
    ElMessage.success(editingStrategyId.value ? '策略映射已更新' : '策略映射已新增');
  } catch (e: unknown) {
    ElMessage.error(`保存失败: ${toMt5ErrorMessage(e)}`);
  } finally {
    savingStrategy.value = false;
  }
}

async function onDeleteStrategy(row: Mt5TradingStrategy) {
  try {
    await ElMessageBox.confirm(
      `确认移除策略「${row.name}」(Magic ${row.magicNumber}) 的控制映射？不会影响 MT5 上已有的真实持仓。`,
      '移除策略确认',
      { type: 'warning', confirmButtonText: '确认移除', cancelButtonText: '取消' }
    );
  } catch {
    return;
  }
  try {
    await store.deleteMt5Strategy(row.strategyId);
    ElMessage.success('策略映射已移除');
  } catch (e: unknown) {
    ElMessage.error(`移除失败: ${toMt5ErrorMessage(e)}`);
  }
}

function openRiskDialog() {
  riskForm.maxDailyLossUsd = Number(cfg.value.maxDailyLossUsd ?? 500);
  riskForm.maxDailyLossPct = Number(cfg.value.maxDailyLossPct ?? 0);
  riskForm.autoPauseOnDailyLoss = cfg.value.autoPauseOnDailyLoss !== false;
  riskForm.heartbeatTimeoutSec = Number(cfg.value.heartbeatTimeoutSec ?? 12);
  riskForm.bridgeToken = '';
  riskDialogOpen.value = true;
}

async function submitRiskForm() {
  savingGlobal.value = true;
  try {
    const patch: Record<string, unknown> = {
      maxDailyLossUsd: riskForm.maxDailyLossUsd,
      maxDailyLossPct: riskForm.maxDailyLossPct,
      autoPauseOnDailyLoss: riskForm.autoPauseOnDailyLoss,
      heartbeatTimeoutSec: riskForm.heartbeatTimeoutSec,
      reason: '更新 MT5 全局风控与心跳参数'
    };
    if (riskForm.bridgeToken.trim()) {
      patch.bridgeToken = riskForm.bridgeToken.trim();
    }
    await store.updateMt5GlobalSettings(patch);
    riskDialogOpen.value = false;
    ElMessage.success('风控设置已保存并写入 mt5-strategies.yaml');
  } catch (e: unknown) {
    ElMessage.error(`保存失败: ${toMt5ErrorMessage(e)}`);
  } finally {
    savingGlobal.value = false;
  }
}

async function onToggleMock(enabled: boolean) {
  togglingMock.value = true;
  try {
    await store.toggleMt5Mock(enabled);
    ElMessage.success(enabled ? '已启动内置本地模拟 MT5 推流器' : '已关闭本地模拟推流器');
  } catch (e: unknown) {
    ElMessage.error(`操作失败: ${toMt5ErrorMessage(e)}`);
  } finally {
    togglingMock.value = false;
  }
}

async function openGuideDrawer() {
  guideDrawerOpen.value = true;
  try {
    snippetData.value = await apiRequest('/mt5/mql5-snippet');
  } catch (err: unknown) {
    reportClientIssue('Mt5TradingView:openGuideDrawer', err);
  }
}

function renderEquityChartOption(chart: echarts.ECharts) {
  if (equityCurve.value.length === 0) return;
  const dark = themeStore.isDark;
  const times = equityCurve.value.map((p) => formatBjt(p.utcMs).slice(6));
  const floatVals = equityCurve.value.map((p) => Number(p.floatingPnl || 0));
  const totalVals = equityCurve.value.map((p) => Number(p.totalDailyPnl || 0));

  chart.setOption({
    animation: false,
    tooltip: {
      trigger: 'axis',
      backgroundColor: dark ? 'rgba(28,28,30,0.94)' : 'rgba(255,255,255,0.96)',
      borderColor: dark ? 'rgba(255,255,255,0.12)' : 'rgba(0,0,0,0.1)',
      textStyle: { color: dark ? '#f5f5f7' : '#1d1d1f', fontSize: 12 }
    },
    legend: {
      top: 4,
      right: 10,
      textStyle: { color: dark ? '#a1a1a6' : '#6e6e73', fontSize: 11.5 }
    },
    grid: { left: 56, right: 20, top: 34, bottom: 26 },
    xAxis: {
      type: 'category',
      data: times,
      axisLine: { lineStyle: { color: dark ? 'rgba(255,255,255,0.14)' : 'rgba(0,0,0,0.14)' } },
      axisLabel: { color: dark ? '#8e8e93' : '#6e6e73', fontSize: 11 }
    },
    yAxis: {
      type: 'value',
      splitLine: { lineStyle: { color: dark ? 'rgba(255,255,255,0.06)' : 'rgba(0,0,0,0.06)' } },
      axisLabel: { color: dark ? '#8e8e93' : '#6e6e73', fontSize: 11, formatter: '{value}' }
    },
    series: [
      {
        name: `当日累计盈亏 (${currency.value})`,
        type: 'line',
        smooth: true,
        showSymbol: false,
        data: totalVals,
        lineStyle: { width: 2.2, color: dark ? '#0a84ff' : '#007aff' },
        areaStyle: { color: dark ? 'rgba(10,132,255,0.14)' : 'rgba(0,122,255,0.10)' }
      },
      {
        name: `当前浮动盈亏 (${currency.value})`,
        type: 'line',
        smooth: true,
        showSymbol: false,
        data: floatVals,
        lineStyle: { width: 1.8, color: dark ? '#30d158' : '#24a148', type: 'dashed' }
      }
    ]
  });
}

const { chart: equityChart, render: renderEquityChart, resize: resizeEquityChart, dispose: disposeEquityChart } =
  useECharts(curveChartEl, { onRender: renderEquityChartOption });

usePolling(
  async () => {
    if (!store.sseConnected && store.apiOnline) {
      await store.refreshMt5Overview(undefined, true);
    }
  },
  3000,
  { immediate: false, pauseWhenHidden: true, resumeImmediately: true }
);

watch([equityCurve, mainView], async () => {
  if (mainView.value === 'chart') {
    await nextTick();
    if (equityChart.value && curveChartEl.value && equityChart.value.getDom() !== curveChartEl.value) {
      disposeEquityChart();
    }
    if (equityCurve.value.length > 0) {
      renderEquityChart();
      resizeEquityChart();
    }
  }
});

onMounted(async () => {
  applyUrlTab(activeTab.value);
  await store.refreshMt5Overview(undefined, false);
  await nextTick();
  if (mainView.value === 'chart' && equityCurve.value.length > 0) {
    renderEquityChart();
  }
});
</script>

<style scoped>
.mt5-terminal-page {
  display: flex;
  flex-direction: column;
}

.conn-badge {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 3px 9px;
  border-radius: 999px;
  font-size: 11.5px;
  font-weight: 600;
}
.conn-online {
  background: var(--tint-green);
  color: var(--apple-green);
}
.conn-offline {
  background: var(--tint-red);
  color: var(--apple-red);
}
.conn-idle {
  background: var(--tint-gray);
  color: var(--text-secondary);
}
.conn-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: currentColor;
}
.conn-dot.pulsing {
  animation: pulseDot 1.8s infinite;
}
@keyframes pulseDot {
  0%, 100% { opacity: 1; }
  50% { opacity: 0.35; }
}

.toolbar-sep {
  width: 1px;
  height: 18px;
  background: var(--border-strong);
  margin: 0 2px;
}

.algo-switch-wrap {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}
.algo-lbl {
  font-size: 11.5px;
  font-weight: 600;
  color: var(--text-secondary);
}

.mock-toggle-pill {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 2px 8px;
  border-radius: 999px;
  background: var(--bg-subtle);
  border: 1px solid var(--border-hairline);
  font-size: 11.5px;
  color: var(--text-secondary);
}

.acc-opt-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.main-pane {
  display: flex;
  flex-direction: column;
  height: 100%;
  min-height: 0;
}

.main-tab-strip {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  height: 34px;
  padding: 0 10px;
  background: var(--bg-card-2);
  border-bottom: 1px solid var(--border-hairline);
  flex-shrink: 0;
}

.main-tab-group,
.main-tab-actions {
  display: flex;
  align-items: center;
  gap: 6px;
}

.mt5-view-tab {
  height: 26px;
  padding: 0 10px;
  border: 1px solid transparent;
  border-radius: 6px;
  background: transparent;
  color: var(--text-secondary);
  font-size: 12px;
  font-weight: 500;
  cursor: pointer;
  transition: background 0.12s, color 0.12s;
}
.mt5-view-tab:hover {
  background: var(--bg-hover);
  color: var(--text-primary);
}
.mt5-view-tab.active {
  background: var(--bg-card);
  border-color: var(--border-strong);
  color: var(--text-primary);
  font-weight: 600;
}

.main-body {
  flex: 1;
  min-height: 0;
  overflow: hidden;
}

.chart-body {
  display: flex;
  flex-direction: column;
  padding: 6px 10px;
}

.equity-chart-box {
  width: 100%;
  flex: 1;
  min-height: 180px;
}

.empty-chart-box {
  flex: 1;
  display: flex;
  align-items: center;
  justify-content: center;
}

.mt5-bottom-tab {
  height: 24px;
  padding: 0 11px;
  border: 1px solid transparent;
  border-radius: 5px;
  background: transparent;
  color: var(--text-secondary);
  font-size: 11.5px;
  font-weight: 500;
  cursor: pointer;
  transition: background 0.12s, color 0.12s;
}
.mt5-bottom-tab:hover {
  background: var(--bg-hover);
  color: var(--text-primary);
}
.mt5-bottom-tab.active {
  background: var(--bg-card);
  border-color: var(--border-strong);
  color: var(--apple-blue);
  font-weight: 600;
}

.pnl-pos {
  color: var(--apple-green);
}
.pnl-neg {
  color: var(--apple-red);
}
.pnl-flat {
  color: var(--text-secondary);
}

.sub-info {
  font-size: 11.5px;
  color: var(--text-secondary);
}

.mono {
  font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
  font-variant-numeric: tabular-nums;
}
</style>
