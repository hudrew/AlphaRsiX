<template>
  <el-container class="admin-container">
    <!-- MACOS SOURCE-LIST LEFT SIDEBAR -->
    <el-aside :width="collapsed ? '66px' : '236px'" class="admin-aside">
      <div class="aside-brand">
        <div class="brand-logo">AX</div>
        <div v-if="!collapsed" class="brand-meta">
          <div class="brand-title">AlphaRsiX</div>
          <div class="brand-sub">量化行情识别工作台</div>
        </div>
      </div>

      <nav class="aside-nav" aria-label="主导航">
        <div v-for="(grp, gIdx) in navGroups" :key="grp.key" class="nav-group">
          <div v-if="!collapsed" class="nav-group-label">{{ grp.label }}</div>
          <div v-else-if="gIdx > 0" class="nav-group-sep" />

          <el-tooltip
            v-for="item in grp.items"
            :key="item.path"
            :content="item.label"
            placement="right"
            :disabled="!collapsed"
          >
            <router-link
              :to="item.path"
              class="nav-item"
              :class="{ active: isActivePath(item.path), collapsed }"
            >
              <el-icon class="nav-icon"><component :is="item.icon" /></el-icon>
              <span v-if="!collapsed" class="nav-label">{{ item.label }}</span>
              <span
                v-if="!collapsed && item.badge && item.badge() > 0"
                class="nav-badge mono"
                :class="item.badgeTone || 'primary'"
              >
                {{ item.badge() > 99 ? '99+' : item.badge() }}
              </span>
              <span
                v-else-if="collapsed && item.badge && item.badge() > 0"
                class="nav-dot"
                :class="item.badgeTone || 'primary'"
              />
            </router-link>
          </el-tooltip>
        </div>
      </nav>

      <div class="aside-footer">
        <div class="aside-status-row">
          <span class="api-dot" :class="store.apiOnline ? 'up' : 'down'" />
          <span v-if="!collapsed" class="api-text">
            {{ store.apiOnline ? `API 在线 · Java ${store.sysStatus?.javaVersion}` : '离线静态模式' }}
          </span>
        </div>
        <div v-if="!collapsed" class="aside-clock mono">{{ utcClock }}</div>
      </div>
    </el-aside>

    <!-- RIGHT WORKSPACE -->
    <el-container class="right-shell">
      <el-header class="admin-header">
        <div class="hdr-left">
          <button class="icon-btn" :title="collapsed ? '展开侧边栏' : '收起侧边栏'" @click="collapsed = !collapsed">
            <el-icon><Expand v-if="collapsed" /><Fold v-else /></el-icon>
          </button>
          <el-breadcrumb separator="/">
            <el-breadcrumb-item>{{ route.meta.group || '工作台' }}</el-breadcrumb-item>
            <el-breadcrumb-item>{{ route.meta.title || '总览' }}</el-breadcrumb-item>
          </el-breadcrumb>
        </div>

        <div class="hdr-right">
          <!-- GROUP 1: UNIFIED LIVE & DATA SOURCE STATUS PILL + 1-CLICK SYNC -->
          <div class="status-cluster">
            <el-popover placement="bottom-end" :width="356" trigger="click">
              <template #reference>
                <button
                  class="stream-pill"
                  :class="`ds-${activeDsStatus}`"
                  title="点击切换 K 线数据源、自动刷新频率或排查健康"
                >
                  <span class="live-dot" :class="{ pulsing: store.livePollSec > 0 }" />
                  <span class="stream-state">{{ store.livePollSec > 0 ? 'LIVE' : '静态' }}</span>
                  <span class="stream-sep" />
                  <span class="ds-name">{{ activeDsShortName }}</span>
                  <span v-if="store.livePollSec > 0" class="stream-rate mono">{{ store.livePollSec }}s</span>
                </button>
              </template>

              <div class="ds-pop">
                <div class="ds-pop-hdr">
                  <div>
                    <div class="ds-pop-title">实时行情流与数据源</div>
                    <div class="ds-pop-sub">
                      当前: <b>{{ activeDsName }}</b>
                      <span v-if="activeDsLatency != null" class="mono"> · {{ activeDsLatency }}ms</span>
                    </div>
                  </div>
                  <el-button link type="primary" size="small" @click="router.push('/external-sources')">
                    管理中心 →
                  </el-button>
                </div>

                <div class="ds-pop-section">
                  <div class="ds-pop-lbl">自动轮询刷新</div>
                  <el-radio-group
                    :model-value="store.livePollSec"
                    size="small"
                    @change="(v: any) => store.setLivePollSec(Number(v))"
                  >
                    <el-radio-button :value="15">15s</el-radio-button>
                    <el-radio-button :value="30">30s</el-radio-button>
                    <el-radio-button :value="60">60s</el-radio-button>
                    <el-radio-button :value="0">暂停</el-radio-button>
                  </el-radio-group>
                </div>

                <div class="ds-pop-toggle">
                  <span>异常自动故障切换</span>
                  <el-switch
                    :model-value="autoSwitchOn"
                    size="small"
                    @change="(v: any) => store.toggleAutoSwitch(Boolean(v))"
                  />
                </div>

                <div class="ds-pop-list">
                  <div
                    v-for="src in enabledDataSources"
                    :key="src.id"
                    class="ds-pop-row"
                    :class="{ active: src.active }"
                  >
                    <div class="ds-pop-row-left">
                      <span class="ds-dot" :class="`dot-${src.health?.status || 'UNKNOWN'}`" />
                      <div>
                        <div class="ds-pop-row-name">
                          {{ src.name }}
                          <el-tag v-if="src.active" size="small" type="success" style="margin-left: 4px">活跃</el-tag>
                        </div>
                        <div class="ds-pop-row-meta mono">
                          P{{ src.priority }} · {{ src.type }}
                          <span v-if="src.health?.latencyMs != null"> · {{ src.health.latencyMs }}ms</span>
                        </div>
                      </div>
                    </div>
                    <el-button
                      v-if="!src.active"
                      size="small"
                      type="primary"
                      plain
                      :loading="store.switchingDataSource"
                      @click="store.switchDataSource(src.id, true)"
                    >
                      切换
                    </el-button>
                  </div>
                </div>

                <div class="ds-pop-foot">
                  <el-button
                    size="small"
                    :loading="store.checkingDataSources"
                    @click="store.runDataSourcesHealthCheck(true)"
                  >
                    排查健康
                  </el-button>
                  <el-button
                    size="small"
                    type="primary"
                    :loading="store.syncingLive"
                    @click="store.syncFreeApiNow()"
                  >
                    立即拉取 K 线
                  </el-button>
                </div>
              </div>
            </el-popover>

            <el-tooltip content="立即同步实时行情" placement="bottom">
              <button
                class="icon-btn sync-btn"
                :class="{ spinning: store.syncingLive }"
                :disabled="store.syncingLive"
                @click="store.syncFreeApiNow()"
              >
                <el-icon><Refresh /></el-icon>
              </button>
            </el-tooltip>
          </div>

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
              @click="router.push('/mt5-trading')"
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

          <!-- GROUP 2: RUN SELECTOR -->
          <el-select
            :model-value="replayRunId"
            placeholder="打开历史回放"
            size="small"
            class="run-select"
            @change="openReplay"
          >
            <el-option
              v-for="r in store.runs"
              :key="r.runId"
              :label="`${r.runId} (${(r.symbols || []).length}品种 · ${r.aiMode})`"
              :value="r.runId"
            />
          </el-select>

          <span class="hdr-sep" />

          <!-- GROUP 3: THEME, ALERTS, AI & PRIMARY ACTION -->
          <el-tooltip :content="themeStore.isDark ? '切换至霜白浅色模式' : '切换至深空石墨暗黑模式'" placement="bottom">
            <button class="icon-btn" @click="themeStore.toggleTheme()">
              <el-icon><Sunny v-if="themeStore.isDark" /><Moon v-else /></el-icon>
            </button>
          </el-tooltip>

          <el-tooltip content="实时技术指标提醒中心" placement="bottom">
            <button class="icon-btn badge-host" @click="openAlertDrawer">
              <el-icon><Bell /></el-icon>
              <span v-if="store.unreadAlertCount > 0" class="icon-badge mono">
                {{ store.unreadAlertCount > 99 ? '99+' : store.unreadAlertCount }}
              </span>
            </button>
          </el-tooltip>

          <button class="ai-pill-btn" @click="store.aiDrawerOpen = true">
            <span class="ai-spark">✦</span>
            <span>AI</span>
            <span class="ai-count mono">{{ store.totalAiCount }}</span>
          </button>

          <el-button type="primary" size="small" :icon="Plus" @click="openNewTask">新建回测</el-button>
        </div>
      </el-header>

      <el-main class="admin-main">
        <router-view />
      </el-main>
    </el-container>

    <!-- GLOBAL MODAL: SUBMIT NEW BACKTEST TASK -->
    <el-dialog v-model="store.newTaskDialogOpen" title="提交多品种全周期回测任务" width="620px">
      <el-form :model="taskForm" label-width="130px" label-position="top">
        <el-form-item label="选择回测品种（可多选）">
          <el-checkbox-group v-model="taskForm.symbols">
            <el-checkbox
              v-for="sym in allInstrumentSymbols"
              :key="sym"
              :label="sym"
              :value="sym"
            />
          </el-checkbox-group>
        </el-form-item>
        <div class="form-row-2">
          <el-form-item label="行情数据源">
            <el-select v-model="taskForm.sourceMode" style="width: 100%">
              <el-option label="内置多形态合成演示流 (Synthetic)" value="SYNTHETIC" />
              <el-option label="真实 MT5 Tick CSV (/data/ticks)" value="CSV" />
            </el-select>
          </el-form-item>
          <el-form-item label="AI 认知模式">
            <el-select v-model="taskForm.aiMode" style="width: 100%">
              <el-option label="mock (零外网确定性 Graph)" value="mock" />
              <el-option label="off (纯量化对照组)" value="off" />
              <el-option label="cache-only (仅命中缓存)" value="cache-only" />
              <el-option label="live (DashScope/OpenAI/Ollama)" value="live" />
            </el-select>
          </el-form-item>
          <el-form-item label="合成流模拟时长 (小时)">
            <el-input-number v-model="taskForm.demoHours" :min="4" :max="720" style="width: 100%" />
          </el-form-item>
          <el-form-item label="并行线程数 (--threads)">
            <el-input-number v-model="taskForm.threads" :min="1" :max="8" style="width: 100%" />
          </el-form-item>
        </div>
        <el-checkbox v-model="taskForm.exportFeatures">同时导出全周期特征明细 feature_snapshots.csv</el-checkbox>
      </el-form>
      <template #footer>
        <el-button @click="store.newTaskDialogOpen = false">取消</el-button>
        <el-button type="primary" :loading="submittingTask" @click="submitTask">立即提交后台执行</el-button>
      </template>
    </el-dialog>

    <!-- GLOBAL DRAWER: LIVE INDICATOR ALERTS -->
    <el-drawer v-model="store.alertDrawerOpen" title="实时技术指标提醒中心" size="460px">
      <div class="alert-pref-bar">
        <el-switch v-model="store.alertSoundEnabled" size="small" active-text="提示音" />
        <el-switch
          :model-value="store.desktopNotifyEnabled"
          size="small"
          active-text="桌面通知"
          @change="(v: any) => store.toggleDesktopNotify(Boolean(v))"
        />
        <el-button size="small" link type="primary" style="margin-left: auto" @click="goToAlertManager">
          提醒管理 →
        </el-button>
      </div>
      <div class="drawer-scope-note">
        <span v-if="store.alertConfig?.enabled === false" class="text-danger">提醒已暂停</span>
        <span v-else-if="store.alertConfig?.monitoredSymbols?.length">
          监控品种: {{ store.alertConfig.monitoredSymbols.join(', ') }}
        </span>
        <span v-else>监控范围: 全部品种</span>
      </div>
      <div class="drawer-filters">
        <el-select v-model="alertSymFilter" size="small" style="flex: 1">
          <el-option label="全部品种" value="ALL" />
          <el-option v-for="s in store.activeSymbols" :key="s" :label="s" :value="s" />
        </el-select>
        <el-select v-model="alertSevFilter" size="small" style="width: 115px">
          <el-option label="全部级别" value="ALL" />
          <el-option label="高优先级" value="HIGH" />
          <el-option label="中优先级" value="MEDIUM" />
          <el-option label="一般提示" value="INFO" />
        </el-select>
      </div>
      <div class="drawer-list">
        <el-empty v-if="filteredAlertList.length === 0" description="暂无符合条件的实时指标提醒" />
        <div
          v-for="sig in filteredAlertList.slice(0, 80)"
          :key="sig.alertId"
          class="alert-card"
          :class="`sev-${sig.severity}`"
          @click="jumpFromAlert(sig)"
        >
          <div class="ai-card-top">
            <div class="alert-card-title-row">
              <el-tag
                size="small"
                :type="sig.severity === 'HIGH' ? 'danger' : (sig.severity === 'MEDIUM' ? 'warning' : 'info')"
              >
                {{ sig.severity }}
              </el-tag>
              <b>{{ sig.title }}</b>
            </div>
            <el-tag v-if="sig.alpharsixAligned" size="small" type="success">顺势共振</el-tag>
          </div>
          <div class="ai-reason">{{ sig.message }}</div>
          <div class="ai-foot mono">
            {{ formatBjt(sig.utcTimestampMs) }} BJT · {{ sig.symbol }} {{ tfLabel(sig.timeframe) }} ·
            价格 {{ sig.triggerPrice }} · 点击看图 →
          </div>
        </div>
      </div>
    </el-drawer>

    <!-- GLOBAL DRAWER: AI INSIGHTS -->
    <el-drawer v-model="store.aiDrawerOpen" title="AI 认知研判与结构复盘" size="440px">
      <div class="drawer-filters">
        <el-select v-model="aiFilterSym" size="small" style="flex: 1">
          <el-option label="全部品种" value="ALL" />
          <el-option v-for="s in store.activeSymbols" :key="s" :label="s" :value="s" />
        </el-select>
        <el-select v-model="aiFilterTf" size="small" style="width: 120px">
          <el-option label="全部周期" value="ALL" />
          <el-option v-for="tf in TFS" :key="tf" :label="tfLabel(tf)" :value="tf" />
        </el-select>
      </div>
      <div class="drawer-list">
        <el-empty v-if="filteredAiList.length === 0" description="暂无符合条件的 AI 研判记录" />
        <div
          v-for="(item, idx) in filteredAiList.slice(0, 80)"
          :key="idx"
          class="ai-card"
          :class="{ veto: item.vetoRecommended }"
        >
          <div class="ai-card-top">
            <b>{{ item.symbol }} · {{ tfLabel(item.timeframe) }}</b>
            <el-tag :type="item.vetoRecommended ? 'warning' : 'success'" size="small">
              {{ item.vetoRecommended ? '灰区否决建议' : (item.agreeWithQuant ? '认同量化' : '结构修正') }}
            </el-tag>
          </div>
          <div class="ai-verdict">
            AI 判定: <b>{{ item.aiAlpharsix }}</b> ({{ DIR_ICON[item.aiDirection] || '—' }}) · 置信度 {{ Math.round(item.aiConfidence * 100) }}%
          </div>
          <div class="ai-tags">
            <span v-for="p in item.keyPatterns" :key="p" class="ai-pattern-pill">{{ p }}</span>
          </div>
          <div class="ai-reason">{{ item.reasoningSummary }}</div>
          <div class="ai-foot mono">
            {{ formatUtc(item.utcTimestampMs) }} UTC · {{ item.provider }}/{{ item.model }} ·
            {{ item.fromCache ? 'SHA256 缓存' : `${item.latencyMs}ms` }}
          </div>
        </div>
      </div>
    </el-drawer>

    <!-- GLOBAL MODAL: MARKDOWN REPORT PREVIEW -->
    <el-dialog v-model="store.reportDialogOpen" :title="store.reportTitle" width="880px">
      <pre class="code-block" style="max-height: 68vh">{{ store.reportMarkdown }}</pre>
    </el-dialog>
  </el-container>
