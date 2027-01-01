<template>
  <div class="tester-pane">
    <div class="tester-scroll">
      <el-form :model="jobForm" label-position="left" label-width="76px" size="small" class="tester-compact-form">
        <div class="tester-grid">
          <el-form-item label="EA 程序">
            <el-select v-model="jobForm.eaPath" filterable allow-create default-first-option placeholder=".ex5 路径" style="width: 100%">
              <el-option v-for="ex in discoveredExperts" :key="ex" :label="ex" :value="ex" />
            </el-select>
          </el-form-item>

          <el-form-item label="交易品种">
            <el-select v-model="jobForm.symbols" multiple filterable allow-create collapse-tags style="width: 100%">
              <el-option v-for="sym in symbolChoices" :key="sym" :label="sym" :value="sym" />
            </el-select>
          </el-form-item>

          <el-form-item label="K线周期">
            <el-select v-model="jobForm.timeframes" multiple collapse-tags style="width: 100%">
              <el-option v-for="tf in ['M1', 'M5', 'M10', 'M15', 'M30', 'H1', 'H4', 'D1']" :key="tf" :label="tf" :value="tf" />
            </el-select>
          </el-form-item>

          <el-form-item label="日期区间">
            <div class="inline-row date-range-row">
              <div class="date-pickers-pair">
                <el-date-picker v-model="jobForm.fromDate" type="date" value-format="YYYY-MM-DD" class="compact-date-picker" />
                <span class="date-sep">~</span>
                <el-date-picker v-model="jobForm.toDate" type="date" value-format="YYYY-MM-DD" class="compact-date-picker" />
              </div>
              <div class="date-presets">
                <el-button link size="small" @click="$emit('apply-date-preset', 1)">1M</el-button>
                <el-button link size="small" @click="$emit('apply-date-preset', 3)">3M</el-button>
                <el-button link size="small" @click="$emit('apply-date-preset', 6)">6M</el-button>
                <el-button link size="small" @click="$emit('apply-date-preset', 12)">1Y</el-button>
              </div>
            </div>
          </el-form-item>

          <el-form-item label="建模模式">
            <el-select v-model="jobForm.model" style="width: 100%">
              <el-option :value="4" label="基于真实报价的每次报价 (4)" />
              <el-option :value="0" label="每次报价 (0)" />
              <el-option :value="1" label="1 分钟 OHLC (1)" />
              <el-option :value="2" label="仅开盘价 (2)" />
              <el-option :value="3" label="数学计算 (3)" />
            </el-select>
          </el-form-item>

          <el-form-item label="执行延迟">
            <div class="inline-row">
              <el-select v-model="jobForm.executionMode" style="flex: 1; min-width: 0">
                <el-option :value="0" label="无延迟 (0ms)" />
                <el-option :value="20" label="固定 20ms" />
                <el-option :value="50" label="固定 50ms" />
                <el-option :value="120" label="固定 120ms" />
                <el-option :value="-1" label="随机延迟" />
              </el-select>
              <span class="mini-lbl">点差</span>
              <el-input-number v-model="jobForm.spread" :min="0" :max="500" controls-position="right" style="width: 78px" />
            </div>
          </el-form-item>

          <el-form-item label="入金/杠杆">
            <div class="inline-row">
              <el-input-number v-model="jobForm.deposit" :min="100" :step="1000" controls-position="right" style="flex: 1; min-width: 0" />
              <el-select v-model="jobForm.leverage" style="width: 82px">
                <el-option value="1:50" label="1:50" />
                <el-option value="1:100" label="1:100" />
                <el-option value="1:200" label="1:200" />
                <el-option value="1:500" label="1:500" />
              </el-select>
            </div>
          </el-form-item>

          <el-form-item label="优化模式">
            <div class="inline-row">
              <el-select v-model="jobForm.optimization" style="flex: 1; min-width: 0">
                <el-option :value="0" label="禁用（单次回测）" />
                <el-option :value="2" label="快速遗传算法" />
                <el-option :value="1" label="慢速完整穷举" />
                <el-option :value="3" label="所有市场报价品种" />
              </el-select>
              <el-select v-model="jobForm.optimizationCriterion" :disabled="jobForm.optimization === 0" style="width: 112px">
                <el-option :value="0" label="最大余额" />
                <el-option :value="1" label="余额×PF" />
                <el-option :value="4" label="余额×恢复" />
                <el-option :value="5" label="夏普比率" />
                <el-option :value="6" label="OnTester()" />
              </el-select>
            </div>
          </el-form-item>

          <el-form-item label="前向验证">
            <div class="inline-row">
              <el-select v-model="jobForm.forwardMode" style="flex: 1; min-width: 0">
                <el-option :value="0" label="关闭" />
                <el-option :value="1" label="1/2 前向" />
                <el-option :value="2" label="1/3 前向" />
                <el-option :value="3" label="1/4 前向" />
                <el-option :value="4" label="自定义日期" />
              </el-select>
              <el-date-picker
                v-if="jobForm.forwardMode === 4"
                v-model="jobForm.forwardDate"
                type="date"
                value-format="YYYY-MM-DD"
                style="width: 112px"
              />
            </div>
          </el-form-item>

          <el-form-item label="关联策略">
            <el-select v-model="jobForm.strategyId" clearable placeholder="不绑定" style="width: 100%">
              <el-option
                v-for="s in mt5LiveStrategies"
                :key="s.strategyId"
                :label="`${s.name} (#${s.magicNumber})`"
                :value="s.strategyId || ''"
              />
            </el-select>
          </el-form-item>

          <el-form-item label="存档/名称">
            <div class="inline-row">
              <el-input v-model="jobForm.name" placeholder="留空自动命名" style="flex: 1; min-width: 0" />
              <el-select v-model="jobForm.archiveMode" style="width: 86px">
                <el-option value="AUTO" label="自动档" />
                <el-option value="MANUAL" label="永久档" />
              </el-select>
            </div>
          </el-form-item>

          <el-form-item label="选项">
            <div class="inline-row options-row">
              <el-checkbox v-model="jobForm.visual">可视化</el-checkbox>
              <el-checkbox v-if="canStreamCurve" v-model="jobForm.liveCurve">实时曲线</el-checkbox>
              <el-switch v-model="jobForm.mockRun" size="small" active-text="模拟" inactive-text="真机" />
            </div>
          </el-form-item>
        </div>
      </el-form>
    </div>

    <div class="tester-start-bar">
      <div class="start-bar-left">
        <el-tag v-if="jobForm.parentArchiveId" size="small" type="warning" closable @close="jobForm.parentArchiveId = ''">
          复跑父档: {{ jobForm.parentArchiveId }}
        </el-tag>
        <el-input
          v-model="jobForm.notes"
          size="small"
          placeholder="实验假设 / 参数修改备注..."
          class="notes-input"
        />
      </div>
      <el-button
        type="success"
        size="small"
        class="mt5-start-btn"
        :loading="submittingJob"
        @click="$emit('submit-job')"
      >
        ▶ {{ jobForm.mockRun ? '开始模拟回测' : `开始 (${jobForm.symbols.length * jobForm.timeframes.length})` }}
      </el-button>
    </div>
  </div>
