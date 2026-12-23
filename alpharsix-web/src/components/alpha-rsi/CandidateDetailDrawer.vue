<template>
  <el-drawer
    :model-value="visible"
    :title="candidate ? `候选详情 · ${candidate.promotionId}` : '候选详情'"
    size="min(680px, 94vw)"
    destroy-on-close
    @update:model-value="emit('update:visible', $event)"
  >
    <div v-if="candidate" class="detail-body">
      <section class="detail-section">
        <div class="sec-title">6 阶段晋升进度</div>
        <el-steps :active="activeStepIndex" :process-status="stepProcessStatus" finish-status="success" simple>
          <el-step title="BACKTEST_PASS" />
          <el-step title="OOS_REQUESTED" />
          <el-step :title="candidate.stage === 'OOS_FAILED' ? 'OOS_FAILED' : 'OOS_PASS'" />
          <el-step title="DEMO_OBSERVE" />
          <el-step title="APPROVED_EXPORT" />
        </el-steps>
        <el-alert
          v-if="candidate.stage === 'RETIRED'"
          class="mt-8"
          type="info"
          show-icon
          :closable="false"
          title="该候选已退役 (RETIRED)，不可继续推进或导出实盘清单。"
        />
      </section>

      <section class="detail-section">
        <div class="sec-title">基础与防篡改指纹</div>
        <el-descriptions :column="2" size="small" border>
          <el-descriptions-item label="候选 ID"><span class="mono">{{ candidate.promotionId }}</span></el-descriptions-item>
          <el-descriptions-item label="品种">{{ candidate.symbol }}</el-descriptions-item>
          <el-descriptions-item label="来源 Trial"><span class="mono">{{ candidate.trialId }}</span></el-descriptions-item>
          <el-descriptions-item label="EA 档案"><span class="mono">{{ candidate.profileId }}</span></el-descriptions-item>
          <el-descriptions-item label="HOLDOUT 槽位">
            <span class="mono">{{ candidate.holdoutSlotId || '--' }}</span>
          </el-descriptions-item>
          <el-descriptions-item label="预登记号">
            <span class="mono">{{ candidate.holdoutPreregId || '--' }}</span>
          </el-descriptions-item>
          <el-descriptions-item label="盲测结论">
            <el-tag v-if="candidate.holdoutPass === true" size="small" type="success">PASS</el-tag>
            <el-tag v-else-if="candidate.holdoutPass === false" size="small" type="danger">FAILED</el-tag>
            <span v-else>--</span>
          </el-descriptions-item>
          <el-descriptions-item label="Demo 账户 / 笔数">
            {{ candidate.demoAccountId || '--' }} ({{ candidate.demoTradesCount }} 笔)
          </el-descriptions-item>
          <el-descriptions-item label="签发人">{{ candidate.approvedBy || '--' }}</el-descriptions-item>
          <el-descriptions-item label="更新时间">{{ fmtDateTime(candidate.updatedAtUtcMs) }}</el-descriptions-item>
          <el-descriptions-item label="Export SHA-256" :span="2">
            <span class="mono break-all">{{ candidate.exportBundleSha256 || '未签发冻结' }}</span>
          </el-descriptions-item>
          <el-descriptions-item label="审核备注" :span="2">
            {{ candidate.reviewerNote || '--' }}
          </el-descriptions-item>
        </el-descriptions>
      </section>

      <section v-if="candidate.stage === 'APPROVED_EXPORT'" class="detail-section">
        <div class="sec-hdr">
          <span class="sec-title">签发清单与 Core/ 完整性核验</span>
          <div class="sec-actions">
            <el-button size="small" :loading="manifestLoading" :disabled="!isAdmin" @click="loadManifest">
              校验防篡改指纹
            </el-button>
            <el-button
              v-if="manifest"
              size="small"
              type="primary"
              plain
              :disabled="!isAdmin"
              @click="emit('export-manifest', candidate)"
            >
              下载 JSON 清单
            </el-button>
          </div>
        </div>
        <el-alert
          v-if="manifestError"
          type="error"
          show-icon
          :closable="false"
          :title="manifestError"
        />
        <el-descriptions v-else-if="manifest" :column="1" size="small" border>
          <el-descriptions-item label="Core/ SHA-256">
            <span class="mono break-all">{{ manifest.coreManifestSha256 }}</span>
          </el-descriptions-item>
          <el-descriptions-item label="Base .set SHA-256">
            <span class="mono break-all">{{ manifest.baseSetSha256 }}</span>
          </el-descriptions-item>
          <el-descriptions-item label="Export Bundle SHA-256">
            <span class="mono break-all">{{ manifest.exportBundleSha256 }}</span>
          </el-descriptions-item>
          <el-descriptions-item label="自动实盘部署许可">
            <el-tag size="small" type="danger">{{ manifest.autoLiveDeployAllowed ? 'TRUE' : 'FALSE (强制人工签发)' }}</el-tag>
          </el-descriptions-item>
        </el-descriptions>
      </section>

      <section class="detail-section">
        <div class="sec-hdr">
          <span class="sec-title">蒙特卡洛回撤与仓位风控核验 (Block Bootstrap)</span>
          <el-button size="small" type="primary" plain :loading="mcLoading" @click="executeMonteCarlo">
            运行 DD95/DD99 校验
          </el-button>
        </div>
        <div class="mc-inputs">
          <el-input
            v-model="returnsInput"
            type="textarea"
            :rows="2"
            size="small"
            placeholder="输入逗号分隔的 OOS 单笔收益率(%)，例如: 1.2, -0.8, 0.9, -0.5, 1.4, ..."
          />
          <div class="mc-params">
            <label>迭代次数
              <el-input-number v-model="mcIterations" size="small" :min="100" :max="10000" :step="500" />
            </label>
            <label>Block 长度
              <el-input-number v-model="mcBlockSize" size="small" :min="1" :max="20" />
            </label>
            <label>漏单概率
              <el-input-number v-model="mcMissedProb" size="small" :min="0" :max="0.5" :step="0.01" :precision="2" />
            </label>
          </div>
        </div>
        <div v-if="mcResult" class="mc-grid">
          <div class="mc-kpi">
            <span class="lbl">DD50</span>
            <strong class="mono">{{ mcResult.dd50Pct.toFixed(2) }}%</strong>
          </div>
          <div class="mc-kpi">
            <span class="lbl">DD95</span>
            <strong class="mono warn">{{ mcResult.dd95Pct.toFixed(2) }}%</strong>
          </div>
          <div class="mc-kpi">
            <span class="lbl">DD99</span>
            <strong class="mono danger">{{ mcResult.dd99Pct.toFixed(2) }}%</strong>
          </div>
          <div class="mc-kpi">
            <span class="lbl">盈利概率</span>
            <strong class="mono">{{ (mcResult.probProfitable * 100).toFixed(1) }}%</strong>
          </div>
          <div class="mc-kpi">
            <span class="lbl">触日亏概率</span>
            <strong class="mono">{{ (mcResult.dailyLossBreachProb * 100).toFixed(1) }}%</strong>
          </div>
          <div class="mc-kpi">
            <span class="lbl">建议单笔风险</span>
            <strong class="mono">{{ mcResult.recommendedRiskPerTradePct.toFixed(2) }}%</strong>
          </div>
        </div>
      </section>
    </div>
  </el-drawer>
