<template>
  <section class="historical-replay">
    <h1>历史批次回放（只读）</h1>
    <p>批次：{{ runId }}。只读该次归档的 K 线、指标和状态，不影响 LIVE 看板。</p>
    <RouterLink :to="{ name: 'dashboard' }">返回 LIVE 看板</RouterLink>
    <p v-if="loading" role="status">正在加载历史批次…</p>
    <p v-else-if="error" role="alert">{{ error }}</p>
    <template v-else-if="replay">
      <section class="chart" aria-label="历史 K 线与指标">
        <h2>归档 K 线与指标</h2>
        <p v-if="!chartSymbols.length">此归档没有可选的 K 线品种。</p>
        <template v-else>
          <div class="chart-controls">
            <label>品种 <select v-model="chartSymbol" aria-label="历史品种">
              <option v-for="symbol in chartSymbols" :key="symbol">{{ symbol }}</option>
            </select></label>
            <label>周期 <select v-model="chartTf" aria-label="历史周期">
              <option v-for="tf in TFS" :key="tf" :value="tf">{{ tfLabel(tf) }}</option>
            </select></label>
            <label v-if="chartTf === 'MICRO' && chartDays.length">归档日期（UTC）
              <select v-model="pickedDay" aria-label="历史日期">
                <option v-for="day in chartDays" :key="day" :value="day">{{ day }}</option>
              </select>
            </label>
          </div>
          <p v-if="chartTf === 'MICRO' && !chartSlice">此品种没有归档分钟切片。</p>
          <p v-else-if="chartLoading" role="status">正在加载归档 K 线…</p>
          <p v-else-if="chartError" role="alert">{{ chartError }}</p>
          <template v-else-if="chart">
            <div class="chart-controls">
              <button type="button" :disabled="chart.previousBefore == null" @click="older">更早 60 根</button>
              <button type="button" :disabled="pageStack.length === 0" @click="newer">返回较新一页</button>
            </div>
            <HistoricalCandles :bars="chart.bars" />
          </template>
        </template>
      </section>
      <p v-if="!frame">此批次没有可回放的状态快照。</p>
      <template v-else>
        <label>
          快照 {{ frameIndex + 1 }} / {{ replay.frames.length }} · {{ formatUtc(frame.utcMs) }} UTC
          <input v-model.number="frameIndex" type="range" min="0" :max="replay.frames.length - 1" />
        </label>
        <table>
          <thead><tr><th>品种</th><th v-for="tf in TFS" :key="tf">{{ tfLabel(tf) }}</th></tr></thead>
          <tbody>
            <tr v-for="(snapshot, symbol) in frame.symbols" :key="symbol">
              <th>{{ symbol }}<br />{{ formatUtc(snapshot.utcMs) }} UTC</th>
              <td v-for="tf in TFS" :key="tf">{{ stateLabel(snapshot.states[tf]) }}</td>
            </tr>
          </tbody>
        </table>
      </template>
    </template>
  </section>
</template>

<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import { useRoute } from 'vue-router';
import HistoricalCandles from '@/components/chart/HistoricalCandles.vue';
import { ALPHARSIX_CN, DIR_CN, TFS, apiRequest, formatUtc, tfLabel } from '@/api/client';

type State = { alpharsix: string; dir: string };
type Frame = { utcMs: number; symbols: Record<string, { utcMs: number; states: Record<string, State | undefined> }> };
type Replay = { runId: string; frames: Frame[]; chartCatalog?: Record<string, string[]> };
type Chart = { runId: string; symbol: string; timeframe: string; slice: string; previousBefore: number | null;
  bars: { t: number; o: number; h: number; l: number; c: number; ema9?: number; ema21?: number; ema55?: number;
    rsi?: number; macd?: number; macdSig?: number }[] };

