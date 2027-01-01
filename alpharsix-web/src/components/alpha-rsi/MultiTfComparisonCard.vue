<template>
  <el-card v-if="rows.length >= 2" shadow="never">
    <template #header>
      <div class="card-hdr">
        <span>同版本多周期横向对比（TRAIN/VALID 离线研究，点击切换对应周期战役）</span>
        <div class="hdr-meta">
          <el-tag size="small" type="info" effect="plain" class="mono">
            版本 {{ versionShort }}
          </el-tag>
          <el-tag size="small" effect="plain">
            {{ rows.length }} 个周期
          </el-tag>
        </div>
      </div>
    </template>

    <el-table
      :data="rows"
      size="small"
      :row-class-name="rowClassName"
      @row-click="handleRowClick"
    >
      <el-table-column label="周期" width="90">
        <template #default="{ row }">
          <el-tag size="small" :type="row.isSelected ? 'primary' : 'info'" effect="plain">
            {{ row.timeframe }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="campaignName" label="战役名称" min-width="160" show-overflow-tooltip />
      <el-table-column label="进度" width="90">
        <template #default="{ row }">{{ row.currentGeneration }} / {{ row.maxGenerations }}</template>
      </el-table-column>
      <el-table-column prop="totalTrialsN" label="累计试错 N" width="96" />
      <el-table-column label="研究参数" width="90">
        <template #default="{ row }">
          {{ row.targetParamCount > 0 ? `${row.targetParamCount} 个` : '全量边界' }}
        </template>
      </el-table-column>
      <el-table-column label="最佳 Fitness" width="145">
        <template #default="{ row }">
          <span class="mono">
            {{ row.bestFitnessScore != null ? row.bestFitnessScore.toFixed(4) : '-' }}
          </span>
          <el-tag
            v-if="row.isTopFitnessInGroup"
            size="small"
            type="success"
            effect="plain"
            style="margin-left: 6px"
          >
            组内最高
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column label="状态" width="118">
        <template #default="{ row }">
          <el-tag
            size="small"
            :type="
              row.status === 'RUNNING'
                ? 'success'
                : row.status === 'FAILED' || row.status === 'BUDGET_EXCEEDED'
                  ? 'danger'
                  : row.status === 'STOPPED' || row.status === 'EARLY_STOPPED'
                    ? 'warning'
                    : 'info'
            "
          >
            {{ row.status }}
          </el-tag>
        </template>
      </el-table-column>
    </el-table>
    <div class="compare-note">
      注：仅对比同一冻结策略版本在同一品种/层级下的离线 TRAIN/VALID 指标，不代表 HOLDOUT 盲测或实盘收益承诺。
    </div>
  </el-card>
</template>

<script setup lang="ts">
import { computed } from 'vue';
import type { CampaignRecord } from '@/types/alphaRsi';
import { buildMultiTfComparisonRows, type MultiTfComparisonRow } from './multiTfCompare';

const props = defineProps<{
  campaigns: CampaignRecord[];
  selectedCampaign: CampaignRecord | null;
}>();

const emit = defineEmits<{
  (e: 'select', campaignId: string): void;
}>();

const rows = computed(() => buildMultiTfComparisonRows(props.campaigns, props.selectedCampaign));

const versionShort = computed(() => {
  const id = props.selectedCampaign?.strategyVersionId ?? '';
  return id ? id.slice(0, 12) : '-';
});

function rowClassName({ row }: { row: MultiTfComparisonRow }): string {
  return row.isSelected ? 'selected-tf-row' : 'clickable-tf-row';
}

function handleRowClick(row: MultiTfComparisonRow): void {
  if (!row.isSelected) {
    emit('select', row.campaignId);
  }
}
</script>

<style scoped>
.card-hdr {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px;
}
.hdr-meta {
  display: flex;
  align-items: center;
  gap: 6px;
}
.compare-note {
  margin-top: 8px;
  font-size: 12px;
  color: var(--el-text-color-secondary);
}
:deep(.clickable-tf-row) {
  cursor: pointer;
}
:deep(.selected-tf-row) {
  font-weight: 600;
}
</style>
