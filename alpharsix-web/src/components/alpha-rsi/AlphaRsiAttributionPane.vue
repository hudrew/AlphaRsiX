<template>
  <div class="rsi-attribution-pane">
    <el-alert
      title="第 2 步指南：先绑定策略并导入成交快照，再通过热力图、全因子挖掘与「AI Agent 找规律」（支持自动扫描与人工提示词协作）定位优势与失血区间，点击建议卡片即可带参进入第 3 步自进化。"
      type="info"
      show-icon
      :closable="false"
    />

    <!-- Primary & Collapsible Advanced Filter Bar -->
    <AlphaRsiAttributionFilterBar
      :filters="filters"
      :heatmap-params="heatmapParams"
      :compare-params="compareParams"
      :profiles="profiles"
      :timeframe-options="TIMEFRAME_OPTIONS"
      :factor-options="factorOptions"
      :heatmap-presets="heatmapPresets"
      :refreshing="refreshing"
      :loading-sample="loadingSample"
      :is-admin="isAdmin"
      @profile-change="onProfileChange"
      @refresh="refreshAll"
      @import-command="handleImportCommand"
      @load-heatmap="loadHeatmap"
      @apply-preset="applyPreset"
      @load-reconcile="loadReconcile"
    />

    <el-alert
      v-if="filters.signalAction === 'FILTERED_BY_SLOT'"
      title="当前展示为被拦截信号的反事实影子归因（Shadow R），用于评估过滤插槽的净救回价值。"
      type="warning"
      show-icon
      :closable="false"
    />

    <el-alert
      v-if="filters.runMode === 'ALL' && mixedModeBreakdownText"
      :title="`当前为全模式混合统计（请勿将实盘与回测盈亏混算决策）：${mixedModeBreakdownText}`"
      type="info"
      show-icon
      :closable="false"
    />

    <!-- 6 KPI Cards -->
    <div class="kpi-grid">
      <div class="kpi-card">
        <div class="kpi-label">有效成交笔数 (n)</div>
        <div class="kpi-value mono">{{ summary?.executedCount ?? 0 }}</div>
        <div class="kpi-sub">总信号 {{ summary?.sampleCount ?? 0 }} · 过滤 {{ summary?.filteredCount ?? 0 }}</div>
      </div>
      <div class="kpi-card">
        <div class="kpi-label">净期望 (R / USD)</div>
        <div class="kpi-value mono" :class="valueTone(summary?.expectancyR)">
          {{ formatSigned(summary?.expectancyR, 3) }}R
        </div>
        <div class="kpi-sub">每笔 ${{ (summary?.expectancyUsd ?? 0).toFixed(2) }}</div>
      </div>
      <div class="kpi-card">
        <div class="kpi-label">Profit Factor</div>
        <div class="kpi-value mono">{{ (summary?.profitFactor ?? 0).toFixed(2) }}</div>
        <div class="kpi-sub">净盈亏 ${{ (summary?.netProfitUsd ?? 0).toFixed(2) }}</div>
      </div>
      <div class="kpi-card">
        <div class="kpi-label">胜率 &amp; 盈亏比</div>
        <div class="kpi-value mono">{{ ((summary?.winRate ?? 0) * 100).toFixed(1) }}%</div>
        <div class="kpi-sub">盈亏比 {{ (summary?.payoffRatio ?? 0).toFixed(2) }}</div>
      </div>
      <div class="kpi-card">
        <div class="kpi-label">过滤器净救回 (Value-Add)</div>
        <div class="kpi-value mono" :class="valueTone(exitDiagnostics?.filterValueAdd?.netValueAddR)">
          {{
            exitDiagnostics?.filterValueAdd
              ? `${formatSigned(exitDiagnostics.filterValueAdd.netValueAddR, 2)}R`
              : '--'
          }}
        </div>
        <div class="kpi-sub">
          最大回撤 ${{ (summary?.maxDrawdownUsd ?? 0).toFixed(2) }}
        </div>
      </div>
      <div class="kpi-card">
        <div class="kpi-label">实盘滑点损耗</div>
        <div class="kpi-value mono">
          {{ summary?.avgSlippagePips != null ? `${summary.avgSlippagePips.toFixed(2)} pips` : '--' }}
        </div>
        <div class="kpi-sub">
          实盘-回测差:
          {{ summary?.liveVsBacktestSlippageDeltaPips != null
            ? `${formatSigned(summary.liveVsBacktestSlippageDeltaPips, 2)} pips`
            : '无双模对照' }}
        </div>
      </div>
    </div>

    <!-- Dual-Mode AI Agent Pattern Discovery & Strategy Suggestion Copilot -->
    <AiPatternCopilotCard
      :symbol="filters.symbol"
      :timeframe="filters.timeframe"
      :sample-count="summary?.executedCount ?? 0"
      :bound-profile="boundProfile"
      :latest-diagnosis="latestDiagnosis"
      :loading="diagnosing"
      :is-admin="isAdmin"
      @run="runDiagnosisWithOptions"
      @open-drawer="openDiagnosis"
      @launch-evolution="(draft) => emit('launch-evolution', draft)"
    />

    <!-- 2D Heatmap + 1D Bucket Bar Chart -->
    <FactorHeatmapCard :heatmap="heatmap" />

    <!-- Multi-Factor BH-FDR Alpha & Rule Mining Lab -->
    <FactorMiningCard
      :result="factorMiningResult"
      :loading="miningFactors"
      :can-launch="isAdmin"
      @run="runFactorMining"
      @launch-rule="launchEvolutionFromRule"
    />

    <!-- MFE/MAE Exit Diagnostics, Filter Value-Add & Live/Backtest Reconcile -->
    <ExitDiagnosticsCard :diagnostics="exitDiagnostics" :reconcile="reconcileResult" />

    <!-- Recent AI Diagnosis History -->
    <el-card v-if="diagnoses.length > 0" shadow="never">
      <template #header>
        <div class="card-hdr">
          <span>历史 AI 归因诊断记录（只读审计）</span>
          <el-tag size="small" type="info" effect="plain">{{ diagnoses.length }} 条</el-tag>
        </div>
      </template>
      <el-table :data="diagnoses" size="small" stripe>
        <el-table-column prop="symbol" label="品种" width="90" />
        <el-table-column prop="sampleCount" label="样本 n" width="85" />
        <el-table-column prop="provider" label="引擎/模型" min-width="180">
          <template #default="{ row }">{{ row.provider }} / {{ row.model }}</template>
        </el-table-column>
        <el-table-column label="摘要哈希" width="150">
          <template #default="{ row }">
            <span class="mono">{{ row.inputStatsSha256.slice(0, 12) }}...</span>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="100" align="right">
          <template #default="{ row }">
            <el-button link type="primary" size="small" @click="openDiagnosis(row)">查看详情</el-button>
          </template>
        </el-table-column>
      </el-table>
    </el-card>

    <!-- MT5 Archive & CSV/JSONL Import Dialogs -->
    <AlphaRsiImportDialogs
      v-model:mt5-archive-dialog-visible="mt5ArchiveDialogVisible"
      v-model:import-dialog-visible="importDialogVisible"
      :loading-archives="loadingArchives"
      :importing-archive="importingArchive"
      :mt5-archives="mt5Archives"
      :archive-import-form="archiveImportForm"
      :importing="importing"
      :import-form="importForm"
      @submit-archive-import="submitImportFromArchive"
      @snapshot-file-selected="onSnapshotFileSelected"
      @submit-import="submitImport"
    />

    <AttributionAiDrawer
      v-model:visible="drawerVisible"
      :diagnosis="activeDiagnosis"
      :profile-id="boundProfile?.profileId"
      :strategy-version-id="boundProfile?.activeVersionId || undefined"
      :timeframe="filters.timeframe"
      :ea-param-names="boundProfileParamNames"
      @launch-evolution="(draft) => emit('launch-evolution', draft)"
    />
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue';
import { ElMessage } from 'element-plus';
import { useAlphaRsiStore } from '@/stores/alphaRsiStore';
import {
  fetchAttributionHeatmap,
  fetchAttributionSummary,
  fetchDiagnoses,
  fetchDimensionlessFactors,
  fetchEaProfiles,
  fetchExitDiagnostics,
  fetchFactorMining,
  fetchMt5BacktestArchives,
  fetchReconcile,
  importAlphaRsiFromMt5Archive,
  importAlphaRsiSample,
  importAlphaRsiSnapshots,
  triggerAiDiagnosis,
  type Mt5ArchiveLite
} from '@/api/alphaRsi';
import type {
  AttributionSummary,
  DiagnosisRecord,
  EaProfileRecord,
  ExitDiagnosticsResponse,
  FactorMiningResponse,
  HeatmapResponse,
  MinedRuleCandidate,
  ReconcileResponse,
  SeedCampaignDraft
} from '@/types/alphaRsi';
import { readTextFileAutoEncoding } from '@/utils/fileEncoding';
import AiPatternCopilotCard, { type AiCopilotRunPayload } from './AiPatternCopilotCard.vue';
import AlphaRsiAttributionFilterBar from './AlphaRsiAttributionFilterBar.vue';
import AlphaRsiImportDialogs from './AlphaRsiImportDialogs.vue';
import FactorHeatmapCard from './FactorHeatmapCard.vue';
import FactorMiningCard from './FactorMiningCard.vue';
import ExitDiagnosticsCard from './ExitDiagnosticsCard.vue';
import AttributionAiDrawer from './AttributionAiDrawer.vue';

