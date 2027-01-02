<template>
  <div class="chart-terminal" :class="{ fullscreen: isFullscreen, 'canvas-light': !themeStore.chartCanvasDark }">
    <!-- Keep gold context independent of the K-line chart lifecycle. -->
    <GoldCrossAssetBar v-if="isGoldChart && !isFullscreen && showCrossAssets" />
    <MacroWindBar v-if="!isFullscreen && showMacroBar" style="margin-bottom: 8px" />

    <nav v-if="!isFullscreen" class="chart-workspace-tabs" aria-label="图表模式">
      <button v-for="item in workspaceChoices" :key="item.key" type="button" class="ct-btn"
        :class="{ active: workspace === item.key }" :aria-pressed="workspace === item.key"
        @click="selectWorkspace(item.key)">{{ item.label }}</button>
    </nav>
    <ChartPeriodView v-if="workspace !== 'candles'" :mode="workspace" :symbol="store.selectedChartSymbol"
      :manifest="store.manifest" :dataset-version="store.datasetVersion" />

    <!-- 1. APPLE STOCKS PRO TOP TICKER BAR -->
    <div v-show="workspace === 'candles'" class="terminal-shell">
      <ChartTickerBar
        :symbol="store.selectedChartSymbol"
        :active-symbols="store.activeSymbols"
        :latest-bar="latestBar"
        :pinned-bar="pinnedBar"
        :price-change-pct="priceChangePct"
        :price-change-class="priceChangeClass"
        :loaded-range="loadedRange"
        :session-high="sessionHigh"
        :session-low="sessionLow"
        :vp-poc-price="vpData?.pocPrice ?? null"
        :overall-alignment-score="liveSnap?.overallAlignmentScore ?? null"
        :price-decimals="priceDecimals"
        :accent-gold="pal.accentGold"
        :rsi-color="rsiColor(latestBar?.rsi ?? undefined)"
        :align-color="alignColor(liveSnap?.overallAlignmentScore)"
        :is-gold-chart="isGoldChart"
        :is-fullscreen="isFullscreen"
        :show-cross-assets="showCrossAssets"
        :show-macro-bar="showMacroBar"
        :api-online="store.apiOnline"
        :notes-count="chartNotes.length"
        :picking-alert-price="pickingAlertPrice"
        :chart-batch-current="chartBatchCurrent"
        :diagnosing="diagnosing"
        :chart-canvas-dark="themeStore.chartCanvasDark"
        @update:symbol="(v) => (store.selectedChartSymbol = v)"
        @toggle-cross-assets="showCrossAssets = !showCrossAssets"
        @toggle-macro-bar="showMacroBar = !showMacroBar"
        @open-multi-tf="multiTfModalRef?.open()"
        @open-notes="openNotesDrawer"
        @toggle-alert-pick="toggleAlertPricePick"
        @run-diagnose="runOnDemandDiagnose"
        @toggle-canvas-dark="themeStore.toggleChartCanvasDark()"
        @export-png="exportChartPng"
        @toggle-fullscreen="toggleFullscreen"
      />

      <!-- 2. TIMEFRAME, UNIFIED FX INDICATOR PICKER & TEMPLATES -->
      <ChartTimeframeBar
        :selected-tf="store.selectedChartTf"
        :selected-slice="selectedSlice"
        :micro-slices="microSlices"
        :visible-overlays="visibleOverlays"
        :clean-chart="cleanChart"
        :sub-mode="subMode"
        :defaults-configured="chartPrefs.configured"
        :presets="chartPrefs.presets"
        @select-tf="selectTf"
        @update:selected-slice="(v) => (selectedSlice = v)"
        @slice-change="loadChartData"
        @toggle-overlay="toggleOverlay"
        @select-sub-mode="selectSubMode"
        @select-window="selectWindowCount"
        @toggle-clean-chart="toggleCleanChart"
        @reset-view="resetView"
        @open-picker="indicatorPickerOpen = true"
        @open-defaults="indicatorDefaultsOpen = true"
        @apply-preset="applyPreset"
        @delete-preset="handleDeletePreset"
      />

    <ChartIndicatorPickerDialog
      v-model="indicatorPickerOpen"
      :visible-overlays="visibleOverlays"
      :sub-mode="subMode"
      :clean-chart="cleanChart"
      :current-prefs="currentIndicatorPrefs"
      @toggle-overlay="toggleOverlay"
      @select-sub-mode="selectSubMode"
      @clear-all="clearAllIndicators"
      @open-defaults="indicatorDefaultsOpen = true"
    />

    <ChartIndicatorDefaultsDialog
      v-model="indicatorDefaultsOpen"
      :current="currentIndicatorPrefs"
      @saved="applySavedDefaults"
    />

    <!-- On-Demand AI Diagnosis Result Banner -->
    <div v-if="diagResult" class="diag-banner">
      <div class="diag-top">
        <div>
          <el-tag :type="diagResult.vetoRecommended ? 'warning' : 'success'" size="small" style="margin-right: 8px">
            {{ diagResult.vetoRecommended ? '灰区否决建议' : '认同量化判定' }}
          </el-tag>
          <b>{{ diagResult.symbol }} · {{ tfLabel(diagResult.timeframe) }}</b>
          <span class="mono diag-meta">
            {{ formatBjt(diagResult.utcTimestampMs) }} BJT · AI={{ ALPHARSIX_CN[diagResult.aiAlpharsix] || diagResult.aiAlpharsix }} ({{ DIR_ICON[diagResult.aiDirection] }} {{ Math.round(diagResult.aiConfidence * 100) }}%)
          </span>
        </div>
        <el-button link size="small" @click="diagResult = null">关闭 ✕</el-button>
      </div>
      <div class="diag-reason">{{ diagResult.reasoningSummary }}</div>
      <div class="diag-tags">
        <span v-for="p in diagResult.keyPatterns" :key="p" class="diag-pattern-pill">{{ p }}</span>
        <span class="mono diag-foot">
          {{ diagResult.provider }}/{{ diagResult.model }} · {{ diagResult.fromCache ? 'SHA-256 缓存命中' : `${diagResult.latencyMs}ms` }}
        </span>
      </div>
    </div>

    <MarketFeedBadge :quote="displayMarketFeed" :threshold="displayMarketThreshold" :now-ms="feedClock"
      :candle-utc-ms="latestBar?.ct || latestBar?.t" />
    <ChartStudyToolsPanel
      ref="studyToolsPanelRef"
      v-model:open="studyToolsOpen"
      v-model:show-confluence="showConfluence"
      v-model:trend-line-study="trendLineStudy"
      v-model:keltner-study="keltnerStudy"
      v-model:weight-basis="weightBasis"
      v-model:profile-scope="profileScope"
      v-model:vwap-anchor-kind="vwapAnchorKind"
      v-model:show-activity="showActivity"
      :clean-chart="cleanChart"
      :chart-batch-current="chartBatchCurrent"
      :drawing-disabled="!chartBatchCurrent || cleanChart || workspace !== 'candles'"
      :symbol="store.selectedChartSymbol"
      :timeframe="store.selectedChartTf"
      :is-gold-chart="isGoldChart"
      :price-decimals="priceDecimals"
      :latest-bar="latestBar"
      :pinned-bar="pinnedBar"
      :level-groups="levelGroups"
      :shown-study-levels="shownStudyLevels"
      :confluence-details="confluenceDetails"
      :pattern-groups="patternGroups"
      :selected-profile="selectedProfile"
      :selected-vwap="selectedVwap"
      :selected-activity="selectedActivity"
      :native-state="nativeState"
      @toggle-level="toggleLevelGroup"
      @apply-short-study="applyShortStudy"
      @toggle-pattern="togglePatternGroup"
      @select-profile-point="selectProfilePoint"
      @set-manual-vwap="(utcMs: number) => (manualVwapAt = utcMs)"
      @drawings-change="setDrawings"
      @drawing-capture="captureDrawing"
    />
    <div v-if="chartRefreshWarning" class="chart-refresh">
      <el-alert :title="chartRefreshWarning" type="warning" :closable="false" />
      <button v-if="publication && store.selectedChartSymbol && (store.selectedChartTf !== 'MICRO' || microSlices.length)"
        type="button" class="range-btn" @click="loadChartData">重试读取</button>
    </div>

    <!-- 3. DEEP SPACE OLED / OPTIONAL LIGHT CHART CANVAS CONTAINER -->
    <div class="canvas-shell" @dblclick="resetView">
      <!-- DataZoom-Synchronized Higher-Timeframe Top Ribbon -->
      <div v-if="visibleOverlays.ribbon" class="ribbon-strip">
        <div class="ribbon-rows">
          <div v-for="htf in ['M15', 'H1', 'H4']" :key="htf" class="ribbon-row">
            <span class="ribbon-tf mono">{{ htf }}</span>
            <div class="ribbon-track">
              <div
                v-for="(seg, idx) in ribbonBlocksByTf[htf] || []"
                :key="idx"
                class="ribbon-seg"
                :style="{ left: seg.leftPct + '%', width: seg.widthPct + '%', background: pal.alpharsixSolid[seg.alpharsix] }"
                :title="`${htf}: ${ALPHARSIX_CN[seg.alpharsix] || seg.alpharsix} (${DIR_CN[seg.direction] || seg.direction})`"
              />
            </div>
          </div>
        </div>
      </div>

      <ChartOhlcHud
        :display-bar="displayBar"
        :visible-overlays="visibleOverlays"
        :sub-mode="subMode"
        :palette="pal"
        :price-decimals="priceDecimals"
        :vp-data="vpData"
        :key-levels-data="keyLevelsData"
        :is-gold-chart="isGoldChart"
        :selected-timeframe="store.selectedChartTf"
      />

      <!-- Unified Single-Instance Multi-Grid ECharts Canvas (Main + VPVR + Sub 100% Locked) -->
      <div ref="chartRef" class="echarts-host" :style="{ height: chartHeight }" />
    </div>
    </div>
    <CustomAlertDialog ref="customAlertDialog" />
    <MultiTfSplitModal ref="multiTfModalRef" :symbol="store.selectedChartSymbol" :manifest="store.manifest" @focus="selectTf" />

    <!-- F7: CHART REVIEW NOTES DRAWER -->
    <ChartNotesDrawer
      v-model="notesDrawerOpen"
      v-model:new-note-tag="newNoteTag"
      v-model:new-note-content="newNoteContent"
      :symbol="store.selectedChartSymbol"
      :timeframe="store.selectedChartTf"
      :pinned-bar="pinnedBar"
      :latest-bar="latestBar"
      :chart-notes="chartNotes"
      :saving-note="savingNote"
      :price-decimals="priceDecimals"
      @submit="submitChartNote"
      @delete="deleteChartNote"
    />
  </div>
