<template>
  <el-dialog
    :model-value="modelValue"
    title="指标管理器 (fx)"
    width="min(620px, calc(100vw - 24px))"
    append-to-body
    class="fx-picker-dialog"
    @update:model-value="emit('update:modelValue', $event)"
    @open="onOpen"
  >
    <div class="fx-top-bar">
      <el-input
        v-model="keyword"
        size="small"
        clearable
        placeholder="搜索指标名或说明（如 EMA、筹码、RSI）..."
        class="fx-search"
      />
      <span class="fx-count mono">已开启 {{ activeCount }} 项</span>
    </div>

    <div class="fx-scroll">
      <section
        v-for="group in filteredGroups"
        :key="group.key"
        class="fx-group"
      >
        <div class="fx-group-title">{{ group.label }}</div>
        <div class="fx-grid">
          <button
            v-for="item in group.items"
            :key="item.key"
            type="button"
            class="fx-item"
            :class="{ active: visibleOverlays[item.key] }"
            :aria-pressed="visibleOverlays[item.key]"
            :disabled="cleanChart"
            @click="emit('toggle-overlay', item.key)"
          >
            <div class="fx-item-top">
              <span class="fx-item-name">{{ item.label }}</span>
              <span class="fx-item-badge">{{ visibleOverlays[item.key] ? '已叠加' : '点击开启' }}</span>
            </div>
            <div class="fx-item-desc">{{ item.desc }}</div>
          </button>
        </div>
      </section>

      <section v-if="filteredSubTabs.length" class="fx-group">
        <div class="fx-group-title">副图指标（单选，选「关闭副图」可占满主图视野）</div>
        <div class="fx-grid">
          <button
            v-for="tab in filteredSubTabs"
            :key="tab.key"
            type="button"
            class="fx-item sub"
            :class="{ active: subMode === tab.key }"
            :aria-pressed="subMode === tab.key"
            @click="emit('select-sub-mode', tab.key)"
          >
            <div class="fx-item-top">
              <span class="fx-item-name">{{ tab.label }}</span>
              <span class="fx-item-badge">{{ subMode === tab.key ? '当前' : '' }}</span>
            </div>
            <div class="fx-item-desc">{{ tab.desc }}</div>
          </button>
        </div>
      </section>

      <div v-if="!filteredGroups.length && !filteredSubTabs.length" class="fx-empty">
        未找到匹配的指标
      </div>
    </div>

    <div v-if="savingPresetMode" class="fx-preset-bar">
      <el-input
        v-model="presetName"
        size="small"
        maxlength="40"
        placeholder="输入模板名称（如 黄金早盘突破）"
        @keyup.enter="confirmSavePreset"
      />
      <el-button size="small" @click="savingPresetMode = false">取消</el-button>
      <el-button size="small" type="primary" :loading="prefStore.saving" @click="confirmSavePreset">确认保存模板</el-button>
    </div>

    <p v-if="presetError" role="alert" class="fx-error">{{ presetError }}</p>

    <template #footer>
      <div class="fx-footer">
        <span class="fx-note">临时切换仅对当前图表生效；点击「设为默认」才写入持久化默认配置</span>
        <div class="fx-footer-btns">
          <el-button size="small" @click="emit('clear-all')">清空为 0 指标</el-button>
          <el-button size="small" @click="openSavePreset">另存为模板</el-button>
          <el-button size="small" type="primary" @click="openDefaults">设为默认</el-button>
        </div>
      </div>
    </template>
  </el-dialog>
</template>

<script setup lang="ts">
import { computed, ref } from 'vue';
import { ElMessage } from 'element-plus';
import {
  OVERLAY_GROUPS,
  OVERLAY_ITEMS,
  SUB_TABS,
  countActiveIndicators,
  type ChartIndicatorPrefs,
  type OverlayKey,
  type SubMode,
} from '@/config/chartIndicators';
import { useChartIndicatorPrefStore } from '@/stores/chartIndicatorPrefStore';

const props = defineProps<{
  modelValue: boolean;
  visibleOverlays: Record<OverlayKey, boolean>;
  subMode: SubMode;
  cleanChart: boolean;
  currentPrefs: ChartIndicatorPrefs;
}>();

const emit = defineEmits<{
  'update:modelValue': [open: boolean];
  'toggle-overlay': [key: OverlayKey];
  'select-sub-mode': [mode: SubMode];
  'clear-all': [];
  'open-defaults': [];
}>();

