<template>
  <div class="tester-pane">
    <div class="inputs-bar">
      <span class="mono sub-info">EA 输入参数 (.set) · 共 {{ parameters.length }} 项</span>
      <div class="hdr-actions">
        <label class="file-btn">
          导入 .set
          <input type="file" accept=".set,.txt" hidden @change="$emit('upload-set', $event)" />
        </label>
        <el-button size="small" @click="$emit('add-row')">+ 新增参数</el-button>
        <el-button size="small" @click="$emit('download-set')">导出 .set</el-button>
      </div>
    </div>
    <div class="table-fill">
      <el-table
        :data="parameters"
        size="small"
        height="100%"
        class="mt5-dense-table"
        empty-text="点击「导入 .set」或「+ 新增参数」"
      >
        <el-table-column label="变量名 (Variable)" min-width="160">
          <template #default="{ row }"><el-input v-model="row.name" size="small" class="mono" /></template>
        </el-table-column>
        <el-table-column label="值 (Value)" width="115">
          <template #default="{ row }"><el-input v-model="row.value" size="small" class="mono" /></template>
        </el-table-column>
        <el-table-column label="起始 (Start)" width="95">
          <template #default="{ row }"><el-input v-model="row.start" size="small" class="mono" /></template>
        </el-table-column>
        <el-table-column label="步长 (Step)" width="85">
          <template #default="{ row }"><el-input v-model="row.step" size="small" class="mono" /></template>
        </el-table-column>
        <el-table-column label="终止 (Stop)" width="95">
          <template #default="{ row }"><el-input v-model="row.stop" size="small" class="mono" /></template>
        </el-table-column>
        <el-table-column label="优化" width="58" align="center">
          <template #default="{ row }"><el-checkbox v-model="row.optimize" /></template>
        </el-table-column>
        <el-table-column width="54" align="center">
          <template #default="{ $index }">
            <el-button link type="danger" size="small" @click="$emit('remove-row', $index)">删</el-button>
          </template>
        </el-table-column>
      </el-table>
    </div>
  </div>
</template>

<script setup lang="ts">
import type { Mt5RunnerParameter } from '@/composables/useMt5BacktestRunner';

defineProps<{
  parameters: Mt5RunnerParameter[];
}>();

defineEmits<{
  'upload-set': [event: Event];
  'add-row': [];
  'download-set': [];
  'remove-row': [index: number];
}>();
</script>

<style scoped>
.tester-pane {
  display: flex;
  flex-direction: column;
  height: 100%;
  min-height: 0;
}
.inputs-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 5px 10px;
  background: var(--bg-subtle);
  border-bottom: 1px solid var(--border-hairline);
  flex-shrink: 0;
}
.hdr-actions {
  display: flex;
  align-items: center;
  gap: 6px;
}
.table-fill {
  flex: 1;
  min-height: 0;
  overflow: hidden;
}
.file-btn {
  display: inline-flex;
  align-items: center;
  height: 24px;
  padding: 0 9px;
  border-radius: 5px;
  border: 1px solid var(--border-strong);
  background: var(--bg-card);
  color: var(--text-primary);
  font-size: 12px;
  cursor: pointer;
}
.file-btn:hover {
  border-color: var(--apple-blue);
  color: var(--apple-blue);
}
.mt5-dense-table :deep(.el-table__cell) {
  padding: 4px 0;
  font-size: 12px;
}
.sub-info {
  font-size: 11.5px;
  color: var(--text-secondary);
}
.mono {
  font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
  font-variant-numeric: tabular-nums;
}
</style>
