<template>
  <el-drawer
    :model-value="visible"
    :title="`不可变策略版本历史 · ${profile?.eaName || ''}`"
    size="min(820px, 95vw)"
    @update:model-value="emit('update:visible', $event)"
  >
    <el-alert
      title="每个版本永久只读冻结源码清单与基础 .set；你可以随时针对任意历史版本发起不同周期、不同参数子集的对照进化，新版本不会污染旧版成绩，也不重置策略族累计试错 N。"
      type="info"
      show-icon
      :closable="false"
      style="margin-bottom: 12px"
    />
    <el-table
      v-loading="loading"
      :data="versions"
      size="small"
      stripe
      empty-text="暂无版本记录"
    >
      <el-table-column label="版本" width="72">
        <template #default="{ row }">
          <el-tag
            size="small"
            :type="row.versionId === profile?.activeVersionId ? 'success' : 'info'"
            effect="plain"
          >
            v{{ row.versionNo }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="versionId" label="Version ID" width="145" />
      <el-table-column label="可调参数" width="90">
        <template #default="{ row }">
          <el-tag size="small" type="primary" effect="plain">
            {{ Object.keys(row.paramBounds || {}).length }} 项
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column label="Manifest SHA" width="120">
        <template #default="{ row }">
          <span class="mono">{{ (row.manifestSha256 || '').slice(0, 12) }}...</span>
        </template>
      </el-table-column>
      <el-table-column prop="changeReason" label="变更说明" min-width="150" show-overflow-tooltip />
      <el-table-column label="操作" width="130" fixed="right">
        <template #default="{ row }">
          <el-button
            link
            type="success"
            size="small"
            :disabled="!isAdmin"
            @click="emit('launch-version', row)"
          >
            以此版本进化
          </el-button>
        </template>
      </el-table-column>
    </el-table>
  </el-drawer>
</template>

<script setup lang="ts">
import type { EaProfileRecord, StrategyVersionRecord } from '@/types/alphaRsi';

defineProps<{
  visible: boolean;
  loading: boolean;
  isAdmin: boolean;
  profile: EaProfileRecord | null;
  versions: StrategyVersionRecord[];
}>();

const emit = defineEmits<{
  (e: 'update:visible', val: boolean): void;
  (e: 'launch-version', ver: StrategyVersionRecord): void;
}>();
</script>

<style scoped>
.mono {
  font-variant-numeric: tabular-nums;
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
}
</style>
