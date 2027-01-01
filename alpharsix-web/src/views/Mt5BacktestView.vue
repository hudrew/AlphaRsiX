<template>
  <div class="mt5-tester-page">
    <Mt5DockWorkspace
      storage-key="alpharsix:mt5-backtest-dock"
      :default-left-width="300"
      :default-bottom-height="315"
    >
      <!-- TOP STANDARD TOOLBAR -->
      <template #toolbar-left>
        <div class="agent-pill" :class="overview?.agentOnline ? 'online' : 'offline'">
          <span class="dot" :class="{ pulsing: overview?.agentOnline }" />
          <span>{{ overview?.agentOnline ? 'MT5 Agent 在线' : 'Agent 未连接（支持上传/模拟）' }}</span>
        </div>

        <el-tag size="small" :type="overview?.config?.autoArchiveEnabled ? 'success' : 'info'" effect="plain">
          自动存档: {{ overview?.config?.autoArchiveEnabled ? '开' : '关' }}
        </el-tag>

        <span class="stats-inline mono">
          存档 <b>{{ overview?.totalArchives || 0 }}</b>
          (自 {{ overview?.autoArchives || 0 }} · 手 {{ overview?.manualArchives || 0 }}
          <span v-if="(overview?.stagingArchives || 0) > 0"> · 草稿 {{ overview.stagingArchives }}</span>)
          · AI <b>{{ overview?.aiReviewedArchives || 0 }}</b>
        </span>
      </template>

      <template #toolbar-right>
        <el-button
          v-if="selectedCompareIds.length >= 2"
          size="small"
          type="warning"
          plain
          @click="goCompareSelected"
        >
          A/B 对比 ({{ selectedCompareIds.length }})
        </el-button>
        <el-button size="small" type="primary" @click="openImportDialog">+ 手动建档</el-button>
        <el-button size="small" plain type="primary" @click="agentGuideVisible = true">Agent 指南</el-button>
        <el-button size="small" @click="$router.push({ path: '/mt5-trading', query: { tab: 'control' } })">实盘开关</el-button>
        <el-button size="small" :loading="loadingAll" @click="refreshAll">刷新</el-button>
      </template>

      <!-- LEFT SIDEBAR: JOBS & ARCHIVES TREE -->
      <template #sidebar>
        <Mt5ArchiveTreePane
          :jobs="jobs"
          :selected-job-id="selectedJobId"
          :job-status-labels="jobStatusLabels"
          :archives="archives"
          :active-archive-id="currentDetail?.summary?.archiveId || ''"
          :selected-compare-ids="selectedCompareIds"
          :archive-filter="archiveFilter"
          :symbol-choices="symbolChoices"
          @refresh-jobs="loadJobs"
          @select-job="onSelectJobFromTree"
          @open-job-curve="onOpenJobCurveInline"
          @cancel-job="cancelJob"
          @reload-archives="loadArchives"
          @select-archive="onSelectArchiveFromTree"
          @toggle-compare="toggleCompareId"
          @go-compare="goCompareSelected"
          @toggle-star="toggleStar"
          @open-ai="openArchiveAi"
        />
      </template>

      <!-- CENTER MAIN VIEWPORT: CHARTS / LIVE CURVE / COMPARE / ARCHIVES TABLE -->
      <template #main>
        <div class="main-pane">
          <div class="main-tab-strip">
            <div class="main-tab-group">
              <button
                type="button"
                class="mt5-view-tab"
                :class="{ active: centerMode === 'chart' }"
                @click="centerMode = 'chart'"
              >
                图表与绩效
              </button>
              <button
                type="button"
                class="mt5-view-tab"
                :class="{ active: centerMode === 'live-curve' }"
                @click="centerMode = 'live-curve'"
              >
                实时净值曲线
              </button>
              <button
                type="button"
                class="mt5-view-tab"
                :class="{ active: centerMode === 'compare' }"
                @click="setCenterMode('compare')"
              >
                版本对比
              </button>
              <button
                type="button"
                class="mt5-view-tab"
                :class="{ active: centerMode === 'archives' }"
                @click="setCenterMode('archives')"
              >
                存档全表 ({{ archives.length }})
              </button>
            </div>

            <div v-if="centerMode === 'chart' && currentDetail?.summary" class="main-tab-actions">
              <el-button size="small" type="success" plain @click="openArchiveAi(currentDetail.summary.archiveId)">
                AI 诊断
              </el-button>
              <el-button size="small" plain @click="openArchiveReport(currentDetail.summary.archiveId)">
                完整报告抽屉
              </el-button>
              <el-button size="small" plain @click="cloneArchiveToRunner">复用参数</el-button>
              <el-button size="small" plain @click="exportArchiveZip(currentDetail.summary.archiveId)">ZIP</el-button>
            </div>
          </div>

          <!-- CENTER VIEW 1: SELECTED ARCHIVE CHARTS & KPI STRIP -->
          <div v-if="centerMode === 'chart'" class="main-scroll-body">
            <div v-if="!currentDetail?.summary" class="center-empty">
              <el-empty description="在左侧选择一份回测存档，或在底部「设置」面板点击开始运行一次回测" :image-size="72" />
            </div>
            <template v-else>
              <div class="arch-kpi-strip mono">
                <div class="kpi-item title-item">
                  <span class="kpi-lbl">{{ currentDetail.summary.eaName }}</span>
                  <b class="kpi-name">{{ currentDetail.summary.name }}</b>
                </div>
                <div class="kpi-item">
                  <span class="kpi-lbl">净利润</span>
                  <b :class="(currentDetail.summary.metrics?.netProfit || 0) >= 0 ? 'pos' : 'neg'">
                    {{ fmtUsd(currentDetail.summary.metrics?.netProfit) }}
                  </b>
                </div>
                <div class="kpi-item">
                  <span class="kpi-lbl">盈利因子 PF</span>
                  <b>{{ (currentDetail.summary.metrics?.profitFactor || 0).toFixed(2) }}</b>
                </div>
                <div class="kpi-item">
                  <span class="kpi-lbl">最大回撤</span>
                  <b class="neg">{{ (currentDetail.summary.metrics?.maxEquityDrawdownPct || 0).toFixed(1) }}%</b>
                </div>
                <div class="kpi-item">
                  <span class="kpi-lbl">夏普 / 恢复</span>
                  <b>
                    {{ (currentDetail.summary.metrics?.sharpeRatio || 0).toFixed(2) }} /
                    {{ (currentDetail.summary.metrics?.recoveryFactor || 0).toFixed(2) }}
                  </b>
                </div>
                <div class="kpi-item">
                  <span class="kpi-lbl">交易数 / 胜率</span>
                  <b>
                    {{ currentDetail.summary.metrics?.totalTrades || 0 }} /
                    {{ (currentDetail.summary.metrics?.winRatePct || 0).toFixed(0) }}%
                  </b>
                </div>
              </div>

              <div class="charts-pad">
                <Mt5BacktestReportCharts
                  :initial-deposit="currentDetail.summary.initialDeposit || 10000"
                  :equity-curve="currentDetail.equityCurve || []"
                  :diagnostics="currentDetail.diagnostics || {}"
                  :optimization-passes="currentDetail.optimizationPasses || []"
                />
              </div>
            </template>
          </div>

          <!-- CENTER VIEW 2: LIVE JOB CURVE -->
          <div v-else-if="centerMode === 'live-curve'" class="main-scroll-body charts-pad">
            <div v-if="!selectedJob" class="center-empty">
              <el-empty description="在左侧「测试任务队列」中点击支持实时曲线的任务查看进度" :image-size="72" />
            </div>
            <template v-else>
              <div class="live-job-hdr">
                <span class="mono">
                  <b>{{ selectedJob.name }}</b> · {{ selectedJob.symbol }} {{ selectedJob.timeframe }}
                  · {{ jobStatusLabels[selectedJob.status] || selectedJob.status }}
                </span>
                <div class="hdr-actions">
                  <el-button size="small" plain @click="openJobDrawer(selectedJob, 'files')">原始文件</el-button>
                  <el-button
                    v-if="selectedJob.archiveId"
                    size="small"
                    type="primary"
                    plain
                    @click="onSelectArchiveFromTree(selectedJob.archiveId)"
                  >
                    查看归档报告
                  </el-button>
                </div>
              </div>
              <Mt5BacktestLiveCurve
                v-if="selectedJob.liveCurve"
                :key="selectedJob.jobId"
                :job-id="selectedJob.jobId"
              />
              <el-empty v-else description="该任务未启用实时净值采样，可点击右上角查看原始文件或归档报告" :image-size="64" />
            </template>
          </div>

          <!-- CENTER VIEW 3: MULTI-ARCHIVE A/B COMPARE -->
          <Mt5BacktestComparePane
            v-else-if="centerMode === 'compare'"
            v-model:selected-compare-ids="selectedCompareIds"
            :archives="archives"
            :comparing="comparing"
            :comparing-ai="comparingAi"
            :compare-data="compareData"
            :compare-ai-result="compareAiResult"
            :fmt-usd="fmtUsd"
            @run-compare="runCompare"
            @run-compare-ai="runCompareAi"
          />

          <!-- CENTER VIEW 4: FULL ARCHIVE MANAGEMENT TABLE -->
          <Mt5BacktestArchiveTablePane
            v-else
            :archives="archives"
            :archive-filter="archiveFilter"
            :symbol-choices="symbolChoices"
            :selected-compare-ids="selectedCompareIds"
            :fmt-usd="fmtUsd"
            :grade-tag-type="gradeTagType"
            @reload="loadArchives"
            @go-compare="goCompareSelected"
            @open-import="openImportDialog"
            @selection-change="onArchiveSelectionChange"
            @toggle-star="toggleStar"
            @select-archive="onSelectArchiveFromTree"
            @open-ai="openArchiveAi"
            @open-report="openArchiveReport"
            @more-cmd="onArchiveMoreCmd"
          />
        </div>
      </template>

      <!-- BOTTOM STRATEGY TESTER PANEL CONTENT -->
      <template #bottom>
        <!-- TESTER TAB 1: SETTINGS (MT5 NATIVE COMPACT FORM + START BUTTON) -->
        <Mt5TesterSettingsTab
          v-if="testerTab === 'settings'"
          :job-form="jobForm"
          :discovered-experts="discoveredExperts"
          :symbol-choices="symbolChoices"
          :mt5-live-strategies="mt5LiveStrategies"
          :can-stream-curve="canStreamCurve"
          :submitting-job="submittingJob"
          @apply-date-preset="applyDatePreset"
          @submit-job="submitBacktestJob"
        />

        <!-- TESTER TAB 2: INPUTS (.SET PARAMETER EDITOR) -->
        <Mt5TesterInputsTab
          v-else-if="testerTab === 'inputs'"
          :parameters="jobForm.parameters"
          @upload-set="onUploadSetFileForRunner"
          @add-row="addRunnerParamRow"
          @download-set="downloadRunnerSet"
          @remove-row="(idx) => jobForm.parameters.splice(idx, 1)"
        />

        <!-- TESTER TAB 3: BACKTEST DEALS -->
        <Mt5TesterDealsTab
          v-else-if="testerTab === 'backtest'"
          :archive-name="currentDetail?.summary?.name || ''"
          :trades-page="tradesPage"
          :trades-filter="tradesFilter"
          :fmt-usd="fmtUsd"
          @load-page="loadTradesPage"
        />

        <!-- TESTER TAB 4: WHAT-IF -->
        <div v-else-if="testerTab === 'what-if'" class="tester-scroll-pad">
          <Mt5WhatIfSimulatorPanel :jobs="jobs.filter(job => job.status === 'COMPLETED')" :archives="archives" />
        </div>

        <!-- TESTER TAB 5: PORTFOLIO -->
        <div v-else-if="testerTab === 'portfolio'" class="tester-scroll-pad">
          <Mt5PortfolioCorrelationPanel :archives="archives" :suggested-ids="selectedCompareIds" />
        </div>

        <!-- TESTER TAB 6: AGENTS & AUTO ARCHIVE SETTINGS -->
        <div v-else class="tester-scroll-pad">
          <Mt5BacktestSettingsPanel :cfg-form="cfgForm" :saving="savingCfg" @save="saveAutoCfg" />
        </div>
      </template>

      <!-- BOTTOM STRATEGY TESTER TABS (MT5 STYLE AT BOTTOM) -->
      <template #bottom-tabs>
        <button type="button" class="mt5-bottom-tab" :class="{ active: testerTab === 'settings' }" @click="selectTesterTab('settings')">
          设置 (Settings)
        </button>
        <button type="button" class="mt5-bottom-tab" :class="{ active: testerTab === 'inputs' }" @click="selectTesterTab('inputs')">
          输入参数 ({{ jobForm.parameters.length }})
        </button>
        <button type="button" class="mt5-bottom-tab" :class="{ active: testerTab === 'backtest' }" @click="selectTesterTab('backtest')">
          回测明细 ({{ tradesPage.total || 0 }})
        </button>
        <button type="button" class="mt5-bottom-tab" :class="{ active: testerTab === 'what-if' }" @click="selectTesterTab('what-if')">
          What-If 归因
        </button>
        <button type="button" class="mt5-bottom-tab" :class="{ active: testerTab === 'portfolio' }" @click="selectTesterTab('portfolio')">
          组合相关性
        </button>
        <button type="button" class="mt5-bottom-tab" :class="{ active: testerTab === 'agents' }" @click="selectTesterTab('agents')">
          代理与设置
        </button>
      </template>

      <!-- STATUS BAR -->
      <template #status-left>
        <span class="mono">Strategy Tester</span>
        <span v-if="currentDetail?.summary" class="mono">
          当前存档: {{ currentDetail.summary.name }} ({{ currentDetail.summary.symbol }} {{ currentDetail.summary.timeframe }})
        </span>
      </template>
      <template #status-right>
        <span class="mono">队列 {{ jobs.length }}</span>
        <span class="mono" :class="overview?.agentOnline ? 'pos' : 'muted'">
          {{ overview?.agentOnline ? '● Agent 在线' : '○ Agent 离线' }}
        </span>
      </template>
    </Mt5DockWorkspace>

    <!-- MASTER-DETAIL DRAWER: DEEP REPORT & AI DIAGNOSIS -->
    <Mt5BacktestDetailDrawer
      v-model:visible="detailDrawerVisible"
      v-model:mode="detailDrawerMode"
      v-model:selected-review-idx="selectedReviewIdx"
      v-model:shield-sync-strategy-id="shieldSyncStrategyId"
      v-model:shield-switch-to-auto="shieldSwitchToAuto"
      :detail="currentDetail"
      :trades-page="tradesPage"
      :trades-filter="tradesFilter"
      :ai-models="aiModels"
      :ai-req="aiReq"
      :running-ai="runningAi"
      :mt5-live-strategies="mt5LiveStrategies"
      :syncing-shield="syncingShield"
      @update:selected-ai-param-names="(v) => selectedAiParamNames = v"
      @clone-runner="cloneArchiveToRunner"
      @export-zip="exportArchiveZip"
      @load-trades="loadTradesPage"
      @trigger-ai="triggerAiReview"
      @apply-ai-params="applySelectedAiParams"
      @sync-shield="syncAlpharsixShieldToLive"
    />

    <!-- DIALOGS & GUIDE DRAWER -->
    <Mt5BacktestDialogs
      v-model:import-dialog-visible="importDialogVisible"
      v-model:edit-dialog-visible="editDialogVisible"
      v-model:agent-guide-visible="agentGuideVisible"
      :importing="importing"
      :import-form="importForm"
      :saving-edit="savingEdit"
      :edit-form="editForm"
      :agent-start-command="agentStartCommand"
      :agents="overview?.agents || []"
      @import-report-file="onImportReportFile"
      @import-set-file="onImportSetFile"
      @submit-import="submitManualImport"
      @save-edit="saveEditArchive"
    />

    <!-- DRAWER: JOB CURVE / ORIGINAL FILES -->
    <el-drawer v-model="jobDrawerVisible" :title="jobDrawerTitle" size="min(760px, 96vw)" destroy-on-close>
      <template v-if="selectedJob">
        <Mt5BacktestLiveCurve v-if="jobDrawerMode === 'curve' && jobDrawerVisible" :key="selectedJob.jobId" :job-id="selectedJob.jobId" />
        <template v-else-if="jobDrawerMode === 'files'">
          <el-alert v-if="jobFileError" :title="jobFileError" type="error" :closable="false" />
          <el-table v-else v-loading="jobFilesLoading" :data="jobFiles" size="small" empty-text="没有可下载的原始文件">
            <el-table-column prop="filename" label="原始文件名" min-width="170" />
            <el-table-column label="类型" width="96">
              <template #default="{ row }">{{ originalKindLabels[row.kind] || row.kind }}</template>
            </el-table-column>
            <el-table-column label="大小" width="90">
              <template #default="{ row }">{{ (row.size / 1024).toFixed(1) }} KB</template>
            </el-table-column>
            <el-table-column label="操作" width="76">
              <template #default="{ row }">
                <el-button link type="primary" @click="downloadJobOriginal(row)">下载</el-button>
              </template>
            </el-table-column>
          </el-table>
          <el-button
            v-if="selectedJob.archiveId"
            size="small"
            class="job-archive-download"
            @click="exportArchiveZip(selectedJob.archiveId, selectedJob.jobId)"
          >
            {{ jobFiles.length ? '导出归档 ZIP' : '下载历史归档副本 ZIP' }}
          </el-button>
        </template>
      </template>
    </el-drawer>
  </div>
