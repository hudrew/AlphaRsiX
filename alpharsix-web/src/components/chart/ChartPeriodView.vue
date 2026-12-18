<template>
  <el-card shadow="never" class="period-view">
    <template #header>
      <div class="period-heading">
        <div>
          <strong>{{ mode === 'intraday' ? '分时走势' : '黄金波段研究' }}</strong>
          <div class="period-muted">{{ symbol }} · {{ mode === 'intraday' ? 'UTC 交易日期切片 · 已收盘分钟价' : '仅显示同批已确认的 K 线 · 不参与线上评分' }}</div>
        </div>
        <label v-if="mode === 'long'">研究周期
          <select v-model="period" aria-label="研究周期">
            <option v-for="item in PERIODS" :key="item" :value="item">{{ item }}</option>
          </select>
        </label>
        <button v-if="error" class="period-button" type="button" :disabled="loading" @click="read">重新读取</button>
      </div>
    </template>
    <p v-if="loading" class="period-muted" role="status">正在读取同批行情…</p>
    <p v-else-if="error || emptyText" class="period-muted" role="status">{{ error || emptyText }}</p>
    <div v-if="!loading && !error && details" class="period-details" aria-live="polite">{{ details }}</div>
    <p v-if="publishedAt" class="period-muted">看板批次 {{ utc(publishedAt) }} UTC；不代表逐笔实时。</p>
    <div v-show="!loading && !error && plotReady" ref="canvas" class="period-canvas"
      role="img" :aria-label="mode === 'intraday' ? '已收盘分钟分时图' : '独立长周期 K 线图'" />
  </el-card>
</template>

<script setup lang="ts">
import { computed, nextTick, onUnmounted, ref, watch } from 'vue';
import { fetchDataJson } from '@/api/client';
import { dashboardAsset } from '@/utils/dashboardPublication';
import { useThemeStore } from '@/stores/themeStore';
import { getChartPalette } from '@/styles/chartTheme';
import * as echarts from '@/utils/echarts';
import { aggregateConfirmedD1, longPeriodStudies, selectIntradaySession } from './chartPeriods';

const props = defineProps<{ mode: 'intraday' | 'long'; symbol: string; manifest?: any; datasetVersion: number }>();
const PERIODS = ['H1', 'H4', 'D1', 'W1', 'MN1'] as const;
const period = ref<(typeof PERIODS)[number]>('H4');
const theme = useThemeStore();
const canvas = ref<HTMLElement>();
const raw = ref<{ rows: any[]; slice: string; previousClose?: number }>();
const loading = ref(false);
const error = ref('');
let chart: echarts.ECharts | undefined;
let observer: ResizeObserver | undefined;
let request: AbortController | undefined;
const source = computed(() => props.mode === 'intraday' ? 'MICRO' : ['W1', 'MN1'].includes(period.value) ? 'D1' : period.value);
const publishedAt = computed(() => {
  const value = props.manifest?.updatedAtUtcMs ?? props.manifest?.createdAtUtcMs;
  return typeof value === 'number' && Number.isFinite(value) && value > 0 && value < 8.64e15 ? value : 0;
});
const dateSlice = computed(() => publishedAt.value ? new Date(publishedAt.value).toISOString().slice(0, 10) : '');
const selected = computed(() => props.manifest?.symbols?.find((symbol: any) => symbol.symbol === props.symbol));
const utc = (value: number) => new Date(value).toISOString().slice(0, 16).replace('T', ' ');

