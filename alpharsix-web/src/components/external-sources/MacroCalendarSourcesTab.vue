<template>
  <div class="tab-body">
    <div class="section-sub-hdr">跨资产宏观风向源</div>
    <div class="toolbar-row">
      <div class="toolbar-left">
        <el-switch
          v-model="macroPolicy.autoSwitchEnabled"
          size="small"
          active-text="异常自动切换"
          inactive-text="仅手动切换"
        />
        <span class="lbl">缓存 TTL (秒)</span>
        <el-input-number v-model="macroPolicy.cacheTtlSec" :min="15" :max="3600" :step="15" size="small" style="width: 110px" />
        <el-button size="small" type="primary" :loading="savingMacroPolicy" @click="$emit('save-macro-policy')">保存策略</el-button>
      </div>
      <div class="toolbar-right">
        <el-button size="small" type="success" plain :loading="refreshingMacro" @click="$emit('refresh-macro')">立即刷新宏观因子</el-button>
        <el-button size="small" type="primary" @click="$emit('open-macro-dialog', null)">+ 新增宏观源</el-button>
      </div>
    </div>

    <el-table :data="macroSources" stripe size="small" row-key="id">
      <el-table-column label="优先级" width="74" align="center">
        <template #default="{ row }"><el-tag size="small" effect="dark" class="mono">P{{ row.priority }}</el-tag></template>
      </el-table-column>
      <el-table-column label="数据源名称 / ID" min-width="210">
        <template #default="{ row }">
          <div style="display: flex; align-items: center; gap: 6px">
            <b>{{ row.name }}</b>
            <el-tag v-if="row.active" size="small" type="success" effect="dark">当前活跃</el-tag>
          </div>
          <div class="sub-mono mono">{{ row.id }} · {{ row.type }}</div>
          <div v-if="row.description" class="sub-desc">{{ row.description }}</div>
        </template>
      </el-table-column>
      <el-table-column label="接口地址 / 密钥" min-width="210">
        <template #default="{ row }">
          <div class="mono" style="font-size: 11.5px">{{ row.baseUrl }}</div>
          <div class="sub-desc">
            <el-tag v-if="row.apiKeyConfigured" size="small" type="success" effect="plain">Key: {{ row.maskedApiKey }}</el-tag>
            <span v-else>免 Key · 超时 {{ row.timeoutSec }}s</span>
          </div>
        </template>
      </el-table-column>
      <el-table-column label="健康状态" width="180">
        <template #default="{ row }">
          <el-tag size="small" effect="dark" :type="healthTagType(row.health?.status)">
            {{ healthLabel(row.health?.status) }}
          </el-tag>
          <span v-if="row.health?.latencyMs != null" class="mono" style="margin-left: 6px; font-size: 11.5px">
            {{ row.health.latencyMs }}ms
          </span>
          <div v-if="row.health?.message" class="sub-desc ellipsis" :title="row.health.message">
            {{ row.health.message }}
          </div>
        </template>
      </el-table-column>
      <el-table-column label="启用" width="68" align="center">
        <template #default="{ row }">
          <el-switch :model-value="row.enabled" size="small" @change="(v: string | number | boolean) => $emit('toggle-macro', row, Boolean(v))" />
        </template>
      </el-table-column>
      <el-table-column label="操作" width="245" fixed="right">
        <template #default="{ row }">
          <div style="display: flex; gap: 6px">
            <el-button v-if="!row.active" size="small" type="primary" :disabled="!row.enabled" @click="$emit('switch-macro', row.id)">实时切换</el-button>
            <el-tag v-else size="small" type="success" effect="plain">使用中</el-tag>
            <el-button size="small" :loading="probingKey === `macro:${row.id}`" @click="$emit('probe-macro', row.id)">探测</el-button>
            <el-button size="small" @click="$emit('open-macro-dialog', row)">编辑</el-button>
            <el-button size="small" type="danger" plain :disabled="row.active || macroSources.length <= 1" @click="$emit('delete-macro', row)">删除</el-button>
          </div>
        </template>
      </el-table-column>
    </el-table>

    <el-divider style="margin: 14px 0" />
    <div class="section-sub-hdr">财经日历外部数据源</div>
    <div class="toolbar-row">
      <div class="toolbar-left">
        <el-switch
          v-model="calendarPolicy.autoSwitchEnabled"
          size="small"
          active-text="异常自动切换"
          inactive-text="仅手动切换"
        />
        <el-switch
          v-model="calendarPolicy.fallbackToSeedOnFailure"
          size="small"
          active-text="失败降级标准模板"
          inactive-text="不自动填充"
        />
        <el-button size="small" type="primary" :loading="savingCalPolicy" @click="$emit('save-calendar-policy')">保存策略</el-button>
      </div>
      <div class="toolbar-right">
        <el-button size="small" type="success" plain :loading="syncingCal" @click="$emit('sync-calendar')">立即同步日历</el-button>
        <el-button size="small" type="primary" @click="$emit('open-calendar-dialog', null)">+ 新增日历源</el-button>
      </div>
    </div>

    <el-table :data="calendarSources" stripe size="small" row-key="id">
      <el-table-column label="优先级" width="74" align="center">
        <template #default="{ row }"><el-tag size="small" effect="dark" class="mono">P{{ row.priority }}</el-tag></template>
      </el-table-column>
      <el-table-column label="日历源名称 / ID" min-width="200">
        <template #default="{ row }">
          <div style="display: flex; align-items: center; gap: 6px">
            <b>{{ row.name }}</b>
            <el-tag v-if="row.active" size="small" type="success" effect="dark">当前活跃</el-tag>
          </div>
          <div class="sub-mono mono">{{ row.id }} · {{ row.type }}</div>
          <div v-if="row.description" class="sub-desc">{{ row.description }}</div>
        </template>
      </el-table-column>
      <el-table-column label="Feed URL 列表" min-width="240">
        <template #default="{ row }">
          <div v-for="(u, i) in row.urls" :key="i" class="mono" style="font-size: 11px; color: var(--text-secondary); word-break: break-all">{{ u }}</div>
        </template>
      </el-table-column>
      <el-table-column label="健康状态" width="180">
        <template #default="{ row }">
          <el-tag size="small" effect="dark" :type="healthTagType(row.health?.status)">
            {{ healthLabel(row.health?.status) }}
          </el-tag>
          <span v-if="row.health?.latencyMs != null" class="mono" style="margin-left: 6px; font-size: 11.5px">
            {{ row.health.latencyMs }}ms
          </span>
          <div v-if="row.health?.message" class="sub-desc ellipsis" :title="row.health.message">
            {{ row.health.message }}
          </div>
        </template>
      </el-table-column>
      <el-table-column label="启用" width="68" align="center">
        <template #default="{ row }">
          <el-switch :model-value="row.enabled" size="small" @change="(v: string | number | boolean) => $emit('toggle-calendar', row, Boolean(v))" />
        </template>
      </el-table-column>
      <el-table-column label="操作" width="245" fixed="right">
        <template #default="{ row }">
          <div style="display: flex; gap: 6px">
            <el-button v-if="!row.active" size="small" type="primary" :disabled="!row.enabled" @click="$emit('switch-calendar', row.id)">实时切换</el-button>
            <el-tag v-else size="small" type="success" effect="plain">使用中</el-tag>
            <el-button size="small" :loading="probingKey === `cal:${row.id}`" @click="$emit('probe-calendar', row.id)">探测</el-button>
            <el-button size="small" @click="$emit('open-calendar-dialog', row)">编辑</el-button>
            <el-button size="small" type="danger" plain :disabled="row.active || calendarSources.length <= 1" @click="$emit('delete-calendar', row)">删除</el-button>
          </div>
        </template>
      </el-table-column>
    </el-table>
  </div>
