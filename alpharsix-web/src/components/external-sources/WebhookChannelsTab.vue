<template>
  <div class="tab-body">
    <el-alert
      v-if="notificationPersistence?.healthStatus === 'DEGRADED' && notificationPersistence?.warnings?.length"
      type="error"
      show-icon
      :closable="false"
      style="margin-bottom: 10px"
      :title="`通知配置持久化降级警告：${notificationPersistence.warnings.join('；')}`"
    />
    <div class="toolbar-row">
      <div class="toolbar-left">
        <el-switch
          :model-value="notifyOnDataSourceFailover"
          size="small"
          active-text="数据源自动故障切换时推送 Webhook 告警"
          inactive-text="关闭数据源切换告警推送"
          @change="(v: string | number | boolean) => $emit('toggle-failover', Boolean(v))"
        />
        <el-tag
          v-if="notificationPersistence"
          size="small"
          :type="notificationPersistence.durableDatabase ? 'success' : 'info'"
          effect="plain"
        >
          {{ notificationPersistence.durableDatabase ? 'PostgreSQL 加密持久化' : '本地 YAML 持久化' }}
        </el-tag>
      </div>
      <div class="toolbar-right">
        <el-button size="small" type="primary" @click="$emit('open-dialog', null)">+ 新增 Webhook 通道</el-button>
      </div>
    </div>

    <el-table :data="channels" stripe size="small" row-key="id">
      <el-table-column label="通道名称 / ID" min-width="200">
        <template #default="{ row }">
          <div><b>{{ row.name }}</b></div>
          <div class="sub-mono mono">{{ row.id }}</div>
          <div v-if="row.description" class="sub-desc">{{ row.description }}</div>
        </template>
      </el-table-column>
      <el-table-column label="平台" width="105">
        <template #default="{ row }"><el-tag size="small" effect="plain">{{ row.provider }}</el-tag></template>
      </el-table-column>
      <el-table-column label="Webhook 地址 / 签名" min-width="220">
        <template #default="{ row }">
          <div class="mono" style="font-size: 11px; color: var(--text-secondary); word-break: break-all">
            {{ row.url || (row.urlEnv ? `环境变量: ${row.urlEnv}` : '(未配置 URL)') }}
          </div>
          <div class="sub-desc">
            <el-tag v-if="row.secretConfigured" size="small" type="success" effect="plain">加签 Secret: {{ row.maskedSecret }}</el-tag>
            <span v-else>未配置加签 Secret</span>
          </div>
        </template>
      </el-table-column>
      <el-table-column label="订阅事件" width="210">
        <template #default="{ row }">
          <div style="display: flex; gap: 4px; flex-wrap: wrap">
            <el-tag v-if="row.notifyAlerts" size="small" type="primary" effect="dark">指标提醒</el-tag>
            <el-tag v-if="row.notifyBriefings" size="small" type="success" effect="dark">三盘前瞻</el-tag>
            <el-tag v-if="row.notifyFailover" size="small" type="warning" effect="dark">切源故障</el-tag>
          </div>
        </template>
      </el-table-column>
      <el-table-column label="状态" width="140">
        <template #default="{ row }">
          <el-tag size="small" effect="dark" :type="healthTagType(row.health?.status)">
            {{ healthLabel(row.health?.status) }}
          </el-tag>
          <div v-if="row.health?.message" class="sub-desc ellipsis">{{ row.health.message }}</div>
        </template>
      </el-table-column>
      <el-table-column label="启用" width="68" align="center">
        <template #default="{ row }">
          <el-switch :model-value="row.enabled" size="small" @change="(v: string | number | boolean) => $emit('toggle-enabled', row, Boolean(v))" />
        </template>
      </el-table-column>
      <el-table-column label="操作" width="210" fixed="right">
        <template #default="{ row }">
          <div style="display: flex; gap: 6px">
            <el-button size="small" type="success" plain :loading="probingKey === `wh:${row.id}`" @click="$emit('test-channel', row.id)">测试推送</el-button>
            <el-button size="small" @click="$emit('open-dialog', row)">编辑</el-button>
            <el-button size="small" type="danger" plain @click="$emit('delete-channel', row)">删除</el-button>
          </div>
        </template>
      </el-table-column>
    </el-table>
  </div>
</template>

<script setup lang="ts">
import type { NotificationPersistenceInfo } from '@/types/alpharsix';
import { healthLabel, healthTagType } from '@/utils/healthStatus';
import type { WebhookChannelItem } from './types';

defineProps<{
  channels: WebhookChannelItem[];
  notifyOnDataSourceFailover: boolean;
  notificationPersistence?: NotificationPersistenceInfo | null;
  probingKey: string;
}>();

defineEmits<{
  'toggle-failover': [enabled: boolean];
  'open-dialog': [row: WebhookChannelItem | null];
  'toggle-enabled': [row: WebhookChannelItem, enabled: boolean];
  'test-channel': [id: string];
  'delete-channel': [row: WebhookChannelItem];
}>();
</script>

<style scoped>
.tab-body { display: flex; flex-direction: column; gap: 12px; }
.toolbar-row {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  padding: 9px 12px;
  background: var(--bg-subtle);
  border: 1px solid var(--border-hairline);
  border-radius: 10px;
}
.toolbar-left, .toolbar-right { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.sub-mono { font-size: 11px; color: var(--text-tertiary); }
.sub-desc { font-size: 11px; color: var(--text-secondary); margin-top: 2px; }
.ellipsis { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; max-width: 170px; }
</style>