async function read() {
  request?.abort();
  request = undefined;
  raw.value = undefined;
  loading.value = false;
  error.value = '';
  const symbol = props.symbol;
  const manifest = props.manifest;
  const tf = source.value;
  const slice = tf === 'MICRO' ? dateSlice.value : 'all';
  if (!manifest?.runId || !/^[A-Z0-9][A-Z0-9._-]{1,23}$/i.test(symbol) || !publishedAt.value) {
    error.value = '暂无可验证的同批行情。';
    return;
  }
  if (tf === 'MICRO' && (!Array.isArray(selected.value?.microSlices) || !selected.value.microSlices.includes(slice))) {
    error.value = '该批次的 UTC 交易日期暂无分钟数据。';
    return;
  }
  const own = new AbortController();
  request = own;
  loading.value = true;
  try {
    const snapshot = await fetchDataJson(dashboardAsset(manifest, `${symbol}/${tf}_bars_${slice}.json`), own.signal);
    if (request !== own) return;
    if (snapshot.runId !== manifest.runId || snapshot.symbol !== symbol || snapshot.timeframe !== tf ||
        snapshot.slice !== slice || !Array.isArray(snapshot.bars)) throw new Error('scope mismatch');
    const levels = snapshot.referenceLevels;
    const pdc = levels?.tradingSession === 'UTC_00_V2' && Array.isArray(levels.levels)
      ? levels.levels.find((value: any) => value?.id === 'PDC' && value.state === 'AVAILABLE'
        && Number.isFinite(value.price) && value.price > 0
        && Number.isSafeInteger(value.periodEndUtcMs)
        && value.periodEndUtcMs <= Date.parse(`${slice}T00:00:00Z`))
      : undefined;
    raw.value = { rows: snapshot.bars, slice, previousClose: pdc?.price };
  } catch {
    if (request === own) error.value = '未取得匹配品种、周期和发布批次的行情。';
  } finally {
    if (request === own) {
      request = undefined;
      loading.value = false;
    }
  }
}

const intraday = computed(() => props.mode === 'intraday' && raw.value
  ? selectIntradaySession(raw.value.rows, JSON.stringify([props.manifest?.runId, props.symbol, raw.value.slice]), publishedAt.value)
  : null);
function validClosed(rows: any[]) {
  let end = 0;
  return rows.filter(bar => {
    if (bar?.closed === false || ![bar?.t, bar?.ct, bar?.o, bar?.h, bar?.l, bar?.c].every(Number.isFinite)
        || bar.t < end || bar.ct <= bar.t || bar.ct > publishedAt.value
        || bar.l <= 0 || bar.l > Math.min(bar.o, bar.c) || bar.h < Math.max(bar.o, bar.c)) return false;
    end = bar.ct;
    return true;
  });
}
const longRows = computed(() => {
  if (props.mode !== 'long' || !raw.value) return [];
  if (period.value === 'W1' || period.value === 'MN1') return aggregateConfirmedD1(raw.value.rows, period.value, publishedAt.value);
  return validClosed(raw.value.rows);
});
const studies = computed(() => longPeriodStudies(longRows.value));
const plotReady = computed(() => props.mode === 'intraday' ? !!intraday.value?.bars?.length : longRows.value.length > 0);
const emptyText = computed(() => plotReady.value ? '' : props.mode === 'intraday'
  ? '当前 UTC 日期切片没有已确认分钟线。'
  : '没有可验证的完整周期 K 线；不补造缺失交易日。');
const details = computed(() => {
  if (props.mode === 'intraday') {
    const rows = intraday.value?.bars ?? [];
    if (!rows.length) return '';
    const last = rows.at(-1)!;
    const previousClose = raw.value?.previousClose;
    const move = typeof previousClose === 'number' && previousClose > 0
      ? `${((last.c / previousClose - 1) * 100).toFixed(2)}%` : '—';
    return `最新分钟收盘 ${last.c.toFixed(2)} · 相对可核验前收 ${move} · ${rows.length} 根 · ${utc(last.ct)} UTC`;
  }
  const last = longRows.value.at(-1);
  if (!last) return '';
  const study = studies.value.at(-1);
  return `${longRows.value.length} 根已确认 ${period.value} · 收盘 ${last.c.toFixed(2)} · ATR% ${study?.atr14Pct?.toFixed(2) ?? '—'} · ${utc(last.ct)} UTC`;
});