</template>

<script setup lang="ts">
import { reportClientIssue } from '@/utils/diagnostics';
import { useCopilotPageContext } from '@/composables/useCopilotPageContext';
import { ref, computed, watch, onMounted } from 'vue';
import { ElMessage } from 'element-plus';
import { apiRequest } from '@/api/client';
import { useAlpharsixStore } from '@/stores/alpharsixStore';
import { useUrlTab } from '@/composables/useUrlTab';
import { useMt5BacktestRunner, type Mt5RunnerParameter } from '@/composables/useMt5BacktestRunner';
import { useMt5BacktestArchives, type Mt5BacktestArchiveSummary } from '@/composables/useMt5BacktestArchives';
import Mt5DockWorkspace from '@/components/mt5-terminal/Mt5DockWorkspace.vue';
import Mt5ArchiveTreePane from '@/components/mt5-backtest/Mt5ArchiveTreePane.vue';
import Mt5BacktestArchiveTablePane from '@/components/mt5-backtest/Mt5BacktestArchiveTablePane.vue';
import Mt5BacktestComparePane from '@/components/mt5-backtest/Mt5BacktestComparePane.vue';
import Mt5BacktestDialogs from '@/components/mt5-backtest/Mt5BacktestDialogs.vue';
import Mt5BacktestLiveCurve from '@/components/mt5-backtest/Mt5BacktestLiveCurve.vue';
import Mt5BacktestDetailDrawer from '@/components/mt5-backtest/Mt5BacktestDetailDrawer.vue';
import Mt5BacktestReportCharts from '@/components/mt5-backtest/Mt5BacktestReportCharts.vue';
import Mt5BacktestSettingsPanel from '@/components/mt5-backtest/Mt5BacktestSettingsPanel.vue';
import Mt5TesterSettingsTab from '@/components/mt5-backtest/Mt5TesterSettingsTab.vue';
import Mt5TesterInputsTab from '@/components/mt5-backtest/Mt5TesterInputsTab.vue';
import Mt5TesterDealsTab from '@/components/mt5-backtest/Mt5TesterDealsTab.vue';
import Mt5WhatIfSimulatorPanel from '@/components/mt5-backtest/Mt5WhatIfSimulatorPanel.vue';
import Mt5PortfolioCorrelationPanel from '@/components/mt5-backtest/Mt5PortfolioCorrelationPanel.vue';

