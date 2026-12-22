<template>
  <div class="rsi-charts-grid">
    <el-card shadow="never" class="rsi-chart-card">
      <template #header>
        <div class="card-hdr">
          <span>2D 因子交叉归因热力图（灰格 = 低样本 n &lt; {{ heatmap?.lowSampleThreshold ?? 15 }}）</span>
          <el-tag size="small" type="info" effect="plain">
            {{ heatmap?.xFactor || '--' }} × {{ heatmap?.yFactor || '--' }}
          </el-tag>
        </div>
      </template>
      <div v-if="!heatmap || heatmap.cells.length === 0" class="chart-empty">
        暂无热力图数据，请先导入特征快照或加载合成测试夹具。
      </div>
      <div v-else ref="heatmapRef" class="echarts-box" />
    </el-card>

    <el-card shadow="never" class="rsi-chart-card">
      <template #header>
        <div class="card-hdr">
          <span>单因子分桶期望与样本量</span>
          <el-tag size="small" type="info" effect="plain">
            {{ heatmap?.xFactor || '--' }}
          </el-tag>
        </div>
      </template>
      <div v-if="!heatmap || heatmap.xSeries.length === 0" class="chart-empty">
        暂无分桶数据。
      </div>
      <div v-else ref="barRef" class="echarts-box" />
    </el-card>
  </div>
</template>

