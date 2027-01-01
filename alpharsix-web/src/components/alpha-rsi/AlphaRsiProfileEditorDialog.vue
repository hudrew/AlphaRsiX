<template>
  <el-dialog
    :model-value="visible"
    :title="profileForm.profileId ? '编辑受管 EA 档案与双源参数识别' : '登记受管 EA 基线（多周期 + 智能参数识别）'"
    width="min(860px, calc(100vw - 24px))"
    @update:model-value="emit('update:visible', $event)"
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
      <el-button size="small" @click="emit('update:visible', false)">取消</el-button>
      <el-button size="small" type="primary" :loading="savingProfile" @click="onSaveProfile">
        {{ profileForm.profileId && profileForm.createNewVersion ? '创建不可变新版本' : '保存档案' }}
      </el-button>
    </template>
  </el-dialog>
</template>

<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue';
import { ElMessage } from 'element-plus';
import { createStrategyVersion, saveEaProfile } from '@/api/alphaRsi';
import type { AlphaRsiTimeframe, EaProfileRecord } from '@/types/alphaRsi';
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

const ALL_TIMEFRAMES: AlphaRsiTimeframe[] = ['M1', 'M5', 'M10', 'M15', 'M30', 'H1', 'H4', 'D1'];
const DEFAULT_TIMEFRAMES: AlphaRsiTimeframe[] = ['M5', 'M15', 'H1'];
const DEFAULT_CORE_FILES = ['Core/FeatureExtractor.mqh', 'Core/FeatureSnapshotLogger.mqh'];
const DEFAULT_SLOTS = ['Slots/AlphaParams.mqh', 'Slots/AlphaEntryFilter.mqh', 'Slots/AlphaExitRule.mqh'];

const props = defineProps<{
  visible: boolean;
  editingProfile: EaProfileRecord | null;
  maxDims: number;
}>();

const emit = defineEmits<{
  (e: 'update:visible', val: boolean): void;
  (e: 'saved'): void;
}>();

const savingProfile = ref(false);
const mq5SourceSnippet = ref('');
const discoveredNonNumeric = ref<ParsedMq5Input[]>([]);
const boundRows = ref<ParamBoundRow[]>([]);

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
const dialogSpace = computed(() => estimateSearchSpace(boundRows.value, props.maxDims));

watch(activeSupportedTimeframes, (tfs) => {
  if (!tfs.includes(profileForm.defaultTimeframe)) {
    profileForm.defaultTimeframe = tfs[0] || 'M15';
  }
});

watch(
  () => [props.visible, props.editingProfile] as const,
  ([isOpen, row]) => {
    if (!isOpen) return;
    mq5SourceSnippet.value = '';
    discoveredNonNumeric.value = [];
    profileForm.createNewVersion = false;
    profileForm.changeReason = '';
    if (!row) {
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
      boundRows.value = [];
    } else {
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
      boundRows.value = parseSetToParamBoundRows(profileForm.baseSetContent, row.paramBounds);
    }
  }
);

function categoryTone(cat?: ParamCategory): 'primary' | 'success' | 'warning' | 'danger' | 'info' {
  if (!cat || !(cat in PARAM_CATEGORY_META)) return 'info';
  return PARAM_CATEGORY_META[cat].tone;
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
    emit('update:visible', false);
    emit('saved');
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
</script>

<style scoped>
.dlg-two-col {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 0 12px;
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
.floor-hint {
  font-size: 12px;
  color: var(--el-text-color-secondary);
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
