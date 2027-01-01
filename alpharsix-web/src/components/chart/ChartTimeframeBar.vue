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

    <!-- Main chart overlay toggles -->
    <div class="toggle-grp">
      <span class="grp-lbl">主图:</span>
      <button
        v-for="item in OVERLAY_ITEMS"
        :key="item.key"
        type="button"
        class="pill-toggle"
        :class="{ on: visibleOverlays[item.key] }"
        :aria-pressed="visibleOverlays[item.key]"
        :disabled="cleanChart"
        @click="$emit('toggle-overlay', item.key)"
      >{{ item.label }}</button>
    </div>

    <div class="divider-v" />

    <!-- Sub-chart Binance/OKX mode tabs -->
    <div class="toggle-grp">
      <span class="grp-lbl">副图:</span>
      <button
        v-for="tab in SUB_TABS"
        :key="tab.key"
        type="button"
        class="pill-toggle sub"
        :class="{ on: subMode === tab.key }"
        :aria-pressed="subMode === tab.key"
        @click="$emit('select-sub-mode', tab.key)"
      >
        {{ tab.label }}
      </button>
    </div>

    <!-- Zoom quick range presets -->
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
        :title="defaultsConfigured ? '编辑已保存的默认指标和根数' : '设置重启后使用的默认指标和根数'"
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
import { Setting } from '@element-plus/icons-vue';
import { TFS, tfLabel } from '@/api/client';
import {
  CANDLE_WINDOW_OPTIONS,
  OVERLAY_ITEMS,
  SUB_TABS,
  type CandleWindow,
  type OverlayKey,
  type SubMode,
} from '@/config/chartIndicators';

defineProps<{
  selectedTf: string;
  selectedSlice: string;
  microSlices: string[];
  visibleOverlays: Record<OverlayKey, boolean>;
  cleanChart: boolean;
  subMode: SubMode;
  defaultsConfigured: boolean;
}>();

defineEmits<{
  'select-tf': [tf: string];
  'update:selectedSlice': [slice: string];
  'slice-change': [];
  'toggle-overlay': [key: OverlayKey];
  'select-sub-mode': [mode: SubMode];
  'select-window': [count: CandleWindow];
  'toggle-clean-chart': [];
  'reset-view': [];
  'open-defaults': [];
}>();
</script>

<style scoped>
.tf-bar {
  display: flex;
  align-items: center;
  gap: 9px;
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
.toggle-grp { display: flex; align-items: center; gap: 4px; flex-wrap: wrap; }
.grp-lbl { font-size: 11px; color: var(--ct-muted); font-weight: 500; }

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
.pill-toggle:disabled { opacity: 0.55; cursor: default; }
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