const emit = defineEmits<{
  (e: 'data-changed'): void;
  (e: 'launch-evolution', draft: SeedCampaignDraft): void;
}>();

const alphaStore = useAlphaRsiStore();
const isAdmin = computed(() => alphaStore.isAdmin);
const effectiveRunMode = computed(() => (filters.runMode === 'COMPARE' ? 'ALL' : filters.runMode));
const TIMEFRAME_OPTIONS = ['M1', 'M5', 'M10', 'M15', 'M30', 'H1', 'H4', 'D1'];
const profiles = ref<EaProfileRecord[]>([]);

const DEFAULT_FACTOR_OPTIONS = [
  { label: '交易盘口时段', value: 'session_bucket' },
  { label: 'UTC 小时', value: 'hour_utc' },
  { label: '星期 (UTC)', value: 'weekday_utc' },
  { label: '60m ATR 分位', value: 'atr_pct_rank_60m' },
  { label: 'M1 ATR (pips)', value: 'atr_m1_pips' },
  { label: 'M5 ATR (pips)', value: 'atr_m5_pips' },
  { label: '5s 波动/ATR', value: 'move_5s_atr_ratio' },
  { label: '30s 波动/ATR', value: 'move_30s_atr_ratio' },
  { label: '点差/ATR 比', value: 'spread_atr_ratio' },
  { label: '点差 (pips)', value: 'spread_pips' },
  { label: '偏离 EMA20 (ATR)', value: 'dist_ema20_atr' },
  { label: '30s Tick 频率 Z-Score', value: 'tick_rate_zscore_30s' },
  { label: '持仓时长 (秒)', value: 'hold_duration_sec' },
  { label: '事件前距离 (分)', value: 'mins_to_high_impact_event' },
  { label: '事件后距离 (分)', value: 'mins_since_high_impact_event' },
  { label: '行情五态', value: 'regime_state' }
];
const factorOptions = ref<Array<{ label: string; value: string }>>(DEFAULT_FACTOR_OPTIONS);

