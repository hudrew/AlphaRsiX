<template>
  <div class="page-section">
    <AdminPageHeader
      :title="activeTab === 'dialogue' ? '对话式因子研究' : activeTab === 'factors' ? '内置因子训练计算' : activeTab === 'plan' ? '研究计划与离线报告' : 'Alpha 隔离研究与审批发布'"
      :subtitle="activeTab === 'dialogue' ? 'XAUUSD.s 秒级动量 · 隔离合成演示' : activeTab === 'factors' ? '使用已登记 TRAIN 数据运行冻结实验' : activeTab === 'plan' ? '维护单品种先行研究试点计划并审阅离线统计验收报告' : '隔离态研究任务队列、DEV/BLIND 边界治理与人工复核发布'"
      :icon="activeTab === 'plan' ? 'Reading' : 'Checked'"
    >
      <template #tags>
        <el-tag v-if="activeTab === 'dialogue'" size="small" type="warning" effect="plain">合成演示</el-tag>
        <el-tag v-else size="small" :type="!data || data.disabled || readError ? 'info' : 'success'" effect="plain">
          {{ readError ? '任务列表未刷新' : !data ? '尚未取得研究状态' : data.disabled ? '受管研究库未启用' : '隔离研究库在线' }}
        </el-tag>
      </template>
      <template #actions>
        <el-radio-group v-model="activeTab" size="small">
          <el-radio-button value="tasks">研究任务与审批发布</el-radio-button>
          <el-radio-button value="dialogue">对话研究</el-radio-button>
          <el-radio-button value="factors">内置因子训练计算</el-radio-button>
          <el-radio-button value="plan">研究计划与离线报告</el-radio-button>
        </el-radio-group>
        <el-button v-if="activeTab !== 'dialogue'" size="small" :loading="busy" @click="refresh">刷新</el-button>
      </template>
    </AdminPageHeader>

    <template v-if="activeTab === 'tasks'">
      <!-- KPI SUMMARY STRIP -->
      <div class="kpi-grid">
        <div class="kpi-box">
          <div class="kpi-label">受管实验任务总数</div>
          <div class="kpi-val mono">{{ taskList.length }}</div>
          <div class="kpi-sub">DEV 开发区 {{ devTaskCount }} · BLIND 保留区 {{ blindTaskCount }}</div>
        </div>
        <div class="kpi-box">
          <div class="kpi-label">已复核发布报告</div>
          <div class="kpi-val mono" style="color: var(--apple-green)">{{ publishedCount }}</div>
          <div class="kpi-sub">发布前强制经服务端制品清单逐文件核验</div>
        </div>
        <div class="kpi-box">
          <div class="kpi-label">待投递事件队列</div>
          <div class="kpi-val mono" style="color: var(--apple-blue)">{{ data?.pending ?? 0 }}</div>
          <div class="kpi-sub">隔离库 Outbox 与租约状态实时同步</div>
        </div>
        <div class="kpi-box">
          <div class="kpi-label">可提交冻结实验数</div>
          <div class="kpi-val mono">{{ (data?.experiments || []).length }}</div>
          <div class="kpi-sub">{{ data?.manage ? '当前具备管理审批权限' : '只读读者权限' }}</div>
        </div>
      </div>

      <el-card shadow="never">
        <template #header>
          <div class="card-hdr">
            <span class="card-hdr-title">隔离研究实验队列与人工审批发布</span>
            <span class="hint-text">评估 M5 首次进入高波动趋势后，H1 同向与逆向组的 15 分钟净收益差异</span>
          </div>
        </template>

        <p v-if="actionResult" role="status">{{ actionResult }}</p>
        <el-alert v-if="actionError" :title="actionError" type="error" :closable="false" />
        <el-alert v-if="readError" :title="readError" :type="data ? 'warning' : 'error'" :closable="false" />
        <el-alert
          v-if="data?.disabled"
          type="info"
          title="研究库未启用。离线开发报告可通过研究 CLI 生成，并在「研究计划与离线报告」页签查看。"
          :closable="false"
          style="margin-bottom: 12px"
        />

        <template v-else-if="data">
          <div v-if="data.manage" class="actions">
            <el-select v-model="experiment" size="small" placeholder="选择已审批的冻结实验" style="width: 340px">
              <el-option v-for="id in data.experiments || []" :key="id" :label="id" :value="id" />
            </el-select>
            <el-button size="small" type="primary" :disabled="!experiment || actionBlocked" @click="submit">提交实验</el-button>
            <el-tag size="small" type="info" effect="plain">待投递事件 {{ data.pending }}</el-tag>
          </div>

          <el-table :data="data.tasks" size="small" empty-text="当前权限下暂无研究实验记录" stripe>
            <el-table-column label="任务 ID" prop="id" min-width="180" show-overflow-tooltip>
              <template #default="{ row }"><code class="mono">{{ row.id }}</code></template>
            </el-table-column>
            <el-table-column label="隔离队列" width="100">
              <template #default="{ row }">
                <el-tag size="small" :type="row.queue_code === 'BLIND' ? 'warning' : 'primary'" effect="plain">
                  {{ row.queue_code === 'BLIND' ? '保留区' : '开发区' }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column label="状态" prop="state" width="134">
              <template #default="{ row }">
                <el-tag
                  size="small"
                  effect="plain"
                  :type="row.state === 'COMPLETED' ? 'success' : row.state === 'FAILED' ? 'danger' : 'warning'"
                >
                  {{ row.state }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column label="尝试" prop="lease_epoch" width="70" align="right" />
            <el-table-column label="提交时间（UTC）" min-width="180">
              <template #default="{ row }"><span class="mono">{{ formatUtc(row.created_at) }}</span></template>
            </el-table-column>
            <el-table-column label="复核与操作" width="210" align="right">
              <template #default="{ row }">
                <el-button v-if="row.summary" link type="primary" size="small" @click="selected = row.id">查看摘要</el-button>
                <el-tag v-if="row.published" size="small" type="success" style="margin-left: 6px">已发布</el-tag>
                <el-popconfirm
                  v-else-if="data.manage && row.summary && selected === row.id"
                  title="已复核汇总并同意向本空间读者发布？"
                  @confirm="change(row.id, 'publish')"
                >
                  <template #reference>
                    <el-button :disabled="actionBlocked" link type="primary" size="small">确认发布</el-button>
                  </template>
                </el-popconfirm>
                <el-button
                  v-if="data.manage && ['QUEUED', 'RUNNING'].includes(row.state)"
                  :disabled="actionBlocked"
                  link
                  type="danger"
                  size="small"
                  @click="change(row.id, 'cancel')"
                >
                  取消
                </el-button>
              </template>
            </el-table-column>
          </el-table>
        </template>
      </el-card>

      <el-card v-if="summary" shadow="never">
        <template #header>
          <span class="card-hdr-title">分组复核 · {{ summary.classification }} · {{ summary.samples }} 个候选事件</span>
        </template>
        <el-alert
          title="开发样本与合成数据仅用于流程验证。空值代表证据不足或不可计算。"
          :closable="false"
          style="margin-bottom: 12px"
        />
        <el-table :data="Object.entries(summary.results).map(([symbol, row]) => ({ symbol, ...row }))" size="small" stripe>
          <el-table-column prop="symbol" label="品种" width="100">
            <template #default="{ row }"><b class="mono">{{ row.symbol }}</b></template>
          </el-table-column>
          <el-table-column v-for="(name, field) in columns" :key="field" :label="name" align="right">
            <template #default="{ row }"><span class="mono">{{ formatValue(row[field]) }}</span></template>
          </el-table-column>
        </el-table>
      </el-card>
    </template>

    <ResearchDialoguePanel v-else-if="activeTab === 'dialogue'" />
    <template v-else-if="activeTab === 'factors'">
      <ResearchFactorTrainPanel />
    </template>
    <template v-else>
      <ResearchPlanCard />
      <ResearchOfflinePanel />
    </template>
  </div>
</template>

<script setup lang="ts">
import { useCopilotPageContext } from '@/composables/useCopilotPageContext';
import { approvedTrainId } from '@/stores/copilotContextStore';
import { useAlpharsixStore } from '@/stores/alpharsixStore';
import { computed, defineAsyncComponent, onUnmounted, ref } from 'vue';
import { apiRequest, formatUtc } from '@/api/client';
import { usePolling } from '@/composables/usePolling';
import { useUrlTab } from '@/composables/useUrlTab';
import AdminPageHeader from '@/components/AdminPageHeader.vue';
import ResearchFactorTrainPanel from '@/components/ResearchFactorTrainPanel.vue';
import ResearchPlanCard from '@/components/ResearchPlanCard.vue';
import ResearchOfflinePanel from '@/components/ResearchOfflinePanel.vue';

type Summary = { classification: string; samples: number; results: Record<string, Record<string, number | null>> };
type TaskRow = { id: string; queue_code?: string; state?: string; published?: boolean; summary?: Summary };
type Status = { disabled?: boolean; manage?: boolean; pending?: number; experiments?: string[]; tasks: TaskRow[] };

const columns = { A: '全部 A', B: '同向 B', C: '逆向 C', D: '中性 D', coverage: '覆盖率', delta: 'B−C (bp)', rankIC: 'RankIC', holm: '校正 p' };
const ResearchDialoguePanel = defineAsyncComponent(() => import('@/components/ResearchDialoguePanel.vue'));
const { activeTab } = useUrlTab(['tasks', 'plan', 'factors', 'dialogue'] as const, 'tasks');
const data = ref<Status>();
const busy = ref(false);
const readError = ref('');
const actionError = ref('');
const actionResult = ref('');
const actionBlocked = computed(() => busy.value || !!readError.value || !data.value?.manage);
const selected = ref('');
const experiment = ref('');

const taskList = computed(() => data.value?.tasks || []);
const devTaskCount = computed(() => taskList.value.filter((t) => t.queue_code !== 'BLIND').length);
const blindTaskCount = computed(() => taskList.value.filter((t) => t.queue_code === 'BLIND').length);
const publishedCount = computed(() => taskList.value.filter((t) => t.published).length);
const selectedTask = computed(() => taskList.value.find((row) => row.id === selected.value));
const summary = computed(() => selectedTask.value?.summary);
const marketStore = useAlpharsixStore();
useCopilotPageContext('research', () => {
  const trialId = activeTab.value === 'tasks' && !readError.value ? approvedTrainId(selectedTask.value) : undefined;
  const allowedSymbols = trialId ? Object.keys(selectedTask.value?.summary?.results ?? {}) : [];
  const symbol = allowedSymbols.includes(marketStore.selectedChartSymbol)
    ? marketStore.selectedChartSymbol : (allowedSymbols[0] || '');
  return {symbol,timeframe:'M5',trialId};
});
const formatValue = (v: number | null) => (v == null ? '—' : v.toLocaleString('zh-CN', { maximumFractionDigits: 5 }));

let active = true;
const errorText = (e: unknown) => e instanceof Error ? e.message : '请求失败';

async function readStatus() {
  try {
    const next = await apiRequest<Status>('/research');
    if (!next?.disabled && !Array.isArray(next?.tasks)) throw new Error('研究状态响应无效');
    if (!active) return;
    data.value = next;
    readError.value = '';
    if (!next.experiments?.includes(experiment.value)) experiment.value = '';
    if (!next.tasks?.some(row => row.id === selected.value)) selected.value = '';
  } catch (e) {
    if (!active) return;
    const status = (e as { status?: number } | null)?.status;
    if (status === 401 || status === 403) {
      data.value = undefined;
      experiment.value = selected.value = '';
      actionResult.value = '';
    }
    readError.value = (data.value ? '列表未刷新，显示上次成功读取的结果：' : '无法读取任务列表：') + errorText(e);
  }
}

async function refresh() {
  if (busy.value) return;
  busy.value = true;
  try {
    await readStatus();
  } finally {
    busy.value = false;
  }
}

async function mutate(action: () => Promise<unknown>, confirmed: string) {
  if (actionBlocked.value) return;
  busy.value = true;
  actionError.value = actionResult.value = '';
  try {
    await action();
    if (active) actionResult.value = confirmed;
  } catch (e) {
    if (active) actionError.value = '未能确认操作结果，请核对任务列表：' + errorText(e);
  } finally {
    try {
      if (active) await readStatus();
    } finally {
      busy.value = false;
    }
  }
}

function submit() {
  const id = experiment.value;
  if (!id) return;
  return mutate(() => apiRequest('/research/tasks', 'POST', { experiment: id }, { 'Idempotency-Key': id }),
    '实验已提交。');
}

function change(id: string, action: 'publish' | 'cancel') {
  return mutate(() => apiRequest(`/research/tasks/${encodeURIComponent(id)}/${action}`, 'POST'),
    action === 'publish' ? '发布操作已确认。' : '取消操作已确认。');
}

usePolling(() => { if (activeTab.value !== 'dialogue') return refresh(); }, 15000);
onUnmounted(() => { active = false; });
</script>

<style scoped>
.actions { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; margin-bottom: 14px; }
.hint-text { font-size: 12px; color: var(--text-tertiary); }
</style>
