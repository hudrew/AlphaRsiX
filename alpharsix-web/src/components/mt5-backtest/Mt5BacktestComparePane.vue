<template>
  <div class="main-scroll-body charts-pad">
    <div class="cmp-bar">
      <el-select
        :model-value="selectedCompareIds"
        multiple
        :multiple-limit="4"
        filterable
        size="small"
        placeholder="选择 2~4 份存档进行对比"
        style="flex: 1; max-width: 520px"
        @update:model-value="(val: string[]) => $emit('update:selectedCompareIds', val)"
      >
        <el-option
          v-for="a in archives"
          :key="a.archiveId"
          :value="a.archiveId"
          :label="`${a.name} (${a.symbol} ${a.timeframe} · PF ${(a.metrics?.profitFactor || 0).toFixed(2)})`"
        />
      </el-select>
      <el-button size="small" type="primary" :disabled="selectedCompareIds.length < 2" :loading="comparing" @click="$emit('run-compare')">
        执行对比
      </el-button>
      <el-button size="small" type="success" :disabled="selectedCompareIds.length < 2" :loading="comparingAi" @click="$emit('run-compare-ai')">
        AI 评审
      </el-button>
    </div>

    <div v-if="compareData" class="detail-stack" style="margin-top: 10px">
      <el-card v-if="compareAiResult?.comparison" shadow="never">
        <template #header>
          <div class="card-hdr">
            <span class="card-hdr-title">AI 多版本迭代对比裁决</span>
            <span class="mono muted">{{ compareAiResult.provider }} / {{ compareAiResult.model }}</span>
          </div>
        </template>
        <p class="exec-summary">{{ compareAiResult.comparison.verdictCn }}</p>
        <p class="muted"><b>过拟合核查：</b>{{ compareAiResult.comparison.overfittingCheckCn }}</p>
        <div class="two-col" style="margin-top: 8px">
          <div class="list-box good">
            <div class="list-title">主要改进</div>
            <ul><li v-for="(x, i) in compareAiResult.comparison.keyImprovements" :key="i">{{ x }}</li></ul>
          </div>
          <div class="list-box warn">
            <div class="list-title">退化 / 风险提示</div>
            <ul><li v-for="(x, i) in compareAiResult.comparison.keyRegressions" :key="i">{{ x }}</li></ul>
          </div>
        </div>
        <p class="next-plan" style="margin-top: 8px"><b>下一步建议：</b>{{ compareAiResult.comparison.nextStepRecommendationCn }}</p>
      </el-card>

      <el-card shadow="never">
        <template #header><span class="card-hdr-title">归一化资金净值曲线叠加（基准 = 100）</span></template>
        <Mt5BacktestCompareChart :curves="compareData.curves || []" />
      </el-card>

      <el-card shadow="never">
        <template #header><span class="card-hdr-title">核心绩效指标横向对比</span></template>
        <el-table :data="compareData.archives || []" size="small" stripe class="mt5-dense-table">
          <el-table-column prop="name" label="存档名称" min-width="190" />
          <el-table-column label="净利润" width="105" align="right">
            <template #default="{ row }">
              <b class="mono" :class="(row.metrics?.netProfit || 0) >= 0 ? 'pos' : 'neg'">{{ fmtUsd(row.metrics?.netProfit) }}</b>
            </template>
          </el-table-column>
          <el-table-column label="PF" width="70" align="right">
            <template #default="{ row }"><span class="mono">{{ (row.metrics?.profitFactor || 0).toFixed(2) }}</span></template>
          </el-table-column>
          <el-table-column label="最大回撤%" width="90" align="right">
            <template #default="{ row }"><span class="mono">{{ (row.metrics?.maxEquityDrawdownPct || 0).toFixed(1) }}%</span></template>
          </el-table-column>
          <el-table-column label="MC 95% DD" width="90" align="right">
            <template #default="{ row }"><span class="mono">{{ (row.monteCarloDd95Pct || 0).toFixed(1) }}%</span></template>
          </el-table-column>
          <el-table-column label="恢复因子" width="80" align="right">
            <template #default="{ row }"><span class="mono">{{ (row.metrics?.recoveryFactor || 0).toFixed(2) }}</span></template>
          </el-table-column>
          <el-table-column label="夏普" width="70" align="right">
            <template #default="{ row }"><span class="mono">{{ (row.metrics?.sharpeRatio || 0).toFixed(2) }}</span></template>
          </el-table-column>
          <el-table-column label="交易数 / 胜率" width="110" align="right">
            <template #default="{ row }">
              <span class="mono">{{ row.metrics?.totalTrades || 0 }} / {{ (row.metrics?.winRatePct || 0).toFixed(0) }}%</span>
            </template>
          </el-table-column>
        </el-table>
      </el-card>

      <el-card shadow="never">
        <template #header><span class="card-hdr-title">.set 参数差异高亮表 (Config Diff)</span></template>
        <el-table :data="compareData.paramDiffs || []" size="small" stripe max-height="240" class="mt5-dense-table">
          <el-table-column label="参数名" min-width="160">
            <template #default="{ row }">
              <code class="mono">{{ row.paramName }}</code>
              <el-tag v-if="row.changed" size="small" type="warning" style="margin-left: 6px">有变更</el-tag>
            </template>
          </el-table-column>
          <el-table-column
            v-for="a in compareData.archives || []"
            :key="a.archiveId"
            :label="a.name"
            min-width="130"
          >
            <template #default="{ row }">
              <span class="mono" :class="{ 'diff-val': row.changed }">{{ row.values?.[a.archiveId] ?? '--' }}</span>
            </template>
          </el-table-column>
        </el-table>
      </el-card>
    </div>
  </div>
