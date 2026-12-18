<template>
  <section class="comparison-panel" aria-label="比较已完成版本">
    <h3>并排比较已完成版本</h3>
    <div class="comparison-options">
      <label>版本 A
        <select v-model="leftId">
          <option value="">请选择</option>
          <option v-for="id in versions" :key="id" :value="id">{{ id }}</option>
        </select>
      </label>
      <label>版本 B
        <select v-model="rightId">
          <option value="">请选择</option>
          <option v-for="id in versions" :key="id" :value="id">{{ id }}</option>
        </select>
      </label>
    </div>
    <el-button class="compare-action" size="small" type="primary" :disabled="loading || !leftId || !rightId || leftId === rightId" @click="compare">
      {{ loading ? '正在读取' : '比较版本' }}
    </el-button>
    <el-alert v-if="error" type="error" :closable="false" :title="error" />
    <template v-if="pair">
      <p v-if="incomparable" role="status">数据版本或成交假设不同，不可直接比较结果。</p>
      <p v-else role="status">同一演示数据与成交假设，可核对规则差异；不表示策略优劣。</p>
      <div class="comparison-table">
        <table>
          <caption>冻结版本 · 合成演示／证据不足</caption>
          <thead><tr><th scope="col">项目</th><th scope="col">版本 A</th><th scope="col">版本 B</th></tr></thead>
          <tbody>
            <tr><th scope="row">数据版本</th><td>{{ pair[0].dataVersion }}</td><td>{{ pair[1].dataVersion }}</td></tr>
            <tr><th scope="row">卡片指纹</th><td><code>{{ pair[0].cardHash }}</code></td><td><code>{{ pair[1].cardHash }}</code></td></tr>
            <tr v-for="[key, label] in demoRuleFields" :key="key" :class="{ 'rule-changed': pair[0].card[key] !== pair[1].card[key] }">
              <th scope="row">{{ label }}<strong v-if="pair[0].card[key] !== pair[1].card[key]"> · 有变更</strong></th>
              <td>{{ pair[0].card[key] }}</td><td>{{ pair[1].card[key] }}</td>
            </tr>
            <tr><th scope="row">演示事件数</th><td>{{ pair[0].result.events }}</td><td>{{ pair[1].result.events }}</td></tr>
          </tbody>
        </table>
        <table>
          <caption>共同分组 · 格内为事件数 / 顺势数 / 模拟净均值（USD）</caption>
          <thead><tr><th scope="col">方向 / 价位 / 阈值（USD）</th><th scope="col">版本 A</th><th scope="col">版本 B</th></tr></thead>
          <tbody>
            <tr v-for="row in matched" :key="row.key">
              <th scope="row">{{ directionLabels[row.a.direction] }} / {{ bandLabels[row.a.band] }} / {{ row.a.thresholdUsd }}</th>
              <td>{{ describe(row.a) }}</td><td>{{ describe(row.b) }}</td>
            </tr>
            <tr v-if="matched.length === 0"><td colspan="3">没有共同的价位、方向和阈值分组。</td></tr>
          </tbody>
        </table>
      </div>
    </template>
  </section>
</template>

<script setup lang="ts">
import { computed, onUnmounted, ref, watch } from 'vue';
import type { DialogueCell, DialogueRun } from '@/api/dialogueResearch';
import { completedDemo, demoRuleFields } from '@/api/dialogueReceipts';

const props = defineProps<{ versions: string[]; read: (id: string) => Promise<DialogueRun> }>();
const leftId = ref('');
const rightId = ref('');
const loading = ref(false);
const error = ref('');
const pair = ref<[Completed, Completed]>();
type Completed = DialogueRun & { result: NonNullable<DialogueRun['result']> };
const bandLabels = { LOW: '低位', MID: '中部', HIGH: '高位' };
const directionLabels = { LONG: '向上', SHORT: '向下' };
let epoch = 0;

const incomparable = computed(() => {
  if (!pair.value) return false;
  const [a, b] = pair.value;
  return a.dataVersion !== b.dataVersion || a.card.delayMs !== b.card.delayMs ||
    a.card.quoteAgeMs !== b.card.quoteAgeMs || a.card.commissionUsd !== b.card.commissionUsd ||
    a.card.slippageUsd !== b.card.slippageUsd;
});

const cellKey = (cell: DialogueCell) => [cell.direction, cell.band, cell.thresholdUsd].join(':');
const matched = computed(() => {
  if (!pair.value) return [];
  const [a, b] = pair.value;
  const index = new Map(b.result.cells.map(c => [cellKey(c), c]));
  return a.result.cells.flatMap(cell => {
    const key = cellKey(cell);
    const counterpart = index.get(key);
    return counterpart ? [{ key, a: cell, b: counterpart }] : [];
  });
});

function describe(cell: DialogueCell) {
  return cell.events ? [cell.events, cell.hits, cell.netMeanUsd?.toFixed(3) ?? '—'].join(' / ') : '—';
}

function invalidate() {
  epoch++;
  pair.value = undefined;
  loading.value = false;
  error.value = '';
}

watch([leftId, rightId], invalidate, { flush: 'sync' });
watch(() => props.versions, versions => {
  if (!versions.includes(leftId.value)) leftId.value = '';
  if (!versions.includes(rightId.value)) rightId.value = '';
}, { flush: 'sync' });
onUnmounted(invalidate);

async function compare() {
  const left = leftId.value;
  const right = rightId.value;
  if (loading.value || !left || !right || left === right) return;
  const request = ++epoch;
  error.value = '';
  loading.value = true;
  pair.value = undefined;
  try {
    const [a, b] = await Promise.all([props.read(left), props.read(right)]);
    if (request !== epoch) return;
    if (a.id !== left || b.id !== right || !completedDemo(a) || !completedDemo(b))
      throw new Error('只能比较当前会话中已完成的合成演示版本。');
    pair.value = [a, b];
  } catch (e) {
    if (request === epoch) error.value = e instanceof Error ? e.message : '无法读取版本';
  } finally {
    if (request === epoch) loading.value = false;
  }
}
</script>

<style scoped>
.comparison-panel { margin-top: 16px; padding-top: 16px; border-top: 1px solid var(--el-border-color-lighter); }
.comparison-panel h3 { margin: 0 0 12px; font-size: 14px; }
.comparison-options { display: flex; flex-wrap: wrap; gap: 8px 12px; margin-bottom: 8px; }
.comparison-options label { display: grid; gap: 4px; min-width: 0; max-width: 100%; color: var(--el-text-color-regular); }
.comparison-options select { width: 100%; color: var(--el-text-color-regular); background: var(--el-fill-color-blank); border: 1px solid var(--el-border-color); padding: 7px 10px; border-radius: var(--el-border-radius-base); }
.comparison-options select:focus-visible { outline: 2px solid var(--el-color-primary); outline-offset: 1px; }
.compare-action { margin-bottom: 8px; }
.comparison-table { overflow-x: auto; }
.comparison-table table { width: 100%; table-layout: fixed; border-collapse: collapse; margin-bottom: 12px; }
.comparison-table :is(th, td) { border-bottom: 1px solid var(--el-border-color-lighter); padding: 8px 10px; text-align: left; overflow-wrap: anywhere; }
.comparison-table thead { background: var(--el-fill-color-light); color: var(--el-text-color-secondary); }
.comparison-table caption { text-align: left; padding: 8px 0; color: var(--el-text-color-secondary); font-size: 12px; }
.rule-changed { background: var(--el-color-warning-light-9); }
</style>