</template>

<script setup lang="ts">
import type { Mt5RunnerJobForm } from '@/composables/useMt5BacktestRunner';
import type { Mt5StrategyItem } from '@/types/alpharsix';

defineProps<{
  jobForm: Mt5RunnerJobForm;
  discoveredExperts: string[];
  symbolChoices: string[];
  mt5LiveStrategies: Mt5StrategyItem[];
  canStreamCurve: boolean;
  submittingJob: boolean;
}>();

defineEmits<{
  'apply-date-preset': [months: number];
  'submit-job': [];
}>();
</script>

<style scoped>
.tester-pane {
  display: flex;
  flex-direction: column;
  height: 100%;
  min-height: 0;
}
.tester-scroll {
  flex: 1;
  overflow-y: auto;
  padding: 8px 12px 4px;
}
.tester-grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 4px 16px;
}
@media (max-width: 1560px) {
  .tester-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}
@media (max-width: 920px) {
  .tester-grid {
    grid-template-columns: 1fr;
  }
}
.tester-compact-form :deep(.el-form-item) {
  margin-bottom: 6px;
  min-width: 0;
}
.tester-compact-form :deep(.el-form-item__content) {
  min-width: 0;
}
.tester-compact-form :deep(.el-form-item__label) {
  font-size: 11.5px;
  color: var(--text-secondary);
  padding-right: 6px;
}
.inline-row {
  display: flex;
  align-items: center;
  gap: 5px;
  width: 100%;
  min-width: 0;
}
.date-range-row {
  flex-wrap: wrap;
  row-gap: 4px;
}
.date-pickers-pair {
  display: flex;
  align-items: center;
  gap: 4px;
  flex: 1 1 224px;
  min-width: 0;
}
.date-pickers-pair :deep(.compact-date-picker) {
  flex: 1 1 106px;
  min-width: 104px;
  max-width: 128px;
  width: auto;
}
.date-sep {
  color: var(--text-tertiary);
  flex-shrink: 0;
}
.date-presets {
  display: inline-flex;
  align-items: center;
  gap: 2px;
  flex-shrink: 0;
}
.date-presets :deep(.el-button + .el-button) {
  margin-left: 2px;
}
.options-row {
  flex-wrap: wrap;
  row-gap: 4px;
}
.mini-lbl {
  font-size: 11px;
  color: var(--text-tertiary);
  white-space: nowrap;
}
.tester-start-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 5px 12px;
  background: var(--bg-card-2);
  border-top: 1px solid var(--border-hairline);
  flex-shrink: 0;
}
.start-bar-left {
  display: flex;
  align-items: center;
  gap: 8px;
  flex: 1;
  min-width: 0;
}
.notes-input {
  width: 100%;
  max-width: 280px;
}
.mt5-start-btn {
  min-width: 120px;
  font-weight: 600;
  flex-shrink: 0;
}
</style>
