<template>
  <div class="tf-bar">
    <div class="tf-tabs">
      <button
        v-for="tf in TFS"
        :key="tf"
        type="button"
        class="tf-tab"
        :class="{ active: selectedTf === tf }"
        @click="$emit('select-tf', tf)"
      >
        {{ tfLabel(tf) }}
      </button>
    </div>

    <div v-if="selectedTf === 'MICRO' && microSlices.length > 1" class="sep-grp">
      <el-select
        :model-value="selectedSlice"
        size="small"
        style="width: 118px"
        @update:model-value="(v: string) => $emit('update:selectedSlice', v)"
        @change="$emit('slice-change')"
      >
        <el-option v-for="sl in microSlices" :key="sl" :label="sl" :value="sl" />
      </el-select>
    </div>

    <div class="divider-v" />

    <!-- Unified fx indicator picker trigger + active indicator removable chips -->
    <div class="indicator-controls">
      <button
        type="button"
        class="range-btn fx-btn"
        :class="{ active: activeIndicatorCount > 0 && !cleanChart }"
        aria-haspopup="dialog"
        @click="$emit('open-picker')"
      >
        <span class="fx-mark">fx</span>
        <span>{{ activeIndicatorCount > 0 ? `指标 (${activeIndicatorCount})` : '指标' }}</span>
      </button>

      <el-dropdown trigger="click" size="small" @command="onPresetCommand">
        <button type="button" class="range-btn preset-btn" aria-haspopup="menu">
          模板 ▾
        </button>
        <template #dropdown>
          <el-dropdown-menu>
            <el-dropdown-item
              v-for="preset in BUILTIN_CHART_PRESETS"
              :key="preset.id"
              :command="`apply:${preset.id}`"
            >
              <span>{{ preset.name }}</span>
            </el-dropdown-item>
            <el-dropdown-item
              v-if="userPresets.length > 0"
              divided
              disabled
            >
              我的模板
            </el-dropdown-item>
            <el-dropdown-item
              v-for="preset in userPresets"
              :key="preset.id"
              :command="`apply:${preset.id}`"
            >
              <span class="preset-menu-row">
                <span>{{ preset.name }}</span>
                <button
                  type="button"
                  class="preset-del-btn"
                  title="删除模板"
                  @click.stop="$emit('delete-preset', preset.id)"
                >
                  ×
                </button>
              </span>
            </el-dropdown-item>
            <el-dropdown-item divided command="open-picker">
              + 另存当前为模板 / 管理
            </el-dropdown-item>
          </el-dropdown-menu>
        </template>
      </el-dropdown>

      <template v-if="!cleanChart">
        <button
          v-for="item in activeOverlays"
          :key="item.key"
          type="button"
          class="pill-toggle on active-chip"
          :aria-pressed="true"
          :title="`点击移除 ${item.label}`"
          @click="$emit('toggle-overlay', item.key)"
        >
          {{ item.label }} <span class="chip-x" aria-hidden="true">×</span>
        </button>
        <button
          v-if="activeSubTab"
          type="button"
          class="pill-toggle sub on active-chip"
          :aria-pressed="true"
          :title="`点击关闭副图 ${activeSubTab.label}`"
          @click="$emit('select-sub-mode', 'NONE')"
        >
          {{ activeSubTab.label }} <span class="chip-x" aria-hidden="true">×</span>
        </button>
      </template>
    </div>

    <!-- Zoom quick range presets & Option A default settings -->
    <div class="zoom-presets">
      <button
        v-for="option in CANDLE_WINDOW_OPTIONS"
        :key="option.value"
        type="button"
        class="range-btn"
        @click="$emit('select-window', option.value)"
      >{{ option.label }}</button>
      <button
        type="button"
        class="range-btn"
        :class="{ active: cleanChart }"
        :aria-pressed="cleanChart"
        title="临时隐藏主图指标和标注，不修改默认配置"
        @click="$emit('toggle-clean-chart')"
      >净图</button>
      <button type="button" class="range-btn reset" title="双击图表也可复位" @click="$emit('reset-view')">复位</button>
      <div class="divider-v" aria-hidden="true" />
      <button
        type="button"
        class="range-btn defaults-btn"
        :class="{ configured: defaultsConfigured }"
        :title="defaultsConfigured ? '编辑已保存的默认指标和根数' : '设置重启后使用的默认指标和根数（出厂默认 0 指标）'"
        aria-haspopup="dialog"
        @click="$emit('open-defaults')"
      >
        <el-icon aria-hidden="true"><Setting /></el-icon>
        默认指标
      </button>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed } from 'vue';
import { Setting } from '@element-plus/icons-vue';
import { TFS, tfLabel } from '@/api/client';
import {
  BUILTIN_CHART_PRESETS,
  CANDLE_WINDOW_OPTIONS,
  OVERLAY_ITEMS,
  SUB_TABS,
  countActiveIndicators,
  type CandleWindow,
  type ChartIndicatorPrefs,
  type ChartIndicatorPreset,
  type OverlayKey,
  type SubMode,
} from '@/config/chartIndicators';