</template>

<script setup lang="ts">
import { ref, reactive, computed, onMounted, onUnmounted } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { ElMessage } from 'element-plus';
import { Plus } from '@element-plus/icons-vue';
import { useAlpharsixStore } from '@/stores/alpharsixStore';
import { useThemeStore } from '@/stores/themeStore';
import { apiRequest, TFS, tfLabel, DIR_ICON, formatUtc, formatBjt } from '@/api/client';

const route = useRoute();
const router = useRouter();
const store = useAlpharsixStore();
const themeStore = useThemeStore();

const collapsed = ref(false);
const utcClock = ref('--:--:-- UTC');
const submittingTask = ref(false);
const aiFilterSym = ref('ALL');
const aiFilterTf = ref('ALL');
const alertSymFilter = ref('ALL');
const alertSevFilter = ref('ALL');

interface NavItem {
  path: string;
  label: string;
  icon: string;
  badge?: () => number;
  badgeTone?: 'danger' | 'primary';
}

const navGroups: Array<{ key: string; label: string; items: NavItem[] }> = [
  {
    key: 'monitor',
    label: '工作台与监控',
    items: [
      { path: '/dashboard', label: '工作台总览', icon: 'Odometer' },
      { path: '/mt5-trading', label: 'MT5 策略与实盘盈亏', icon: 'SwitchButton', badge: () => store.mt5OpenPositionsCount, badgeTone: 'primary' },
      { path: '/mt5-backtest', label: 'MT5 策略回测与存档', icon: 'Cpu', badge: () => store.mt5BtRunningCount, badgeTone: 'primary' },
      { path: '/intel', label: '盘前瞻与宏观情报', icon: 'Compass' },
      { path: '/matrix', label: '全景状态矩阵', icon: 'Grid' },
      { path: '/chart', label: '全周期 K 线复盘', icon: 'TrendCharts' },
      { path: '/indicators', label: '技术指标雷达', icon: 'DataLine' },
      { path: '/calendar', label: '财经日历与大事件', icon: 'Calendar', badge: () => store.imminent24hGoldCount, badgeTone: 'danger' },
      { path: '/alerts', label: '消息提醒管理', icon: 'Bell', badge: () => store.unreadAlertCount, badgeTone: 'danger' },
      { path: '/scorecard', label: '评估与红线中心', icon: 'DataAnalysis' },
    ],
  },
  {
    key: 'data',
    label: '任务与数据',
    items: [
      { path: '/research', label: 'Alpha 研究中心', icon: 'DataAnalysis' },
      { path: '/tasks', label: '回测任务与批次', icon: 'VideoPlay', badge: () => store.runningTaskCount, badgeTone: 'primary' },
      { path: '/data', label: '数据文件管理', icon: 'FolderOpened' },
    ],
  },
  {
    key: 'config',
    label: '引擎与策略配置',
    items: [
      { path: '/external-sources', label: '外部接口与数据源', icon: 'Connection' },
      { path: '/instruments', label: '品种规格管理', icon: 'Coin' },
      { path: '/engine-config', label: '三层参数配置', icon: 'Setting' },
      { path: '/ai-center', label: 'AI 认知与审计', icon: 'MagicStick' },
    ],
  },
  {
    key: 'ops',
    label: '系统运维',
    items: [
      { path: '/system', label: '系统运行监控', icon: 'Monitor' },
    ],
  },
];

