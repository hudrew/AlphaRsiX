<template>
  <div class="main-table-body">
    <div class="archive-filter-bar">
      <div class="filter-left">
        <el-input v-model="archiveFilter.q" size="small" clearable placeholder="搜索存档名 / EA / 备注..." style="width: 195px" @keyup.enter="$emit('reload')" />
        <el-select v-model="archiveFilter.symbol" size="small" style="width: 105px" @change="$emit('reload')">
          <el-option label="全部品种" value="ALL" />
          <el-option v-for="sym in symbolChoices" :key="sym" :label="sym" :value="sym" />
        </el-select>
        <el-select v-model="archiveFilter.archiveMode" size="small" style="width: 105px" @change="$emit('reload')">
          <el-option label="自动+手动" value="ALL" />
          <el-option label="仅自动" value="AUTO" />
          <el-option label="仅手动" value="MANUAL" />
        </el-select>
        <el-select v-model="archiveFilter.status" size="small" style="width: 105px" @change="$emit('reload')">
          <el-option label="全部状态" value="ALL" />
          <el-option label="正式存档" value="ARCHIVED" />
          <el-option label="草稿" value="STAGING" />
        </el-select>
        <el-checkbox v-model="archiveFilter.starredOnly" @change="$emit('reload')">仅星标</el-checkbox>
      </div>
      <div class="filter-right">
        <el-button size="small" type="warning" plain :disabled="selectedCompareIds.length < 2" @click="$emit('go-compare')">
          对比已选 ({{ selectedCompareIds.length }})
        </el-button>
        <el-button size="small" type="primary" @click="$emit('open-import')">+ 手动建档</el-button>
      </div>
    </div>

    <div class="table-fill">
      <el-table
        :data="archives"
        size="small"
        stripe
        height="100%"
        class="mt5-dense-table"
        @selection-change="(rows: Mt5BacktestArchiveSummary[]) => $emit('selection-change', rows)"
        empty-text="暂无存档数据"
      >
        <el-table-column type="selection" width="38" />
        <el-table-column label="★" width="42" align="center">
          <template #default="{ row }">
            <button class="star-btn" :class="{ active: row.starred }" @click="$emit('toggle-star', row)">
              {{ row.starred ? '★' : '☆' }}
            </button>
          </template>
        </el-table-column>
        <el-table-column label="存档名称 / EA" min-width="210">
          <template #default="{ row }">
            <div class="arch-name-cell">
              <a class="arch-link" @click="$emit('select-archive', row.archiveId)">{{ row.name }}</a>
              <div class="arch-sub mono">
                {{ row.eaName }} · {{ row.symbol }} {{ row.timeframe }}
                <span v-if="row.versionTag"> · {{ row.versionTag }}</span>
              </div>
            </div>
          </template>
        </el-table-column>
        <el-table-column label="类型" width="120">
          <template #default="{ row }">
            <el-tag size="small" :type="row.archiveMode === 'MANUAL' ? 'primary' : 'success'" effect="plain">
              {{ row.archiveMode === 'MANUAL' ? '手动' : '自动' }}
            </el-tag>
            <el-tag v-if="row.status === 'STAGING'" size="small" type="warning" style="margin-left: 4px">草稿</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="净利润" width="100" align="right">
          <template #default="{ row }">
            <b class="mono" :class="(row.metrics?.netProfit || 0) >= 0 ? 'pos' : 'neg'">
              {{ fmtUsd(row.metrics?.netProfit) }}
            </b>
          </template>
        </el-table-column>
        <el-table-column label="PF" width="66" align="right">
          <template #default="{ row }"><span class="mono">{{ (row.metrics?.profitFactor || 0).toFixed(2) }}</span></template>
        </el-table-column>
        <el-table-column label="回撤" width="76" align="right">
          <template #default="{ row }"><span class="mono">{{ (row.metrics?.maxEquityDrawdownPct || 0).toFixed(1) }}%</span></template>
        </el-table-column>
        <el-table-column label="交易/胜率" width="100" align="right">
          <template #default="{ row }">
            <span class="mono">{{ row.metrics?.totalTrades || 0 }} / {{ (row.metrics?.winRatePct || 0).toFixed(0) }}%</span>
          </template>
        </el-table-column>
        <el-table-column label="AI" width="82" align="center">
          <template #default="{ row }">
            <el-tag
              v-if="row.latestAiGrade"
              size="small"
              effect="dark"
              :type="gradeTagType(row.latestAiGrade)"
              style="cursor: pointer"
              @click="$emit('open-ai', row.archiveId)"
            >
              {{ row.latestAiGrade }}
            </el-tag>
            <el-button v-else link type="primary" size="small" @click="$emit('open-ai', row.archiveId)">诊断</el-button>
          </template>
        </el-table-column>
        <el-table-column label="归档时间" width="128">
          <template #default="{ row }"><span class="mono">{{ formatBjt(row.createdAtUtcMs) }}</span></template>
        </el-table-column>
        <el-table-column label="操作" width="155" fixed="right" align="right">
          <template #default="{ row }">
            <el-button link type="primary" size="small" @click="$emit('open-report', row.archiveId)">复盘</el-button>
            <el-button link type="success" size="small" @click="$emit('open-ai', row.archiveId)">AI</el-button>
            <el-dropdown trigger="click" size="small" @command="(cmd: string) => $emit('more-cmd', cmd, row)">
              <el-button link size="small" style="margin-left: 4px">更多 ▾</el-button>
              <template #dropdown>
                <el-dropdown-menu>
                  <el-dropdown-item v-if="row.status === 'STAGING' || row.archiveMode === 'AUTO'" command="promote">转为永久存档</el-dropdown-item>
                  <el-dropdown-item command="edit">编辑元数据与源码</el-dropdown-item>
                  <el-dropdown-item command="zip">导出归档 ZIP</el-dropdown-item>
                  <el-dropdown-item divided command="delete" style="color: var(--apple-red)">删除存档</el-dropdown-item>
                </el-dropdown-menu>
              </template>
            </el-dropdown>
          </template>
        </el-table-column>
      </el-table>
    </div>
  </div>
