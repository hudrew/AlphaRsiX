<template>
  <section class="diag-panel">
    <div class="diag-head">
      <p class="diag-disclaimer">仅供人工复核。按 UTC 日期对齐交易已实现盈亏，建议不会写入或下发 MT5。</p>
      <a
        v-if="suggestedIds && suggestedIds.length >= 2"
        class="sync-link"
        role="link"
        tabindex="0"
        @click.prevent="applySuggestedIds"
        @keydown.enter.prevent="applySuggestedIds"
      >
        带入左侧已勾存档 ({{ suggestedIds.length }})
      </a>
    </div>

    <form class="controls" @submit.prevent="run">
      <label class="field field-grow">
        <span class="field-lbl">选择存档（按住 Ctrl / Shift 多选，至少 2 份 · 已选 {{ ids.length }} 份）</span>
        <select v-model="ids" multiple class="diag-input diag-multi" :disabled="busy">
          <option v-for="archive in archives" :key="archive.archiveId" :value="archive.archiveId">
            {{ scenarioArchiveLabel(archive, archive.name || archive.archiveId) }}
          </option>
        </select>
      </label>
      <div class="controls-action">
        <button type="submit" class="diag-btn-primary" :disabled="busy || ids.length < 2">
          {{ busy ? '分析中…' : '▶ 分析组合' }}
        </button>
      </div>
    </form>

    <p v-if="error" role="alert" class="diag-alert">{{ error }}</p>

    <Mt5ScenarioArchiveGuide :has-legacy="hasLegacy" :admission-error="isArchiveAdmissionError(error)" />

    <div v-if="!error && !result && !busy" class="diag-empty">
      选择至少两份回测存档后，点击「分析组合」查看日收益相关性矩阵、组合回撤与建议风险乘数。
    </div>

    <template v-if="result">
      <!-- COMPACT KPI STRIP -->
      <div class="kpi-strip mono">
        <div class="kpi-cell">
          <span class="kpi-lbl">组合存档数</span>
          <b>{{ result.archiveIds.length }} 份</b>
        </div>
        <div class="kpi-cell">
          <span class="kpi-lbl">UTC 对齐交易日</span>
          <b>{{ result.alignedDays }} 日</b>
        </div>
        <div class="kpi-cell">
          <span class="kpi-lbl">组合净收益</span>
          <b :class="result.netProfitUsd >= 0 ? 'pos' : 'neg'">{{ fmt(result.netProfitUsd) }} USD</b>
        </div>
        <div class="kpi-cell">
          <span class="kpi-lbl">组合最大回撤</span>
          <b class="neg">{{ fmt(result.maxDrawdownUsd) }} USD</b>
        </div>
      </div>

      <!-- DUAL CHARTS ROW -->
      <div class="charts-grid">
        <div class="result-card">
          <div class="result-card-hdr">
            <span class="result-card-title">日收益相关性矩阵</span>
            <span class="muted-txt">相关性热力图中空白表示不可用。</span>
          </div>
          <div ref="chartEl" class="chart" aria-label="相关性热力图；空白表示不可用"></div>
        </div>

        <div v-if="result.curve?.length" class="result-card">
          <div class="result-card-hdr">
            <span class="result-card-title">组合累计盈亏曲线 (USD)</span>
            <span class="mono muted-txt">UTC</span>
          </div>
          <div ref="curveEl" class="chart" aria-label="组合累计盈亏曲线"></div>
        </div>
      </div>

      <!-- WEIGHTS & RISK MULTIPLIERS TABLE -->
      <div class="result-card">
        <div class="result-card-hdr">
          <span class="result-card-title">建议权重与风险乘数</span>
          <span class="muted-txt">仅用于人工仓位评估</span>
        </div>
        <div class="table-wrap">
          <table class="diag-table mono">
            <thead>
              <tr>
                <th>存档</th>
                <th class="r">建议权重</th>
                <th class="r">风险乘数</th>
                <th class="r">边际回撤 (USD)</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="id in result.archiveIds" :key="id">
                <th class="row-lbl">{{ archiveName(id) }}</th>
                <td class="r">
                  <div class="weight-cell">
                    <span class="weight-bar">
                      <span class="weight-fill" :style="{ width: `${Math.min(100, Math.max(0, (result.weights[id] || 0) * 100))}%` }" />
                    </span>
                    <b>{{ fmt(result.weights[id], true) }}</b>
                  </div>
                </td>
                <td class="r">{{ fmt(result.riskMultipliers[id]) }}</td>
                <td class="r">{{ fmt(result.marginalDrawdownUsd[id]) }}</td>
              </tr>
            </tbody>
          </table>
        </div>
      </div>

      <!-- READ-ONLY YAML DRAFT -->
      <div v-if="draft" class="draft-card">
        <div class="draft-bar">
          <details class="draft-details">
            <summary>预览 MR_RISK_MULT YAML 草稿</summary>
            <pre class="draft-code mono">{{ draft }}</pre>
          </details>
          <div class="draft-actions">
            <button type="button" class="diag-btn-secondary" @click="copy">复制草稿</button>
            <span v-if="copyStatus" role="status" class="copy-status">{{ copyStatus }}</span>
            <span v-else role="status" class="sr-only"></span>
          </div>
        </div>
      </div>
    </template>
  </section>