function isActivePath(path: string) {
  return route.path === path;
}

const taskForm = reactive({
  symbols: ['XAUUSD', 'EURUSD', 'USDJPY', 'GBPJPY'],
  sourceMode: 'SYNTHETIC',
  aiMode: 'mock',
  demoHours: 48,
  threads: 4,
  exportFeatures: false
});

const replayRunId = computed(() => route.name === 'run-replay' ? String(route.params.runId) : '');
const activeDs = computed(() => store.dataSourcesState?.activeSource || store.sysStatus?.activeKlineSource || null);
const activeDsName = computed(() => activeDs.value?.name || 'Yahoo Finance 主节点');
const activeDsShortName = computed(() => {
  const n = activeDsName.value;
  return n.length > 13 ? n.slice(0, 13) + '…' : n;
});
const activeDsStatus = computed(() => String(activeDs.value?.status || 'UNKNOWN').toLowerCase());
const activeDsLatency = computed(() => activeDs.value?.latencyMs ?? null);
const autoSwitchOn = computed(() =>
  store.dataSourcesState
    ? Boolean(store.dataSourcesState.autoSwitchEnabled)
    : Boolean(store.sysStatus?.activeKlineSource?.autoSwitchEnabled ?? true)
);
const enabledDataSources = computed<any[]>(() =>
  (store.dataSourcesState?.sources || []).filter((s: any) => s.enabled)
);
const allInstrumentSymbols = computed(() =>
  store.instruments.length > 0
    ? store.instruments.map((i: any) => i.symbol)
    : ['XAUUSD', 'EURUSD', 'USDJPY', 'GBPJPY']
);

