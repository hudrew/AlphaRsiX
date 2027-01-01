<template>
  <div class="page-section">
    <el-card shadow="never">
      <div class="toolbar">
        <div class="tool-grp">
          <span class="lbl">评估品种</span>
          <el-select v-model="store.selectedScoreSymbol" size="small" style="width: 120px" @change="loadMetrics">
            <el-option v-for="s in store.activeSymbols" :key="s" :label="s" :value="s" />
          </el-select>
        </div>
        <div class="tool-grp">
          <span class="lbl">评估周期</span>
          <el-select v-model="store.selectedScoreTf" size="small" style="width: 120px" @change="loadMetrics">
            <el-option v-for="tf in TFS" :key="tf" :label="tfLabel(tf)" :value="tf" />
          </el-select>
        </div>
        <el-button size="small" @click="store.openReport('active', store.selectedScoreSymbol)">查看该品种 Markdown 报告</el-button>
        <el-radio-group v-model="activeTab" size="small">
          <el-radio-button value="overview">评估与红线</el-radio-button>
          <el-radio-button value="walkforward">滚动验证</el-radio-button>
        </el-radio-group>
        <el-tag
          v-if="m"
          size="default"
          effect="dark"
          :type="m.diagnosticOnly ? 'info' : (m.allGatesPassed ? 'success' : 'danger')"
          style="margin-left: auto"
        >
          {{ m.diagnosticOnly ? `L3 宏观诊断 (n=${m.sampleCount})` : (m.allGatesPassed ? `研究指标通过 (n=${m.sampleCount})` : `研究指标待调优 (n=${m.sampleCount})`) }}
        </el-tag>
      </div>
    </el-card>

    <template v-if="activeTab === 'overview'">
    <ForecastAccuracyPanel />
    <el-alert v-if="m" type="warning" :closable="false" show-icon title="实盘验收：未验证"
      :description="productionEvidenceReason" />

    <div v-if="m" class="kpi-grid">
      <div class="kpi-box">
        <div class="kpi-label">形态精度：TREND / CHOP</div>
        <div class="kpi-val">{{ (m.trendPrecision * 100).toFixed(1) }}% / {{ (m.chopPrecision * 100).toFixed(1) }}%</div>
        <div class="kpi-sub" v-if="Number.isFinite(m.directionalTrendPrecision)">
          TREND 方向对齐：{{ (m.directionalTrendPrecision * 100).toFixed(1) }}%
          ({{ m.directionalTrendHits }}/{{ m.directionalTrendPredictions }})
        </div>
        <div v-else class="kpi-sub">TREND 方向对齐：暂无可评分样本</div>
        <div class="kpi-sub">反方向误报: {{ (m.trendOppFalseRate * 100).toFixed(1) }}% / {{ (m.chopOppFalseRate * 100).toFixed(1) }}%</div>
      </div>
      <div class="kpi-box">
        <div class="kpi-label">前瞻方向分离度 Δ_TC</div>
        <div class="kpi-val" :style="{ color: m.separation.deltaTcAtr > 0 ? 'var(--apple-green)' : 'var(--apple-red)' }">
          {{ m.separation.deltaTcAtr >= 0 ? '+' : '' }}{{ m.separation.deltaTcAtr.toFixed(3) }} ATR
        </div>
        <div v-if="m.separation.returnInference" class="kpi-sub">
          n={{ m.separation.returnInference.rawA + m.separation.returnInference.rawB }}
          · n_eff={{ m.separation.returnInference.effectiveA + m.separation.returnInference.effectiveB }}
          <span v-if="m.separation.returnInference.effectiveA >= 2 && m.separation.returnInference.effectiveB >= 2">
            · Welch p={{ m.separation.deltaTcPValue.toFixed(4) }}
          </span>
          <span v-else> · 独立样本不足</span>
        </div>
        <div v-else class="kpi-sub">旧报告未计算非重叠样本显著性</div>
      </div>
      <div class="kpi-box">
        <div class="kpi-label">识别滞后 &amp; 翻转平稳度</div>
        <div class="kpi-val">{{ m.trendEpisodes.meanLag.toFixed(2) }} {{ store.selectedScoreTf === 'MICRO' ? 's' : 'bar' }}</div>
        <div class="kpi-sub">P90: {{ m.trendEpisodes.p90Lag.toFixed(1) }} · 翻转率: {{ m.flipRate.toFixed(2) }}</div>
      </div>
      <div class="kpi-box">
        <div class="kpi-label">常态滑点净期望 (Quant vs AI)</div>
        <div class="kpi-val">
          ${{ m.quantSignalProbe.fixedNormal.netExpectancyUsd.toFixed(2) }}
          <span class="ai-sub-val">/ ${{ m.aiSignalProbe.fixedNormal.netExpectancyUsd.toFixed(2) }}</span>
        </div>
        <div class="kpi-sub">
          Quant PF={{ m.quantSignalProbe.fixedNormal.profitFactor.toFixed(2) }} ({{ m.quantSignalProbe.fixedNormal.trades }}笔) ·
          AI PF={{ m.aiSignalProbe.fixedNormal.profitFactor.toFixed(2) }}
        </div>
      </div>
    </div>

    <div class="grid-2">
      <el-card shadow="never">
        <template #header><span class="card-hdr-title">5×5 形态混淆矩阵热力图 (ECharts OOS)</span></template>
        <div ref="cmChartRef" style="width: 100%; height: 270px" />
      </el-card>
      <el-card shadow="never">
        <template #header><span class="card-hdr-title">前瞻方向分离度 Δ_TC 与 H1 共振增益</span></template>
        <div ref="sepChartRef" style="width: 100%; height: 270px" />
      </el-card>
    </div>

    <div v-if="m" class="grid-2">
      <el-card shadow="never">
        <template #header><span class="card-hdr-title">三档滑点标准信号净期望 &amp; Quant vs Quant+AI A/B 对比</span></template>
        <el-table :data="slippageRows" size="small" stripe>
          <el-table-column prop="name" label="评估组 / 滑点档位" min-width="190" />
          <el-table-column prop="trades" label="笔数" width="65" />
          <el-table-column prop="winRate" label="胜率" width="75" />
          <el-table-column prop="exp" label="净期望($/手)" width="105" />
          <el-table-column prop="pf" label="PF" width="65" />
        </el-table>
      </el-card>

      <el-card shadow="never">
        <template #header><span class="card-hdr-title">UTC 四大盘口切片与验收红线清单</span></template>
        <div ref="sessChartRef" style="width: 100%; height: 155px; margin-bottom: 10px" />
        <div class="gate-list">
          <div v-for="g in m.gates" :key="g.name" class="gate-row">
            <div>
              <el-tag :type="g.passed ? 'success' : 'danger'" size="small" effect="dark" style="margin-right: 6px">
                {{ g.passed ? 'PASS' : 'FAIL' }}
              </el-tag>
              <b>{{ g.name }}</b>
              <div class="gate-meta">实测: {{ g.actual }}</div>
            </div>
            <span class="gate-meta">标准: {{ g.threshold }}</span>
          </div>
        </div>
      </el-card>
    </div>
    </template>

    <!-- F4: CHRONOLOGICAL ROLLING WALK-FORWARD VALIDATION -->
    <el-card v-else shadow="never">
      <template #header>
        <div class="card-hdr" style="flex-wrap: wrap; gap: 8px">
          <div style="display: flex; align-items: center; gap: 8px">
            <span class="card-hdr-title">滚动 Walk-Forward 时间一致性验证（F4 · 拒绝单次切分偶然过拟合）</span>
            <el-tag
              v-if="wfResult?.stabilityRating"
              size="small"
              effect="dark"
              :type="wfResult.stabilityRating === 'HIGH_STABILITY' ? 'success' : (wfResult.stabilityRating === 'MODERATE' ? 'warning' : 'danger')"
            >
              {{ wfResult.stabilityRating }} (正 Δ_TC {{ wfResult.positiveDeltaTcFolds }}/{{ wfResult.foldsRequested }} 折)
            </el-tag>
          </div>
          <div style="display: flex; align-items: center; gap: 8px">
            <el-select v-model="wfFolds" size="small" style="width: 95px">
              <el-option label="3 折" :value="3" />
              <el-option label="4 折" :value="4" />
              <el-option label="5 折" :value="5" />
            </el-select>
            <el-button size="small" type="primary" :loading="runningWf" @click="runWalkForward">
              运行当前品种/周期 Walk-Forward
            </el-button>
          </div>
        </div>
      </template>

      <div v-if="wfResult && (wfResult.folds || []).length > 0">
        <div ref="wfChartRef" style="width: 100%; height: 220px; margin-bottom: 10px" />
        <el-table :data="wfResult.folds" size="small" stripe>
          <el-table-column prop="label" label="时间折" width="85" />
          <el-table-column prop="sampleCount" label="样本数" width="85" align="center" />
          <el-table-column label="TREND / CHOP Prec" width="155" align="right">
            <template #default="{ row }"><span class="mono">{{ (row.trendPrecision * 100).toFixed(1) }}% / {{ (row.chopPrecision * 100).toFixed(1) }}%</span></template>
          </el-table-column>
          <el-table-column label="Δ_TC 分离度 (ATR)" width="145" align="right">
            <template #default="{ row }">
              <b class="mono" :style="{ color: row.deltaTcAtr > 0 ? 'var(--apple-green)' : 'var(--apple-red)' }">
                {{ row.deltaTcAtr >= 0 ? '+' : '' }}{{ row.deltaTcAtr.toFixed(3) }}
              </b>
            </template>
          </el-table-column>
          <el-table-column label="常态净期望 ($/手)" width="140" align="right">
            <template #default="{ row }"><span class="mono">${{ row.netExpectancyNormal.toFixed(2) }} (PF {{ row.profitFactor.toFixed(2) }})</span></template>
          </el-table-column>
          <el-table-column label="红线" width="90" align="center">
            <template #default="{ row }">
              <el-tag size="small" :type="row.allGatesPassed ? 'success' : 'warning'" effect="plain">{{ row.allGatesPassed ? '研究通过' : '待调优' }}</el-tag>
            </template>
          </el-table-column>
        </el-table>
      </div>
      <el-empty v-else description="点击右上角「运行当前品种/周期 Walk-Forward」，将历史数据按时间切分为多折验证跨周期稳定性" />
    </el-card>
  </div>
