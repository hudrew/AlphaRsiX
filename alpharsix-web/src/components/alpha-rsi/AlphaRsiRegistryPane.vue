<template>
  <div class="registry-pane">
    <el-alert
      title="安全红线：AI 仅产候选，严禁自动直推或热改实盘"
      description="严格执行 6 阶段人工审批晋升：BACKTEST_PASS → 一次性 HOLDOUT 盲测 (OOS_REQUESTED → OOS_PASS) → DEMO 观察 (≥30 笔) → ADMIN 人工签发导出清单 (APPROVED_EXPORT)。"
      type="warning"
      show-icon
      :closable="false"
    />

    <el-card shadow="never">
      <template #header>
        <div class="card-hdr">
          <span>候选策略晋升流水线</span>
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
        <el-table-column label="冻结版本" width="130">
          <template #default="{ row }">
            <el-tag v-if="row.strategyVersionId" size="small" type="info" effect="plain">
              {{ row.strategyVersionId.slice(0, 12) }}
            </el-tag>
            <span v-else>-</span>
          </template>
        </el-table-column>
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
        <el-table-column label="操作" width="330" fixed="right">
          <template #default="{ row }">
            <el-button size="small" type="primary" link @click="openDetail(row)">详情</el-button>
            <el-button
              v-if="row.stage === 'BACKTEST_PASS'"
              size="small"
              type="primary"
              link
              :disabled="!isAdmin"
              @click="openStageDialog(row, 'OOS_REQUESTED')"
            >
              绑定 HOLDOUT
            </el-button>
            <el-button
              v-if="row.stage === 'OOS_REQUESTED'"
              size="small"
              type="warning"
              link
              :disabled="!isAdmin"
              @click="openStageDialog(row, 'OOS_PASS')"
            >
              录入盲测结果
            </el-button>
            <el-button
              v-if="row.stage === 'OOS_PASS'"
              size="small"
              type="primary"
              link
              :disabled="!isAdmin"
              @click="openStageDialog(row, 'DEMO_OBSERVE')"
            >
              进入 DEMO
            </el-button>
            <el-button
              v-if="row.stage === 'DEMO_OBSERVE'"
              size="small"
              type="success"
              link
              :disabled="!isAdmin"
              @click="openStageDialog(row, 'APPROVED_EXPORT')"
            >
              人工签发
            </el-button>
            <el-button
              v-if="row.stage === 'DEMO_OBSERVE' || row.stage === 'APPROVED_EXPORT'"
              size="small"
              type="info"
              link
              :disabled="!isAdmin"
              @click="handleEvaluateDrift(row)"
            >
              漂移评估
            </el-button>
            <el-button
              v-if="row.stage === 'APPROVED_EXPORT' && row.holdoutPass && Boolean(row.exportBundleSha256)"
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
              @click="openStageDialog(row, 'RETIRED')"
            >
              退役
            </el-button>
          </template>
        </el-table-column>
      </el-table>
      <el-empty v-else description="暂无匹配的候选记录" />
    </el-card>

    <HoldoutSlotPanel :slots="holdoutSlots" :is-admin="isAdmin" @registered="loadCandidates" />

    <DriftRadarPanel
      :snapshots="driftSnapshots"
      :is-admin="isAdmin"
      @queue-re-evolution="queueOfflineReEvolution"
    />

    <CandidateDetailDrawer
      v-model:visible="detailVisible"
      :candidate="detailCandidate"
      :is-admin="isAdmin"
      @export-manifest="handleExportManifest"
    />

    <el-dialog v-model="dialogVisible" :title="stageDialogTitle" width="min(520px, calc(100vw - 24px))">
      <el-form label-width="130px" size="small">
        <template v-if="targetStage === 'OOS_REQUESTED'">
          <el-form-item label="一次性 HOLDOUT 槽位">
            <el-select v-model="form.holdoutSlotId" style="width: 100%" placeholder="选择同品种 AVAILABLE 槽位（消耗即废）">
              <el-option
                v-for="s in matchingAvailableSlots"
                :key="s.holdoutSlotId"
                :label="`${s.holdoutSlotId} (${s.symbol} · ${fmtDate(s.windowStartUtcMs)}~${fmtDate(s.windowEndUtcMs)})`"
                :value="s.holdoutSlotId"
              />
            </el-select>
          </el-form-item>
        </template>
        <template v-if="targetStage === 'OOS_PASS' || targetStage === 'OOS_FAILED'">
          <el-form-item label="盲测结论">
            <el-radio-group v-model="targetStage">
              <el-radio-button value="OOS_PASS">通过 (OOS_PASS)</el-radio-button>
              <el-radio-button value="OOS_FAILED">未通过 (OOS_FAILED)</el-radio-button>
            </el-radio-group>
          </el-form-item>
          <el-form-item label="报告 SHA-256">
            <el-input v-model="form.holdoutReportSha256" placeholder="64 位不可篡改 MT5 盲测报告 SHA-256" />
          </el-form-item>
          <el-form-item label="盲测 OOS PF">
            <el-input-number v-model="form.holdoutPf" :min="0" :max="20" :step="0.05" :precision="2" />
          </el-form-item>
        </template>
        <template v-if="targetStage === 'DEMO_OBSERVE'">
          <el-form-item label="模拟盘账户 ID">
            <el-input v-model="form.demoAccountId" placeholder="例如 MT5_DEMO_88001" />
          </el-form-item>
          <el-form-item label="当前 Demo 笔数">
            <el-input-number v-model="form.demoTradesCount" :min="0" :max="10000" />
          </el-form-item>
        </template>
        <template v-if="targetStage === 'APPROVED_EXPORT'">
          <el-form-item label="核验 Demo 笔数">
            <el-input-number v-model="form.demoTradesCount" :min="30" :max="10000" />
          </el-form-item>
        </template>
        <el-form-item label="审核说明">
          <el-input v-model="form.reviewerNote" type="textarea" :rows="2" placeholder="记录签发、核验或退役原因（签发时必填）" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="submitting" @click="submitTransition">确认提交</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue';