</template>

<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import { getActivePinia } from 'pinia';
import { apiRequest } from '@/api/client';
import Mt5ScenarioArchiveGuide from './Mt5ScenarioArchiveGuide.vue';
import { isArchiveAdmissionError, isLegacyReport, scenarioArchiveLabel, type ScenarioArchiveOption } from './scenarioArchiveGuidance';
import { useECharts } from '@/composables/useECharts';
import { useThemeStore } from '@/stores/themeStore';
import { DARK_CHART_PALETTE, LIGHT_CHART_PALETTE } from '@/styles/chartTheme';

interface Result {
  archiveIds: string[];
  correlationMatrix: (number | null)[][];
  netProfitUsd: number;
  maxDrawdownUsd: number;
  alignedDays: number;
  weights: Record<string, number>;
  riskMultipliers: Record<string, number>;
  marginalDrawdownUsd: Record<string, number>;
  curve: { timestampMs: number; equityUsd: number }[];
}

const props = defineProps<{
  archives: ScenarioArchiveOption[];
  suggestedIds?: string[];
}>();

const themeStore = getActivePinia() ? useThemeStore() : null;
function currentPalette() {
  const isLight = themeStore
    ? themeStore.theme === 'light'
    : (typeof document !== 'undefined' && document.documentElement.dataset.theme === 'light');
  return isLight ? LIGHT_CHART_PALETTE : DARK_CHART_PALETTE;
}

const ids = ref<string[]>([]);
const busy = ref(false);
const error = ref('');
const copyStatus = ref('');
const hasLegacy = computed(() => props.archives.some(archive => ids.value.includes(archive.archiveId) && isLegacyReport(archive)));
const result = ref<Result>();
const chartEl = ref<HTMLElement | null>(null);
const curveEl = ref<HTMLElement | null>(null);

function applySuggestedIds() {
  if (!props.suggestedIds?.length || busy.value) return;
  ids.value = [...props.suggestedIds];
}

function archiveName(id: string) {
  return props.archives.find(a => a.archiveId === id)?.name || id;
}

function fmt(n?: number | null, pct = false) {
  return n == null || !Number.isFinite(n) ? '不可用' : pct ? (n * 100).toFixed(1) + '%' : n.toFixed(2);
}

const { render, dispose } = useECharts(chartEl, {
  onRender(chart) {
    if (!result.value) return;
    const p = currentPalette();
    const names = result.value.archiveIds.map(archiveName);
    const data = result.value.correlationMatrix.flatMap((row, y) =>
      row.flatMap((v, x) => typeof v === 'number' && Number.isFinite(v) ? [[x, y, v]] : [])
    );
    chart.setOption({
      backgroundColor: 'transparent',
      animation: false,
      tooltip: {
        backgroundColor: p.tooltipBg,
        borderColor: p.tooltipBorder,
        textStyle: { color: p.tooltipText, fontSize: 12 },
      },
      grid: { containLabel: true, top: 14, left: 10, right: 16, bottom: 52 },
      xAxis: {
        type: 'category',
        data: names,
        axisLine: { lineStyle: { color: p.axisLine } },
        axisLabel: { color: p.axisLabel, fontSize: 10.5 },
      },
      yAxis: {
        type: 'category',
        data: names,
        axisLine: { lineStyle: { color: p.axisLine } },
        axisLabel: { color: p.axisLabel, fontSize: 10.5 },
      },
      visualMap: {
        min: -1,
        max: 1,
        orient: 'horizontal',
        left: 'center',
        bottom: 4,
        itemWidth: 12,
        itemHeight: 110,
        textStyle: { color: p.axisLabel, fontSize: 10.5 },
        inRange: {
          color: p.dark ? ['#1f5fa8', '#2c2c2e', '#d94b3d'] : ['#3067b1', '#e5ece8', '#bd4e35'],
        },
      },
      series: [{
        type: 'heatmap',
        data,
        label: {
          show: true,
          color: p.heatmapText,
          fontSize: 11,
          formatter: (param: unknown) => {
            const val = (param as { value?: number[] } | null)?.value;
            return Array.isArray(val) ? Number(val[2]).toFixed(2) : '';
          },
        },
      }],
    }, true);
  }
});

