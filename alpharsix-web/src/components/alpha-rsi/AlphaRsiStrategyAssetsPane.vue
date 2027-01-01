<template>
  <div class="assets-pane">
    <el-alert
      title="第 1 步：登记 EA 策略资产、管理不可变多版本并智能识别可调参数"
      description="支持同时导入 .mq5/.mqh 源码与 MT5 .set 参数文件：自动识别参数分组、注释与类型，过滤 MagicNumber 等系统标识，为后续多周期、多参数子集自进化建好标准参数目录。"
      type="info"
      show-icon
      :closable="false"
    />

    <el-card shadow="never">
      <template #header>
        <div class="card-hdr">
          <span>受管 EA 策略与参数目录（Core 只读哈希锁定 · 多版本隔离）</span>
          <div class="hdr-actions">
            <el-button size="small" :loading="loading" @click="loadProfiles">刷新</el-button>
            <el-button size="small" type="primary" :disabled="!isAdmin" @click="openCreateProfile">
              + 登记 EA 策略基线
            </el-button>
          </div>
        </div>
      </template>

      <el-table
        :data="profiles"
        size="small"
        stripe
        empty-text="尚未登记受管 EA，请点击右上角「+ 登记 EA 策略基线」导入 .mq5/.set 开始研究"
      >
        <el-table-column prop="eaName" label="EA 策略名称" min-width="150" />
        <el-table-column prop="symbol" label="品种" width="85" />
        <el-table-column label="研究周期" min-width="140">
          <template #default="{ row }">
            <div class="tf-tags">
              <el-tag
                v-for="tf in resolveProfileTimeframes(row)"
                :key="tf"
                size="small"
                :type="tf === (row.defaultTimeframe || 'M15') ? 'primary' : 'info'"
                effect="plain"
              >
                {{ tf }}
              </el-tag>
            </div>
          </template>
        </el-table-column>
        <el-table-column label="已识别可调参数" width="120">
          <template #default="{ row }">
            <el-tag size="small" :type="countBounds(row) > 0 ? 'success' : 'warning'" effect="plain">
              {{ countBounds(row) }} 项可调
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="当前激活版本" width="130">
          <template #default="{ row }">
            <el-tag v-if="row.activeVersionId" size="small" type="info" effect="plain" class="mono">
              {{ row.activeVersionId.slice(0, 12) }}
            </el-tag>
            <span v-else class="floor-hint">待固化</span>
          </template>
        </el-table-column>
        <el-table-column label="Core 锁定哈希" width="125">
          <template #default="{ row }">
            <span class="mono">{{ (row.coreManifestSha256 || '').slice(0, 12) || '--' }}...</span>
          </template>
        </el-table-column>
        <el-table-column prop="status" label="状态" width="85">
          <template #default="{ row }">
            <el-tag size="small" :type="row.status === 'ACTIVE' ? 'success' : 'info'" effect="plain">
              {{ row.status }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="研究与管理" width="260" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" size="small" @click="openVersionHistory(row)">
              多版本
            </el-button>
            <el-button link type="primary" size="small" :disabled="!isAdmin" @click="openEditProfile(row)">
              参数识别/编辑
            </el-button>
            <el-button
              link
              type="success"
              size="small"
              :disabled="!isAdmin || row.status !== 'ACTIVE'"
              @click="launchEvolutionFromProfile(row)"
            >
              选参进化
            </el-button>
          </template>
        </el-table-column>
      </el-table>
    </el-card>

    <!-- Quick Parameter Inspection Card for Selected / Active Profile -->
    <el-card v-if="profiles.length > 0" shadow="never">
      <template #header>
        <div class="card-hdr">
          <div class="hdr-left">
            <span>策略可调参数快览与选参预演</span>
            <el-select v-model="previewProfileId" size="small" style="width: 220px">
              <el-option
                v-for="p in profiles"
                :key="p.profileId"
                :label="`${p.eaName} (${p.symbol})`"
                :value="p.profileId"
              />
            </el-select>
          </div>
          <div class="hdr-actions">
            <el-button size="small" @click="$emit('navigate', 'attribution')">
              第 2 步：去归因找规律
            </el-button>
            <el-button
              size="small"
              type="primary"
              :disabled="!isAdmin || !previewProfile || previewSelectedKeys.length === 0"
              @click="launchEvolutionWithPreviewSelection"
            >
              用所选 {{ previewSelectedKeys.length }} 个参数发起进化
            </el-button>
          </div>
        </div>
      </template>

      <div v-if="previewParamRows.length === 0" class="empty-tip">
        该策略尚未解析任何 L1 可调参数。请点击上方列表的「参数识别/编辑」，上传或粘贴 <code>.mq5</code> 源码与 <code>.set</code> 参数文件自动识别。
      </div>
      <template v-else>
        <div class="preview-toolbar">
          <el-tag
            size="small"
            :type="previewSpace.riskLevel === 'ok' ? 'success' : previewSpace.riskLevel === 'warn' ? 'warning' : 'danger'"
            effect="plain"
          >
            {{ previewSpace.message }}
          </el-tag>
          <div class="preview-quick-btns">
            <el-button size="small" link type="primary" @click="selectRecommendedPreview">仅选推荐核心参数(≤5)</el-button>
            <el-button size="small" link type="info" @click="clearPreviewSelection">清空勾选</el-button>
          </div>
        </div>

        <el-table :data="previewParamRows" size="small" border max-height="260">
          <el-table-column label="研究" width="58" align="center">
            <template #default="{ row }">
              <el-checkbox v-model="row.enabled" />
            </template>
          </el-table-column>
          <el-table-column prop="key" label="EA 参数名" min-width="160">
            <template #default="{ row }">
              <span class="mono">{{ row.key }}</span>
            </template>
          </el-table-column>
          <el-table-column label="语义分类" width="98">
            <template #default="{ row }">
              <el-tag size="small" :type="categoryTone(row.category)" effect="plain">
                {{ row.categoryLabel || '通用参数' }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column label="基线值" width="84">
            <template #default="{ row }">
              <span class="mono">{{ row.baseValue || '-' }}</span>
            </template>
          </el-table-column>
          <el-table-column label="默认搜索范围 (Min ~ Max / Step)" min-width="190">
            <template #default="{ row }">
              <span class="mono">{{ row.min }} ~ {{ row.max }} (步长 {{ row.step }})</span>
            </template>
          </el-table-column>
          <el-table-column label="参数说明" min-width="170" show-overflow-tooltip>
            <template #default="{ row }">
              <span class="floor-hint">{{ row.description || (row.recommended === false ? '系统标识项，通常不建议寻优' : '—') }}</span>
            </template>
          </el-table-column>
        </el-table>
      </template>
    </el-card>

    <AlphaRsiProfileEditorDialog
      v-model:visible="profileDialogVisible"
      :editing-profile="editingProfile"
      :max-dims="maxDims"
      @saved="onProfileSaved"
    />

    <AlphaRsiVersionHistoryDrawer
      v-model:visible="versionDrawerVisible"
      :loading="loadingVersionList"
      :is-admin="isAdmin"
      :profile="versionDrawerProfile"
      :versions="versionList"
      @launch-version="launchEvolutionFromVersion"
    />
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue';
import { ElMessage } from 'element-plus';
import { fetchEaProfiles, fetchStrategyVersions } from '@/api/alphaRsi';
import { useAlphaRsiStore } from '@/stores/alphaRsiStore';
import type { EaProfileRecord, SeedCampaignDraft, StrategyVersionRecord } from '@/types/alphaRsi';
import {
  PARAM_CATEGORY_META,
  estimateSearchSpace,
  parseSetToParamBoundRows,
  type ParamBoundRow,
  type ParamCategory
} from '@/utils/alphaRsiSetParser';
import type { AlphaRsiTabKey } from '@/components/alpha-rsi/AlphaRsiWorkflowGuide.vue';
import AlphaRsiProfileEditorDialog from '@/components/alpha-rsi/AlphaRsiProfileEditorDialog.vue';
import AlphaRsiVersionHistoryDrawer from '@/components/alpha-rsi/AlphaRsiVersionHistoryDrawer.vue';

const emit = defineEmits<{
  (e: 'navigate', tab: AlphaRsiTabKey): void;
  (e: 'launch-evolution', draft: SeedCampaignDraft): void;
}>();

const store = useAlphaRsiStore();
const isAdmin = computed(() => store.isAdmin);
const loading = ref(false);
const profiles = ref<EaProfileRecord[]>([]);
const previewProfileId = ref('');
const previewParamRows = ref<ParamBoundRow[]>([]);

const profileDialogVisible = ref(false);
const editingProfile = ref<EaProfileRecord | null>(null);

const versionDrawerVisible = ref(false);
const loadingVersionList = ref(false);
const versionDrawerProfile = ref<EaProfileRecord | null>(null);
const versionList = ref<StrategyVersionRecord[]>([]);

const maxDims = computed(() => store.harnessConfig?.maxMutatedParams ?? 5);
const previewSpace = computed(() => estimateSearchSpace(previewParamRows.value, maxDims.value));
const previewProfile = computed(() => profiles.value.find((p) => p.profileId === previewProfileId.value) ?? null);
const previewSelectedKeys = computed(() =>
  previewParamRows.value.filter((r) => r.enabled).map((r) => r.key)
);

watch(previewProfile, (prof) => {
  if (!prof) {
    previewParamRows.value = [];
    return;
  }
  const rows = parseSetToParamBoundRows(prof.baseSetContent || '', prof.paramBounds);
  let selected = 0;
  previewParamRows.value = rows.map((r) => {
    const canPick = r.enabled && r.recommended !== false && selected < maxDims.value;
    if (canPick) selected++;
    return { ...r, enabled: canPick };
  });
});

function resolveProfileTimeframes(row: EaProfileRecord): string[] {
  return row.supportedTimeframes?.length ? row.supportedTimeframes : [row.defaultTimeframe || 'M15'];
}

function countBounds(row: EaProfileRecord): number {
  return row.paramBounds ? Object.keys(row.paramBounds).length : 0;
}

function categoryTone(cat?: ParamCategory): 'primary' | 'success' | 'warning' | 'danger' | 'info' {
  if (!cat || !(cat in PARAM_CATEGORY_META)) return 'info';
  return PARAM_CATEGORY_META[cat].tone;
}

async function loadProfiles(): Promise<void> {
  loading.value = true;
  try {
    const list = await fetchEaProfiles();
    profiles.value = list;
    store.profiles = list;
    if (!previewProfileId.value && list.length > 0) {
      previewProfileId.value = list[0].profileId;
    }
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '加载 EA 策略档案失败');
  } finally {
    loading.value = false;
  }
}

async function onProfileSaved(): Promise<void> {
  await Promise.all([loadProfiles(), store.refreshHealth()]);
}

function selectRecommendedPreview(): void {
  let count = 0;
  for (const row of previewParamRows.value) {
    if (row.recommended !== false && count < maxDims.value) {
      row.enabled = true;
      count++;
    } else {
      row.enabled = false;
    }
  }
}

function clearPreviewSelection(): void {
  for (const row of previewParamRows.value) {
    row.enabled = false;
  }
}

function launchEvolutionFromProfile(row: EaProfileRecord): void {
  const keys = Object.keys(row.paramBounds || {}).slice(0, maxDims.value);
  emit('launch-evolution', {
    diagnosisId: '',
    campaignName: `${row.eaName} · ${row.defaultTimeframe || 'M15'} 选参寻优`,
    evolutionLevel: 'L1_SET',
    symbol: row.symbol,
    profileId: row.profileId,
    strategyVersionId: row.activeVersionId || undefined,
    timeframe: row.defaultTimeframe || 'M15',
    targetParamKeys: keys
  });
}

function launchEvolutionWithPreviewSelection(): void {
  const prof = previewProfile.value;
  if (!prof) return;
  emit('launch-evolution', {
    diagnosisId: '',
    campaignName: `${prof.eaName} · ${previewSelectedKeys.value.length}参数专项寻优`,
    evolutionLevel: 'L1_SET',
    symbol: prof.symbol,
    profileId: prof.profileId,
    strategyVersionId: prof.activeVersionId || undefined,
    timeframe: prof.defaultTimeframe || 'M15',
    targetParamKeys: [...previewSelectedKeys.value]
  });
}

function launchEvolutionFromVersion(ver: StrategyVersionRecord): void {
  versionDrawerVisible.value = false;
  emit('launch-evolution', {
    diagnosisId: '',
    campaignName: `${ver.eaName} v${ver.versionNo} · ${ver.defaultTimeframe || 'M15'} 自进化`,
    evolutionLevel: 'L1_SET',
    symbol: ver.symbol,
    profileId: ver.profileId,
    strategyVersionId: ver.versionId,
    timeframe: ver.defaultTimeframe || 'M15',
    targetParamKeys: Object.keys(ver.paramBounds || {}).slice(0, maxDims.value)
  });
}

function openCreateProfile(): void {
  editingProfile.value = null;
  profileDialogVisible.value = true;
}

function openEditProfile(row: EaProfileRecord): void {
  editingProfile.value = row;
  profileDialogVisible.value = true;
}

async function openVersionHistory(row: EaProfileRecord): Promise<void> {
  versionDrawerProfile.value = row;
  versionDrawerVisible.value = true;
  loadingVersionList.value = true;
  try {
    versionList.value = await fetchStrategyVersions(row.profileId);
  } catch (err: unknown) {
    versionList.value = [];
    ElMessage.error(err instanceof Error ? err.message : '加载策略版本历史失败');
  } finally {
    loadingVersionList.value = false;
  }
}

onMounted(() => {
  void loadProfiles();
});
</script>

<style scoped>
.assets-pane {
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.hdr-left,
.hdr-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.tf-tags {
  display: flex;
  flex-wrap: wrap;
  gap: 4px;
}
.preview-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px;
  margin-bottom: 10px;
}
.preview-quick-btns {
  display: flex;
  align-items: center;
  gap: 8px;
}
.empty-tip {
  font-size: 12px;
  color: var(--el-text-color-secondary);
  line-height: 1.6;
}
.floor-hint {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}
.mono {
  font-variant-numeric: tabular-nums;
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
}
</style>