async function loadFactorOptions(): Promise<void> {
  try {
    const specs = await fetchDimensionlessFactors();
    if (Array.isArray(specs) && specs.length > 0) {
      factorOptions.value = specs.map((s) => ({ label: s.label || s.key, value: s.key }));
    }
  } catch {
    // Keep bundled dimensionless fallback options when offline
  }
}

const heatmapPresets = [
  { label: '时段 × ATR分位', x: 'session_bucket', y: 'atr_pct_rank_60m' },
  { label: '时段 × 持仓时长', x: 'session_bucket', y: 'hold_duration_sec' },
  { label: '5s波动/ATR × 点差/ATR', x: 'move_5s_atr_ratio', y: 'spread_atr_ratio' },
  { label: '事件前距离 × ATR分位', x: 'mins_to_high_impact_event', y: 'atr_pct_rank_60m' },
  { label: '偏离EMA20 × 持仓时长', x: 'dist_ema20_atr', y: 'hold_duration_sec' }
];

const filters = reactive({
  profileId: '' as string,
  symbol: 'XAUUSD',
  timeframe: 'M5',
  runMode: 'ALL',
  signalAction: 'EXECUTED',
  magicNumber: undefined as number | undefined,
  timeRange: null as [string, string] | null,
  tzMode: 'UTC' as 'UTC' | 'BJT'
});

