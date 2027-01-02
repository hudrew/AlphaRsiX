<template>
  <div class="historic-chart">
    <p v-if="!bars.length">此归档窗口没有 K 线。</p>
    <template v-else>
      <div class="hist-toolbar">
        <button
          type="button"
          class="hist-pill"
          :class="{ on: showEma }"
          :aria-pressed="showEma"
          @click="showEma = !showEma"
        >
          EMA 9 / 21 / 55
        </button>
        <span class="hist-hint">默认 0 指标纯裸 K，按需叠加均线</span>
      </div>
      <div ref="chartScroll" class="chart-scroll">
        <svg viewBox="0 0 820 246" role="img" aria-label="归档蜡烛图，上涨为绿、下跌为红、十字星为灰">
          <g v-for="line in grid" :key="line.y">
            <line x1="12" x2="734" :y1="line.y" :y2="line.y" stroke="currentColor" opacity=".16" />
            <text x="742" :y="line.y + 4" fill="currentColor">{{ price(line.value) }}</text>
          </g>
          <g v-for="(bar, i) in bars" :key="bar.t" :class="tone(bar)" data-candle @click="selected = i">
            <rect v-if="i === selected" :x="x(i) - step / 2" y="10" :width="step" height="208"
              fill="currentColor" opacity=".09" />
            <line :x1="x(i)" :x2="x(i)" :y1="y(bar.h)" :y2="y(bar.l)" stroke="currentColor" stroke-width="1.35" />
            <rect :x="x(i) - bodyWidth / 2" :y="Math.min(y(bar.o), y(bar.c))"
              :width="bodyWidth" :height="Math.max(1.6, Math.abs(y(bar.o) - y(bar.c)))" fill="currentColor" />
            <title>{{ formatUtc(bar.t) }} UTC · O {{ price(bar.o) }} H {{ price(bar.h) }}
              L {{ price(bar.l) }} C {{ price(bar.c) }}</title>
          </g>
          <g v-if="showEma" class="ema-lines">
            <path v-for="(key, i) in EMAS" :key="key" :d="emaPath(key)" fill="none" :stroke="COLORS[i]" stroke-width="1.5" />
          </g>
          <text x="12" y="238" fill="currentColor">{{ formatUtc(bars[0].t) }} UTC</text>
          <text x="734" y="238" text-anchor="end" fill="currentColor">{{ formatUtc(bars[bars.length - 1].t) }} UTC</text>
        </svg>
      </div>
      <label v-if="active" class="selection">
        检视蜡烛 {{ selected + 1 }} / {{ bars.length }} · {{ formatUtc(active.t) }} UTC
        <input v-model.number="selected" type="range" min="0" :max="bars.length - 1" aria-label="选择归档蜡烛" />
      </label>
      <dl v-if="active" class="values">
        <div v-for="[key, name] in FIELDS" :key="key">
          <dt>{{ name }}</dt><dd>{{ price(active[key]) }}</dd>
        </div>
      </dl>
    </template>
  </div>
</template>

<script setup lang="ts">
import { computed, nextTick, ref, watch } from 'vue';
import { formatUtc } from '@/api/client';

type Bar = { t: number; o: number; h: number; l: number; c: number;
  ema9?: number; ema21?: number; ema55?: number; rsi?: number; macd?: number; macdSig?: number };
const props = defineProps<{ bars: Bar[] }>();
const EMAS = ['ema9', 'ema21', 'ema55'] as const;
const COLORS = ['#ba7400', '#6279d9', '#a653ae'];
const FIELDS = [['o', '开'], ['h', '高'], ['l', '低'], ['c', '收'], ['ema9', 'EMA 9'],
  ['ema21', 'EMA 21'], ['ema55', 'EMA 55'], ['rsi', 'RSI 14'], ['macd', 'MACD'], ['macdSig', 'MACD 信号']] as const;
const selected = ref(0);
const showEma = ref(false);
const chartScroll = ref<HTMLDivElement>();
watch(() => props.bars, async bars => {
  selected.value = Math.max(0, bars.length - 1);
  await nextTick();
  if (chartScroll.value) chartScroll.value.scrollLeft = chartScroll.value.scrollWidth;
}, { immediate: true, flush: 'post' });
const active = computed(() => props.bars[selected.value]);
const domain = computed(() => {
  const values = props.bars.flatMap(bar => [
    bar.l, bar.h, ...(showEma.value ? EMAS.map(key => bar[key]).filter((v): v is number => v != null) : [])
  ]);
  const lo = Math.min(...values), hi = Math.max(...values);
  const pad = hi === lo ? Math.max(Math.abs(hi) * .0001, .00001) : (hi - lo) * .04;
  return [lo - pad, hi + pad] as const;
});
const grid = computed(() => [0, .25, .5, .75, 1].map(f => ({
  y: 12 + 204 * f, value: domain.value[1] - (domain.value[1] - domain.value[0]) * f
})));
const step = computed(() => 720 / Math.max(12, props.bars.length));
const bodyWidth = computed(() => Math.min(10, step.value * .62));
function x(i: number) { return 14 + (i + .5) * step.value; }
function y(v: number) {
  return 12 + 204 * (domain.value[1] - v) / (domain.value[1] - domain.value[0]);
}
function price(v?: number) {
  return v == null ? '—' : new Intl.NumberFormat('en-US', { maximumFractionDigits: 8, useGrouping: false }).format(v);
}
function tone(bar: Bar) { return bar.o === bar.c ? 'doji' : bar.o < bar.c ? 'up' : 'down'; }
function emaPath(key: typeof EMAS[number]) {
  let open = false;
  return props.bars.map((b, i) => {
    const value = b[key];
    if (value == null) { open = false; return ''; }
    const part = `${open ? 'L' : 'M'} ${x(i)} ${y(value)}`;
    open = true;
    return part;
  }).join(' ');
}
</script>

<style scoped>
.hist-toolbar {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  margin-bottom: 8px;
}
.hist-pill {
  background: var(--bg-subtle);
  border: 1px solid var(--border-hairline);
  color: var(--text-secondary);
  font-size: 11.5px;
  font-weight: 500;
  padding: 4px 10px;
  border-radius: 7px;
  cursor: pointer;
  transition: all 0.14s ease;
}
.hist-pill:hover { background: var(--bg-hover); color: var(--text-primary); }
.hist-pill.on {
  background: var(--tint-orange, rgba(245, 158, 11, 0.14));
  border-color: var(--tint-orange-border, rgba(245, 158, 11, 0.4));
  color: var(--apple-orange, #b47b00);
  font-weight: 600;
}
.hist-hint { font-size: 11.5px; color: var(--text-tertiary); }
.chart-scroll { overflow-x: auto; }
svg { width: 100%; min-width: 650px; display: block; font-size: 11px; }
[data-candle] { cursor: pointer; }
.up { color: #158467; }
.down { color: #ce4458; }
.doji { color: #7c8490; }
.ema-lines { pointer-events: none; }
.selection { display: block; }
.selection input { width: min(100%, 32rem); display: block; }
.values { display: flex; flex-wrap: wrap; gap: .65rem 1rem; }
dd { margin: 0; font-variant-numeric: tabular-nums; }
</style>
