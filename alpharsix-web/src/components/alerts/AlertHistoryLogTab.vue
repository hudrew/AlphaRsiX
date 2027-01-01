<template>
  <div>
    <div class="filter-bar">
      <div style="display: flex; gap: 8px; flex-wrap: wrap; align-items: center">
        <el-select
          :model-value="logSym"
          size="small"
          style="width: 120px"
          @update:model-value="(v: string) => $emit('update:logSym', v)"
        >
          <el-option label="全部品种" value="ALL" />
          <el-option v-for="s in logSymbolOptions" :key="s" :label="s" :value="s" />
        </el-select>
        <el-select
          :model-value="logTf"
          size="small"
          style="width: 110px"
          @update:model-value="(v: string) => $emit('update:logTf', v)"
        >
          <el-option label="全部周期" value="ALL" />
          <el-option v-for="tf in TFS" :key="tf" :label="tfLabel(tf)" :value="tf" />
        </el-select>
        <el-select
          :model-value="logSev"
          size="small"
          style="width: 110px"
          @update:model-value="(v: string) => $emit('update:logSev', v)"
        >
          <el-option label="全部级别" value="ALL" />
          <el-option label="HIGH" value="HIGH" />
          <el-option label="MEDIUM" value="MEDIUM" />
          <el-option label="INFO" value="INFO" />
        </el-select>
        <el-select
          :model-value="logCat"
          size="small"
          style="width: 125px"
          @update:model-value="(v: string) => $emit('update:logCat', v)"
        >
          <el-option label="全部类型" value="ALL" />
          <el-option label="趋势均线" value="TREND" />
          <el-option label="MACD动能" value="MOMENTUM" />
          <el-option label="超买超卖" value="OSCILLATOR" />
          <el-option label="布林波动" value="VOLATILITY" />
          <el-option label="量价筹码" value="VOLUME" />
          <el-option label="资金炸弹" value="ORDER_FLOW" />
          <el-option label="关键位/扫损" value="KEY_LEVEL" />
          <el-option label="自定义预警" value="CUSTOM_ALERT" />
          <el-option label="状态共振" value="RESONANCE" />
        </el-select>
        <el-input
          :model-value="logKeyword"
          size="small"
          placeholder="搜索标题/详情"
          clearable
          style="width: 170px"
          @update:model-value="(v: string) => $emit('update:logKeyword', v)"
        />
        <el-checkbox
          :model-value="logOnlyMonitored"
          @update:model-value="(v: string | number | boolean) => $emit('update:logOnlyMonitored', Boolean(v))"
        >
          仅显示已开启提醒品种
        </el-checkbox>
      </div>
      <el-button size="small" :disabled="unreadAlertCount === 0" @click="$emit('mark-all-read')">
        全部标为已读 ({{ unreadAlertCount }})
      </el-button>
    </div>

    <el-table :data="alerts" stripe size="small" max-height="480" empty-text="暂无符合条件的提醒消息">
      <el-table-column label="北京时间 (UTC+8)" width="145">
        <template #default="{ row }"><code class="mono">{{ formatBjt(row.utcTimestampMs) }}</code></template>
      </el-table-column>
      <el-table-column label="级别" width="85">
        <template #default="{ row }">
          <el-tag
            size="small"
            effect="dark"
            :type="row.severity === 'HIGH' ? 'danger' : (row.severity === 'MEDIUM' ? 'warning' : 'info')"
          >
            {{ row.severity }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column label="品种 / 周期" width="125">
        <template #default="{ row }">
          <b>{{ row.symbol }}</b> · {{ tfLabel(row.timeframe) }}
        </template>
      </el-table-column>
      <el-table-column prop="title" label="信号标题" width="185" />
      <el-table-column label="行情共振" width="105">
        <template #default="{ row }">
          <el-tag size="small" :type="row.alpharsixAligned ? 'success' : 'info'" effect="plain">
            {{ row.alpharsixAligned ? '顺势共振' : row.alpharsixContext }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="message" label="触发详情" min-width="250" />
      <el-table-column label="处理状态" width="95" align="center">
        <template #default="{ row }">
          <el-tag
            v-if="alertStates?.[row.alertId]?.status === 'ACKNOWLEDGED'"
            size="small"
            type="success"
            effect="plain"
          >
            已确认
          </el-tag>
          <el-tag
            v-else-if="alertStates?.[row.alertId]?.status === 'DISMISSED'"
            size="small"
            type="info"
            effect="plain"
          >
            已忽略
          </el-tag>
          <span v-else class="hint-text">待处理</span>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="165" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" size="small" @click="$emit('open-chart', row.symbol || 'XAUUSD', row.timeframe || 'M15')">K线</el-button>
          <el-button
            v-if="alertStates?.[row.alertId]?.status !== 'ACKNOWLEDGED'"
            link
            type="success"
            size="small"
            @click="$emit('set-lifecycle', row.alertId, 'ACKNOWLEDGED')"
          >
            确认
          </el-button>
          <el-button
            v-if="alertStates?.[row.alertId]?.status !== 'DISMISSED'"
            link
            type="info"
            size="small"
            @click="$emit('set-lifecycle', row.alertId, 'DISMISSED')"
          >
            忽略
          </el-button>
        </template>
      </el-table-column>
    </el-table>
  </div>
</template>

<script setup lang="ts">
import { formatBjt, TFS, tfLabel } from '@/api/client';
import type { LiveAlert } from '@/types/alpharsix';
import type { AlertLifecycleState } from './types';

defineProps<{
  alerts: LiveAlert[];
  alertStates?: Record<string, AlertLifecycleState>;
  logSymbolOptions: string[];
  logSym: string;
  logTf: string;
  logSev: string;
  logCat: string;
  logKeyword: string;
  logOnlyMonitored: boolean;
  unreadAlertCount: number;
}>();

defineEmits<{
  'update:logSym': [value: string];
  'update:logTf': [value: string];
  'update:logSev': [value: string];
  'update:logCat': [value: string];
  'update:logKeyword': [value: string];
  'update:logOnlyMonitored': [value: boolean];
  'mark-all-read': [];
  'open-chart': [symbol: string, timeframe: string];
  'set-lifecycle': [alertId: string, status: 'ACKNOWLEDGED' | 'DISMISSED'];
}>();
</script>

<style scoped>
.filter-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  margin-bottom: 12px;
  flex-wrap: wrap;
}
.hint-text { font-size: 12px; color: var(--text-tertiary); }
</style>
