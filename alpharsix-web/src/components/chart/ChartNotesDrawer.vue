<template>
  <el-drawer
    :model-value="modelValue"
    :title="`📝 复盘标注 · ${symbol} ${tfLabel(timeframe)}`"
    size="420px"
    @update:model-value="(v: boolean) => $emit('update:modelValue', v)"
  >
    <div class="notes-drawer-body">
      <div class="mono notes-anchor">
        锚定 K 线:
        {{
          pinnedBar
            ? `${formatBjt(pinnedBar.t)} BJT · 价 ${formatPrice(pinnedBar.c, priceDecimals)}`
            : latestBar
              ? `最新 K 线 ${formatBjt(latestBar.t)} · 价 ${formatPrice(latestBar.c, priceDecimals)}`
              : '--'
        }}
      </div>
      <div class="notes-input-row">
        <el-select
          :model-value="newNoteTag"
          size="small"
          style="width: 130px"
          @update:model-value="(v: string) => $emit('update:newNoteTag', v)"
        >
          <el-option label="突破确认" value="突破确认" />
          <el-option label="扫损反转" value="扫损反转" />
          <el-option label="假信号复盘" value="假信号复盘" />
          <el-option label="资金炸弹" value="资金炸弹" />
          <el-option label="复盘笔记" value="复盘笔记" />
        </el-select>
        <el-input
          :model-value="newNoteContent"
          size="small"
          placeholder="输入复盘观察与结论..."
          @update:model-value="(v: string) => $emit('update:newNoteContent', v)"
          @keyup.enter="$emit('submit')"
        />
        <el-button size="small" type="primary" :loading="savingNote" @click="$emit('submit')">保存</el-button>
      </div>

      <el-empty v-if="!chartNotes.length" description="当前品种周期暂无复盘标注" />
      <div v-else class="notes-list">
        <div v-for="n in chartNotes" :key="n.id" class="note-card">
          <div class="note-card-head">
            <div class="note-card-meta">
              <el-tag size="small" effect="plain">{{ n.tag }}</el-tag>
              <span class="mono note-card-time">{{ formatBjt(n.barUtcMs) }} · {{ n.price }}</span>
            </div>
            <el-button link type="danger" size="small" @click="$emit('delete', n.id)">删除</el-button>
          </div>
          <div class="note-card-content">{{ n.content }}</div>
        </div>
      </div>
    </div>
  </el-drawer>
</template>

<script setup lang="ts">
import { formatBjt, tfLabel } from '@/api/client';
import { formatPrice } from '@/components/chart/chartViewHelpers';
import type { ChartBarItem, ChartNoteRecord } from '@/components/chart/chartTypes';

defineProps<{
  modelValue: boolean;
  symbol: string;
  timeframe: string;
  pinnedBar: ChartBarItem | null;
  latestBar: ChartBarItem | null;
  chartNotes: ChartNoteRecord[];
  newNoteTag: string;
  newNoteContent: string;
  savingNote: boolean;
  priceDecimals: number;
}>();

defineEmits<{
  'update:modelValue': [v: boolean];
  'update:newNoteTag': [v: string];
  'update:newNoteContent': [v: string];
  submit: [];
  delete: [id: string];
}>();
</script>

<style scoped>
.notes-drawer-body {
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.notes-anchor {
  font-size: 12px;
  color: var(--text-secondary);
}
.notes-input-row {
  display: flex;
  gap: 8px;
}
.notes-list {
  display: flex;
  flex-direction: column;
  gap: 8px;
  margin-top: 4px;
}
.note-card {
  border: 1px solid var(--border-hairline);
  border-radius: 8px;
  padding: 8px 10px;
  background: var(--bg-subtle);
}
.note-card-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 4px;
}
.note-card-meta {
  display: flex;
  align-items: center;
  gap: 6px;
}
.note-card-time {
  font-size: 11px;
  color: var(--text-secondary);
}
.note-card-content {
  font-size: 12.5px;
  color: var(--text-primary);
  line-height: 1.5;
}
.mono {
  font-family: "SF Mono", ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-variant-numeric: tabular-nums;
}
</style>
