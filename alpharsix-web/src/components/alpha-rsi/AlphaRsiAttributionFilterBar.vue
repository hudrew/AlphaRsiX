<template>
  <el-card shadow="never" class="filter-bar-card">
    <div class="filter-row">
      <el-select
        v-model="filters.profileId"
        size="small"
        clearable
        placeholder="绑定策略档案（可选）"
        style="width: 190px"
        @change="$emit('profile-change', String($event ?? ''))"
      >
        <el-option
          v-for="p in profiles"
          :key="p.profileId"
          :label="`${p.eaName} (${p.symbol})`"
          :value="p.profileId"
        />
      </el-select>

      <el-select v-model="filters.runMode" size="small" style="width: 145px" @change="$emit('refresh')">
        <el-option label="全部模式" value="ALL" />
        <el-option label="实盘 (LIVE)" value="LIVE" />
        <el-option label="模拟 (DEMO)" value="DEMO" />
        <el-option label="回测 (BACKTEST)" value="BACKTEST" />
        <el-option label="实盘 vs 回测对照" value="COMPARE" />
      </el-select>

      <el-input v-model="filters.symbol" size="small" style="width: 96px" placeholder="品种" @change="$emit('refresh')" />

      <el-select v-model="filters.timeframe" size="small" style="width: 88px">
        <el-option v-for="tf in timeframeOptions" :key="tf" :label="tf" :value="tf" />
      </el-select>

      <el-button size="small" link type="primary" @click="showAdvanced = !showAdvanced">
        {{ showAdvanced ? '收起高级筛选' : '高级筛选（时段/Magic/热力图轴）' }}
      </el-button>

      <div class="filter-spacer" />

      <el-button size="small" :loading="refreshing" @click="$emit('refresh')">刷新</el-button>

      <el-dropdown trigger="click" @command="$emit('import-command', String($event))">
        <el-button size="small" :disabled="!isAdmin" :loading="loadingSample">
          导入数据 ▾
        </el-button>
        <template #dropdown>
          <el-dropdown-menu>
            <el-dropdown-item command="mt5-archive">从 MT5 回测存档一键导入（推荐）</el-dropdown-item>
            <el-dropdown-item command="csv-jsonl">上传 / 粘贴 CSV 或 JSONL 快照</el-dropdown-item>
            <el-dropdown-item command="fixture" divided>加载合成测试夹具（体验流程）</el-dropdown-item>
          </el-dropdown-menu>
        </template>
      </el-dropdown>
    </div>

    <div v-if="showAdvanced" class="advanced-filter-row">
      <el-input-number
        v-model="filters.magicNumber"
        size="small"
        :controls="false"
        placeholder="Magic 槽位"
        style="width: 110px"
        @change="$emit('refresh')"
      />

      <el-date-picker
        v-model="filters.timeRange"
        type="datetimerange"
        size="small"
        value-format="YYYY-MM-DD HH:mm:ss"
        range-separator="至"
        start-placeholder="开始时间"
        end-placeholder="结束时间"
        style="width: 280px"
        @change="$emit('refresh')"
      />

      <el-radio-group v-model="filters.tzMode" size="small" @change="$emit('refresh')">
        <el-radio-button value="UTC">UTC</el-radio-button>
        <el-radio-button value="BJT">北京时间</el-radio-button>
      </el-radio-group>

      <el-select v-model="filters.signalAction" size="small" style="width: 130px" @change="$emit('refresh')">
        <el-option label="已成交 (EXECUTED)" value="EXECUTED" />
        <el-option label="被过滤 (FILTERED)" value="FILTERED_BY_SLOT" />
        <el-option label="全部信号" value="ALL" />
      </el-select>

      <el-select v-model="heatmapParams.xFactor" size="small" style="width: 155px" @change="$emit('load-heatmap')">
        <el-option v-for="f in factorOptions" :key="f.value" :label="`X: ${f.label}`" :value="f.value" />
      </el-select>

      <el-select v-model="heatmapParams.yFactor" size="small" style="width: 155px" @change="$emit('load-heatmap')">
        <el-option v-for="f in factorOptions" :key="f.value" :label="`Y: ${f.label}`" :value="f.value" />
      </el-select>

      <el-select v-model="heatmapParams.metric" size="small" style="width: 130px" @change="$emit('load-heatmap')">
        <el-option label="净期望 (R)" value="expectancy_r" />
        <el-option label="净期望 ($)" value="expectancy_usd" />
        <el-option label="Profit Factor" value="profit_factor" />
        <el-option label="胜率 (%)" value="win_rate" />
        <el-option label="样本量 (n)" value="count" />
      </el-select>
    </div>

    <div class="preset-row">
      <span class="preset-label">快捷热力图组合：</span>
      <el-button
        v-for="p in heatmapPresets"
        :key="p.label"
        size="small"
        link
        type="primary"
        @click="$emit('apply-preset', p.x, p.y)"
      >
        {{ p.label }}
      </el-button>
    </div>

    <!-- COMPARE Mode Controls -->
    <div v-if="filters.runMode === 'COMPARE'" class="compare-bar">
      <el-tag size="small" type="primary" effect="plain">实盘 vs 回测逐单对照</el-tag>
      <el-input
        v-model="compareParams.liveSourceRefId"
        size="small"
        clearable
        placeholder="实盘 sourceRefId（留空匹配全部 LIVE）"
        style="width: 210px"
        @change="$emit('load-reconcile')"
      />
      <el-input
        v-model="compareParams.backtestSourceRefId"
        size="small"
        clearable
        placeholder="回测 sourceRefId（留空匹配全部 BACKTEST）"
        style="width: 225px"
        @change="$emit('load-reconcile')"
      />
      <span class="preset-label">时间容差 (秒):</span>
      <el-input-number
        v-model="compareParams.toleranceSec"
        size="small"
        :min="1"
        :max="60"
        style="width: 90px"
        @change="$emit('load-reconcile')"
      />
      <el-button size="small" type="primary" plain @click="$emit('load-reconcile')">执行对照</el-button>
    </div>
  </el-card>
