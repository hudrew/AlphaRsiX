<template>
  <el-card shadow="never" aria-label="行情与调度监控">
    <template #header>
      <div class="card-hdr">
        <span class="card-hdr-title">行情与调度监控</span>
        <el-tag size="small" :type="current ? 'primary' : 'warning'" effect="plain">
          {{ current ? '服务端监控快照' : '实时状态未确认' }}
        </el-tag>
      </div>
    </template>

    <el-alert v-if="!pipeline" type="info" :closable="false" title="尚无逐品种行情监控数据。" />
    <template v-else>
      <div class="monitor-facts">
        <div><span class="hint-text">服务端发布批次</span><br>
          <code class="mono">{{ shortId(pipeline.generation ?? pipeline.runId) }}</code>
          <small> · {{ time(pipeline.publishedAtUtcMs) }}</small>
        </div>
        <div><span class="hint-text">此浏览器的数据集</span><br>
          <el-tag size="small" effect="plain" :type="browserState.type">{{ browserState.label }}</el-tag>
          <small> · {{ shortId(manifest?.generation ?? manifest?.runId) }}</small>
        </div>
        <div><span class="hint-text">行情调度最后成功</span><br>
          {{ time(status?.liveSyncScheduler?.lastSuccessUtcIso) }}
        </div>
      </div>
      <p class="hint-text">浏览器批次仅代表已加载的数据集，不代表每张图表都已重绘。</p>
      <el-table :data="pipeline.symbols" size="small" stripe empty-text="暂无监控品种">
        <el-table-column label="品种" prop="symbol" min-width="95" />
        <el-table-column label="发布状态" min-width="120">
          <template #default="{ row }">
            <el-tag size="small" effect="plain" :type="current ? symbolState(row.state).type : 'info'">
              {{ symbolState(row.state).label }}{{ current ? '' : '（快照）' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="已发布行情来源" min-width="145">
          <template #default="{ row }">{{ row.sourceName || row.sourceId || '—' }}{{ row.fallback && row.state !== 'FALLBACK' ? '（备用）' : '' }}</template>
        </el-table-column>
        <el-table-column label="最近 M1 开盘时间" min-width="165">
          <template #default="{ row }">{{ time(row.lastBarUtcMs) }}</template>
        </el-table-column>
        <el-table-column label="快照时延迟" min-width="95" align="right">
          <template #default="{ row }"><span class="mono">{{ typeof row.quoteAgeSec === 'number' ? row.quoteAgeSec + ' s' : '—' }}</span></template>
        </el-table-column>
      </el-table>
    </template>
    <div v-if="status?.storage || status?.taskQueue" class="monitor-facts operational-facts">
      <div v-if="status.storage"><span class="hint-text">输出盘可用空间</span><br>
        {{ size(status.storage.output?.usableBytes) }} / {{ size(status.storage.output?.totalBytes) }}
      </div>
      <div v-if="status.taskQueue"><span class="hint-text">排队中的回测 · {{ status.taskQueue.queued }}</span><br>
        最早排队：{{ time(status.taskQueue.oldestQueuedUtcMs) }}
      </div>
      <div v-if="status.taskQueue"><span class="hint-text">最早运行中的回测</span><br>
        {{ time(status.taskQueue.oldestRunningUtcMs) }}
      </div>
    </div>
    <div v-if="current && researchLeases" class="monitor-facts operational-facts">
      <div>
        <span class="hint-text">研究队列租约 · 最近 {{ researchLeases.visible }} 条可见任务（最多 50 条）</span><br>
        <el-tag size="small" effect="plain" :type="researchLeases.expired ? 'warning' : 'info'">
          已过期 {{ researchLeases.expired }}
        </el-tag>
        <small v-if="researchLeases.unknown"> · 截止时间未知 {{ researchLeases.unknown }}</small>
      </div>
      <div v-if="researchLeases.pending != null"><span class="hint-text">研究队列待投递事件</span><br>{{ researchLeases.pending }}</div>
    </div>
  </el-card>
</template>

<script setup lang="ts">
import { computed } from 'vue';
import { formatBjt, formatBytes } from '@/api/client';

const props = defineProps<{
  status: any;
  current: boolean;
  manifest: { generation?: string; runId?: string } | null;
  datasetRefreshFailed: boolean;
  researchLeases?: { visible: number; expired: number; unknown: number; pending: number | null } | null;
}>();
const pipeline = computed(() => {
  const value = props.status?.marketPipeline;
  return Array.isArray(value?.symbols) ? value : null;
});
const shortId = (value?: string | null) => value ? value.slice(0, 12) : '—';
function time(value?: number | string | null) {
  const stamp = typeof value === 'number' ? value : typeof value === 'string' ? Date.parse(value) : NaN;
  return Number.isFinite(stamp) && stamp > 0 ? formatBjt(stamp) : '—';
}
const size = (n: unknown) => typeof n === 'number' && Number.isFinite(n) && n >= 0 ? formatBytes(n) : '—';
const symbolStates = {
  LIVE: { label: '在线', type: 'success' },
  STALE: { label: '数据陈旧', type: 'warning' },
  FALLBACK: { label: '备用源', type: 'warning' },
  OFFLINE: { label: '离线数据', type: 'warning' },
  MARKET_CLOSED: { label: '发布时休市', type: 'info' },
  UNAVAILABLE: { label: '未发布', type: 'danger' },
  UNKNOWN: { label: '待确认', type: 'info' },
} as const;
const symbolState = (state: string) => Object.hasOwn(symbolStates, state) ? symbolStates[state as keyof typeof symbolStates] : symbolStates.UNKNOWN;
const browserState = computed(() => {
  if (!props.current) return { type: 'info', label: '服务端批次未确认' } as const;
  if (props.datasetRefreshFailed) return { type: 'warning', label: '数据集最近一次刷新失败' } as const;
  if (!props.manifest) return { type: 'info', label: '浏览器未加载' } as const;
  if (!pipeline.value?.generation || pipeline.value.publicationState !== 'PUBLISHED')
    return { type: 'info', label: '没有可比对的已发布批次' } as const;
  return pipeline.value.generation === props.manifest.generation
    ? { type: 'success', label: '已加载同一批次' } as const
    : { type: 'warning', label: '与服务端不是同一批次' } as const;
});
</script>

<style scoped>
.monitor-facts { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(190px, 100%), 1fr)); gap: 10px; }
.hint-text { color: var(--text-tertiary); font-size: 12px; }
.operational-facts { margin-top: 12px; }
</style>
