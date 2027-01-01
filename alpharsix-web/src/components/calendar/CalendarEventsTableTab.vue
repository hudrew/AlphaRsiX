<template>
  <div>
    <div class="filter-bar">
      <div class="filter-left">
        <el-switch
          :model-value="goldOnlyFilter"
          active-text="仅看影响当前默认品种 (XAUUSD)"
          @update:model-value="(val: string | number | boolean) => $emit('update:goldOnlyFilter', Boolean(val))"
        />
        <el-radio-group
          :model-value="timeScope"
          size="small"
          @update:model-value="(val: string | number | boolean | undefined) => $emit('update:timeScope', String(val) as 'upcoming' | 'week' | 'all')"
        >
          <el-radio-button value="upcoming">即将到来</el-radio-button>
          <el-radio-button value="week">前后7天</el-radio-button>
          <el-radio-button value="all">全部记录</el-radio-button>
        </el-radio-group>
        <el-select
          :model-value="catFilter"
          size="small"
          style="width: 138px"
          @update:model-value="(val: string) => $emit('update:catFilter', val)"
        >
          <el-option label="全部事件类型" value="ALL" />
          <el-option label="非农就业 (NFP)" value="NFP" />
          <el-option label="通胀 CPI" value="CPI" />
          <el-option label="美联储 FOMC" value="FOMC" />
          <el-option label="核心 PCE" value="PCE" />
          <el-option label="就业/初请失业金" value="JOBS" />
          <el-option label="PMI / GDP / 零售" value="PMI_GDP" />
          <el-option label="央行与购金" value="CENTRAL_BANK" />
          <el-option label="地缘/避险大事件" value="GEOPOLITICAL" />
        </el-select>
        <el-select
          :model-value="impFilter"
          size="small"
          style="width: 112px"
          @update:model-value="(val: string) => $emit('update:impFilter', val)"
        >
          <el-option label="全部级别" value="ALL" />
          <el-option label="高危 (HIGH)" value="HIGH" />
          <el-option label="中级 (MED)" value="MEDIUM" />
          <el-option label="一般 (LOW)" value="LOW" />
        </el-select>
        <el-input
          :model-value="searchText"
          size="small"
          placeholder="搜索非农 / CPI / 鲍威尔..."
          clearable
          style="width: 200px"
          @update:model-value="(val: string) => $emit('update:searchText', val)"
        />
      </div>
    </div>

    <el-table :data="events" stripe size="small" max-height="520" empty-text="暂无匹配的财经日历事件">
      <el-table-column label="北京时间 (BJT)" width="155">
        <template #default="{ row }">
          <div class="mono" style="font-weight: 600">{{ formatBjtFull(row.eventUtcMs) }}</div>
          <div class="mono muted-2xs">{{ formatCountdownMini(row.eventUtcMs, nowMs) }}</div>
        </template>
      </el-table-column>

      <el-table-column label="级别" width="84" align="center">
        <template #default="{ row }">
          <el-tag
            size="small"
            effect="dark"
            :type="row.importance === 'HIGH' ? 'danger' : (row.importance === 'MEDIUM' ? 'warning' : 'info')"
          >
            {{ row.importance === 'HIGH' ? '★★★ 高' : (row.importance === 'MEDIUM' ? '★★ 中' : '★ 低') }}
          </el-tag>
        </template>
      </el-table-column>

      <el-table-column label="币种 / 类别" width="128">
        <template #default="{ row }">
          <div style="display: flex; align-items: center; gap: 4px; flex-wrap: wrap">
            <el-tag size="small" effect="plain" type="info">{{ row.currency }}</el-tag>
            <el-tag size="small" type="info">{{ categoryLabel(row.category) }}</el-tag>
          </div>
        </template>
      </el-table-column>

      <el-table-column label="事件名称与传导说明" min-width="240">
        <template #default="{ row }">
          <div style="font-weight: 600; color: var(--text-primary)">{{ row.eventName }}</div>
          <div v-if="row.notes" class="muted-2xs" style="margin-top: 2px">{{ row.notes }}</div>
        </template>
      </el-table-column>

      <el-table-column label="前值 / 预期 / 实值" width="205">
        <template #default="{ row }">
          <span v-if="row.source === 'TEMPLATE'" class="muted-2xs">当前为兜底日程，建议同步真实日历</span>
          <div v-else class="val-triplet mono">
            <span>前: {{ row.previous || '--' }}</span>
            <span>预: <b style="color: var(--apple-orange)">{{ row.forecast || '--' }}</b></span>
            <span>
              实:
              <b v-if="row.actual" style="color: var(--apple-blue)">{{ row.actual }}</b>
              <el-button
                v-else
                link
                type="primary"
                size="small"
                style="padding: 0; height: auto"
                @click="$emit('quick-actual', row)"
              >
                录入
              </el-button>
            </span>
          </div>
        </template>
      </el-table-column>

      <el-table-column label="黄金影响判定" width="126" align="center">
        <template #default="{ row }">
          <el-tag v-if="row.source === 'TEMPLATE'" size="small" type="info">兜底日程</el-tag>
          <el-tag v-else-if="row.surpriseDirection === 'BULLISH_GOLD'" size="small" effect="dark" type="success">
            ▲ 利多黄金
          </el-tag>
          <el-tag v-else-if="row.surpriseDirection === 'BEARISH_GOLD'" size="small" effect="dark" type="danger">
            ▼ 利空黄金
          </el-tag>
          <el-tag v-else-if="row.surpriseDirection === 'NEUTRAL'" size="small" effect="dark" type="info">
            — 符合预期
          </el-tag>
          <el-tag v-else size="small" effect="plain" :type="goldModeTagType(row.goldImpactMode)">
            {{ goldModeShort(row.goldImpactMode) }}
          </el-tag>
        </template>
      </el-table-column>

      <el-table-column label="操作" width="210" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" size="small" @click="$emit('select-outlook', row)">联动预判</el-button>
          <el-button
            v-if="row.source !== 'TEMPLATE'"
            link
            size="small"
            style="color: var(--apple-purple)"
            @click="$emit('run-ai-impact', row)"
          >
            AI评估
          </el-button>
          <el-button link type="warning" size="small" @click="$emit('edit-event', row)">编辑</el-button>
          <el-button link type="danger" size="small" @click="$emit('remove-event', row)">删除</el-button>
        </template>
      </el-table-column>
    </el-table>
  </div>
