<template>
  <section class="accuracy-panel" aria-label="预测准确度" :aria-busy="loading">
    <header class="accuracy-header">
      <div>
        <h2>预测准确度</h2>
        <p>只统计已记录的前瞻及其事后验证，不代表交易胜率或实盘收益。</p>
      </div>
      <button type="button" :disabled="loading" @click="load">刷新准确度</button>
    </header>
    <p v-if="loading" role="status">正在读取预测评估…</p>
    <p v-else-if="failed" role="alert">暂时无法读取预测评估，请重试。</p>
    <p v-else-if="!summary?.overall.forecasts" role="status">暂无预测记录，无法计算准确度。</p>
    <template v-else-if="summary && metrics">
      <div class="accuracy-filters">
        <label>分组 <select v-model="group" @change="selectDefaultGroupValue">
          <option v-for="entry in availableGroups" :key="entry.key" :value="entry.key">{{ entry.label }}</option>
        </select></label>
        <label v-if="group !== 'overall'">类别 <select v-model="groupValue">
          <option v-for="value in groupValues" :key="value" :value="value">{{ value }}</option>
        </select></label>
      </div>
      <dl class="accuracy-metrics">
        <div><dt>预测样本</dt><dd>{{ metrics.forecasts }}</dd></div>
        <div><dt>已观测 / 待结算</dt><dd>{{ metrics.observed }} / {{ metrics.pending }}</dd></div>
        <div><dt>方向命中率</dt><dd>{{ rate(metrics.directionHitRate, metrics.costVerified) }}（n={{ metrics.costVerified }}）</dd></div>
        <div><dt>Brier 分数（越低越好）</dt><dd>{{ score(metrics.brierScore, metrics.costVerified) }}（n={{ metrics.costVerified }}）</dd></div>
        <div><dt>关键位触达</dt><dd>{{ metrics.levelTouched }} 次</dd></div>
        <div><dt>触达后反转 / 突破 / 未定</dt><dd>{{ metrics.levelReversals }} / {{ metrics.levelBreakouts }} / {{ metrics.levelInconclusive }}</dd></div>
        <div><dt>成本可靠 / 成本未经验证</dt><dd>{{ metrics.costVerified }} / {{ metrics.costUnverified }}</dd></div>
      </dl>
      <p>未经验证的成本可能来自模拟或估算，不能作为实盘成交凭证。</p>
      <p v-if="!metrics.observed" role="status">尚无已观测结果，不能计算命中率或校准分数。</p>
      <p v-else-if="!metrics.costVerified" role="status">已有观测结果，但暂无成本经验证的样本，不能计算命中率或校准分数。</p>
      <details v-if="calibrationRows.length">
        <summary>概率校准明细</summary>
        <div class="accuracy-table-wrap">
          <table>
            <caption>各概率区间的平均预测概率与实际发生率</caption>
            <thead><tr><th scope="col">方向</th><th scope="col">分箱</th><th scope="col">样本数</th><th scope="col">平均预测概率</th><th scope="col">实际发生率</th></tr></thead>
            <tbody>
              <tr v-for="row in calibrationRows" :key="row.direction + ':' + row.bin">
                <th scope="row">{{ row.direction }}</th><td>{{ row.bin * 10 }}%–{{ (row.bin + 1) * 10 }}%</td><td>{{ row.samples }}</td>
                <td>{{ rate(row.meanProbability, row.samples) }}</td>
                <td>{{ rate(row.observedFrequency, row.samples) }}</td>
              </tr>
            </tbody>
          </table>
        </div>
      </details>
      <p v-else>暂无概率校准样本。</p>
    </template>
  </section>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue';
import { apiRequest } from '@/api/client';

type CalibrationBin = {
  bin: number;
  samples: number;
  meanProbability: number | null;
  observedFrequency: number | null;
};