const filteredAlertList = computed(() =>
  store.activeLiveAlerts.filter((a) => {
    if (alertSymFilter.value !== 'ALL' && a.symbol !== alertSymFilter.value) return false;
    if (alertSevFilter.value !== 'ALL' && a.severity !== alertSevFilter.value) return false;
    return true;
  })
);

function openAlertDrawer() {
  store.alertDrawerOpen = true;
  store.markAlertsRead();
}

function goToAlertManager() {
  store.alertDrawerOpen = false;
  router.push('/alerts');
}

function jumpFromAlert(sig: any) {
  store.selectedChartSymbol = sig.symbol;
  store.selectedChartTf = sig.timeframe;
  store.alertDrawerOpen = false;
  router.push('/chart');
}

const filteredAiList = computed(() => {
  let rows: any[] = [];
  for (const [sym, list] of Object.entries(store.allAiAssessments)) {
    if (aiFilterSym.value === 'ALL' || aiFilterSym.value === sym) {
      rows = rows.concat(list);
    }
  }
  if (aiFilterTf.value !== 'ALL') {
    rows = rows.filter((x) => x.timeframe === aiFilterTf.value);
  }
  return rows.sort((a, b) => b.utcTimestampMs - a.utcTimestampMs);
});

let clockTimer: number | null = null;
onMounted(() => {
  store.bootstrap();
  const updateClock = () => {
    utcClock.value = new Date().toISOString().slice(11, 19) + ' UTC';
  };
  updateClock();
  clockTimer = window.setInterval(updateClock, 1000);
});
onUnmounted(() => {
  if (clockTimer) clearInterval(clockTimer);
  store.dispose();
});