</template>

<script setup lang="ts">
import type { CalendarEvent } from '@/types/alpharsix';
import {
  categoryLabel,
  formatBjtFull,
  formatCountdownMini,
  goldModeShort,
  goldModeTagType
} from './calendarHelpers';

defineProps<{
  events: CalendarEvent[];
  nowMs: number;
  goldOnlyFilter: boolean;
  timeScope: 'upcoming' | 'week' | 'all';
  catFilter: string;
  impFilter: string;
  searchText: string;
}>();

defineEmits<{
  'update:goldOnlyFilter': [value: boolean];
  'update:timeScope': [value: 'upcoming' | 'week' | 'all'];
  'update:catFilter': [value: string];
  'update:impFilter': [value: string];
  'update:searchText': [value: string];
  'quick-actual': [ev: CalendarEvent];
  'select-outlook': [ev: CalendarEvent];
  'run-ai-impact': [ev: CalendarEvent];
  'edit-event': [ev: CalendarEvent];
  'remove-event': [ev: CalendarEvent];
}>();
</script>

<style scoped>
.filter-bar { margin-bottom: 12px; }
.filter-left { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.val-triplet { display: flex; gap: 8px; font-size: 11.5px; flex-wrap: wrap; }
.muted-2xs { font-size: 11px; color: var(--text-tertiary); }
</style>