</template>

<script setup lang="ts">
defineOptions({ name: 'ChartView' });
import { useCopilotPageContext } from '@/composables/useCopilotPageContext';
import { ref, reactive, computed, watch, onActivated, onDeactivated, onMounted, onUnmounted, nextTick } from 'vue';
import MarketFeedBadge from '@/components/MarketFeedBadge.vue';
import { usePolling } from '@/composables/usePolling';
import { createLatestRequestGuard } from '@/composables/latestRequest';
import { useChartNotes } from '@/composables/useChartNotes';
import { useChartData } from '@/composables/useChartData';
import { buildUnifiedChartOption } from '@/components/chart/buildUnifiedChartOption';
import * as echarts from '@/utils/echarts';
import { ElMessage } from 'element-plus';
import { useAlpharsixStore } from '@/stores/alpharsixStore';
import { useThemeStore } from '@/stores/themeStore';
import { getChartPalette } from '@/styles/chartTheme';
import { apiRequest, tfLabel, ALPHARSIX_CN, DIR_ICON, DIR_CN, formatBjt } from '@/api/client';
import MacroWindBar from '@/components/MacroWindBar.vue';
import GoldCrossAssetBar from '@/components/GoldCrossAssetBar.vue';
import { isGoldChartSymbol } from '@/api/crossAssets';
import CustomAlertDialog from '@/components/CustomAlertDialog.vue';
import MultiTfSplitModal from '@/components/MultiTfSplitModal.vue';