</template>

<script setup lang="ts">
import { formatBjt } from '@/api/client';
import type { Mt5BacktestArchiveSummary } from '@/composables/useMt5BacktestArchives';

defineProps<{
  archives: Mt5BacktestArchiveSummary[];
  archiveFilter: {
    q: string;
    symbol: string;
    archiveMode: string;
    status: string;
    starredOnly: boolean;
  };
  symbolChoices: string[];
  selectedCompareIds: string[];
  fmtUsd: (v: unknown) => string;
  gradeTagType: (g: string) => 'success' | 'warning' | 'danger';
}>();

defineEmits<{
  reload: [];
  'go-compare': [];
  'open-import': [];
  'selection-change': [rows: Mt5BacktestArchiveSummary[]];
  'toggle-star': [row: Mt5BacktestArchiveSummary];
  'select-archive': [archiveId: string];
  'open-ai': [archiveId: string];
  'open-report': [archiveId: string];
  'more-cmd': [cmd: string, row: Mt5BacktestArchiveSummary];
}>();
</script>

<style scoped>
.main-table-body { display: flex; flex-direction: column; flex: 1; min-height: 0; overflow: hidden; }
.archive-filter-bar { display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap; padding: 6px 10px; background: var(--bg-subtle); border-bottom: 1px solid var(--border-hairline); flex-shrink: 0; }
.filter-left, .filter-right { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; }
.table-fill { flex: 1; min-height: 0; overflow: hidden; }
.mt5-dense-table :deep(.el-table__cell) { padding: 4px 0; font-size: 12px; }
.star-btn { border: 0; background: transparent; cursor: pointer; color: var(--text-tertiary); font-size: 14px; }
.star-btn.active { color: var(--apple-yellow); }
.arch-link { color: var(--apple-blue); cursor: pointer; font-weight: 500; }
.arch-link:hover { text-decoration: underline; }
.arch-sub { font-size: 10.5px; color: var(--text-tertiary); }
.pos { color: var(--apple-green); }
.neg { color: var(--apple-red); }
.mono { font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace; font-variant-numeric: tabular-nums; }
</style>