</template>

<script setup lang="ts">
import { ref } from 'vue';
import type { EaProfileRecord } from '@/types/alphaRsi';

export interface AttributionFilterState {
  profileId: string;
  symbol: string;
  timeframe: string;
  runMode: string;
  signalAction: string;
  magicNumber: number | undefined;
  timeRange: [string, string] | null;
  tzMode: 'UTC' | 'BJT';
}

export interface AttributionHeatmapParams {
  xFactor: string;
  yFactor: string;
  bins: number;
  metric: string;
}

export interface AttributionCompareParams {
  liveSourceRefId: string;
  backtestSourceRefId: string;
  toleranceSec: number;
}

defineProps<{
  filters: AttributionFilterState;
  heatmapParams: AttributionHeatmapParams;
  compareParams: AttributionCompareParams;
  profiles: EaProfileRecord[];
  timeframeOptions: string[];
  factorOptions: Array<{ label: string; value: string }>;
  heatmapPresets: Array<{ label: string; x: string; y: string }>;
  refreshing: boolean;
  loadingSample: boolean;
  isAdmin: boolean;
}>();

defineEmits<{
  'profile-change': [profileId: string];
  refresh: [];
  'import-command': [command: string];
  'load-heatmap': [];
  'apply-preset': [x: string, y: string];
  'load-reconcile': [];
}>();

const showAdvanced = ref(false);
</script>

<style scoped>
.filter-bar-card :deep(.el-card__body) {
  padding: 10px 14px;
}
.filter-row {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}
.filter-spacer {
  flex: 1;
}
.advanced-filter-row {
  margin-top: 8px;
  padding-top: 8px;
  border-top: 1px dashed var(--border-hairline);
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}
.preset-row {
  margin-top: 8px;
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}
.compare-bar {
  margin-top: 10px;
  padding-top: 10px;
  border-top: 1px dashed var(--border-hairline);
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}
.preset-label {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}
</style>