const boundProfile = computed<EaProfileRecord | null>(() => {
  if (!filters.profileId) return null;
  return profiles.value.find((p) => p.profileId === filters.profileId) ?? null;
});

const boundProfileParamNames = computed<string[]>(() => {
  if (!boundProfile.value?.paramBounds) return [];
  return Object.keys(boundProfile.value.paramBounds);
});

const latestDiagnosis = computed<DiagnosisRecord | null>(() => {
  return activeDiagnosis.value ?? diagnoses.value[0] ?? null;
});

function onProfileChange(profileId: string): void {
  const p = profiles.value.find((item) => item.profileId === profileId);
  if (p) {
    if (p.symbol) filters.symbol = p.symbol;
    if (p.magicNumber != null) filters.magicNumber = p.magicNumber;
    if (p.defaultTimeframe) filters.timeframe = p.defaultTimeframe;
  }
  void refreshAll();
}

function handleImportCommand(command: string): void {
  if (command === 'mt5-archive') {
    void openMt5ArchiveDialog();
  } else if (command === 'csv-jsonl') {
    importDialogVisible.value = true;
  } else if (command === 'fixture') {
    void loadSyntheticFixture();
  }
}

async function loadProfiles(): Promise<void> {
  try {
    profiles.value = await fetchEaProfiles();
    if (!filters.profileId && profiles.value.length > 0) {
      const matched = profiles.value.find((p) => p.symbol === filters.symbol) ?? profiles.value[0];
      filters.profileId = matched.profileId;
      if (matched.defaultTimeframe) filters.timeframe = matched.defaultTimeframe;
    }
  } catch {
    // Profile binding is optional when offline or unconfigured
  }
}

function resolveTimeBounds(): { fromUtcMs: number | null; toUtcMs: number | null } {
  if (!filters.timeRange || filters.timeRange.length !== 2) {
    return { fromUtcMs: null, toUtcMs: null };
  }
  const suffix = filters.tzMode === 'BJT' ? '+08:00' : 'Z';
  const parseTs = (raw: string): number | null => {
    const iso = raw.trim().replace(' ', 'T') + suffix;
    const ms = Date.parse(iso);
    return Number.isFinite(ms) ? ms : null;
  };
  return {
    fromUtcMs: parseTs(filters.timeRange[0]),
    toUtcMs: parseTs(filters.timeRange[1])
  };
}

function applyPreset(x: string, y: string): void {
  heatmapParams.xFactor = x;
  heatmapParams.yFactor = y;
  void loadHeatmap();
}

const heatmapParams = reactive({
  xFactor: 'session_bucket',
  yFactor: 'atr_pct_rank_60m',
  bins: 5,
  metric: 'expectancy_r'
});

const summary = ref<AttributionSummary | null>(null);
const heatmap = ref<HeatmapResponse | null>(null);
const exitDiagnostics = ref<ExitDiagnosticsResponse | null>(null);
const factorMiningResult = ref<FactorMiningResponse | null>(null);
const reconcileResult = ref<ReconcileResponse | null>(null);
const diagnoses = ref<DiagnosisRecord[]>([]);
const activeDiagnosis = ref<DiagnosisRecord | null>(null);
const drawerVisible = ref(false);

const refreshing = ref(false);
const miningFactors = ref(false);
const loadingSample = ref(false);
const diagnosing = ref(false);
const importing = ref(false);
const importDialogVisible = ref(false);
const mt5ArchiveDialogVisible = ref(false);
const loadingArchives = ref(false);
const importingArchive = ref(false);
const mt5Archives = ref<Mt5ArchiveLite[]>([]);
const archiveImportForm = reactive({
  archiveId: '',
  datasetRole: 'TRAIN' as 'UNASSIGNED' | 'TRAIN' | 'VALID' | 'LIVE_OBS',
  magicNumber: 0 as number | null
});
let refreshSeq = 0;
let heatmapSeq = 0;

const importForm = reactive({
  runMode: 'BACKTEST' as 'LIVE' | 'DEMO' | 'BACKTEST',
  datasetRole: 'TRAIN' as 'UNASSIGNED' | 'TRAIN' | 'VALID' | 'LIVE_OBS',
  sourceRefId: 'manual_import',
  content: ''
});