import ChartTickerBar from '@/components/chart/ChartTickerBar.vue';
import ChartTimeframeBar from '@/components/chart/ChartTimeframeBar.vue';
import ChartStudyToolsPanel from '@/components/chart/ChartStudyToolsPanel.vue';
import ChartOhlcHud from '@/components/chart/ChartOhlcHud.vue';
import ChartNotesDrawer from '@/components/chart/ChartNotesDrawer.vue';
import type { ChartCalendarMarker, ChartVpData } from '@/components/chart/buildUnifiedChartOption';
import {
  toChartErrorMessage,
  type ChartAxisPointerEvent,
  type ChartBarItem,
  type ChartClickEvent,
  type ChartDataZoomEvent,
  type ChartDiagResult,
  type ChartRibbonBlock
} from '@/components/chart/chartTypes';
import type { KeyLevelsSnapshotDto } from '@/components/chart/keyLevelsOverlay';
import type { ChartDrawing } from '@/utils/chartDrawings';
import { analyzePriceAction, type PriceActionCategory } from '@/components/chart/priceAction';
import { readStudyLevels, type StudyLevelGroup } from '@/components/chart/referenceStudyLevels';
import { trendStudyLayers } from '@/components/chart/trendStudyLayers';
import { activityRatio, anchoredVwap, rangeVolumeProfile, type VolumeBasis, type VwapAnchor } from '@/utils/chartVolumeTools';
import { evaluateNativeQuoteDiagnostics } from '@/components/chart/nativeQuoteDiagnostics';
import {
  formatPrice,
  resolveAlignColor,
  resolveRsiColor
} from '@/components/chart/chartViewHelpers';
import ChartPeriodView from '@/components/chart/ChartPeriodView.vue';
import ChartIndicatorPickerDialog from '@/components/chart/ChartIndicatorPickerDialog.vue';
import ChartIndicatorDefaultsDialog from '@/components/chart/ChartIndicatorDefaultsDialog.vue';
import { useChartIndicatorPrefStore } from '@/stores/chartIndicatorPrefStore';
import { OVERLAY_ITEMS, CANDLE_WINDOW_OPTIONS } from '@/config/chartIndicators';
import type { OverlayKey, SubMode, CandleWindow, ChartIndicatorPrefs } from '@/config/chartIndicators';

const store = useAlpharsixStore();
useCopilotPageContext('chart', () => ({
  symbol: store.selectedChartSymbol, timeframe: store.selectedChartTf
}));
const themeStore = useThemeStore();
const chartRef = ref<HTMLElement | null>(null);
const pal = computed(() => getChartPalette(themeStore.chartCanvasDark));
const showMacroBar = ref(false);
const showCrossAssets = ref(true);
const isGoldChart = computed(() => isGoldChartSymbol(store.selectedChartSymbol));
const selectedSlice = ref('');
const pickingAlertPrice = ref(false);
const studyToolsOpen = ref(false);
const studyToolsPanelRef = ref<InstanceType<typeof ChartStudyToolsPanel> | null>(null);
const drawings = ref<ChartDrawing[]>([]);
const drawingCapture = ref(false);
const PATTERN_CATEGORIES: readonly PriceActionCategory[] = ['candles', 'structure', 'breakout', 'divergence'];
const levelGroups = reactive<Record<StudyLevelGroup, boolean>>({ day: false, week: false, session: false });
const patternGroups = reactive<Record<PriceActionCategory, boolean>>({
  candles: false,
  structure: false,
  breakout: false,
  divergence: false
});
const trendLineStudy = ref(false);
const keltnerStudy = ref(false);
const showConfluence = ref(false);
const weightBasis = ref<VolumeBasis>('REAL_VOLUME');
const profileScope = ref<'none' | 'visible' | 'selected'>('none');
const profileFrom = ref<number>();
const profileTo = ref<number>();
const vwapAnchorKind = ref<VwapAnchor['kind'] | 'none'>('none');
const manualVwapAt = ref<number>();
const showActivity = ref(false);

function toggleLevelGroup(group: StudyLevelGroup) {
  levelGroups[group] = !levelGroups[group];
}

function togglePatternGroup(category: PriceActionCategory) {
  patternGroups[category] = !patternGroups[category];
}

function selectProfilePoint(which: 'from' | 'to') {
  const time = pinnedBar.value?.t;
  if (!Number.isSafeInteger(time) || !chartBatchCurrent.value) return;
  if (which === 'from') profileFrom.value = time;
  else profileTo.value = time;
}

const nativeState = evaluateNativeQuoteDiagnostics(null, null, Date.now());
function toggleAlertPricePick() {
  if (drawingCapture.value) studyToolsPanelRef.value?.cancelDrawing();
  pickingAlertPrice.value = !pickingAlertPrice.value;
}
function captureDrawing(value: boolean) {
  drawingCapture.value = value;
  if (value) pickingAlertPrice.value = false;
}
function setDrawings(next: ChartDrawing[]) {
  drawings.value = next;
  if (chart) renderUnifiedChart();
}
const customAlertDialog = ref<InstanceType<typeof CustomAlertDialog> | null>(null);
const multiTfModalRef = ref<InstanceType<typeof MultiTfSplitModal> | null>(null);
const noteScope = computed(() => JSON.stringify([store.selectedChartSymbol, store.selectedChartTf]));

function exportChartPng() {
  if (!chart) {
    ElMessage.warning('当前无可导出的图表');
    return;
  }
  try {
    const dataUrl = chart.getDataURL({
      type: 'png',
      pixelRatio: 2,
      backgroundColor: pal.value.canvasBg
    });
    const a = document.createElement('a');
    a.href = dataUrl;
    a.download = `${store.selectedChartSymbol}_${tfLabel(store.selectedChartTf)}_${new Date().toISOString().slice(0, 16).replace(/[:T]/g, '-')}.png`;
    document.body.appendChild(a);
    a.click();
    document.body.removeChild(a);
    ElMessage.success('高清复盘图表 PNG 已开始下载');
  } catch (e: unknown) {
    ElMessage.error(`导出失败: ${toChartErrorMessage(e)}`);
  }
}

const chartPrefs = useChartIndicatorPrefStore();
const overlays = reactive({ ...chartPrefs.defaults.overlays });
const cleanChart = ref(false);
const hiddenOverlays = Object.fromEntries(OVERLAY_ITEMS.map(item => [item.key, false])) as Record<OverlayKey, boolean>;
const visibleOverlays = computed(() => cleanChart.value ? hiddenOverlays : overlays);
const subMode = ref<SubMode>(chartPrefs.defaults.subMode);
const indicatorPickerOpen = ref(false);
const indicatorDefaultsOpen = ref(false);
let hasManualIndicatorOverride = false;
let hasManualZoomOverride = false;
const windowPreset = ref<CandleWindow | null>(chartPrefs.defaults.candleWindow);
const isFullscreen = ref(false);
const workspaceChoices = [{ key: 'candles', label: 'K 线' }, { key: 'intraday', label: '分时' }, { key: 'long', label: '多周期研究' }] as const;
type Workspace = (typeof workspaceChoices)[number]['key'];
const workspace = ref<Workspace>('candles');
function selectWorkspace(next: Workspace) {
  if (workspace.value === next) return;
  workspace.value = next;
  pickingAlertPrice.value = false;
  if (next === 'candles') void nextTick(() => chart?.resize());
}

