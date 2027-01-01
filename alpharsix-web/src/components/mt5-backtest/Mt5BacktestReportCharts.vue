<template>
  <div class="bt-charts-grid">
    <el-card shadow="never" class="chart-card span-2">
      <template #header>
        <div class="card-hdr">
          <span class="card-hdr-title">资金余额 / 净值与水下回撤曲线</span>
          <span class="mono muted" v-if="equityCurve.length > 0">
            采样点: {{ equityCurve.length }} · 初始资金: ${{ initialDeposit.toFixed(0) }}
          </span>
        </div>
      </template>
      <div ref="equityChartEl" class="echart-box" style="height: 300px" />
    </el-card>

    <el-card shadow="never" class="chart-card">
      <template #header>
        <div class="card-hdr">
          <span class="card-hdr-title">分时段 / 星期 / 月度盈亏分布</span>
          <el-radio-group v-model="distMode" size="small">
            <el-radio-button value="session">盘口时段</el-radio-button>
            <el-radio-button value="weekday">星期</el-radio-button>
            <el-radio-button value="month">月度</el-radio-button>
          </el-radio-group>
        </div>
      </template>
      <div ref="distChartEl" class="echart-box" style="height: 250px" />
    </el-card>

    <el-card shadow="never" class="chart-card" v-if="optimizationPasses.length > 0">
      <template #header>
        <div class="card-hdr">
          <span class="card-hdr-title">参数优化 Pass 分布（净值回撤 % vs 盈利）</span>
          <span class="mono muted">共 {{ optimizationPasses.length }} 组</span>
        </div>
      </template>
      <div ref="optChartEl" class="echart-box" style="height: 250px" />
    </el-card>
  </div>
</template>

<script setup lang="ts">
import { ref, watch, onMounted, onUnmounted, nextTick } from 'vue';
import * as echarts from '@/utils/echarts';
import { useThemeStore } from '@/stores/themeStore';
import { DARK_CHART_PALETTE, LIGHT_CHART_PALETTE } from '@/styles/chartTheme';

interface EquityPoint {
  utcMs?: number;
  tradeIndex?: number;
  balance?: number;
  drawdownPct?: number;
}

interface DistBucketRow {
  label: string;
  netProfit?: number;
  trades?: number;
  winRatePct?: number;
  profitFactor?: number;
}

interface BacktestDiagnosticsData {
  bySession?: DistBucketRow[];
  byWeekday?: DistBucketRow[];
  byMonth?: DistBucketRow[];
  [key: string]: unknown;
}

interface OptPassItem {
  pass: number | string;
  equityDdPct?: number;
  profit?: number;
  profitFactor?: number;
  sharpeRatio?: number;
  params?: Record<string, string | number | boolean>;
}

const props = defineProps<{
  initialDeposit: number;
  equityCurve: EquityPoint[];
  diagnostics: BacktestDiagnosticsData;
  optimizationPasses: OptPassItem[];
}>();

const themeStore = useThemeStore();
const distMode = ref<'session' | 'weekday' | 'month'>('session');

const equityChartEl = ref<HTMLElement | null>(null);
const distChartEl = ref<HTMLElement | null>(null);
const optChartEl = ref<HTMLElement | null>(null);

let equityChart: echarts.ECharts | null = null;
let distChart: echarts.ECharts | null = null;
let optChart: echarts.ECharts | null = null;
let resizeObserver: ResizeObserver | null = null;
let resizeRafId: number | null = null;

function palette() {
  return themeStore.theme === 'light' ? LIGHT_CHART_PALETTE : DARK_CHART_PALETTE;
}

