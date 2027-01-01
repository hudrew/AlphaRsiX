<template>
  <!-- DIALOG: ADD / EDIT STRATEGY MAPPING -->
  <el-dialog
    :model-value="strategyDialogOpen"
    :title="editingStrategyId ? '编辑 MT5 策略映射' : '新增 MT5 策略映射'"
    width="560px"
    @update:model-value="(v: boolean) => $emit('update:strategyDialogOpen', v)"
  >
    <el-form :model="strategyForm" label-position="top">
      <div class="form-row-2">
        <el-form-item label="策略名称">
          <el-input v-model="strategyForm.name" placeholder="例如：黄金趋势突破 EA" />
        </el-form-item>
        <el-form-item label="MT5 MagicNumber">
          <el-input-number v-model="strategyForm.magicNumber" :min="1" :max="999999999" style="width: 100%" />
        </el-form-item>
      </div>

      <div class="form-row-2">
        <el-form-item label="绑定品种">
          <el-select v-model="strategyForm.symbol" filterable allow-create style="width: 100%">
            <el-option v-for="sym in availableSymbols" :key="sym" :label="sym" :value="sym" />
          </el-select>
        </el-form-item>
        <el-form-item label="默认开关模式">
          <el-select v-model="strategyForm.desiredMode" style="width: 100%">
            <el-option label="ON — 正常开启" value="ON" />
            <el-option label="PAUSE_NEW — 只平不开" value="PAUSE_NEW" />
            <el-option label="OFF — 关闭策略开仓" value="OFF" />
            <el-option label="AUTO_ALPHARSIX — 按行情状态自动放行" value="AUTO_ALPHARSIX" />
          </el-select>
        </el-form-item>
      </div>

      <div class="form-row-2">
        <el-form-item label="行情联动周期 (AUTO_ALPHARSIX)">
          <el-select v-model="strategyForm.alpharsixTimeframe" style="width: 100%">
            <el-option v-for="tf in TFS" :key="tf" :label="tfLabel(tf)" :value="tf" />
          </el-select>
        </el-form-item>
        <el-form-item label="单策略日亏上限 (USD，0=不限)">
          <el-input-number v-model="strategyForm.dailyLossLimitUsd" :min="0" :step="50" style="width: 100%" />
        </el-form-item>
      </div>

      <el-form-item label="AUTO_ALPHARSIX 允许开新仓的行情状态">
        <el-checkbox-group v-model="strategyForm.allowedAlpharsixs">
          <el-checkbox
            v-for="code in ['HIGH_VOL_TREND', 'NORMAL_MOMENTUM', 'LOW_VOL_RANGE', 'HIGH_VOL_CHOP']"
            :key="code"
            :value="code"
          >
            {{ ALPHARSIX_CN[code] }} ({{ code }})
          </el-checkbox>
        </el-checkbox-group>
      </el-form-item>

      <div class="form-row-2">
        <el-form-item label="绑定账户标识（留空=所有账户通用）">
          <el-input v-model="strategyForm.accountId" placeholder="例如 DEMO_123456（可留空）" />
        </el-form-item>
        <el-form-item label="MICRO HALT 自动护盾">
          <el-switch
            v-model="strategyForm.haltAutoPause"
            active-text="HALT 时自动只平不开"
            inactive-text="忽略 HALT"
          />
        </el-form-item>
      </div>

      <el-form-item label="策略备注">
        <el-input v-model="strategyForm.notes" placeholder="记录策略风格、时间框架或注意事项" />
      </el-form-item>
    </el-form>

    <template #footer>
      <el-button @click="$emit('update:strategyDialogOpen', false)">取消</el-button>
      <el-button type="primary" :loading="savingStrategy" @click="$emit('submit-strategy')">保存映射</el-button>
    </template>
  </el-dialog>

  <!-- DIALOG: GLOBAL RISK & BRIDGE SETTINGS -->
  <el-dialog
    :model-value="riskDialogOpen"
    title="MT5 全局风控与心跳参数设置"
    width="480px"
    @update:model-value="(v: boolean) => $emit('update:riskDialogOpen', v)"
  >
    <el-form :model="riskForm" label-position="top">
      <div class="form-row-2">
        <el-form-item label="账户日亏熔断上限 (USD，0=禁用)">
          <el-input-number v-model="riskForm.maxDailyLossUsd" :min="0" :step="50" style="width: 100%" />
        </el-form-item>
        <el-form-item label="账户日亏熔断比例 (%，0=禁用)">
          <el-input-number v-model="riskForm.maxDailyLossPct" :min="0" :max="100" :step="0.5" style="width: 100%" />
        </el-form-item>
      </div>
      <el-form-item label="触及日亏红线时自动动作">
        <el-switch
          v-model="riskForm.autoPauseOnDailyLoss"
          active-text="自动降级为只平不开 (PAUSE_NEW)"
          inactive-text="仅提示不干预"
        />
      </el-form-item>
      <el-form-item label="MT5 心跳失联判定超时 (秒)">
        <el-input-number v-model="riskForm.heartbeatTimeoutSec" :min="4" :max="120" style="width: 100%" />
      </el-form-item>
      <el-form-item label="可选 Bridge 鉴权 Token（本机 127.0.0.1 可留空）">
        <el-input
          v-model="riskForm.bridgeToken"
          show-password
          placeholder="留空不修改或禁用；设置后需与 AlpharsixBridgeEA 的 InpBridgeToken 一致"
        />
      </el-form-item>
    </el-form>
    <template #footer>
      <el-button @click="$emit('update:riskDialogOpen', false)">取消</el-button>
      <el-button type="primary" :loading="savingGlobal" @click="$emit('submit-risk')">保存风控配置</el-button>
    </template>
  </el-dialog>
</template>

<script setup lang="ts">
import { ALPHARSIX_CN, TFS, tfLabel } from '@/api/client';
import type { Mt5RiskFormState, Mt5StrategyFormState } from './types';

defineProps<{
  strategyDialogOpen: boolean;
  editingStrategyId: string | null;
  strategyForm: Mt5StrategyFormState;
  availableSymbols: string[];
  savingStrategy: boolean;
  riskDialogOpen: boolean;
  riskForm: Mt5RiskFormState;
  savingGlobal: boolean;
}>();

defineEmits<{
  'update:strategyDialogOpen': [v: boolean];
  'update:riskDialogOpen': [v: boolean];
  'submit-strategy': [];
  'submit-risk': [];
}>();
</script>

<style scoped>
.form-row-2 {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 12px;
}
</style>