</template>

<script setup lang="ts">
import { reportClientIssue } from '@/utils/diagnostics';
import ForecastAccuracyPanel from '@/components/ForecastAccuracyPanel.vue';
import { ref, computed, watch, onMounted, nextTick } from 'vue';
import { useAlpharsixStore } from '@/stores/alpharsixStore';
import { useThemeStore } from '@/stores/themeStore';
import { getChartPalette } from '@/styles/chartTheme';
import { apiRequest, TFS, tfLabel, ALPHARSIX_CN } from '@/api/client';
import { useECharts } from '@/composables/useECharts';
import { useUrlTab } from '@/composables/useUrlTab';
import { ElMessage } from 'element-plus';

interface SignalProbeStats {
  trades: number;
  winRate: number;
  netExpectancyUsd: number;
  profitFactor: number;
}

interface SessionProbeEntry {
  netExpectancyUsd?: number;
}

interface ReturnInferenceStats {
  rawA: number;
  rawB: number;
  effectiveA: number;
  effectiveB: number;
}

interface ScorecardGateItem {
  name: string;
  passed: boolean;
  actual: string | number;
  threshold: string | number;
}

interface ScorecardOosMetrics {
  sampleCount: number;
  diagnosticOnly?: boolean;
  allGatesPassed?: boolean;
  trendPrecision: number;
  chopPrecision: number;
  directionalTrendPrecision: number;
  directionalTrendHits: number;
  directionalTrendPredictions: number;
  trendOppFalseRate: number;
  chopOppFalseRate: number;
  flipRate: number;
  trendEpisodes: { meanLag: number; p90Lag: number };
  separation: {
    trendMeanFwdReturnAtr: number;
    chopMeanFwdReturnAtr: number;
    deltaTcAtr: number;
    deltaTcPValue: number;
    alignedWithH1ReturnAtr: number;
    conflictWithH1ReturnAtr: number;
    returnInference?: ReturnInferenceStats;
  };
  quantSignalProbe: {
    fixedZero: SignalProbeStats;
    fixedNormal: SignalProbeStats;
    fixedStress: SignalProbeStats;
    barrierNormal: SignalProbeStats;
    sessions?: Record<string, SessionProbeEntry | undefined>;
  };
  aiSignalProbe: {
    fixedNormal: SignalProbeStats;
  };
  baseline: {
    unconditionalNormal: SignalProbeStats;
    staticActiveSessionNormal: SignalProbeStats;
  };
  confusionLabels?: string[];
  confusionMatrix?: number[][];
  gates?: ScorecardGateItem[];
}

