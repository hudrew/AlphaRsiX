<template>
  <section class="page-section historical-replay">
    <!-- ENTERPRISE HEADER CARD -->
    <div class="replay-hdr-card">
      <div class="rh-left">
        <div class="rh-title-row">
          <h1 class="rh-title">历史批次回放（只读）</h1>
          <span class="rh-pill mono">批次：{{ runId }}</span>
        </div>
        <p class="rh-sub">仅读取该次归档的 K 线、指标和 8 周期状态快照，不写入也不影响 LIVE 实时看板。</p>
      </div>
      <div class="rh-actions">
        <RouterLink :to="{ name: 'dashboard' }" class="replay-link-btn">返回 LIVE 看板</RouterLink>
      </div>
    </div>

    <div v-if="loading" class="replay-status-card" role="status">正在加载历史批次…</div>
    <div v-else-if="error" class="replay-alert-card" role="alert">{{ error }}</div>

    <template v-else-if="replay">
      <!-- ARCHIVED K-LINE & INDICATORS CARD -->
      <section class="replay-card chart" aria-label="历史 K 线与指标">
        <div class="rc-hdr">
          <h2 class="rc-title">归档 K 线与指标</h2>
          <div v-if="chartSymbols.length" class="chart-controls">
            <label class="ctrl-field">
              <span class="ctrl-lbl">品种</span>
              <select v-model="chartSymbol" aria-label="历史品种" class="ctrl-select mono">
                <option v-for="symbol in chartSymbols" :key="symbol">{{ symbol }}</option>
              </select>
            </label>
            <label class="ctrl-field">
              <span class="ctrl-lbl">周期</span>
              <select v-model="chartTf" aria-label="历史周期" class="ctrl-select mono">
                <option v-for="tf in TFS" :key="tf" :value="tf">{{ tfLabel(tf) }}</option>
              </select>
            </label>
            <label v-if="chartTf === 'MICRO' && chartDays.length" class="ctrl-field">
              <span class="ctrl-lbl">归档日期（UTC）</span>
              <select v-model="pickedDay" aria-label="历史日期" class="ctrl-select mono">
                <option v-for="day in chartDays" :key="day" :value="day">{{ day }}</option>
              </select>
            </label>
          </div>
        </div>

        <p v-if="!chartSymbols.length" class="rc-empty">此归档没有可选的 K 线品种。</p>
        <template v-else>
          <p v-if="chartTf === 'MICRO' && !chartSlice" class="rc-empty">此品种没有归档分钟切片。</p>
          <p v-else-if="chartLoading" class="rc-empty" role="status">正在加载归档 K 线…</p>
          <p v-else-if="chartError" class="replay-alert-inline" role="alert">{{ chartError }}</p>
          <template v-else-if="chart">
            <div class="pager-controls">
              <button type="button" class="ctrl-btn" :disabled="chart.previousBefore == null" @click="older">更早 60 根</button>
              <button type="button" class="ctrl-btn" :disabled="pageStack.length === 0" @click="newer">返回较新一页</button>
              <span class="pager-meta mono">当前展示 {{ chart.bars.length }} 根 K 线</span>
            </div>
            <HistoricalCandles :bars="chart.bars" />
          </template>
        </template>
      </section>

      <!-- SNAPSHOT TIMELINE & 8-TF MATRIX CARD -->
      <section class="replay-card">
        <div class="rc-hdr">
          <h2 class="rc-title">多品种 8 周期归档状态时间轴</h2>
          <span v-if="frame" class="pager-meta mono">
            快照 {{ frameIndex + 1 }} / {{ replay.frames.length }} · {{ formatUtc(frame.utcMs) }} UTC
          </span>
        </div>

        <p v-if="!frame" class="rc-empty">此批次没有可回放的状态快照。</p>
        <template v-else>
          <label class="timeline-slider-wrap">
            <span class="sr-only">
              快照 {{ frameIndex + 1 }} / {{ replay.frames.length }} · {{ formatUtc(frame.utcMs) }} UTC
            </span>
            <input
              v-model.number="frameIndex"
              type="range"
              class="timeline-range"
              min="0"
              :max="replay.frames.length - 1"
            />
          </label>
          <div class="replay-tbl-scroll">
            <table class="replay-tbl">
              <thead>
                <tr>
                  <th>品种 / 快照时间</th>
                  <th v-for="tf in TFS" :key="tf">{{ tfLabel(tf) }}</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="(snapshot, symbol) in frame.symbols" :key="symbol">
                  <th class="sym-th">
                    <div class="sym-code mono">{{ symbol }}</div>
                    <div class="sym-ts mono">{{ formatUtc(snapshot.utcMs) }} UTC</div>
                  </th>
                  <td v-for="tf in TFS" :key="tf">
                    <span
                      v-if="snapshot.states[tf]"
                      class="state-badge"
                      :class="`reg-tag-${snapshot.states[tf]?.alpharsix}`"
                    >
                      {{ stateLabel(snapshot.states[tf]) }}
                    </span>
                    <span v-else class="state-empty">—</span>
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
        </template>
      </section>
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
.replay-hdr-card,
.replay-card {
  background: var(--bg-card);
  border: 1px solid var(--border-hairline);
  border-radius: var(--radius-card, 12px);
  box-shadow: var(--shadow-card);
  padding: 14px 18px;
}
.replay-hdr-card {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}
.rh-title-row { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.rh-title { margin: 0; font-size: 16px; font-weight: 700; color: var(--text-primary); }
.rh-pill {
  font-size: 12px;
  padding: 2px 9px;
  border-radius: 999px;
  background: var(--tint-blue);
  border: 1px solid var(--tint-blue-border);
  color: var(--apple-blue);
}
.rh-sub { margin: 4px 0 0; font-size: 12px; color: var(--text-tertiary); }
.replay-link-btn {
  display: inline-flex;
  align-items: center;
  height: 30px;
  padding: 0 12px;
  border-radius: 8px;
  background: var(--bg-subtle);
  border: 1px solid var(--border-color);
  color: var(--text-primary);
  font-size: 12.5px;
  font-weight: 500;
  text-decoration: none;
  transition: background-color 0.14s ease, border-color 0.14s ease;
}
.replay-link-btn:hover { background: var(--bg-hover); border-color: var(--border-strong); }

.replay-status-card {
  padding: 18px;
  border-radius: var(--radius-card, 12px);
  background: var(--bg-card);
  border: 1px solid var(--border-hairline);
  color: var(--text-secondary);
  font-size: 13px;
}
.replay-alert-card,
.replay-alert-inline {
  padding: 12px 14px;
  border-radius: 10px;
  background: var(--tint-red);
  border: 1px solid var(--tint-red-border);
  color: var(--apple-red);
  font-size: 13px;
}

.rc-hdr {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
  padding-bottom: 12px;
  margin-bottom: 12px;
  border-bottom: 1px solid var(--border-hairline);
}
.rc-title { margin: 0; font-size: 14.5px; font-weight: 600; color: var(--text-primary); }
.rc-empty { margin: 8px 0; font-size: 12.5px; color: var(--text-tertiary); }

.chart-controls,
.pager-controls {
  display: flex;
  flex-wrap: wrap;
  gap: 10px;
  align-items: center;
}
.pager-controls { margin-bottom: 10px; }
.ctrl-field {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 12px;
  color: var(--text-secondary);
}
.ctrl-lbl { font-weight: 500; }
.ctrl-select {
  height: 28px;
  padding: 0 8px;
  border-radius: 7px;
  border: 1px solid var(--border-color);
  background: var(--bg-subtle);
  color: var(--text-primary);
  font-size: 12px;
  outline: none;
}
.ctrl-select:focus { border-color: var(--apple-blue); }
.ctrl-btn {
  height: 28px;
  padding: 0 11px;
  border-radius: 7px;
  border: 1px solid var(--border-color);
  background: var(--bg-subtle);
  color: var(--text-primary);
  font-size: 12px;
  font-weight: 500;
  cursor: pointer;
  transition: background-color 0.14s ease, border-color 0.14s ease;
}
.ctrl-btn:hover:not(:disabled) { background: var(--bg-hover); border-color: var(--border-strong); }
.ctrl-btn:disabled { opacity: 0.45; cursor: not-allowed; }
.pager-meta { font-size: 11.5px; color: var(--text-tertiary); }

.timeline-slider-wrap { display: block; margin-bottom: 12px; }
.timeline-range { width: 100%; accent-color: var(--apple-blue); cursor: pointer; }
.sr-only {
  position: absolute;
  width: 1px;
  height: 1px;
  overflow: hidden;
  clip: rect(0, 0, 0, 0);
  white-space: nowrap;
}

.replay-tbl-scroll { overflow-x: auto; }
.replay-tbl { border-collapse: collapse; width: 100%; font-size: 12px; }
.replay-tbl th,
.replay-tbl td {
  padding: 9px 10px;
  border-bottom: 1px solid var(--border-hairline);
  text-align: left;
  white-space: nowrap;
}
.replay-tbl thead th {
  background: var(--bg-subtle);
  color: var(--text-secondary);
  font-weight: 600;
  font-size: 11.5px;
}
.sym-th { font-weight: 500; }
.sym-code { font-weight: 700; color: var(--text-primary); }
.sym-ts { font-size: 10.5px; color: var(--text-tertiary); margin-top: 2px; }
.state-badge {
  display: inline-block;
  padding: 3px 8px;
  border-radius: 7px;
  font-size: 11.5px;
  font-weight: 600;
}
.state-empty { color: var(--text-tertiary); }
</style>