function renderEquity() {
  if (!equityChartEl.value) return;
  if (!equityChart) equityChart = echarts.init(equityChartEl.value);
  const p = palette();
  const pts = props.equityCurve || [];
  const xData = pts.map((pt, idx) =>
    pt.utcMs ? new Date(pt.utcMs).toISOString().slice(0, 10) : `#${pt.tradeIndex ?? idx}`
  );
  const balData = pts.map((pt) => Number(pt.balance ?? props.initialDeposit));
  const ddData = pts.map((pt) => -Math.abs(Number(pt.drawdownPct ?? 0)));

  equityChart.setOption({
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
    grid: [
      { left: 58, right: 20, top: 32, height: '54%' },
      { left: 58, right: 20, top: '72%', height: '20%' },
    ],
    xAxis: [
      { type: 'category', data: xData, gridIndex: 0, axisLabel: { show: false }, axisLine: { lineStyle: { color: p.axisLine } } },
      { type: 'category', data: xData, gridIndex: 1, axisLabel: { color: p.axisLabel, fontSize: 10 }, axisLine: { lineStyle: { color: p.axisLine } } },
    ],
    yAxis: [
      {
        type: 'value',
        gridIndex: 0,
        scale: true,
        axisLabel: { color: p.axisLabel, fontSize: 10, formatter: '${value}' },
        splitLine: { lineStyle: { color: p.splitLine } },
      },
      {
        type: 'value',
        gridIndex: 1,
        max: 0,
        axisLabel: { color: p.axisLabel, fontSize: 10, formatter: '{value}%' },
        splitLine: { lineStyle: { color: p.splitLine } },
      },
    ],
    series: [
      {
        name: '余额/净值',
        type: 'line',
        xAxisIndex: 0,
        yAxisIndex: 0,
        data: balData,
        showSymbol: false,
        smooth: true,
        lineStyle: { width: 2, color: p.accentBlue },
        areaStyle: {
          color: new echarts.graphic.LinearGradient(0, 0, 0, 1, [
            { offset: 0, color: 'rgba(10, 132, 255, 0.25)' },
            { offset: 1, color: 'rgba(10, 132, 255, 0.01)' },
          ]),
        },
      },
      {
        name: '水下回撤 %',
        type: 'line',
        xAxisIndex: 1,
        yAxisIndex: 1,
        data: ddData,
        showSymbol: false,
        lineStyle: { width: 1.4, color: p.down },
        areaStyle: { color: 'rgba(255, 69, 58, 0.22)' },
      },
    ],
  }, true);
}

function renderDist() {
  if (!distChartEl.value) return;
  if (!distChart) distChart = echarts.init(distChartEl.value);
  const p = palette();
  const rows: DistBucketRow[] =
    distMode.value === 'session'
      ? props.diagnostics?.bySession || []
      : distMode.value === 'weekday'
      ? props.diagnostics?.byWeekday || []
      : props.diagnostics?.byMonth || [];

  distChart.setOption({
    backgroundColor: 'transparent',
    tooltip: {
      trigger: 'axis',
      backgroundColor: p.tooltipBg,
      borderColor: p.tooltipBorder,
      textStyle: { color: p.tooltipText, fontSize: 12 },
      formatter: (rawItems: unknown) => {
        const items = Array.isArray(rawItems) ? rawItems as Array<{ dataIndex?: number }> : [];
        const it = items[0];
        if (!it || typeof it.dataIndex !== 'number') return '';
        const row = rows[it.dataIndex];
        if (!row) return '';
        return `<b>${row.label}</b><br/>净盈亏: $${Number(row.netProfit).toFixed(2)}<br/>交易数: ${row.trades} · 胜率: ${row.winRatePct}% · PF: ${row.profitFactor}`;
      },
    },
    grid: { left: 54, right: 16, top: 18, bottom: 32 },
    xAxis: {
      type: 'category',
      data: rows.map((r) => r.label),
      axisLabel: { color: p.axisLabel, fontSize: 10 },
      axisLine: { lineStyle: { color: p.axisLine } },
    },
    yAxis: {
      type: 'value',
      axisLabel: { color: p.axisLabel, fontSize: 10, formatter: '${value}' },
      splitLine: { lineStyle: { color: p.splitLine } },
    },
    series: [
      {
        type: 'bar',
        barMaxWidth: 34,
        data: rows.map((r) => ({
          value: Number(r.netProfit || 0),
          itemStyle: {
            color: Number(r.netProfit || 0) >= 0 ? p.up : p.down,
            borderRadius: [4, 4, 0, 0],
          },
        })),
      },
    ],
  }, true);
}

