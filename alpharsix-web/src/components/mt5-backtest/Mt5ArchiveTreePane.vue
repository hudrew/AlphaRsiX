<template>
  <div class="bt-tree-wrap">
    <!-- TOP SECTION: JOBS QUEUE -->
    <div class="tree-section jobs-section">
      <div class="pane-hdr">
        <span class="pane-title">测试任务队列 (Jobs)</span>
        <div class="pane-hdr-right">
          <span class="pane-badge mono">{{ jobs.length }}</span>
          <el-button link size="small" @click="$emit('refresh-jobs')">刷新</el-button>
        </div>
      </div>

      <div class="pane-scroll">
        <div v-if="jobs.length === 0" class="pane-empty">暂无回测任务</div>
        <div
          v-for="job in jobs.slice(0, 20)"
          :key="job.jobId"
          class="job-item"
          :class="{ active: selectedJobId === job.jobId }"
          @click="$emit('select-job', job)"
        >
          <div class="job-top">
            <span class="job-status-dot" :class="jobDotClass(job.status)" />
            <span class="job-name" :title="job.name">{{ job.name }}</span>
            <span class="job-status-txt mono">{{ jobStatusLabels[job.status] || job.status }}</span>
          </div>
          <div class="job-sub mono">
            <span>{{ job.symbol }} · {{ job.timeframe }}</span>
            <div class="job-actions">
              <button
                v-if="job.liveCurve"
                type="button"
                class="mini-link"
                @click.stop="$emit('open-job-curve', job)"
              >
                曲线
              </button>
              <button
                v-if="job.archiveId"
                type="button"
                class="mini-link"
                @click.stop="$emit('select-archive', job.archiveId)"
              >
                报告
              </button>
              <button
                v-if="job.status === 'QUEUED' || job.status === 'DISPATCHED' || job.status === 'RUNNING'"
                type="button"
                class="mini-link danger"
                @click.stop="$emit('cancel-job', job.jobId)"
              >
                取消
              </button>
            </div>
          </div>
        </div>
      </div>
    </div>

    <!-- BOTTOM SECTION: ARCHIVES LIBRARY TREE -->
    <div class="tree-section archives-section">
      <div class="pane-hdr">
        <span class="pane-title">回测存档库 (Archives)</span>
        <div class="pane-hdr-right">
          <el-button
            v-if="selectedCompareIds.length >= 2"
            size="small"
            type="warning"
            link
            @click="$emit('go-compare')"
          >
            对比({{ selectedCompareIds.length }})
          </el-button>
          <span class="pane-badge mono">{{ archives.length }}</span>
        </div>
      </div>

      <div class="tree-filter">
        <el-input
          :model-value="archiveFilter.q"
          size="small"
          clearable
          placeholder="搜存档 / EA..."
          @update:model-value="(v: string) => { archiveFilter.q = v; }"
          @keyup.enter="$emit('reload-archives')"
          @clear="$emit('reload-archives')"
        />
        <div class="tree-filter-row">
          <el-select
            :model-value="archiveFilter.symbol"
            size="small"
            style="flex: 1"
            @change="(v: string) => { archiveFilter.symbol = v; $emit('reload-archives'); }"
          >
            <el-option label="全部品种" value="ALL" />
            <el-option v-for="sym in symbolChoices" :key="sym" :label="sym" :value="sym" />
          </el-select>
          <el-checkbox
            :model-value="archiveFilter.starredOnly"
            size="small"
            @change="(v: string | number | boolean) => { archiveFilter.starredOnly = Boolean(v); $emit('reload-archives'); }"
          >
            ★
          </el-checkbox>
        </div>
      </div>

      <div class="pane-scroll">
        <div v-if="archives.length === 0" class="pane-empty">暂无回测存档</div>
        <div
          v-for="row in archives"
          :key="row.archiveId"
          class="arch-item"
          :class="{ active: activeArchiveId === row.archiveId }"
          @click="$emit('select-archive', row.archiveId)"
        >
          <div class="arch-top">
            <input
              type="checkbox"
              class="arch-chk"
              :checked="selectedCompareIds.includes(row.archiveId)"
              :disabled="!selectedCompareIds.includes(row.archiveId) && selectedCompareIds.length >= 4"
              title="勾选参与版本对比（最多 4 份）"
              @click.stop
              @change="$emit('toggle-compare', row.archiveId)"
            />
            <button
              type="button"
              class="star-mini"
              :class="{ on: row.starred }"
              title="星标"
              @click.stop="$emit('toggle-star', row)"
            >
              {{ row.starred ? '★' : '☆' }}
            </button>
            <span class="arch-name" :title="row.name">{{ row.name }}</span>
            <span
              v-if="row.latestAiGrade"
              class="grade-chip mono"
              :class="`g-${row.latestAiGrade}`"
              title="点击查看 AI 诊断"
              @click.stop="$emit('open-ai', row.archiveId)"
            >
              {{ row.latestAiGrade }}
            </span>
          </div>
          <div class="arch-bottom mono">
            <span class="arch-meta">{{ row.symbol }} {{ row.timeframe }} · PF {{ (row.metrics?.profitFactor || 0).toFixed(2) }}</span>
            <span :class="(row.metrics?.netProfit || 0) >= 0 ? 'pos' : 'neg'">
              {{ fmtUsd(row.metrics?.netProfit) }}
            </span>
          </div>
        </div>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import type { Mt5BacktestArchiveSummary } from '@/composables/useMt5BacktestArchives';
import type { Mt5BacktestJob } from '@/composables/useMt5BacktestRunner';