<script setup lang="ts">
import { nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue';
import echarts from '@/utils/echarts';
import type { HeatmapResponse } from '@/types/alphaRsi';
import { buildHeatmapSeriesData, formatHeatmapCellLabel } from './heatmapUtils';

const props = defineProps<{
  heatmap: HeatmapResponse | null;
}>();

const heatmapRef = ref<HTMLElement | null>(null);
const barRef = ref<HTMLElement | null>(null);
let hmChart: echarts.ECharts | null = null;
let barChart: echarts.ECharts | null = null;
let resizeObserver: ResizeObserver | null = null;

function resolveChartTheme(): { textColor: string; splitColor: string } {
  if (typeof window === 'undefined') {
    return { textColor: '#94a3b8', splitColor: 'rgba(148,163,184,0.22)' };
  }
  const styles = getComputedStyle(document.documentElement);
  return {
    textColor: styles.getPropertyValue('--el-text-color-secondary').trim() || '#94a3b8',
    splitColor: styles.getPropertyValue('--el-border-color-lighter').trim() || 'rgba(148,163,184,0.22)'
  };
}

function observeChartElements(): void {
  if (typeof ResizeObserver === 'undefined') return;
  if (!resizeObserver) {
    resizeObserver = new ResizeObserver(() => handleResize());
  } else {
    resizeObserver.disconnect();
  }
  if (heatmapRef.value) resizeObserver.observe(heatmapRef.value);
  if (barRef.value) resizeObserver.observe(barRef.value);
}

function renderCharts(): void {
  const hm = props.heatmap;
  if (!hm || hm.cells.length === 0) {
    if (hmChart) {
      hmChart.dispose();
      hmChart = null;
    }
    if (barChart) {
      barChart.dispose();
      barChart = null;
    }
    return;
  }

  const theme = resolveChartTheme();

  if (heatmapRef.value) {
    if (hmChart && hmChart.getDom() !== heatmapRef.value) {
      hmChart.dispose();
      hmChart = null;
    }
    if (!hmChart) hmChart = echarts.init(heatmapRef.value);
    const data = buildHeatmapSeriesData(hm);
    const validVals = hm.cells.filter((c) => !c.lowSample && c.count > 0).map((c) => c.metricValue);
    const maxAbs = validVals.length > 0 ? Math.max(0.2, ...validVals.map((v) => Math.abs(v))) : 1;

    hmChart.setOption({
      tooltip: {
        position: 'top',
        formatter: (params: any) => {
          const c = params?.data?.cell;
          if (!c) return '';
          const warn = c.lowSample
            ? `<div style="color:#f59e0b;margin-top:4px;">⚠ 样本不足 (n=${c.count} &lt; ${hm.lowSampleThreshold})，不具统计意义</div>`
            : '';
          return [
            `<b>${c.xLabel} × ${c.yLabel}</b>`,
            `样本笔数: <b>n=${c.count}</b>`,
            `期望 (R): <b>${c.expectancyR >= 0 ? '+' : ''}${c.expectancyR.toFixed(3)}R</b>`,
            `期望 (USD): <b>$${c.expectancyUsd.toFixed(2)}</b>`,
            `Profit Factor: <b>${c.profitFactor.toFixed(2)}</b> · 胜率: <b>${(c.winRate * 100).toFixed(1)}%</b>`,
            `中位数 R: ${c.medianR.toFixed(3)} · 95% CI: [${c.ci95LowR.toFixed(2)}, ${c.ci95HighR.toFixed(2)}]`,
            warn
          ].join('<br/>');
        }
      },
      grid: { top: 18, right: 20, bottom: 56, left: 108 },
      xAxis: {
        type: 'category',
        data: hm.xLabels,
        splitArea: { show: true },
        axisLabel: { interval: 0, fontSize: 11, color: theme.textColor }
      },
      yAxis: {
        type: 'category',
        data: hm.yLabels,
        splitArea: { show: true },
        axisLabel: { fontSize: 11, color: theme.textColor }
      },
      visualMap: {
        min: hm.metric === 'win_rate' ? 0 : hm.metric === 'count' ? 0 : -maxAbs,
        max: hm.metric === 'win_rate' ? 100 : maxAbs,
        calculable: true,
        orient: 'horizontal',
        left: 'center',
        bottom: 4,
        textStyle: { color: theme.textColor },
        inRange: {
          color: ['#dc2626', '#f87171', '#f3f4f6', '#34d399', '#059669']
        }
      },
      series: [
        {
          type: 'heatmap',
          data,
          label: {
            show: true,
            fontSize: 11,
            formatter: (p: any) => formatHeatmapCellLabel(p.data.cell, hm.metric)
          },
          emphasis: { itemStyle: { shadowBlur: 8, shadowColor: 'rgba(0,0,0,0.28)' } }
        }
      ]
    });
  }

  if (barRef.value) {
    if (barChart && barChart.getDom() !== barRef.value) {
      barChart.dispose();
      barChart = null;
    }
    if (!barChart) barChart = echarts.init(barRef.value);
    const labels = hm.xSeries.map((s) => s.label);
    const expData = hm.xSeries.map((s) => ({
      value: s.expectancyR,
      itemStyle: {
        color: s.lowSample ? 'rgba(148,163,184,0.45)' : s.expectancyR >= 0 ? '#10b981' : '#ef4444'
      }
    }));
    const countData = hm.xSeries.map((s) => s.count);

    barChart.setOption({
      tooltip: { trigger: 'axis' },
      legend: { data: ['净期望 (R)', '样本笔数 (n)'], bottom: 4, textStyle: { color: theme.textColor } },
      grid: { top: 24, right: 48, bottom: 44, left: 52 },
      xAxis: { type: 'category', data: labels, axisLabel: { interval: 0, fontSize: 11, color: theme.textColor } },
      yAxis: [
        {
          type: 'value',
          name: 'R 倍数',
          nameTextStyle: { color: theme.textColor },
          axisLabel: { color: theme.textColor },
          splitLine: { lineStyle: { color: theme.splitColor } }
        },
        {
          type: 'value',
          name: '样本 n',
          nameTextStyle: { color: theme.textColor },
          axisLabel: { color: theme.textColor },
          splitLine: { show: false }
        }
      ],
      series: [
        { name: '净期望 (R)', type: 'bar', data: expData, barMaxWidth: 34 },
        { name: '样本笔数 (n)', type: 'line', yAxisIndex: 1, data: countData, smooth: true, symbolSize: 6 }
      ]
    });
  }
  observeChartElements();
}

function handleResize(): void {
  hmChart?.resize();
  barChart?.resize();
}

watch(
  () => props.heatmap,
  async () => {
    await nextTick();
    renderCharts();
  },
  { deep: true }
);

onMounted(async () => {
  window.addEventListener('resize', handleResize);
  await nextTick();
  renderCharts();
});

onBeforeUnmount(() => {
  window.removeEventListener('resize', handleResize);
  resizeObserver?.disconnect();
  resizeObserver = null;
  hmChart?.dispose();
  barChart?.dispose();
  hmChart = null;
  barChart = null;
});
</script>

<style scoped>
.rsi-charts-grid {
  display: grid;
  grid-template-columns: minmax(0, 7fr) minmax(0, 5fr);
  gap: 12px;
}
@media (max-width: 1180px) {
  .rsi-charts-grid {
    grid-template-columns: 1fr;
  }
}
.echarts-box {
  width: 100%;
  height: 340px;
}
.chart-empty {
  height: 220px;
  display: flex;
  align-items: center;
  justify-content: center;
  color: var(--text-tertiary);
  font-size: 13px;
}
</style>