interface Mt5BacktestOverviewPayload {
  agentOnline?: boolean;
  totalArchives?: number;
  autoArchives?: number;
  manualArchives?: number;
  stagingArchives?: number;
  aiReviewedArchives?: number;
  discoveredExperts?: string[];
  agents?: Array<Record<string, unknown>>;
  config?: {
    autoArchiveEnabled?: boolean;
    defaults?: Record<string, unknown>;
    [key: string]: unknown;
  };
  [key: string]: unknown;
}

interface Mt5BacktestConfigForm {
  defaults?: Record<string, unknown>;
  [key: string]: unknown;
}

interface Mt5AiModelOption {
  enabled?: boolean;
  [key: string]: unknown;
}

function toErrorMessage(err: unknown, fallback = '操作失败'): string {
  if (err instanceof Error && err.message) return err.message;
  if (typeof err === 'object' && err !== null && 'message' in err) {
    const msg = (err as { message?: unknown }).message;
    if (typeof msg === 'string' && msg) return msg;
  }
  return fallback;
}

const store = useAlpharsixStore();

const agentStartCommand = computed(() => {
  const origin = typeof window !== 'undefined' && window.location?.origin
    ? window.location.origin
    : '<ALPHARSIX_SERVER_URL>';
  return `.\\scripts\\mt5-tester-agent\\start-agent.ps1 -Server "${origin}"`;
});

