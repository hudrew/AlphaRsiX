<template>
  <el-card shadow="never" class="period-view">
    <template #header>
      <div class="period-heading">
        <div>
          <strong>{{ mode === 'intraday' ? '分时走势' : '黄金波段研究' }}</strong>
          <div class="period-muted">{{ symbol }} · {{ mode === 'intraday' ? 'UTC 交易日期切片 · 已收盘分钟价' : '仅显示同批已确认的 K 线 · 不参与线上评分' }}</div>
        </div>
        <div v-if="mode === 'long'" class="period-controls">
          <div class="period-toggles" role="group" aria-label="叠加指标">
            <button
              type="button"
              class="period-pill"
              :class="{ on: showEma }"
              :aria-pressed="showEma"
              @click="showEma = !showEma"
            >
              EMA 20/50/200
            </button>
            <button
              type="button"
              class="period-pill"
              :class="{ on: showDonchian }"
              :aria-pressed="showDonchian"
              @click="showDonchian = !showDonchian"
            >
              Donchian 20/55
            </button>
          </div>
          <label>研究周期
            <select v-model="period" aria-label="研究周期">
              <option v-for="item in PERIODS" :key="item" :value="item">{{ item }}</option>
            </select>
          </label>
        </div>
        <button v-if="error" class="period-button" type="button" :disabled="loading" @click="read">重新读取</button>
      </div>
    </template>
    <p v-if="loading" class="period-muted" role="status">
      {{ plotReady ? '正在读取新批次，当前仍显示上次已确认行情。' : '正在读取同批行情…' }}
    </p>
    <p v-else-if="error || emptyText" class="period-muted" role="status">
      {{ error && plotReady ? error + ' 当前仍显示上次已确认行情。' : error || emptyText }}
    </p>
    <div v-if="details" class="period-details" aria-live="polite">{{ details }}</div>
    <p v-if="raw" class="period-muted">当前画面批次 {{ utc(raw.asOfUtcMs) }} UTC；不代表逐笔实时。</p>
    <div v-show="plotReady" ref="canvas" class="period-canvas"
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
import { aggregateConfirmedD1, longPeriodStudies, markObservedStudyBreaks, selectIntradaySession, type ConfirmedPeriodInputBar, type PeriodInputBar } from './chartPeriods';
import { approvedChartClosedDateKeys } from './chartClosureCalendar';
import type { ChartDataZoomEvent } from './chartTypes';
import type { DashboardManifest } from '@/types/alpharsix';

interface ReferenceLevelItem {
  id?: string;
  state?: string;
  price?: number;
  periodEndUtcMs?: number;
}

interface PeriodSnapshotPayload {
  runId?: string;
  symbol?: string;
  timeframe?: string;
  slice?: string;
  bars?: PeriodInputBar[];
  referenceLevels?: {
    sourceId?: string;
    tradingSession?: string;
    levels?: ReferenceLevelItem[];
  };
  verifiedClosureCalendar?: unknown;
  chartCalendar?: unknown;
}