</template>

<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import { ElMessage } from 'element-plus';
import { fetchCandidateExportManifest, runMonteCarlo } from '@/api/alphaRsi';
import type {
  CandidatePromotionRecord,
  ExportBundleManifest,
  MonteCarloResponse
} from '@/types/alphaRsi';

const props = defineProps<{
  visible: boolean;
  candidate: CandidatePromotionRecord | null;
  isAdmin: boolean;
}>();

const emit = defineEmits<{
  (e: 'update:visible', value: boolean): void;
  (e: 'export-manifest', candidate: CandidatePromotionRecord): void;
}>();

const manifestLoading = ref(false);
const manifest = ref<ExportBundleManifest | null>(null);
const manifestError = ref('');

const returnsInput = ref('1.1, -0.7, 0.9, -0.6, 1.3, 0.5, -0.8, 1.2, 0.4, -0.5, 1.0, -0.7, 0.8, 1.1, -0.6');
const mcIterations = ref(1000);
const mcBlockSize = ref(3);
const mcMissedProb = ref(0.02);
const mcLoading = ref(false);
const mcResult = ref<MonteCarloResponse | null>(null);

watch(
  () => props.candidate?.promotionId,
  () => {
    manifest.value = null;
    manifestError.value = '';
    mcResult.value = null;
  }
);