async function render() {
  await nextTick();
  if (!canvas.value || !plotReady.value || loading.value || error.value) return;
  if (!chart) {
    chart = echarts.init(canvas.value, undefined, { renderer: 'canvas' });
    if (typeof ResizeObserver !== 'undefined') {
      observer = new ResizeObserver(() => chart?.resize());
      observer.observe(canvas.value);
    }
  }
  chart.resize();
  const p = getChartPalette(theme.chartCanvasDark);
  const axis = { axisLabel: { color: p.axisLabel }, axisLine: { lineStyle: { color: p.axisLine } } };
  const base = { animation: false, backgroundColor: p.canvasBg, tooltip: { trigger: 'axis' },
    grid: { left: 16, right: 65, top: 15, bottom: 42 },
    yAxis: { ...axis, scale: true, position: 'right', splitLine: { lineStyle: { color: p.splitLine } } } };
  if (props.mode === 'intraday' && intraday.value) {
    const points: [number, number | null][] = [];
    for (const bar of intraday.value.bars) {
      const previous = points.at(-1)?.[0];
      if (previous != null && bar.ct - previous > 60_000) points.push([previous + 60_000, null]);
      points.push([bar.ct, bar.c]);
    }
    chart.setOption({ ...base, useUTC: true, xAxis: { ...axis, type: 'time' },
      series: [{ name: '分钟收盘价', type: 'line', data: points, connectNulls: false, showSymbol: false,
        lineStyle: { color: p.accentBlue, width: 1.6 } }] }, true);
  } else {
    const rows = longRows.value;
    const lines = [
      { name: 'EMA20', data: studies.value.map(r => r.ema20), color: p.accentGold },
      { name: 'EMA50', data: studies.value.map(r => r.ema50), color: p.accentBlue },
      { name: 'EMA200', data: studies.value.map(r => r.ema200), color: p.accentPurple },
      { name: 'Donchian 20 上沿', data: studies.value.map(r => r.donchian20?.upper ?? null), color: p.accentGray },
      { name: 'Donchian 20 下沿', data: studies.value.map(r => r.donchian20?.lower ?? null), color: p.accentGray },
      { name: 'Donchian 55 上沿', data: studies.value.map(r => r.donchian55?.upper ?? null), color: p.accentTeal },
      { name: 'Donchian 55 下沿', data: studies.value.map(r => r.donchian55?.lower ?? null), color: p.accentTeal },
    ].filter(line => line.data.some(x => x != null));
    chart.setOption({ ...base, xAxis: { ...axis, type: 'category', data: rows.map(b => utc(b.t)) },
      dataZoom: [{ type: 'inside', startValue: Math.max(0, rows.length - 90) }, { type: 'slider', height: 14, bottom: 5 }],
      series: [{ name: period.value, type: 'candlestick', data: rows.map(b => [b.o,b.c,b.l,b.h]), large: false,
        itemStyle: { color: p.up, color0: p.down, borderColor: p.up, borderColor0: p.down } },
        ...lines.map(line => ({ type: 'line', name: line.name, data: line.data, showSymbol: false,
          connectNulls: false, lineStyle: { color: line.color, width: 1 } }))] }, true);
  }
}
watch(() => [props.mode, props.symbol, props.manifest?.runId, props.manifest?.generation, props.datasetVersion, source.value], () => { void read(); }, { immediate: true });
watch([raw, () => props.mode, period, loading, () => theme.chartCanvasDark], () => { void render(); }, { flush:'post' });
onUnmounted(() => {
  request?.abort();
  request = undefined;
  observer?.disconnect();
  chart?.dispose();
  chart = undefined;
});
</script>

<style scoped>
.period-view { margin-block: 8px; min-width: 0; }
.period-heading { display: flex; align-items: center; gap: 8px 12px; flex-wrap: wrap; justify-content: space-between; }
.period-heading select, .period-button { margin-left: 6px; color: var(--el-text-color-primary); background: var(--el-bg-color); border: 1px solid var(--el-border-color); border-radius: 6px; padding: 4px 7px; }
.period-muted { color: var(--text-secondary); font-size: 12px; }
.period-details { font-size: 13px; margin: 4px 0; }
.period-canvas { width: 100%; height: clamp(290px, 52vh, 540px); }
</style>