import { ElMessage } from 'element-plus';
import {
  evaluateDrift,
  fetchCandidateExportManifest,
  fetchDriftSnapshots,
  fetchHoldoutSlots,
  transitionCandidate
} from '@/api/alphaRsi';
import { useAlphaRsiStore } from '@/stores/alphaRsiStore';
import type {
  CandidatePromotionRecord,
  DriftSnapshotRecord,
  HoldoutSlotRecord,
  SeedCampaignDraft
} from '@/types/alphaRsi';
import CandidateDetailDrawer from './CandidateDetailDrawer.vue';
import DriftRadarPanel from './DriftRadarPanel.vue';
import HoldoutSlotPanel from './HoldoutSlotPanel.vue';

const emit = defineEmits<{
  (e: 'launch-evolution', draft: SeedCampaignDraft): void;
}>();

const store = useAlphaRsiStore();
const isAdmin = computed(() => store.isAdmin);
const stageFilter = ref('ALL');
const loading = ref(false);
const submitting = ref(false);
const dialogVisible = ref(false);
const detailVisible = ref(false);
const detailCandidate = ref<CandidatePromotionRecord | null>(null);
const activePromotionId = ref('');
const activePromotionSymbol = ref('');
const targetStage = ref('RETIRED');
const holdoutSlots = ref<HoldoutSlotRecord[]>([]);
const driftSnapshots = ref<DriftSnapshotRecord[]>([]);

const filteredCandidates = computed(() => {
  if (stageFilter.value === 'ALL') return store.candidates;
  return store.candidates.filter((c) => c.stage === stageFilter.value);
});

const matchingAvailableSlots = computed(() =>
  holdoutSlots.value.filter(
    (s) =>
      s.status === 'AVAILABLE' &&
      (!activePromotionSymbol.value || s.symbol.toUpperCase() === activePromotionSymbol.value.toUpperCase())
  )
);

