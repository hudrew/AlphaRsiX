<template>
  <div class="page-section">
    <AdminPageHeader
      title="工作台总览"
      subtitle="多品种全 8 周期行情监控、MT5 实盘风控与离线评估运行态势驾驶舱"
      icon="Odometer"
    >
      <template #tags>
        <el-tag size="small" :type="store.apiOnline ? 'success' : 'warning'" effect="plain">
          {{ store.apiOnline ? '控制面在线' : '离线模式' }}
        </el-tag>
        <el-tag v-if="store.manifest?.runId" size="small" type="info" effect="plain" class="mono">
          {{ store.manifest.runId }}
        </el-tag>
      </template>
      <template #actions>
        <el-button size="small" :loading="store.syncingLive" @click="store.syncFreeApiNow()">
          立即同步行情
        </el-button>
        <el-button size="small" @click="router.push({ path: '/mt5-backtest', query: { tab: 'runner' } })">
          新建 MT5 回测
        </el-button>
        <el-button size="small" type="primary" @click="store.newTaskDialogOpen = true">
          新建引擎回测
        </el-button>
      </template>
    </AdminPageHeader>

    <!-- 1. TOP 4 CLICKABLE OPERATIONAL KPI CARDS -->
    <div class="kpi-grid kpi-grid-4">
      <div class="kpi-box kpi-clickable" @click="router.push({ path: '/external-sources', query: { tab: 'kline' } })">
        <div class="kpi-head-row">
          <span class="kpi-label">系统与数据链路健康</span>
          <el-tag size="small" :type="dsHealthTagType" effect="plain">{{ dsHealthLabel }}</el-tag>
        </div>
        <div class="kpi-val kpi-val-sm">{{ activeDsName }}</div>
        <div class="kpi-sub">
          API {{ store.apiOnline ? '在线' : '离线' }} · 运行品种 {{ symbols.length }} / {{ store.sysStatus?.instrumentCount ?? 12 }} · 点击排查 →
        </div>
      </div>

      <div class="kpi-box kpi-clickable" @click="router.push({ path: '/mt5-trading', query: { tab: 'control' } })">
        <div class="kpi-head-row">
          <span class="kpi-label">MT5 实盘概览</span>
          <el-tag size="small" :type="store.mt5Online ? 'success' : 'info'" effect="plain">
            {{ store.mt5ActiveAccount ? (store.mt5Online ? '桥接在线' : '桥接失联') : '未绑定账户' }}
          </el-tag>
        </div>
        <div class="kpi-val mono" :class="mt5PnlClass">
          {{ store.mt5ActiveAccount ? `${store.mt5FloatingPnl >= 0 ? '+' : ''}${store.mt5FloatingPnl.toFixed(2)}` : '--' }}
        </div>
        <div class="kpi-sub">
          当前持仓 {{ store.mt5OpenPositionsCount }} 单 · 活跃回测 {{ store.mt5BtRunningCount }} 任务 · 进入控制 →
        </div>
      </div>

      <div class="kpi-box kpi-clickable" @click="router.push({ path: '/alerts', query: { tab: 'history' } })">
        <div class="kpi-head-row">
          <span class="kpi-label">待处理提醒与告警</span>
          <el-tag size="small" :type="highAlertCount > 0 ? 'danger' : 'success'" effect="plain">
            HIGH {{ highAlertCount }}
          </el-tag>
        </div>
        <div class="kpi-val mono">
          {{ store.unreadAlertCount }}
          <span class="kpi-val-muted">/ {{ store.activeLiveAlerts.length }} 条</span>
        </div>
        <div class="kpi-sub">
          实时流未读提醒 · AI 认知复核 {{ store.totalAiCount }} 条 · 进入处置 →
        </div>
      </div>

      <div class="kpi-box kpi-clickable" @click="router.push({ path: '/calendar', query: { tab: 'calendar' } })">
        <div class="kpi-head-row">
          <span class="kpi-label">24h 高危财经事件</span>
          <el-tag size="small" :type="store.imminent24hGoldCount > 0 ? 'danger' : 'info'" effect="plain">
            {{ store.imminent24hGoldCount }} 个
          </el-tag>
        </div>
        <div class="kpi-val kpi-val-sm" :title="nextEvent?.eventName || ''">
          {{ nextEvent ? nextEvent.eventName : '未来 24h 无高危事件' }}
        </div>
        <div class="kpi-sub mono">
          {{ nextEvent ? `${formatBjt(nextEvent.eventUtcMs)} BJT (${nextEventCountdown})` : '点击进入财经日历同步 →' }}
        </div>
      </div>
    </div>

    <!-- 2. MIDDLE 2-COLUMN OPERATIONAL SUMMARY -->
    <div class="grid-2">
      <!-- Left: Top-3 High-Clarity Opportunities + Active Symbols Overview -->
      <el-card shadow="never">
        <template #header>
          <div class="card-hdr">
            <span class="card-hdr-title">活跃品种与高清晰度机会</span>
            <div class="hdr-btn-group">
              <el-button size="small" @click="router.push({ path: '/matrix', query: { tab: 'radar' } })">
                机会雷达 →
              </el-button>
              <el-button size="small" type="primary" @click="router.push({ path: '/matrix', query: { tab: 'matrix' } })">
                全景矩阵 →
              </el-button>
            </div>
          </div>
        </template>

        <div v-if="topOpportunities.length > 0" class="opp-strip">
          <div
            v-for="opp in topOpportunities"
            :key="opp.symbol"
            class="opp-chip"
            @click="jumpChart(opp.symbol)"
          >
            <div class="opp-chip-top">
              <b class="mono">{{ opp.symbol }}</b>
              <el-tag size="small" :type="opp.direction === 'BULLISH' ? 'success' : (opp.direction === 'BEARISH' ? 'danger' : 'info')" effect="plain">
                {{ opp.direction === 'BULLISH' ? '偏多' : (opp.direction === 'BEARISH' ? '偏空' : '中性') }}
              </el-tag>
            </div>
            <div class="opp-chip-sub">
              清晰度 <b class="mono">{{ opp.clarityScore ?? '--' }}</b> · {{ opp.headline || opp.alpharsix || '多周期共振' }}
            </div>
          </div>
        </div>

        <el-table :data="symbols" stripe size="small" empty-text="尚未生成活跃回测批次，可点击右上角「新建引擎回测」">
          <el-table-column prop="symbol" label="品种" width="95">
            <template #default="{ row }"><b class="mono">{{ row.symbol }}</b></template>
          </el-table-column>
          <el-table-column prop="profile" label="波动画像" min-width="135">
            <template #default="{ row }"><el-tag size="small" effect="plain">{{ row.profile }}</el-tag></template>
          </el-table-column>
          <el-table-column prop="totalEvents" label="切态事件" width="88" align="right" />
          <el-table-column prop="aiAssessmentsCount" label="AI 复核" width="80" align="right" />
          <el-table-column label="快捷操作" width="165" align="right">
            <template #default="{ row }">
              <el-button link type="primary" size="small" @click="jumpChart(row.symbol)">K线</el-button>
              <el-button link type="success" size="small" @click="jumpScore(row.symbol)">评估</el-button>
              <el-button link type="info" size="small" @click="store.openReport('active', row.symbol)">报告</el-button>
            </template>
          </el-table-column>
        </el-table>
      </el-card>

      <!-- Right: Latest Briefing Digest Card + Top-5 Upcoming High-Impact Events -->
      <div class="right-col-stack">
        <el-card shadow="never">
          <template #header>
            <div class="card-hdr">
              <div class="hdr-title-group">
                <span class="card-hdr-title">最新盘前瞻结论摘要</span>
                <el-tag v-if="latestBrief?.sessionLabel" size="small" effect="plain">
                  {{ latestBrief.sessionLabel }}
                </el-tag>
              </div>
              <el-button size="small" type="primary" plain @click="router.push({ path: '/intel', query: { tab: 'briefing' } })">
                进入完整作战计划 →
              </el-button>
            </div>
          </template>

          <div v-if="latestBrief" class="brief-digest">
            <div class="bd-head">
              <span class="bd-sym mono">{{ latestBrief.symbol || 'XAUUSD' }}</span>
              <el-tag
                size="small"
                :type="briefDirectionTagType"
                effect="dark"
              >
                {{ latestBrief.biasLabel || latestBrief.direction || '中性观望' }}
              </el-tag>
              <span v-if="latestBrief.generatedAtUtcMs" class="bd-time mono">
                {{ formatBjt(latestBrief.generatedAtUtcMs) }} BJT
              </span>
            </div>
            <div class="bd-title">{{ latestBrief.headline || latestBrief.title || '三盘前瞻已生成' }}</div>
            <div class="bd-summary">
              {{ latestBrief.executiveSummary || latestBrief.summary || latestBrief.riskNote || '点击右侧查看完整关键点位、情景推演与风控提示。' }}
            </div>
          </div>
          <el-empty v-else :image-size="48" description="尚未生成盘前简报，前往「盘前与宏观」一键生成" />
        </el-card>

        <el-card shadow="never">
          <template #header>
            <div class="card-hdr">
              <div class="hdr-title-group">
                <span class="card-hdr-title">近期重点财经事件 Top-5</span>
                <el-tag v-if="store.imminent24hGoldCount > 0" type="danger" size="small" effect="plain">
                  24h 内 {{ store.imminent24hGoldCount }} 个
                </el-tag>
              </div>
              <el-button size="small" @click="router.push({ path: '/calendar', query: { tab: 'calendar' } })">
                财经日历 →
              </el-button>
            </div>
          </template>
          <el-table
            :data="store.upcomingGoldEvents.slice(0, 5)"
            stripe
            size="small"
            empty-text="暂无即将到来的重点财经事件"
          >
            <el-table-column label="北京时间" width="138">
              <template #default="{ row }"><code class="mono">{{ formatBjt(row.eventUtcMs) }}</code></template>
            </el-table-column>
            <el-table-column label="级别" width="76">
              <template #default="{ row }">
                <el-tag size="small" effect="plain" :type="row.importance === 'HIGH' ? 'danger' : 'warning'">
                  {{ row.importance }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column prop="eventName" label="事件名称" min-width="180" show-overflow-tooltip />
            <el-table-column label="前值 / 预期" width="128" align="right">
              <template #default="{ row }">
                <span class="mono">{{ row.previous || '--' }} / <b class="forecast-val">{{ row.forecast || '--' }}</b></span>
              </template>
            </el-table-column>
          </el-table>
        </el-card>
      </div>
    </div>

    <!-- 3. BOTTOM ROW: RECENT TASKS QUEUE + QUICK OPERATIONS -->
    <div class="grid-bottom">
      <el-card shadow="never">
        <template #header>
          <div class="card-hdr">
            <span class="card-hdr-title">最近后台任务队列</span>
            <div class="hdr-btn-group">
              <el-button size="small" @click="router.push({ path: '/mt5-backtest', query: { tab: 'runner' } })">
                MT5 回测队列
              </el-button>
              <el-button size="small" @click="router.push({ path: '/tasks', query: { tab: 'queue' } })">
                引擎任务与批次 →
              </el-button>
            </div>
          </div>
        </template>
        <el-table :data="store.tasks.slice(0, 6)" stripe size="small" empty-text="当前无新建引擎回测任务">
          <el-table-column prop="taskId" label="任务 ID" width="140">
            <template #default="{ row }"><code class="mono">{{ row.taskId }}</code></template>
          </el-table-column>
          <el-table-column label="状态" width="100">
            <template #default="{ row }">
              <el-tag
                size="small"
                effect="plain"
                :type="row.status === 'COMPLETED' ? 'success' : row.status === 'FAILED' ? 'danger' : 'warning'"
              >
                {{ row.status }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column label="品种" min-width="180" show-overflow-tooltip>
            <template #default="{ row }">{{ (row.symbols || []).join(', ') }}</template>
          </el-table-column>
          <el-table-column prop="aiMode" label="AI 模式" width="95" />
          <el-table-column label="操作" width="90" align="right">
            <template #default="{ row }">
              <el-button
                v-if="row.runId"
                link
                type="primary"
                size="small"
                @click="router.push({ name: 'run-replay', params: { runId: row.runId } })"
              >
                回放
              </el-button>
            </template>
          </el-table-column>
        </el-table>
      </el-card>

      <el-card shadow="never">
        <template #header>
          <div class="card-hdr">
            <span class="card-hdr-title">α-Rsi 自进化与告警速览</span>
            <div class="hdr-btn-group">
              <el-button size="small" @click="router.push('/alerts')">全部提醒 →</el-button>
              <el-button size="small" type="primary" plain @click="router.push('/alpha-rsi')">
                进入自进化 →
              </el-button>
            </div>
          </div>
        </template>
        <div class="rsi-summary-box">
          <div class="rsi-summary-top">
            <span class="rsi-summary-title">策略自进化引擎</span>
            <el-tag
              size="small"
              :type="alphaRsiStore.health?.aiHarnessOnline ? 'success' : 'info'"
              effect="plain"
            >
              AI Harness {{ alphaRsiStore.health?.aiHarnessOnline ? '在线' : '离线/待探测' }}
            </el-tag>
          </div>
          <div class="rsi-summary-meta mono">
            运行中战役 <b>{{ alphaRsiStore.health?.runningCampaigns ?? 0 }}</b> ·
            待审批晋升 <b :class="{ 'pnl-neg': (alphaRsiStore.health?.pendingApprovals ?? 0) > 0 }">{{ alphaRsiStore.health?.pendingApprovals ?? 0 }}</b> ·
            MT5 Worker {{ alphaRsiStore.health?.mt5WorkerOnline ? '在线' : '未连接' }}
          </div>
        </div>
        <div class="recent-alert-list">
          <div class="recent-alert-hdr">近期实时提醒 Top-3</div>
          <div v-if="recentAlerts.length === 0" class="recent-alert-empty">当前无待处置提醒</div>
          <button
            v-for="sig in recentAlerts"
            :key="sig.alertId"
            type="button"
            class="recent-alert-item"
            @click="jumpChart(sig.symbol)"
          >
            <el-tag
              size="small"
              :type="sig.severity === 'HIGH' ? 'danger' : (sig.severity === 'MEDIUM' ? 'warning' : 'info')"
              effect="plain"
            >
              {{ sig.severity }}
            </el-tag>
            <span class="recent-alert-text">{{ sig.symbol }} · {{ sig.title }}</span>
            <span class="recent-alert-time mono">{{ formatBjt(sig.utcTimestampMs).slice(6, 14) }}</span>
          </button>
        </div>
      </el-card>
    </div>
  </div>
</template>

<script setup lang="ts">
defineOptions({ name: 'DashboardView' });
import { computed, onMounted, ref } from 'vue';
import { useRouter } from 'vue-router';
import { useAlpharsixStore } from '@/stores/alpharsixStore';
import { useAlphaRsiStore } from '@/stores/alphaRsiStore';
import { apiRequest, formatBjt } from '@/api/client';
import { reportClientIssue } from '@/utils/diagnostics';
import type { CalendarEvent, CrossSymbolOpportunity, ManifestSymbolEntry } from '@/types/alpharsix';
import AdminPageHeader from '@/components/AdminPageHeader.vue';

const router = useRouter();
const store = useAlpharsixStore();
const alphaRsiStore = useAlphaRsiStore();
const fallbackOpportunities = ref<CrossSymbolOpportunity[]>([]);

const topOpportunities = computed<CrossSymbolOpportunity[]>(() => {
  const source = Array.isArray(store.crossAnalytics?.opportunities) && store.crossAnalytics.opportunities.length > 0
    ? store.crossAnalytics.opportunities
    : fallbackOpportunities.value;
  return source.slice(0, 3).map((opp) => ({
    ...opp,
    direction: opp.forecastSynthesis?.bias ?? opp.bias,
    executionHaltActive: opp.executionHaltActive || opp.forecastSynthesis?.status === 'HALT'
  }));
});

const recentAlerts = computed(() => store.activeLiveAlerts.slice(0, 3));

const symbols = computed<ManifestSymbolEntry[]>(() => store.manifest?.symbols || []);
const activeDs = computed(() => store.dataSourcesState?.activeSource || store.sysStatus?.activeKlineSource || null);
const activeDsName = computed(() => activeDs.value?.name || 'Yahoo Finance 主节点');
const dsHealthStatus = computed(() => String(activeDs.value?.status || 'UNKNOWN').toUpperCase());
const dsHealthLabel = computed(() => {
  if (dsHealthStatus.value === 'HEALTHY') return '链路健康';
  if (dsHealthStatus.value === 'DEGRADED') return '部分降级';
  if (dsHealthStatus.value === 'UNHEALTHY') return '异常告警';
  return '待探测';
});
const dsHealthTagType = computed(() => {
  if (dsHealthStatus.value === 'HEALTHY') return 'success';
  if (dsHealthStatus.value === 'DEGRADED') return 'warning';
  if (dsHealthStatus.value === 'UNHEALTHY') return 'danger';
  return 'info';
});

const mt5PnlClass = computed(() => {
  if (!store.mt5ActiveAccount) return '';
  if (store.mt5FloatingPnl > 0) return 'pnl-pos';
  if (store.mt5FloatingPnl < 0) return 'pnl-neg';
  return '';
});

const highAlertCount = computed(() =>
  store.activeLiveAlerts.filter((a) => a.severity === 'HIGH').length
);

const nextEvent = computed<CalendarEvent | null>(() => store.upcomingGoldEvents[0] || null);
const nextEventCountdown = computed(() => {
  const ms = Number(nextEvent.value?.eventUtcMs || 0) - Date.now();
  if (!Number.isFinite(ms) || ms <= 0) return '即将公布';
  const hrs = Math.floor(ms / 3_600_000);
  const mins = Math.floor((ms % 3_600_000) / 60_000);
  return hrs > 0 ? `${hrs}h ${mins}m 后` : `${mins}m 后`;
});

const latestBrief = computed(() => store.latestBriefing);
const briefDirectionTagType = computed(() => {
  const d = String(latestBrief.value?.direction || latestBrief.value?.bias || '').toUpperCase();
  if (d.includes('BULL') || d.includes('LONG')) return 'success';
  if (d.includes('BEAR') || d.includes('SHORT')) return 'danger';
  return 'info';
});

function jumpChart(sym: string) {
  store.selectedChartSymbol = sym;
  store.selectedChartTf = 'MICRO';
  void router.push('/chart');
}

function jumpScore(sym: string) {
  store.selectedScoreSymbol = sym;
  store.selectedScoreTf = 'MICRO';
  void router.push({ path: '/scorecard', query: { tab: 'overview' } });
}

async function loadOverviewExtras() {
  await store.refreshLatestBriefing();
  if (Array.isArray(store.crossAnalytics?.opportunities) && store.crossAnalytics.opportunities.length > 0) {
    return;
  }
  if (!store.apiOnline) return;
  try {
    const res = await apiRequest<{ analytics?: { opportunities?: CrossSymbolOpportunity[] } }>('/analytics/cross-symbol');
    fallbackOpportunities.value = Array.isArray(res?.analytics?.opportunities) ? res.analytics.opportunities : [];
  } catch (err: unknown) {
    reportClientIssue('DashboardView:loadOverviewExtras', err);
    fallbackOpportunities.value = [];
  }
}

onMounted(() => void loadOverviewExtras());
</script>

<style scoped>
.kpi-grid-4 {
  grid-template-columns: repeat(4, minmax(0, 1fr));
}
@media (max-width: 1180px) {
  .kpi-grid-4 { grid-template-columns: repeat(2, minmax(0, 1fr)); }
}
@media (max-width: 640px) {
  .kpi-grid-4 { grid-template-columns: 1fr; }
}
.kpi-clickable { cursor: pointer; }
.kpi-clickable:hover { transform: translateY(-1px); }
.kpi-head-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}
.kpi-val-sm {
  font-size: 16px;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.kpi-val-muted { font-size: 13px; font-weight: 500; color: var(--text-tertiary); }
.pnl-pos { color: var(--apple-green); }
.pnl-neg { color: var(--apple-red); }

.grid-2 { display: grid; grid-template-columns: minmax(0, 1.15fr) minmax(0, 1fr); gap: 14px; }
.grid-bottom { display: grid; grid-template-columns: minmax(0, 1.45fr) minmax(0, 1fr); gap: 14px; }
@media (max-width: 1120px) {
  .grid-2, .grid-bottom { grid-template-columns: 1fr; }
}
.right-col-stack { display: flex; flex-direction: column; gap: 14px; }
.hdr-btn-group, .hdr-title-group { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }

.opp-strip {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(150px, 1fr));
  gap: 8px;
  margin-bottom: 12px;
}
.opp-chip {
  padding: 9px 11px;
  border-radius: 10px;
  background: var(--bg-subtle);
  border: 1px solid var(--border-hairline);
  cursor: pointer;
  transition: border-color 0.14s ease, background-color 0.14s ease;
}
.opp-chip:hover { border-color: var(--border-strong); background: var(--bg-hover); }
.opp-chip-top { display: flex; align-items: center; justify-content: space-between; margin-bottom: 4px; }
.opp-chip-sub { font-size: 11.5px; color: var(--text-secondary); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }

.brief-digest { display: flex; flex-direction: column; gap: 6px; }
.bd-head { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.bd-sym { font-weight: 700; font-size: 13px; color: var(--text-primary); }
.bd-time { margin-left: auto; font-size: 11px; color: var(--text-tertiary); }
.bd-title { font-size: 13.5px; font-weight: 600; color: var(--text-primary); }
.bd-summary { font-size: 12.5px; color: var(--text-secondary); line-height: 1.55; }
.forecast-val { color: var(--apple-orange); }

.rsi-summary-box {
  padding: 10px 12px;
  border-radius: 10px;
  background: var(--bg-subtle);
  border: 1px solid var(--border-hairline);
  margin-bottom: 12px;
}
.rsi-summary-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin-bottom: 4px;
}
.rsi-summary-title { font-size: 13px; font-weight: 600; color: var(--text-primary); }
.rsi-summary-meta { font-size: 11.5px; color: var(--text-secondary); }

.recent-alert-list { display: flex; flex-direction: column; gap: 6px; }
.recent-alert-hdr { font-size: 11.5px; font-weight: 600; color: var(--text-tertiary); }
.recent-alert-empty { font-size: 12px; color: var(--text-tertiary); padding: 8px 0; }
.recent-alert-item {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 7px 10px;
  border-radius: 8px;
  border: 1px solid var(--border-hairline);
  background: var(--bg-subtle);
  color: var(--text-primary);
  font-size: 12px;
  text-align: left;
  cursor: pointer;
  transition: background-color 0.14s ease, border-color 0.14s ease;
}
.recent-alert-item:hover { background: var(--bg-hover); border-color: var(--border-strong); }
.recent-alert-text { flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.recent-alert-time { font-size: 11px; color: var(--text-tertiary); flex-shrink: 0; }
</style>