function openReplay(runId: string) {
  if (runId) void router.push({ name: 'run-replay', params: { runId } });
}

function openNewTask() {
  store.newTaskDialogOpen = true;
}

async function submitTask() {
  if (taskForm.symbols.length === 0) {
    ElMessage.warning('请至少选择一个品种');
    return;
  }
  submittingTask.value = true;
  try {
    const res = await apiRequest('/tasks', 'POST', { ...taskForm });
    ElMessage.success(`已提交后台回测任务 ${res.taskId}`);
    store.newTaskDialogOpen = false;
    store.markTasksSubmitted();
    await store.refreshRunsAndTasks();
    router.push('/tasks');
  } catch (e: any) {
    ElMessage.error(`提交失败: ${e.message}`);
  } finally {
    submittingTask.value = false;
  }
}
</script>

<style scoped>
.admin-container {
  height: 100vh;
  width: 100vw;
  overflow: hidden;
  background: var(--bg-canvas);
}

/* macOS Translucent Source-List Sidebar */
.admin-aside {
  background: var(--bg-sidebar);
  backdrop-filter: var(--blur-vibrancy);
  -webkit-backdrop-filter: var(--blur-vibrancy);
  border-right: 1px solid var(--border-hairline);
  display: flex;
  flex-direction: column;
  transition: width 0.22s cubic-bezier(0.25, 0.8, 0.25, 1), background-color 0.2s ease;
  user-select: none;
}