defineProps<{
  jobs: Mt5BacktestJob[];
  selectedJobId: string;
  jobStatusLabels: Record<string, string>;
  archives: Mt5BacktestArchiveSummary[];
  activeArchiveId: string;
  selectedCompareIds: string[];
  archiveFilter: {
    q: string;
    symbol: string;
    archiveMode: string;
    status: string;
    starredOnly: boolean;
  };
  symbolChoices: string[];
}>();

defineEmits<{
  (e: 'refresh-jobs'): void;
  (e: 'select-job', job: Mt5BacktestJob): void;
  (e: 'open-job-curve', job: Mt5BacktestJob): void;
  (e: 'cancel-job', jobId: string): void;
  (e: 'reload-archives'): void;
  (e: 'select-archive', archiveId: string): void;
  (e: 'toggle-compare', archiveId: string): void;
  (e: 'go-compare'): void;
  (e: 'toggle-star', row: Mt5BacktestArchiveSummary): void;
  (e: 'open-ai', archiveId: string): void;
}>();

function jobDotClass(status: string): string {
  if (status === 'COMPLETED') return 'ok';
  if (status === 'FAILED') return 'err';
  if (status === 'CANCELLED') return 'muted';
  return 'run';
}

function fmtUsd(v: number | string | null | undefined): string {
  const n = Number(v || 0);
  return `${n >= 0 ? '+' : '-'}$${Math.abs(n).toFixed(0)}`;
}
</script>

<style scoped>
.bt-tree-wrap {
  display: flex;
  flex-direction: column;
  height: 100%;
  min-height: 0;
  overflow: hidden;
}

.tree-section {
  display: flex;
  flex-direction: column;
  min-height: 0;
  overflow: hidden;
}
.jobs-section {
  flex: 0 1 36%;
  border-bottom: 1px solid var(--border-strong);
}
.archives-section {
  flex: 1 1 64%;
}

.pane-hdr {
  display: flex;
  align-items: center;
  justify-content: space-between;
  height: 28px;
  padding: 0 10px;
  background: var(--bg-card-2);
  border-bottom: 1px solid var(--border-hairline);
  flex-shrink: 0;
}
.pane-hdr-right {
  display: flex;
  align-items: center;
  gap: 6px;
}
.pane-title {
  font-size: 11.5px;
  font-weight: 600;
  color: var(--text-primary);
}
.pane-badge {
  font-size: 10.5px;
  padding: 1px 6px;
  border-radius: 999px;
  background: var(--bg-subtle);
  color: var(--text-secondary);
}

.tree-filter {
  display: flex;
  flex-direction: column;
  gap: 5px;
  padding: 6px 8px;
  background: var(--bg-subtle);
  border-bottom: 1px solid var(--border-hairline);
  flex-shrink: 0;
}
.tree-filter-row {
  display: flex;
  align-items: center;
  gap: 8px;
}

.pane-scroll {
  flex: 1;
  overflow-y: auto;
  min-height: 0;
}
.pane-empty {
  padding: 16px 10px;
  text-align: center;
  font-size: 12px;
  color: var(--text-tertiary);
}

.job-item,
.arch-item {
  padding: 6px 9px;
  border-bottom: 1px solid var(--border-hairline);
  cursor: pointer;
  transition: background 0.12s;
}
.job-item:hover,
.arch-item:hover {
  background: var(--bg-hover);
}
.job-item.active,
.arch-item.active {
  background: var(--bg-active);
}

.job-top,
.arch-top {
  display: flex;
  align-items: center;
  gap: 5px;
}

.job-status-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  flex-shrink: 0;
}
.job-status-dot.ok { background: var(--apple-green); }
.job-status-dot.err { background: var(--apple-red); }
.job-status-dot.run { background: var(--apple-orange); }
.job-status-dot.muted { background: var(--apple-gray); }

.job-name,
.arch-name {
  flex: 1;
  font-size: 12px;
  font-weight: 500;
  color: var(--text-primary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.job-status-txt {
  font-size: 10px;
  color: var(--text-tertiary);
  flex-shrink: 0;
}

.job-sub,
.arch-bottom {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-top: 3px;
  font-size: 10.5px;
  color: var(--text-tertiary);
}

.job-actions {
  display: flex;
  align-items: center;
  gap: 6px;
}

.mini-link {
  border: 0;
  background: transparent;
  padding: 0;
  color: var(--apple-blue);
  font-size: 10.5px;
  cursor: pointer;
}
.mini-link.danger {
  color: var(--apple-red);
}
.mini-link:hover {
  text-decoration: underline;
}

.arch-chk {
  margin: 0;
  cursor: pointer;
}
.star-mini {
  border: 0;
  background: transparent;
  padding: 0;
  cursor: pointer;
  color: var(--text-tertiary);
  font-size: 12px;
  line-height: 1;
}
.star-mini.on {
  color: var(--apple-yellow);
}

.grade-chip {
  font-size: 10px;
  font-weight: 700;
  padding: 0 5px;
  border-radius: 4px;
  background: var(--tint-gray);
  color: var(--text-primary);
}
.grade-chip.g-A,
.grade-chip.g-B {
  background: var(--tint-green);
  color: var(--apple-green);
}
.grade-chip.g-C {
  background: var(--tint-orange);
  color: var(--apple-orange);
}
.grade-chip.g-D,
.grade-chip.g-F {
  background: var(--tint-red);
  color: var(--apple-red);
}

.pos { color: var(--apple-green); font-weight: 600; }
.neg { color: var(--apple-red); font-weight: 600; }
.mono {
  font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
  font-variant-numeric: tabular-nums;
}
</style>