type Metrics = {
  forecasts: number;
  observed: number;
  pending: number;
  costVerified: number;
  costUnverified: number;
  directionHitRate: number | null;
  brierScore: number | null;
  levelTouched: number;
  levelReversals: number;
  levelBreakouts: number;
  levelInconclusive: number;
  reliability: Record<string, CalibrationBin[]>;
};
type Group = 'bySymbol' | 'bySession' | 'byEventType' | 'byModelSource' | 'bySourceType';
type Summary = { overall: Metrics } & Record<Group, Record<string, Metrics>>;
const groupOptions: Array<{ key: Group | 'overall'; label: string }> = [
  { key: 'overall', label: '全部' },
  { key: 'bySymbol', label: '品种' },
  { key: 'bySession', label: '交易时段' },
  { key: 'byEventType', label: '事件类型' },
  { key: 'byModelSource', label: '模型来源' },
  { key: 'bySourceType', label: '数据来源' }
];

const summary = ref<Summary>();
const loading = ref(false);
const failed = ref(false);
const group = ref<Group | 'overall'>('overall');
const groupValue = ref('');
const availableGroups = computed(() => groupOptions.filter(({ key }) => key === 'overall'
  || Object.keys(summary.value?.[key] ?? {}).length > 0
));
const groups = computed(() => group.value === 'overall' ? {} : summary.value?.[group.value] ?? {});
const groupValues = computed(() => Object.keys(groups.value).sort());
const metrics = computed(() => group.value === 'overall'
  ? summary.value?.overall
  : groups.value[groupValue.value] ?? groups.value[groupValues.value[0]]);
const calibrationRows = computed(() => Object.entries(metrics.value?.reliability ?? {}).flatMap(([direction, bins]) =>
  bins.filter(bin => bin.samples > 0).map(bin => ({ direction, ...bin }))
));

function selectDefaultGroupValue() {
  groupValue.value = groupValues.value[0] ?? '';
}

async function load() {
  if (loading.value) return;
  loading.value = true;
  failed.value = false;
  try {
    const result = await apiRequest<Summary>('/forecast/accuracy');
    if (!result?.overall) throw new Error('Missing accuracy summary');
    summary.value = result;
    if (group.value !== 'overall' && !Object.keys(result[group.value] ?? {}).length) {
      group.value = 'overall';
    }
    if (!groups.value[groupValue.value]) selectDefaultGroupValue();
  } catch {
    failed.value = true;
  } finally {
    loading.value = false;
  }
}

function score(value: number | null, samples: number): string {
  return samples > 0 && typeof value === 'number' && Number.isFinite(value) ? value.toFixed(3) : '—';
}
function rate(value: number | null, samples: number): string {
  return samples > 0 && typeof value === 'number' && Number.isFinite(value) ? (value * 100).toFixed(1) + '%' : '—';
}

onMounted(load);
</script>

<style scoped>
.accuracy-panel {
  background: var(--bg-card);
  color: var(--text-primary);
  border: 1px solid var(--border-color);
  border-radius: var(--radius-card);
  padding: 16px;
  min-width: 0;
}
.accuracy-header { display: flex; justify-content: space-between; flex-wrap: wrap; align-items: start; gap: 8px; }
.accuracy-header h2 { font-size: 16px; margin: 0; }
.accuracy-panel p { font-size: 13px; margin: 8px 0; color: var(--text-secondary); }
.accuracy-panel [role='alert'] { color: var(--apple-red); }
.accuracy-filters { display: flex; flex-wrap: wrap; gap: 12px; margin-block: 10px; }
button, select {
  padding: 4px 8px;
  font: inherit;
  color: var(--text-primary);
  background: var(--bg-card-2);
  border: 1px solid var(--border-strong);
  border-radius: var(--radius-sm);
}
button:enabled, select, summary { cursor: pointer; }
button:disabled { opacity: .6; }
:where(button, select, summary):focus-visible { outline: 2px solid var(--apple-blue); outline-offset: 2px; }
.accuracy-metrics { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(150px, 100%), 1fr)); gap: 8px; }
.accuracy-metrics div { background: var(--bg-subtle); border-radius: var(--radius-sm); padding: 8px; }
.accuracy-metrics dt, caption { color: var(--text-secondary); font-size: 13px; }
.accuracy-metrics dd { margin: 2px 0 0; font-variant-numeric: tabular-nums; }
.accuracy-table-wrap { overflow: auto; }
table { border-collapse: collapse; width: 100%; text-align: left; font-variant-numeric: tabular-nums; }
caption { text-align: left; margin-block: 6px; }
td, th { border-bottom: 1px solid var(--border-color); padding: 4px 8px; white-space: nowrap; }
</style>
