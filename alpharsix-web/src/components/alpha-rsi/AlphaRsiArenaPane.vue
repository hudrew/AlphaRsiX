<template>
  <div class="arena-pane">
    <el-alert
      title="受控进化竞技场（L1 .set 变异 + 四重防过拟合门禁 + 不可擦除试错账本）"
      description="仅允许在 TRAIN_VALID 区间运行，物理禁止 HOLDOUT 盲测数据进入；每次试验强制累计 N 并计算 Deflated Penalty。"
      type="info"
      show-icon
      :closable="false"
    />

    <el-card shadow="never">
      <template #header>
        <div class="card-hdr">
          <span>进化战役列表 (t_rsi_campaign)</span>
          <div class="hdr-actions">
            <el-button size="small" :loading="loading" @click="loadAll">刷新</el-button>
            <el-button size="small" type="primary" @click="openCreateDialog">新建战役</el-button>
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
        <el-table-column prop="symbol" label="品种" width="90" />
        <el-table-column prop="evolutionLevel" label="层级" width="110" />
        <el-table-column label="进度" width="100">
          <template #default="{ row }">{{ row.currentGeneration }} / {{ row.maxGenerations }}</template>
        </el-table-column>
        <el-table-column prop="totalTrialsN" label="累计试错 N" width="100" />
        <el-table-column label="最佳 Fitness" width="110">
          <template #default="{ row }">
            {{ row.bestFitnessScore != null ? row.bestFitnessScore.toFixed(4) : '-' }}
          </template>
        </el-table-column>
        <el-table-column label="状态" width="110">
          <template #default="{ row }">
            <el-tag size="small" :type="row.status === 'RUNNING' ? 'success' : 'info'">{{ row.status }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="控制" width="130" align="right">
          <template #default="{ row }">
            <el-button
              v-if="row.status !== 'RUNNING' && row.status !== 'COMPLETED'"
              link
              type="success"
              size="small"
              @click.stop="handleStart(row)"
            >
              启动
            </el-button>
            <el-button
              v-if="row.status === 'RUNNING'"
              link
              type="danger"
              size="small"
              @click.stop="handleStop(row)"
            >
              中止
            </el-button>
          </template>
        </el-table-column>
      </el-table>
      <el-empty v-else description="暂无进化战役，请先在配置页注册 EA Profile 后点击「新建战役」" />
    </el-card>

    <HarnessPipelineStepper :campaign="selectedCampaign" :sse-connected="sseConnected" />

    <el-card v-if="trials.length > 0" shadow="never">
      <template #header>
        <div class="card-hdr">
          <span>代际适应度演进曲线（Fitness vs 历史最佳）</span>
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
        <el-table-column label="Deflated" width="95">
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
        <div class="card-hdr"><span>进化教训记忆 (t_rsi_evolution_memory)</span></div>
      </template>
      <el-table :data="memories" size="small">
        <el-table-column prop="lessonType" label="类型" width="140" />
        <el-table-column prop="summaryText" label="摘要" min-width="200" />
        <el-table-column prop="actionableRule" label="建议规则" min-width="220" />
      </el-table>
    </el-card>

    <el-dialog v-model="createVisible" title="新建受控进化战役 (TRAIN_VALID)" width="480px">
      <el-form label-width="110px" size="small">
        <el-form-item label="战役名称">
          <el-input v-model="form.campaignName" placeholder="例如：XAUUSD L1 参数高原寻优" />
        </el-form-item>
        <el-form-item label="EA Profile">
          <el-select v-model="form.profileId" style="width: 100%" placeholder="选择已注册 Profile">
            <el-option
              v-for="p in store.profiles"
              :key="p.profileId"
              :label="`${p.eaName} (${p.symbol})`"
              :value="p.profileId"
            />
          </el-select>
        </el-form-item>
        <el-form-item label="进化层级">
          <el-select v-model="form.evolutionLevel" style="width: 100%">
            <el-option label="L1_SET（参数边界寻优）" value="L1_SET" />
            <el-option label="L2_DSL（规则表达式）" value="L2_DSL" />
            <el-option label="L3_SLOT_CODE（受控槽位代码）" value="L3_SLOT_CODE" />
          </el-select>
        </el-form-item>
        <el-form-item label="WFA 折数">
          <el-input-number v-model="form.wfaFolds" :min="1" :max="12" />
        </el-form-item>
        <el-form-item label="最大代数">
          <el-input-number v-model="form.maxGenerations" :min="1" :max="200" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="createVisible = false">取消</el-button>
        <el-button type="primary" :loading="submitting" @click="submitCreate">创建</el-button>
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
  startCampaign,
  stopCampaign
} from '@/api/alphaRsi';
import { useAlphaRsiStore } from '@/stores/alphaRsiStore';
import type { CampaignRecord, EvolutionMemoryRecord, SeedCampaignDraft, TrialRecord } from '@/types/alphaRsi';
import HarnessPipelineStepper from './HarnessPipelineStepper.vue';
import TrialDiffDrawer from './TrialDiffDrawer.vue';

const props = defineProps<{
  seedDraft?: SeedCampaignDraft | null;
}>();

const emit = defineEmits<{
  (e: 'seed-consumed'): void;
}>();

const store = useAlphaRsiStore();
const loading = ref(false);
const submitting = ref(false);
const createVisible = ref(false);
const selectedCampaign = ref<CampaignRecord | null>(null);
const trials = ref<TrialRecord[]>([]);
const memories = ref<EvolutionMemoryRecord[]>([]);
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
    es.addEventListener('ALPHA_RSI_CAMPAIGN_STATE', (ev: MessageEvent) => {
      try {
        const parsed = JSON.parse(String(ev.data || '{}'));
        const targetId = parsed?.payload?.campaignId;
        if (!targetId || targetId === campaignId) {
          void loadAll();
        }
      } catch {
        void loadAll();
      }
    });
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
      name: 'Fitness',
      nameTextStyle: { color: theme.textColor },
      axisLabel: { color: theme.textColor },
      splitLine: { lineStyle: { color: theme.splitColor, opacity: 0.45 } }
    },
    series: [
      { name: '当次 Fitness', type: 'line', data: scores, symbolSize: 6 },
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

const form = reactive({
  campaignName: '',
  profileId: '',
  seedDiagnosisId: null as string | null,
  evolutionLevel: 'L1_SET' as 'L1_SET' | 'L2_DSL' | 'L3_SLOT_CODE',
  wfaFolds: 4,
  maxGenerations: 20
});

async function loadAll(): Promise<void> {
  loading.value = true;
  try {
    await store.refreshArenaData();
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

function openCreateDialog(): void {
  if (!form.profileId && store.profiles.length > 0) {
    form.profileId = store.profiles[0].profileId;
  }
  createVisible.value = true;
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
    ElMessage.warning('请填写战役名称并选择 EA Profile');
    return;
  }
  submitting.value = true;
  try {
    const now = Date.now();
    const day = 86_400_000;
    const created = await createCampaign({
      campaignName: form.campaignName.trim(),
      profileId: form.profileId,
      seedDiagnosisId: form.seedDiagnosisId,
      evolutionLevel: form.evolutionLevel,
      datasetRole: 'TRAIN_VALID',
      trainStartUtcMs: now - 180 * day,
      trainEndUtcMs: now - 60 * day,
      validStartUtcMs: now - 60 * day,
      validEndUtcMs: now,
      wfaFolds: form.wfaFolds,
      maxGenerations: form.maxGenerations
    });
    createVisible.value = false;
    form.campaignName = '';
    ElMessage.success('战役已创建');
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
</style>
