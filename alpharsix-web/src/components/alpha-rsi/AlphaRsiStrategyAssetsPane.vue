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

    <!-- Create / Edit EA Profile & Dual-Source Parameter Discovery Dialog -->
    <el-dialog
      v-model="profileDialogVisible"
      :title="profileForm.profileId ? '编辑受管 EA 档案与双源参数识别' : '登记受管 EA 基线（多周期 + 智能参数识别）'"
      width="min(860px, calc(100vw - 24px))"
    >
      <el-form label-width="120px" size="small">
        <div class="dlg-two-col">
          <el-form-item label="EA 名称">
            <el-input v-model="profileForm.eaName" placeholder="例如 GoldBreakoutEA" />
          </el-form-item>
          <el-form-item label="交易品种">
            <el-input v-model="profileForm.symbol" placeholder="XAUUSD" />
          </el-form-item>
          <el-form-item label="Magic 槽位">
            <el-input-number v-model="profileForm.magicNumber" :min="0" :controls="false" style="width: 100%" />
          </el-form-item>
          <el-form-item label="档案状态">
            <el-select v-model="profileForm.status" style="width: 100%">
              <el-option label="ACTIVE（可发起进化战役）" value="ACTIVE" />
              <el-option label="ARCHIVED（已归档）" value="ARCHIVED" />
            </el-select>
          </el-form-item>
        </div>

        <el-form-item label="研究周期集合">
          <div class="tf-picker-wrap">
            <el-checkbox-group v-model="profileForm.supportedTimeframes">
              <el-checkbox v-for="tf in ALL_TIMEFRAMES" :key="tf" :value="tf">{{ tf }}</el-checkbox>
            </el-checkbox-group>
            <div class="tf-default-row">
              <span class="floor-hint">默认主周期：</span>
              <el-select v-model="profileForm.defaultTimeframe" size="small" style="width: 100px">
                <el-option v-for="tf in activeSupportedTimeframes" :key="tf" :label="tf" :value="tf" />
              </el-select>
              <span class="floor-hint">同一策略可在发起战役时按所选周期开展多周期对照研究</span>
            </div>
          </div>
        </el-form-item>

        <el-form-item label=".mq5 相对路径">
          <el-input v-model="profileForm.baseMq5Path" placeholder="例如 Core/AlphaRsiMain.mq5（禁止绝对路径或 ..）" />
        </el-form-item>

        <el-form-item label="Core SHA-256 (跨主机)">
          <el-input
            v-model="profileForm.coreManifestSha256"
            placeholder="64 位 SHA-256（跨主机部署请在 MT5 主机执行 alpha_rsi_harness.py --print-core-sha 获取）"
          />
        </el-form-item>

        <el-form-item label="Slots 可进化白名单">
          <el-checkbox-group v-model="profileForm.evolvableSlots">
            <el-checkbox v-for="slot in DEFAULT_SLOTS" :key="slot" :value="slot">{{ slot }}</el-checkbox>
          </el-checkbox-group>
        </el-form-item>

        <!-- Dual-source EA parameter discovery: .mq5 + .set -->
        <el-form-item label="EA 源码参数识别">
          <div class="set-box">
            <div class="set-actions">
              <input type="file" accept=".mq5,.mqh,.txt" @change="onMq5FileSelected" />
              <span class="floor-hint">可选：上传/粘贴 .mq5/.mqh 源码，自动提取 input 分组、注释、类型与默认值（不上传到云端）</span>
            </div>
            <el-input
              v-model="mq5SourceSnippet"
              type="textarea"
              :rows="3"
              placeholder="可选粘贴 input 声明段落，例如：input int InpRsiPeriod = 14; // RSI 计算周期"
            />
          </div>
        </el-form-item>

        <el-form-item label="基线 .set 内容">
          <div class="set-box">
            <div class="set-actions">
              <input type="file" accept=".set,.txt" @change="onSetFileSelected" />
              <span class="floor-hint">支持自动识别 MT5 UTF-16 LE BOM .set 文件上传或下方粘贴</span>
            </div>
            <el-input
              v-model="profileForm.baseSetContent"
              type="textarea"
              :rows="4"
              placeholder="粘贴 MT5 .set 参数文本（支持 Key=Value 或 Key=Value||Start||Step||Stop||Y）"
            />
            <div class="set-actions">
              <el-button size="small" type="primary" plain @click="onDiscoverParameters">
                智能识别 EA 可调参数（融合 .mq5 + .set）
              </el-button>
              <el-button size="small" @click="onAddManualBound">+ 手动添加参数行</el-button>
              <el-button size="small" link type="primary" @click="checkRecommendedOnly">仅勾推荐研究参数</el-button>
              <span class="floor-hint">已启用 {{ enabledBoundCount }} / {{ boundRows.length }} 项</span>
            </div>
          </div>
        </el-form-item>

        <el-alert
          v-if="discoveredNonNumeric.length > 0"
          :title="`源码中还识别到 ${discoveredNonNumeric.length} 项非数值参数（bool/enum/string）：${discoveredNonNumeric.map((i) => i.key).slice(0, 6).join(', ')}，当前已自动排除出 L1 数值寻优。`"
          type="info"
          show-icon
          :closable="false"
          style="margin-bottom: 10px"
        />

        <el-form-item label="L1 参数边界矩阵">
          <div class="matrix-wrap">
            <div v-if="boundRows.length > 0" class="space-bar">
              <el-tag
                size="small"
                :type="dialogSpace.riskLevel === 'ok' ? 'success' : dialogSpace.riskLevel === 'warn' ? 'warning' : 'danger'"
                effect="plain"
              >
                {{ dialogSpace.message }}
              </el-tag>
            </div>
            <el-table
              :data="boundRows"
              size="small"
              max-height="260"
              border
              empty-text="上传/粘贴 .mq5 或 .set 后点击「智能识别 EA 可调参数」"
            >
              <el-table-column label="启用" width="54" align="center">
                <template #default="{ row }">
                  <el-checkbox v-model="row.enabled" />
                </template>
              </el-table-column>
              <el-table-column label="参数名" min-width="145">
                <template #default="{ row }">
                  <el-input v-model="row.key" size="small" placeholder="InpParamName" />
                </template>
              </el-table-column>
              <el-table-column label="分类" width="88">
                <template #default="{ row }">
                  <el-tag size="small" :type="categoryTone(row.category)" effect="plain">
                    {{ row.categoryLabel || '通用' }}
                  </el-tag>
                </template>
              </el-table-column>
              <el-table-column label="基线值" width="70">
                <template #default="{ row }">
                  <span class="mono">{{ row.baseValue || '-' }}</span>
                </template>
              </el-table-column>
              <el-table-column label="Min" width="88">
                <template #default="{ row }">
                  <el-input-number v-model="row.min" size="small" :controls="false" style="width: 100%" />
                </template>
              </el-table-column>
              <el-table-column label="Max" width="88">
                <template #default="{ row }">
                  <el-input-number v-model="row.max" size="small" :controls="false" style="width: 100%" />
                </template>
              </el-table-column>
              <el-table-column label="Step" width="76">
                <template #default="{ row }">
                  <el-input-number v-model="row.step" size="small" :min="0.0001" :controls="false" style="width: 100%" />
                </template>
              </el-table-column>
              <el-table-column label="整型" width="52" align="center">
                <template #default="{ row }">
                  <el-checkbox v-model="row.integer" />
                </template>
              </el-table-column>
              <el-table-column label="说明" min-width="115">
                <template #default="{ row }">
                  <el-input v-model="row.description" size="small" placeholder="参数用途说明" />
                </template>
              </el-table-column>
              <el-table-column label="" width="48" align="center">
                <template #default="{ $index }">
                  <el-button link type="danger" size="small" @click="boundRows.splice($index, 1)">删</el-button>
                </template>
              </el-table-column>
            </el-table>
          </div>
        </el-form-item>

        <el-form-item v-if="profileForm.profileId" label="不可变版本策略">
          <div class="set-box">
            <el-checkbox v-model="profileForm.createNewVersion">
              保存为不可变新版本（源码 / Core / 参数边界 / 基础 .set 变更且已有历史战役时必须勾选）
            </el-checkbox>
            <el-input
              v-if="profileForm.createNewVersion"
              v-model="profileForm.changeReason"
              placeholder="版本变更说明（例如：新增 M5/M15 周期参数或更新入场逻辑；不重置族级累计试错 N）"
            />
          </div>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button size="small" @click="profileDialogVisible = false">取消</el-button>
        <el-button size="small" type="primary" :loading="savingProfile" @click="onSaveProfile">
          {{ profileForm.profileId && profileForm.createNewVersion ? '创建不可变新版本' : '保存档案' }}
        </el-button>
      </template>
    </el-dialog>

    <!-- Immutable Strategy Versions Drawer (Multi-Version Comparison + Quick Launch) -->
    <el-drawer
      v-model="versionDrawerVisible"
      :title="`不可变策略版本历史 · ${versionDrawerProfile?.eaName || ''}`"
      size="min(820px, 95vw)"
    >
      <el-alert
        title="每个版本永久只读冻结源码清单与基础 .set；你可以随时针对任意历史版本发起不同周期、不同参数子集的对照进化，新版本不会污染旧版成绩，也不重置策略族累计试错 N。"
        type="info"
        show-icon
        :closable="false"
        style="margin-bottom: 12px"
      />
      <el-table
        v-loading="loadingVersionList"
        :data="versionList"
        size="small"
        stripe
        empty-text="暂无版本记录"
      >
        <el-table-column label="版本" width="72">
          <template #default="{ row }">
            <el-tag
              size="small"
              :type="row.versionId === versionDrawerProfile?.activeVersionId ? 'success' : 'info'"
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
              @click="launchEvolutionFromVersion(row)"
            >
              以此版本进化
            </el-button>
          </template>
        </el-table-column>
      </el-table>
    </el-drawer>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from 'vue';
