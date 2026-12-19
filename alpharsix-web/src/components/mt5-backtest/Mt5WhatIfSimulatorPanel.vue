<template>
  <section class="diag-panel">
    <div class="diag-head">
      <p class="diag-disclaimer">仅供人工复核。模拟已实现累计盈亏；日止损仅跳过之后的开仓，不模拟强平。</p>
      <div class="diag-head-meta">
        <span v-if="result" class="status-pill mono">
          跳过 <b>{{ result.excludedTradeCount }}</b> 笔 · {{ result.disposition }}
        </span>
      </div>
    </div>

    <form class="controls" @submit.prevent="run">
      <div class="controls-grid">
        <label class="field field-wide">
          <span class="field-lbl">回测任务</span>
          <select v-model="jobId" class="diag-input" :disabled="busy">
            <option value="">请选择已完成任务</option>
            <option v-for="job in jobs" :key="job.jobId" :value="job.jobId">
              {{ scenarioArchiveLabel(archiveFor(job), job.name || job.jobId) }}
            </option>
          </select>
        </label>

        <label class="field">
          <span class="field-lbl">排除时段 (多选)</span>
          <select v-model="sessions" multiple class="diag-input diag-multi" :disabled="busy">
            <option v-for="s in ['ASIA', 'LONDON', 'NY', 'ROLLOVER']" :key="s" :value="s">{{ s }}</option>
          </select>
        </label>

        <label class="field">
          <span class="field-lbl">排除星期 (UTC 多选)</span>
          <select v-model="weekdays" multiple class="diag-input diag-multi" :disabled="busy">
            <option v-for="(day, i) in ['周一', '周二', '周三', '周四', '周五', '周六', '周日']" :key="day" :value="i + 1">
              {{ day }}
            </option>
          </select>
        </label>

        <div class="field field-stack">
          <label class="field">
            <span class="field-lbl">排除行情态 (逗号分隔)</span>
            <input v-model="regimes" class="diag-input mono" :disabled="busy" placeholder="如 HALT, HIGH_VOL_CHOP" />
          </label>
          <div class="chip-row">
            <span
              v-for="tag in quickRegimes"
              :key="tag"
              class="regime-chip mono"
              :class="{ active: hasRegimeToken(tag) }"
              role="checkbox"
              :aria-checked="hasRegimeToken(tag)"
              tabindex="0"
              @click="toggleRegimeToken(tag)"
              @keydown.enter.prevent="toggleRegimeToken(tag)"
            >
              {{ tag }}
            </span>
          </div>
        </div>

        <label class="field">
          <span class="field-lbl">额外滑点 (USD/手)</span>
          <input v-model="slippage" class="diag-input mono" type="number" min="0" step="any" placeholder="0" :disabled="busy" />
        </label>

        <label class="field">
          <span class="field-lbl">日止损 (USD)</span>
          <input v-model="dailyStop" class="diag-input mono" type="number" min="0.01" step="any" placeholder="不限" :disabled="busy" />
        </label>

        <div class="field field-action">
          <button type="submit" class="diag-btn-primary" :disabled="busy || !jobId">
            {{ busy ? '计算中…' : '▶ 运行模拟' }}
          </button>
        </div>
      </div>
    </form>

    <p v-if="error" role="alert" class="diag-alert">{{ error }}</p>

    <Mt5ScenarioArchiveGuide :has-legacy="hasLegacy" :admission-error="isArchiveAdmissionError(error)" />

    <div v-if="!error && !result && !busy" class="diag-empty">
      选择已完成的任务并配置排除条件后，点击「运行模拟」对比基线与模拟表现。
    </div>

    <div v-if="result" class="result-grid">
      <div class="result-card">
        <div class="result-card-hdr">
          <span class="result-card-title">基线 vs 模拟核心指标</span>
          <span class="mono muted-txt">跳过 {{ result.excludedTradeCount }} 笔</span>
        </div>
        <div class="table-wrap">
          <table class="diag-table mono">
            <thead>
              <tr>
                <th>指标</th>
                <th class="r">基线</th>
                <th class="r">模拟</th>
                <th class="r">变化 Δ</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="[name, key] in metrics" :key="key">
                <th class="row-lbl">{{ name }}</th>
                <td class="r">{{ fmt(result.baseline[key], key === 'winRate') }}</td>
                <td class="r"><b>{{ fmt(result.scenario[key], key === 'winRate') }}</b></td>
                <td class="r" :class="deltaClass(key, result.baseline[key], result.scenario[key])">
                  {{ fmtDelta(result.baseline[key], result.scenario[key], key === 'winRate') }}
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      </div>

      <div v-if="result.baseline.curve.length || result.scenario.curve.length" class="result-card chart-card">
        <div class="result-card-hdr">
          <span class="result-card-title">基线与模拟累计盈亏曲线 (USD)</span>
          <span class="mono muted-txt">UTC</span>
        </div>
        <div ref="chartEl" class="chart" aria-label="基线与模拟累计盈亏对比"></div>
      </div>
    </div>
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