interface WalkForwardFold {
  label: string;
  sampleCount: number;
  trendPrecision: number;
  chopPrecision: number;
  deltaTcAtr: number;
  netExpectancyNormal: number;
  profitFactor: number;
  allGatesPassed?: boolean;
}

interface WalkForwardResult {
  stabilityRating?: string;
  positiveDeltaTcFolds?: number;
  foldsRequested?: number;
  folds?: WalkForwardFold[];
}

function toErrorMessage(err: unknown, fallback = '操作失败'): string {
  if (err instanceof Error && err.message) return err.message;
  if (typeof err === 'object' && err !== null && 'message' in err) {
    const msg = (err as { message?: unknown }).message;
    if (typeof msg === 'string' && msg) return msg;
  }
  return fallback;
}

const store = useAlpharsixStore();
const themeStore = useThemeStore();
const { activeTab } = useUrlTab(['overview', 'walkforward'] as const, 'overview');
const m = ref<ScorecardOosMetrics | null>(null);
const productionEvidenceReason = ref('');

const cmChartRef = ref<HTMLElement | null>(null);
const sepChartRef = ref<HTMLElement | null>(null);
const sessChartRef = ref<HTMLElement | null>(null);
const wfChartRef = ref<HTMLElement | null>(null);

const wfFolds = ref(3);
const runningWf = ref(false);
const wfResult = ref<WalkForwardResult | null>(null);