import { ElMessage } from 'element-plus';
import {
  createStrategyVersion,
  fetchEaProfiles,
  fetchStrategyVersions,
  saveEaProfile
} from '@/api/alphaRsi';
import { useAlphaRsiStore } from '@/stores/alphaRsiStore';
import type {
  AlphaRsiTimeframe,
  EaProfileRecord,
  SeedCampaignDraft,
  StrategyVersionRecord
} from '@/types/alphaRsi';
import {
  PARAM_CATEGORY_META,
  discoverEaParameters,
  estimateSearchSpace,
  parseSetToParamBoundRows,
  serializeParamBoundRows,
  type ParamBoundRow,
  type ParamCategory,
  type ParsedMq5Input
} from '@/utils/alphaRsiSetParser';
import { readTextFileAutoEncoding } from '@/utils/fileEncoding';
import type { AlphaRsiTabKey } from '@/components/alpha-rsi/AlphaRsiWorkflowGuide.vue';

const ALL_TIMEFRAMES: AlphaRsiTimeframe[] = ['M1', 'M5', 'M10', 'M15', 'M30', 'H1', 'H4', 'D1'];
const DEFAULT_TIMEFRAMES: AlphaRsiTimeframe[] = ['M5', 'M15', 'H1'];
const DEFAULT_CORE_FILES = ['Core/FeatureExtractor.mqh', 'Core/FeatureSnapshotLogger.mqh'];
const DEFAULT_SLOTS = ['Slots/AlphaParams.mqh', 'Slots/AlphaEntryFilter.mqh', 'Slots/AlphaExitRule.mqh'];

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
const savingProfile = ref(false);
const mq5SourceSnippet = ref('');
const discoveredNonNumeric = ref<ParsedMq5Input[]>([]);
const boundRows = ref<ParamBoundRow[]>([]);