function renderOpt() {
  if (!optChartEl.value || !props.optimizationPasses?.length) return;
  if (!optChart) optChart = echarts.init(optChartEl.value);
  const p = palette();
  const data = props.optimizationPasses.map((pass) => ({
    value: [Number(pass.equityDdPct || 0), Number(pass.profit || 0), Number(pass.profitFactor || 0), pass.pass],
    passObj: pass,
  }));

  optChart.setOption({
    backgroundColor: 'transparent',
    tooltip: {
      trigger: 'item',
      backgroundColor: p.tooltipBg,
      borderColor: p.tooltipBorder,
      textStyle: { color: p.tooltipText, fontSize: 12 },
      formatter: (rawIt: unknown) => {
        const it = rawIt as { data?: { passObj?: OptPassItem } };
        const o = it?.data?.passObj;
        if (!o) return '';
        const pStr = Object.entries(o.params || {}).map(([k, v]) => `${k}=${v}`).join(', ');
        return `<b>Pass #${o.pass}</b><br/>盈利: $${o.profit} · PF: ${o.profitFactor}<br/>回撤: ${o.equityDdPct}% · 夏普: ${o.sharpeRatio}<br/><span style="opacity:.8">${pStr}</span>`;
      },
    },
    grid: { left: 56, right: 18, top: 18, bottom: 34 },
    xAxis: {
      type: 'value',
      name: '净值回撤 %',
      nameTextStyle: { color: p.axisLabel, fontSize: 10 },
      axisLabel: { color: p.axisLabel, fontSize: 10 },
      splitLine: { lineStyle: { color: p.splitLine } },
    },
    yAxis: {
      type: 'value',
      name: '净利润 ($)',
      nameTextStyle: { color: p.axisLabel, fontSize: 10 },
      axisLabel: { color: p.axisLabel, fontSize: 10 },
      splitLine: { lineStyle: { color: p.splitLine } },
    },
    series: [
      {
        type: 'scatter',
        symbolSize: (val: number[]) => Math.max(8, Math.min(20, (val[2] || 1) * 7)),
        data,
        itemStyle: {
          color: (rawIt: unknown) => {
            const it = rawIt as { data?: { value?: number[] } };
            return (it?.data?.value?.[1] ?? 0) >= 0 ? p.accentBlue : p.down;
          },
          opacity: 0.85,
        },
      },
    ],
  }, true);
}

function renderAll() {
  nextTick(() => {
    renderEquity();
    renderDist();
    renderOpt();
  });
}

function scheduleResize() {
  if (resizeRafId !== null) return;
  resizeRafId = window.requestAnimationFrame(() => {
    resizeRafId = null;
    equityChart?.resize();
    distChart?.resize();
    optChart?.resize();
  });
}

function observeCharts() {
  if (typeof ResizeObserver === 'undefined') return;
  resizeObserver?.disconnect();
  resizeObserver = new ResizeObserver(scheduleResize);
  if (equityChartEl.value) resizeObserver.observe(equityChartEl.value);
  if (distChartEl.value) resizeObserver.observe(distChartEl.value);
  if (optChartEl.value) resizeObserver.observe(optChartEl.value);
}

watch(
  () => [
    props.equityCurve,
    props.equityCurve?.length,
    props.diagnostics,
    props.optimizationPasses,
    props.optimizationPasses?.length,
    distMode.value,
    themeStore.theme,
  ],
  () => {
    renderAll();
    nextTick(observeCharts);
  }
);

onMounted(() => {
  renderAll();
  nextTick(observeCharts);
  window.addEventListener('resize', scheduleResize);
});

onUnmounted(() => {
  window.removeEventListener('resize', scheduleResize);
  if (resizeRafId !== null) {
    window.cancelAnimationFrame(resizeRafId);
    resizeRafId = null;
  }
  resizeObserver?.disconnect();
  resizeObserver = null;
  equityChart?.dispose();
  distChart?.dispose();
  optChart?.dispose();
});
</script>

<style scoped>
.bt-charts-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 12px;
}
.span-2 {
  grid-column: span 2;
}
.card-hdr {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}
.card-hdr-title {
  font-weight: 600;
  font-size: 13px;
}
.muted {
  color: var(--text-tertiary);
  font-size: 12px;
}
.echart-box {
  width: 100%;
}
@media (max-width: 1024px) {
  .bt-charts-grid {
    grid-template-columns: 1fr;
  }
  .span-2 {
    grid-column: span 1;
  }
}
</style>