const slippageRows = computed(() => {
  if (!m.value) return [];
  const q = m.value.quantSignalProbe;
  const a = m.value.aiSignalProbe;
  const b = m.value.baseline;
  const row = (name: string, s: SignalProbeStats) => ({
    name,
    trades: s.trades,
    winRate: `${(s.winRate * 100).toFixed(1)}%`,
    exp: `$${s.netExpectancyUsd.toFixed(2)}`,
    pf: s.profitFactor.toFixed(2)
  });
  return [
    row('Quant-Only · 零滑点 (固定视界)', q.fixedZero),
    row('Quant-Only · 常态滑点 (固定视界)', q.fixedNormal),
    row('Quant-Only · 恶劣滑点 (固定视界)', q.fixedStress),
    row('Quant-Only · 对称 ±1.5 ATR 屏障', q.barrierNormal),
    row('Quant + AI 融合 · 常态滑点 (A/B)', a.fixedNormal),
    row('无条件全时段基线 (常态滑点)', b.unconditionalNormal),
    row('静态活跃盘口基线 07-20 UTC', b.staticActiveSessionNormal)
  ];
});

function buildTooltipStyle() {
  const pal = getChartPalette(themeStore.isDark);
  return {
    pal,
    tooltipStyle: {
      backgroundColor: pal.tooltipBg,
      borderColor: pal.tooltipBorder,
      borderWidth: 1,
      textStyle: { color: pal.tooltipText, fontSize: 12 },
    }
  };
}

const cmChart = useECharts(cmChartRef, {
  onRender(chart) {
    if (!m.value) return;
    const { pal, tooltipStyle } = buildTooltipStyle();
    const labels = (m.value.confusionLabels || []).map((l) => ALPHARSIX_CN[l] || l);
    const mat: number[][] = m.value.confusionMatrix || [];
    const data: Array<[number, number, number]> = [];
    let maxV = 1;
    mat.forEach((row, r) => row.forEach((val, c) => {
      if (val > maxV) maxV = val;
      data.push([c, r, val]);
    }));
    chart.setOption({
      animation: false,
      backgroundColor: 'transparent',
      tooltip: { position: 'top', ...tooltipStyle },
      grid: { left: 74, right: 16, top: 14, bottom: 42 },
      xAxis: { type: 'category', data: labels, axisLine: { lineStyle: { color: pal.axisLine } }, axisLabel: { color: pal.axisLabel, fontSize: 10.5 } },
      yAxis: { type: 'category', data: labels, inverse: true, axisLine: { lineStyle: { color: pal.axisLine } }, axisLabel: { color: pal.axisLabel, fontSize: 10.5 } },
      visualMap: { min: 0, max: maxV, show: false, inRange: { color: pal.heatmapRange } },
      series: [{ type: 'heatmap', data, itemStyle: { borderRadius: 4, borderWidth: 2, borderColor: pal.dark ? '#1c1c1e' : '#ffffff' }, label: { show: true, color: pal.heatmapText, fontSize: 11, fontWeight: 600 } }]
    }, true);
  }
});