const centerMode = ref<'chart' | 'live-curve' | 'compare' | 'archives'>('chart');
const testerTab = ref<'settings' | 'inputs' | 'backtest' | 'what-if' | 'portfolio' | 'agents'>('settings');

const { activeTab } = useUrlTab(['runner', 'archives', 'compare', 'what-if', 'portfolio', 'settings'] as const, 'runner', (tab) => {
  applyUrlTab(tab);
});

function applyUrlTab(tab: string) {
  if (tab === 'archives') {
    centerMode.value = 'archives';
  } else if (tab === 'compare') {
    centerMode.value = 'compare';
  } else if (tab === 'what-if') {
    testerTab.value = 'what-if';
  } else if (tab === 'portfolio') {
    testerTab.value = 'portfolio';
  } else if (tab === 'settings') {
    testerTab.value = 'agents';
    if (!cfgForm.value) syncCfgFormFromOverview();
  } else {
    testerTab.value = 'settings';
  }
}

function setCenterMode(mode: 'chart' | 'live-curve' | 'compare' | 'archives') {
  centerMode.value = mode;
  if (mode === 'compare') activeTab.value = 'compare';
  else if (mode === 'archives') activeTab.value = 'archives';
}

function selectTesterTab(tab: 'settings' | 'inputs' | 'backtest' | 'what-if' | 'portfolio' | 'agents') {
  testerTab.value = tab;
  if (tab === 'what-if') activeTab.value = 'what-if';
  else if (tab === 'portfolio') activeTab.value = 'portfolio';
  else if (tab === 'agents') {
    activeTab.value = 'settings';
    if (!cfgForm.value) syncCfgFormFromOverview();
  } else {
    activeTab.value = 'runner';
  }
}

