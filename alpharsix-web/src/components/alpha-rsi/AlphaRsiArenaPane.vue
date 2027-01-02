<template>
  <div class="arena-pane">
    <el-alert
      title="受控进化竞技场（L1 .set 变异 + 四重防过拟合门禁 + 不可擦除试错账本）"
      description="仅允许在 TRAIN_VALID 区间运行，强制保留 Purge/Embargo 隔断期并物理禁止 HOLDOUT 盲测数据进入；战役创建后冻结全部门禁快照。"
      type="info"
      show-icon
      :closable="false"
    />

    <el-card shadow="never">
      <template #header>
        <div class="card-hdr">
          <span>进化战役列表</span>
          <div class="hdr-actions">
            <el-button size="small" :loading="loading" @click="loadAll(false)">刷新</el-button>
            <el-button size="small" type="primary" :disabled="!isAdmin" @click="openCreateDialog">新建战役</el-button>
          </div>
        </div>
      </template>

      <el-table
        v-if="store.campaigns.length"
        :data="store.campaigns"
        size="small"
        highlight-current-row
        @current-change="onSelectCampaign"
      >
        <el-table-column prop="campaignName" label="战役名称" min-width="160" />
        <el-table-column label="冻结版本" width="135">
          <template #default="{ row }">
            <el-tag v-if="row.legacyUnverified" size="small" type="danger" effect="plain">
              LEGACY只读
            </el-tag>
            <el-tag v-else-if="row.strategyVersionId" size="small" type="info" effect="plain" class="mono">
              {{ row.strategyVersionId.slice(0, 12) }}
            </el-tag>
            <span v-else>-</span>
          </template>
        </el-table-column>
        <el-table-column prop="symbol" label="品种" width="85" />
        <el-table-column label="周期" width="74">
          <template #default="{ row }">
            <el-tag size="small" type="info" effect="plain">{{ row.timeframe || 'M15' }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="evolutionLevel" label="层级" width="105" />
        <el-table-column label="隔断期" width="85">
          <template #default="{ row }">{{ row.embargoSec ?? 3600 }}s</template>
        </el-table-column>
        <el-table-column label="进度" width="95">
          <template #default="{ row }">{{ row.currentGeneration }} / {{ row.maxGenerations }}</template>
        </el-table-column>
        <el-table-column prop="totalTrialsN" label="累计试错 N" width="95" />
        <el-table-column label="最佳 Fitness" width="105">
          <template #default="{ row }">
            {{ row.bestFitnessScore != null ? row.bestFitnessScore.toFixed(4) : '-' }}
          </template>
        </el-table-column>
        <el-table-column label="状态" width="118">
          <template #default="{ row }">
            <el-tag
              size="small"
              :type="row.status === 'RUNNING' ? 'success' : (row.status === 'FAILED' || row.status === 'BUDGET_EXCEEDED') ? 'danger' : (row.status === 'STOPPED' || row.status === 'EARLY_STOPPED') ? 'warning' : 'info'"
            >
              {{ row.status }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="控制" width="130" align="right">
          <template #default="{ row }">
            <el-button
              v-if="row.status !== 'RUNNING' && row.status !== 'COMPLETED'"
              link
              type="success"
              size="small"
              :disabled="!isAdmin || Boolean(row.legacyUnverified)"
              @click.stop="handleStart(row)"
            >
              启动
            </el-button>
            <el-button
              v-if="row.status === 'RUNNING'"
              link
              type="danger"
              size="small"
              :disabled="!isAdmin"
              @click.stop="handleStop(row)"
            >
              中止
            </el-button>
          </template>
        </el-table-column>
      </el-table>
      <el-empty v-else description="暂无进化战役，请先在「① 策略资产与选参」登记 EA 策略并识别参数后点击「新建战役」" />
    </el-card>

    <!-- Multi-Timeframe Comparison of Sibling Campaigns for Same Frozen Version -->
    <MultiTfComparisonCard
      :campaigns="store.campaigns"
      :selected-campaign="selectedCampaign"
      @select="selectCampaignById"
    />

    <!-- Frozen Policy & Split Snapshot of Selected Campaign -->
    <el-card v-if="selectedCampaign" shadow="never">
      <template #header>
        <div class="card-hdr">
          <span>战役冻结规格与门禁快照（创建时锁定，不受后续全局配置修改影响）</span>
          <el-tag size="small" effect="plain">{{ selectedCampaign.campaignId }}</el-tag>
        </div>
      </template>
      <div class="frozen-strip">
        <el-tag v-if="selectedCampaign.legacyUnverified" size="small" type="danger" effect="plain">
          LEGACY_UNVERIFIED（仅只读审计）
        </el-tag>
        <el-tag v-else-if="selectedCampaign.strategyVersionId" size="small" type="primary" effect="plain">
          版本: {{ selectedCampaign.strategyVersionId }}
        </el-tag>
        <el-tag v-if="selectedCampaign.manifestSha256" size="small" type="info" effect="plain">
          Manifest: {{ selectedCampaign.manifestSha256.slice(0, 10) }}
        </el-tag>
        <el-tag size="small" effect="plain">
          TRAIN: {{ fmtDate(selectedCampaign.trainStartUtcMs) }} ~ {{ fmtDate(selectedCampaign.trainEndUtcMs) }}
        </el-tag>
        <el-tag size="small" type="warning" effect="plain">
          Embargo: {{ selectedCampaign.embargoSec ?? 3600 }}s
        </el-tag>
        <el-tag size="small" effect="plain">
          VALID: {{ fmtDate(selectedCampaign.validStartUtcMs) }} ~ {{ fmtDate(selectedCampaign.validEndUtcMs) }}
        </el-tag>
        <el-tag size="small" type="info" effect="plain">周期: {{ selectedCampaign.timeframe || 'M15' }}</el-tag>
        <el-tag
          v-if="selectedCampaign.targetParamKeys?.length"
          size="small"
          type="primary"
          effect="plain"
        >
          研究参数 ({{ selectedCampaign.targetParamKeys.length }}): {{ selectedCampaign.targetParamKeys.slice(0, 4).join(', ') }}{{ selectedCampaign.targetParamKeys.length > 4 ? '...' : '' }}
        </el-tag>
        <el-tag size="small" type="info" effect="plain">WFA {{ selectedCampaign.wfaFolds }} 折</el-tag>
        <el-tag v-if="selectedCampaign.regimeFilter" size="small" type="success" effect="plain">
          五态专项: {{ selectedCampaign.regimeFilter }}
        </el-tag>
        <el-tag
          v-if="selectedCampaign.budgetConfig?.requireBaselineAnchor === true"
          size="small"
          type="success"
          effect="plain"
        >
          基线正收益门禁: 已启用
        </el-tag>
        <el-tag
          v-for="item in frozenPolicyTags"
          :key="item.label"
          size="small"
          type="info"
          effect="plain"
        >
          {{ item.label }}: {{ item.value }}
        </el-tag>
      </div>
      <div v-if="selectedCampaign.stopReason || selectedCampaign.activeMt5JobId" class="campaign-status-line">
        <el-tag
          v-if="selectedCampaign.activeMt5JobId"
          size="small"
          type="primary"
          effect="plain"
          style="cursor: pointer"
          @click="copyJobId(selectedCampaign.activeMt5JobId)"
        >
          挂起 MT5 Job: {{ selectedCampaign.activeMt5JobId }}（点击复制）
        </el-tag>
        <span v-if="selectedCampaign.stopReason" class="hint-txt">
          状态说明：{{ selectedCampaign.stopReason }}
        </span>
      </div>
      <div v-if="p2ProfilingSummary" class="frozen-strip" style="margin-top: 8px">
        <el-tag size="small" type="info" effect="plain" class="mono">
          P50/P95 耗时: {{ p2ProfilingSummary.p50Text }} / {{ p2ProfilingSummary.p95Text }}
        </el-tag>
        <el-tag size="small" type="info" effect="plain" class="mono">
          吞吐估算: {{ p2ProfilingSummary.trialsPerHourText }}
        </el-tag>
        <el-tag
          v-if="p2ProfilingSummary.cacheHits > 0"
          size="small"
          type="success"
          effect="plain"
          class="mono"
        >
          指纹缓存命中: {{ p2ProfilingSummary.cacheHits }} 次（节省 {{ p2ProfilingSummary.savedText }}，不计作新增独立样本）
        </el-tag>
        <el-tag size="small" effect="plain" class="mono">
          阶段分布: 通过 {{ p2ProfilingSummary.passed }} · 门禁淘汰 {{ p2ProfilingSummary.rejectedGates }} · 编译失败 {{ p2ProfilingSummary.failedCompile }}
        </el-tag>
      </div>
    </el-card>

    <HarnessPipelineStepper
      :campaign="selectedCampaign"
      :sse-connected="sseConnected"
      :connection-state="connectionState"
      :last-sync-at-utc-ms="lastSyncAtUtcMs"
      :poll-error="pollError"
      :trials="trials"
    />
    <el-alert
      v-if="pollError"
      :title="`实时同步异常：${pollError}（当前展示为最后成功时刻快照）`"
      type="error"
      show-icon
      :closable="false"
    />

    <el-card v-if="trials.length > 0" shadow="never">
      <template #header>
        <div class="card-hdr">
          <span>代际适应度演进曲线（OOS Fitness vs IS 期望 vs 历史最佳）</span>
          <el-tag size="small" type="info" effect="plain">{{ trials.length }} 次试错</el-tag>
        </div>
      </template>
      <div ref="fitnessChartRef" class="fitness-chart" />
    </el-card>

    <el-card shadow="never">
      <template #header>
        <div class="card-hdr">
          <span>不可擦除试错账本 (Trials Ledger)</span>
          <div class="hdr-actions">
            <el-radio-group v-model="trialFilter" size="small">
              <el-radio-button value="ALL">全部</el-radio-button>
              <el-radio-button value="PASSED">仅通过</el-radio-button>
              <el-radio-button value="REJECTED">仅拦截</el-radio-button>
            </el-radio-group>
            <el-tag v-if="selectedCampaign" size="small" effect="plain">
              {{ selectedCampaign.campaignName }}
            </el-tag>
          </div>
        </div>
      </template>
      <el-table
        v-if="filteredTrials.length"
        :data="filteredTrials"
        size="small"
        style="cursor: pointer"
        @row-click="openTrialDrawer"
      >
        <el-table-column prop="trialSeqNo" label="#" width="60" />
        <el-table-column prop="generation" label="代数" width="70" />
        <el-table-column prop="mutationType" label="变异" width="95" />
        <el-table-column label="父本 / 变异参数" min-width="175" show-overflow-tooltip>
          <template #default="{ row }">
            <span class="mono">{{ formatTrialGeneSummary(row) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="结果" width="245">
          <template #default="{ row }">
            <el-tag
              size="small"
              :type="row.finalVerdict === 'PASSED' ? 'success' : (row.rejectCode === 'BASELINE_ANCHOR' ? 'info' : 'danger')"
            >
              {{ row.rejectCode === 'BASELINE_ANCHOR' ? 'BASELINE' : row.finalVerdict }}
            </el-tag>
            <el-tag
              v-if="isSnapshotMissing(row)"
              size="small"
              type="warning"
              effect="plain"
              style="margin-left: 4px"
            >
              缺快照
            </el-tag>
            <el-tag
              v-if="isCacheHitTrial(row)"
              size="small"
              type="info"
              effect="plain"
              style="margin-left: 4px"
            >
              CACHE
            </el-tag>
            <el-tag
              v-if="paretoTrialIds.has(row.trialId)"
              size="small"
              type="warning"
              effect="plain"
              style="margin-left: 4px"
            >
              Pareto
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="耗时" width="84">
          <template #default="{ row }">
            <span class="mono">{{ formatDurationMs(row.durationMs) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="Fitness" width="90">
          <template #default="{ row }">{{ row.fitnessScore != null ? row.fitnessScore.toFixed(4) : '-' }}</template>
        </el-table-column>
        <el-table-column label="相对基线" width="110">
          <template #default="{ row }">
            <span class="mono">{{ formatBaselineDelta(row) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="OOS t / DSR" width="115">
          <template #default="{ row }">
            <span class="mono">{{ formatOosSignificance(row) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="多重检验折损" width="100">
          <template #default="{ row }">{{ row.deflatedPenalty != null ? row.deflatedPenalty.toFixed(4) : '-' }}</template>
        </el-table-column>
        <el-table-column prop="rejectDetail" label="门禁/拦截说明" min-width="200" show-overflow-tooltip />
        <el-table-column label="详情" width="80" align="right">
          <template #default="{ row }">
            <el-button link type="primary" size="small" @click.stop="openTrialDrawer(row)">Diff</el-button>
          </template>
        </el-table-column>
      </el-table>
      <el-empty v-else description="选择战役后展示不可擦除试错账本" />
    </el-card>

    <el-card v-if="memories.length" shadow="never">
      <template #header>
        <div class="card-hdr"><span>进化教训记忆库</span></div>
      </template>
      <el-table :data="memories" size="small">
        <el-table-column prop="lessonType" label="类型" width="140" />
        <el-table-column prop="summaryText" label="摘要" min-width="200" />
        <el-table-column prop="actionableRule" label="建议规则" min-width="220" />
      </el-table>
    </el-card>

    <CreateCampaignDialog
      v-model:visible="createVisible"
      :seed-draft="activeSeedDraft"
      @created="onCampaignCreated"
    />

    <TrialDiffDrawer v-model:visible="diffDrawerVisible" :trial="activeTrial" />
  </div>
</template>

<script setup lang="ts">
import { computed, nextTick, onMounted, ref, watch } from 'vue';
import { ElMessage } from 'element-plus';
import { useECharts } from '@/composables/useECharts';
import { useSseStream } from '@/composables/useSseStream';
import {
  fetchCampaignMemories,
  fetchCampaignTrials,
  startCampaign,
  stopCampaign
} from '@/api/alphaRsi';
import { useAlphaRsiStore } from '@/stores/alphaRsiStore';
import { useThemeStore } from '@/stores/themeStore';
import { getChartPalette } from '@/styles/chartTheme';
import type {
  CampaignRecord,
  EvolutionMemoryRecord,
  SeedCampaignDraft,
  TrialRecord
} from '@/types/alphaRsi';
import CreateCampaignDialog from './CreateCampaignDialog.vue';
import HarnessPipelineStepper from './HarnessPipelineStepper.vue';
import MultiTfComparisonCard from './MultiTfComparisonCard.vue';
import TrialDiffDrawer from './TrialDiffDrawer.vue';

const props = defineProps<{
  seedDraft?: SeedCampaignDraft | null;
}>();

const emit = defineEmits<{
  (e: 'seed-consumed'): void;
}>();

const store = useAlphaRsiStore();
const themeStore = useThemeStore();
const isAdmin = computed(() => store.isAdmin);

function formatTrialGeneSummary(row: TrialRecord): string {
  const parentTag = row.parentTrialId ? `↖${row.parentTrialId.slice(0, 8)}` : 'ROOT';
  const params = row.mutatedParams;
  if (!params || typeof params !== 'object' || !Object.keys(params).length) {
    return parentTag;
  }
  const kv = Object.entries(params)
    .slice(0, 2)
    .map(([k, v]) => `${k}=${typeof v === 'number' ? Number(v.toFixed(3)) : String(v)}`)
    .join(', ');
  return `${parentTag} · ${kv}`;
}

function formatOosSignificance(row: TrialRecord): string {
  const gv = row.gatesVerdict as Record<string, unknown> | undefined;
  const tVal = gv && typeof gv.oos_t_stat === 'number' ? gv.oos_t_stat : null;
  const dsr = gv && typeof gv.deflated_sharpe_ratio === 'number' ? gv.deflated_sharpe_ratio : null;
  if (tVal == null && dsr == null) return '-';
  const tStr = tVal != null ? `t=${tVal.toFixed(2)}` : '';
  const dStr = dsr != null ? `${Math.round(dsr * 100)}%` : '';
  return [tStr, dStr].filter(Boolean).join(' / ');
}

function isCacheHitTrial(row: TrialRecord): boolean {
  const gr = row.guardrailReport as Record<string, unknown> | undefined;
  return Boolean(gr && gr.cache_hit === true);
}

function formatDurationMs(ms?: number | null): string {
  if (ms == null || !Number.isFinite(ms) || ms <= 0) return '-';
  if (ms < 1000) return `${Math.round(ms)}ms`;
  return `${(ms / 1000).toFixed(1)}s`;
}

const p2ProfilingSummary = computed(() => {
  if (!trials.value.length) return null;
  const nonCachedDurations = trials.value
    .filter((t) => !isCacheHitTrial(t) && typeof t.durationMs === 'number' && t.durationMs > 0)
    .map((t) => Number(t.durationMs))
    .sort((a, b) => a - b);
  const pickQuantile = (arr: number[], q: number): number | null => {
    if (!arr.length) return null;
    const idx = Math.min(arr.length - 1, Math.max(0, Math.floor((arr.length - 1) * q)));
    return arr[idx];
  };
  const p50 = pickQuantile(nonCachedDurations, 0.5);
  const p95 = pickQuantile(nonCachedDurations, 0.95);
  const avgMs = nonCachedDurations.length
    ? nonCachedDurations.reduce((acc, v) => acc + v, 0) / nonCachedDurations.length
    : null;
  const trialsPerHour = avgMs && avgMs > 0 ? Math.round(3_600_000 / avgMs) : null;

  let cacheHits = 0;
  let savedMs = 0;
  let passed = 0;
  let rejectedGates = 0;
  let failedCompile = 0;
  for (const t of trials.value) {
    if (isCacheHitTrial(t)) {
      cacheHits += 1;
      const gr = t.guardrailReport as Record<string, unknown> | undefined;
      const st = gr?.stage_timings_ms as Record<string, unknown> | undefined;
      const saved = Number(st?.savedBacktestMs ?? 0);
      if (Number.isFinite(saved) && saved > 0) savedMs += saved;
    }
    if (t.finalVerdict === 'PASSED') passed += 1;
    else if (t.finalVerdict === 'FAILED_COMPILE') failedCompile += 1;
    else rejectedGates += 1;
  }
  return {
    p50Text: formatDurationMs(p50),
    p95Text: formatDurationMs(p95),
    trialsPerHourText: trialsPerHour != null ? `~${trialsPerHour} 试错/小时` : '-',
    cacheHits,
    savedText: formatDurationMs(savedMs),
    passed,
    rejectedGates,
    failedCompile
  };
});

const paretoTrialIds = computed<Set<string>>(() => {
  const safeNum = (v: unknown): number => {
    const n = Number(v ?? 0);
    return Number.isFinite(n) ? n : 0;
  };
  const passed = trials.value.filter(
    (t) => t.finalVerdict === 'PASSED'
      && typeof t.fitnessScore === 'number'
      && Number.isFinite(t.fitnessScore)
      && t.fitnessScore > 0
  );
  const objs = passed.map((t) => {
    const oos = (t.oosMetrics || {}) as Record<string, unknown>;
    const stress = (t.stressMetrics || {}) as Record<string, unknown>;
    return [
      safeNum(t.fitnessScore),
      safeNum(oos.wfa_profitable_fold_ratio),
      safeNum(stress.pf)
    ];
  });
  const ids = new Set<string>();
  for (let i = 0; i < passed.length; i++) {
    const a = objs[i];
    let dominated = false;
    for (let j = 0; j < passed.length; j++) {
      if (i === j) continue;
      const b = objs[j];
      if (b[0] >= a[0] && b[1] >= a[1] && b[2] >= a[2] && (b[0] > a[0] || b[1] > a[1] || b[2] > a[2])) {
        dominated = true;
        break;
      }
    }
    if (!dominated) ids.add(passed[i].trialId);
  }
  return ids;
});
const loading = ref(false);
const createVisible = ref(false);
const activeSeedDraft = ref<SeedCampaignDraft | null>(null);
const selectedCampaignId = ref<string | null>(null);
const selectedCampaign = computed<CampaignRecord | null>(
  () => store.campaigns.find((c) => c.campaignId === selectedCampaignId.value) ?? null
);
const trials = ref<TrialRecord[]>([]);
const memories = ref<EvolutionMemoryRecord[]>([]);
const trialFilter = ref<'ALL' | 'PASSED' | 'REJECTED'>('ALL');
const diffDrawerVisible = ref(false);
const activeTrial = ref<TrialRecord | null>(null);
const fitnessChartRef = ref<HTMLElement | null>(null);

const {
  sseConnected,
  connectionState,
  lastSyncAtUtcMs,
  pollError,
  connect: connectSseUrl,
  markSyncSuccess,
  markSyncError
} = useSseStream({
  events: ['ALPHA_RSI_CAMPAIGN_STATE', 'ALPHA_RSI_TRIAL_EVALUATED'],
  onMessage: (_eventName, ev) => {
    const activeId = selectedCampaign.value?.campaignId;
    try {
      const parsed = JSON.parse(String(ev.data || '{}'));
      const targetId = parsed?.payload?.campaignId ?? parsed?.campaignId;
      if (!targetId || targetId === activeId) {
        void loadAll(true);
      }
    } catch {
      void loadAll(true);
    }
  },
  onPoll: () => loadAll(true),
  pollIntervalMs: 5000
});

const fitnessEChart = useECharts(fitnessChartRef, {
  watchTheme: true,
  onRender: (chart) => {
    const palette = getChartPalette(themeStore.isDark);
    const ordered = [...trials.value].sort((a, b) => a.trialSeqNo - b.trialSeqNo);
    const xs = ordered.map((t) => `#${t.trialSeqNo}`);
    const scores = ordered.map((t) => t.fitnessScore ?? 0);
    const isExpSeries = ordered.map((t) => {
      const v = Number(t.isMetrics?.expectancy);
      return Number.isFinite(v) ? Number(v.toFixed(4)) : 0;
    });
    let best = 0;
    const bestLine = scores.map((s) => {
      best = Math.max(best, s);
      return Number(best.toFixed(4));
    });
    chart.setOption({
      animation: false,
      grid: { top: 28, right: 16, bottom: 28, left: 48 },
      tooltip: {
        trigger: 'axis',
        backgroundColor: palette.tooltipBg,
        borderColor: palette.tooltipBorder,
        textStyle: { color: palette.tooltipText }
      },
      legend: { top: 2, right: 8, textStyle: { fontSize: 11, color: palette.axisLabel } },
      xAxis: { type: 'category', data: xs, axisLabel: { color: palette.axisLabel } },
      yAxis: {
        type: 'value',
        name: 'Fitness / IS',
        nameTextStyle: { color: palette.axisLabel },
        axisLabel: { color: palette.axisLabel },
        splitLine: { lineStyle: { color: palette.splitLine } }
      },
      series: [
        { name: 'WFA OOS Fitness', type: 'line', data: scores, symbolSize: 6, itemStyle: { color: palette.accentBlue } },
        { name: 'IS 期望参考', type: 'line', data: isExpSeries, symbolSize: 4, lineStyle: { type: 'dotted', width: 1.5 }, itemStyle: { color: palette.accentOrange } },
        { name: '历史最佳线', type: 'line', data: bestLine, lineStyle: { type: 'dashed', width: 2 }, symbol: 'none', itemStyle: { color: palette.up } }
      ]
    });
  }
});

function connectCampaignSse(campaignId: string | undefined): void {
  connectSseUrl(
    campaignId ? `/api/mt5/alpha-rsi/campaigns/${encodeURIComponent(campaignId)}/stream` : null
  );
}

const filteredTrials = computed(() => {
  if (trialFilter.value === 'PASSED') return trials.value.filter((t) => t.finalVerdict === 'PASSED');
  if (trialFilter.value === 'REJECTED') return trials.value.filter((t) => t.finalVerdict !== 'PASSED');
  return trials.value;
});

function openTrialDrawer(row: TrialRecord): void {
  activeTrial.value = row;
  diffDrawerVisible.value = true;
}

async function handleStart(row: CampaignRecord): Promise<void> {
  try {
    const res = await startCampaign(row.campaignId);
    ElMessage.success(res.message);
    await loadAll();
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '启动战役失败');
  }
}

async function handleStop(row: CampaignRecord): Promise<void> {
  try {
    const res = await stopCampaign(row.campaignId);
    ElMessage.warning(res.message);
    await loadAll();
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '中止战役失败');
  }
}

function renderFitnessChart(): void {
  if (!fitnessChartRef.value || trials.value.length === 0) {
    fitnessEChart.dispose();
    return;
  }
  if (fitnessEChart.chart.value && fitnessEChart.chart.value.getDom() !== fitnessChartRef.value) {
    fitnessEChart.dispose();
  }
  fitnessEChart.render();
}

watch(
  trials,
  () => {
    void nextTick(() => renderFitnessChart());
  },
  { deep: true }
);

watch(
  () => selectedCampaign.value?.campaignId,
  (id) => {
    connectCampaignSse(id);
  }
);

const frozenPolicyTags = computed(() => {
  const p = selectedCampaign.value?.harnessPolicy;
  if (!p) return [];
  const entries: Array<{ label: string; value: string }> = [];
  if (p.min_oos_trades != null) entries.push({ label: '最小OOS笔数', value: String(p.min_oos_trades) });
  if (p.min_wfa_profitable_fold_ratio != null) entries.push({ label: 'WFA盈利折', value: String(p.min_wfa_profitable_fold_ratio) });
  if (p.min_oos_is_expectancy_ratio != null) entries.push({ label: 'OOS/IS衰减', value: String(p.min_oos_is_expectancy_ratio) });
  if (p.min_stress_pf != null) entries.push({ label: '压力PF', value: String(p.min_stress_pf) });
  if (p.min_plateau_retention != null) entries.push({ label: '高原留存', value: String(p.min_plateau_retention) });
  if (p.max_mutated_params != null) entries.push({ label: '单代变异数', value: String(p.max_mutated_params) });
  if (p.max_correlation_existing != null) entries.push({ label: '最大相关性', value: String(p.max_correlation_existing) });
  return entries;
});

function isSnapshotMissing(row: TrialRecord): boolean {
  return Boolean((row.guardrailReport as Record<string, unknown> | undefined)?.snapshot_csv_missing === true);
}

function formatBaselineDelta(row: TrialRecord): string {
  const oos = (row.oosMetrics ?? {}) as Record<string, unknown>;
  const dR = oos.oos_expectancy_r_delta;
  if (typeof dR === 'number' && Number.isFinite(dR)) {
    return `${dR >= 0 ? '+' : ''}${dR.toFixed(3)}R`;
  }
  const dUsd = oos.oos_expectancy_delta;
  if (typeof dUsd === 'number' && Number.isFinite(dUsd)) {
    return `${dUsd >= 0 ? '+' : ''}${dUsd.toFixed(2)}`;
  }
  return '-';
}

function fmtDate(utcMs: number): string {
  if (!utcMs) return '-';
  return new Date(utcMs).toISOString().slice(0, 10);
}

async function copyJobId(jobId: string): Promise<void> {
  try {
    if (typeof navigator !== 'undefined' && navigator.clipboard) {
      await navigator.clipboard.writeText(jobId);
      ElMessage.success(`已复制 MT5 Job ID: ${jobId}`);
    }
  } catch {
    ElMessage.info(`MT5 Job ID: ${jobId}`);
  }
}

async function loadAll(silent = false): Promise<void> {
  if (!silent) loading.value = true;
  try {
    await Promise.all([
      store.refreshArenaData(),
      store.harnessConfig ? Promise.resolve() : store.refreshConfigData()
    ]);
    if (selectedCampaignId.value && store.campaigns.some((c) => c.campaignId === selectedCampaignId.value)) {
      await loadCampaignDetail(selectedCampaignId.value);
    } else if (store.campaigns.length > 0) {
      selectedCampaignId.value = store.campaigns[0].campaignId;
      await loadCampaignDetail(store.campaigns[0].campaignId);
    }
    markSyncSuccess();
  } catch (err: unknown) {
    const msg = err instanceof Error ? err.message : '拉取战役数据失败';
    markSyncError(msg);
    if (!silent) {
      ElMessage.error(msg);
    }
  } finally {
    if (!silent) loading.value = false;
  }
}

async function loadCampaignDetail(campaignId: string): Promise<void> {
  try {
    const [t, m] = await Promise.all([fetchCampaignTrials(campaignId), fetchCampaignMemories(campaignId)]);
    trials.value = t;
    memories.value = m;
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '加载战役试错与记忆详情失败');
  }
}

function onSelectCampaign(row: CampaignRecord | null): void {
  selectedCampaignId.value = row?.campaignId ?? null;
  if (row) {
    void loadCampaignDetail(row.campaignId);
  } else {
    trials.value = [];
    memories.value = [];
  }
}

function selectCampaignById(campaignId: string): void {
  const found = store.campaigns.find((c) => c.campaignId === campaignId) ?? null;
  onSelectCampaign(found);
}

function openCreateDialog(): void {
  activeSeedDraft.value = null;
  createVisible.value = true;
}

// A lazy tab can receive the draft before the profiles used by its dialog are loaded.
watch(
  [() => props.seedDraft, loading],
  ([draft, isLoading]) => {
    if (!draft || isLoading) return;
    activeSeedDraft.value = { ...draft };
    createVisible.value = true;
    emit('seed-consumed');
  }
);

async function onCampaignCreated(created: CampaignRecord): Promise<void> {
  try {
    await store.refreshArenaData();
    await store.refreshHealth(true);
    selectedCampaignId.value = created.campaignId;
    await loadCampaignDetail(created.campaignId);
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '刷新新建战役状态失败');
  }
}

onMounted(() => {
  void loadAll();
});
</script>

<style scoped>
.arena-pane {
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.card-hdr {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}
.hdr-actions {
  display: flex;
  gap: 8px;
}
.fitness-chart {
  width: 100%;
  height: 220px;
}
.frozen-strip {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}
.campaign-status-line {
  margin-top: 8px;
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}
.inline-hint {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}
.hint-txt {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}
.two-col {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 0 12px;
}
@media (max-width: 720px) {
  .two-col {
    grid-template-columns: 1fr;
  }
}
</style>