.aside-brand {
  height: 54px;
  padding: 0 15px;
  display: flex;
  align-items: center;
  gap: 11px;
  flex-shrink: 0;
}

.brand-logo {
  width: 32px;
  height: 32px;
  border-radius: 9px;
  flex-shrink: 0;
  background: linear-gradient(145deg, var(--apple-blue), var(--apple-indigo));
  color: #ffffff;
  font-weight: 700;
  font-size: 12.5px;
  letter-spacing: -0.02em;
  display: flex;
  align-items: center;
  justify-content: center;
  box-shadow: 0 2px 8px rgba(10, 132, 255, 0.30);
}

.brand-meta {
  min-width: 0;
}

.brand-title {
  font-size: 13.5px;
  font-weight: 600;
  letter-spacing: -0.015em;
  color: var(--text-primary);
  white-space: nowrap;
}

.brand-sub {
  font-size: 11px;
  color: var(--text-tertiary);
  white-space: nowrap;
  margin-top: 1px;
}

/* Flat macOS Grouped Navigation */
.aside-nav {
  flex: 1;
  overflow-y: auto;
  padding: 6px 10px 12px;
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.nav-group {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.nav-group-label {
  padding: 2px 10px 4px;
  font-size: 11px;
  font-weight: 600;
  letter-spacing: 0.02em;
  color: var(--text-tertiary);
  white-space: nowrap;
}

.nav-group-sep {
  height: 1px;
  margin: 4px 10px 6px;
  background: var(--border-hairline);
}

.nav-item {
  position: relative;
  display: flex;
  align-items: center;
  gap: 9px;
  height: 34px;
  padding: 0 10px;
  border-radius: 9px;
  color: var(--text-secondary);
  text-decoration: none;
  font-size: 13px;
  font-weight: 500;
  letter-spacing: -0.005em;
  transition: background-color 0.14s ease, color 0.14s ease;
}

.nav-item.collapsed {
  justify-content: center;
  padding: 0;
}

.nav-item:hover {
  background: var(--bg-hover);
  color: var(--text-primary);
}

.nav-item.active {
  background: var(--bg-active);
  color: var(--apple-blue);
  font-weight: 600;
}

.nav-icon {
  font-size: 15px;
  flex-shrink: 0;
}

.nav-label {
  flex: 1;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.nav-badge {
  font-size: 10.5px;
  font-weight: 600;
  line-height: 1;
  padding: 3px 6px;
  border-radius: 999px;
}

.nav-badge.danger {
  background: var(--tint-red);
  color: var(--apple-red);
}

.nav-badge.primary {
  background: var(--tint-blue);
  color: var(--apple-blue);
}

.nav-dot {
  position: absolute;
  top: 7px;
  right: 10px;
  width: 6px;
  height: 6px;
  border-radius: 50%;
}

.nav-dot.danger { background: var(--apple-red); }
.nav-dot.primary { background: var(--apple-blue); }

.aside-footer {
  padding: 10px 14px 12px;
  border-top: 1px solid var(--border-hairline);
  display: flex;
  flex-direction: column;
  gap: 4px;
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

.api-dot.down {
  background: var(--apple-red);
}

.api-text {
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

/* Right Workspace & Translucent macOS Toolbar */
.right-shell {
  min-width: 0;
  display: flex;
  flex-direction: column;
  background: var(--bg-canvas);
}

.admin-header {
  height: 54px;
  background: var(--bg-toolbar);
  backdrop-filter: var(--blur-vibrancy);
  -webkit-backdrop-filter: var(--blur-vibrancy);
  border-bottom: 1px solid var(--border-hairline);
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 0 18px;
  z-index: 20;
}

.hdr-left {
  display: flex;
  align-items: center;
  gap: 10px;
  min-width: 0;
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

.icon-btn:active {
  transform: scale(0.95);
}

.sync-btn.spinning .el-icon {
  animation: spin360 0.9s linear infinite;
}

@keyframes spin360 {
  from { transform: rotate(0deg); }
  to { transform: rotate(360deg); }
}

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

/* Unified Stream Status Pill */
.status-cluster {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}

.stream-pill {
  height: 30px;
  display: inline-flex;
  align-items: center;
  gap: 7px;
  padding: 0 11px;
  border-radius: 999px;
  background: var(--bg-subtle);
  border: 1px solid var(--border-hairline);
  color: var(--text-primary);
  font-size: 12px;
  cursor: pointer;
  transition: background-color 0.15s ease, border-color 0.15s ease;
}

.stream-pill:hover {
  background: var(--bg-hover);
  border-color: var(--border-strong);
}

.stream-pill.ds-healthy { border-color: var(--tint-green-border); }
.stream-pill.ds-degraded { border-color: var(--tint-orange-border); }
.stream-pill.ds-unhealthy { border-color: var(--tint-red-border); }

.live-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--text-tertiary);
  flex-shrink: 0;
}

.live-dot.pulsing {
  background: var(--apple-green);
  box-shadow: 0 0 8px var(--tint-green-border);
  animation: livePulse 1.8s ease-in-out infinite;
}

@keyframes livePulse {
  0%, 100% { opacity: 1; transform: scale(1); }
  50% { opacity: 0.4; transform: scale(0.84); }
}

.stream-state {
  font-size: 11px;
  font-weight: 700;
  letter-spacing: 0.03em;
  color: var(--apple-green);
}

.stream-sep {
  width: 1px;
  height: 12px;
  background: var(--border-color);
}

.ds-name {
  font-weight: 500;
  max-width: 118px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  color: var(--text-primary);
}

.stream-rate {
  font-size: 10.5px;
  color: var(--text-tertiary);
}

.run-select {
  width: 205px;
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

.ai-pill-btn:hover {
  filter: brightness(1.1);
}

.ai-pill-btn:active {
  transform: scale(0.97);
}

.ai-spark {
  font-size: 12px;
}

.ai-count {
  font-size: 11px;
  opacity: 0.85;
}

.admin-main {
  background: var(--bg-canvas);
  padding: 18px 22px;
  overflow-y: auto;
}

/* Popover & Drawer Internals */
.ds-pop { display: flex; flex-direction: column; gap: 11px; }
.ds-pop-hdr {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  border-bottom: 1px solid var(--border-hairline);
  padding-bottom: 9px;
}
.ds-pop-title { font-weight: 600; font-size: 13.5px; color: var(--text-primary); }
.ds-pop-sub { font-size: 11.5px; color: var(--text-secondary); margin-top: 2px; }
.ds-pop-section {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
}
.ds-pop-lbl { font-size: 12px; color: var(--text-secondary); font-weight: 500; }
.ds-pop-toggle {
  display: flex;
  justify-content: space-between;
  align-items: center;
  padding: 8px 10px;
  border-radius: 10px;
  background: var(--bg-subtle);
  border: 1px solid var(--border-hairline);
  font-size: 12px;
  color: var(--text-primary);
}
.ds-pop-list { display: flex; flex-direction: column; gap: 6px; max-height: 220px; overflow-y: auto; }
.ds-pop-row {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
  padding: 8px 10px;
  border-radius: 10px;
  background: var(--bg-subtle);
  border: 1px solid var(--border-hairline);
}
.ds-pop-row.active {
  border-color: var(--tint-green-border);
  background: var(--tint-green);
}
.ds-pop-row-left { display: flex; align-items: center; gap: 8px; min-width: 0; }
.ds-dot { width: 7px; height: 7px; border-radius: 50%; flex-shrink: 0; background: var(--text-tertiary); }
.dot-HEALTHY { background: var(--apple-green); box-shadow: 0 0 6px var(--tint-green-border); }
.dot-DEGRADED { background: var(--apple-orange); }
.dot-UNHEALTHY { background: var(--apple-red); box-shadow: 0 0 6px var(--tint-red-border); }
.dot-DISABLED { background: var(--text-tertiary); }
.ds-pop-row-name { font-size: 12.5px; font-weight: 600; color: var(--text-primary); }
.ds-pop-row-meta { font-size: 10.5px; color: var(--text-secondary); }
.ds-pop-foot {
  display: flex;
  justify-content: space-between;
  gap: 8px;
  padding-top: 8px;
  border-top: 1px solid var(--border-hairline);
}

.form-row-2 { display: grid; grid-template-columns: 1fr 1fr; gap: 12px; }
.drawer-filters { display: flex; gap: 8px; margin-bottom: 12px; }
.drawer-list { display: flex; flex-direction: column; gap: 10px; }
.text-danger { color: var(--apple-red); font-weight: 600; }

.ai-card {
  background: var(--bg-card);
  border: 1px solid var(--border-hairline);
  border-radius: 12px;
  padding: 12px 14px;
}
.ai-card.veto { border-color: var(--tint-orange-border); }
.ai-card-top { display: flex; justify-content: space-between; align-items: center; gap: 8px; margin-bottom: 6px; }
.ai-verdict { font-size: 12.5px; color: var(--text-primary); margin-bottom: 6px; }
.ai-tags { display: flex; gap: 6px; flex-wrap: wrap; margin-bottom: 6px; }
.ai-pattern-pill {
  font-size: 11px;
  font-weight: 600;
  padding: 2px 8px;
  border-radius: 6px;
  background: var(--tint-purple);
  color: var(--apple-purple);
  border: 1px solid var(--tint-purple-border);
}
.ai-reason { font-size: 12.5px; color: var(--text-secondary); line-height: 1.5; }
.ai-foot { font-size: 10.5px; color: var(--text-tertiary); margin-top: 7px; }

.alert-pref-bar {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-bottom: 10px;
  padding-bottom: 10px;
  border-bottom: 1px solid var(--border-hairline);
}
.drawer-scope-note { font-size: 11.5px; color: var(--text-secondary); margin-bottom: 10px; }
.alert-card {
  background: var(--bg-card);
  border: 1px solid var(--border-hairline);
  border-left: 3px solid var(--apple-blue);
  border-radius: 11px;
  padding: 10px 13px;
  cursor: pointer;
  transition: border-color 0.14s ease, background-color 0.14s ease, transform 0.12s ease;
}
.alert-card:hover {
  background: var(--bg-hover);
  border-color: var(--border-strong);
  transform: translateY(-1px);
}
.alert-card.sev-HIGH { border-left-color: var(--apple-red); }
.alert-card.sev-MEDIUM { border-left-color: var(--apple-orange); }
.alert-card-title-row { display: flex; align-items: center; gap: 7px; color: var(--text-primary); }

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
.mt5-mini-pill:hover {
  background: var(--bg-hover);
  border-color: var(--border-strong);
}
.mt5-mini-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--apple-green);
}
.mt5-mini-pill.offline {
  border-color: var(--tint-red-border);
  background: var(--tint-red);
}
.mt5-mini-pill.offline .mt5-mini-dot { background: var(--apple-red); }
.mt5-mini-sep {
  width: 1px;
  height: 11px;
  background: var(--border-strong);
}
.mt5-mini-pill.pos .mt5-mini-pnl { color: var(--apple-green); }
.mt5-mini-pill.neg .mt5-mini-pnl { color: var(--apple-red); }
</style>
