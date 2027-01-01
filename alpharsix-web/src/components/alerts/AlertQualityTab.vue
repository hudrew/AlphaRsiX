<template>
  <div v-if="!qualityReport || qualityReport.totalAlertsEvaluated === 0">
    <el-empty description="当前活跃批次尚无已评估的历史提醒统计，请执行一次回测或行情同步后刷新" />
  </div>
  <template v-else>
    <div class="kpi-grid" style="margin-bottom: 12px">
      <div class="kpi-box">
        <div class="kpi-label">已评估方向性信号总数</div>
        <div class="kpi-val">{{ qualityReport.totalAlertsEvaluated }}</div>
        <div class="kpi-sub">前瞻 H 根 Bar 客观胜率与 MFE/MAE 评估</div>
      </div>
      <div class="kpi-box">
        <div class="kpi-label">整体方向胜率</div>
        <div class="kpi-val" :style="{ color: qualityReport.overallWinRate >= 0.52 ? 'var(--apple-green)' : 'var(--apple-orange)' }">
          {{ (qualityReport.overallWinRate * 100).toFixed(1) }}%
        </div>
        <div class="kpi-sub">全部启用规则综合命中率</div>
      </div>
      <div class="kpi-box">
        <div class="kpi-label">Alpharsix 顺势过滤胜率</div>
        <div class="kpi-val" style="color: var(--apple-green)">
          {{ (qualityReport.overallAlignedWinRate * 100).toFixed(1) }}%
        </div>
        <div class="kpi-sub">与行情状态同向共振的信号胜率</div>
      </div>
      <div class="kpi-box">
        <div class="kpi-label">逆势 / 未共振信号胜率</div>
        <div class="kpi-val" style="color: var(--text-secondary)">
          {{ (qualityReport.overallUnalignedWinRate * 100).toFixed(1) }}%
        </div>
        <div class="kpi-sub">
          过滤增益: {{ ((qualityReport.overallAlignedWinRate - qualityReport.overallUnalignedWinRate) * 100).toFixed(1) }} pp
        </div>
      </div>
    </div>

    <el-table :data="qualityReport.byAlertType || []" stripe size="small" max-height="460">
      <el-table-column prop="alertType" label="规则类型" min-width="210">
        <template #default="{ row }"><code class="mono">{{ row.alertType }}</code></template>
      </el-table-column>
      <el-table-column prop="category" label="分类" width="110" />
      <el-table-column prop="evaluatedCount" label="样本数" width="80" align="center" />
      <el-table-column label="方向胜率" width="95" align="right">
        <template #default="{ row }">
          <b class="mono" :style="{ color: row.winRate >= 0.55 ? 'var(--apple-green)' : (row.winRate < 0.45 ? 'var(--apple-red)' : 'inherit') }">
            {{ (row.winRate * 100).toFixed(1) }}%
          </b>
        </template>
      </el-table-column>
      <el-table-column label="前瞻均收益 (ATR)" width="130" align="right">
        <template #default="{ row }">
          <span class="mono" :style="{ color: row.avgForwardRetAtr >= 0 ? 'var(--apple-green)' : 'var(--apple-red)' }">
            {{ row.avgForwardRetAtr >= 0 ? '+' : '' }}{{ row.avgForwardRetAtr.toFixed(3) }}
          </span>
        </template>
      </el-table-column>
      <el-table-column label="均值 MFE / MAE (ATR)" width="155" align="right">
        <template #default="{ row }">
          <span class="mono">+{{ row.avgMfeAtr.toFixed(2) }} / -{{ row.avgMaeAtr.toFixed(2) }}</span>
        </template>
      </el-table-column>
      <el-table-column label="顺势胜率 / 过滤增益" width="165" align="right">
        <template #default="{ row }">
          <span class="mono">
            {{ row.alignedCount > 0 ? `${(row.alignedWinRate * 100).toFixed(1)}%` : '--' }}
            <span
              v-if="row.alignedCount > 0 && row.unalignedCount > 0"
              :style="{ color: row.alpharsixFilterLift >= 0 ? 'var(--apple-green)' : 'var(--apple-red)' }"
            >
              ({{ row.alpharsixFilterLift >= 0 ? '+' : '' }}{{ (row.alpharsixFilterLift * 100).toFixed(1) }}pp)
            </span>
          </span>
        </template>
      </el-table-column>
      <el-table-column label="评级" width="75" align="center">
        <template #default="{ row }">
          <el-tag
            size="small"
            effect="dark"
            :type="row.qualityGrade === 'A' ? 'success' : (row.qualityGrade === 'B' ? 'primary' : (row.qualityGrade === 'C' ? 'warning' : (row.qualityGrade === 'D' ? 'danger' : 'info')))"
          >
            {{ row.qualityGrade }}
          </el-tag>
        </template>
      </el-table-column>
    </el-table>
  </template>
</template>

<script setup lang="ts">
import type { AlertQualityReport } from './types';

defineProps<{
  qualityReport: AlertQualityReport | null;
}>();
</script>
