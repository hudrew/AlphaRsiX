<template>
  <div>
    <div class="filter-bar">
      <span class="hint-text">
        支持价格突破/跌破、8 周期共振分达标、进入特定状态或解除 HALT 熔断预警（也可在 K 线图顶部点击「设置价位预警」一键落点）
      </span>
      <div style="display: flex; gap: 8px">
        <el-button size="small" @click="$emit('refresh')">刷新规则</el-button>
        <el-button size="small" type="primary" @click="$emit('create')">+ 新建自定义预警</el-button>
      </div>
    </div>

    <el-table :data="rules" stripe size="small" empty-text="尚未配置自定义预警，点击右上角「+ 新建自定义预警」">
      <el-table-column label="启用" width="75" align="center">
        <template #default="{ row }">
          <el-switch
            :model-value="Boolean(row.enabled)"
            size="small"
            @change="(v: string | number | boolean) => $emit('toggle', row, Boolean(v))"
          />
        </template>
      </el-table-column>
      <el-table-column prop="symbol" label="品种" width="95">
        <template #default="{ row }"><b class="mono">{{ row.symbol }}</b></template>
      </el-table-column>
      <el-table-column label="触发条件" min-width="200">
        <template #default="{ row }">
          <el-tag size="small" effect="plain" style="margin-right: 6px">{{ customCondLabel(row.conditionType) }}</el-tag>
          <b class="mono">
            {{ row.conditionType === 'ALPHARSIX_ENTER' ? row.targetAlpharsix : (row.conditionType === 'HALT_EXIT' ? 'HALT → 恢复' : row.threshold) }}
          </b>
          <span class="hint-text" style="margin-left: 6px">({{ tfLabel(row.timeframe || 'H1') }})</span>
        </template>
      </el-table-column>
      <el-table-column label="模式 / 冷却" width="130">
        <template #default="{ row }">
          <el-tag size="small" :type="row.oneShot ? 'warning' : 'success'" effect="plain">
            {{ row.oneShot ? '单次触发' : `循环(${row.cooldownSec}s)` }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column label="已触发" width="95" align="center">
        <template #default="{ row }">
          <span class="mono">{{ row.triggerCount || 0 }} 次</span>
        </template>
      </el-table-column>
      <el-table-column prop="note" label="备注" min-width="170" />
      <el-table-column label="操作" width="125" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" size="small" @click="$emit('edit', row)">编辑</el-button>
          <el-button link type="danger" size="small" @click="$emit('remove', row.id)">删除</el-button>
        </template>
      </el-table-column>
    </el-table>
  </div>
</template>

<script setup lang="ts">
import { tfLabel } from '@/api/client';
import { customCondLabel, type CustomAlertRuleItem } from './types';

defineProps<{
  rules: CustomAlertRuleItem[];
}>();

defineEmits<{
  refresh: [];
  create: [];
  toggle: [row: CustomAlertRuleItem, enabled: boolean];
  edit: [row: CustomAlertRuleItem];
  remove: [id: string];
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