const zoomStartIdx = ref(0);
const zoomEndIdx = ref(0);
const hoverIdx = ref(-1);
const selectedBarIdx = ref(-1);
const diagnosing = ref(false);
const diagResult = ref<ChartDiagResult | null>(null);

let chart: echarts.ECharts | null = null;
let pinnedToRight = true;

const microSlices = computed<string[]>(() => {
  const m = (store.manifest?.symbols || []).find((s) => s.symbol === store.selectedChartSymbol);
  return m?.microSlices || [];
});

const {
  payload,
  displayMarketFeed,
  displayMarketThreshold,
  feedClock,
  chartSlice,
  publication,
  chartBatchCurrent,
  chartRefreshWarning,
  hasPendingRequest,
  cancelChartRequest,
  loadChartData,
  fetchAndRender
} = useChartData({
  symbol: () => store.selectedChartSymbol,
  timeframe: () => store.selectedChartTf,
  selectedSlice,
  microSlices,
  manifest: () => store.manifest,
  datasetVersion: () => store.datasetVersion,
  onNewSelectionKey: () => {
    hasManualZoomOverride = false;
    windowPreset.value = chartPrefs.defaults.candleWindow;
  },
  onClearChart: () => chart?.clear(),
  onDataLoaded: (sameView, nextLen, prevLen) => updateViewportForData(sameView, nextLen, prevLen),
  onRender: () => renderUnifiedChart()
});

const {
  notesDrawerOpen,
  chartNotes,
  newNoteTag,
  newNoteContent,
  savingNote,
  loadChartNotes,
  openNotesDrawer,
  submitChartNote,
  deleteChartNote,
  invalidateNoteRequests
} = useChartNotes({
  apiOnline: () => store.apiOnline,
  symbol: () => store.selectedChartSymbol,
  timeframe: () => store.selectedChartTf,
  noteScope,
  chartBatchCurrent,
  anchorBar: () => pinnedBar.value || latestBar.value,
  onChanged: () => renderUnifiedChart()
});

usePolling(() => {
  feedClock.value = Date.now();
  if (chartRefreshWarning.value && !hasPendingRequest()) void loadChartData();
}, 5_000, { immediate: false });
usePolling(() => {
  if (store.apiOnline && document.visibilityState !== 'hidden') return store.refreshCalendarEvents();
}, 60_000, { immediate: false });

const diagnosisRequests = createLatestRequestGuard();
const chartCutoff = computed(() => {
  const n = store.manifest?.updatedAtUtcMs ?? store.manifest?.createdAtUtcMs;
  return typeof n === 'number' && Number.isSafeInteger(n) && n > 0 && chartBatchCurrent.value ? n : 0;
});
const shownStudyLevels = computed(() => readStudyLevels(payload.value?.referenceLevels, chartCutoff.value)
  .filter(level => levelGroups[level.group]));
const patternMarks = computed(() => {
  const categories = PATTERN_CATEGORIES.filter((key) => patternGroups[key]);
  if (!chartCutoff.value || !categories.length || cleanChart.value) return [];
  const minutes: Record<string, number> = { MICRO: 1, M5: 5, M10: 10, M15: 15, M30: 30, H1: 60, H4: 240, D1: 1440 };
  return analyzePriceAction(bars.value.slice(-2000), {
    categories,
    asOfUtcMs: chartCutoff.value,
    maxGapMs: (minutes[store.selectedChartTf] ?? 1) * 60_000 * 2
  });
});
const trendStudies = computed(() => {
  if (!chartCutoff.value || cleanChart.value || (!trendLineStudy.value && !keltnerStudy.value)) return [];
  const minutes: Record<string, number> = { MICRO: 1, M5: 5, M10: 10, M15: 15, M30: 30, H1: 60, H4: 240, D1: 1440 };
  return trendStudyLayers(bars.value, chartCutoff.value, (minutes[store.selectedChartTf] ?? 1) * 120_000);
});
const confluenceDetails = computed(() => {
  const data = payload.value?.keyLevels;
  if (!chartCutoff.value || !Number.isSafeInteger(data?.utcMs) || (data?.utcMs ?? 0) > chartCutoff.value
      || !Array.isArray(data?.confluenceZones)) return [];
  return data.confluenceZones
    .slice(0, 6)
    .filter((zone) => Number.isFinite(zone.centerPrice))
    .map((zone) => `${formatP(zone.centerPrice)}：${typeof zone.summary === 'string' ? zone.summary.slice(0, 120) : '已聚合关键价位'}`);
});

const bars = computed<ChartBarItem[]>(() => payload.value?.bars || []);
const currentIndicatorPrefs = computed<ChartIndicatorPrefs>(() => {
  const visible = Math.max(1, zoomEndIdx.value - zoomStartIdx.value + 1);
  const closest = CANDLE_WINDOW_OPTIONS
    .filter(option => option.value !== 0)
    .reduce((best, option) => Math.abs(option.value - visible) < Math.abs(best.value - visible) ? option : best);
  return {
    overlays: { ...overlays },
    subMode: subMode.value,
    candleWindow: windowPreset.value ?? (visible >= bars.value.length ? 0 : closest.value),
  };
});
const vpData = computed<ChartVpData | null>(() => payload.value?.volumeProfile || null);
const keyLevelsData = computed<KeyLevelsSnapshotDto | null>(() => payload.value?.keyLevels || null);
const selectedProfile = computed(() => {
  if (!chartCutoff.value || profileScope.value === 'none' || !bars.value.length) return null;
  let fromIndex = zoomStartIdx.value, toIndexExclusive = zoomEndIdx.value + 1;
  if (profileScope.value === 'selected') {
    const a = bars.value.findIndex((b) => b.t === profileFrom.value), b = bars.value.findIndex((b) => b.t === profileTo.value);
    if (a < 0 || b < 0) return null;
    fromIndex = Math.min(a, b); toIndexExclusive = Math.max(a, b) + 1;
  }
  return rangeVolumeProfile(bars.value, { fromIndex, toIndexExclusive }, chartCutoff.value, weightBasis.value);
});
const selectedVwap = computed(() => vwapAnchorKind.value === 'none' || chartCutoff.value === 0 ? null
  : anchoredVwap(bars.value, { kind: vwapAnchorKind.value, utcMs: manualVwapAt.value }, chartCutoff.value, weightBasis.value));
const selectedActivity = computed(() => showActivity.value && chartCutoff.value
  ? activityRatio(bars.value, chartCutoff.value, weightBasis.value) : null);