const sepChart = useECharts(sepChartRef, {
  onRender(chart) {
    if (!m.value) return;
    const { pal, tooltipStyle } = buildTooltipStyle();
    const sep = m.value.separation;
    const vals = [
      { value: sep.trendMeanFwdReturnAtr, itemStyle: { color: pal.up, borderRadius: [6, 6, 0, 0] } },
      { value: sep.chopMeanFwdReturnAtr, itemStyle: { color: pal.accentOrange, borderRadius: [6, 6, 0, 0] } },
      { value: sep.deltaTcAtr, itemStyle: { color: pal.accentBlue, borderRadius: [6, 6, 0, 0] } },
      { value: sep.alignedWithH1ReturnAtr, itemStyle: { color: pal.accentPurple, borderRadius: [6, 6, 0, 0] } },
      { value: sep.conflictWithH1ReturnAtr, itemStyle: { color: pal.accentGray, borderRadius: [6, 6, 0, 0] } }
    ];
    chart.setOption({
      animation: false,
      backgroundColor: 'transparent',
      tooltip: { trigger: 'axis', ...tooltipStyle },
      grid: { left: 48, right: 16, top: 26, bottom: 32 },
      xAxis: { type: 'category', data: ['TREND延续', 'CHOP偏离', 'Δ_TC分离', 'H1顺风', 'H1逆风'], axisLine: { lineStyle: { color: pal.axisLine } }, axisLabel: { color: pal.axisLabel, fontSize: 11 } },
      yAxis: { type: 'value', splitLine: { lineStyle: { color: pal.splitLine } }, axisLabel: { color: pal.axisLabel, fontSize: 10 } },
      series: [{ type: 'bar', barWidth: 34, data: vals, label: { show: true, position: 'top', color: pal.tooltipText, fontSize: 11, formatter: (p: { value?: unknown }) => Number(p.value).toFixed(2) } }]
    }, true);
  }
});

const sessChart = useECharts(sessChartRef, {
  onRender(chart) {
    if (!m.value) return;
    const { pal, tooltipStyle } = buildTooltipStyle();
    const sess = m.value.quantSignalProbe.sessions || {};
    const v = [
      sess.ASIA_00_07?.netExpectancyUsd || 0,
      sess.LONDON_07_12?.netExpectancyUsd || 0,
      sess.OVERLAP_12_16?.netExpectancyUsd || 0,
      sess.NY_PM_16_21?.netExpectancyUsd || 0
    ];
    chart.setOption({
      animation: false,
      backgroundColor: 'transparent',
      tooltip: { trigger: 'axis', ...tooltipStyle },
      grid: { left: 48, right: 16, top: 18, bottom: 26 },
      xAxis: { type: 'category', data: ['亚盘 00-07', '欧盘 07-12', '欧美重叠', '美盘 16-21'], axisLine: { lineStyle: { color: pal.axisLine } }, axisLabel: { color: pal.axisLabel, fontSize: 11 } },
      yAxis: { type: 'value', splitLine: { lineStyle: { color: pal.splitLine } }, axisLabel: { color: pal.axisLabel, fontSize: 10 } },
      series: [{ type: 'bar', barWidth: 32, data: v.map((x) => ({ value: x, itemStyle: { color: x >= 0 ? pal.up : pal.down, borderRadius: x >= 0 ? [5, 5, 0, 0] : [0, 0, 5, 5] } })) }]
    }, true);
  }
});