const stageDialogTitle = computed(() => {
  switch (targetStage.value) {
    case 'OOS_REQUESTED':
      return '绑定一次性 HOLDOUT 槽位并请求盲测';
    case 'OOS_PASS':
    case 'OOS_FAILED':
      return '录入一次性 HOLDOUT 盲测核验结果';
    case 'DEMO_OBSERVE':
      return '推进至模拟盘观察期 (DEMO_OBSERVE)';
    case 'APPROVED_EXPORT':
      return 'ADMIN 人工签发导出清单 (APPROVED_EXPORT)';
    default:
      return '退役候选';
  }
});

const form = reactive({
  holdoutSlotId: '',
  holdoutReportSha256: '',
  holdoutPf: 1.35,
  demoAccountId: '',
  demoTradesCount: 30,
  reviewerNote: ''
});

function fmtDate(utcMs: number): string {
  return utcMs ? new Date(utcMs).toISOString().slice(0, 10) : '--';
}

function stageTagType(stage: string): 'success' | 'warning' | 'danger' | 'info' {
  if (stage === 'APPROVED_EXPORT' || stage === 'OOS_PASS') return 'success';
  if (stage === 'OOS_FAILED' || stage === 'RETIRED') return 'danger';
  if (stage === 'DEMO_OBSERVE' || stage === 'OOS_REQUESTED') return 'warning';
  return 'info';
}

function openDetail(row: CandidatePromotionRecord): void {
  detailCandidate.value = row;
  detailVisible.value = true;
}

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
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '加载候选与盲测槽位失败');
  } finally {
    loading.value = false;
  }
}

function openStageDialog(row: CandidatePromotionRecord, nextStage: string): void {
  activePromotionId.value = row.promotionId;
  activePromotionSymbol.value = row.symbol;
  targetStage.value = nextStage;
  form.holdoutSlotId = '';
  form.holdoutReportSha256 = '';
  form.holdoutPf = 1.35;
  form.demoAccountId = row.demoAccountId || '';
  form.demoTradesCount = Math.max(row.demoTradesCount || 0, nextStage === 'APPROVED_EXPORT' ? 30 : 0);
  form.reviewerNote = '';
  dialogVisible.value = true;
}

async function handleEvaluateDrift(row: CandidatePromotionRecord): Promise<void> {
  try {
    const res = await evaluateDrift({
      promotionId: row.promotionId,
      accountId: row.demoAccountId || 'demo_default',
      runMode: row.stage === 'APPROVED_EXPORT' ? 'LIVE' : 'DEMO'
    });
    ElMessage.success(
      `漂移雷达评估完成：${res.driftState} (PSI=${res.psiScore.toFixed(3)}, CUSUM=${res.cusumStat.toFixed(2)})`
    );
    await loadCandidates();
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '漂移评估失败');
  }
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
      targetStage: targetStage.value,
      holdoutSlotId: targetStage.value === 'OOS_REQUESTED' ? form.holdoutSlotId : undefined,
      holdoutReportSha256:
        targetStage.value === 'OOS_PASS' || targetStage.value === 'OOS_FAILED'
          ? form.holdoutReportSha256.trim()
          : undefined,
      holdoutSummary:
        targetStage.value === 'OOS_PASS' || targetStage.value === 'OOS_FAILED'
          ? { pf: form.holdoutPf }
          : undefined,
      demoAccountId: targetStage.value === 'DEMO_OBSERVE' ? form.demoAccountId.trim() : undefined,
      demoTradesCount:
        targetStage.value === 'DEMO_OBSERVE' || targetStage.value === 'APPROVED_EXPORT'
          ? form.demoTradesCount
          : undefined,
      reviewerNote: form.reviewerNote || undefined
    });
    dialogVisible.value = false;
    ElMessage.success(`候选已推进至 ${targetStage.value}`);
    await Promise.all([store.refreshCandidates(), store.refreshHealth(true)]);
    await loadCandidates();
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '状态推进失败');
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