function formatSigned(v: number | null | undefined, digits: number): string {
  if (v == null || Number.isNaN(v)) return '--';
  return `${v >= 0 ? '+' : ''}${v.toFixed(digits)}`;
}

function valueTone(v: number | null | undefined): string {
  if (v == null || v === 0) return '';
  return v > 0 ? 'pos' : 'neg';
}

async function openMt5ArchiveDialog(): Promise<void> {
  mt5ArchiveDialogVisible.value = true;
  loadingArchives.value = true;
  try {
    mt5Archives.value = await fetchMt5BacktestArchives(filters.symbol || undefined);
    if (!archiveImportForm.archiveId && mt5Archives.value.length > 0) {
      archiveImportForm.archiveId = mt5Archives.value[0].archiveId;
    }
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '加载 MT5 回测存档列表失败');
  } finally {
    loadingArchives.value = false;
  }
}

async function submitImportFromArchive(): Promise<void> {
  if (!archiveImportForm.archiveId) {
    ElMessage.warning('请先选择一条 MT5 回测存档');
    return;
  }
  importingArchive.value = true;
  try {
    const res = await importAlphaRsiFromMt5Archive({
      archiveId: archiveImportForm.archiveId,
      datasetRole: archiveImportForm.datasetRole,
      magicNumber: archiveImportForm.magicNumber ?? 0
    });
    ElMessage.success(`已从 MT5 存档导入 ${res.inserted} 笔成交归因（跳过重复 ${res.skippedDuplicates}）`);
    mt5ArchiveDialogVisible.value = false;
    heatmapParams.xFactor = 'session_bucket';
    heatmapParams.yFactor = 'hold_duration_sec';
    emit('data-changed');
    await refreshAll();
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '从 MT5 存档导入失败');
  } finally {
    importingArchive.value = false;
  }
}

async function loadSummary(): Promise<void> {
  const { fromUtcMs, toUtcMs } = resolveTimeBounds();
  summary.value = await fetchAttributionSummary({
    symbol: filters.symbol,
    runMode: effectiveRunMode.value,
    magicNumber: filters.magicNumber ?? null,
    signalAction: filters.signalAction,
    fromUtcMs,
    toUtcMs
  });
}

async function loadHeatmap(): Promise<void> {
  const seq = ++heatmapSeq;
  try {
    const { fromUtcMs, toUtcMs } = resolveTimeBounds();
    const res = await fetchAttributionHeatmap({
      symbol: filters.symbol,
      runMode: effectiveRunMode.value,
      magicNumber: filters.magicNumber ?? null,
      signalAction: filters.signalAction,
      fromUtcMs,
      toUtcMs,
      xFactor: heatmapParams.xFactor,
      yFactor: heatmapParams.yFactor,
      bins: heatmapParams.bins,
      metric: heatmapParams.metric
    });
    if (seq === heatmapSeq) {
      heatmap.value = res;
    }
  } catch (err: unknown) {
    if (seq === heatmapSeq) {
      ElMessage.error(err instanceof Error ? err.message : '加载因子热力图失败');
    }
  }
}

async function loadDiagnoses(): Promise<void> {
  try {
    diagnoses.value = await fetchDiagnoses(filters.symbol, 15);
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '加载 AI 诊断历史失败');
  }
}

async function loadExitDiagnostics(): Promise<void> {
  try {
    const { fromUtcMs, toUtcMs } = resolveTimeBounds();
    exitDiagnostics.value = await fetchExitDiagnostics({
      symbol: filters.symbol,
      runMode: effectiveRunMode.value,
      magicNumber: filters.magicNumber ?? null,
      fromUtcMs,
      toUtcMs
    });
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '加载出场效率分析失败');
  }
}

const compareParams = reactive({
  liveSourceRefId: '',
  backtestSourceRefId: '',
  toleranceSec: 5
});

const mixedModeBreakdownText = computed(() => {
  const bd = summary.value?.breakdownByRunMode;
  if (!bd) return '';
  const keys = Object.keys(bd);
  if (keys.length <= 1) return '';
  return keys
    .map((k) => {
      const m = bd[k];
      return `${k}: n=${m.executedCount}, 净利 $${m.netProfitUsd.toFixed(2)}, 期望 ${m.expectancyR >= 0 ? '+' : ''}${m.expectancyR.toFixed(3)}R`;
    })
    .join(' ｜ ');
});

