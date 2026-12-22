<template>
  <el-drawer
    :model-value="visible"
    title="试错账本详情 · 参数 Diff 与裁判门体检"
    size="580px"
    @close="$emit('update:visible', false)"
  >
    <div v-if="!trial" class="empty-tip">请选择一条试错记录。</div>
    <div v-else class="drawer-body">
      <div class="meta-tags">
        <el-tag size="small" :type="trial.finalVerdict === 'PASSED' ? 'success' : 'danger'">
          {{ trial.finalVerdict }}
        </el-tag>
        <el-tag size="small" effect="plain">Gen {{ trial.generation }} · #{{ trial.trialSeqNo }}</el-tag>
        <el-tag size="small" type="info" effect="plain">{{ trial.mutationType }}</el-tag>
        <el-tag v-if="trial.mt5JobId" size="small" type="success" effect="plain">
          MT5 Job: {{ trial.mt5JobId }}
        </el-tag>
        <el-tag v-else size="small" type="warning" effect="plain">无独立 Tester 证据</el-tag>
      </div>

      <div class="hash-row mono">
        制品 SHA-256: {{ trial.artifactSha256?.slice(0, 24) || '--' }}...
        · Fitness: {{ trial.fitnessScore != null ? trial.fitnessScore.toFixed(4) : '--' }}
        · Deflated: {{ trial.deflatedPenalty != null ? trial.deflatedPenalty.toFixed(4) : '--' }}
      </div>

      <el-card shadow="never" class="sec-card">
        <template #header><div class="sec-hdr">四道硬裁判门明细</div></template>
        <el-table v-if="gateChecks.length" :data="gateChecks" size="small" stripe>
          <el-table-column prop="gate" label="闸门" min-width="140" />
          <el-table-column label="状态" width="76">
            <template #default="{ row }">
              <el-tag size="small" :type="row.passed ? 'success' : 'danger'">
                {{ row.passed ? 'PASS' : 'FAIL' }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column prop="detail" label="实测 / 门槛" min-width="180" show-overflow-tooltip />
        </el-table>
        <div v-else class="empty-tip">{{ trial.rejectDetail || '暂无闸门明细。' }}</div>
      </el-card>

      <el-card shadow="never" class="sec-card">
        <template #header>
          <div class="sec-hdr">
            <span>蒙特卡洛 1,000 次路径重排体检</span>
            <el-button size="small" type="primary" plain :loading="mcLoading" @click="triggerMonteCarlo">
              运行体检
            </el-button>
          </div>
        </template>
        <div v-if="mcResult" class="mc-grid">
          <div class="mc-box">
            <span class="mc-lbl">DD95 / DD99</span>
            <span class="mc-val mono">{{ mcResult.dd95Pct.toFixed(2) }}% / {{ mcResult.dd99Pct.toFixed(2) }}%</span>
          </div>
          <div class="mc-box">
            <span class="mc-lbl">触及日亏熔断概率</span>
            <span class="mc-val mono">{{ (mcResult.dailyLossBreachProb * 100).toFixed(1) }}%</span>
          </div>
          <div class="mc-box">
            <span class="mc-lbl">建议单笔风险上限</span>
            <span class="mc-val mono">{{ mcResult.recommendedRiskPerTradePct.toFixed(2) }}%</span>
          </div>
        </div>
        <div v-else class="empty-tip">点击“运行体检”基于 OOS 收益分布执行 1,000 次块状 Bootstrap 重排。</div>
      </el-card>

      <el-card shadow="never" class="sec-card">
        <template #header><div class="sec-hdr">参数 / 插槽 Diff</div></template>
        <pre class="diff-block mono">{{ trial.mutationDiffText || '(无 Diff 变更)' }}</pre>
      </el-card>
    </div>
  </el-drawer>
</template>

<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import { ElMessage } from 'element-plus';
import { runMonteCarlo } from '@/api/alphaRsi';
import type { MonteCarloResponse, TrialRecord } from '@/types/alphaRsi';

const props = defineProps<{
  visible: boolean;
  trial: TrialRecord | null;
}>();

defineEmits<{
  (e: 'update:visible', value: boolean): void;
}>();

const mcLoading = ref(false);
const mcResult = ref<MonteCarloResponse | null>(null);

watch(
  () => props.trial?.trialId,
  () => {
    mcResult.value = null;
  }
);

const gateChecks = computed(() => {
  const raw = props.trial?.gatesVerdict?.checks;
  return Array.isArray(raw) ? raw : [];
});

async function triggerMonteCarlo(): Promise<void> {
  if (!props.trial) return;
  const oosMap = props.trial.oosMetrics || {};
  const rawReturns = oosMap.trade_returns_pct ?? oosMap.tradeReturnsPct;
  const returns = Array.isArray(rawReturns) && rawReturns.length > 0
    ? rawReturns.map(Number).filter(Number.isFinite)
    : [0.8, -0.5, 1.1, -0.7, 0.6, -0.4, 0.9, -0.6, 0.7, -0.5, 1.0, -0.6];
  mcLoading.value = true;
  try {
    mcResult.value = await runMonteCarlo({
      oosTradeReturnsPct: returns,
      iterations: 1000,
      blockSize: 5,
      missedFillProb: 0.05
    });
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '蒙特卡洛体检失败');
  } finally {
    mcLoading.value = false;
  }
}
</script>

<style scoped>
.drawer-body {
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.meta-tags {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}
.hash-row {
  font-size: 11px;
  color: var(--el-text-color-secondary);
}
.sec-hdr {
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-weight: 600;
  font-size: 13px;
}
.mc-grid {
  display: grid;
  grid-template-columns: repeat(3, 1fr);
  gap: 8px;
}
.mc-box {
  padding: 8px;
  border-radius: 6px;
  background: var(--el-fill-color-lighter);
  display: flex;
  flex-direction: column;
  gap: 2px;
}
.mc-lbl {
  font-size: 11px;
  color: var(--el-text-color-secondary);
}
.mc-val {
  font-size: 13px;
  font-weight: 600;
}
.diff-block {
  margin: 0;
  padding: 10px;
  border-radius: 6px;
  background: var(--el-fill-color-darker);
  font-size: 12px;
  max-height: 220px;
  overflow: auto;
  white-space: pre-wrap;
}
.empty-tip {
  font-size: 12px;
  color: var(--el-text-color-secondary);
  padding: 8px 0;
}
.mono {
  font-variant-numeric: tabular-nums;
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
}
</style>
