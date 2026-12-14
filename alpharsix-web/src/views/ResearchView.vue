<template>
  <div class="page-section">
    <el-card shadow="never">
      <template #header>
        <div class="card-hdr">
          <span class="card-hdr-title">AlphaRsiX 研究中心 · ALPHA-001</span>
          <el-button :loading="busy" @click="refresh">刷新</el-button>
        </div>
      </template>
      <p>研究 M5 首次进入高波动趋势后，H1 同向与逆向组的 15 分钟净收益差异。</p>
      <el-alert v-if="error" :title="error" type="error" :closable="false" />
      <el-alert v-else-if="data?.disabled" type="info" title="研究库未启用。离线开发报告可通过研究 CLI 生成。" :closable="false" />
      <template v-else-if="data">
        <div v-if="data.manage" class="actions">
          <el-select v-model="experiment" placeholder="选择已审批的冻结实验" style="max-width:380px">
            <el-option v-for="id in data.experiments || []" :key="id" :label="id" :value="id" />
          </el-select>
          <el-button type="primary" :disabled="!experiment || busy" @click="submit">提交实验</el-button>
          <el-tag type="info">待投递事件 {{ data.pending }}</el-tag>
        </div>
        <el-table :data="data.tasks" empty-text="当前权限下暂无实验" stripe>
          <el-table-column label="任务" prop="id" min-width="180" show-overflow-tooltip />
          <el-table-column label="队列" width="94"><template #default="{ row }">{{ row.queue_code === 'BLIND' ? '保留区' : '开发区' }}</template></el-table-column>
          <el-table-column label="状态" prop="state" width="134" />
          <el-table-column label="尝试" prop="lease_epoch" width="70" />
          <el-table-column label="提交时间（UTC）" min-width="180">
            <template #default="{ row }">{{ new Date(row.created_at).toISOString().slice(0,19).replace('T',' ') }}</template>
          </el-table-column>
          <el-table-column label="复核" width="200">
            <template #default="{ row }">
              <el-button v-if="row.summary" link type="primary" @click="selected = row.id">查看摘要</el-button>
              <el-tag v-if="row.published" type="success">已发布</el-tag>
              <el-popconfirm v-else-if="data.manage && row.summary && selected === row.id"
                title="已复核汇总并同意向本空间读者发布？" @confirm="change(row.id,'publish')">
                <template #reference><el-button :disabled="busy" link type="primary">确认发布</el-button></template>
              </el-popconfirm>
              <el-button v-if="data.manage && ['QUEUED','RUNNING'].includes(row.state)" :disabled="busy"
                         link type="danger" @click="change(row.id,'cancel')">取消</el-button>
            </template>
          </el-table-column>
        </el-table>
      </template>
    </el-card>
    <el-card v-if="summary" shadow="never">
      <template #header><b>分组复核 · {{ summary.classification }} · {{ summary.samples }} 个候选事件</b></template>
      <el-alert title="开发样本与合成数据仅用于流程验证。空值代表证据不足或不可计算。" :closable="false" />
      <el-table :data="Object.entries(summary.results).map(([symbol, row]) => ({symbol, ...row}))">
        <el-table-column prop="symbol" label="品种" />
        <el-table-column v-for="(name, field) in columns" :key="field" :label="name" align="right">
          <template #default="{ row }">{{ formatValue(row[field]) }}</template>
        </el-table-column>
      </el-table>
    </el-card>
  </div>
</template>
<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue';
import { apiRequest } from '@/api/client';

type Summary = { classification: string; samples: number; results: Record<string, Record<string, number | null>> };
type Status = { disabled?: boolean; manage?: boolean; pending?: number; experiments?: string[];
  tasks: Array<{ id: string; summary?: Summary }> };
const columns = { A:'全部 A', B:'同向 B', C:'逆向 C', D:'中性 D', coverage:'覆盖率', delta:'B−C (bp)', rankIC:'RankIC', holm:'校正 p' };
const data = ref<Status>();
const busy = ref(false);
const error = ref('');
const selected = ref('');
const experiment = ref('');
const summary = computed(() => data.value?.tasks?.find(row => row.id === selected.value)?.summary);
const formatValue = (v: number | null) => v == null ? '—' : v.toLocaleString('zh-CN',{maximumFractionDigits:5});
let generation = 0;
async function refresh(action?: unknown) {
  if (busy.value) return;
  const current = ++generation;
  busy.value = true;
  error.value = '';
  try {
    if (typeof action === 'function') await action();
    const next = await apiRequest<Status>('/research');
    if (current === generation) {
      data.value = next;
      if (!next.experiments?.includes(experiment.value)) experiment.value = '';
    }
  } catch (e) {
    data.value = undefined;
    experiment.value = selected.value = '';
    error.value = e instanceof Error ? e.message : '读取失败';
  } finally { busy.value = false; }
}
function submit() {
  const id = experiment.value;
  return refresh(async () => {
    const res = await fetch('/api/research/tasks', {
      method: 'POST', credentials: 'same-origin', headers: { 'Content-Type':'application/json', 'Idempotency-Key':id },
      body: JSON.stringify({experiment:id})
    });
    if (!res.ok) throw new Error('提交失败，请检查研究授权和队列状态。');
  });
}
function change(id:string, action:'publish'|'cancel') {
  return refresh(() => apiRequest('/research/tasks/'+id+'/'+action,'POST'));
}
let timer: number;
onMounted(() => { refresh(); timer = window.setInterval(() => refresh(), 15000); });
onUnmounted(() => { generation++; window.clearInterval(timer); });
</script>
<style scoped>
.actions { display:flex; align-items:center; gap:12px; flex-wrap:wrap; margin:16px 0; }
p { line-height:1.7; margin:0 0 16px; }
</style>
