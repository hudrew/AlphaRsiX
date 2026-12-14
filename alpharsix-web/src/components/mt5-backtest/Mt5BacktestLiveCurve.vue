<template>
  <div v-if="total" class="curve-status">
    <span>{{ total.toLocaleString() }} 个采样点 · {{ currency }}</span>
    <span v-if="lastSampleAt">最后收到 {{ new Date(lastSampleAt).toLocaleString() }}</span>
  </div>
  <el-alert v-if="error" :title="error" type="warning" :closable="false" show-icon />
  <el-empty v-if="!total" :description="emptyText" />
  <div v-show="total" ref="chartElement" class="curve-chart" />
</template>

<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue';
import { apiRequest } from '@/api/client';
import * as echarts from '@/utils/echarts';
import { useThemeStore } from '@/stores/themeStore';
import { DARK_CHART_PALETTE, LIGHT_CHART_PALETTE } from '@/styles/chartTheme';

interface Sample {
  simulatedTimeUtcMs: number;
  balance: number;
  equity: number;
}

const props = defineProps<{ jobId: string }>();
const chartElement = ref<HTMLElement>();
const error = ref('');
const total = ref(0);
const lastSampleAt = ref(0);
const currency = ref('');
const enabled = ref(true);
const status = ref('');
const theme = useThemeStore();
const terminalStates = ['COMPLETED', 'FAILED', 'CANCELLED'];
const emptyText = computed(() => !enabled.value || terminalStates.includes(status.value)
  ? '此任务没有实时净值采样'
  : '等待 MT5 采样。请确认 EA 已接入回测曲线组件。');

let chart: echarts.ECharts | undefined;
let observer: ResizeObserver | undefined;
let timer: number | undefined;
let disposed = false;
let cursor = 0;
let samples: Sample[] = [];

function appendSamples(points: Sample[]) {
  samples.push(...points);
  if (samples.length <= 16_000) return;
  const reduced = [samples[0]];
  for (let i = 1; i < samples.length - 1; i += 4) {
    const group = samples.slice(i, Math.min(i + 4, samples.length - 1));
    const low = group.reduce((a, b) => a.equity <= b.equity ? a : b);
    const high = group.reduce((a, b) => a.equity >= b.equity ? a : b);
    if (low === high) reduced.push(low);
    else if (group.indexOf(low) < group.indexOf(high)) reduced.push(low, high);
    else reduced.push(high, low);
  }
  reduced.push(samples[samples.length - 1]);
  samples = reduced;
}

function render() {
  if (!chartElement.value || !samples.length || disposed) return;
  if (!chart) {
    chart = echarts.init(chartElement.value);
    observer = new ResizeObserver(() => chart?.resize());
    observer.observe(chartElement.value);
  }
  const palette = theme.resolvedTheme === 'light' ? LIGHT_CHART_PALETTE : DARK_CHART_PALETTE;
  chart.setOption({
    useUTC: true,
    animation: false,
    tooltip: { trigger: 'axis', backgroundColor: palette.tooltipBg, borderColor: palette.tooltipBorder,
      textStyle: { color: palette.tooltipText } },
    legend: { textStyle: { color: palette.axisLabel } },
    grid: { left: 74, right: 22, top: 36, bottom: 64 },
    xAxis: { type: 'time', name: 'MT5 模拟时间（UTC）', nameLocation: 'middle', nameGap: 35,
      nameTextStyle: { color: palette.axisLabel }, axisLabel: { color: palette.axisLabel } },
    yAxis: { type: 'value', scale: true, axisLabel: { color: palette.axisLabel },
      splitLine: { lineStyle: { color: palette.splitLine } } },
    dataZoom: [{ type: 'inside' }],
    series: [
      { name: '余额', type: 'line', showSymbol: false, color: '#4f8df5',
        data: samples.map(point => [point.simulatedTimeUtcMs, point.balance]) },
      { name: '净值', type: 'line', showSymbol: false, color: '#21a87b',
        data: samples.map(point => [point.simulatedTimeUtcMs, point.equity]) },
    ],
  });
}

async function poll() {
  let delay = 1500;
  let done = false;
  try {
    const result = await apiRequest(`/mt5/backtest/jobs/${encodeURIComponent(props.jobId)}/curve?after=${cursor}`);
    if (disposed) return;
    error.value = '';
    enabled.value = result.enabled;
    status.value = result.status;
    currency.value = result.currency;
    total.value = result.total;
    lastSampleAt.value = result.lastSampleAtUtcMs;
    cursor = result.nextSeq;
    if (result.points.length) {
      appendSamples(result.points);
      await nextTick();
      render();
    }
    if (cursor < total.value) delay = 0;
    else done = !enabled.value || terminalStates.includes(status.value);
  } catch {
    if (disposed) return;
    error.value = '实时数据连接中断，正在重试。已收到的曲线仍可查看。';
    delay = 3000;
  } finally {
    if (!disposed && !done) timer = window.setTimeout(poll, delay);
  }
}

watch(() => theme.resolvedTheme, render);
onMounted(poll);
onUnmounted(() => {
  disposed = true;
  window.clearTimeout(timer);
  observer?.disconnect();
  chart?.dispose();
});
</script>

<style scoped>
.curve-status { display: flex; justify-content: space-between; gap: 12px; margin-bottom: 10px; }
.curve-chart { width: 100%; height: 340px; }
</style>