watch([selectedProfile, selectedVwap], () => { if (chart && !cleanChart.value) void nextTick(renderUnifiedChart); });
watch(() => [noteScope.value, chartSlice.value], () => { profileFrom.value = profileTo.value = manualVwapAt.value = undefined; });

const priceDecimals = computed(() => {
  const symMeta = (store.manifest?.symbols || []).find((s) => s.symbol === store.selectedChartSymbol);
  if (symMeta?.pipSize != null) {
    if (symMeta.pipSize >= 0.1) return 2;
    if (symMeta.pipSize >= 0.01) return 3;
    return 5;
  }
  const c = bars.value[bars.value.length - 1]?.c ?? 1;
  return c > 50 ? 2 : 5;
});

const latestBar = computed(() => (bars.value.length ? bars.value[bars.value.length - 1] : null));
const firstBar = computed(() => (bars.value.length ? bars.value[0] : null));

const priceChangePct = computed(() => {
  const open = firstBar.value?.o;
  const close = latestBar.value?.c;
  if (!Number.isFinite(open) || open <= 0 || !Number.isFinite(close)) return null;
  const pct = ((close - open) / open) * 100;
  return Number.isFinite(pct) ? pct : null;
});
const priceChangeClass = computed(() => priceChangePct.value == null ? '' : priceChangePct.value >= 0 ? 'up' : 'down');
const loadedRange = computed(() => {
  const start = firstBar.value?.t;
  const end = latestBar.value?.t;
  if (!Number.isFinite(start) || !Number.isFinite(end) || start <= 0 || end < start) return '';
  const format = (ms: number) => new Date(ms + 8 * 3600_000).toISOString().replace('T', ' ').slice(0, 16);
  if (!Number.isFinite(new Date(end + 8 * 3600_000).valueOf())) return '';
  return start === end ? format(start) + ' BJT' : format(start) + ' 至 ' + format(end) + ' BJT';
});

const sessionHigh = computed(() => {
  if (!bars.value.length) return null;
  let hi = -Infinity;
  for (const b of bars.value) if (b.h > hi) hi = b.h;
  return hi;
});

const sessionLow = computed(() => {
  if (!bars.value.length) return null;
  let lo = Infinity;
  for (const b of bars.value) if (b.l < lo) lo = b.l;
  return lo;
});

const liveSnap = computed(() => chartBatchCurrent.value && store.matrixData?.runId === publication.value
  ? store.matrixData?.latestBySymbol?.[store.selectedChartSymbol] || null : null);

const displayIdx = computed(() => {
  if (!bars.value.length) return -1;
  if (hoverIdx.value >= 0 && hoverIdx.value < bars.value.length) return hoverIdx.value;
  if (selectedBarIdx.value >= 0 && selectedBarIdx.value < bars.value.length) return selectedBarIdx.value;
  return bars.value.length - 1;
});

const displayBar = computed(() => (displayIdx.value >= 0 ? bars.value[displayIdx.value] : null));
const pinnedBar = computed(() =>
  selectedBarIdx.value >= 0 && selectedBarIdx.value < bars.value.length ? bars.value[selectedBarIdx.value] : null
);

const diagnosisScope = computed(() => chartBatchCurrent.value
  ? JSON.stringify([publication.value, noteScope.value, chartSlice.value, (pinnedBar.value || latestBar.value)?.t]) : '');

const chartHeight = computed(() => (isFullscreen.value ? 'calc(100vh - 188px)' : 'calc(100vh - 245px)'));

const formatP = (v: number) => formatPrice(v, priceDecimals.value);
const rsiColor = (v: number | undefined) => resolveRsiColor(v, pal.value);
const alignColor = (v: number | undefined) => resolveAlignColor(v, pal.value);

function selectTf(tf: string) {
  if (store.selectedChartTf === tf) return;
  store.selectedChartTf = tf;
}

function applyShortStudy() {
  hasManualIndicatorOverride = true;
  hasManualZoomOverride = true;
  cleanChart.value = false;
  for (const item of OVERLAY_ITEMS) overlays[item.key] = false;
  levelGroups.day = levelGroups.session = true;
  levelGroups.week = false;
  subMode.value = 'ATR';
  applyWindowCount(60);
  renderUnifiedChart();
}
watch([levelGroups, patternGroups, trendLineStudy, keltnerStudy], () => { void nextTick(renderUnifiedChart); }, {deep: true});

function toggleCleanChart() {
  cleanChart.value = !cleanChart.value;
  renderUnifiedChart();
}

function toggleOverlay(which: OverlayKey) {
  hasManualIndicatorOverride = true;
  overlays[which] = !overlays[which];
  renderUnifiedChart();
}

function selectSubMode(mode: SubMode) {
  hasManualIndicatorOverride = true;
  subMode.value = mode;
  renderUnifiedChart();
}

function applyIndicators(prefs: ChartIndicatorPrefs) {
  Object.assign(overlays, prefs.overlays);
  subMode.value = prefs.subMode;
}

function applyPreset(prefs: ChartIndicatorPrefs) {
  hasManualIndicatorOverride = true;
  cleanChart.value = false;
  applyIndicators(prefs);
  applyWindowCount(prefs.candleWindow);
  renderUnifiedChart();
}

function clearAllIndicators() {
  hasManualIndicatorOverride = true;
  cleanChart.value = false;
  for (const item of OVERLAY_ITEMS) overlays[item.key] = false;
  subMode.value = 'NONE';
  renderUnifiedChart();
}

async function handleDeletePreset(id: string) {
  const res = await chartPrefs.deletePreset(id);
  if (res.savedToServer) {
    ElMessage.success('模板已删除');
  } else {
    ElMessage.error(res.error || '删除模板失败');
  }
}

function applySavedDefaults(prefs: ChartIndicatorPrefs) {
  hasManualIndicatorOverride = true;
  hasManualZoomOverride = true;
  applyIndicators(prefs);
  applyWindowCount(prefs.candleWindow);
  renderUnifiedChart();
}

function toggleFullscreen() {
  isFullscreen.value = !isFullscreen.value;
  nextTick(() => chart?.resize());
}

function setViewport(start: number, end: number, n: number) {
  zoomStartIdx.value = start;
  zoomEndIdx.value = end;
  pinnedToRight = end >= n - 2;
}

function setPresetViewport(count: CandleWindow, n: number) {
  setViewport(count === 0 ? 0 : Math.max(0, n - count), Math.max(0, n - 1), n);
}

