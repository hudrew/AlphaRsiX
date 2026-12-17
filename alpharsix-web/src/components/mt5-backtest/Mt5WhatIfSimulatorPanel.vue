<template>
  <section>
    <p>仅供人工复核。模拟已实现累计盈亏；日止损仅跳过之后的开仓，不模拟强平。</p>
    <form class="controls" @submit.prevent="run">
      <label>回测任务 <select v-model="jobId" :disabled="busy"><option value="">请选择</option><option v-for="job in jobs" :key="job.jobId" :value="job.jobId">{{ scenarioArchiveLabel(archiveFor(job), job.name || job.jobId) }}</option></select></label>
      <label>排除时段 <select v-model="sessions" multiple :disabled="busy"><option v-for="s in ['ASIA','LONDON','NY','ROLLOVER']" :key="s">{{ s }}</option></select></label>
      <label>排除星期 (UTC) <select v-model="weekdays" multiple :disabled="busy"><option v-for="(day, i) in ['周一','周二','周三','周四','周五','周六','周日']" :key="day" :value="i+1">{{ day }}</option></select></label>
      <label>排除行情态 <input v-model="regimes" :disabled="busy" placeholder="以逗号分隔" /></label>
      <label>额外滑点 (USD/手) <input v-model="slippage" type="number" min="0" step="any" :disabled="busy" /></label>
      <label>日止损 (USD) <input v-model="dailyStop" type="number" min="0.01" step="any" :disabled="busy" /></label>
      <button :disabled="busy || !jobId">{{ busy ? '计算中…' : '运行模拟' }}</button>
    </form>
    <p v-if="error" role="alert">{{ error }}</p>
    <Mt5ScenarioArchiveGuide :has-legacy="hasLegacy" :admission-error="isArchiveAdmissionError(error)" />
    <p v-if="!error && !result && !busy">选择已完成的任务后运行模拟。</p>
    <template v-if="result">
      <p>跳过 {{ result.excludedTradeCount }} 笔 · {{ result.disposition }}</p>
      <table>
        <thead><tr><th>指标</th><th>基线</th><th>模拟</th></tr></thead>
        <tbody><tr v-for="[name,key] in metrics" :key="key"><th>{{ name }}</th><td>{{ fmt(result.baseline[key], key === 'winRate') }}</td><td>{{ fmt(result.scenario[key], key === 'winRate') }}</td></tr></tbody>
      </table>
      <div v-if="result.baseline.curve.length || result.scenario.curve.length" ref="chartEl" class="chart" aria-label="基线与模拟累计盈亏对比"></div>
    </template>
  </section>
</template>

<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import { apiRequest } from '@/api/client';
import Mt5ScenarioArchiveGuide from './Mt5ScenarioArchiveGuide.vue';
import { isArchiveAdmissionError, isLegacyReport, scenarioArchiveLabel, type ScenarioArchiveOption } from './scenarioArchiveGuidance';
import { useECharts } from '@/composables/useECharts';

interface Metrics {
  tradeCount: number; netProfitUsd: number; maxDrawdownUsd: number; profitFactor?: number;
  winRate?: number; expectancyUsd?: number; bootstrapDrawdownP95Usd?: number;
  curve: {timestampMs: number; equityUsd: number}[];
}
const metrics = [
  ['交易数', 'tradeCount'], ['净收益 (USD)', 'netProfitUsd'], ['最大回撤 (USD)', 'maxDrawdownUsd'],
  ['盈利因子', 'profitFactor'], ['胜率', 'winRate'], ['每笔期望 (USD)', 'expectancyUsd'],
  ['Bootstrap 回撤 P95 (USD)', 'bootstrapDrawdownP95Usd']
] as const;
interface ScenarioJob { jobId: string; name?: string; archiveId?: string; formatDetected?: string }
const props = defineProps<{ jobs: ScenarioJob[]; archives?: ScenarioArchiveOption[] }>();
function archiveFor(job: ScenarioJob) {
  return props.archives?.find(archive => archive.archiveId === job.archiveId) || job;
}
const jobId = ref(''), regimes = ref('');
const hasLegacy = computed(() => {
  const job = props.jobs.find(item => item.jobId === jobId.value);
  return job ? isLegacyReport(archiveFor(job)) : false;
});
const sessions = ref<string[]>([]), weekdays = ref<number[]>([]);
const slippage = ref<number | ''>(''), dailyStop = ref<number | ''>('');
const busy = ref(false), error = ref('');
const result = ref<{disposition: string; baseline: Metrics; scenario: Metrics; excludedTradeCount: number}>();
const chartEl = ref<HTMLElement | null>(null);
const { render, dispose } = useECharts(chartEl, {onRender(chart) {
  if (!result.value) return;
  chart.setOption({useUTC: true, tooltip: {trigger: 'axis'}, legend: {}, xAxis: {type: 'time'},
    yAxis: {type: 'value', name: '累计盈亏 USD'},
    series: [result.value.baseline, result.value.scenario].map((m,i) => ({
      type: 'line', showSymbol: false, name: i === 0 ? '基线' : '模拟',
      data: m.curve.map(p => [p.timestampMs, p.equityUsd])
    }))}, true);
}});
watch([result, chartEl], () => { if(chartEl.value) render(); else dispose(); }, {flush:'post'});
watch([jobId, regimes, slippage, dailyStop, sessions, weekdays], () => { result.value = undefined; error.value = ''; });
function fmt(n?: number | null, pct = false) {
  return n == null || !Number.isFinite(n) ? '不可用' : pct ? (100*n).toFixed(1)+'%' : n.toLocaleString(undefined,{maximumFractionDigits:2});
}
async function run() {
  if (!jobId.value || busy.value) return;
  busy.value = true; error.value = ''; result.value = undefined;
  try {
    result.value = await apiRequest('/mt5/backtest/jobs/' + encodeURIComponent(jobId.value) + '/what-if', 'POST', {
      excludeSessions: sessions.value, excludeWeekdays: weekdays.value,
      excludeRegimes: regimes.value.toUpperCase().split(/[,，]/).map(x => x.trim()).filter(Boolean),
      extraSlippageUsdPerLot: slippage.value === '' ? undefined : slippage.value,
      dailyStopLossUsd: dailyStop.value === '' ? undefined : dailyStop.value
    });
  } catch (e) { error.value = e instanceof Error ? e.message : '计算失败'; }
  finally { busy.value = false; }
}
</script>

<style scoped>
.controls {display:flex; flex-wrap:wrap; align-items:end; gap:12px;}
label {display:grid; gap:4px;}
th, td {text-align:left; padding:4px 12px;}
.chart {height:320px; min-width:0;}
</style>
