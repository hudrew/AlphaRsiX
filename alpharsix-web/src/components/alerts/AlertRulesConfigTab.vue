<template>
  <div>
    <div class="rules-grid">
      <el-card shadow="never" class="sub-card">
        <template #header><span>浏览器端实时提醒偏好（即时生效并自动记住）</span></template>
        <div class="channel-list">
          <div class="channel-row">
            <div>
              <div class="ch-title">站内右上角弹窗提醒</div>
              <div class="hint-text">检测到已开启品种的新信号时，在页面右上角弹出通知卡片</div>
            </div>
            <el-switch
              :model-value="alertPopupEnabled"
              @update:model-value="(v: string | number | boolean) => $emit('update:alertPopupEnabled', Boolean(v))"
            />
          </div>
          <div class="channel-row">
            <div>
              <div class="ch-title">提示音播报</div>
              <div class="hint-text">新信号到达时播放清脆提示音</div>
            </div>
            <div style="display: flex; align-items: center; gap: 8px">
              <el-button size="small" @click="$emit('test-chime')">试听</el-button>
              <el-switch
                :model-value="alertSoundEnabled"
                @update:model-value="(v: string | number | boolean) => $emit('update:alertSoundEnabled', Boolean(v))"
              />
            </div>
          </div>
          <div class="channel-row">
            <div>
              <div class="ch-title">系统桌面通知 (Browser Notification)</div>
              <div class="hint-text">切出浏览器窗口时仍可在操作系统通知栏接收提醒</div>
            </div>
            <el-switch
              :model-value="desktopNotifyEnabled"
              @change="(v: string | number | boolean) => $emit('toggle-desktop-notify', Boolean(v))"
            />
          </div>
        </div>
      </el-card>

      <el-card shadow="never" class="sub-card">
        <template #header><span>监控周期、优先级与防刷屏冷却</span></template>
        <el-form label-position="top" size="small">
          <div class="form-2">
            <el-form-item label="最低提醒级别">
              <el-select v-model="form.minSeverity" style="width: 100%">
                <el-option label="INFO — 接收全部级别 (高/中/一般)" value="INFO" />
                <el-option label="MEDIUM — 仅中优先级与高优先级" value="MEDIUM" />
                <el-option label="HIGH — 仅高优先级核心信号" value="HIGH" />
              </el-select>
            </el-form-item>
            <el-form-item label="同规则冷却去重 (秒)">
              <el-input-number v-model="form.cooldownSec" :min="0" :step="30" style="width: 100%" />
            </el-form-item>
          </div>
          <el-form-item label="监控周期（空选则监控全部 8 个周期）">
            <el-checkbox-group v-model="form.monitoredTimeframes" class="tf-checks">
              <el-checkbox v-for="tf in TFS" :key="tf" :value="tf">{{ tfLabel(tf) }}</el-checkbox>
            </el-checkbox-group>
          </el-form-item>
        </el-form>
      </el-card>
    </div>

    <el-card shadow="never" class="sub-card" style="margin-top: 12px">
      <template #header><span>技术指标触发规则开关</span></template>
      <div class="rule-switches">
        <el-checkbox v-model="form.enableEmaCross">EMA 金叉 / 死叉</el-checkbox>
        <el-checkbox v-model="form.enableMacdCross">MACD 金叉 / 死叉</el-checkbox>
        <el-checkbox v-model="form.enableRsiExtreme">RSI 超买 / 超卖</el-checkbox>
        <el-checkbox v-model="form.enableKdjCross">KDJ 低位金叉 / 高位死叉</el-checkbox>
        <el-checkbox v-model="form.enableBollBreakout">布林上下轨突破</el-checkbox>
        <el-checkbox v-model="form.enableBollSqueeze">布林带极度收口 (Squeeze)</el-checkbox>
        <el-checkbox v-model="form.enablePocBreakout">VPVR 筹码 POC 突破</el-checkbox>
        <el-checkbox v-model="form.enableVolumeSpike">放量异动预警</el-checkbox>
        <el-checkbox v-model="form.enableAlpharsixResonance">行情状态 + 指标共振</el-checkbox>
        <el-checkbox v-model="form.enableCapitalBomb">⚡ 资金炸弹 / 扫损吸收异动</el-checkbox>
        <el-checkbox v-model="form.enableKeyLevelBreakout">🎯 强共振关键位突破 (KeyLevel)</el-checkbox>
        <el-checkbox v-model="form.enableLiquiditySweep">🌊 流动性扫损假突破反转 (EQH/EQL/PDH/PDL)</el-checkbox>
      </div>
      <div style="margin-top: 12px; display: flex; align-items: center; gap: 12px; flex-wrap: wrap">
        <span class="hint-text">强共振关键位最低强度门槛 (strength):</span>
        <el-input-number v-model="form.keyLevelMinStrength" :min="0" :max="100" size="small" style="width: 110px" />
        <span class="hint-text">默认 4（仅触发多因子叠加的高权重阻力/支撑带）</span>
      </div>
    </el-card>

    <el-card shadow="never" class="sub-card" style="margin-top: 12px">
      <template #header><span>夜间 / 静音免打扰时段（北京时间 UTC+8，仅静默外部 Webhook/Telegram 推送）</span></template>
      <div style="display: flex; align-items: center; gap: 16px; flex-wrap: wrap">
        <el-switch v-model="form.quietHoursEnabled" active-text="开启免打扰" inactive-text="全天候推送" />
        <div style="display: flex; align-items: center; gap: 6px; font-size: 12.5px">
          <span>开始小时</span>
          <el-input-number v-model="form.quietHoursStartBjt" :min="0" :max="23" size="small" :disabled="!form.quietHoursEnabled" style="width: 90px" />
          <span>:00 至 结束小时</span>
          <el-input-number v-model="form.quietHoursEndBjt" :min="0" :max="23" size="small" :disabled="!form.quietHoursEnabled" style="width: 90px" />
          <span>:00 (支持跨午夜如 23→7)</span>
        </div>
        <el-checkbox v-model="form.quietHoursAllowHigh" :disabled="!form.quietHoursEnabled">
          静音期仍放行 HIGH 级核心信号
        </el-checkbox>
      </div>
    </el-card>

    <el-card shadow="never" class="sub-card" style="margin-top: 12px">
      <template #header>
        <div class="card-hdr">
          <span>外部 Webhook 通道（单一真源：数据与通道）</span>
          <el-button size="small" type="primary" plain @click="$emit('manage-webhooks')">
            去管理 Webhook 通道 →
          </el-button>
        </div>
      </template>
      <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap; margin-bottom: 8px">
        <el-tag :type="form.webhookEnabled ? 'success' : 'info'" size="small" effect="plain">
          基础通道: {{ form.webhookEnabled ? '已启用' : '未启用' }}
        </el-tag>
        <el-tag
          v-for="ch in webhookChannels"
          :key="ch.id"
          size="small"
          :type="ch.enabled ? 'success' : 'info'"
          effect="plain"
        >
          {{ ch.name }} ({{ ch.type || ch.provider || 'WEBHOOK' }} · {{ ch.enabled ? '已启用' : '已停用' }})
        </el-tag>
        <span v-if="webhookChannels.length === 0" class="hint-text">尚未在外部接入中心配置多渠道 Webhook</span>
      </div>
      <div class="hint-text">
        所有外部推送均统一由「系统设置 → 数据与通道 → Webhook 通道」维护，并自动遵循监控品种、冷却去重、BJT 免打扰与 HALT 熔断静默红线。
      </div>
    </el-card>
  </div>