function applyWindowCount(count: CandleWindow) {
  windowPreset.value = count;
  if (!bars.value.length) return;
  setPresetViewport(count, bars.value.length);
  chart?.dispatchAction({
    type: 'dataZoom', startValue: zoomStartIdx.value, endValue: zoomEndIdx.value
  }, { silent: true });
}

function selectWindowCount(count: CandleWindow) {
  hasManualZoomOverride = true;
  applyWindowCount(count);
}

function resetView() {
  selectWindowCount(chartPrefs.defaults.candleWindow);
}

function updateViewportForData(sameView: boolean, n: number, previousSize: number) {
  if (!n) return;
  if (windowPreset.value !== null) {
    setPresetViewport(windowPreset.value, n);
  } else if (pinnedToRight) {
    setViewport(Math.max(0, n - 1 - (zoomEndIdx.value - zoomStartIdx.value)), n - 1, n);
  } else {
    setViewport(Math.min(zoomStartIdx.value, n - 1), Math.min(zoomEndIdx.value, n - 1), n);
  }
  if (!sameView || selectedBarIdx.value < 0 || selectedBarIdx.value >= previousSize - 1
      || selectedBarIdx.value >= n) selectedBarIdx.value = n - 1;
}

const RIBBON_TFS = ['M15', 'H1', 'H4'] as const;

const ribbonBlocksByTf = computed<Record<string, ChartRibbonBlock[]>>(() => {
  if (!visibleOverlays.value.ribbon) return {};
  const list = bars.value;
  const ribbonMap = payload.value?.higherTfRibbon;
  if (!list.length || !ribbonMap) return {};
  const iStart = Math.max(0, Math.min(list.length - 1, zoomStartIdx.value));
  const iEnd = Math.max(iStart, Math.min(list.length - 1, zoomEndIdx.value));
  const tMin = list[iStart].t;
  const tMax = Math.max(list[iEnd].ct || list[iEnd].t + 60000, tMin + 1);
  const span = tMax - tMin;
  const out: Record<string, ChartRibbonBlock[]> = {};
  for (const htf of RIBBON_TFS) {
    const segs = ribbonMap[htf];
    if (!segs?.length) {
      out[htf] = [];
      continue;
    }
    out[htf] = segs
      .filter((s) => s.endUtcMs >= tMin && s.startUtcMs <= tMax)
      .map((s) => {
        const l = Math.max(0, ((s.startUtcMs - tMin) / span) * 100);
        const r = Math.min(100, ((s.endUtcMs - tMin) / span) * 100);
        return { ...s, leftPct: l, widthPct: Math.max(0.4, r - l) };
      })
      .filter((b) => b.widthPct > 0);
  }
  return out;
});

async function runOnDemandDiagnose() {
  const list = bars.value;
  if (!list.length || !chartBatchCurrent.value) return;
  const scope = diagnosisScope.value;
  const current = diagnosisRequests.begin();
  const isCurrent = () => current() && scope === diagnosisScope.value;
  const idx = selectedBarIdx.value >= 0 && selectedBarIdx.value < list.length
    ? selectedBarIdx.value : list.length - 1;
  const b = list[idx];
  diagnosing.value = true;
  try {
    const result = await apiRequest('/ai/diagnose', 'POST', {
      symbol: store.selectedChartSymbol,
      timeframe: store.selectedChartTf,
      utcTimestampMs: b.ct || b.t,
      alpharsix: b.alpharsix,
      direction: b.dir,
      confidence: b.conf,
      closePrice: b.c,
      spreadPips: liveSnap.value?.spreadPips ?? 1.5,
      atrRatio: b.atrRatio,
      volPercentile: b.volPct,
      efficiencyRatio: b.er,
      rangePosition: b.pos,
      adx: b.adx,
      choppinessIndex: b.chop,
      extraScore: b.extra,
      executionHaltActive: !!b.halt,
      intradayAlignmentScore: liveSnap.value?.intradayAlignmentScore ?? 0,
      macroAlignmentScore: liveSnap.value?.macroAlignmentScore ?? 0,
      overallAlignmentScore: liveSnap.value?.overallAlignmentScore ?? 0
    }) as ChartDiagResult;
    if (!isCurrent()) return;
    diagResult.value = result;
    ElMessage.success(`已完成 ${store.selectedChartSymbol} ${tfLabel(store.selectedChartTf)} (${formatBjt(b.t)} BJT) AI 诊断`);
  } catch (e: unknown) {
    if (isCurrent()) ElMessage.error(`按需诊断失败: ${toChartErrorMessage(e)}`);
  } finally {
    if (isCurrent()) diagnosing.value = false;
  }
}