const { render: renderCurve, dispose: disposeCurve } = useECharts(curveEl, {
  onRender(chart) {
    const p = currentPalette();
    chart.setOption({
      backgroundColor: 'transparent',
      useUTC: true,
      animation: false,
      tooltip: {
        trigger: 'axis',
        backgroundColor: p.tooltipBg,
        borderColor: p.tooltipBorder,
        textStyle: { color: p.tooltipText, fontSize: 12 },
      },
      grid: { left: 56, right: 16, top: 24, bottom: 26 },
      xAxis: {
        type: 'time',
        axisLine: { lineStyle: { color: p.axisLine } },
        axisLabel: { color: p.axisLabel, fontSize: 10.5 },
      },
      yAxis: {
        type: 'value',
        name: 'USD',
        nameTextStyle: { color: p.axisLabel, fontSize: 10.5 },
        splitLine: { lineStyle: { color: p.splitLine } },
        axisLabel: { color: p.axisLabel, fontSize: 10.5 },
      },
      series: [{
        type: 'line',
        showSymbol: false,
        lineStyle: { width: 2.2, color: p.accentBlue },
        areaStyle: { color: p.dark ? 'rgba(10,132,255,0.14)' : 'rgba(0,122,255,0.10)' },
        data: result.value?.curve.map(pt => [pt.timestampMs, pt.equityUsd]) || [],
      }],
    }, true);
  }
});

watch([result, chartEl, () => themeStore?.theme], () => {
  if (chartEl.value && result.value) render();
  else dispose();
}, { flush: 'post' });

watch([result, curveEl, () => themeStore?.theme], () => {
  if (curveEl.value && result.value?.curve?.length) renderCurve();
  else disposeCurve();
}, { flush: 'post' });

watch(ids, () => {
  result.value = undefined;
  error.value = '';
  copyStatus.value = '';
});

const draft = computed(() => {
  if (!result.value) return '';
  const pairs = Object.entries(result.value.riskMultipliers).filter(([, v]) => Number.isFinite(v));
  if (!pairs.length) return '';
  return '# 人工复核草稿；按存档 ID 标记，不能直接作为 EA 配置使用\nMR_RISK_MULT:\n'
    + pairs.map(([id, v]) => '  ' + JSON.stringify(id) + ': ' + v.toFixed(4)).join('\n');
});

async function copy() {
  try {
    await navigator.clipboard.writeText(draft.value);
    copyStatus.value = '已复制草稿';
  } catch {
    copyStatus.value = '复制失败，可展开后手动复制';
  }
}

async function run() {
  if (busy.value || ids.value.length < 2) return;
  busy.value = true;
  error.value = '';
  result.value = undefined;
  copyStatus.value = '';
  try {
    result.value = await apiRequest('/mt5/backtest/portfolio-analysis', 'POST', { archiveIds: ids.value });
  } catch (e) {
    error.value = e instanceof Error ? e.message : '分析失败';
  } finally {
    busy.value = false;
  }
}
</script>

<style scoped>
.diag-panel {
  display: flex;
  flex-direction: column;
  gap: 8px;
  color: var(--text-primary);
}

.diag-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
}
.diag-disclaimer {
  margin: 0;
  font-size: 11.5px;
  color: var(--text-secondary);
}

.sync-link {
  font-size: 11.5px;
  font-weight: 600;
  color: var(--apple-blue);
  cursor: pointer;
}
.sync-link:hover {
  text-decoration: underline;
}

.controls {
  display: flex;
  align-items: flex-end;
  gap: 10px;
  padding: 8px 10px;
  border-radius: 8px;
  background: var(--bg-subtle);
  border: 1px solid var(--border-hairline);
  flex-wrap: wrap;
}

.field {
  display: flex;
  flex-direction: column;
  gap: 4px;
  min-width: 0;
}
.field-grow {
  flex: 1 1 360px;
}
.field-lbl {
  font-size: 11px;
  font-weight: 500;
  color: var(--text-secondary);
}

.diag-input {
  width: 100%;
  padding: 4px 8px;
  border-radius: 6px;
  border: 1px solid var(--border-strong);
  background: var(--bg-card);
  color: var(--text-primary);
  font-size: 12px;
  outline: none;
  box-sizing: border-box;
}
.diag-input:focus {
  border-color: var(--apple-blue);
}
.diag-multi {
  height: 76px;
  padding: 3px 4px;
}
.diag-multi option {
  padding: 2px 6px;
  border-radius: 4px;
  background: var(--bg-card);
  color: var(--text-primary);
}

.controls-action {
  display: flex;
  align-items: center;
}