</template>

<script setup lang="ts">
import Mt5BacktestCompareChart from '@/components/mt5-backtest/Mt5BacktestCompareChart.vue';
import type { Mt5BacktestArchiveSummary } from '@/composables/useMt5BacktestArchives';

interface CompareAiResultLike {
  provider?: string;
  model?: string;
  comparison?: {
    verdictCn?: string;
    overfittingCheckCn?: string;
    keyImprovements?: string[];
    keyRegressions?: string[];
    nextStepRecommendationCn?: string;
  };
}

interface CompareDataLike {
  curves?: Array<Record<string, unknown>>;
  archives?: Array<Record<string, unknown> & { archiveId: string; name: string }>;
  paramDiffs?: Array<Record<string, unknown>>;
}

defineProps<{
  archives: Array<Mt5BacktestArchiveSummary & { metrics?: Record<string, number> }>;
  selectedCompareIds: string[];
  comparing: boolean;
  comparingAi: boolean;
  compareData: CompareDataLike | null;
  compareAiResult: CompareAiResultLike | null;
  fmtUsd: (v: unknown) => string;
}>();

defineEmits<{
  'update:selectedCompareIds': [val: string[]];
  'run-compare': [];
  'run-compare-ai': [];
}>();
</script>

<style scoped>
.main-scroll-body { flex: 1; min-height: 0; overflow-y: auto; }
.charts-pad { padding: 10px; }
.cmp-bar { display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap; }
.detail-stack { display: flex; flex-direction: column; gap: 10px; }
.card-hdr { display: flex; align-items: center; justify-content: space-between; }
.card-hdr-title { font-weight: 600; font-size: 13px; }
.two-col { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 10px; }
.list-box { padding: 8px 12px; border-radius: 8px; font-size: 12px; }
.list-box.good { background: var(--tint-green); }
.list-box.warn { background: var(--tint-orange); }
.list-title { font-weight: 600; margin-bottom: 4px; }
.diff-val { color: var(--apple-orange); font-weight: 600; }
.mt5-dense-table :deep(.el-table__cell) { padding: 4px 0; font-size: 12px; }
.pos { color: var(--apple-green); }
.neg { color: var(--apple-red); }
.muted { font-size: 11.5px; color: var(--text-secondary); }
.mono { font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace; font-variant-numeric: tabular-nums; }
</style>