</template>

<script setup lang="ts">
import { TFS, tfLabel } from '@/api/client';
import type { AlertFormState, WebhookChannelSummary } from './types';

defineProps<{
  form: AlertFormState;
  webhookChannels: WebhookChannelSummary[];
  alertPopupEnabled: boolean;
  alertSoundEnabled: boolean;
  desktopNotifyEnabled: boolean;
}>();

defineEmits<{
  'update:alertPopupEnabled': [value: boolean];
  'update:alertSoundEnabled': [value: boolean];
  'toggle-desktop-notify': [value: boolean];
  'test-chime': [];
  'manage-webhooks': [];
}>();
</script>

<style scoped>
.hint-text { font-size: 12px; color: var(--text-tertiary); }
.rules-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(420px, 100%), 1fr));
  gap: 12px;
}
.sub-card { background: var(--bg-subtle) !important; }
.channel-list { display: flex; flex-direction: column; gap: 12px; }
.channel-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding-bottom: 10px;
  border-bottom: 1px solid var(--border-hairline);
}
.channel-row:last-child { padding-bottom: 0; border-bottom: none; }
.ch-title { font-size: 13px; font-weight: 600; color: var(--text-primary); margin-bottom: 2px; }
.form-2 { display: grid; grid-template-columns: 1fr 1fr; gap: 12px; }
.tf-checks { display: flex; flex-wrap: wrap; gap: 10px; }
.rule-switches {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(260px, 1fr));
  gap: 10px 14px;
}
.rule-switches :deep(.el-checkbox) {
  margin-right: 0;
  height: auto;
  align-items: flex-start;
}
.rule-switches :deep(.el-checkbox__input) {
  margin-top: 2px;
}
.rule-switches :deep(.el-checkbox__label) {
  white-space: normal;
  line-height: 1.35;
}
</style>
