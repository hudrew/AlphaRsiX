<template>
  <el-card shadow="never">
    <template #header>
      <div class="card-hdr">
        <span class="card-hdr-title">MT5 回测、Agent 与曲线时区配置 (config/mt5-backtest.yaml)</span>
        <el-button size="small" type="primary" :loading="saving" @click="$emit('save')">
          保存 MT5 回测配置
        </el-button>
      </div>
    </template>

    <el-form v-if="cfgForm" :model="cfgForm" label-position="top" size="small" class="settings-grid">
      <el-card shadow="never" class="sub-card">
        <template #header><span class="sub-hdr">自动存档策略</span></template>
        <el-form-item label="开启自动存档总开关">
          <el-switch v-model="cfgForm.autoArchiveEnabled" />
        </el-form-item>
        <el-form-item label="平台发起的 MT5 回测完成后自动存档">
          <el-switch v-model="cfgForm.autoArchiveFromAgentRuns" :disabled="!cfgForm.autoArchiveEnabled" />
        </el-form-item>
        <el-form-item label="Windows Agent 目录监听（MT5 GUI 手动测试自动归档）">
          <el-switch v-model="cfgForm.autoArchiveFromWatcher" :disabled="!cfgForm.autoArchiveEnabled" />
        </el-form-item>
        <el-form-item label="自动归档完成后后台自动触发 AI 初诊">
          <el-switch v-model="cfgForm.autoTriggerAiReview" :disabled="!cfgForm.autoArchiveEnabled" />
        </el-form-item>
        <el-form-item label="自动转正最小交易笔数（低于此值进入草稿区 STAGING）">
          <el-input-number v-model="cfgForm.autoArchiveMinTrades" :min="0" :max="1000" style="width: 100%" />
        </el-form-item>
        <el-form-item label="自动转正最小盈利因子 PF（0 表示不限）">
          <el-input-number v-model="cfgForm.autoArchiveMinProfitFactor" :min="0" :max="10" :step="0.1" :precision="2" style="width: 100%" />
        </el-form-item>
        <el-form-item label="非星标自动存档最大保留份数">
          <el-input-number v-model="cfgForm.maxAutoArchivesRetained" :min="10" :max="2000" style="width: 100%" />
        </el-form-item>
        <el-form-item label="非星标自动存档保留天数（0=永久保留）">
          <el-input-number v-model="cfgForm.autoArchiveRetentionDays" :min="0" :max="3650" style="width: 100%" />
        </el-form-item>
      </el-card>

      <el-card shadow="never" class="sub-card">
        <template #header><span class="sub-hdr">Agent 鉴权与实时曲线时区</span></template>
        <el-form-item label="本机 Tester Agent 鉴权 Token (agentToken)">
          <el-input v-model="cfgForm.agentToken" type="password" show-password clearable placeholder="与 start-agent.ps1 的 -Token 一致" />
        </el-form-item>
        <el-form-item label="Agent 心跳超时判定 (秒)">
          <el-input-number v-model="cfgForm.agentHeartbeatTimeoutSec" :min="5" :max="300" style="width: 100%" />
        </el-form-item>
        <el-form-item label="实时净值曲线采样间隔 (秒)">
          <el-input-number v-model="cfgForm.curveSampleIntervalSec" :min="1" :max="3600" style="width: 100%" />
        </el-form-item>
        <el-form-item label="实时曲线券商时区模式 (curveTimeZoneMode)">
          <el-select v-model="cfgForm.curveTimeZoneMode" style="width: 100%">
            <el-option v-for="m in ['US_DST_EET', 'EU_DST_EET', 'UTC', 'FIXED_OFFSET', 'CUSTOM_ZONE_ID']" :key="m" :label="m" :value="m" />
          </el-select>
        </el-form-item>
        <el-form-item v-if="cfgForm.curveTimeZoneMode === 'FIXED_OFFSET'" label="固定 UTC 偏移小时">
          <el-input-number v-model="cfgForm.curveFixedOffsetHours" :min="-12" :max="14" style="width: 100%" />
        </el-form-item>
        <el-form-item v-if="cfgForm.curveTimeZoneMode === 'CUSTOM_ZONE_ID'" label="自定义 IANA 时区 ID">
          <el-input v-model="cfgForm.curveZoneId" placeholder="Europe/Helsinki" />
        </el-form-item>
      </el-card>

      <el-card v-if="cfgForm.defaults" shadow="never" class="sub-card">
        <template #header><span class="sub-hdr">回测默认模板</span></template>
        <el-form-item label="默认回测品种 (symbol)">
          <el-input v-model="cfgForm.defaults.symbol" placeholder="XAUUSD" />
        </el-form-item>
        <el-form-item label="默认周期 (timeframe)">
          <el-select v-model="cfgForm.defaults.timeframe" style="width: 100%">
            <el-option v-for="tf in ['M1', 'M5', 'M15', 'M30', 'H1', 'H4', 'D1']" :key="tf" :label="tf" :value="tf" />
          </el-select>
        </el-form-item>
        <el-form-item label="Tick 建模模式 (model)">
          <el-select v-model="cfgForm.defaults.model" style="width: 100%">
            <el-option :value="4" label="4 — 基于真实报价的每次报价 (推荐)" />
            <el-option :value="0" label="0 — 每次报价" />
            <el-option :value="1" label="1 — 仅 1 分钟 OHLC" />
            <el-option :value="2" label="2 — 仅开盘价" />
          </el-select>
        </el-form-item>
        <el-form-item label="默认初始入金 (deposit)">
          <el-input-number v-model="cfgForm.defaults.deposit" :min="100" :step="1000" style="width: 100%" />
        </el-form-item>
        <el-form-item label="账户币种 (currency)">
          <el-input v-model="cfgForm.defaults.currency" placeholder="USD" />
        </el-form-item>
        <el-form-item label="默认杠杆 (leverage)">
          <el-input v-model="cfgForm.defaults.leverage" placeholder="1:100" />
        </el-form-item>
        <el-form-item label="点差设置 (spread，0=使用真实点差)">
          <el-input-number v-model="cfgForm.defaults.spread" :min="0" :max="500" style="width: 100%" />
        </el-form-item>
        <el-form-item label="可视化模式 (visual)">
          <el-switch v-model="cfgForm.defaults.visual" />
        </el-form-item>
      </el-card>
    </el-form>
  </el-card>
</template>

<script setup lang="ts">
import type { Mt5BacktestConfigForm } from '@/types/alpharsix';

defineProps<{
  cfgForm: Mt5BacktestConfigForm | null;
  saving: boolean;
}>();

defineEmits<{
  (e: 'save'): void;
}>();
</script>

<style scoped>
.settings-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(300px, 1fr));
  gap: 14px;
}
.sub-card { background: var(--bg-subtle) !important; }
.sub-hdr { font-size: 13px; font-weight: 600; color: var(--text-primary); }
</style>