const detailDrawerVisible = ref(false);
const detailDrawerMode = ref<'report' | 'ai'>('report');
const loadingAll = ref(false);
const overview = ref<Mt5BacktestOverviewPayload | null>(null);
const aiModels = ref<Mt5AiModelOption[]>([]);
const cfgForm = ref<Mt5BacktestConfigForm | null>(null);
const savingCfg = ref(false);
const agentGuideVisible = ref(false);
const shieldSyncStrategyId = ref('');
const shieldSwitchToAuto = ref(true);
const syncingShield = ref(false);

const jobStatusLabels: Record<string, string> = {
  QUEUED: '排队中', DISPATCHED: '已分配', RUNNING: '运行中', PARSING: '归档中',
  COMPLETED: '已完成', FAILED: '失败', CANCELLED: '已取消',
};
const originalKindLabels: Record<string, string> = {
  REPORT: '回测报告', FORWARD: '前向报告', SET: '运行参数', CHART: '报告图表',
};

const {
  jobs,
  jobDrawerVisible,
  jobDrawerMode,
  copilotJobId,
  selectedJobId,
  selectedJob,
  jobDrawerTitle,
  jobFiles,
  jobFilesLoading,
  jobFileError,
  jobForm,
  canStreamCurve,
  submittingJob,
  applyDatePreset,
  addRunnerParamRow,
  onUploadSetFileForRunner,
  downloadRunnerSet,
  loadJobs,
  submitBacktestJob,
  cancelJob,
  openJobDrawer,
  downloadJobOriginal,
} = useMt5BacktestRunner({
  onAfterSubmit: async () => {
    await Promise.all([loadOverview(), loadJobs(), loadArchives()]);
    if (archives.value.length > 0) {
      await onSelectArchiveFromTree(archives.value[0].archiveId);
    }
  },
});