const prefStore = useChartIndicatorPrefStore();
const keyword = ref('');
const savingPresetMode = ref(false);
const presetName = ref('');
const presetError = ref('');

const activeCount = computed(() =>
  countActiveIndicators({ overlays: props.visibleOverlays, subMode: props.subMode })
);

const filteredGroups = computed(() => {
  const q = keyword.value.trim().toLowerCase();
  return OVERLAY_GROUPS.map((group) => {
    const items = OVERLAY_ITEMS.filter((item) => {
      if (item.group !== group.key) return false;
      if (!q) return true;
      return `${item.label} ${item.key} ${item.desc}`.toLowerCase().includes(q);
    });
    return { ...group, items };
  }).filter((g) => g.items.length > 0);
});

const filteredSubTabs = computed(() => {
  const q = keyword.value.trim().toLowerCase();
  if (!q) return SUB_TABS;
  return SUB_TABS.filter((tab) => `${tab.label} ${tab.key} ${tab.desc}`.toLowerCase().includes(q));
});

function onOpen() {
  keyword.value = '';
  savingPresetMode.value = false;
  presetName.value = '';
  presetError.value = '';
}

function openSavePreset() {
  presetError.value = '';
  savingPresetMode.value = true;
}

async function confirmSavePreset() {
  presetError.value = '';
  const res = await prefStore.savePreset(presetName.value, props.currentPrefs);
  if (!res.savedToServer) {
    presetError.value = res.error || '模板保存失败。';
    return;
  }
  ElMessage.success(`模板「${res.preset?.name}」已保存`);
  savingPresetMode.value = false;
  presetName.value = '';
}

function openDefaults() {
  emit('update:modelValue', false);
  emit('open-defaults');
}
</script>

<style scoped>
.fx-top-bar {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-bottom: 12px;
}
.fx-search { flex: 1; }
.fx-count {
  font-size: 11.5px;
  color: var(--text-secondary);
  white-space: nowrap;
}
.fx-scroll {
  max-height: 54vh;
  overflow-y: auto;
  display: flex;
  flex-direction: column;
  gap: 14px;
  padding-right: 4px;
}
.fx-group-title {
  font-size: 12px;
  font-weight: 700;
  color: var(--text-secondary);
  margin-bottom: 8px;
}
.fx-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 8px;
}
@media (max-width: 560px) {
  .fx-grid { grid-template-columns: 1fr; }
}
.fx-item {
  border: 1px solid var(--border-hairline);
  background: var(--bg-subtle);
  border-radius: 9px;
  padding: 9px 11px;
  text-align: left;
  cursor: pointer;
  color: var(--text-primary);
  transition: border-color 0.14s ease, background-color 0.14s ease;
}
.fx-item:hover:not(:disabled) {
  border-color: var(--border-strong);
  background: var(--bg-hover);
}
.fx-item:disabled { opacity: 0.55; cursor: default; }
.fx-item.active {
  border-color: var(--tint-orange-border, #f59e0b);
  background: var(--tint-orange, rgba(245, 158, 11, 0.12));
}
.fx-item.sub.active {
  border-color: var(--tint-blue-border, #0a84ff);
  background: var(--tint-blue, rgba(10, 132, 255, 0.12));
}
.fx-item-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}
.fx-item-name { font-size: 12.5px; font-weight: 600; }
.fx-item-badge { font-size: 10.5px; color: var(--text-tertiary); }
.fx-item.active .fx-item-badge { color: var(--apple-orange); font-weight: 600; }
.fx-item.sub.active .fx-item-badge { color: var(--apple-blue); font-weight: 600; }
.fx-item-desc {
  margin-top: 3px;
  font-size: 11px;
  color: var(--text-tertiary);
  line-height: 1.4;
}
.fx-empty {
  text-align: center;
  padding: 24px 0;
  color: var(--text-tertiary);
  font-size: 12.5px;
}
.fx-preset-bar {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-top: 12px;
  padding-top: 12px;
  border-top: 1px dashed var(--border-hairline);
}
.fx-error {
  margin: 8px 0 0;
  color: var(--el-color-danger);
  font-size: 12px;
}
.fx-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
}
.fx-note { font-size: 11px; color: var(--text-tertiary); }
.fx-footer-btns { display: flex; gap: 6px; flex-wrap: wrap; }
</style>
