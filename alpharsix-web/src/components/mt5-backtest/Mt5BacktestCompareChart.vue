<template>
  <div ref="chartEl" style="width: 100%; height: 290px" />
</template>

<script setup lang="ts">
import { ref, watch, onMounted, onUnmounted, nextTick } from 'vue';
import * as echarts from '@/utils/echarts';
import { useThemeStore } from '@/stores/themeStore';
import { DARK_CHART_PALETTE, LIGHT_CHART_PALETTE } from '@/styles/chartTheme';

const props = defineProps<{
  curves: Array<{ archiveId: string; name: string; points: Array<{ progressPct: number; normEquity: number; drawdownPct: number }> }>;
}>();

const themeStore = useThemeStore();
const chartEl = ref<HTMLElement | null>(null);
let chart: echarts.ECharts | null = null;

function render() {
  if (!chartEl.value) return;
  if (!chart) chart = echarts.init(chartEl.value);
  const p = themeStore.resolvedTheme === 'light' ? LIGHT_CHART_PALETTE : DARK_CHART_PALETTE;
  const colors = [p.accentBlue, p.up, p.accentOrange, p.accentPurple];

  const series = (props.curves || []).map((c, idx) => ({
    name: c.name,
    type: 'line',
    smooth: true,
    showSymbol: false,
    lineStyle: { width: 2, color: colors[idx % colors.length] },
    data: (c.points || []).map((pt) => [pt.progressPct, pt.normEquity]),
  }));

  chart.setOption({
    backgroundColor: 'transparent',
    tooltip: {
      trigger: 'axis',
      backgroundColor: p.tooltipBg,
      borderColor: p.tooltipBorder,
      textStyle: { color: p.tooltipText, fontSize: 12 },
    },
    legend: {
      top: 0,
      textStyle: { color: p.axisLabel, fontSize: 11 },
    },
    grid: { left: 54, right: 20, top: 34, bottom: 28 },
    xAxis: {
      type: 'value',
      min: 0,
      max: 100,
      name: '回测进度 %',
      nameTextStyle: { color: p.axisLabel, fontSize: 10 },
      axisLabel: { color: p.axisLabel, fontSize: 10, formatter: '{value}%' },
      splitLine: { lineStyle: { color: p.splitLine } },
    },
    yAxis: {
      type: 'value',
      scale: true,
      axisLabel: { color: p.axisLabel, fontSize: 10, formatter: '{value}' },
      splitLine: { lineStyle: { color: p.splitLine } },
    },
    series,
  }, true);
}

function onResize() {
  chart?.resize();
}

watch(() => [props.curves, themeStore.resolvedTheme], () => nextTick(render), { deep: true });

onMounted(() => {
  nextTick(render);
  window.addEventListener('resize', onResize);
});

onUnmounted(() => {
  window.removeEventListener('resize', onResize);
  chart?.dispose();
});
</script>