const props = defineProps<{ mode: 'intraday' | 'long'; symbol: string; manifest?: DashboardManifest | null; datasetVersion: number }>();
const PERIODS = ['H1', 'H4', 'D1', 'W1', 'MN1'] as const;
const period = ref<(typeof PERIODS)[number]>('H4');
const showEma = ref(false);
const showDonchian = ref(false);
const theme = useThemeStore();
const canvas = ref<HTMLElement>();
type PeriodSnapshot = {
  scope: string; asOfUtcMs: number; runId: string; slice: string; rows: PeriodInputBar[];
  previousClose?: number; closedDateKeys: ReadonlySet<string>;
};
const raw = ref<PeriodSnapshot>();
const loading = ref(false);
const error = ref('');
let chart: echarts.ECharts | undefined;
let observer: ResizeObserver | undefined;
let resizeRafId: number | null = null;
let request: AbortController | undefined;
let disposed = false;
type ZoomState = { startUtcMs: number; endUtcMs: number; bars: number; toLatest: boolean };
let viewport: { key: string; times: number[] } | undefined;
const zoomByView = new Map<string, ZoomState>();
function rememberZoom(rawEvt: unknown) {
  if (!viewport?.times.length || props.mode !== 'long') return;
  const evt = rawEvt as ChartDataZoomEvent | undefined;
  const view = viewport, batch = evt?.batch?.[0] ?? evt;
  if (!batch) return;
  const last = view.times.length - 1;
  const clamp = (i: number) => Math.max(0, Math.min(last, i));
  const start = clamp(typeof batch.startValue === 'number' && Number.isFinite(batch.startValue) ? Math.floor(batch.startValue)
    : Math.floor((Number(batch.start) / 100) * last));
  const end = clamp(typeof batch.endValue === 'number' && Number.isFinite(batch.endValue) ? Math.ceil(batch.endValue)
    : Math.ceil((Number(batch.end) / 100) * last));
  if (!Number.isInteger(start) || !Number.isInteger(end) || start > end) return;
  zoomByView.set(view.key, { startUtcMs: view.times[start], endUtcMs: view.times[end], bars: end-start+1, toLatest: end >= last });
  if (zoomByView.size > 20) {
    const first = zoomByView.keys().next().value;
    if (first != null) zoomByView.delete(first);
  }
}
function chartRange(key: string, times: number[]) {
  const last = times.length - 1;
  const saved = zoomByView.get(key);
  if (!saved) return { startValue: Math.max(0, last-89), endValue: last };
  if (saved.toLatest) return { startValue: Math.max(0, last-saved.bars+1), endValue: last };
  const start = times.findIndex(t => t >= saved.startUtcMs);
  const beyond = times.findIndex(t => t > saved.endUtcMs);
  const end = beyond < 0 ? last : beyond-1;
  if (start < 0 || end < start) {
    // History may age out of the published slice; move to the nearest edge.
    const at = saved.endUtcMs < times[0] ? 0 : last;
    return { startValue: at === 0 ? 0 : Math.max(0,last-saved.bars+1),
      endValue: at === 0 ? Math.min(last,saved.bars-1) : last };
  }
  return { startValue: start, endValue: end };
}
const source = computed(() => props.mode === 'intraday' ? 'MICRO' : ['W1', 'MN1'].includes(period.value) ? 'D1' : period.value);
const publishedAt = computed(() => {
  const value = props.manifest?.updatedAtUtcMs ?? props.manifest?.createdAtUtcMs;
  return typeof value === 'number' && Number.isFinite(value) && value > 0 && value < 8.64e15 ? value : 0;
});
const dateSlice = computed(() => publishedAt.value ? new Date(publishedAt.value).toISOString().slice(0, 10) : '');
const selected = computed(() => props.manifest?.symbols?.find((symbol) => symbol.symbol === props.symbol));
const utc = (value: number) => new Date(value).toISOString().slice(0, 16).replace('T', ' ');