const versionDrawerVisible = ref(false);
const loadingVersionList = ref(false);
const versionDrawerProfile = ref<EaProfileRecord | null>(null);
const versionList = ref<StrategyVersionRecord[]>([]);

const profileForm = reactive({
  profileId: '' as string,
  eaName: '',
  symbol: 'XAUUSD',
  magicNumber: 202601 as number | null,
  baseMq5Path: '',
  coreManifestSha256: '',
  coreFiles: [...DEFAULT_CORE_FILES],
  evolvableSlots: [...DEFAULT_SLOTS],
  supportedTimeframes: [...DEFAULT_TIMEFRAMES] as string[],
  defaultTimeframe: 'M15',
  baseSetContent: '',
  status: 'ACTIVE' as 'ACTIVE' | 'ARCHIVED',
  createNewVersion: false,
  changeReason: ''
});

const activeSupportedTimeframes = computed(() =>
  profileForm.supportedTimeframes.length ? profileForm.supportedTimeframes : ['M15']
);
const enabledBoundCount = computed(() => boundRows.value.filter((r) => r.enabled).length);
const maxDims = computed(() => store.harnessConfig?.maxMutatedParams ?? 5);
const dialogSpace = computed(() => estimateSearchSpace(boundRows.value, maxDims.value));
const previewSpace = computed(() => estimateSearchSpace(previewParamRows.value, maxDims.value));
const previewProfile = computed(() => profiles.value.find((p) => p.profileId === previewProfileId.value) ?? null);
const previewSelectedKeys = computed(() =>
  previewParamRows.value.filter((r) => r.enabled).map((r) => r.key)
);

