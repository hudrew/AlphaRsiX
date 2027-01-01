<template>
  <!-- DIALOG: MACRO SOURCE -->
  <el-dialog
    :model-value="macroDlgOpen"
    :title="macroEditMode ? `编辑宏观源: ${macroForm.id}` : '新增宏观风向源'"
    width="560px"
    @update:model-value="(v: boolean) => $emit('update:macroDlgOpen', v)"
  >
    <el-form :model="macroForm" label-position="top" size="small">
      <div class="form-row-2">
        <el-form-item label="源 ID" required><el-input v-model="macroForm.id" :disabled="macroEditMode" placeholder="如 custom-macro" /></el-form-item>
        <el-form-item label="显示名称" required><el-input v-model="macroForm.name" /></el-form-item>
        <el-form-item label="类型">
          <el-select v-model="macroForm.type" style="width: 100%">
            <el-option label="EASTMONEY (国内免代理直连)" value="EASTMONEY" />
            <el-option label="YAHOO_FINANCE (海外代理)" value="YAHOO_FINANCE" />
            <el-option label="CUSTOM_HTTP" value="CUSTOM_HTTP" />
          </el-select>
        </el-form-item>
        <el-form-item label="优先级"><el-input-number v-model="macroForm.priority" :min="1" :max="999" style="width: 100%" /></el-form-item>
      </div>
      <div class="form-row-2">
        <el-form-item label="Base URL" required><el-input v-model="macroForm.baseUrl" placeholder="https://push2his.eastmoney.com" /></el-form-item>
        <el-form-item label="路由策略">
          <el-select v-model="macroForm.proxyPolicy" style="width: 100%">
            <el-option label="DIRECT（国内直连）" value="DIRECT" />
            <el-option label="PROXY（走代理池）" value="PROXY" />
            <el-option label="AUTO（自动）" value="AUTO" />
          </el-select>
        </el-form-item>
      </div>
      <div class="form-row-2">
        <el-form-item label="Bearer Token / API Key（独立落盘 secrets）">
          <el-input v-model="macroForm.apiKey" type="password" show-password placeholder="留空保持不变" />
        </el-form-item>
        <el-form-item label="超时 (秒)"><el-input-number v-model="macroForm.timeoutSec" :min="2" :max="60" style="width: 100%" /></el-form-item>
      </div>
      <el-form-item label="备注"><el-input v-model="macroForm.description" /></el-form-item>
      <el-form-item label="因子代码映射（可选，每行如 DXY=DX-Y.NYB）">
        <el-input v-model="macroForm.overridesText" type="textarea" :rows="2" class="mono" />
      </el-form-item>
      <el-switch v-model="macroForm.enabled" active-text="启用" inactive-text="禁用" />
    </el-form>
    <template #footer>
      <el-button @click="$emit('update:macroDlgOpen', false)">取消</el-button>
      <el-button type="primary" @click="$emit('save-macro')">保存</el-button>
    </template>
  </el-dialog>

  <!-- DIALOG: CALENDAR SOURCE -->
  <el-dialog
    :model-value="calDlgOpen"
    :title="calEditMode ? `编辑财经日历源: ${calForm.id}` : '新增财经日历源'"
    width="560px"
    @update:model-value="(v: boolean) => $emit('update:calDlgOpen', v)"
  >
    <el-form :model="calForm" label-position="top" size="small">
      <div class="form-row-2">
        <el-form-item label="源 ID" required><el-input v-model="calForm.id" :disabled="calEditMode" placeholder="如 custom-calendar" /></el-form-item>
        <el-form-item label="显示名称" required><el-input v-model="calForm.name" /></el-form-item>
        <el-form-item label="类型">
          <el-select v-model="calForm.type" style="width: 100%">
            <el-option label="FOREX_FACTORY_JSON" value="FOREX_FACTORY_JSON" />
            <el-option label="MT5_LOCAL (本机 MT5 原生日历)" value="MT5_LOCAL" />
            <el-option label="CUSTOM_JSON" value="CUSTOM_JSON" />
          </el-select>
        </el-form-item>
        <el-form-item label="优先级"><el-input-number v-model="calForm.priority" :min="1" :max="999" style="width: 100%" /></el-form-item>
      </div>
      <el-form-item v-if="calForm.type !== 'MT5_LOCAL'" label="Feed URL 列表（每行一个 JSON 地址）" required>
        <el-input v-model="calForm.urlsText" type="textarea" :rows="3" class="mono" placeholder="https://..." />
      </el-form-item>
      <div class="form-row-2">
        <el-form-item label="路由策略">
          <el-select v-model="calForm.proxyPolicy" style="width: 100%">
            <el-option label="DIRECT（本地/国内直连）" value="DIRECT" />
            <el-option label="PROXY（走代理池）" value="PROXY" />
            <el-option label="AUTO（自动）" value="AUTO" />
          </el-select>
        </el-form-item>
        <el-form-item label="超时 (秒)"><el-input-number v-model="calForm.timeoutSec" :min="2" :max="60" style="width: 100%" /></el-form-item>
      </div>
      <el-form-item label="Bearer Token（可选，独立落盘 secrets）">
        <el-input v-model="calForm.apiKey" type="password" show-password placeholder="留空保持不变" />
      </el-form-item>
      <el-form-item label="备注"><el-input v-model="calForm.description" /></el-form-item>
      <el-switch v-model="calForm.enabled" active-text="启用" inactive-text="禁用" />
    </el-form>
    <template #footer>
      <el-button @click="$emit('update:calDlgOpen', false)">取消</el-button>
      <el-button type="primary" @click="$emit('save-calendar')">保存</el-button>
    </template>
  </el-dialog>

  <!-- DIALOG: WEBHOOK CHANNEL -->
  <el-dialog
    :model-value="whDlgOpen"
    :title="whEditMode ? `编辑 Webhook 通道: ${whForm.id}` : '新增 Webhook 推送通道'"
    width="560px"
    @update:model-value="(v: boolean) => $emit('update:whDlgOpen', v)"
  >
    <el-form :model="whForm" label-position="top" size="small">
      <div class="form-row-2">
        <el-form-item label="通道 ID" required><el-input v-model="whForm.id" :disabled="whEditMode" placeholder="如 dingtalk-ops" /></el-form-item>
        <el-form-item label="显示名称" required><el-input v-model="whForm.name" /></el-form-item>
        <el-form-item label="推送平台">
          <el-select v-model="whForm.provider" style="width: 100%">
            <el-option label="通用 JSON (GENERIC)" value="GENERIC" />
            <el-option label="钉钉机器人 (DINGTALK)" value="DINGTALK" />
            <el-option label="飞书机器人 (FEISHU)" value="FEISHU" />
            <el-option label="企业微信 (WECOM)" value="WECOM" />
            <el-option label="Telegram 机器人 (TELEGRAM)" value="TELEGRAM" />
            <el-option label="SMTP 邮件推送 (SMTP)" value="SMTP" />
          </el-select>
        </el-form-item>
        <el-form-item label="URL 环境变量兜底名"><el-input v-model="whForm.urlEnv" placeholder="可选，如 ALERT_WEBHOOK_URL" /></el-form-item>
      </div>
      <el-form-item label="Webhook / SMTP URL"><el-input v-model="whForm.url" placeholder="钉钉/飞书/TG URL，或 smtps://smtp.qq.com:465?from=a@qq.com&to=b@qq.com" /></el-form-item>
      <el-form-item label="加签密钥 Secret / Telegram Chat ID / SMTP 授权码（可选，独立落盘 external-secrets.local.yaml）">
        <el-input v-model="whForm.secret" type="password" show-password placeholder="留空保持不变" />
      </el-form-item>
      <el-form-item label="订阅推送范围">
        <div style="display: flex; gap: 14px">
          <el-checkbox v-model="whForm.notifyAlerts">技术指标提醒</el-checkbox>
          <el-checkbox v-model="whForm.notifyBriefings">三盘 AI 前瞻</el-checkbox>
          <el-checkbox v-model="whForm.notifyFailover">数据源故障切换告警</el-checkbox>
        </div>
      </el-form-item>
      <el-form-item label="备注"><el-input v-model="whForm.description" /></el-form-item>
      <el-switch v-model="whForm.enabled" active-text="启用" inactive-text="禁用" />
    </el-form>
    <template #footer>
      <el-button @click="$emit('update:whDlgOpen', false)">取消</el-button>
      <el-button type="primary" @click="$emit('save-webhook')">保存</el-button>
    </template>
  </el-dialog>
</template>

<script setup lang="ts">
import type { CalendarFormState, MacroFormState, WebhookFormState } from './types';

defineProps<{
  macroDlgOpen: boolean;
  macroEditMode: boolean;
  macroForm: MacroFormState;
  calDlgOpen: boolean;
  calEditMode: boolean;
  calForm: CalendarFormState;
  whDlgOpen: boolean;
  whEditMode: boolean;
  whForm: WebhookFormState;
}>();

defineEmits<{
  'update:macroDlgOpen': [v: boolean];
  'update:calDlgOpen': [v: boolean];
  'update:whDlgOpen': [v: boolean];
  'save-macro': [];
  'save-calendar': [];
  'save-webhook': [];
}>();
</script>

<style scoped>
.form-row-2 { display: grid; grid-template-columns: 1fr 1fr; gap: 12px; }
</style>