function renderUnifiedChart() {
  if (!chartRef.value || !payload.value) return;
  if (!chart) {
    chart = echarts.init(chartRef.value, undefined, { renderer: 'canvas' });

    chart.on('datazoom', (rawEvt: unknown) => {
      const n = bars.value.length;
      if (!n) return;
      const evt = (rawEvt || {}) as ChartDataZoomEvent;
      const batch = evt.batch?.[0] ?? evt;
      let sIdx = zoomStartIdx.value;
      let eIdx = zoomEndIdx.value;
      if (batch.startValue != null && batch.endValue != null) {
        sIdx = Math.max(0, Math.floor(batch.startValue));
        eIdx = Math.min(n - 1, Math.ceil(batch.endValue));
      } else if (batch.start != null && batch.end != null) {
        sIdx = Math.max(0, Math.floor((batch.start / 100) * (n - 1)));
        eIdx = Math.min(n - 1, Math.ceil((batch.end / 100) * (n - 1)));
      }
      if (!Number.isFinite(sIdx) || !Number.isFinite(eIdx) || eIdx < sIdx) return;
      hasManualZoomOverride = true;
      windowPreset.value = null;
      setViewport(sIdx, eIdx, n);
    });

    chart.on('updateAxisPointer', (rawEvt: unknown) => {
      const evt = rawEvt as ChartAxisPointerEvent | undefined;
      const axInfo = evt?.axesInfo?.[0];
      if (!axInfo || typeof axInfo.value !== 'number') return;
      scheduleHoverUpdate(axInfo.value);
    });

    chart.getZr().on('globalout', () => {
      scheduleHoverUpdate(-1);
    });

    chart.getZr().on('click', (event) => {
      if (drawingCapture.value) {
        if (!chartBatchCurrent.value || cleanChart.value || workspace.value !== 'candles' || !chart) return;
        const pixel = [event.offsetX, event.offsetY];
        if (!chart.containPixel({ gridIndex: 0 }, pixel)) return;
        const x = Number(chart.convertFromPixel({ xAxisIndex: 0 }, event.offsetX));
        const price = Number(chart.convertFromPixel({ yAxisIndex: 0 }, event.offsetY));
        const timeMs = bars.value[Math.round(x)]?.t;
        if (Number.isSafeInteger(timeMs) && Number.isFinite(price) && price > 0) {
          studyToolsPanelRef.value?.addDrawingPoint({ timeMs, price: Number(price.toFixed(priceDecimals.value)) });
        }
        return;
      }
      if (!pickingAlertPrice.value || !chartBatchCurrent.value || !chart) return;
      if (!chart.containPixel({ gridIndex: 0 }, [event.offsetX, event.offsetY])) return;
      const price = Number(chart.convertFromPixel({ yAxisIndex: 0 }, event.offsetY));
      if (!Number.isFinite(price) || price <= 0) return;
      pickingAlertPrice.value = false;
      customAlertDialog.value?.open({
        symbol: store.selectedChartSymbol,
        timeframe: store.selectedChartTf,
        threshold: Number(price.toFixed(priceDecimals.value)),
        conditionType: price >= (latestBar.value?.c ?? 0) ? 'PRICE_ABOVE' : 'PRICE_BELOW'
      });
    });

    chart.on('click', (rawParams: unknown) => {
      const params = rawParams as ChartClickEvent | undefined;
      if (params && typeof params.dataIndex === 'number') {
        selectedBarIdx.value = params.dataIndex;
      }
    });
  }

  const list = bars.value;
  if (!list.length) {
    chart.clear();
    return;
  }

  chart.setOption(
    buildUnifiedChartOption({
      symbol: store.selectedChartSymbol,
      bars: list,
      payload: payload.value,
      palette: pal.value,
      isDarkCanvas: themeStore.chartCanvasDark,
      priceDecimals: priceDecimals.value,
      cleanChart: cleanChart.value,
      chartBatchCurrent: chartBatchCurrent.value,
      visibleOverlays: visibleOverlays.value,
      subMode: subMode.value,
      zoomStartIdx: zoomStartIdx.value,
      zoomEndIdx: zoomEndIdx.value,
      vpData: vpData.value,
      keyLevelsData: keyLevelsData.value,
      chartNotes: chartNotes.value,
      patternMarks: patternMarks.value,
      shownStudyLevels: shownStudyLevels.value,
      drawings: drawings.value,
      selectedVwap: selectedVwap.value,
      selectedProfile: selectedProfile.value,
      trendStudies: trendStudies.value,
      trendLineStudy: trendLineStudy.value,
      keltnerStudy: keltnerStudy.value,
      calendarMarkers: calendarMarkers.value,
      formatP
    }),
    true
  );
}

let resizeRafId: number | null = null;
let hoverRafId: number | null = null;
let pendingHoverIdx: number | null = null;

function cancelHoverRaf() {
  if (hoverRafId !== null && typeof cancelAnimationFrame !== 'undefined') {
    cancelAnimationFrame(hoverRafId);
  }
  hoverRafId = null;
  pendingHoverIdx = null;
}

function scheduleHoverUpdate(nextIdx: number) {
  if (typeof requestAnimationFrame === 'undefined') {
    if (hoverIdx.value !== nextIdx) hoverIdx.value = nextIdx;
    return;
  }
  pendingHoverIdx = nextIdx;
  if (hoverRafId !== null) return;
  hoverRafId = requestAnimationFrame(() => {
    hoverRafId = null;
    if (pendingHoverIdx !== null && hoverIdx.value !== pendingHoverIdx) {
      hoverIdx.value = pendingHoverIdx;
    }
    pendingHoverIdx = null;
  });
}

const onResize = () => {
  if (typeof requestAnimationFrame === 'undefined') {
    chart?.resize();
    return;
  }
  if (resizeRafId !== null) return;
  resizeRafId = requestAnimationFrame(() => {
    resizeRafId = null;
    chart?.resize();
  });
};

const onKeyDown = (e: KeyboardEvent) => {
  if (e.key === 'Escape' && isFullscreen.value) {
    isFullscreen.value = false;
    nextTick(() => chart?.resize());
  }
};

watch(() => [store.datasetVersion, noteScope.value], () => { void loadChartData(); });
watch(() => [noteScope.value, chartSlice.value], () => {
  pickingAlertPrice.value = false;
  hoverIdx.value = -1;
});
watch(chartBatchCurrent, current => { if (!current) pickingAlertPrice.value = false; });
watch(diagnosisScope, () => {
  diagnosisRequests.invalidate();
  diagResult.value = null;
  diagnosing.value = false;
}, { flush: 'sync' });

const calendarMarkers = computed<ChartCalendarMarker[]>(() => {
  const list = bars.value;
  if (!visibleOverlays.value.calendar || !list.length) return [];
  const tMin = list[0].t;
  const last = list[list.length - 1];
  return ((store.calendarEvents || []) as Array<ChartCalendarMarker & { affectedSymbols?: string[]; eventId?: string }>)
    .filter((event) =>
      event.affectedSymbols?.includes(store.selectedChartSymbol)
      && event.eventUtcMs >= tMin && event.eventUtcMs <= (last.ct ?? last.t)
    )
    .slice(0, 24);
});
const calendarMarkersKey = computed(() => {
  const list = calendarMarkers.value as Array<ChartCalendarMarker & { eventId?: string }>;
  if (!list.length) return '';
  let key = `${list.length}`;
  for (let i = 0; i < list.length; i++) {
    const event = list[i];
    key += `|${event.eventId ?? ''}:${event.eventUtcMs ?? ''}:${event.importance ?? ''}:${event.category ?? ''}:${event.eventName ?? ''}:${event.actual ?? ''}`;
  }
  return key;
});
watch(calendarMarkersKey, () => {
  if (chart && visibleOverlays.value.calendar) renderUnifiedChart();
});

watch(() => themeStore.chartCanvasDark, () => {
  renderUnifiedChart();
});

let mounted = false;
async function loadInitialChartDefaults() {
  const loaded = await chartPrefs.loadFromServer();
  if (!loaded || !mounted) return;
  if (!hasManualIndicatorOverride) applyIndicators(chartPrefs.defaults);
  if (!hasManualZoomOverride) applyWindowCount(chartPrefs.defaults.candleWindow);
  renderUnifiedChart();
}

onMounted(() => {
  mounted = true;
  window.addEventListener('resize', onResize);
  window.addEventListener('keydown', onKeyDown);
  void loadChartData();
  void loadInitialChartDefaults();
  void loadChartNotes();
});

onActivated(() => {
  void nextTick(() => chart?.resize());
});