const wfChart = useECharts(wfChartRef, {
  onRender(chart) {
    if (!wfResult.value?.folds?.length) return;
    const pal = getChartPalette(themeStore.isDark);
    const folds = wfResult.value.folds;
    chart.setOption({
      animation: false,
      backgroundColor: 'transparent',
      tooltip: { trigger: 'axis' },
      legend: { top: 0, textStyle: { color: pal.axisLabel, fontSize: 11 } },
      grid: { left: 48, right: 48, top: 30, bottom: 26 },
      xAxis: { type: 'category', data: folds.map((f) => f.label), axisLabel: { color: pal.axisLabel } },
      yAxis: [
        { type: 'value', name: 'Δ_TC (ATR)', axisLabel: { color: pal.axisLabel }, splitLine: { lineStyle: { color: pal.splitLine } } },
        { type: 'value', name: 'Prec %', max: 100, axisLabel: { color: pal.axisLabel }, splitLine: { show: false } }
      ],
      series: [
        { name: 'Δ_TC (ATR)', type: 'bar', barWidth: 28, data: folds.map((f) => f.deltaTcAtr), itemStyle: { color: pal.accentBlue, borderRadius: [4, 4, 0, 0] } },
        { name: 'TREND Prec %', type: 'line', yAxisIndex: 1, smooth: true, data: folds.map((f) => Number((f.trendPrecision * 100).toFixed(1))), lineStyle: { color: pal.up, width: 2 } }
      ]
    }, true);
  }
});

function renderCharts() {
  if (!m.value) return;
  cmChart.render();
  sepChart.render();
  sessChart.render();
}

async function loadMetrics() {
  const { selectedScoreSymbol: symbol, selectedScoreTf: tf, datasetVersion: version } = store;
  if (!symbol) return;
  const isCurrent = () => store.selectedScoreSymbol === symbol && store.selectedScoreTf === tf
    && store.datasetVersion === version;
  try {
    const summary = await store.getSymbolMetrics(symbol) as {
      oos?: Record<string, ScorecardOosMetrics>;
      productionEvidence?: { reason?: string };
    } | null;
    if (!isCurrent()) return;
    m.value = summary?.oos?.[tf] || null;
    productionEvidenceReason.value = summary?.productionEvidence?.reason
      || '旧报告没有真实 Tick 来源证明，仅用于研究。';
    await nextTick();
    if (isCurrent()) renderCharts();
  } catch {
    if (isCurrent()) m.value = null;
  }
}

async function runWalkForward() {
  runningWf.value = true;
  try {
    wfResult.value = await apiRequest<WalkForwardResult>('/experiments/walk-forward', 'POST', {
      symbol: store.selectedScoreSymbol,
      timeframe: store.selectedScoreTf,
      folds: wfFolds.value,
      sourceMode: 'AUTO',
      demoHours: 72
    });
    ElMessage.success(`Walk-Forward ${wfFolds.value} 折验证完成`);
    await nextTick();
    wfChart.render();
  } catch (e: unknown) {
    ElMessage.error(`Walk-Forward 失败: ${toErrorMessage(e, '未知错误')}`);
  } finally {
    runningWf.value = false;
  }
}

watch(() => store.manifest, () => { void loadMetrics(); });
watch(activeTab, async (tab) => {
  await nextTick();
  if (tab === 'overview') {
    cmChart.dispose();
    sepChart.dispose();
    sessChart.dispose();
    renderCharts();
  } else {
    wfChart.dispose();
    wfChart.render();
  }
});

onMounted(async () => {
  void loadMetrics();
  try {
    const saved = await apiRequest<WalkForwardResult>('/experiments/walk-forward');
    if (saved && Array.isArray(saved.folds) && saved.folds.length > 0) {
      wfResult.value = saved;
      await nextTick();
      wfChart.render();
    }
  } catch (err: unknown) {
    reportClientIssue('ScorecardView:loadWalkForward', err);
  }
});
</script>

<style scoped>
.toolbar { display: flex; align-items: center; gap: 12px; flex-wrap: wrap; }
.tool-grp { display: flex; align-items: center; gap: 6px; }
.lbl { font-size: 12px; color: var(--text-secondary); font-weight: 500; }
.grid-2 { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(460px, 100%), 1fr)); gap: 14px; }
.gate-list { display: flex; flex-direction: column; gap: 6px; }
.gate-row {
  display: flex;
  justify-content: space-between;
  align-items: center;
  padding: 9px 12px;
  background: var(--bg-subtle);
  border: 1px solid var(--border-hairline);
  border-radius: 10px;
  font-size: 12px;
  color: var(--text-primary);
}
.gate-meta { font-size: 11px; color: var(--text-tertiary); margin-top: 2px; }
.ai-sub-val { font-size: 13px; color: var(--apple-purple); font-weight: 600; }
</style>