interface Metrics {
  tradeCount: number; netProfitUsd: number; maxDrawdownUsd: number; profitFactor?: number;
  winRate?: number; expectancyUsd?: number; bootstrapDrawdownP95Usd?: number;
  curve: { timestampMs: number; equityUsd: number }[];
}
const metrics = [
  ['交易数', 'tradeCount'], ['净收益 (USD)', 'netProfitUsd'], ['最大回撤 (USD)', 'maxDrawdownUsd'],
  ['盈利因子', 'profitFactor'], ['胜率', 'winRate'], ['每笔期望 (USD)', 'expectancyUsd'],
  ['Bootstrap 回撤 P95 (USD)', 'bootstrapDrawdownP95Usd']
] as const;

const quickRegimes = ['HALT', 'HIGH_VOL_CHOP', 'LOW_VOL_RANGE', 'HIGH_VOL_TREND'] as const;

interface ScenarioJob { jobId: string; name?: string; archiveId?: string; formatDetected?: string }
const props = defineProps<{ jobs: ScenarioJob[]; archives?: ScenarioArchiveOption[] }>();

const themeStore = getActivePinia() ? useThemeStore() : null;
function currentPalette() {
  const isLight = themeStore
    ? themeStore.theme === 'light'
    : (typeof document !== 'undefined' && document.documentElement.dataset.theme === 'light');
  return isLight ? LIGHT_CHART_PALETTE : DARK_CHART_PALETTE;
}

function archiveFor(job: ScenarioJob) {
  return props.archives?.find(archive => archive.archiveId === job.archiveId) || job;
}

const jobId = ref('');
const regimes = ref('');
const hasLegacy = computed(() => {
  const job = props.jobs.find(item => item.jobId === jobId.value);
  return job ? isLegacyReport(archiveFor(job)) : false;
});
const sessions = ref<string[]>([]);
const weekdays = ref<number[]>([]);
const slippage = ref<number | ''>('');
const dailyStop = ref<number | ''>('');
const busy = ref(false);
const error = ref('');
const result = ref<{ disposition: string; baseline: Metrics; scenario: Metrics; excludedTradeCount: number }>();
const chartEl = ref<HTMLElement | null>(null);

function parseRegimeTokens(): string[] {
  return regimes.value.toUpperCase().split(/[,，]/).map(x => x.trim()).filter(Boolean);
}

function hasRegimeToken(token: string): boolean {
  return parseRegimeTokens().includes(token);
}

function toggleRegimeToken(token: string) {
  if (busy.value) return;
  const set = new Set(parseRegimeTokens());
  if (set.has(token)) set.delete(token);
  else set.add(token);
  regimes.value = Array.from(set).join(', ');
}

const { render, dispose } = useECharts(chartEl, {
  onRender(chart) {
    if (!result.value) return;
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
      legend: {
        top: 2,
        right: 8,
        textStyle: { color: p.axisLabel, fontSize: 11 },
      },
      grid: { left: 56, right: 16, top: 30, bottom: 26 },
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
      series: [
        {
          type: 'line',
          showSymbol: false,
          name: '基线',
          lineStyle: { width: 1.6, color: p.accentGray, type: 'dashed' },
          data: result.value.baseline.curve.map(pt => [pt.timestampMs, pt.equityUsd]),
        },
        {
          type: 'line',
          showSymbol: false,
          name: '模拟',
          lineStyle: { width: 2.2, color: p.accentBlue },
          areaStyle: { color: p.dark ? 'rgba(10,132,255,0.12)' : 'rgba(0,122,255,0.08)' },
          data: result.value.scenario.curve.map(pt => [pt.timestampMs, pt.equityUsd]),
        },
      ],
    }, true);
  }
});

watch([result, chartEl, () => themeStore?.theme], () => {
  if (chartEl.value && result.value) render();
  else dispose();
}, { flush: 'post' });

watch([jobId, regimes, slippage, dailyStop, sessions, weekdays], () => {
  result.value = undefined;
  error.value = '';
});

function fmt(n?: number | null, pct = false) {
  return n == null || !Number.isFinite(n) ? '不可用' : pct ? (100 * n).toFixed(1) + '%' : n.toLocaleString(undefined, { maximumFractionDigits: 2 });
}

function fmtDelta(base?: number | null, scen?: number | null, pct = false): string {
  if (base == null || scen == null || !Number.isFinite(base) || !Number.isFinite(scen)) return '--';
  const diff = scen - base;
  if (Math.abs(diff) < 1e-9) return '0';
  const sign = diff > 0 ? '+' : '';
  return pct ? `${sign}${(diff * 100).toFixed(1)}%` : `${sign}${diff.toLocaleString(undefined, { maximumFractionDigits: 2 })}`;
}

