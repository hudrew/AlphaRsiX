<template>
  <div class="registry-pane">
    <el-alert
      title="安全红线：AI 仅产候选，严禁自动直推或热改实盘"
      description="当前仅展示或退役历史候选。独立 Tester、一次性 HOLDOUT 与签发证据核验接通前，暂停候选晋升。"
      type="warning"
      show-icon
      :closable="false"
    />

    <el-card shadow="never">
      <template #header>
        <div class="card-hdr">
          <span>候选策略晋升流水线 (t_rsi_candidate_promotion)</span>
          <div class="hdr-actions">
            <el-tag size="small" type="danger" effect="plain">仅 ADMIN 可退役</el-tag>
            <el-button size="small" :loading="loading" @click="loadCandidates">刷新</el-button>
          </div>
        </div>
      </template>

      <el-table v-if="store.candidates.length" :data="store.candidates" size="small">
        <el-table-column prop="promotionId" label="候选 ID" width="150" />
        <el-table-column prop="symbol" label="品种" width="90" />
        <el-table-column prop="trialId" label="来源 Trial" width="150" />
        <el-table-column label="当前阶段" width="145">
          <template #default="{ row }">
            <el-tag size="small" :type="stageTagType(row.stage)">{{ row.stage }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="holdoutPreregId" label="盲测预登记号" width="140" />
        <el-table-column prop="demoAccountId" label="模拟盘账户" width="130" />
        <el-table-column prop="reviewerNote" label="审核备注" min-width="200" show-overflow-tooltip />
        <el-table-column label="操作" width="170" fixed="right">
          <template #default="{ row }">
            <el-button
              v-if="row.stage !== 'RETIRED'"
              size="small"
              type="danger"
              link
              @click="openRetirement(row)"
            >
              退役
            </el-button>
          </template>
        </el-table-column>
      </el-table>
      <el-empty v-else description="暂无历史候选" />
    </el-card>

    <!-- One-Time HOLDOUT Blind-Test Slots -->
    <el-card shadow="never">
      <template #header>
        <div class="card-hdr">
          <span>一次性 HOLDOUT 盲测槽位锁 (t_rsi_holdout_slot)</span>
          <el-tag size="small" type="info" effect="plain">
            可用 {{ availableSlotCount }} / 总计 {{ holdoutSlots.length }}
          </el-tag>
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
      </el-table>
      <el-empty v-else description="暂无 Demo/实盘在线漂移评估记录" />
    </el-card>

    <el-dialog v-model="dialogVisible" title="退役候选" width="460px">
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
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue';
import { ElMessage } from 'element-plus';
import { fetchDriftSnapshots, fetchHoldoutSlots, transitionCandidate } from '@/api/alphaRsi';
import { useAlphaRsiStore } from '@/stores/alphaRsiStore';
import type { CandidatePromotionRecord, DriftSnapshotRecord, HoldoutSlotRecord } from '@/types/alphaRsi';

const store = useAlphaRsiStore();
const loading = ref(false);
const submitting = ref(false);
const dialogVisible = ref(false);
const activePromotionId = ref('');
const holdoutSlots = ref<HoldoutSlotRecord[]>([]);
const driftSnapshots = ref<DriftSnapshotRecord[]>([]);

const availableSlotCount = computed(() => holdoutSlots.value.filter((s) => s.status === 'AVAILABLE').length);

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