async function read() {
  request?.abort();
  request = undefined;
  loading.value = false;
  error.value = '';
  const symbol = props.symbol;
  const manifest = props.manifest;
  const tf = source.value;
  const slice = tf === 'MICRO' ? dateSlice.value : 'all';
  const scope = JSON.stringify([props.mode, symbol, tf, slice]);
  const asOfUtcMs = publishedAt.value;
  if (raw.value?.scope !== scope) {
    viewport = undefined;
    chart?.clear();
    raw.value = undefined;
  }
  if (typeof manifest?.runId !== 'string' || !manifest.runId || !/^[A-Z0-9][A-Z0-9._-]{1,23}$/i.test(symbol) || !asOfUtcMs) {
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
  const timeout = window.setTimeout(() => own.abort(), 8_000);
  try {
    const snapshot = await fetchDataJson<PeriodSnapshotPayload>(dashboardAsset(manifest, `${symbol}/${tf}_bars_${slice}.json`), own.signal);
    if (request !== own || disposed) return;
    if (own.signal.aborted || snapshot?.runId !== manifest.runId || snapshot.symbol !== symbol || snapshot.timeframe !== tf ||
        snapshot.slice !== slice || !Array.isArray(snapshot.bars)) throw new Error('scope mismatch');
    if (raw.value && asOfUtcMs < raw.value.asOfUtcMs) throw new Error('older replacement');
    const levels = snapshot.referenceLevels;
    const closedDateKeys = tf === 'D1' ? approvedChartClosedDateKeys(snapshot.verifiedClosureCalendar, {
      symbol, runId: manifest.runId, generation: manifest.generation, sourceId: levels?.sourceId,
      convention: snapshot.chartCalendar, asOfUtcMs,
    }) : new Set<string>();
    const pdc = levels?.tradingSession === 'UTC_00_V2' && Array.isArray(levels.levels)
      ? levels.levels.find((value: ReferenceLevelItem) => value?.id === 'PDC' && value.state === 'AVAILABLE'
        && typeof value.price === 'number' && Number.isFinite(value.price) && value.price > 0
        && typeof value.periodEndUtcMs === 'number' && Number.isSafeInteger(value.periodEndUtcMs)
        && value.periodEndUtcMs <= Date.parse(`${slice}T00:00:00Z`))
      : undefined;
    // A malformed or incomplete replacement must not remove a drawable good snapshot.
    if (tf === 'MICRO') {
      const session = selectIntradaySession(snapshot.bars, scope, asOfUtcMs);
      if (session && session.utcDate !== slice) throw new Error('wrong intraday date');
    }
    if (raw.value && plotReady.value) {
      const nextReady = tf === 'MICRO' ? !!selectIntradaySession(snapshot.bars, scope, asOfUtcMs)?.bars.length
        : period.value === 'W1' || period.value === 'MN1'
          ? aggregateConfirmedD1(snapshot.bars, period.value, asOfUtcMs, closedDateKeys).length > 0
          : validClosed(snapshot.bars, asOfUtcMs).length > 0;
      if (!nextReady) throw new Error('replacement has no valid bars');
    }
    raw.value = { scope, asOfUtcMs, rows: snapshot.bars, runId: manifest.runId, slice,
      previousClose: pdc?.price, closedDateKeys };
  } catch {
    if (request === own) error.value = '未取得匹配品种、周期和发布批次的行情。';
  } finally {
    window.clearTimeout(timeout);
    if (request === own) {
      request = undefined;
      loading.value = false;
    }
  }
}

const intraday = computed(() => props.mode === 'intraday' && raw.value
  ? selectIntradaySession(raw.value.rows, raw.value.scope, raw.value.asOfUtcMs)
  : null);
function validClosed(rows: PeriodInputBar[], asOfUtcMs: number): ConfirmedPeriodInputBar[] {
  let end = 0;
  return rows.filter((bar): bar is ConfirmedPeriodInputBar => {
    if (bar?.closed === false || typeof bar.ct !== 'number'
        || ![bar?.t, bar?.ct, bar?.o, bar?.h, bar?.l, bar?.c].every(Number.isFinite)
        || bar.t < end || bar.ct <= bar.t || bar.ct > asOfUtcMs
        || bar.l <= 0 || bar.l > Math.min(bar.o, bar.c) || bar.h < Math.max(bar.o, bar.c)) return false;
    end = bar.ct;
    return true;
  });
}
const longRows = computed(() => {
  if (props.mode !== 'long' || !raw.value) return [];
  if (period.value === 'W1' || period.value === 'MN1')
    return aggregateConfirmedD1(raw.value.rows, period.value, raw.value.asOfUtcMs, raw.value.closedDateKeys);
  return markObservedStudyBreaks(validClosed(raw.value.rows, raw.value.asOfUtcMs), period.value, raw.value.closedDateKeys);
});
const studies = computed(() =>
  (showEma.value || showDonchian.value) ? longPeriodStudies(longRows.value) : []
);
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
  const breaks = longRows.value.filter(bar => bar.breakBefore).length;
  const gap = breaks ? ` · ${breaks} 处待核对间断，指标分段预热` : '';
  const atrText = study?.atr14Pct != null ? ` · ATR% ${study.atr14Pct.toFixed(2)}` : '';
  return `${longRows.value.length} 根已确认 ${period.value} · 收盘 ${last.c.toFixed(2)}${atrText} · ${utc(last.ct)} UTC${gap}`;
});

