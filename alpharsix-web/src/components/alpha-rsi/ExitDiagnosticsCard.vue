<template>
  <div class="exit-diag-grid">
    <!-- MFE/MAE & Filter Value-Add Card -->
    <el-card shadow="never" class="diag-card">
      <template #header>
        <div class="card-hdr">
          <span>出场效率 (MFE / MAE) 与过滤器影子净值</span>
          <el-tag v-if="diagnostics" size="small" type="info" effect="plain">
            {{ diagnostics.computedBy }}
          </el-tag>
        </div>
      </template>

      <div v-if="!diagnostics || diagnostics.sampleCount === 0" class="empty-hint">
        暂无特征快照数据，导入实盘/回测快照后自动计算 MFE/MAE 与影子价值。
      </div>

      <template v-else>
        <div class="mini-kpi-row">
          <div class="mini-kpi">
            <span class="mini-label">
              MFE 捕获率
              <template v-if="diagnostics.mfeMae.mfeCaptureUnit === 'UNAVAILABLE'"> (缺 sl_atr)</template>
            </span>
            <span class="mini-val mono">
              {{
                diagnostics.mfeMae.avgMfeCaptureRatio != null
                  ? `${(diagnostics.mfeMae.avgMfeCaptureRatio * 100).toFixed(1)}%`
                  : '--'
              }}
            </span>
          </div>
          <div class="mini-kpi">
            <span class="mini-label">过滤器净救回 (R)</span>
            <span
              class="mini-val mono"
              :class="diagnostics.filterValueAdd.netValueAddR >= 0 ? 'pos' : 'neg'"
            >
              {{ formatSigned(diagnostics.filterValueAdd.netValueAddR, 2) }}R
            </span>
          </div>
          <div class="mini-kpi">
            <span class="mini-label">避坑 / 踏空 (影子)</span>
            <span class="mini-val mono">
              {{ diagnostics.filterValueAdd.avoidedLossCount }} / {{ diagnostics.filterValueAdd.missedWinCount }}
            </span>
          </div>
        </div>

        <div v-if="(diagnostics.scatterPoints?.length ?? 0) > 0" class="scatter-wrap">
          <div class="section-sub">MAE vs MFE 散点分布（虚线为盈利单 P90 MAE 下限）</div>
          <div ref="scatterRef" class="scatter-chart" />
        </div>

        <el-table :data="mfeMaeRows" size="small" stripe class="compact-table">
          <el-table-column prop="label" label="指标 (ATR倍数)" min-width="120" />
          <el-table-column prop="count" label="n" width="56" align="right" />
          <el-table-column prop="p25" label="P25" width="66" align="right" />
          <el-table-column prop="p50" label="P50" width="66" align="right" />
          <el-table-column prop="p75" label="P75" width="66" align="right" />
          <el-table-column prop="p90" label="P90" width="66" align="right" />
        </el-table>

        <div class="section-sub">高影响宏观事件窗口盈亏分布</div>
        <el-table :data="diagnostics.eventWindows" size="small" stripe class="compact-table">
          <el-table-column prop="label" label="事件窗口" min-width="140" />
          <el-table-column label="样本" width="76" align="right">
            <template #default="{ row }">
              <span class="mono">{{ row.count }}</span>
              <el-tag
                v-if="row.lowSample && row.count > 0"
                size="small"
                type="warning"
                effect="plain"
                style="margin-left: 4px"
              >
                低
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column label="期望 (R)" width="84" align="right">
            <template #default="{ row }">
              <span class="mono" :class="row.expectancyR >= 0 ? 'pos' : 'neg'">
                {{ formatSigned(row.expectancyR, 3) }}R
              </span>
            </template>
          </el-table-column>
          <el-table-column label="PF" width="66" align="right">
            <template #default="{ row }">{{ row.profitFactor.toFixed(2) }}</template>
          </el-table-column>
          <el-table-column label="胜率" width="70" align="right">
            <template #default="{ row }">{{ (row.winRate * 100).toFixed(1) }}%</template>
          </el-table-column>
        </el-table>
      </template>
    </el-card>

    <!-- Live vs Backtest Reconcile Card -->
    <el-card shadow="never" class="diag-card">
      <template #header>
        <div class="card-hdr">
          <span>实盘 vs 回测逐单对齐 (Reconcile ±{{ reconcile?.toleranceSec ?? 5 }}s)</span>
          <el-tag v-if="reconcile" size="small" type="info" effect="plain">
            {{ reconcile.computedBy }}
          </el-tag>
        </div>
      </template>

      <div v-if="!reconcile || (reconcile.liveCount === 0 && reconcile.backtestCount === 0)" class="empty-hint">
        需要同时包含 LIVE 与 BACKTEST 成交快照才能执行逐单对齐。
      </div>

      <template v-else>
        <div class="mini-kpi-row">
          <div class="mini-kpi">
            <span class="mini-label">信号对齐率</span>
            <span class="mini-val mono">{{ (reconcile.signalAlignmentRate * 100).toFixed(1) }}%</span>
          </div>
          <div class="mini-kpi">
            <span class="mini-label">匹配 / 幽灵 / 漏单</span>
            <span class="mini-val mono">
              {{ reconcile.matchedCount }} / {{ reconcile.liveOnlyCount }} / {{ reconcile.backtestOnlyCount }}
            </span>
          </div>
          <div class="mini-kpi">
            <span class="mini-label">滑点差 (P50 / P95)</span>
            <span class="mini-val mono">
              {{
                reconcile.p50SlippageDeltaPips != null
                  ? `${formatSigned(reconcile.p50SlippageDeltaPips, 2)} / ${formatSigned(reconcile.p95SlippageDeltaPips, 2)}p`
                  : '--'
              }}
            </span>
          </div>
        </div>

        <el-table :data="reconcile.matchedPairs.slice(0, 12)" size="small" stripe class="compact-table">
          <el-table-column prop="direction" label="方向" width="60" />
          <el-table-column prop="liveSignalUid" label="实盘单" min-width="95" show-overflow-tooltip />
          <el-table-column prop="backtestSignalUid" label="回测单" min-width="95" show-overflow-tooltip />
          <el-table-column label="时差" width="68" align="right">
            <template #default="{ row }">
              <span class="mono">{{ row.timeDeltaMs }}ms</span>
            </template>
          </el-table-column>
          <el-table-column label="滑点差" width="76" align="right">
            <template #default="{ row }">
              <span class="mono">
                {{ row.slippageDeltaPips != null ? `${formatSigned(row.slippageDeltaPips, 2)}p` : '--' }}
              </span>
            </template>
          </el-table-column>
          <el-table-column label="盈亏差($)" width="82" align="right">
            <template #default="{ row }">
              <span class="mono" :class="(row.pnlDeltaUsd ?? 0) >= 0 ? 'pos' : 'neg'">
                {{ row.pnlDeltaUsd != null ? formatSigned(row.pnlDeltaUsd, 2) : '--' }}
              </span>
            </template>
          </el-table-column>
        </el-table>

        <div v-if="reconcile.unmatchedLiveUids.length || reconcile.unmatchedBacktestUids.length" class="unmatched-grid">
          <div v-if="reconcile.unmatchedLiveUids.length" class="unmatched-box">
            <div class="section-sub">实盘多单 / 回测未触发 ({{ reconcile.liveOnlyCount }})</div>
            <div class="uid-tags">
              <el-tag
                v-for="uid in reconcile.unmatchedLiveUids.slice(0, 12)"
                :key="uid"
                size="small"
                type="danger"
                effect="plain"
              >
                {{ uid }}
              </el-tag>
            </div>
          </div>
          <div v-if="reconcile.unmatchedBacktestUids.length" class="unmatched-box">
            <div class="section-sub">回测幽灵单 / 实盘漏单 ({{ reconcile.backtestOnlyCount }})</div>
            <div class="uid-tags">
              <el-tag
                v-for="uid in reconcile.unmatchedBacktestUids.slice(0, 12)"
                :key="uid"
                size="small"
                type="warning"
                effect="plain"
              >
                {{ uid }}
              </el-tag>
            </div>
          </div>
        </div>
      </template>
    </el-card>
  </div>
