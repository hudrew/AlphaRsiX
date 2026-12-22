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
            <el-button size="small" :loading="loading" @click="loadAll">刷新</el-button>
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
        <el-table-column prop="symbol" label="品种" width="85" />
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
              :disabled="!isAdmin"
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
      <el-empty v-else description="暂无进化战役，请先在「Harness 配置」登记 EA Profile 后点击「新建战役」" />
    </el-card>

    <!-- Frozen Policy & Split Snapshot of Selected Campaign -->
    <el-card v-if="selectedCampaign" shadow="never">
      <template #header>
        <div class="card-hdr">
          <span>战役冻结规格与门禁快照（创建时锁定，不受后续全局配置修改影响）</span>
          <el-tag size="small" effect="plain">{{ selectedCampaign.campaignId }}</el-tag>
        </div>
      </template>
      <div class="frozen-strip">
        <el-tag size="small" effect="plain">
          TRAIN: {{ fmtDate(selectedCampaign.trainStartUtcMs) }} ~ {{ fmtDate(selectedCampaign.trainEndUtcMs) }}
        </el-tag>
        <el-tag size="small" type="warning" effect="plain">
          Embargo: {{ selectedCampaign.embargoSec ?? 3600 }}s
        </el-tag>
        <el-tag size="small" effect="plain">
          VALID: {{ fmtDate(selectedCampaign.validStartUtcMs) }} ~ {{ fmtDate(selectedCampaign.validEndUtcMs) }}
        </el-tag>
        <el-tag size="small" type="info" effect="plain">WFA {{ selectedCampaign.wfaFolds }} 折</el-tag>
        <el-tag v-if="selectedCampaign.regimeFilter" size="small" type="success" effect="plain">
          五态专项: {{ selectedCampaign.regimeFilter }}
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
    </el-card>

    <HarnessPipelineStepper :campaign="selectedCampaign" :sse-connected="sseConnected" :trials="trials" />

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
        <el-table-column label="结果" width="140">
          <template #default="{ row }">
            <el-tag size="small" :type="row.finalVerdict === 'PASSED' ? 'success' : 'danger'">
              {{ row.finalVerdict }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="Fitness" width="95">
          <template #default="{ row }">{{ row.fitnessScore != null ? row.fitnessScore.toFixed(4) : '-' }}</template>
        </el-table-column>
        <el-table-column label="多重检验折损" width="105">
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

    <el-dialog v-model="createVisible" title="新建受控进化战役 (TRAIN_VALID · 创建即冻结)" width="min(600px, calc(100vw - 24px))">
      <el-form label-width="135px" size="small">
        <el-form-item label="战役名称">
          <el-input v-model="form.campaignName" placeholder="例如：XAUUSD L1 参数高原寻优" />
        </el-form-item>
        <el-form-item label="EA Profile">
          <el-select v-model="form.profileId" style="width: 100%" placeholder="选择已激活的 EA Profile">
            <el-option
              v-for="p in activeProfiles"
              :key="p.profileId"
              :label="`${p.eaName} (${p.symbol} · ${Object.keys(p.paramBounds || {}).length} 项 L1 参数)`"
              :value="p.profileId"
            />
          </el-select>
        </el-form-item>
        <el-form-item label="种子归因报告 (可选)">
          <el-select v-model="form.seedDiagnosisId" clearable style="width: 100%" placeholder="不绑定或选择近期 AI 归因诊断">
            <el-option
              v-for="d in diagnoses"
              :key="d.diagnosisId"
              :label="`${d.symbol} · ${d.diagnosisId} (n=${d.sampleCount}, ${d.provider})`"
              :value="d.diagnosisId"
            />
          </el-select>
        </el-form-item>
        <el-form-item label="进化层级">
          <el-select v-model="form.evolutionLevel" style="width: 100%">
            <el-option label="L1_SET（推荐：有界 .set 参数高原寻优）" value="L1_SET" />
            <el-option label="L2_DSL（进阶：规则表达式入场过滤插槽）" value="L2_DSL" />
            <el-option label="L3_SLOT_CODE（进阶：受控出场插槽函数）" value="L3_SLOT_CODE" />
          </el-select>
        </el-form-item>
        <el-form-item label="行情五态专项 (可选)">
          <el-select v-model="form.regimeFilter" clearable style="width: 100%" placeholder="全部五态（默认）或指定单一五态专项进化">
            <el-option label="HIGH_VOL_TREND" value="HIGH_VOL_TREND" />
            <el-option label="NORMAL_MOMENTUM" value="NORMAL_MOMENTUM" />
            <el-option label="RANGE_CHOP" value="RANGE_CHOP" />
            <el-option label="LOW_VOL_SQUEEZE" value="LOW_VOL_SQUEEZE" />
            <el-option label="SHOCK_SPIKE" value="SHOCK_SPIKE" />
          </el-select>
          <span
            v-if="form.regimeFilter || form.evolutionLevel !== 'L1_SET'"
            class="hint-txt"
            style="display: block; margin-top: 4px"
          >
            提示：MT5 离线回测严守零 DLL 隔离，五态标签与宏观事件距离需在 FILE_COMMON 提供离线查表文件后才生效，建议先从 L1_SET 起步。
          </span>
        </el-form-item>
        <el-form-item label="TRAIN 训练区间">
          <el-date-picker
            v-model="form.trainRange"
            type="daterange"
            value-format="x"
            range-separator="至"
            start-placeholder="训练开始"
            end-placeholder="训练结束"
            style="width: 100%"
          />
        </el-form-item>
        <el-form-item label="VALID 验证区间">
          <el-date-picker
            v-model="form.validRange"
            type="daterange"
            value-format="x"
            range-separator="至"
            start-placeholder="验证开始"
            end-placeholder="验证结束"
            style="width: 100%"
          />
        </el-form-item>
        <el-form-item label="持仓隔断期 (Embargo)">
          <div class="inline-hint">
            <el-input-number v-model="form.embargoSec" :min="minEmbargoFloor" :max="86400" :step="1800" />
            <span class="hint-txt">秒（要求 VALID 开始 ≥ TRAIN 结束 + Embargo，底线 {{ minEmbargoFloor }}s）</span>
          </div>
        </el-form-item>
        <div class="two-col">
          <el-form-item label="WFA 折数">
            <el-input-number v-model="form.wfaFolds" :min="1" :max="12" />
          </el-form-item>
          <el-form-item label="最大代数">
            <el-input-number v-model="form.maxGenerations" :min="1" :max="100" />
          </el-form-item>
          <el-form-item label="Token 预算上限">
            <el-input-number v-model="form.maxTotalTokens" :min="10000" :max="2000000" :step="20000" />
          </el-form-item>
          <el-form-item label="早停耐心值">
            <el-input-number v-model="form.earlyStopPatience" :min="2" :max="20" />
          </el-form-item>
        </div>
      </el-form>
      <template #footer>
        <el-button size="small" @click="createVisible = false">取消</el-button>
        <el-button size="small" type="primary" :loading="submitting" @click="submitCreate">创建并冻结规格</el-button>
      </template>
    </el-dialog>

    <TrialDiffDrawer v-model:visible="diffDrawerVisible" :trial="activeTrial" />
  </div>
</template>

<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue';
import { ElMessage } from 'element-plus';
import echarts from '@/utils/echarts';
import {
  createCampaign,
  fetchCampaignMemories,
  fetchCampaignTrials,
  fetchDiagnoses,
  startCampaign,
  stopCampaign
} from '@/api/alphaRsi';
import { useAlphaRsiStore } from '@/stores/alphaRsiStore';
import type {
  CampaignRecord,
  DiagnosisRecord,
  EvolutionMemoryRecord,
  SeedCampaignDraft,
  TrialRecord
} from '@/types/alphaRsi';
import HarnessPipelineStepper from './HarnessPipelineStepper.vue';
import TrialDiffDrawer from './TrialDiffDrawer.vue';

const DAY_MS = 86_400_000;

const props = defineProps<{
  seedDraft?: SeedCampaignDraft | null;
}>();

const emit = defineEmits<{
  (e: 'seed-consumed'): void;
}>();

const store = useAlphaRsiStore();
const isAdmin = computed(() => store.health?.currentRole !== 'VIEWER');
const loading = ref(false);
const submitting = ref(false);
const createVisible = ref(false);
const selectedCampaign = ref<CampaignRecord | null>(null);
const trials = ref<TrialRecord[]>([]);
const memories = ref<EvolutionMemoryRecord[]>([]);
const diagnoses = ref<DiagnosisRecord[]>([]);
const trialFilter = ref<'ALL' | 'PASSED' | 'REJECTED'>('ALL');
const diffDrawerVisible = ref(false);
const activeTrial = ref<TrialRecord | null>(null);
const sseConnected = ref(false);
const fitnessChartRef = ref<HTMLElement | null>(null);
let fitnessChart: ReturnType<typeof echarts.init> | null = null;
let fitnessResizeObserver: ResizeObserver | null = null;
let eventSource: EventSource | null = null;

function resolveChartTheme(): { textColor: string; splitColor: string } {
  if (typeof window === 'undefined') {
    return { textColor: '#94a3b8', splitColor: 'rgba(148,163,184,0.22)' };
  }
  const styles = getComputedStyle(document.documentElement);
  return {
    textColor: styles.getPropertyValue('--el-text-color-secondary').trim() || '#94a3b8',
    splitColor: styles.getPropertyValue('--el-border-color-lighter').trim() || 'rgba(148,163,184,0.22)'
  };
}

function closeSse(): void {
  if (eventSource) {
    eventSource.close();
    eventSource = null;
  }
  sseConnected.value = false;
}

function connectCampaignSse(campaignId: string | undefined): void {
  closeSse();
  if (!campaignId || typeof EventSource === 'undefined') return;
  try {
    const es = new EventSource(`/api/mt5/alpha-rsi/campaigns/${encodeURIComponent(campaignId)}/stream`);
    es.onopen = () => {
      sseConnected.value = true;
    };
    const handleSseEvent = (ev: MessageEvent) => {
      try {
        const parsed = JSON.parse(String(ev.data || '{}'));
        const targetId = parsed?.payload?.campaignId ?? parsed?.campaignId;
        if (!targetId || targetId === campaignId) {
          void loadAll();
        }
      } catch {
        void loadAll();
      }
    };
    es.addEventListener('ALPHA_RSI_CAMPAIGN_STATE', handleSseEvent);
    es.addEventListener('ALPHA_RSI_TRIAL_EVALUATED', handleSseEvent);
    es.onerror = () => {
      sseConnected.value = false;
    };
    eventSource = es;
  } catch {
    sseConnected.value = false;
  }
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
    if (fitnessChart) {
      fitnessChart.dispose();
      fitnessChart = null;
    }
    return;
  }
  if (fitnessChart && fitnessChart.getDom() !== fitnessChartRef.value) {
    fitnessChart.dispose();
    fitnessChart = null;
  }
  if (!fitnessChart) {
    fitnessChart = echarts.init(fitnessChartRef.value);
  }
  const theme = resolveChartTheme();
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
  fitnessChart.setOption({
    animation: false,
    grid: { top: 28, right: 16, bottom: 28, left: 48 },
    tooltip: { trigger: 'axis' },
    legend: { top: 2, right: 8, textStyle: { fontSize: 11, color: theme.textColor } },
    xAxis: { type: 'category', data: xs, axisLabel: { color: theme.textColor } },
    yAxis: {
      type: 'value',
      name: 'Fitness / IS',
      nameTextStyle: { color: theme.textColor },
      axisLabel: { color: theme.textColor },
      splitLine: { lineStyle: { color: theme.splitColor, opacity: 0.45 } }
    },
    series: [
      { name: 'WFA OOS Fitness', type: 'line', data: scores, symbolSize: 6 },
      { name: 'IS 期望参考', type: 'line', data: isExpSeries, symbolSize: 4, lineStyle: { type: 'dotted', width: 1.5 } },
      { name: '历史最佳线', type: 'line', data: bestLine, lineStyle: { type: 'dashed', width: 2 }, symbol: 'none' }
    ]
  });

  if (typeof ResizeObserver !== 'undefined') {
    if (!fitnessResizeObserver) {
      fitnessResizeObserver = new ResizeObserver(() => fitnessChart?.resize());
    } else {
      fitnessResizeObserver.disconnect();
    }
    fitnessResizeObserver.observe(fitnessChartRef.value);
  }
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

onBeforeUnmount(() => {
  closeSse();
  fitnessResizeObserver?.disconnect();
  fitnessResizeObserver = null;
  fitnessChart?.dispose();
  fitnessChart = null;
});

const activeProfiles = computed(() => store.profiles.filter((p) => p.status === 'ACTIVE'));
const minEmbargoFloor = computed(() => store.harnessConfig?.minEmbargoSec ?? 3600);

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

function defaultRanges(): { train: [string, string]; valid: [string, string] } {
  const todayUtc = Math.floor(Date.now() / DAY_MS) * DAY_MS;
  const trainStart = todayUtc - 181 * DAY_MS;
  const trainEnd = todayUtc - 61 * DAY_MS;
  const validStart = todayUtc - 60 * DAY_MS; // 24h gap >= default 3600s embargo
  const validEnd = todayUtc;
  return {
    train: [String(trainStart), String(trainEnd)],
    valid: [String(validStart), String(validEnd)]
  };
}

const initialRanges = defaultRanges();
const form = reactive({
  campaignName: '',
  profileId: '',
  seedDiagnosisId: '' as string,
  evolutionLevel: 'L1_SET' as 'L1_SET' | 'L2_DSL' | 'L3_SLOT_CODE',
  regimeFilter: '' as string,
  trainRange: initialRanges.train as [string, string] | null,
  validRange: initialRanges.valid as [string, string] | null,
  embargoSec: 3600,
  wfaFolds: 4,
  maxGenerations: 20,
  maxTotalTokens: 200_000,
  earlyStopPatience: 5
});

function fmtDate(utcMs: number): string {
  if (!utcMs) return '-';
  return new Date(utcMs).toISOString().slice(0, 10);
}

async function loadAll(): Promise<void> {
  loading.value = true;
  try {
    await Promise.all([
      store.refreshArenaData(),
      store.harnessConfig ? Promise.resolve() : store.refreshConfigData()
    ]);
    if (selectedCampaign.value) {
      await loadCampaignDetail(selectedCampaign.value.campaignId);
    } else if (store.campaigns.length > 0) {
      selectedCampaign.value = store.campaigns[0];
      await loadCampaignDetail(store.campaigns[0].campaignId);
    }
  } finally {
    loading.value = false;
  }
}

async function loadCampaignDetail(campaignId: string): Promise<void> {
  const [t, m] = await Promise.all([fetchCampaignTrials(campaignId), fetchCampaignMemories(campaignId)]);
  trials.value = t;
  memories.value = m;
}

function onSelectCampaign(row: CampaignRecord | null): void {
  selectedCampaign.value = row;
  if (row) {
    void loadCampaignDetail(row.campaignId);
  } else {
    trials.value = [];
    memories.value = [];
  }
}

async function openCreateDialog(): Promise<void> {
  if (!form.profileId && activeProfiles.value.length > 0) {
    form.profileId = activeProfiles.value[0].profileId;
  }
  const cfg = store.harnessConfig;
  if (cfg) {
    form.embargoSec = cfg.minEmbargoSec ?? 3600;
    form.maxGenerations = cfg.maxGenerations ?? 20;
    form.maxTotalTokens = cfg.maxTotalTokens ?? 200_000;
    form.earlyStopPatience = cfg.earlyStopPatience ?? 5;
  }
  const ranges = defaultRanges();
  form.trainRange = ranges.train;
  form.validRange = ranges.valid;
  createVisible.value = true;
  try {
    diagnoses.value = await fetchDiagnoses(undefined, 20);
  } catch {
    diagnoses.value = [];
  }
}

watch(
  () => props.seedDraft,
  (draft) => {
    if (!draft) return;
    openCreateDialog();
    form.campaignName = draft.campaignName;
    form.seedDiagnosisId = draft.diagnosisId;
    form.evolutionLevel = draft.evolutionLevel;
    emit('seed-consumed');
  }
);

async function submitCreate(): Promise<void> {
  if (!form.campaignName.trim() || !form.profileId) {
    ElMessage.warning('请填写战役名称并选择已激活的 EA Profile');
    return;
  }
  if (!form.trainRange || !form.validRange) {
    ElMessage.warning('请选择 TRAIN 与 VALID 起止日期');
    return;
  }
  const trainStartUtcMs = Number(form.trainRange[0]);
  const trainEndUtcMs = Number(form.trainRange[1]);
  const validStartUtcMs = Number(form.validRange[0]);
  const validEndUtcMs = Number(form.validRange[1]);
  const embargoMs = form.embargoSec * 1000;

  if (trainEndUtcMs <= trainStartUtcMs || validEndUtcMs <= validStartUtcMs) {
    ElMessage.warning('TRAIN 与 VALID 区间结束日期必须晚于开始日期');
    return;
  }
  if (validStartUtcMs < trainEndUtcMs + embargoMs) {
    ElMessage.warning(`VALID 开始时间必须晚于 TRAIN 结束时间至少 ${form.embargoSec} 秒（Purge/Embargo 隔断期）`);
    return;
  }

  submitting.value = true;
  try {
    const created = await createCampaign({
      campaignName: form.campaignName.trim(),
      profileId: form.profileId,
      seedDiagnosisId: form.seedDiagnosisId || null,
      evolutionLevel: form.evolutionLevel,
      datasetRole: 'TRAIN_VALID',
      trainStartUtcMs,
      trainEndUtcMs,
      validStartUtcMs,
      validEndUtcMs,
      embargoSec: form.embargoSec,
      wfaFolds: form.wfaFolds,
      maxGenerations: form.maxGenerations,
      regimeFilter: form.regimeFilter || null,
      budgetConfig: {
        maxTotalTokens: form.maxTotalTokens,
        earlyStopPatience: form.earlyStopPatience,
        maxWallTimeMin: store.harnessConfig?.maxWallTimeMin ?? 120
      }
    });
    createVisible.value = false;
    form.campaignName = '';
    form.seedDiagnosisId = '';
    ElMessage.success('战役已创建并冻结门禁快照');
    await store.refreshArenaData();
    await store.refreshHealth();
    selectedCampaign.value = created;
    await loadCampaignDetail(created.campaignId);
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '创建战役失败');
  } finally {
    submitting.value = false;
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