useCopilotPageContext('mt5-backtest', () => {
  const job = jobs.value.find(item => item.jobId === copilotJobId.value && item.status === 'COMPLETED' && item.archiveId);
  return { symbol: job?.symbol || '', timeframe: job?.timeframe || '', jobId: job?.jobId };
});

const {
  archives,
  archiveFilter,
  currentDetail,
  selectedReviewIdx,
  activeAiReview,
  tradesPage,
  tradesFilter,
  runningAi,
  aiReq,
  selectedAiParamNames,
  selectedCompareIds,
  comparing,
  comparingAi,
  compareData,
  compareAiResult,
  importDialogVisible,
  importing,
  importForm,
  editDialogVisible,
  savingEdit,
  editForm,
  loadArchives,
  loadTradesPage,
  fetchArchiveDetail,
  toggleCompareId,
  onArchiveSelectionChange,
  toggleStar,
  promoteArchive,
  deleteArchive,
  exportArchiveZip,
  openImportDialog,
  onImportReportFile,
  onImportSetFile,
  submitManualImport,
  openEditDialog,
  saveEditArchive,
  triggerAiReview,
  applySelectedAiParams,
  runCompare,
  runCompareAi,
} = useMt5BacktestArchives({
  loadOverview,
  onArchiveSelectedForChart: onSelectArchiveFromTree,
  onDetailLoaded: (detail) => {
    const strategyId = typeof detail?.summary?.strategyId === 'string' ? detail.summary.strategyId : '';
    shieldSyncStrategyId.value = strategyId || mt5LiveStrategies.value?.[0]?.strategyId || '';
  },
  onFillRunnerFromAiParams: (s, res) => {
    if (!s) return;
    const eaPath = typeof s.eaPath === 'string' ? s.eaPath : '';
    const strategyId = typeof s.strategyId === 'string' ? s.strategyId : '';
    const appliedChanges = Array.isArray(res.appliedChanges)
      ? (res.appliedChanges as Array<{ paramName?: string; oldValue?: unknown; newValue?: unknown }>)
      : [];
    const nextParams = Array.isArray(res.parameters) ? (res.parameters as Mt5RunnerParameter[]) : [];
    jobForm.eaPath = eaPath || s.eaName || jobForm.eaPath;
    jobForm.strategyId = strategyId;
    jobForm.symbols = s.symbol ? [s.symbol] : jobForm.symbols;
    jobForm.timeframes = s.timeframe ? [s.timeframe] : jobForm.timeframes;
    jobForm.parentArchiveId = s.archiveId;
    jobForm.name = `${s.eaName || s.name} · AI调优复跑`;
    jobForm.parameters = nextParams;
    jobForm.notes = `采纳 AI 参数建议: ${appliedChanges.map((c) => `${c.paramName}:${c.oldValue}->${c.newValue}`).join('; ')}`;
    detailDrawerVisible.value = false;
    testerTab.value = 'inputs';
    activeTab.value = 'runner';
    ElMessage.success(`已采纳 ${appliedChanges.length} 项参数建议并回填`);
  },
});

const discoveredExperts = computed<string[]>(() => overview.value?.discoveredExperts || []);
const mt5LiveStrategies = computed(() => store.mt5Overview?.strategies || []);
const symbolChoices = computed<string[]>(() =>
  store.instruments.length > 0
    ? store.instruments.map((i) => i.symbol)
    : ['XAUUSD', 'XAGUSD', 'EURUSD', 'GBPUSD', 'USDJPY', 'GBPJPY', 'AUDUSD']
);