</template>

<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue';
import echarts from '@/utils/echarts';
import { useThemeStore } from '@/stores/themeStore';
import { getChartPalette } from '@/styles/chartTheme';
import type { ExitDiagnosticsResponse, ReconcileResponse } from '@/types/alphaRsi';

const props = defineProps<{
  diagnostics: ExitDiagnosticsResponse | null;
  reconcile: ReconcileResponse | null;
}>();

const themeStore = useThemeStore();
const scatterRef = ref<HTMLElement | null>(null);
let scatterChart: ReturnType<typeof echarts.init> | null = null;
let resizeObserver: ResizeObserver | null = null;

function formatSigned(v: number | null | undefined, digits: number): string {
  if (v == null || Number.isNaN(v)) return '--';
  return `${v >= 0 ? '+' : ''}${v.toFixed(digits)}`;
}

const mfeMaeRows = computed(() => {
  const m = props.diagnostics?.mfeMae;
  if (!m) return [];
  return [
    { label: '全部 MFE', ...m.allMfeAtr },
    { label: '全部 MAE', ...m.allMaeAtr },
    { label: '盈利单 MFE', ...m.winMfeAtr },
    { label: '盈利单 MAE', ...m.winMaeAtr },
    { label: '亏损单 MFE', ...m.lossMfeAtr },
    { label: '亏损单 MAE', ...m.lossMaeAtr }
  ];
});