const activeStepIndex = computed(() => {
  const stage = props.candidate?.stage ?? '';
  switch (stage) {
    case 'BACKTEST_PASS':
      return 0;
    case 'OOS_REQUESTED':
      return 1;
    case 'OOS_PASS':
    case 'OOS_FAILED':
      return 2;
    case 'DEMO_OBSERVE':
      return 3;
    case 'APPROVED_EXPORT':
      return 5;
    default:
      return 0;
  }
});

const stepProcessStatus = computed<'error' | 'process' | 'finish'>(() => {
  const stage = props.candidate?.stage ?? '';
  if (stage === 'OOS_FAILED' || stage === 'RETIRED') return 'error';
  if (stage === 'APPROVED_EXPORT') return 'finish';
  return 'process';
});

function fmtDateTime(utcMs: number | null | undefined): string {
  if (!utcMs) return '--';
  return new Date(utcMs).toISOString().replace('T', ' ').slice(0, 19) + 'Z';
}

async function loadManifest(): Promise<void> {
  if (!props.candidate) return;
  manifestLoading.value = true;
  manifestError.value = '';
  try {
    manifest.value = await fetchCandidateExportManifest(props.candidate.promotionId);
    ElMessage.success('清单防篡改 SHA-256 核验通过');
  } catch (err: unknown) {
    manifestError.value = err instanceof Error ? err.message : '清单核验失败';
  } finally {
    manifestLoading.value = false;
  }
}

async function executeMonteCarlo(): Promise<void> {
  const nums = returnsInput.value
    .split(/[\s,;]+/)
    .map((x) => Number(x.trim()))
    .filter((x) => Number.isFinite(x));
  if (nums.length < 5) {
    ElMessage.warning('请至少提供 5 笔 OOS 收益率数值');
    return;
  }
  mcLoading.value = true;
  try {
    mcResult.value = await runMonteCarlo({
      oosTradeReturnsPct: nums,
      iterations: mcIterations.value,
      blockSize: mcBlockSize.value,
      missedFillProb: mcMissedProb.value
    });
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '蒙特卡洛校验失败');
  } finally {
    mcLoading.value = false;
  }
}
</script>

<style scoped>
.detail-body {
  display: flex;
  flex-direction: column;
  gap: 16px;
}
.detail-section {
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.sec-hdr {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
}
.sec-actions {
  display: flex;
  align-items: center;
  gap: 8px;
}
.sec-title {
  font-size: 13px;
  font-weight: 600;
  color: var(--el-text-color-primary);
}
.mt-8 {
  margin-top: 8px;
}
.mono {
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
}
.break-all {
  word-break: break-all;
}
.mc-inputs {
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.mc-params {
  display: flex;
  flex-wrap: wrap;
  gap: 12px;
  font-size: 12px;
  color: var(--el-text-color-secondary);
}
.mc-params label {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}
.mc-grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 8px;
}
.mc-kpi {
  padding: 8px 10px;
  border-radius: 6px;
  border: 1px solid var(--el-border-color-lighter);
  background: var(--el-fill-color-light);
  display: flex;
  flex-direction: column;
  gap: 2px;
}
.mc-kpi .lbl {
  font-size: 11px;
  color: var(--el-text-color-secondary);
}
.mc-kpi strong {
  font-size: 15px;
}
.mc-kpi strong.warn {
  color: var(--el-color-warning);
}
.mc-kpi strong.danger {
  color: var(--el-color-danger);
}
</style>
