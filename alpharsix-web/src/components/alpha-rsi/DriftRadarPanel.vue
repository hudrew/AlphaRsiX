<template>
  <el-card shadow="never">
    <template #header>
      <div class="card-hdr">
        <span>在线漂移与衰退雷达 (PSI + CUSUM · 只读告警，不自动改实盘)</span>
        <el-tag size="small" type="info" effect="plain">{{ snapshots.length }} 条</el-tag>
      </div>
    </template>
    <el-table v-if="snapshots.length" :data="snapshots" size="small" stripe>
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
            @click="emit('queue-re-evolution', row)"
          >
            排队离线再进化
          </el-button>
        </template>
      </el-table-column>
    </el-table>
    <el-empty v-else description="暂无 Demo/实盘在线漂移评估记录" />
  </el-card>
</template>

<script setup lang="ts">
import type { DriftSnapshotRecord } from '@/types/alphaRsi';

defineProps<{
  snapshots: DriftSnapshotRecord[];
  isAdmin: boolean;
}>();

const emit = defineEmits<{
  (e: 'queue-re-evolution', drift: DriftSnapshotRecord): void;
}>();

function driftTagType(state: string): 'success' | 'warning' | 'danger' | 'info' {
  if (state === 'HEALTHY') return 'success';
  if (state === 'WARN') return 'warning';
  if (state === 'RETIRE_SUGGESTED') return 'danger';
  return 'info';
}
</script>

<style scoped>
.card-hdr {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}
.mono {
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
}
</style>