async function onSnapshotFileSelected(ev: Event): Promise<void> {
  const input = ev.target as HTMLInputElement;
  const file = input.files?.[0];
  if (!file) return;
  try {
    importForm.content = await readTextFileAutoEncoding(file);
    if (!importForm.sourceRefId || importForm.sourceRefId === 'manual_import') {
      importForm.sourceRefId = file.name.replace(/\.[^.]+$/, '');
    }
    ElMessage.success(`已读取文件 ${file.name} (${importForm.content.length} 字符)`);
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '读取快照文件失败');
  } finally {
    input.value = '';
  }
}

async function loadReconcile(): Promise<void> {
  try {
    const { fromUtcMs, toUtcMs } = resolveTimeBounds();
    reconcileResult.value = await fetchReconcile({
      symbol: filters.symbol,
      liveSourceRefId: compareParams.liveSourceRefId.trim() || undefined,
      backtestSourceRefId: compareParams.backtestSourceRefId.trim() || undefined,
      magicNumber: filters.magicNumber ?? null,
      fromUtcMs,
      toUtcMs,
      toleranceSec: compareParams.toleranceSec
    });
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '加载实盘/回测偏差对账失败');
  }
}

async function refreshAll(): Promise<void> {
  const seq = ++refreshSeq;
  refreshing.value = true;
  try {
    const { fromUtcMs, toUtcMs } = resolveTimeBounds();
    const [sumRes, hmRes, exitRes, recRes, diagRes] = await Promise.all([
      fetchAttributionSummary({
        symbol: filters.symbol,
        runMode: effectiveRunMode.value,
        magicNumber: filters.magicNumber ?? null,
        signalAction: filters.signalAction,
        fromUtcMs,
        toUtcMs
      }),
      fetchAttributionHeatmap({
        symbol: filters.symbol,
        runMode: effectiveRunMode.value,
        magicNumber: filters.magicNumber ?? null,
        signalAction: filters.signalAction,
        fromUtcMs,
        toUtcMs,
        xFactor: heatmapParams.xFactor,
        yFactor: heatmapParams.yFactor,
        bins: heatmapParams.bins,
        metric: heatmapParams.metric
      }),
      fetchExitDiagnostics({
        symbol: filters.symbol,
        runMode: effectiveRunMode.value,
        magicNumber: filters.magicNumber ?? null,
        fromUtcMs,
        toUtcMs
      }),
      fetchReconcile({
        symbol: filters.symbol,
        liveSourceRefId: compareParams.liveSourceRefId.trim() || undefined,
        backtestSourceRefId: compareParams.backtestSourceRefId.trim() || undefined,
        magicNumber: filters.magicNumber ?? null,
        fromUtcMs,
        toUtcMs,
        toleranceSec: compareParams.toleranceSec
      }),
      fetchDiagnoses(filters.symbol, 15)
    ]);
    if (seq !== refreshSeq) return;
    summary.value = sumRes;
    heatmap.value = hmRes;
    exitDiagnostics.value = exitRes;
    reconcileResult.value = recRes;
    diagnoses.value = diagRes;
  } catch (err: unknown) {
    if (seq === refreshSeq) {
      ElMessage.error(err instanceof Error ? err.message : '加载归因数据失败');
    }
  } finally {
    if (seq === refreshSeq) {
      refreshing.value = false;
    }
  }
}

async function loadSyntheticFixture(): Promise<void> {
  loadingSample.value = true;
  try {
    const res = await importAlphaRsiSample();
    ElMessage.success(`已导入 ${res.inserted} 条合成测试夹具（跳过重复 ${res.skippedDuplicates}）`);
    await refreshAll();
    emit('data-changed');
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '导入夹具失败');
  } finally {
    loadingSample.value = false;
  }
}

async function submitImport(): Promise<void> {
  if (!importForm.content.trim()) {
    ElMessage.warning('请粘贴 CSV 或 JSONL 内容');
    return;
  }
  importing.value = true;
  try {
    const res = await importAlphaRsiSnapshots({
      runMode: importForm.runMode,
      datasetRole: importForm.datasetRole,
      sourceRefId: importForm.sourceRefId || 'manual_import',
      content: importForm.content
    });
    ElMessage.success(`导入完成：新增 ${res.inserted} 条，跳过重复 ${res.skippedDuplicates} 条`);
    importDialogVisible.value = false;
    importForm.content = '';
    await refreshAll();
    emit('data-changed');
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '导入失败');
  } finally {
    importing.value = false;
  }
}

