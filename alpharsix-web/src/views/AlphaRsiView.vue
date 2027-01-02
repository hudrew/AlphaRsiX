<template>
  <div class="alpha-rsi-page">
    <AdminPageHeader
      title="α-Rsi 策略自进化工作台"
      subtitle="策略多版本/多周期/选参研究 · AI 协作找规律 · 四层受控迭代 · 严禁自动改实盘与接触 HOLDOUT 盲测集"
      icon="MagicStick"
    >
      <template #tags>
        <template v-if="store.healthState === 'loading' || store.healthState === 'idle'">
          <el-tag size="small" type="info" effect="plain">状态探测中...</el-tag>
        </template>
        <template v-else-if="store.healthState === 'error'">
          <el-tag size="small" type="danger" effect="plain">
            健康探测失败（已自动进入只读安全模式）
          </el-tag>
        </template>
        <template v-else>
          <el-tag
            size="small"
            :type="store.health?.aiHarnessOnline ? 'success' : 'danger'"
            effect="plain"
          >
            AI Harness: {{ store.health?.aiHarnessOnline ? `在线 (${store.health.aiHarnessProvider})` : '离线（确定性降级）' }}
          </el-tag>
          <el-tag
            size="small"
            :type="store.health?.mt5WorkerOnline ? 'success' : 'info'"
            effect="plain"
          >
            MT5 Worker: {{ store.health?.mt5WorkerOnline ? '在线' : '未连接' }}
          </el-tag>
          <el-tag v-if="store.health" size="small" type="info" effect="plain">
            存储: {{ store.health.storageMode }} · 快照 {{ store.health.totalSnapshots }}
          </el-tag>
          <el-tag v-if="lastSyncLabel" size="small" type="info" effect="plain">
            同步: {{ lastSyncLabel }}
          </el-tag>
          <el-tag
            v-if="!store.isAdmin"
            size="small"
            type="warning"
            effect="plain"
          >
            只读模式 ({{ store.health?.currentRole || 'VIEWER' }})
          </el-tag>
        </template>
      </template>

      <template #actions>
        <el-button size="small" :loading="store.healthState === 'loading'" @click="store.refreshHealth(false)">刷新状态</el-button>
      </template>
    </AdminPageHeader>

    <el-alert
      v-if="store.healthError"
      :title="`健康状态获取失败：${store.healthError}`"
      type="error"
      show-icon
      :closable="false"
    />

    <AlphaRsiWorkflowGuide :active-tab="activeTab" @navigate="setTab" />

    <el-tabs v-model="activeTab" class="rsi-tabs">
      <el-tab-pane label="① 策略资产与选参" name="assets" lazy>
        <AlphaRsiStrategyAssetsPane
          @navigate="setTab"
          @launch-evolution="onLaunchEvolution"
        />
      </el-tab-pane>
      <el-tab-pane label="② 数据归因与找规律" name="attribution" lazy>
        <AlphaRsiAttributionPane
          @data-changed="store.refreshHealth(true)"
          @launch-evolution="onLaunchEvolution"
        />
      </el-tab-pane>
      <el-tab-pane label="③ 自进化实验场" name="arena" lazy>
        <AlphaRsiArenaPane
          :seed-draft="store.pendingSeedDraft"
          @seed-consumed="store.clearPendingSeedDraft()"
        />
      </el-tab-pane>
      <el-tab-pane label="④ 盲测晋升与导出" name="registry" lazy>
        <AlphaRsiRegistryPane @launch-evolution="onLaunchEvolution" />
      </el-tab-pane>
      <el-tab-pane label="⑤ 门禁与模型配置" name="config" lazy>
        <AlphaRsiConfigPane />
      </el-tab-pane>
    </el-tabs>
  </div>
</template>

<script setup lang="ts">
defineOptions({ name: 'AlphaRsiView' });
import { computed, onMounted } from 'vue';
import AdminPageHeader from '@/components/AdminPageHeader.vue';
import AlphaRsiWorkflowGuide, { type AlphaRsiTabKey } from '@/components/alpha-rsi/AlphaRsiWorkflowGuide.vue';
import AlphaRsiStrategyAssetsPane from '@/components/alpha-rsi/AlphaRsiStrategyAssetsPane.vue';
import AlphaRsiAttributionPane from '@/components/alpha-rsi/AlphaRsiAttributionPane.vue';
import AlphaRsiArenaPane from '@/components/alpha-rsi/AlphaRsiArenaPane.vue';
import AlphaRsiRegistryPane from '@/components/alpha-rsi/AlphaRsiRegistryPane.vue';
import AlphaRsiConfigPane from '@/components/alpha-rsi/AlphaRsiConfigPane.vue';
import { useUrlTab } from '@/composables/useUrlTab';
import { useAlphaRsiStore } from '@/stores/alphaRsiStore';
import type { SeedCampaignDraft } from '@/types/alphaRsi';

const VALID_TABS: readonly AlphaRsiTabKey[] = ['assets', 'attribution', 'arena', 'registry', 'config'];
const store = useAlphaRsiStore();
const { activeTab, setTab } = useUrlTab(VALID_TABS, 'assets');
const lastSyncLabel = computed(() =>
  store.lastHealthAtUtcMs ? new Date(store.lastHealthAtUtcMs).toISOString().slice(11, 19) + ' UTC' : ''
);

function onLaunchEvolution(draft: SeedCampaignDraft): void {
  store.setPendingSeedDraft(draft);
  setTab('arena');
}

onMounted(() => {
  void store.refreshHealth();
});
</script>

<style scoped>
.alpha-rsi-page {
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.rsi-tabs :deep(.el-tabs__header) {
  margin-bottom: 12px;
}
</style>