function fmtUsd(v: unknown): string {
  const n = Number(v || 0);
  return `${n >= 0 ? '+' : '-'}$${Math.abs(n).toFixed(2)}`;
}

function gradeTagType(g: string): 'success' | 'warning' | 'danger' {
  if (g === 'A' || g === 'B') return 'success';
  if (g === 'C') return 'warning';
  return 'danger';
}

async function loadOverview() {
  overview.value = await apiRequest('/mt5/backtest/overview');
  if (overview.value?.agentOnline && jobForm.mockRun) {
    jobForm.mockRun = false;
  }
  syncCfgFormFromOverview();
}

function onSelectJobFromTree(job: { jobId: string; liveCurve?: boolean; archiveId?: string }) {
  selectedJobId.value = job.jobId;
  copilotJobId.value = job.jobId;
  if (job.liveCurve) {
    centerMode.value = 'live-curve';
  } else if (job.archiveId) {
    void onSelectArchiveFromTree(job.archiveId);
  } else {
    centerMode.value = 'live-curve';
  }
}

function onOpenJobCurveInline(job: { jobId: string }) {
  selectedJobId.value = job.jobId;
  copilotJobId.value = job.jobId;
  centerMode.value = 'live-curve';
}

async function loadAiModels() {
  try {
    const res = await apiRequest<{ config?: { models?: Array<{ enabled?: boolean; [key: string]: unknown }> } }>('/config/ai');
    aiModels.value = (res?.config?.models || []).filter((m) => m.enabled);
  } catch (err: unknown) {
    reportClientIssue('Mt5BacktestView:loadAiModels', err);
  }
}

async function refreshAll() {
  loadingAll.value = true;
  try {
    await Promise.all([loadOverview(), loadJobs(), loadArchives(), loadAiModels()]);
    if (currentDetail.value?.summary?.archiveId) {
      await fetchArchiveDetail(currentDetail.value.summary.archiveId);
    }
  } catch (e: unknown) {
    ElMessage.error(`加载失败: ${e instanceof Error ? e.message : String(e)}`);
  } finally {
    loadingAll.value = false;
  }
}

async function onSelectArchiveFromTree(archiveId: string) {
  await fetchArchiveDetail(archiveId);
  centerMode.value = 'chart';
}

async function openArchiveReport(archiveId: string) {
  await fetchArchiveDetail(archiveId);
  detailDrawerMode.value = 'report';
  detailDrawerVisible.value = true;
}

async function openArchiveAi(archiveId: string) {
  await fetchArchiveDetail(archiveId);
  detailDrawerMode.value = 'ai';
  detailDrawerVisible.value = true;
}

function onArchiveMoreCmd(cmd: string, row: Mt5BacktestArchiveSummary) {
  if (cmd === 'promote') void promoteArchive(row);
  else if (cmd === 'edit') void openEditDialog(row);
  else if (cmd === 'zip') void exportArchiveZip(row.archiveId);
  else if (cmd === 'delete') void deleteArchive(row);
}

function syncCfgFormFromOverview() {
  const raw = JSON.parse(JSON.stringify(overview.value?.config || {}));
  raw.defaults = {
    symbol: 'XAUUSD',
    timeframe: 'H1',
    model: 4,
    deposit: 10000,
    currency: 'USD',
    leverage: '1:100',
    executionMode: 0,
    spread: 0,
    forwardMode: 0,
    optimization: 0,
    optimizationCriterion: 6,
    visual: false,
    ...(raw.defaults || {}),
  };
  cfgForm.value = raw;
}

async function saveAutoCfg() {
  savingCfg.value = true;
  try {
    await apiRequest('/mt5/backtest/config', 'PUT', cfgForm.value);
    ElMessage.success('MT5 回测配置已保存（已归档配置版本快照）');
    await loadOverview();
  } catch (e: unknown) {
    ElMessage.error(toErrorMessage(e, '保存配置失败'));
  } finally {
    savingCfg.value = false;
  }
}

function cloneArchiveToRunner() {
  if (!currentDetail.value?.summary) return;
  const s = currentDetail.value.summary;
  const eaPath = typeof s.eaPath === 'string' ? s.eaPath : '';
  const strategyId = typeof s.strategyId === 'string' ? s.strategyId : '';
  jobForm.eaPath = eaPath || s.eaName || jobForm.eaPath;
  jobForm.strategyId = strategyId;
  jobForm.symbols = s.symbol ? [s.symbol] : jobForm.symbols;
  jobForm.timeframes = s.timeframe ? [s.timeframe] : jobForm.timeframes;
  jobForm.parentArchiveId = s.archiveId;
  jobForm.name = `${s.eaName || s.name} · ${s.symbol || ''} ${s.timeframe || ''} 复跑`;
  jobForm.parameters = JSON.parse(JSON.stringify(currentDetail.value.parameters || [])) as Mt5RunnerParameter[];
  detailDrawerVisible.value = false;
  testerTab.value = 'settings';
  activeTab.value = 'runner';
  ElMessage.info('已将该存档参数回填至底部设置与输入参数面板');
}