async function runDiagnosisWithOptions(opts?: AiCopilotRunPayload): Promise<void> {
  diagnosing.value = true;
  try {
    const { fromUtcMs, toUtcMs } = resolveTimeBounds();
    const rec = await triggerAiDiagnosis({
      symbol: filters.symbol,
      runMode: effectiveRunMode.value,
      magicNumber: filters.magicNumber ?? null,
      signalAction: filters.signalAction,
      fromUtcMs,
      toUtcMs,
      xFactor: heatmapParams.xFactor,
      yFactor: heatmapParams.yFactor,
      profileId: boundProfile.value?.profileId ?? null,
      strategyVersionId: boundProfile.value?.activeVersionId ?? null,
      timeframe: filters.timeframe || null,
      researchMode: opts?.researchMode ?? 'AUTO',
      userPrompt: opts?.userPrompt || null,
      eaParamNames: opts?.eaParamNames?.length ? opts.eaParamNames : boundProfileParamNames.value
    });
    activeDiagnosis.value = rec;
    await loadDiagnoses();
    ElMessage.success(
      opts?.researchMode === 'GUIDED'
        ? 'AI Agent 协作分析完成，已生成策略修改建议'
        : 'AI Agent 自动扫描完成，已更新盈利/失血规律'
    );
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : 'AI 归因分析失败');
  } finally {
    diagnosing.value = false;
  }
}

function openDiagnosis(rec: DiagnosisRecord): void {
  activeDiagnosis.value = rec;
  drawerVisible.value = true;
}

function launchEvolutionFromRule(rule: MinedRuleCandidate): void {
  const condLabel = (rule.conditions || [])
    .map((c) => `${c.abs_value ? `|${c.feature}|` : c.feature}${c.op}${c.threshold}`)
    .join(' & ');
  emit('launch-evolution', {
    diagnosisId: diagnoses.value[0]?.diagnosisId ?? '',
    campaignName: `L2 挖掘规则 · ${rule.direction} ${condLabel}`.slice(0, 64),
    evolutionLevel: 'L2_DSL',
    symbol: filters.symbol || 'XAUUSD',
    profileId: boundProfile.value?.profileId,
    strategyVersionId: boundProfile.value?.activeVersionId || undefined,
    timeframe: filters.timeframe || undefined,
    proposedChangeSummary: rule.rationale || `${rule.action} ${rule.direction}: ${condLabel}`
  });
}

async function runFactorMining(): Promise<void> {
  miningFactors.value = true;
  try {
    const { fromUtcMs, toUtcMs } = resolveTimeBounds();
    factorMiningResult.value = await fetchFactorMining({
      symbol: filters.symbol,
      runMode: effectiveRunMode.value,
      magicNumber: filters.magicNumber ?? null,
      fromUtcMs,
      toUtcMs,
      quantileBins: 5,
      minBucketSamples: 15,
      fdrAlpha: 0.10,
      maxRules: 6
    });
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '全因子挖掘扫描失败');
  } finally {
    miningFactors.value = false;
  }
}

onMounted(() => {
  void loadFactorOptions();
  void loadProfiles();
  void refreshAll();
});
</script>

<style scoped>
.rsi-attribution-pane {
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.kpi-grid {
  display: grid;
  grid-template-columns: repeat(6, minmax(0, 1fr));
  gap: 10px;
}
@media (max-width: 1280px) {
  .kpi-grid {
    grid-template-columns: repeat(3, minmax(0, 1fr));
  }
}
.kpi-card {
  background: var(--bg-card);
  border: 1px solid var(--border-hairline);
  border-radius: var(--radius-card);
  padding: 12px 14px;
}
.kpi-label {
  font-size: 12px;
  color: var(--text-tertiary);
}
.kpi-value {
  font-size: 20px;
  font-weight: 700;
  margin: 4px 0 2px;
  color: var(--text-primary);
}
.kpi-value.pos { color: #10b981; }
.kpi-value.neg { color: #ef4444; }
.kpi-sub {
  font-size: 11px;
  color: var(--text-tertiary);
}
</style>