async function render() {
  await nextTick();
  if (disposed || !canvas.value || !plotReady.value) return;
  if (!chart) {
    chart = echarts.init(canvas.value, undefined, { renderer: 'canvas' });
    chart.on('datazoom', rememberZoom);
    if (typeof ResizeObserver !== 'undefined') {
      observer = new ResizeObserver(() => {
        if (typeof requestAnimationFrame === 'undefined') {
          chart?.resize();
          return;
        }
        if (resizeRafId !== null) return;
        resizeRafId = requestAnimationFrame(() => {
          resizeRafId = null;
          chart?.resize();
        });
      });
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
    const key = JSON.stringify([raw.value?.scope, period.value]);
    const times = rows.map(b=>b.t);
    const zoom = chartRange(key,times);
    viewport = {key,times};
    const lines = [
      ...(showEma.value ? [
        { name: 'EMA20', data: studies.value.map(r => r.ema20), color: p.accentGold },
        { name: 'EMA50', data: studies.value.map(r => r.ema50), color: p.accentBlue },
        { name: 'EMA200', data: studies.value.map(r => r.ema200), color: p.accentPurple },
      ] : []),
      ...(showDonchian.value ? [
        { name: 'Donchian 20 上沿', data: studies.value.map(r => r.donchian20?.upper ?? null), color: p.accentGray },
        { name: 'Donchian 20 下沿', data: studies.value.map(r => r.donchian20?.lower ?? null), color: p.accentGray },
        { name: 'Donchian 55 上沿', data: studies.value.map(r => r.donchian55?.upper ?? null), color: p.accentTeal },
        { name: 'Donchian 55 下沿', data: studies.value.map(r => r.donchian55?.lower ?? null), color: p.accentTeal },
      ] : []),
    ].filter(line => line.data.some(x => x != null));
    chart.setOption({ ...base, xAxis: { ...axis, type: 'category', data: rows.map(b => utc(b.t)) },
      dataZoom: [{ type: 'inside', ...zoom }, { type: 'slider', ...zoom, height: 14, bottom: 5 }],
      series: [{ name: period.value, type: 'candlestick', data: rows.map(b => [b.o,b.c,b.l,b.h]), large: false,
        itemStyle: { color: p.up, color0: p.down, borderColor: p.up, borderColor0: p.down } },
        ...lines.map(line => ({ type: 'line', name: line.name, data: line.data, showSymbol: false,
          connectNulls: false, lineStyle: { color: line.color, width: 1 } }))] }, true);
  }
}
watch(() => [props.mode, props.symbol, props.manifest?.runId, props.manifest?.generation, props.datasetVersion, source.value], () => { void read(); }, { immediate: true });
watch([raw, () => props.mode, period, showEma, showDonchian, () => theme.chartCanvasDark], () => { void render(); }, { flush:'post' });
onUnmounted(() => {
  disposed = true;
  if (resizeRafId !== null && typeof cancelAnimationFrame !== 'undefined') {
    cancelAnimationFrame(resizeRafId);
    resizeRafId = null;
  }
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
.period-controls { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.period-toggles { display: inline-flex; align-items: center; gap: 6px; }
.period-pill {
  background: var(--bg-subtle);
  border: 1px solid var(--border-hairline);
  color: var(--text-secondary);
  font-size: 11.5px;
  font-weight: 500;
  padding: 4px 9px;
  border-radius: 7px;
  cursor: pointer;
  transition: all 0.14s ease;
}
.period-pill:hover { background: var(--bg-hover); color: var(--text-primary); }
.period-pill.on {
  background: var(--tint-orange, rgba(245, 158, 11, 0.14));
  border-color: var(--tint-orange-border, rgba(245, 158, 11, 0.4));
  color: var(--apple-orange, #b47b00);
  font-weight: 600;
}
.period-heading select, .period-button { margin-left: 6px; color: var(--el-text-color-primary); background: var(--el-bg-color); border: 1px solid var(--el-border-color); border-radius: 6px; padding: 4px 7px; }
.period-muted { color: var(--text-secondary); font-size: 12px; }
.period-details { font-size: 13px; margin: 4px 0; }
.period-canvas { width: 100%; height: clamp(290px, 52vh, 540px); }
</style>