watch(activeSupportedTimeframes, (tfs) => {
  if (!tfs.includes(profileForm.defaultTimeframe)) {
    profileForm.defaultTimeframe = tfs[0] || 'M15';
  }
});

watch(previewProfile, (prof) => {
  if (!prof) {
    previewParamRows.value = [];
    return;
  }
  const rows = parseSetToParamBoundRows(prof.baseSetContent || '', prof.paramBounds);
  // Default select up to maxDims recommended enabled rows for quick research preview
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
  profileForm.profileId = '';
  profileForm.eaName = '';
  profileForm.symbol = 'XAUUSD';
  profileForm.magicNumber = 202601;
  profileForm.baseMq5Path = '';
  profileForm.coreManifestSha256 = '';
  profileForm.coreFiles = [...DEFAULT_CORE_FILES];
  profileForm.evolvableSlots = [...DEFAULT_SLOTS];
  profileForm.supportedTimeframes = [...DEFAULT_TIMEFRAMES];
  profileForm.defaultTimeframe = 'M15';
  profileForm.baseSetContent = '';
  profileForm.status = 'ACTIVE';
  profileForm.createNewVersion = false;
  profileForm.changeReason = '';
  mq5SourceSnippet.value = '';
  discoveredNonNumeric.value = [];
  boundRows.value = [];
  profileDialogVisible.value = true;
}

function openEditProfile(row: EaProfileRecord): void {
  profileForm.profileId = row.profileId;
  profileForm.eaName = row.eaName;
  profileForm.symbol = row.symbol;
  profileForm.magicNumber = row.magicNumber;
  profileForm.baseMq5Path = row.baseMq5Path;
  profileForm.coreManifestSha256 = row.coreManifestSha256 || '';
  profileForm.coreFiles = row.coreFiles?.length ? [...row.coreFiles] : [...DEFAULT_CORE_FILES];
  profileForm.evolvableSlots = row.evolvableSlots?.length ? [...row.evolvableSlots] : [...DEFAULT_SLOTS];
  profileForm.supportedTimeframes = row.supportedTimeframes?.length
    ? [...row.supportedTimeframes]
    : [...DEFAULT_TIMEFRAMES];
  profileForm.defaultTimeframe = row.defaultTimeframe || profileForm.supportedTimeframes[0] || 'M15';
  profileForm.baseSetContent = row.baseSetContent || '';
  profileForm.status = row.status === 'ARCHIVED' ? 'ARCHIVED' : 'ACTIVE';
  profileForm.createNewVersion = false;
  profileForm.changeReason = '';
  mq5SourceSnippet.value = '';
  discoveredNonNumeric.value = [];
  boundRows.value = parseSetToParamBoundRows(profileForm.baseSetContent, row.paramBounds);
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

async function onMq5FileSelected(ev: Event): Promise<void> {
  const input = ev.target as HTMLInputElement;
  const file = input.files?.[0];
  if (!file) return;
  try {
    mq5SourceSnippet.value = await readTextFileAutoEncoding(file);
    if (!profileForm.baseMq5Path) {
      profileForm.baseMq5Path = `Core/${file.name}`;
    }
    onDiscoverParameters();
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '读取 .mq5 文件失败');
  } finally {
    input.value = '';
  }
}

async function onSetFileSelected(ev: Event): Promise<void> {
  const input = ev.target as HTMLInputElement;
  const file = input.files?.[0];
  if (!file) return;
  try {
    profileForm.baseSetContent = await readTextFileAutoEncoding(file);
    onDiscoverParameters();
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '读取 .set 文件失败');
  } finally {
    input.value = '';
  }
}

