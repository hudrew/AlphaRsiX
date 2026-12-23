<template>
  <div class="rsi-charts-grid">
    <el-card shadow="never" class="rsi-chart-card">
      <template #header>
        <div class="card-hdr">
          <span>2D 因子交叉归因热力图（灰格 = 低样本 n &lt; {{ heatmap?.lowSampleThreshold ?? 15 }}）</span>
          <div style="display: flex; gap: 6px; align-items: center">
            <el-tag v-if="heatmap?.valueSource === 'SHADOW'" size="small" type="warning" effect="plain">
              影子反事实归因 (Shadow R)
            </el-tag>
            <el-tag size="small" type="info" effect="plain">
              {{ heatmap?.xFactor || '--' }} × {{ heatmap?.yFactor || '--' }}
            </el-tag>
          </div>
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
import { useThemeStore } from '@/stores/themeStore';
import { getChartPalette } from '@/styles/chartTheme';
import type { HeatmapResponse } from '@/types/alphaRsi';
import {
  buildHeatmapSeriesData,
  extractBucketMetricValue,
  formatHeatmapCellLabel,
  resolveHeatmapVisualScale,
  resolveMetricAxisMeta
} from './heatmapUtils';

const props = defineProps<{
  heatmap: HeatmapResponse | null;
}>();

const themeStore = useThemeStore();
const heatmapRef = ref<HTMLElement | null>(null);
const barRef = ref<HTMLElement | null>(null);
let hmChart: echarts.ECharts | null = null;
let barChart: echarts.ECharts | null = null;
let resizeObserver: ResizeObserver | null = null;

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

  const palette = getChartPalette(themeStore.isDark);
  const scale = resolveHeatmapVisualScale(hm);

  if (heatmapRef.value) {
    if (hmChart && hmChart.getDom() !== heatmapRef.value) {
      hmChart.dispose();
      hmChart = null;
    }
    if (!hmChart) hmChart = echarts.init(heatmapRef.value);
    const data = buildHeatmapSeriesData(hm);

    hmChart.setOption({
      tooltip: {
        position: 'top',
        backgroundColor: palette.tooltipBg,
        borderColor: palette.tooltipBorder,
        textStyle: { color: palette.tooltipText },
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
        axisLabel: { interval: 0, fontSize: 11, color: palette.axisLabel }
      },
      yAxis: {
        type: 'category',
        data: hm.yLabels,
        splitArea: { show: true },
        axisLabel: { fontSize: 11, color: palette.axisLabel }
      },
      visualMap: {
        min: scale.min,
        max: scale.max,
        calculable: true,
        orient: 'horizontal',
        left: 'center',
        bottom: 4,
        textStyle: { color: palette.axisLabel },
        inRange: {
          color: scale.colors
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
    const meta = resolveMetricAxisMeta(hm.metric);
    const labels = hm.xSeries.map((s) => s.label);
    const barData = hm.xSeries.map((s) => {
      const val = extractBucketMetricValue(s, hm.metric);
      const color = s.lowSample
        ? 'rgba(148,163,184,0.45)'
        : hm.metric === 'count'
          ? palette.accentBlue
          : val >= meta.neutral
            ? palette.up
            : palette.down;
      return { value: val, itemStyle: { color } };
    });
    const countData = hm.xSeries.map((s) => s.count);

    barChart.setOption({
      tooltip: {
        trigger: 'axis',
        backgroundColor: palette.tooltipBg,
        borderColor: palette.tooltipBorder,
        textStyle: { color: palette.tooltipText }
      },
      legend: { data: [meta.seriesName, '样本笔数 (n)'], bottom: 4, textStyle: { color: palette.axisLabel } },
      grid: { top: 24, right: 48, bottom: 44, left: 52 },
      xAxis: { type: 'category', data: labels, axisLabel: { interval: 0, fontSize: 11, color: palette.axisLabel } },
      yAxis: [
        {
          type: 'value',
          name: meta.yAxisName,
          nameTextStyle: { color: palette.axisLabel },
          axisLabel: { color: palette.axisLabel },
          splitLine: { lineStyle: { color: palette.splitLine } }
        },
        {
          type: 'value',
          name: '样本 n',
          nameTextStyle: { color: palette.axisLabel },
          axisLabel: { color: palette.axisLabel },
          splitLine: { show: false }
        }
      ],
      series: [
        { name: meta.seriesName, type: 'bar', data: barData, barMaxWidth: 34 },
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
  [() => props.heatmap, () => themeStore.isDark],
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