async function syncAlpharsixShieldToLive() {
  const id = currentDetail.value?.summary?.archiveId;
  const reviewObj = activeAiReview.value?.review as Record<string, unknown> | undefined;
  const rfs = reviewObj?.alpharsixFilterSuggestion as Record<string, unknown> | undefined;
  if (!id || !rfs) return;
  if (!shieldSyncStrategyId.value) {
    ElMessage.warning('请先选择目标实盘策略');
    return;
  }
  syncingShield.value = true;
  try {
    await apiRequest(`/mt5/backtest/archives/${encodeURIComponent(id)}/sync-alpharsix-shield`, 'POST', {
      strategyId: shieldSyncStrategyId.value,
      recommendedTimeframe: rfs.recommendedTimeframe,
      recommendedAllowedAlpharsixs: rfs.recommendedAllowedAlpharsixs,
      enableHaltAutoPause: rfs.enableHaltAutoPause,
      recommendedDailyLossUsd: rfs.recommendedDailyLossUsd,
      switchToAutoAlpharsix: shieldSwitchToAuto.value,
    });
    ElMessage.success('已同步行情护盾配置至 /mt5-trading（已保留历史配置快照）');
    await store.refreshMt5Overview(undefined, true);
  } catch (e: unknown) {
    ElMessage.error(`同步失败: ${toErrorMessage(e, '未知错误')}`);
  } finally {
    syncingShield.value = false;
  }
}

async function goCompareSelected() {
  centerMode.value = 'compare';
  activeTab.value = 'compare';
  await runCompare();
}

watch(() => store.mt5BtVersion, () => {
  loadOverview();
  loadJobs();
  loadArchives();
});

onMounted(async () => {
  applyUrlTab(activeTab.value);
  await refreshAll();
  if (archives.value.length > 0 && !currentDetail.value) {
    await fetchArchiveDetail(archives.value[0].archiveId);
  }
});
</script>

<style scoped>
.mt5-tester-page {
  display: flex;
  flex-direction: column;
}

.agent-pill {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 3px 9px;
  border-radius: 999px;
  font-size: 11.5px;
  font-weight: 600;
}
.agent-pill.online {
  background: var(--tint-green);
  color: var(--apple-green);
}
.agent-pill.offline {
  background: var(--tint-gray);
  color: var(--text-secondary);
}
.agent-pill .dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: currentColor;
}
.agent-pill .dot.pulsing {
  animation: pulseDot 1.8s infinite;
}
@keyframes pulseDot {
  0%, 100% { opacity: 1; }
  50% { opacity: 0.35; }
}

.stats-inline {
  font-size: 11.5px;
  color: var(--text-secondary);
}
.stats-inline b {
  color: var(--text-primary);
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
.main-tab-actions,
.hdr-actions {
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

.main-scroll-body {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
}
.main-table-body {
  display: flex;
  flex-direction: column;
  flex: 1;
  min-height: 0;
  overflow: hidden;
}

.center-empty {
  height: 100%;
  min-height: 220px;
  display: flex;
  align-items: center;
  justify-content: center;
}

.arch-kpi-strip {
  display: flex;
  align-items: center;
  gap: 16px;
  padding: 7px 12px;
  background: var(--bg-subtle);
  border-bottom: 1px solid var(--border-hairline);
  flex-wrap: wrap;
}
.kpi-item {
  display: flex;
  flex-direction: column;
  gap: 1px;
  font-size: 12px;
}
.title-item {
  margin-right: auto;
}
.kpi-lbl {
  font-size: 10px;
  color: var(--text-tertiary);
}
.kpi-name {
  font-size: 12.5px;
  color: var(--text-primary);
}

.charts-pad {
  padding: 10px;
}

.live-job-hdr {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 8px;
  font-size: 12px;
}

.tester-scroll-pad {
  flex: 1;
  overflow-y: auto;
  padding: 10px 12px;
}

.mt5-bottom-tab {
  height: 24px;
  padding: 0 10px;
  border: 1px solid transparent;
  border-radius: 5px;
  background: transparent;
  color: var(--text-secondary);
  font-size: 11.5px;
  font-weight: 500;
  cursor: pointer;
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

.job-archive-download {
  margin-top: 12px;
}

.pos { color: var(--apple-green); }
.neg { color: var(--apple-red); }
.muted {
  font-size: 11.5px;
  color: var(--text-secondary);
}
.mono {
  font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
  font-variant-numeric: tabular-nums;
}
</style>
