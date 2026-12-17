<template>
  <section>
    <p>仅供人工复核。按 UTC 日期对齐交易已实现盈亏，建议不会写入或下发 MT5。</p>
    <form class="controls" @submit.prevent="run">
      <label>存档（至少选两份）
        <select v-model="ids" multiple :disabled="busy">
          <option v-for="archive in archives" :key="archive.archiveId" :value="archive.archiveId">{{ scenarioArchiveLabel(archive, archive.name || archive.archiveId) }}</option>
        </select>
      </label>
      <button :disabled="busy || ids.length < 2">{{ busy ? '分析中…' : '分析组合' }}</button>
    </form>
    <p v-if="error" role="alert">{{ error }}</p>
    <Mt5ScenarioArchiveGuide :has-legacy="hasLegacy" :admission-error="isArchiveAdmissionError(error)" />
    <p v-if="!error && !result && !busy">选择存档后可查看日收益相关性和组合回撤。</p>
    <template v-if="result">
      <p>对齐 {{ result.alignedDays }} 日 · 净收益 {{ fmt(result.netProfitUsd) }} USD · 最大回撤 {{ fmt(result.maxDrawdownUsd) }} USD</p>
      <div ref="chartEl" class="chart" aria-label="相关性热力图；空白表示不可用"></div>
      <p>相关性热力图中空白表示不可用。</p>
      <div v-if="result.curve?.length" ref="curveEl" class="chart" aria-label="组合累计盈亏曲线"></div>
      <table>
        <thead><tr><th>存档</th><th>建议权重</th><th>风险乘数</th><th>边际回撤 (USD)</th></tr></thead>
        <tbody><tr v-for="id in result.archiveIds" :key="id">
          <th>{{ archiveName(id) }}</th><td>{{ fmt(result.weights[id], true) }}</td>
          <td>{{ fmt(result.riskMultipliers[id]) }}</td><td>{{ fmt(result.marginalDrawdownUsd[id]) }}</td>
        </tr></tbody>
      </table>
      <template v-if="draft">
        <details><summary>预览 MR_RISK_MULT YAML 草稿</summary><pre>{{ draft }}</pre></details>
        <button type="button" @click="copy">复制草稿</button><span role="status">{{ copyStatus }}</span>
      </template>
    </template>
  </section>
</template>
<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import { apiRequest } from '@/api/client';
import Mt5ScenarioArchiveGuide from './Mt5ScenarioArchiveGuide.vue';
import { isArchiveAdmissionError, isLegacyReport, scenarioArchiveLabel, type ScenarioArchiveOption } from './scenarioArchiveGuidance';
import { useECharts } from '@/composables/useECharts';

interface Result {
  archiveIds: string[]; correlationMatrix: (number | null)[][];
  netProfitUsd: number; maxDrawdownUsd: number; alignedDays: number;
  weights: Record<string, number>; riskMultipliers: Record<string, number>;
  marginalDrawdownUsd: Record<string, number>;
  curve: {timestampMs:number; equityUsd:number}[];
}
const props = defineProps<{archives: ScenarioArchiveOption[]}>();
const ids = ref<string[]>([]), busy = ref(false), error = ref(''), copyStatus = ref('');
const hasLegacy = computed(() => props.archives.some(archive => ids.value.includes(archive.archiveId) && isLegacyReport(archive)));
const result = ref<Result>(), chartEl = ref<HTMLElement | null>(null);
const curveEl = ref<HTMLElement | null>(null);
function archiveName(id: string) { return props.archives.find(a => a.archiveId === id)?.name || id; }
function fmt(n?: number | null, pct = false) {
  return n == null || !Number.isFinite(n) ? '不可用' : pct ? (n*100).toFixed(1)+'%' : n.toFixed(2);
}
const {render,dispose} = useECharts(chartEl, {onRender(chart) {
  if (!result.value) return;
  const names = result.value.archiveIds.map(archiveName);
  const data = result.value.correlationMatrix.flatMap((row,y) => row.flatMap((v,x) => typeof v === 'number' && Number.isFinite(v) ? [[x,y,v]] : []));
  chart.setOption({tooltip: {}, grid: {containLabel:true, bottom:65},
    xAxis:{type:'category', data:names}, yAxis:{type:'category', data:names},
    visualMap:{min:-1,max:1,orient:'horizontal',left:'center',bottom:0,inRange:{color:['#3067b1','#d7e4dc','#bd4e35']}},
    series:[{type:'heatmap',data,label:{show:true,formatter:p=>Number((p.value as number[])[2]).toFixed(2)}}]},true);
}});
const {render:renderCurve,dispose:disposeCurve} = useECharts(curveEl,{onRender(chart) {
  chart.setOption({useUTC:true,tooltip:{trigger:'axis'},xAxis:{type:'time'},
    yAxis:{type:'value',name:'组合累计盈亏 USD'},series:[{type:'line',showSymbol:false,
      data:result.value?.curve.map(p=>[p.timestampMs,p.equityUsd]) || []}]},true);
}});
watch([result, chartEl], () => { if(chartEl.value) render(); else dispose(); }, {flush:'post'});
watch([result, curveEl], () => { if(curveEl.value) renderCurve(); else disposeCurve(); }, {flush:'post'});
watch(ids, () => {result.value = undefined; error.value = ''; copyStatus.value = '';});
const draft = computed(() => {
  if (!result.value) return '';
  const pairs = Object.entries(result.value.riskMultipliers).filter(([,v]) => Number.isFinite(v));
  if (!pairs.length) return '';
  return '# 人工复核草稿；按存档 ID 标记，不能直接作为 EA 配置使用\nMR_RISK_MULT:\n'
    + pairs.map(([id,v]) => '  '+JSON.stringify(id)+': '+v.toFixed(4)).join('\n');
});
async function copy() {
  try { await navigator.clipboard.writeText(draft.value); copyStatus.value='已复制草稿'; }
  catch { copyStatus.value='复制失败，可展开后手动复制'; }
}
async function run() {
  if (busy.value || ids.value.length < 2) return;
  busy.value=true; error.value=''; result.value=undefined; copyStatus.value='';
  try { result.value=await apiRequest('/mt5/backtest/portfolio-analysis','POST',{archiveIds:ids.value}); }
  catch(e) {error.value=e instanceof Error ? e.message : '分析失败';}
  finally {busy.value=false;}
}
</script>
<style scoped>
.controls {display:flex; flex-wrap:wrap; align-items:end; gap:12px;}
label {display:grid; gap:4px;}
th, td {text-align:left; padding:4px 12px;}
.chart {height:360px; min-width:0;}
</style>
