<template>
  <div class="tester-pane">
    <div class="inputs-bar">
      <span class="mono sub-info">
        {{ archiveName ? `${archiveName} · 共 ${tradesPage.total || 0} 笔成交` : '请先在左侧选择一份回测存档' }}
      </span>
      <div class="hdr-actions">
        <el-select v-model="tradesFilter.side" size="small" style="width: 95px" @change="$emit('load-page', 1)">
          <el-option label="全部方向" value="ALL" />
          <el-option label="BUY" value="BUY" />
          <el-option label="SELL" value="SELL" />
        </el-select>
        <el-select v-model="tradesFilter.outcome" size="small" style="width: 95px" @change="$emit('load-page', 1)">
          <el-option label="全部盈亏" value="ALL" />
          <el-option label="仅盈利" value="WIN" />
          <el-option label="仅亏损" value="LOSS" />
        </el-select>
        <el-pagination
          v-if="tradesPage.total > 30"
          layout="prev, pager, next"
          :total="tradesPage.total"
          :page-size="30"
          :current-page="tradesPage.page"
          small
          @current-change="$emit('load-page', $event)"
        />
      </div>
    </div>
    <div class="table-fill">
      <el-table :data="tradesPage.items || []" size="small" stripe height="100%" class="mt5-dense-table" empty-text="暂无成交明细">
        <el-table-column label="开仓时间" width="135">
          <template #default="{ row }"><span class="mono">{{ row.openTime || formatBjt(row.openTimeUtcMs) }}</span></template>
        </el-table-column>
        <el-table-column label="平仓时间" width="135">
          <template #default="{ row }"><span class="mono">{{ row.closeTime || formatBjt(row.closeTimeUtcMs) }}</span></template>
        </el-table-column>
        <el-table-column prop="side" label="方向" width="68" />
        <el-table-column label="手数" width="68" align="right">
          <template #default="{ row }"><span class="mono">{{ Number(row.volume || 0).toFixed(2) }}</span></template>
        </el-table-column>
        <el-table-column label="开仓 → 平仓" min-width="145" align="right">
          <template #default="{ row }"><span class="mono">{{ row.openPrice }} → {{ row.closePrice }}</span></template>
        </el-table-column>
        <el-table-column label="净盈亏" width="110" align="right">
          <template #default="{ row }">
            <b class="mono" :class="(Number(row.netProfit ?? row.profit ?? 0)) >= 0 ? 'pos' : 'neg'">
              {{ fmtUsd(row.netProfit ?? row.profit) }}
            </b>
          </template>
        </el-table-column>
        <el-table-column prop="comment" label="备注" min-width="120" show-overflow-tooltip />
      </el-table>
    </div>
  </div>
</template>

<script setup lang="ts">
import { formatBjt } from '@/api/client';
import type { Mt5BacktestTradesPage } from '@/composables/useMt5BacktestArchives';

defineProps<{
  archiveName: string;
  tradesPage: Mt5BacktestTradesPage;
  tradesFilter: { side: string; outcome: string };
  fmtUsd: (v: unknown) => string;
}>();

defineEmits<{
  'load-page': [page: number];
}>();
</script>

<style scoped>
.tester-pane {
  display: flex;
  flex-direction: column;
  height: 100%;
  min-height: 0;
}
.inputs-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 5px 10px;
  background: var(--bg-subtle);
  border-bottom: 1px solid var(--border-hairline);
  flex-shrink: 0;
}
.hdr-actions {
  display: flex;
  align-items: center;
  gap: 6px;
}
.table-fill {
  flex: 1;
  min-height: 0;
  overflow: hidden;
}
.mt5-dense-table :deep(.el-table__cell) {
  padding: 4px 0;
  font-size: 12px;
}
.pos { color: var(--apple-green); }
.neg { color: var(--apple-red); }
.sub-info {
  font-size: 11.5px;
  color: var(--text-secondary);
}
.mono {
  font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
  font-variant-numeric: tabular-nums;
}
</style>
