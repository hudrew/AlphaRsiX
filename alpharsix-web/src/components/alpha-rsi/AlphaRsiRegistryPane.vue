<template>
  <div class="registry-pane">
    <el-alert
      title="安全红线：AI 仅产候选，严禁自动直推或热改实盘"
      description="候选晋升暂停，待接通独立 Tester、一次性 HOLDOUT 和 Demo 证据核验。"
      type="warning"
      show-icon
      :closable="false"
    />

    <el-card shadow="never">
      <template #header>
        <div class="card-hdr">
          <span>候选策略晋升流水线 (t_rsi_candidate_promotion)</span>
          <div class="hdr-actions">
            <el-select v-model="stageFilter" size="small" style="width: 155px">
              <el-option label="全部阶段" value="ALL" />
              <el-option label="BACKTEST_PASS" value="BACKTEST_PASS" />
              <el-option label="OOS_REQUESTED" value="OOS_REQUESTED" />
              <el-option label="OOS_PASS" value="OOS_PASS" />
              <el-option label="DEMO_OBSERVE" value="DEMO_OBSERVE" />
              <el-option label="APPROVED_EXPORT" value="APPROVED_EXPORT" />
              <el-option label="RETIRED" value="RETIRED" />
            </el-select>
            <el-tag size="small" type="danger" effect="plain">仅 ADMIN 可退役</el-tag>
            <el-button size="small" :loading="loading" @click="loadCandidates">刷新</el-button>
          </div>
        </div>
      </template>

      <el-table v-if="filteredCandidates.length" :data="filteredCandidates" size="small">
        <el-table-column prop="promotionId" label="候选 ID" width="145" />
        <el-table-column prop="symbol" label="品种" width="85" />
        <el-table-column prop="trialId" label="来源 Trial" width="145" />
        <el-table-column label="当前阶段" width="140">
          <template #default="{ row }">
            <el-tag size="small" :type="stageTagType(row.stage)">{{ row.stage }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="holdoutPreregId" label="盲测预登记号" width="135" />
        <el-table-column prop="demoAccountId" label="模拟盘账户" width="120" />
        <el-table-column prop="demoTradesCount" label="Demo 笔数" width="85" align="right" />
        <el-table-column prop="reviewerNote" label="审核备注" min-width="180" show-overflow-tooltip />
        <el-table-column label="操作" width="210" fixed="right">
          <template #default="{ row }">
            <el-button
              v-if="row.stage === 'APPROVED_FOR_LIVE_EXPORT' && row.holdoutPass"
              size="small"
              type="primary"
              link
              :disabled="!isAdmin"
              @click="handleExportManifest(row)"
            >
              导出清单
            </el-button>
            <el-button
              v-if="row.stage !== 'RETIRED'"
              size="small"
              type="danger"
              link
              :disabled="!isAdmin"
              @click="openRetirement(row)"
            >
              退役
            </el-button>
          </template>
        </el-table-column>
      </el-table>
      <el-empty v-else description="暂无匹配的候选记录" />
    </el-card>

    <!-- One-Time HOLDOUT Blind-Test Slots -->
    <el-card shadow="never">
      <template #header>
        <div class="card-hdr">
          <span>一次性 HOLDOUT 盲测槽位锁 (t_rsi_holdout_slot)</span>
          <div class="hdr-actions">
            <el-tag size="small" type="info" effect="plain">
              可用 {{ availableSlotCount }} / 总计 {{ holdoutSlots.length }}
            </el-tag>
            <el-button size="small" type="primary" plain :disabled="!isAdmin" @click="slotDialogVisible = true">
              登记封存槽位
            </el-button>
          </div>
        </div>
      </template>
      <el-table v-if="holdoutSlots.length" :data="holdoutSlots" size="small" stripe>
        <el-table-column prop="holdoutSlotId" label="槽位 ID" width="150" />
        <el-table-column prop="symbol" label="品种" width="85" />
        <el-table-column label="盲测区间 (UTC)" min-width="190">
          <template #default="{ row }">
            {{ fmtDate(row.windowStartUtcMs) }} ~ {{ fmtDate(row.windowEndUtcMs) }}
          </template>
        </el-table-column>
        <el-table-column label="数据指纹" width="140">
          <template #default="{ row }">
            <span class="mono">{{ row.datasetSha256.slice(0, 12) }}...</span>
          </template>
        </el-table-column>
        <el-table-column label="状态" width="110">
          <template #default="{ row }">
            <el-tag size="small" :type="row.status === 'AVAILABLE' ? 'success' : 'danger'">
              {{ row.status }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="consumedByPromotionId" label="消耗候选 ID" min-width="130" />
      </el-table>
      <el-empty v-else description="尚未登记封存的 HOLDOUT 盲测槽位（一次性消耗即废）" />
    </el-card>

    <!-- Online Drift & Alpha Decay Radar -->
    <el-card shadow="never">
      <template #header>
        <div class="card-hdr">
          <span>在线漂移与衰退雷达 (PSI + CUSUM · 只读告警，不自动改实盘)</span>
          <el-tag size="small" type="info" effect="plain">{{ driftSnapshots.length }} 条</el-tag>
        </div>
      </template>
      <el-table v-if="driftSnapshots.length" :data="driftSnapshots" size="small" stripe>
        <el-table-column prop="promotionId" label="候选 ID" width="140" />
        <el-table-column prop="accountId" label="账户" width="115" />
        <el-table-column prop="runMode" label="模式" width="75" />
        <el-table-column prop="windowTrades" label="窗口笔数" width="80" align="right" />
        <el-table-column label="PSI" width="76" align="right">
          <template #default="{ row }"><span class="mono">{{ row.psiScore.toFixed(3) }}</span></template>
        </el-table-column>
        <el-table-column label="CUSUM" width="80" align="right">
          <template #default="{ row }"><span class="mono">{{ row.cusumStat.toFixed(2) }}</span></template>
        </el-table-column>
        <el-table-column label="实盘 / 基准 R" width="135" align="right">
          <template #default="{ row }">
            <span class="mono">{{ row.liveExpectancyR.toFixed(2) }}R / {{ row.oosBaselineExpectancyR.toFixed(2) }}R</span>
          </template>
        </el-table-column>
        <el-table-column label="滑点超限" width="86" align="right">
          <template #default="{ row }"><span class="mono">{{ row.slippageOverrunRatio.toFixed(2) }}x</span></template>
        </el-table-column>
        <el-table-column label="健康态" width="145">
          <template #default="{ row }">
            <el-tag size="small" :type="driftTagType(row.driftState)">{{ row.driftState }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="离线处置" width="140" align="right">
          <template #default="{ row }">
            <el-button
              v-if="row.driftState === 'WARN' || row.driftState === 'RETIRE_SUGGESTED'"
              size="small"
              type="warning"
              link
              :disabled="!isAdmin"
              @click="queueOfflineReEvolution(row)"
            >
              排队离线再进化
            </el-button>
          </template>
        </el-table-column>
      </el-table>
      <el-empty v-else description="暂无 Demo/实盘在线漂移评估记录" />
    </el-card>

    <el-dialog v-model="dialogVisible" title="退役候选" width="min(460px, calc(100vw - 24px))">
      <el-form label-width="120px" size="small">
        <el-form-item label="审核说明">
          <el-input v-model="form.reviewerNote" type="textarea" :rows="2" placeholder="记录退役原因" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="submitting" @click="submitTransition">确认退役</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="slotDialogVisible" title="登记一次性 HOLDOUT 封存槽位" width="480px">
      <el-form label-width="115px" size="small">
        <el-form-item label="品种">
          <el-input v-model="slotForm.symbol" placeholder="例如 XAUUSD" />
        </el-form-item>
        <el-form-item label="盲测区间 (UTC)">
          <el-date-picker
            v-model="slotForm.range"
            type="daterange"
            value-format="YYYY-MM-DD"
            range-separator="至"
            start-placeholder="开始日期"
            end-placeholder="结束日期"
            style="width: 100%"
          />
        </el-form-item>
        <el-form-item label="数据 SHA-256">
          <el-input v-model="slotForm.datasetSha256" placeholder="64 位十六进制 SHA-256 摘要" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="slotDialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="slotSubmitting" @click="submitRegisterSlot">确认封存</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue';
import { ElMessage } from 'element-plus';
import {
  fetchCandidateExportManifest,
  fetchDriftSnapshots,
  fetchHoldoutSlots,
  registerHoldoutSlot,
  transitionCandidate
} from '@/api/alphaRsi';
import { useAlphaRsiStore } from '@/stores/alphaRsiStore';
import type {
  CandidatePromotionRecord,
  DriftSnapshotRecord,
  HoldoutSlotRecord,
  SeedCampaignDraft
} from '@/types/alphaRsi';

const emit = defineEmits<{
  (e: 'launch-evolution', draft: SeedCampaignDraft): void;
}>();

const store = useAlphaRsiStore();
const isAdmin = computed(() => store.health?.currentRole !== 'VIEWER');
const stageFilter = ref('ALL');

const filteredCandidates = computed(() => {
  if (stageFilter.value === 'ALL') return store.candidates;
  return store.candidates.filter((c) => c.stage === stageFilter.value);
});

async function handleExportManifest(row: CandidatePromotionRecord): Promise<void> {
  try {
    const manifest = await fetchCandidateExportManifest(row.promotionId);
    const blob = new Blob([manifest.manifestJson], { type: 'application/json;charset=utf-8' });
    const url = URL.createObjectURL(blob);
    const link = document.createElement('a');
    link.href = url;
    link.download = `${row.symbol}_${row.promotionId}_manifest.json`;
    link.click();
    URL.revokeObjectURL(url);
    ElMessage.success(`已导出签发清单 (SHA=${manifest.exportBundleSha256.slice(0, 12)})`);
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '导出清单失败');
  }
}
const loading = ref(false);
const submitting = ref(false);
const dialogVisible = ref(false);
const slotDialogVisible = ref(false);
const slotSubmitting = ref(false);
const activePromotionId = ref('');
const holdoutSlots = ref<HoldoutSlotRecord[]>([]);
const driftSnapshots = ref<DriftSnapshotRecord[]>([]);

const slotForm = reactive({
  symbol: 'XAUUSD',
  range: null as [string, string] | null,
  datasetSha256: ''
});

async function submitRegisterSlot(): Promise<void> {
  if (!slotForm.symbol.trim() || !slotForm.range || slotForm.range.length !== 2) {
    ElMessage.warning('请填写品种并选择盲测日期区间');
    return;
  }
  const sha = slotForm.datasetSha256.trim().toLowerCase();
  if (!/^[0-9a-f]{64}$/.test(sha)) {
    ElMessage.warning('请输入有效的 64 位 SHA-256 十六进制摘要');
    return;
  }
  const startMs = Date.parse(`${slotForm.range[0]}T00:00:00Z`);
  const endMs = Date.parse(`${slotForm.range[1]}T23:59:59Z`);
  slotSubmitting.value = true;
  try {
    await registerHoldoutSlot({
      symbol: slotForm.symbol.trim().toUpperCase(),
      windowStartUtcMs: startMs,
      windowEndUtcMs: endMs,
      datasetSha256: sha
    });
    slotDialogVisible.value = false;
    slotForm.datasetSha256 = '';
    ElMessage.success('HOLDOUT 封存槽位已登记');
    await loadCandidates();
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '登记槽位失败');
  } finally {
    slotSubmitting.value = false;
  }
}

const availableHoldoutSlots = computed(() => holdoutSlots.value.filter((s) => s.status === 'AVAILABLE'));
const availableSlotCount = computed(() => availableHoldoutSlots.value.length);

function fmtDate(utcMs: number): string {
  return utcMs ? new Date(utcMs).toISOString().slice(0, 10) : '--';
}

function driftTagType(state: string): 'success' | 'warning' | 'danger' | 'info' {
  if (state === 'HEALTHY') return 'success';
  if (state === 'WARN') return 'warning';
  if (state === 'RETIRE_SUGGESTED') return 'danger';
  return 'info';
}

const form = reactive({
  reviewerNote: ''
});

function stageTagType(stage: string): 'success' | 'warning' | 'danger' | 'info' {
  if (stage === 'APPROVED_EXPORT' || stage === 'OOS_PASS') return 'success';
  if (stage === 'OOS_FAILED' || stage === 'RETIRED') return 'danger';
  if (stage === 'DEMO_OBSERVE' || stage === 'OOS_REQUESTED') return 'warning';
  return 'info';
}

async function loadCandidates(): Promise<void> {
  loading.value = true;
  try {
    const [, slots, drifts] = await Promise.all([
      store.refreshCandidates(),
      fetchHoldoutSlots(),
      fetchDriftSnapshots(undefined, 30)
    ]);
    holdoutSlots.value = slots;
    driftSnapshots.value = drifts;
  } finally {
    loading.value = false;
  }
}

function openRetirement(row: CandidatePromotionRecord): void {
  activePromotionId.value = row.promotionId;
  form.reviewerNote = '';
  dialogVisible.value = true;
}

function queueOfflineReEvolution(drift: DriftSnapshotRecord): void {
  const promo = store.candidates.find((c) => c.promotionId === drift.promotionId);
  const symbol = promo?.symbol || 'XAUUSD';
  emit('launch-evolution', {
    diagnosisId: '',
    campaignName: `${symbol} 漂移离线再进化 (${drift.promotionId})`,
    evolutionLevel: 'L1_SET',
    symbol
  });
}

async function submitTransition(): Promise<void> {
  submitting.value = true;
  try {
    await transitionCandidate(activePromotionId.value, {
      targetStage: 'RETIRED',
      reviewerNote: form.reviewerNote || undefined
    });
    dialogVisible.value = false;
    ElMessage.success('候选已退役');
    await Promise.all([store.refreshCandidates(), store.refreshHealth()]);
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '退役失败');
  } finally {
    submitting.value = false;
  }
}

onMounted(() => {
  void loadCandidates();
});
</script>

<style scoped>
.registry-pane {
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
  align-items: center;
  gap: 8px;
}
</style>