function deltaClass(key: string, base?: number | null, scen?: number | null): string {
  if (base == null || scen == null || !Number.isFinite(base) || !Number.isFinite(scen)) return 'muted-txt';
  const diff = scen - base;
  if (Math.abs(diff) < 1e-9 || key === 'tradeCount') return 'muted-txt';
  const lowerIsBetter = key === 'maxDrawdownUsd' || key === 'bootstrapDrawdownP95Usd';
  const improved = lowerIsBetter ? diff < 0 : diff > 0;
  return improved ? 'pos' : 'neg';
}

async function run() {
  if (!jobId.value || busy.value) return;
  busy.value = true;
  error.value = '';
  result.value = undefined;
  try {
    result.value = await apiRequest('/mt5/backtest/jobs/' + encodeURIComponent(jobId.value) + '/what-if', 'POST', {
      excludeSessions: sessions.value,
      excludeWeekdays: weekdays.value,
      excludeRegimes: parseRegimeTokens(),
      extraSlippageUsdPerLot: slippage.value === '' ? undefined : slippage.value,
      dailyStopLossUsd: dailyStop.value === '' ? undefined : dailyStop.value
    });
  } catch (e) {
    error.value = e instanceof Error ? e.message : '计算失败';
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

.status-pill {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 2px 8px;
  border-radius: 999px;
  background: var(--tint-blue);
  border: 1px solid var(--tint-blue-border);
  color: var(--apple-blue);
  font-size: 11px;
}

.controls {
  padding: 8px 10px;
  border-radius: 8px;
  background: var(--bg-subtle);
  border: 1px solid var(--border-hairline);
}

.controls-grid {
  display: grid;
  grid-template-columns: 1.5fr 1fr 1fr 1.4fr 0.75fr 0.75fr auto;
  gap: 8px 10px;
  align-items: start;
}

@media (max-width: 1200px) {
  .controls-grid {
    grid-template-columns: repeat(3, minmax(0, 1fr));
  }
}

.field {
  display: flex;
  flex-direction: column;
  gap: 4px;
  min-width: 0;
}

.field-stack {
  gap: 5px;
}

.field-lbl {
  font-size: 11px;
  font-weight: 500;
  color: var(--text-secondary);
  white-space: nowrap;
}

.diag-input {
  width: 100%;
  min-height: 28px;
  padding: 4px 8px;
  border-radius: 6px;
  border: 1px solid var(--border-strong);
  background: var(--bg-card);
  color: var(--text-primary);
  font-size: 12px;
  outline: none;
  box-sizing: border-box;
  transition: border-color 0.15s;
}
.diag-input:focus {
  border-color: var(--apple-blue);
}
.diag-input:disabled {
  opacity: 0.6;
  cursor: not-allowed;
}

.diag-multi {
  height: 58px;
  padding: 2px 4px;
}
.diag-multi option {
  padding: 2px 6px;
  border-radius: 4px;
  background: var(--bg-card);
  color: var(--text-primary);
}

.chip-row {
  display: flex;
  flex-wrap: wrap;
  gap: 4px;
}
.regime-chip {
  padding: 1px 6px;
  border-radius: 4px;
  border: 1px solid var(--border-hairline);
  background: var(--bg-card);
  color: var(--text-secondary);
  font-size: 10px;
  cursor: pointer;
  user-select: none;
  transition: background 0.12s, color 0.12s, border-color 0.12s;
}
.regime-chip:hover {
  border-color: var(--apple-blue);
  color: var(--text-primary);
}
.regime-chip.active {
  background: var(--tint-blue);
  border-color: var(--tint-blue-border);
  color: var(--apple-blue);
  font-weight: 600;
}

.field-action {
  align-self: end;
}

.diag-btn-primary {
  height: 28px;
  padding: 0 14px;
  border: 1px solid transparent;
  border-radius: 6px;
  background: var(--apple-green);
  color: #ffffff;
  font-size: 12px;
  font-weight: 600;
  cursor: pointer;
  white-space: nowrap;
  transition: opacity 0.15s;
}
.diag-btn-primary:hover:not(:disabled) {
  opacity: 0.9;
}
.diag-btn-primary:disabled {
  opacity: 0.45;
  cursor: not-allowed;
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

.result-grid {
  display: grid;
  grid-template-columns: minmax(320px, 0.92fr) minmax(360px, 1.08fr);
  gap: 10px;
  align-items: stretch;
}
@media (max-width: 1120px) {
  .result-grid {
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
  padding: 6px 10px;
  background: var(--bg-card-2);
  border-bottom: 1px solid var(--border-hairline);
  font-size: 12px;
}
.result-card-title {
  font-weight: 600;
  color: var(--text-primary);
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
  color: var(--text-secondary);
}

.chart-card {
  min-height: 250px;
}
.chart {
  flex: 1;
  height: 245px;
  min-width: 0;
  padding: 4px 6px;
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
  color: var(--text-tertiary);
  font-size: 11px;
}
.mono {
  font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
  font-variant-numeric: tabular-nums;
}
</style>
