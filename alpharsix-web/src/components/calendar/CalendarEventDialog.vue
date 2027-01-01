<template>
  <el-dialog
    :model-value="visible"
    :title="editingId ? '编辑财经事件 / 录入实值' : '新增宏观数据或大事件'"
    width="640px"
    @update:model-value="(val: boolean) => $emit('update:visible', val)"
  >
    <div v-if="!editingId" class="preset-bar">
      <span style="font-size: 12px; color: var(--text-secondary)">快捷模板：</span>
      <el-button v-for="p in presets" :key="p.key" size="small" @click="$emit('apply-preset', p)">
        {{ p.shortLabel }}
      </el-button>
    </div>

    <el-form :model="form" label-position="top" size="small">
      <el-form-item label="事件名称">
        <el-input v-model="form.eventName" placeholder="如：美国非农就业人口变动 (NFP) / 中东地缘局势升级" />
      </el-form-item>

      <div class="form-row-3">
        <el-form-item label="关联币种 / 范围">
          <el-select v-model="form.currency" style="width: 100%">
            <el-option label="USD (美国·核心影响黄金)" value="USD" />
            <el-option label="GEO (地缘/避险·全市场)" value="GEO" />
            <el-option label="EUR (欧元区)" value="EUR" />
            <el-option label="GBP (英国)" value="GBP" />
            <el-option label="JPY (日本)" value="JPY" />
            <el-option label="CNY (中国/央行购金)" value="CNY" />
            <el-option label="AUD (澳大利亚)" value="AUD" />
            <el-option label="CAD (加拿大)" value="CAD" />
            <el-option label="CHF (瑞士)" value="CHF" />
          </el-select>
        </el-form-item>

        <el-form-item label="事件类别">
          <el-select v-model="form.category" style="width: 100%">
            <el-option label="非农就业 (NFP)" value="NFP" />
            <el-option label="通胀 CPI" value="CPI" />
            <el-option label="美联储 FOMC" value="FOMC" />
            <el-option label="核心 PCE" value="PCE" />
            <el-option label="就业/初请失业金" value="JOBS" />
            <el-option label="PMI / GDP / 零售" value="PMI_GDP" />
            <el-option label="央行与购金" value="CENTRAL_BANK" />
            <el-option label="地缘/避险大事件" value="GEOPOLITICAL" />
            <el-option label="其他宏观事件" value="OTHER" />
          </el-select>
        </el-form-item>

        <el-form-item label="重要级别">
          <el-select v-model="form.importance" style="width: 100%">
            <el-option label="HIGH (高危·触发黑窗)" value="HIGH" />
            <el-option label="MEDIUM (中级)" value="MEDIUM" />
            <el-option label="LOW (一般)" value="LOW" />
          </el-select>
        </el-form-item>
      </div>

      <div class="form-row-2">
        <el-form-item label="公布时间（北京时间 BJT UTC+8）">
          <el-date-picker
            v-model="form.bjtDateTime"
            type="datetime"
            format="YYYY-MM-DD HH:mm:ss"
            value-format="YYYY-MM-DD HH:mm:ss"
            placeholder="选择北京时间"
            style="width: 100%"
          />
        </el-form-item>

        <el-form-item label="黄金利多/利空传导逻辑">
          <el-select v-model="form.goldImpactMode" style="width: 100%">
            <el-option label="逆向美元型（实值>预期 利空黄金，如非农/CPI/PCE）" value="INVERSE_USD" />
            <el-option label="正向黄金型（实值>预期 利多黄金，如失业率/初请/避险）" value="DIRECT_GOLD" />
            <el-option label="双向高波型（讲话/纪要/发布会，防双向洗盘）" value="NEUTRAL_VOLATILITY" />
          </el-select>
        </el-form-item>
      </div>

      <div class="form-row-3">
        <el-form-item label="前值 (Previous)">
          <el-input v-model="form.previous" placeholder="如 190K / 2.7%" />
        </el-form-item>
        <el-form-item label="市场预期 (Forecast)">
          <el-input v-model="form.forecast" placeholder="如 185K / 2.6%" />
        </el-form-item>
        <el-form-item label="公布实值 (Actual，公布后录入)">
          <el-input v-model="form.actual" placeholder="公布后填写自动判多空" />
        </el-form-item>
      </div>

      <el-form-item label="备注与行情推演要点">
        <el-input v-model="form.notes" type="textarea" :rows="2" placeholder="记录关注分项、市场定价或避险背景" />
      </el-form-item>
    </el-form>

    <template #footer>
      <el-button @click="$emit('update:visible', false)">取消</el-button>
      <el-button type="primary" :loading="savingEvent" @click="$emit('submit')">保存至日历</el-button>
    </template>
  </el-dialog>
</template>

<script setup lang="ts">
import type { CalendarEventFormState, EventPreset } from './calendarHelpers';

defineProps<{
  visible: boolean;
  editingId: string;
  savingEvent: boolean;
  presets: EventPreset[];
  form: CalendarEventFormState;
}>();

defineEmits<{
  'update:visible': [value: boolean];
  'apply-preset': [preset: EventPreset];
  submit: [];
}>();
</script>

<style scoped>
.preset-bar { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; margin-bottom: 12px; }
.form-row-2 { display: grid; grid-template-columns: 1fr 1fr; gap: 10px; }
.form-row-3 { display: grid; grid-template-columns: repeat(3, 1fr); gap: 10px; }
</style>