.diag-btn-primary {
  height: 30px;
  padding: 0 14px;
  border: 1px solid transparent;
  border-radius: 6px;
  background: var(--apple-green);
  color: #ffffff;
  font-size: 12px;
  font-weight: 600;
  cursor: pointer;
  white-space: nowrap;
}
.diag-btn-primary:hover:not(:disabled) {
  opacity: 0.9;
}
.diag-btn-primary:disabled {
  opacity: 0.45;
  cursor: not-allowed;
}

.diag-btn-secondary {
  height: 24px;
  padding: 0 10px;
  border: 1px solid var(--border-strong);
  border-radius: 5px;
  background: var(--bg-card);
  color: var(--text-primary);
  font-size: 11.5px;
  cursor: pointer;
}
.diag-btn-secondary:hover {
  border-color: var(--apple-blue);
  color: var(--apple-blue);
}

.diag-alert {
  margin: 0;
  padding: 7px 10px;
  border-radius: 8px;
  background: var(--tint-red);
  border: 1px solid var(--tint-red-border);
  color: var(--apple-red);
  font-size: 12px;
}

.diag-empty {
  padding: 16px 12px;
  border-radius: 8px;
  border: 1px dashed var(--border-strong);
  text-align: center;
  font-size: 12px;
  color: var(--text-tertiary);
}

.kpi-strip {
  display: flex;
  align-items: center;
  gap: 18px;
  padding: 7px 12px;
  border-radius: 8px;
  background: var(--bg-subtle);
  border: 1px solid var(--border-hairline);
  flex-wrap: wrap;
}
.kpi-cell {
  display: flex;
  flex-direction: column;
  gap: 1px;
  font-size: 12px;
}
.kpi-lbl {
  font-size: 10px;
  color: var(--text-tertiary);
}

.charts-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px;
}
@media (max-width: 1120px) {
  .charts-grid {
    grid-template-columns: 1fr;
  }
}

.result-card {
  display: flex;
  flex-direction: column;
  border-radius: 8px;
  border: 1px solid var(--border-hairline);
  background: var(--bg-card);
  overflow: hidden;
}
.result-card-hdr {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 6px 10px;
  background: var(--bg-card-2);
  border-bottom: 1px solid var(--border-hairline);
  font-size: 12px;
}
.result-card-title {
  font-weight: 600;
  color: var(--text-primary);
}

.chart {
  height: 255px;
  min-width: 0;
  padding: 4px 6px;
}

.table-wrap {
  overflow-x: auto;
}
.diag-table {
  width: 100%;
  border-collapse: collapse;
  font-size: 12px;
}
.diag-table th,
.diag-table td {
  padding: 6px 10px;
  border-bottom: 1px solid var(--border-hairline);
  text-align: left;
}
.diag-table thead th {
  font-size: 11px;
  font-weight: 600;
  color: var(--text-tertiary);
  background: var(--bg-subtle);
}
.diag-table tbody tr:last-child th,
.diag-table tbody tr:last-child td {
  border-bottom: 0;
}
.diag-table tbody tr:hover {
  background: var(--bg-hover);
}
.row-lbl {
  font-weight: 500;
  color: var(--text-primary);
}

.weight-cell {
  display: inline-flex;
  align-items: center;
  justify-content: flex-end;
  gap: 8px;
}
.weight-bar {
  width: 64px;
  height: 6px;
  border-radius: 999px;
  background: var(--bg-subtle);
  overflow: hidden;
}
.weight-fill {
  display: block;
  height: 100%;
  background: var(--apple-blue);
  border-radius: 999px;
}

.draft-card {
  padding: 8px 10px;
  border-radius: 8px;
  border: 1px solid var(--border-hairline);
  background: var(--bg-subtle);
}
.draft-bar {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 10px;
}
.draft-details {
  flex: 1;
  min-width: 0;
}
.draft-details summary {
  cursor: pointer;
  font-size: 12px;
  font-weight: 600;
  color: var(--text-primary);
}
.draft-code {
  margin: 8px 0 0;
  padding: 8px 10px;
  border-radius: 6px;
  background: var(--bg-code);
  border: 1px solid var(--border-hairline);
  font-size: 11.5px;
  overflow-x: auto;
  color: var(--text-primary);
}
.draft-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-shrink: 0;
}
.copy-status {
  font-size: 11.5px;
  color: var(--apple-green);
}
.sr-only {
  position: absolute;
  width: 1px;
  height: 1px;
  overflow: hidden;
  clip: rect(0, 0, 0, 0);
}

.r {
  text-align: right !important;
}
.pos {
  color: var(--apple-green);
  font-weight: 600;
}
.neg {
  color: var(--apple-red);
  font-weight: 600;
}
.muted-txt {
  font-size: 11px;
  color: var(--text-tertiary);
}
.mono {
  font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
  font-variant-numeric: tabular-nums;
}
</style>