</template>

<script setup lang="ts">
import { healthLabel, healthTagType } from '@/utils/healthStatus';
import type { CalendarSourceItem, MacroSourceItem } from './types';

defineProps<{
  macroPolicy: { autoSwitchEnabled: boolean; cacheTtlSec: number };
  calendarPolicy: { autoSwitchEnabled: boolean; fallbackToSeedOnFailure: boolean };
  macroSources: MacroSourceItem[];
  calendarSources: CalendarSourceItem[];
  savingMacroPolicy: boolean;
  refreshingMacro: boolean;
  savingCalPolicy: boolean;
  syncingCal: boolean;
  probingKey: string;
}>();

defineEmits<{
  'save-macro-policy': [];
  'refresh-macro': [];
  'open-macro-dialog': [row: MacroSourceItem | null];
  'toggle-macro': [row: MacroSourceItem, enabled: boolean];
  'switch-macro': [id: string];
  'probe-macro': [id: string];
  'delete-macro': [row: MacroSourceItem];
  'save-calendar-policy': [];
  'sync-calendar': [];
  'open-calendar-dialog': [row: CalendarSourceItem | null];
  'toggle-calendar': [row: CalendarSourceItem, enabled: boolean];
  'switch-calendar': [id: string];
  'probe-calendar': [id: string];
  'delete-calendar': [row: CalendarSourceItem];
}>();
</script>

<style scoped>
.tab-body { display: flex; flex-direction: column; gap: 12px; }
.toolbar-row {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  padding: 9px 12px;
  background: var(--bg-subtle);
  border: 1px solid var(--border-hairline);
  border-radius: 10px;
}
.toolbar-left, .toolbar-right { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.lbl { font-size: 12px; color: var(--text-secondary); font-weight: 500; }
.sub-mono { font-size: 11px; color: var(--text-tertiary); }
.sub-desc { font-size: 11px; color: var(--text-secondary); margin-top: 2px; }
.ellipsis { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; max-width: 170px; }
.section-sub-hdr { font-size: 13px; font-weight: 600; color: var(--text-primary); }
</style>
