<template>
  <el-dialog
    v-model="visible"
    :title="`⊞ 多周期同屏联动终端 · ${symbol}`"
    width="94vw"
    top="3vh"
    destroy-on-close
    @opened="loadAllPanes"
    @closed="disposeAll"
  >
    <div class="mtf-toolbar">
      <div style="display: flex; align-items: center; gap: 10px; flex-wrap: wrap">
        <el-radio-group v-model="layoutMode" size="small" @change="loadAllPanes">
          <el-radio-button value="2">双分屏 (H1 + M15)</el-radio-button>
          <el-radio-button value="4">四分屏 (H4 + H1 + M15 + M5)</el-radio-button>
        </el-radio-group>
        <el-tag size="small" type="info" effect="plain">十字光标时间轴联动 · 点击任意子图右上角「放大主图」切换单图深度复盘</el-tag>
      </div>
      <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap">
        <button
          type="button"
          class="mtf-pill"
          :class="{ on: showEma }"
          :aria-pressed="showEma"
          @click="showEma = !showEma"
        >
          EMA 9/21
        </button>
        <button
          type="button"
          class="mtf-pill"
          :class="{ on: showBoll }"
          :aria-pressed="showBoll"
          @click="showBoll = !showBoll"
        >
          BOLL
        </button>
        <el-button size="small" plain @click="syncFromMainDefaults">同步主图默认</el-button>
        <el-button size="small" :loading="loading" @click="loadAllPanes">刷新全部分屏</el-button>
      </div>
    </div>

    <div class="mtf-grid" :class="layoutMode === '2' ? 'cols-2' : 'cols-4'">
      <div v-for="tf in activeTfs" :key="tf" class="pane-card">
        <div class="pane-hdr">
          <div style="display: flex; align-items: center; gap: 8px">
            <b class="mono">{{ symbol }} · {{ tfLabel(tf) }}</b>
            <el-tag v-if="latestBarByTf[tf]" size="small" effect="dark" :class="`reg-tag-${latestBarByTf[tf].alpharsix}`">
              {{ DIR_ICON[latestBarByTf[tf].dir] }} {{ ALPHARSIX_CN[latestBarByTf[tf].alpharsix] || latestBarByTf[tf].alpharsix }}
            </el-tag>
            <span v-if="latestBarByTf[tf]" class="mono pane-price">{{ latestBarByTf[tf].c }}</span>
          </div>
          <el-button link type="primary" size="small" @click="focusTf(tf)">放大主图 →</el-button>
        </div>
        <div :ref="(el) => setChartEl(tf, el as HTMLElement | null)" class="pane-chart" />
      </div>
    </div>
  </el-dialog>
</template>

<script setup lang="ts">
import { reportClientIssue } from '@/utils/diagnostics';
import { ref, computed, nextTick, onMounted, onUnmounted, watch } from 'vue';
import * as echarts from '@/utils/echarts';
import { fetchDataJson, tfLabel, ALPHARSIX_CN, DIR_ICON, formatBjt } from '@/api/client';
import { dashboardAsset } from '@/utils/dashboardPublication';
import { useThemeStore } from '@/stores/themeStore';
import { useChartIndicatorPrefStore } from '@/stores/chartIndicatorPrefStore';
import { getChartPalette } from '@/styles/chartTheme';
import type { ChartBarItem, ChartPayloadDto } from '@/components/chart/chartTypes';

const props = defineProps<{ symbol: string; manifest?: { runId?: string; generation?: unknown } | null }>();
const emit = defineEmits<{ focus: [tf: string] }>();

const themeStore = useThemeStore();
const chartPrefs = useChartIndicatorPrefStore();
const visible = ref(false);
const layoutMode = ref<'2' | '4'>('4');
const showEma = ref(false);
const showBoll = ref(false);
const loading = ref(false);
const latestBarByTf = ref<Record<string, ChartBarItem>>({});
const barsByTf = new Map<string, ChartBarItem[]>();

const activeTfs = computed(() => layoutMode.value === '2' ? ['H1', 'M15'] : ['H4', 'H1', 'M15', 'M5']);
const elMap = new Map<string, HTMLElement>();
const chartMap = new Map<string, echarts.ECharts>();
let requestId = 0;

function setChartEl(tf: string, el: HTMLElement | null) {
  if (el) elMap.set(tf, el);
  else elMap.delete(tf);
}

function open() {
  visible.value = true;
}

let resizeRafId: number | null = null;

function disposeAll() {
  if (resizeRafId !== null && typeof cancelAnimationFrame !== 'undefined') {
    cancelAnimationFrame(resizeRafId);
    resizeRafId = null;
  }
  try {
    echarts.disconnect('mtf-sync');
  } catch (err: unknown) {
    reportClientIssue('MultiTfSplitModal:disconnect', err);
  }
  for (const ch of chartMap.values()) {
    try {
      ch.dispose();
    } catch (err: unknown) {
      reportClientIssue('MultiTfSplitModal:dispose', err);
    }
  }
  chartMap.clear();
}

function handleResize() {
  if (typeof requestAnimationFrame === 'undefined') {
    for (const ch of chartMap.values()) {
      try {
        ch.resize();
      } catch (err: unknown) {
        reportClientIssue('MultiTfSplitModal:resize', err);
      }
    }
    return;
  }
  if (resizeRafId !== null) return;
  resizeRafId = requestAnimationFrame(() => {
    resizeRafId = null;
    for (const ch of chartMap.values()) {
      try {
        ch.resize();
      } catch (err: unknown) {
        reportClientIssue('MultiTfSplitModal:resize', err);
      }
    }
  });
}

onMounted(() => window.addEventListener('resize', handleResize));
onUnmounted(() => {
  window.removeEventListener('resize', handleResize);
  requestId++;
  disposeAll();
});

