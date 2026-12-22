<template>
  <el-card shadow="never" class="stepper-card">
    <template #header>
      <div class="card-hdr">
        <span>Harness 进化流水线与实时预算</span>
        <div class="hdr-tags">
          <el-tag size="small" :type="sseConnected ? 'success' : 'warning'" effect="plain">
            {{ sseConnected ? 'SSE 实时流在线' : '轮询模式' }}
          </el-tag>
          <el-tag v-if="campaign" size="small" :type="statusTagType(campaign.status)" effect="plain">
            {{ campaign.status }}
          </el-tag>
        </div>
      </div>
    </template>

    <el-steps :active="activeStep" finish-status="success" align-center class="pipeline-steps">
      <el-step title="归因上下文" description="隔离 HOLDOUT" />
      <el-step title="L1/L2 假设" description="有界变异" />
      <el-step title="静态审计" description="零DLL/零未来" />
      <el-step title="MT5 编译" description="/portable" />
      <el-step title="真实 Tick" description="Model=4" />
      <el-step title="漏斗裁判" description="WFA/压力/高原" />
      <el-step title="蒙特卡洛" description="DD95/DD99" />
      <el-step title="账本沉淀" description="累计 N 惩罚" />
    </el-steps>

    <div v-if="campaign" class="budget-grid">
      <div class="budget-item">
        <div class="budget-label">
          <span>进化代数</span>
          <span class="mono">{{ campaign.currentGeneration }} / {{ campaign.maxGenerations }}</span>
        </div>
        <el-progress :percentage="genPct" :stroke-width="6" :show-text="false" />
      </div>
      <div class="budget-item">
        <div class="budget-label">
          <span>Token 消耗</span>
          <span class="mono">{{ campaign.tokenUsageTotal.toLocaleString() }} / {{ maxTokens.toLocaleString() }}</span>
        </div>
        <el-progress
          :percentage="tokenPct"
          :stroke-width="6"
          :status="tokenPct >= 90 ? 'exception' : undefined"
          :show-text="false"
        />
      </div>
      <div class="budget-item">
        <div class="budget-label">
          <span>累计试错 N</span>
          <span class="mono">{{ campaign.totalTrialsN }}</span>
        </div>
        <div class="budget-sub">
          最佳 Fitness:
          <b class="mono">{{ campaign.bestFitnessScore != null ? campaign.bestFitnessScore.toFixed(4) : '--' }}</b>
        </div>
      </div>
    </div>
  </el-card>
</template>

<script setup lang="ts">
import { computed } from 'vue';
import type { CampaignRecord } from '@/types/alphaRsi';

const props = defineProps<{
  campaign: CampaignRecord | null;
  sseConnected: boolean;
}>();

const maxTokens = computed(() => {
  const raw = props.campaign?.budgetConfig?.maxTotalTokens ?? props.campaign?.budgetConfig?.max_total_tokens;
  const n = Number(raw);
  return Number.isFinite(n) && n > 0 ? n : 200_000;
});

const genPct = computed(() => {
  if (!props.campaign || props.campaign.maxGenerations <= 0) return 0;
  return Math.min(100, Math.round((props.campaign.currentGeneration / props.campaign.maxGenerations) * 100));
});

const tokenPct = computed(() => {
  if (!props.campaign || maxTokens.value <= 0) return 0;
  return Math.min(100, Math.round((props.campaign.tokenUsageTotal / maxTokens.value) * 100));
});

const activeStep = computed(() => {
  const st = props.campaign?.status;
  if (!st || st === 'CREATED') return 0;
  if (st === 'RUNNING') return 5;
  if (st === 'COMPLETED' || st === 'EARLY_STOPPED') return 8;
  return 6;
});

function statusTagType(status: string): 'success' | 'warning' | 'danger' | 'info' {
  if (status === 'RUNNING') return 'success';
  if (status === 'FAILED' || status === 'BUDGET_EXCEEDED') return 'danger';
  if (status === 'STOPPED' || status === 'EARLY_STOPPED') return 'warning';
  return 'info';
}
</script>

<style scoped>
.card-hdr {
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-weight: 600;
  font-size: 13px;
}
.hdr-tags {
  display: flex;
  gap: 6px;
}
.pipeline-steps {
  margin: 4px 0 14px;
}
.budget-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(220px, 1fr));
  gap: 12px;
}
.budget-item {
  padding: 8px 10px;
  border-radius: 6px;
  background: var(--el-fill-color-lighter);
}
.budget-label {
  display: flex;
  justify-content: space-between;
  font-size: 12px;
  margin-bottom: 6px;
  color: var(--el-text-color-secondary);
}
.budget-sub {
  font-size: 12px;
  color: var(--el-text-color-regular);
}
.mono {
  font-variant-numeric: tabular-nums;
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
}
</style>
