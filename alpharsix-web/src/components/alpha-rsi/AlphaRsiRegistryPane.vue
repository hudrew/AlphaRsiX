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
import { onMounted, reactive, ref } from 'vue';
import { ElMessage } from 'element-plus';
import { transitionCandidate } from '@/api/alphaRsi';
import { useAlphaRsiStore } from '@/stores/alphaRsiStore';
import type { CandidatePromotionRecord } from '@/types/alphaRsi';

const store = useAlphaRsiStore();
const loading = ref(false);
const submitting = ref(false);
const dialogVisible = ref(false);
const activePromotionId = ref('');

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
    await store.refreshCandidates();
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