const props = defineProps<{
  selectedTf: string;
  selectedSlice: string;
  microSlices: string[];
  visibleOverlays: Record<OverlayKey, boolean>;
  cleanChart: boolean;
  subMode: SubMode;
  defaultsConfigured: boolean;
  presets?: ChartIndicatorPreset[];
}>();

const emit = defineEmits<{
  'select-tf': [tf: string];
  'update:selectedSlice': [slice: string];
  'slice-change': [];
  'toggle-overlay': [key: OverlayKey];
  'select-sub-mode': [mode: SubMode];
  'select-window': [count: CandleWindow];
  'toggle-clean-chart': [];
  'reset-view': [];
  'open-defaults': [];
  'open-picker': [];
  'apply-preset': [prefs: ChartIndicatorPrefs];
  'delete-preset': [id: string];
}>();

const userPresets = computed(() => props.presets ?? []);
const activeOverlays = computed(() => OVERLAY_ITEMS.filter((item) => props.visibleOverlays[item.key]));
const activeSubTab = computed(() => (props.subMode === 'NONE' ? null : SUB_TABS.find((tab) => tab.key === props.subMode) ?? null));
const activeIndicatorCount = computed(() =>
  countActiveIndicators({ overlays: props.visibleOverlays, subMode: props.subMode })
);

function onPresetCommand(command: string) {
  if (command === 'open-picker') {
    emit('open-picker');
    return;
  }
  if (!command.startsWith('apply:')) return;
  const id = command.slice('apply:'.length);
  const found = [...BUILTIN_CHART_PRESETS, ...userPresets.value].find((p) => p.id === id);
  if (found) emit('apply-preset', found.prefs);
}
</script>

<style scoped>
.tf-bar {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 7px 14px;
  background: var(--ct-bar);
  border-bottom: 1px solid var(--ct-border);
  flex-wrap: wrap;
}
.tf-tabs {
  display: inline-flex;
  align-items: center;
  gap: 2px;
  padding: 2px;
  border-radius: 9px;
  background: var(--ct-surface);
}
.tf-tab {
  background: transparent;
  border: none;
  color: var(--ct-muted);
  font-size: 11.5px;
  font-weight: 600;
  padding: 4px 8px;
  border-radius: 7px;
  cursor: pointer;
  transition: all 0.14s ease;
}
.tf-tab:hover { color: var(--ct-text); }
.tf-tab.active {
  color: #ffffff;
  background: var(--ct-accent);
  box-shadow: 0 1px 3px rgba(0, 122, 255, 0.30);
}

.divider-v { width: 1px; height: 16px; background: var(--ct-border); }
.indicator-controls { display: flex; align-items: center; gap: 5px; flex-wrap: wrap; min-width: 0; }
.fx-btn {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  font-weight: 600;
}
.fx-mark {
  font-style: italic;
  font-family: Georgia, serif;
  font-size: 12.5px;
  color: var(--ct-accent);
}
.preset-btn { white-space: nowrap; }
.preset-menu-row {
  display: inline-flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  width: 100%;
}
.preset-del-btn {
  border: 0;
  background: transparent;
  color: var(--text-tertiary);
  cursor: pointer;
  font-size: 14px;
  line-height: 1;
  padding: 0 2px;
}
.preset-del-btn:hover { color: var(--apple-red); }

.pill-toggle {
  background: var(--ct-surface);
  border: 1px solid transparent;
  color: var(--ct-muted);
  font-size: 11px;
  font-weight: 500;
  padding: 3px 8px;
  border-radius: 7px;
  cursor: pointer;
  transition: all 0.14s ease;
}
.pill-toggle:hover { background: var(--ct-surface-hover); color: var(--ct-text); }
.pill-toggle.on {
  background: var(--ct-gold-bg);
  border-color: var(--ct-gold-border);
  color: var(--ct-gold);
  font-weight: 600;
}
.pill-toggle.sub.on {
  background: var(--ct-accent-bg);
  border-color: var(--ct-accent-border);
  color: var(--ct-accent);
  font-weight: 600;
}
.active-chip {
  display: inline-flex;
  align-items: center;
  gap: 4px;
}
.chip-x { opacity: 0.72; font-size: 12px; line-height: 1; }
.active-chip:hover .chip-x { opacity: 1; }

.zoom-presets { margin-left: auto; display: flex; align-items: center; justify-content: flex-end; gap: 4px; flex-wrap: wrap; }
.range-btn {
  background: var(--ct-surface);
  border: 1px solid var(--ct-border);
  color: var(--ct-muted);
  font-size: 11px;
  padding: 3px 8px;
  border-radius: 7px;
  cursor: pointer;
  transition: all 0.14s ease;
}
.range-btn:hover { color: var(--ct-text); background: var(--ct-surface-hover); }
.range-btn.active { border-color: var(--ct-accent-border); color: var(--ct-accent); background: var(--ct-accent-bg); }
.range-btn.reset { color: var(--ct-dim); }
.defaults-btn { display: inline-flex; align-items: center; gap: 4px; white-space: nowrap; }
.defaults-btn.configured { color: var(--ct-accent); border-color: var(--ct-accent-border); }

@media (max-width: 700px) {
  .tf-bar { padding-inline: 8px; }
  .tf-tabs { flex-wrap: wrap; min-width: 0; }
}
</style>