const route = useRoute();
const runId = computed(() => String(route.params.runId ?? ''));
const replay = ref<Replay | null>(null);
const error = ref('');
const loading = ref(false);
const frameIndex = ref(0);
const frame = computed(() => replay.value?.frames[frameIndex.value]);
const chart = ref<Chart | null>(null);
const chartError = ref('');
const chartLoading = ref(false);
const chartSymbol = ref('');
const chartTf = ref<string>('M5');
const pickedDay = ref('');
const before = ref<number | null>(null);
const pageStack = ref<(number | null)[]>([]);
const catalog = computed<Record<string, string[]>>(() => replay.value?.runId === runId.value ? replay.value.chartCatalog ?? {} : {});
const chartSymbols = computed(() => Object.keys(catalog.value));
const chartDays = computed(() => catalog.value[chartSymbol.value] ?? []);
const chartSlice = computed(() => chartTf.value === 'MICRO'
  ? chartDays.value.includes(pickedDay.value) ? pickedDay.value : chartDays.value.at(-1) ?? ''
  : 'all');

watch(chartSymbols, symbols => {
  if (!symbols.includes(chartSymbol.value)) chartSymbol.value = symbols.includes('XAUUSD') ? 'XAUUSD' : symbols[0] ?? '';
}, { flush: 'sync' });
watch(chartDays, days => {
  if (!days.includes(pickedDay.value)) pickedDay.value = days.at(-1) ?? '';
}, { flush: 'sync' });
watch([runId, chartSymbol, chartTf, chartSlice], () => {
  before.value = null;
  pageStack.value = [];
}, { flush: 'sync' });

watch([runId, chartSymbol, chartTf, chartSlice, before], async ([id, symbol, tf, slice, boundary], _, onCleanup) => {
  let stale = false;
  onCleanup(() => { stale = true; });
  chart.value = null;
  chartError.value = '';
  chartLoading.value = false;
  if (!symbol || !slice || !chartSymbols.value.includes(symbol)) return;
  chartLoading.value = true;
  const params = new URLSearchParams({ chartSymbol: symbol, chartTf: tf, chartSlice: slice });
  if (boundary != null) params.set('before', String(boundary));
  try {
    const data = await apiRequest<Chart>(`/runs/${encodeURIComponent(id)}/replay?${params}`);
    if (data.runId !== id || data.symbol !== symbol || data.timeframe !== tf || data.slice !== slice
        || !Array.isArray(data.bars)) throw new Error('返回的 K 线与历史批次或所选周期不一致');
    if (!stale) chart.value = data;
  } catch (cause) {
    if (!stale) chartError.value = cause instanceof Error ? cause.message : '无法加载归档 K 线';
  } finally {
    if (!stale) chartLoading.value = false;
  }
});

function older() {
  if (chart.value?.previousBefore == null) return;
  pageStack.value.push(before.value);
  before.value = chart.value.previousBefore;
}
function newer() {
  if (pageStack.value.length) before.value = pageStack.value.pop() ?? null;
}

watch(runId, async (id, _previous, onCleanup) => {
  let stale = false;
  onCleanup(() => { stale = true; });
  replay.value = null;
  error.value = '';
  frameIndex.value = 0;
  loading.value = true;
  try {
    const data = await apiRequest<Replay>(`/runs/${encodeURIComponent(id)}/replay`);
    if (data.runId !== id || !Array.isArray(data.frames)) throw new Error('返回的回放归档批次不一致');
    if (!stale) replay.value = data;
  } catch (cause) {
    if (!stale) error.value = cause instanceof Error ? cause.message : '无法加载该历史批次';
  } finally {
    if (!stale) loading.value = false;
  }
}, { immediate: true });

function stateLabel(state?: State): string {
  if (!state) return '—';
  return `${ALPHARSIX_CN[state.alpharsix] ?? state.alpharsix} · ${DIR_CN[state.dir] ?? state.dir}`;
}
</script>

<style scoped>
.historical-replay { padding: 1rem; overflow-x: auto; }
label { display: block; margin-block: 1rem; }
.chart-controls { display: flex; flex-wrap: wrap; gap: .5rem 1rem; align-items: center; }
.chart-controls label { margin: .25rem 0; }
.chart { margin-block: 1rem; }
input { display: block; width: min(100%, 40rem); }
table { border-collapse: collapse; width: 100%; text-align: left; }
th, td { padding: .75rem; border-bottom: 1px solid var(--el-border-color, #ccd); }
</style>
