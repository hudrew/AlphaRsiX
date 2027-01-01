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
      <el-button size="small" :loading="loading" @click="loadAllPanes">刷新全部分屏</el-button>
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
import { getChartPalette } from '@/styles/chartTheme';
import type { ChartBarItem, ChartPayloadDto } from '@/components/chart/chartTypes';

const props = defineProps<{ symbol: string; manifest?: { runId?: string; generation?: unknown } | null }>();
const emit = defineEmits<{ focus: [tf: string] }>();

const themeStore = useThemeStore();
const visible = ref(false);
const layoutMode = ref<'2' | '4'>('4');
const loading = ref(false);
const latestBarByTf = ref<Record<string, ChartBarItem>>({});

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

async function loadAllPanes() {
  if (!visible.value || !props.symbol) return;
  const request = ++requestId;
  const symbol = props.symbol;
  const manifest = props.manifest;
  loading.value = true;
  latestBarByTf.value = {};
  disposeAll();
  await nextTick();
  const pal = getChartPalette(themeStore.chartCanvasDark);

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

      const chart = echarts.init(host);
      chart.group = 'mtf-sync';
      chartMap.set(tf, chart);

      const times = bars.map((b) => formatBjt(b.t).slice(0, 11));
      const ohlc = bars.map((b) => [b.o, b.c, b.l, b.h]);
      const ema9 = bars.map((b) => b.ema9 ?? null);
      const ema21 = bars.map((b) => b.ema21 ?? null);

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
        series: [
          {
            name: 'K线',
            type: 'candlestick',
            data: ohlc,
            itemStyle: { color: pal.up, color0: pal.down, borderColor: pal.up, borderColor0: pal.down }
          },
          { name: 'EMA9', type: 'line', data: ema9, showSymbol: false, lineStyle: { width: 1.1, color: pal.accentGold } },
          { name: 'EMA21', type: 'line', data: ema21, showSymbol: false, lineStyle: { width: 1.1, color: pal.accentBlue } }
        ]
      });
    });
    latestBarByTf.value = nextLatest;
    echarts.connect('mtf-sync');
  } finally {
    if (request === requestId) loading.value = false;
  }
}

defineExpose({ open });
</script>

<style scoped>
.mtf-toolbar { display: flex; justify-content: space-between; align-items: center; gap: 10px; flex-wrap: wrap; margin-bottom: 12px; }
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