watch(() => [props.symbol, props.manifest], () => {
  if (visible.value) void loadAllPanes();
});

function focusTf(tf: string) {
  visible.value = false;
  emit('focus', tf);
}

function syncFromMainDefaults() {
  showEma.value = chartPrefs.defaults.overlays.ema;
  showBoll.value = chartPrefs.defaults.overlays.boll;
}

function renderAllCachedPanes() {
  if (!visible.value) return;
  const pal = getChartPalette(themeStore.chartCanvasDark);
  for (const tf of activeTfs.value) {
    const chart = chartMap.get(tf);
    const bars = barsByTf.get(tf);
    if (!chart || !bars) continue;

    const times = bars.map((b) => formatBjt(b.t).slice(0, 11));
    const ohlc = bars.map((b) => [b.o, b.c, b.l, b.h]);
    const series: Array<Record<string, unknown>> = [
      {
        name: 'K线',
        type: 'candlestick',
        data: ohlc,
        itemStyle: { color: pal.up, color0: pal.down, borderColor: pal.up, borderColor0: pal.down }
      }
    ];
    if (showEma.value) {
      series.push(
        { name: 'EMA9', type: 'line', data: bars.map((b) => b.ema9 ?? null), showSymbol: false, lineStyle: { width: 1.1, color: pal.accentGold } },
        { name: 'EMA21', type: 'line', data: bars.map((b) => b.ema21 ?? null), showSymbol: false, lineStyle: { width: 1.1, color: pal.accentBlue } }
      );
    }
    if (showBoll.value) {
      series.push(
        { name: 'BOLL_UP', type: 'line', data: bars.map((b) => b.bollUp ?? null), showSymbol: false, lineStyle: { width: 1, color: pal.accentOrange } },
        { name: 'BOLL_MID', type: 'line', data: bars.map((b) => b.bollMid ?? null), showSymbol: false, lineStyle: { width: 1, color: pal.accentGold, type: 'dashed' } },
        { name: 'BOLL_LOW', type: 'line', data: bars.map((b) => b.bollLow ?? null), showSymbol: false, lineStyle: { width: 1, color: pal.accentOrange } }
      );
    }

    chart.setOption({
      backgroundColor: pal.canvasBg,
      animation: false,
      tooltip: { trigger: 'axis', axisPointer: { type: 'cross' } },
      grid: { left: 10, right: 56, top: 14, bottom: 26 },
      xAxis: {
        type: 'category',
        data: times,
        axisLine: { lineStyle: { color: pal.axisLine } },
        axisLabel: { color: pal.axisLabel, fontSize: 10 }
      },
      yAxis: {
        scale: true,
        position: 'right',
        splitLine: { lineStyle: { color: pal.splitLine } },
        axisLabel: { color: pal.axisLabel, fontSize: 10 }
      },
      series
    }, true);
  }
}

watch([showEma, showBoll, () => themeStore.chartCanvasDark], () => {
  renderAllCachedPanes();
});

async function loadAllPanes() {
  if (!visible.value || !props.symbol) return;
  const request = ++requestId;
  const symbol = props.symbol;
  const manifest = props.manifest;
  loading.value = true;
  latestBarByTf.value = {};
  barsByTf.clear();
  disposeAll();
  await nextTick();

  try {
    const tfs = activeTfs.value;
    const payloads = await Promise.all(
      tfs.map((tf) => fetchDataJson<ChartPayloadDto>(dashboardAsset(manifest, `${symbol}/${tf}_bars_all.json`)).catch(() => null))
    );

    if (!visible.value || request !== requestId) return;
    const nextLatest: Record<string, ChartBarItem> = {};
    tfs.forEach((tf, idx) => {
      const data = payloads[idx];
      const host = elMap.get(tf);
      if (!host) return;
      const bars: ChartBarItem[] = (data?.runId === manifest?.runId && data?.symbol === symbol && data?.timeframe === tf && Array.isArray(data.bars))
        ? data.bars.slice(-120) : [];
      if (bars.length > 0) nextLatest[tf] = bars[bars.length - 1];
      barsByTf.set(tf, bars);

      const chart = echarts.init(host);
      chart.group = 'mtf-sync';
      chartMap.set(tf, chart);
    });
    latestBarByTf.value = nextLatest;
    renderAllCachedPanes();
    echarts.connect('mtf-sync');
  } finally {
    if (request === requestId) loading.value = false;
  }
}

defineExpose({ open });
</script>

<style scoped>
.mtf-toolbar { display: flex; justify-content: space-between; align-items: center; gap: 10px; flex-wrap: wrap; margin-bottom: 12px; }
.mtf-pill {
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
.mtf-pill:hover { background: var(--bg-hover); color: var(--text-primary); }
.mtf-pill.on {
  background: var(--tint-orange, rgba(245, 158, 11, 0.14));
  border-color: var(--tint-orange-border, rgba(245, 158, 11, 0.4));
  color: var(--apple-orange, #b47b00);
  font-weight: 600;
}
.mtf-grid { display: grid; gap: 10px; }
.mtf-grid.cols-2 { grid-template-columns: repeat(2, 1fr); }
.mtf-grid.cols-4 { grid-template-columns: repeat(2, 1fr); }
.pane-card {
  border: 1px solid var(--border-hairline);
  border-radius: 10px;
  overflow: hidden;
  background: var(--bg-surface);
}
.pane-hdr {
  display: flex;
  justify-content: space-between;
  align-items: center;
  padding: 6px 10px;
  border-bottom: 1px solid var(--border-hairline);
  font-size: 12px;
}
.pane-price { color: var(--text-secondary); font-size: 12px; }
.pane-chart { width: 100%; height: 34vh; min-height: 240px; }
</style>
