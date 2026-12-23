<template>
  <div class="alpha-rsi-page">
    <AdminPageHeader
      title="α-Rsi 策略自进化工作台"
      subtitle="双模特征快照归因 · 四层 AI Harness 受控迭代 · 严禁自动改实盘与接触 HOLDOUT 盲测集"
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

    <el-tabs v-model="activeTab" class="rsi-tabs" @tab-change="onTabChange">
      <el-tab-pane label="归因实验室" name="attribution" lazy>
        <AlphaRsiAttributionPane
          @data-changed="store.refreshHealth(true)"
          @launch-evolution="onLaunchEvolution"
        />
      </el-tab-pane>
      <el-tab-pane label="进化竞技场" name="arena" lazy>
        <AlphaRsiArenaPane :seed-draft="pendingSeedDraft" @seed-consumed="pendingSeedDraft = null" />
      </el-tab-pane>
      <el-tab-pane label="策略基因库" name="registry" lazy>
        <AlphaRsiRegistryPane @launch-evolution="onLaunchEvolution" />
      </el-tab-pane>
      <el-tab-pane label="Harness 配置" name="config" lazy>
        <AlphaRsiConfigPane />
      </el-tab-pane>
    </el-tabs>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import AdminPageHeader from '@/components/AdminPageHeader.vue';
import AlphaRsiAttributionPane from '@/components/alpha-rsi/AlphaRsiAttributionPane.vue';
import AlphaRsiArenaPane from '@/components/alpha-rsi/AlphaRsiArenaPane.vue';
import AlphaRsiRegistryPane from '@/components/alpha-rsi/AlphaRsiRegistryPane.vue';
import AlphaRsiConfigPane from '@/components/alpha-rsi/AlphaRsiConfigPane.vue';
import { useAlphaRsiStore } from '@/stores/alphaRsiStore';
import type { SeedCampaignDraft } from '@/types/alphaRsi';

const VALID_TABS = new Set(['attribution', 'arena', 'registry', 'config']);
const route = useRoute();
const router = useRouter();
const store = useAlphaRsiStore();
const pendingSeedDraft = ref<SeedCampaignDraft | null>(null);
const lastSyncLabel = computed(() =>
  store.lastHealthAtUtcMs ? new Date(store.lastHealthAtUtcMs).toISOString().slice(11, 19) + ' UTC' : ''
);

function onLaunchEvolution(draft: SeedCampaignDraft): void {
  pendingSeedDraft.value = draft;
  activeTab.value = 'arena';
  onTabChange('arena');
}

function resolveTab(raw: unknown): string {
  const s = typeof raw === 'string' ? raw : 'attribution';
  return VALID_TABS.has(s) ? s : 'attribution';
}

const activeTab = ref(resolveTab(route.query.tab));

watch(
  () => route.query.tab,
  (val) => {
    activeTab.value = resolveTab(val);
  }
);

function onTabChange(name: string | number): void {
  const tab = String(name);
  if (route.query.tab !== tab) {
    void router.replace({ path: '/alpha-rsi', query: { ...route.query, tab } });
  }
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