function onDiscoverParameters(): void {
  if (!profileForm.baseSetContent.trim() && !mq5SourceSnippet.value.trim()) {
    ElMessage.warning('请先上传或粘贴 .mq5 源码或 .set 参数文本');
    return;
  }
  const existing = serializeParamBoundRows(boundRows.value).bounds;
  const { rows, nonNumericInputs } = discoverEaParameters({
    mq5Content: mq5SourceSnippet.value,
    setContent: profileForm.baseSetContent,
    existingBounds: existing
  });
  discoveredNonNumeric.value = nonNumericInputs;
  if (!rows.length) {
    ElMessage.warning('未识别出可调数值参数，请检查 .mq5 input 声明或 .set（Key=Value）格式');
    return;
  }
  boundRows.value = rows;
  const sysSkipped = rows.filter((r) => r.recommended === false).length;
  ElMessage.success(
    `已识别 ${rows.length} 项可调参数${sysSkipped ? `（其中 ${sysSkipped} 项系统标识已自动标灰）` : ''}，请核对勾选与边界`
  );
}

function checkRecommendedOnly(): void {
  for (const row of boundRows.value) {
    row.enabled = row.recommended !== false;
  }
}

function onAddManualBound(): void {
  boundRows.value.push({
    key: '',
    baseValue: '',
    enabled: true,
    min: 0.1,
    max: 1.0,
    step: 0.05,
    integer: false,
    category: 'general',
    categoryLabel: '通用参数',
    recommended: true
  });
}

async function onSaveProfile(): Promise<void> {
  if (!profileForm.eaName.trim()) {
    ElMessage.warning('请填写 EA 名称');
    return;
  }
  if (!profileForm.evolvableSlots.length) {
    ElMessage.warning('请至少勾选 1 个 Slots 可进化白名单文件');
    return;
  }
  const { bounds, error } = serializeParamBoundRows(boundRows.value);
  if (error) {
    ElMessage.warning(error);
    return;
  }
  savingProfile.value = true;
  try {
    if (profileForm.profileId && profileForm.createNewVersion) {
      const createdVer = await createStrategyVersion(profileForm.profileId, {
        eaName: profileForm.eaName,
        symbol: profileForm.symbol || 'XAUUSD',
        magicNumber: profileForm.magicNumber,
        baseMq5Path: profileForm.baseMq5Path,
        coreFiles: profileForm.coreFiles,
        evolvableSlots: profileForm.evolvableSlots,
        paramBounds: bounds,
        baseSetContent: profileForm.baseSetContent,
        coreManifestSha256: profileForm.coreManifestSha256.trim() || undefined,
        supportedTimeframes: [...activeSupportedTimeframes.value],
        defaultTimeframe: profileForm.defaultTimeframe,
        changeReason: profileForm.changeReason.trim() || '页面显式创建不可变策略版本',
        setAsActive: true
      });
      ElMessage.success(`已创建不可变策略版本 v${createdVer.versionNo} (${createdVer.versionId})`);
    } else {
      await saveEaProfile({
        profileId: profileForm.profileId || undefined,
        eaName: profileForm.eaName,
        symbol: profileForm.symbol || 'XAUUSD',
        magicNumber: profileForm.magicNumber,
        baseMq5Path: profileForm.baseMq5Path,
        coreFiles: profileForm.coreFiles,
        evolvableSlots: profileForm.evolvableSlots,
        paramBounds: bounds,
        baseSetContent: profileForm.baseSetContent,
        status: profileForm.status,
        coreManifestSha256: profileForm.coreManifestSha256.trim() || undefined,
        supportedTimeframes: [...activeSupportedTimeframes.value],
        defaultTimeframe: profileForm.defaultTimeframe
      });
      ElMessage.success(profileForm.profileId ? 'EA 档案与参数目录已更新' : 'EA 策略基线登记成功');
    }
    profileDialogVisible.value = false;
    await Promise.all([loadProfiles(), store.refreshHealth()]);
  } catch (err: unknown) {
    const msg = err instanceof Error ? err.message : '保存 EA 档案失败';
    if (profileForm.profileId && !profileForm.createNewVersion && msg.includes('不可变新版本')) {
      profileForm.createNewVersion = true;
    }
    ElMessage.error(msg);
  } finally {
    savingProfile.value = false;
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
.tf-picker-wrap {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.tf-default-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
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
.dlg-two-col {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 0 12px;
}
.set-box {
  width: 100%;
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.set-actions {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}
.matrix-wrap {
  width: 100%;
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.space-bar {
  display: flex;
  align-items: center;
}
.mono {
  font-variant-numeric: tabular-nums;
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
}
@media (max-width: 960px) {
  .dlg-two-col {
    grid-template-columns: 1fr;
  }
}
</style>