function renderScatter(): void {
  const pts = props.diagnostics?.scatterPoints ?? [];
  if (!scatterRef.value || pts.length === 0) {
    if (scatterChart) {
      scatterChart.dispose();
      scatterChart = null;
    }
    return;
  }
  if (scatterChart && scatterChart.getDom() !== scatterRef.value) {
    scatterChart.dispose();
    scatterChart = null;
  }
  if (!scatterChart) {
    scatterChart = echarts.init(scatterRef.value);
  }
  const palette = getChartPalette(themeStore.isDark);
  const winPts = pts.filter((p) => p.isWin).map((p) => [p.maeAtr, p.mfeAtr, p.rMultiple, p.signalUid]);
  const lossPts = pts.filter((p) => !p.isWin).map((p) => [p.maeAtr, p.mfeAtr, p.rMultiple, p.signalUid]);
  const winP90Mae = props.diagnostics?.mfeMae.winMaeAtr.p90 ?? 0;

  scatterChart.setOption({
    animation: false,
    grid: { top: 28, right: 16, bottom: 32, left: 42 },
    legend: { top: 2, right: 8, itemWidth: 10, itemHeight: 10, textStyle: { fontSize: 11, color: palette.axisLabel } },
    tooltip: {
      trigger: 'item',
      backgroundColor: palette.tooltipBg,
      borderColor: palette.tooltipBorder,
      textStyle: { color: palette.tooltipText },
      formatter: (params: { data: [number, number, number, string]; seriesName: string }) => {
        const [mae, mfe, r, uid] = params.data;
        return `${params.seriesName} (${uid})<br/>MAE: ${mae.toFixed(2)} ATR<br/>MFE: ${mfe.toFixed(2)} ATR<br/>实现 R: ${r >= 0 ? '+' : ''}${r.toFixed(2)}R`;
      }
    },
    xAxis: {
      type: 'value',
      name: 'MAE (ATR)',
      nameLocation: 'middle',
      nameGap: 20,
      nameTextStyle: { color: palette.axisLabel },
      axisLabel: { color: palette.axisLabel },
      splitLine: { lineStyle: { color: palette.splitLine } }
    },
    yAxis: {
      type: 'value',
      name: 'MFE (ATR)',
      nameTextStyle: { color: palette.axisLabel },
      axisLabel: { color: palette.axisLabel },
      splitLine: { lineStyle: { color: palette.splitLine } }
    },
    series: [
      {
        name: '盈利单',
        type: 'scatter',
        symbolSize: 7,
        itemStyle: { color: palette.up, opacity: 0.85 },
        data: winPts,
        markLine: winP90Mae > 0
          ? {
              silent: true,
              symbol: 'none',
              lineStyle: { type: 'dashed', color: palette.accentOrange, width: 1.5 },
              label: { formatter: `P90 MAE: ${winP90Mae.toFixed(2)}`, fontSize: 10, color: palette.axisLabel },
              data: [{ xAxis: winP90Mae }]
            }
          : undefined
      },
      {
        name: '亏损单',
        type: 'scatter',
        symbolSize: 7,
        itemStyle: { color: palette.down, opacity: 0.8 },
        data: lossPts
      }
    ]
  });

  if (typeof ResizeObserver !== 'undefined') {
    if (!resizeObserver) resizeObserver = new ResizeObserver(() => handleResize());
    else resizeObserver.disconnect();
    resizeObserver.observe(scatterRef.value);
  }
}

function handleResize(): void {
  scatterChart?.resize();
}

watch(
  [() => props.diagnostics, () => themeStore.isDark],
  () => {
    void nextTick(() => renderScatter());
  },
  { deep: true }
);

onMounted(() => {
  void nextTick(() => renderScatter());
  window.addEventListener('resize', handleResize);
});

onBeforeUnmount(() => {
  window.removeEventListener('resize', handleResize);
  resizeObserver?.disconnect();
  resizeObserver = null;
  scatterChart?.dispose();
  scatterChart = null;
});
</script>

<style scoped>
.exit-diag-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(420px, 1fr));
  gap: 12px;
}
.card-hdr {
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-weight: 600;
  font-size: 13px;
}
.mini-kpi-row {
  display: grid;
  grid-template-columns: repeat(3, 1fr);
  gap: 8px;
  margin-bottom: 12px;
}
.mini-kpi {
  padding: 8px 10px;
  border-radius: 6px;
  background: var(--el-fill-color-lighter);
  display: flex;
  flex-direction: column;
  gap: 2px;
}
.mini-label {
  font-size: 11px;
  color: var(--el-text-color-secondary);
}
.mini-val {
  font-size: 14px;
  font-weight: 600;
}
.scatter-wrap {
  margin-bottom: 10px;
}
.scatter-chart {
  width: 100%;
  height: 200px;
}
.section-sub {
  font-size: 12px;
  font-weight: 600;
  color: var(--el-text-color-secondary);
  margin: 10px 0 6px;
}
.compact-table {
  width: 100%;
}
.empty-hint {
  font-size: 12px;
  color: var(--el-text-color-secondary);
  padding: 12px 0;
}
.mono {
  font-variant-numeric: tabular-nums;
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
}
.pos {
  color: var(--el-color-success);
}
.neg {
  color: var(--el-color-danger);
}
.unmatched-grid {
  margin-top: 10px;
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(180px, 1fr));
  gap: 8px;
}
.uid-tags {
  display: flex;
  flex-wrap: wrap;
  gap: 4px;
}
</style>
