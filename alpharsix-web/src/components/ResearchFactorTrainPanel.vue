<template>
  <el-card shadow="never" aria-label="因子训练计算">
    <template #header><strong>内置因子训练计算</strong></template>
    <el-alert type="info" :closable="false"
      title="只用已登记并审批的 TRAIN 数据。一次冻结实验计算两项指标；切换因子只切换结果视图，不重复计算。" />
    <el-alert v-if="error" type="error" :closable="false" :title="error" />
    <p v-if="status?.disabled">受管研究库未启用。</p>
    <template v-else-if="status">
      <el-alert v-if="!status.queueEnabled" type="warning" :closable="false" title="DEV 队列未启用，不能提交计算。" />
      <p v-if="!status.registrations.length">没有已审批的 TRAIN 实验。请先由研究管理员登记训练数据并冻结方案。</p>
      <div class="actions">
        <el-select v-model="factor" aria-label="内置因子" style="width: 235px">
          <el-option label="MTF-01 · 多周期同向" value="mtf_01" />
          <el-option label="REV-01 · VWAP 偏离" value="rev_01" />
        </el-select>
        <el-select v-model="experiment" aria-label="已登记训练实验" placeholder="选择已登记训练数据与冻结方案"
          filterable style="width: min(520px, 100%)">
          <el-option v-for="item in status.registrations" :key="item.experiment"
            :label="registrationLabel(item)" :value="item.experiment" />
        </el-select>
        <el-button type="primary" :disabled="!ready || busy" @click="submit">
          提交计算
        </el-button>
      </div>
      <el-table :data="status.tasks" size="small" empty-text="暂无 TRAIN 任务">
        <el-table-column prop="state" label="任务状态" width="125" />
        <el-table-column label="训练数据">
          <template #default="{ row }">{{ row.dataset.slice(0, 8) }} / {{ row.experiment.slice(0, 8) }}</template>
        </el-table-column>
        <el-table-column label="提交时间（UTC）">
          <template #default="{ row }">{{ formatUtc(row.createdAt) }}</template>
        </el-table-column>
        <el-table-column label="结果" width="135">
          <template #default="{ row }">
            <el-button link type="primary" @click="selected = row.id">查看结果</el-button>
          </template>
        </el-table-column>
      </el-table>
      <p v-if="selectedTask && !summary" role="status">
        任务状态：{{ selectedTask.state }}。暂无经过校验的结果。
      </p>
      <p v-else-if="selected && !selectedTask" role="status">已记录任务 {{ selected }}；若不在最近 50 条中，请到研究任务页核对。</p>
      <template v-if="summary">
        <h3>{{ factor === 'mtf_01' ? 'MTF-01 · 多周期同向' : 'REV-01 · VWAP 偏离' }} · TRAIN</h3>
        <p>候选事件 {{ summary.samples }}，仅供训练研究，不代表盲测通过或实盘盈利。</p>
        <el-table :data="rows" size="small">
          <el-table-column prop="symbol" label="品种" />
          <el-table-column v-for="col in columns" :key="col.key" :label="col.label" align="right">
            <template #default="{ row }">{{ metric(row.metrics[col.key]) }}</template>
          </el-table-column>
        </el-table>
      </template>
    </template>
    <el-button size="small" :loading="busy" @click="refresh">刷新训练任务</el-button>
  </el-card>
</template>

<script setup lang="ts">
import { computed, onUnmounted, ref } from 'vue';
import { apiRequest, formatUtc } from '@/api/client';
import { usePolling } from '@/composables/usePolling';

type Factor = 'mtf_01' | 'rev_01';
type Registration = { experiment: string; dataset: string; startMs: number; endMs: number; symbols: string[] };
type Summary = { classification: string; samples: number; results: Record<string, Record<string, number | null>> };
type Task = { id: string; state: string; experiment: string; dataset: string; createdAt: string; summary?: Summary };
type Status = { disabled?: boolean; queueEnabled?: boolean; registrations: Registration[]; tasks: Task[] };

const endpoint = '/research/factor-train';
const status = ref<Status>();
const factor = ref<Factor>('mtf_01');
const experiment = ref('');
const selected = ref('');
const busy = ref(false);
const error = ref('');
let active = true;
const ready = computed(() => status.value?.queueEnabled
  && status.value.registrations.some((r) => r.experiment === experiment.value));
const selectedTask = computed(() => status.value?.tasks.find((t) => t.id === selected.value));
const summary = computed(() => selectedTask.value?.summary?.classification === 'TRAIN' ? selectedTask.value.summary : null);
const rows = computed(() => Object.entries(summary.value?.results || {}).map(([symbol, metrics]) => ({ symbol, metrics })));
const columns = computed(() => factor.value === 'mtf_01'
  ? [{ key: 'A', label: '全部 A' }, { key: 'B', label: '同向 B' }, { key: 'C', label: '反向 C' },
    { key: 'coverage', label: '覆盖率（比例）' }, { key: 'delta', label: 'B−C (bp)' }, { key: 'holm', label: '校正 p' }]
  : [{ key: 'A', label: '全部有效事件 A' }, { key: 'rankIC', label: 'RankIC' }]);

function metric(value: number | null) {
  return value == null ? '—' : value.toLocaleString('zh-CN', { maximumFractionDigits: 5 });
}
function registrationLabel(item: Registration) {
  return item.symbols.join('/') + ' · ' + formatUtc(item.startMs) + ' 至 ' + formatUtc(item.endMs)
    + ' · ' + item.dataset.slice(0, 8) + '/' + item.experiment.slice(0, 8);
}
async function load() {
  let next: Status;
  try {
    next = await apiRequest<Status>(endpoint);
  } catch (e) {
    status.value = undefined;
    throw e;
  }
  if (!active) return;
  status.value = next;
  if (!next.registrations?.some((r) => r.experiment === experiment.value)) experiment.value = '';
}
async function run(action: () => Promise<void>) {
  if (busy.value) return;
  busy.value = true;
  error.value = '';
  try {
    await action();
  } catch (e) {
    if (active) error.value = e instanceof Error ? e.message : '研究请求失败';
  } finally {
    busy.value = false;
  }
}
function refresh() { return run(load); }
function submit() {
  if (!ready.value) return;
  const payload = { experiment: experiment.value, factor: factor.value };
  return run(async () => {
    const submitted = await apiRequest<{ id: string; factor: Factor }>(endpoint, 'POST', payload);
    if (!active) return;
    selected.value = submitted.id;
    await load();
  });
}
usePolling(refresh, 15000);
onUnmounted(() => { active = false; });
</script>

<style scoped>
.actions { display: flex; flex-wrap: wrap; align-items: center; gap: 10px; margin: 12px 0; }
.el-alert { margin: 8px 0; }
</style>