onDeactivated(() => {
  cancelHoverRaf();
});

onUnmounted(() => {
  mounted = false;
  cancelHoverRaf();
  if (resizeRafId !== null && typeof cancelAnimationFrame !== 'undefined') {
    cancelAnimationFrame(resizeRafId);
    resizeRafId = null;
  }
  cancelChartRequest();
  invalidateNoteRequests();
  diagnosisRequests.invalidate();
  window.removeEventListener('resize', onResize);
  window.removeEventListener('keydown', onKeyDown);
  chart?.dispose();
});
</script>

<style scoped>
.chart-terminal {
  --ct-bg: #08080a;
  --ct-bar: #121214;
  --ct-surface: rgba(255, 255, 255, 0.06);
  --ct-surface-hover: rgba(255, 255, 255, 0.11);
  --ct-border: rgba(255, 255, 255, 0.09);
  --ct-text: #f5f5f7;
  --ct-muted: #8e8e93;
  --ct-dim: #d1d1d6;
  --ct-up: #30d158;
  --ct-down: #ff453a;
  --ct-up-bg: rgba(48, 209, 88, 0.15);
  --ct-down-bg: rgba(255, 69, 58, 0.15);
  --ct-accent: #0a84ff;
  --ct-accent-bg: rgba(10, 132, 255, 0.18);
  --ct-accent-border: rgba(10, 132, 255, 0.42);
  --ct-gold: #ffd60a;
  --ct-gold-bg: rgba(255, 214, 10, 0.14);
  --ct-gold-border: rgba(255, 214, 10, 0.38);
  --ct-hud-bg: rgba(14, 14, 16, 0.68);
  display: flex;
  flex-direction: column;
}

.chart-terminal.canvas-light {
  --ct-bg: #ffffff;
  --ct-bar: #fbfbfd;
  --ct-surface: rgba(0, 0, 0, 0.045);
  --ct-surface-hover: rgba(0, 0, 0, 0.085);
  --ct-border: rgba(0, 0, 0, 0.08);
  --ct-text: #1d1d1f;
  --ct-muted: #6e6e73;
  --ct-dim: #3a3a3c;
  --ct-up: #24a148;
  --ct-down: #e03126;
  --ct-up-bg: rgba(52, 199, 89, 0.14);
  --ct-down-bg: rgba(255, 59, 48, 0.12);
  --ct-accent: #007aff;
  --ct-accent-bg: rgba(0, 122, 255, 0.12);
  --ct-accent-border: rgba(0, 122, 255, 0.32);
  --ct-gold: #b47b00;
  --ct-gold-bg: rgba(255, 149, 0, 0.13);
  --ct-gold-border: rgba(217, 119, 6, 0.34);
  --ct-hud-bg: rgba(255, 255, 255, 0.78);
}

.chart-workspace-tabs { display: flex; flex-wrap: wrap; gap: 6px; margin-block: 8px; }
.chart-workspace-tabs .active { outline: 1px solid var(--ct-accent); }
.terminal-shell {
  display: flex;
  flex-direction: column;
  background: var(--ct-bg);
  border: 1px solid var(--ct-border);
  border-radius: 14px;
  overflow: hidden;
  box-shadow: var(--shadow-card);
}

.terminal-shell :deep(.el-select__wrapper) {
  background: var(--ct-surface) !important;
  box-shadow: 0 0 0 1px var(--ct-border) inset !important;
  color: var(--ct-text) !important;
}

.terminal-shell :deep(.el-select__selected-item) {
  color: var(--ct-text) !important;
}

.chart-terminal.fullscreen {
  position: fixed;
  inset: 0;
  z-index: 2000;
  background: var(--ct-bg);
}

.chart-terminal.fullscreen .terminal-shell {
  border-radius: 0;
  border: none;
  height: 100%;
}

.chart-refresh { display: flex; align-items: center; gap: 8px; }
.chart-refresh .range-btn { flex-shrink: 0; }

.ct-btn {
  height: 26px;
  padding: 0 10px;
  border-radius: 7px;
  background: var(--ct-surface);
  border: 1px solid var(--ct-border);
  color: var(--ct-dim);
  font-size: 11.5px;
  font-weight: 500;
  cursor: pointer;
  transition: all 0.14s ease;
}
.ct-btn:hover {
  background: var(--ct-surface-hover);
  color: var(--ct-text);
}

.range-btn {
  background: var(--ct-surface);
  border: 1px solid var(--ct-border);
  color: var(--ct-muted);
  font-size: 11px;
  padding: 3px 8px;
  border-radius: 7px;
  cursor: pointer;
  transition: all 0.14s ease;
}
.range-btn:hover { color: var(--ct-text); background: var(--ct-surface-hover); }

.diag-banner {
  padding: 11px 14px;
  background: var(--tint-purple);
  border-bottom: 1px solid var(--tint-purple-border);
  color: var(--ct-text);
}
.diag-top { display: flex; justify-content: space-between; align-items: center; }
.diag-meta { margin-left: 8px; color: var(--ct-muted); font-size: 11.5px; }
.diag-reason { margin-top: 6px; font-size: 12.5px; color: var(--ct-dim); line-height: 1.5; }
.diag-tags { margin-top: 6px; display: flex; gap: 6px; flex-wrap: wrap; align-items: center; }
.diag-pattern-pill {
  font-size: 11px;
  font-weight: 600;
  padding: 2px 8px;
  border-radius: 6px;
  background: var(--tint-purple);
  border: 1px solid var(--tint-purple-border);
  color: var(--apple-purple);
}
.diag-foot { font-size: 11px; color: var(--ct-muted); margin-left: auto; }

.canvas-shell {
  position: relative;
  background: var(--ct-bg);
  width: 100%;
  contain: layout style;
}

.ribbon-strip {
  padding: 7px 76px 5px 12px;
  background: var(--ct-bg);
  border-bottom: 1px solid var(--ct-border);
}
.ribbon-rows { display: flex; flex-direction: column; gap: 3px; }
.ribbon-row { display: flex; align-items: center; gap: 8px; }
.ribbon-tf { width: 28px; font-size: 10.5px; color: var(--ct-muted); font-weight: 600; }
.ribbon-track {
  position: relative;
  flex: 1;
  height: 7px;
  background: var(--ct-surface);
  border-radius: 999px;
  overflow: hidden;
}
.ribbon-seg { position: absolute; top: 0; bottom: 0; opacity: 0.88; }

.echarts-host {
  width: 100%;
  min-height: 520px;
  background: var(--ct-bg);
  contain: layout style;
}
</style>
