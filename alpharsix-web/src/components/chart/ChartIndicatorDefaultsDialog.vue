<template>
  <el-dialog
    :model-value="modelValue"
    title="默认指标"
    width="min(560px, calc(100vw - 24px))"
    append-to-body
    :show-close="!store.saving"
    :close-on-click-modal="false"
    :close-on-press-escape="!store.saving"
    @update:model-value="emit('update:modelValue', $event)"
  >
    <p class="description">默认配置保存在服务端。工具栏的临时切换不会修改这份配置。</p>
    <fieldset :disabled="store.saving">
      <legend>主图默认指标</legend>
      <div class="choices">
        <label v-for="item in OVERLAY_ITEMS" :key="item.key">
          <input v-model="draft.overlays[item.key]" type="checkbox"> {{ item.label }}
        </label>
      </div>
    </fieldset>
    <fieldset :disabled="store.saving">
      <legend>副图默认指标</legend>
      <div class="choices">
        <label v-for="item in SUB_TABS" :key="item.key" class="choice">
          <input v-model="draft.subMode" type="radio" name="default-submode" :value="item.key">
          <span>{{ item.label }}</span>
        </label>
      </div>
    </fieldset>
    <fieldset :disabled="store.saving">
      <legend>默认显示 K 线根数</legend>
      <div class="choices">
        <label v-for="item in CANDLE_WINDOW_OPTIONS" :key="item.value" class="choice">
          <input v-model.number="draft.candleWindow" type="radio" name="default-candle-window" :value="item.value">
          <span>{{ item.label }}</span>
        </label>
      </div>
    </fieldset>
    <div class="choices actions">
      <el-button :disabled="store.saving" @click="useCurrent">套用当前图表</el-button>
      <el-button :disabled="store.saving" @click="draft = store.resetToSystemDefaults()">恢复系统默认</el-button>
    </div>
    <label class="apply-now">
      <input v-model="applyNow" type="checkbox" :disabled="store.saving">
      保存后立即应用到当前图表
    </label>
    <p v-if="error" role="alert" class="error">{{ error }}</p>
    <template #footer>
      <el-button :disabled="store.saving" @click="emit('update:modelValue', false)">取消</el-button>
      <el-button type="primary" :loading="store.saving" @click="save">保存默认配置</el-button>
    </template>
  </el-dialog>
</template>

<script setup lang="ts">
import { ref, watch } from 'vue';
import { ElMessage } from 'element-plus';
import {
  CANDLE_WINDOW_OPTIONS, OVERLAY_ITEMS, SUB_TABS, sanitizeChartIndicatorPrefs,
  type ChartIndicatorPrefs,
} from '@/config/chartIndicators';
import { useChartIndicatorPrefStore } from '@/stores/chartIndicatorPrefStore';

const props = defineProps<{
  modelValue: boolean;
  current: Omit<ChartIndicatorPrefs, 'candleWindow'> & { candleWindow: number };
}>();
const emit = defineEmits<{
  'update:modelValue': [boolean];
  apply: [ChartIndicatorPrefs];
  saved: [ChartIndicatorPrefs];
}>();
const store = useChartIndicatorPrefStore();
const draft = ref(sanitizeChartIndicatorPrefs(store.defaults));
const applyNow = ref(true);
const error = ref('');

watch(() => props.modelValue, (open) => {
  if (!open) return;
  draft.value = sanitizeChartIndicatorPrefs(store.defaults);
  applyNow.value = true;
  error.value = '';
}, { immediate: true });

function useCurrent() {
  const window = props.current.candleWindow;
  draft.value = sanitizeChartIndicatorPrefs({
    ...props.current,
    candleWindow: CANDLE_WINDOW_OPTIONS.some(({value}) => value === window)
      ? window : draft.value.candleWindow,
  });
}

async function save() {
  error.value = '';
  const result = await store.saveDefaults(draft.value);
  if (!result.savedToServer) {
    error.value = result.error || '保存失败，原默认配置未改动。';
    return;
  }
  const saved = sanitizeChartIndicatorPrefs(store.defaults);
  emit('saved', saved);
  if (applyNow.value) emit('apply', saved);
  ElMessage.success('默认指标已保存到服务端，重启后仍然生效。');
  emit('update:modelValue', false);
}
</script>

<style scoped>
.description { margin: 0 0 14px; color: var(--el-text-color-secondary); }
fieldset { margin: 0 0 12px; border: 1px solid var(--el-border-color); border-radius: 8px; padding: 8px 12px 12px; min-inline-size: 0; }
legend { padding: 0 5px; color: var(--el-text-color-primary); }
.choices { display: flex; flex-wrap: wrap; gap: 8px 12px; align-items: center; }
label { display: inline-flex; gap: 4px; align-items: center; cursor: pointer; }
.choice span { border: 1px solid var(--el-border-color); border-radius: 16px; padding: 4px 9px; }
.choice input:checked + span { color: var(--el-color-primary); border-color: var(--el-color-primary); }
input { accent-color: var(--el-color-primary); }
.actions { margin: 14px 0; }
.actions .el-button + .el-button { margin-left: 0; }
.error { color: var(--el-color-danger); }
</style>
