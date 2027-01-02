<template>
  <el-dialog
    :model-value="visible"
    title="新建受控进化战役（多版本 · 多周期 · 按需选参 · 创建即冻结）"
    width="min(760px, calc(100vw - 24px))"
    @close="$emit('update:visible', false)"
  >
    <el-alert
      v-if="seedDraft?.proposedChangeSummary"
      :title="`已带入 AI 规律建议：${seedDraft.proposedChangeSummary}`"
      type="success"
      show-icon
      :closable="false"
      style="margin-bottom: 12px"
    />

    <el-form label-width="135px" size="small">
      <el-form-item label="战役名称">
        <el-input v-model="form.campaignName" placeholder="例如：GoldBreakout v2 · M15 核心止损止盈寻优" />
      </el-form-item>

      <div class="two-col">
        <el-form-item label="EA 策略档案">
          <el-select v-model="form.profileId" style="width: 100%" placeholder="选择已激活的 EA 策略">
            <el-option
              v-for="p in activeProfiles"
              :key="p.profileId"
              :label="`${p.eaName} (${p.symbol} · ${Object.keys(p.paramBounds || {}).length} 项参数)`"
              :value="p.profileId"
            />
          </el-select>
        </el-form-item>

        <el-form-item label="不可变策略版本">
          <el-select
            v-model="form.strategyVersionId"
            style="width: 100%"
            :loading="loadingVersions"
            placeholder="默认绑定当前激活版本"
          >
            <el-option
              v-for="v in strategyVersions"
              :key="v.versionId"
              :label="`v${v.versionNo} · ${(v.manifestSha256 || '').slice(0, 8)} (${v.changeReason || '基线'})`"
              :value="v.versionId"
            />
          </el-select>
        </el-form-item>
      </div>

      <el-form-item label="研究周期（多周期）">
        <div class="tf-selector-wrap">
          <el-checkbox-group v-model="form.selectedTimeframes">
            <el-checkbox v-for="tf in availableTimeframes" :key="tf" :value="tf">{{ tf }}</el-checkbox>
          </el-checkbox-group>
          <span class="hint-txt">
            勾选 1 个周期创建单周期战役；勾选多个周期（如 M5 + M15 + H1）将一键并行创建同规格多周期对照战役。
          </span>
        </div>
      </el-form-item>

      <div class="two-col">
        <el-form-item label="进化层级">
          <el-select v-model="form.evolutionLevel" style="width: 100%">
            <el-option label="L1_SET（推荐：按需勾选 .set 参数高原寻优）" value="L1_SET" />
            <el-option label="L2_DSL（进阶：规则表达式入场过滤插槽）" value="L2_DSL" />
            <el-option label="L3_SLOT_CODE（进阶：受控出场插槽函数）" value="L3_SLOT_CODE" />
          </el-select>
        </el-form-item>

        <el-form-item label="行情五态专项 (可选)">
          <el-select v-model="form.regimeFilter" clearable style="width: 100%" placeholder="全部五态（默认）或专项进化">
            <el-option label="HIGH_VOL_TREND（高波动趋势）" value="HIGH_VOL_TREND" />
            <el-option label="HIGH_VOL_CHOP（高波动震荡）" value="HIGH_VOL_CHOP" />
            <el-option label="NORMAL_MOMENTUM（常规动量）" value="NORMAL_MOMENTUM" />
            <el-option label="LOW_VOL_RANGE（低波动区间）" value="LOW_VOL_RANGE" />
            <el-option label="HALT（熔断保护态）" value="HALT" />
          </el-select>
        </el-form-item>
      </div>

      <!-- Per-Campaign Target EA Parameter Subset Picker -->
      <el-form-item v-if="form.evolutionLevel === 'L1_SET'" label="本次研究 EA 参数">
        <div class="param-picker-box">
          <div class="param-picker-hdr">
            <el-tag
              size="small"
              :type="searchSpace.riskLevel === 'ok' ? 'success' : searchSpace.riskLevel === 'warn' ? 'warning' : 'danger'"
              effect="plain"
            >
              {{ searchSpace.message }}
            </el-tag>
            <div class="param-quick-actions">
              <el-button size="small" link type="primary" @click="pickRecommendedParams">推荐核心(≤{{ maxDims }})</el-button>
              <el-button size="small" link type="info" @click="toggleAllParams(true)">全选</el-button>
              <el-button size="small" link type="info" @click="toggleAllParams(false)">清空</el-button>
            </div>
          </div>

          <el-table
            v-if="campaignParamRows.length > 0"
            :data="campaignParamRows"
            size="small"
            border
            max-height="200"
          >
            <el-table-column label="研究" width="52" align="center">
              <template #default="{ row }">
                <el-checkbox v-model="row.enabled" />
              </template>
            </el-table-column>
            <el-table-column label="EA 参数" min-width="140">
              <template #default="{ row }">
                <span class="mono">{{ row.key }}</span>
                <div v-if="row.description" class="param-sub-desc">{{ row.description }}</div>
              </template>
            </el-table-column>
            <el-table-column label="分类" width="84">
              <template #default="{ row }">
                <el-tag size="small" :type="categoryTone(row.category)" effect="plain">
                  {{ row.categoryLabel || '通用' }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column label="Min" width="82">
              <template #default="{ row }">
                <el-input-number v-model="row.min" size="small" :disabled="!row.enabled" :controls="false" style="width: 100%" />
              </template>
            </el-table-column>
            <el-table-column label="Max" width="82">
              <template #default="{ row }">
                <el-input-number v-model="row.max" size="small" :disabled="!row.enabled" :controls="false" style="width: 100%" />
              </template>
            </el-table-column>
            <el-table-column label="Step" width="74">
              <template #default="{ row }">
                <el-input-number v-model="row.step" size="small" :disabled="!row.enabled" :min="0.0001" :controls="false" style="width: 100%" />
              </template>
            </el-table-column>
          </el-table>
          <span v-else class="hint-txt">
            当前策略版本尚未识别 L1 参数，请先在「① 策略资产与选参」导入 .mq5/.set 识别参数。
          </span>
          <span class="hint-txt">
            未勾选的 EA 参数将自动锁定为当前版本的基线值，不会在本次进化中被改动。
          </span>
        </div>
      </el-form-item>

      <el-form-item label="种子归因报告 (可选)">
        <el-select v-model="form.seedDiagnosisId" clearable style="width: 100%" placeholder="不绑定或选择近期 AI 归因诊断">
          <el-option
            v-for="d in diagnoses"
            :key="d.diagnosisId"
            :label="`${d.symbol} · ${d.diagnosisId} (n=${d.sampleCount}, ${d.provider})`"
            :value="d.diagnosisId"
          />
        </el-select>
      </el-form-item>

      <el-form-item label="研究先验指令 (可选)">
        <el-input
          v-model="form.researchPrompt"
          type="textarea"
          :rows="2"
          placeholder="可选填写人工先验或 AI 找规律总结（例如：重点收紧高点差过滤并控制浮盈回吐，避免过度压缩样本量）"
        />
      </el-form-item>

      <div class="two-col">
        <el-form-item label="TRAIN 训练区间">
          <el-date-picker
            v-model="form.trainRange"
            type="daterange"
            value-format="YYYY-MM-DD"
            range-separator="至"
            start-placeholder="训练开始"
            end-placeholder="训练结束"
            style="width: 100%"
          />
        </el-form-item>
        <el-form-item label="VALID 验证区间">
          <el-date-picker
            v-model="form.validRange"
            type="daterange"
            value-format="YYYY-MM-DD"
            range-separator="至"
            start-placeholder="验证开始"
            end-placeholder="验证结束"
            style="width: 100%"
          />
        </el-form-item>
      </div>

      <el-form-item label="持仓隔断期 (Embargo)">
        <div class="inline-hint">
          <el-input-number v-model="form.embargoSec" :min="minEmbargoFloor" :max="86400" :step="1800" />
          <span class="hint-txt">秒（要求 VALID 开始 ≥ TRAIN 结束 + Embargo，底线 {{ minEmbargoFloor }}s）</span>
        </div>
      </el-form-item>

      <div class="two-col">
        <el-form-item label="WFA 折数">
          <el-input-number v-model="form.wfaFolds" :min="1" :max="12" />
        </el-form-item>
        <el-form-item label="最大代数">
          <el-input-number v-model="form.maxGenerations" :min="1" :max="100" />
        </el-form-item>
        <el-form-item label="Token 预算上限">
          <el-input-number v-model="form.maxTotalTokens" :min="10000" :max="2000000" :step="20000" />
        </el-form-item>
        <el-form-item label="早停耐心值">
          <el-input-number v-model="form.earlyStopPatience" :min="2" :max="20" />
        </el-form-item>
        <el-form-item label="基线正收益门禁">
          <div class="inline-hint">
            <el-switch v-model="form.requireBaselineAnchor" />
            <span class="hint-txt">首轮评测未变异基线，候选须相对基线正收益提升</span>
          </div>
        </el-form-item>
        <el-form-item label="最小探索代数">
          <el-input-number v-model="form.minExploreGenerations" :min="0" :max="15" />
        </el-form-item>
      </div>
    </el-form>
    <template #footer>
      <el-button size="small" @click="$emit('update:visible', false)">取消</el-button>
      <el-button size="small" type="primary" :loading="submitting" @click="submitCreate">
        {{ form.selectedTimeframes.length > 1 ? `批量创建 ${form.selectedTimeframes.length} 个多周期战役` : '创建并冻结规格' }}
      </el-button>
    </template>
  </el-dialog>
</template>

<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue';
import { ElMessage } from 'element-plus';
import { createCampaign, fetchDiagnoses, fetchStrategyVersions } from '@/api/alphaRsi';
import { useAlphaRsiStore } from '@/stores/alphaRsiStore';
import { formatUtcDateYmd, parseUtcDateStartMs } from '@/utils/fileEncoding';
import {
  PARAM_CATEGORY_META,
  estimateSearchSpace,
  parseSetToParamBoundRows,
  serializeParamBoundRows,
  type ParamBoundRow,
  type ParamCategory
} from '@/utils/alphaRsiSetParser';
import type {
  AlphaRsiTimeframe,
  CampaignRecord,
  DiagnosisRecord,
  SeedCampaignDraft,
  StrategyVersionRecord
} from '@/types/alphaRsi';

const DAY_MS = 86_400_000;
const FALLBACK_TIMEFRAMES: AlphaRsiTimeframe[] = ['M1', 'M5', 'M15', 'M30', 'H1', 'H4', 'D1'];

const props = defineProps<{
  visible: boolean;
  seedDraft?: SeedCampaignDraft | null;
}>();

const emit = defineEmits<{
  (e: 'update:visible', value: boolean): void;
  (e: 'created', campaign: CampaignRecord): void;
}>();

const store = useAlphaRsiStore();
const submitting = ref(false);
const loadingVersions = ref(false);
const diagnoses = ref<DiagnosisRecord[]>([]);
const strategyVersions = ref<StrategyVersionRecord[]>([]);
const campaignParamRows = ref<ParamBoundRow[]>([]);
const activeProfiles = computed(() => store.profiles.filter((p) => p.status === 'ACTIVE'));
const minEmbargoFloor = computed(() => store.harnessConfig?.minEmbargoSec ?? 3600);
const maxDims = computed(() => store.harnessConfig?.maxMutatedParams ?? 5);

const selectedProfile = computed(() => activeProfiles.value.find((p) => p.profileId === form.profileId) ?? null);
const selectedVersion = computed(
  () => strategyVersions.value.find((v) => v.versionId === form.strategyVersionId) ?? null
);
const availableTimeframes = computed<string[]>(() => {
  const fromVer = selectedVersion.value?.supportedTimeframes;
  if (fromVer?.length) return fromVer;
  const fromProf = selectedProfile.value?.supportedTimeframes;
  if (fromProf?.length) return fromProf;
  return FALLBACK_TIMEFRAMES;
});
const searchSpace = computed(() => estimateSearchSpace(campaignParamRows.value, maxDims.value));

function defaultUtcRanges(): { train: [string, string]; valid: [string, string] } {
  const todayUtc = Math.floor(Date.now() / DAY_MS) * DAY_MS;
  return {
    train: [formatUtcDateYmd(todayUtc - 181 * DAY_MS), formatUtcDateYmd(todayUtc - 61 * DAY_MS)],
    valid: [formatUtcDateYmd(todayUtc - 60 * DAY_MS), formatUtcDateYmd(todayUtc)]
  };
}

const initRanges = defaultUtcRanges();
const form = reactive({
  campaignName: '',
  profileId: '',
  strategyVersionId: '' as string,
  selectedTimeframes: ['M15'] as string[],
  seedDiagnosisId: '' as string,
  researchPrompt: '' as string,
  evolutionLevel: 'L1_SET' as 'L1_SET' | 'L2_DSL' | 'L3_SLOT_CODE',
  regimeFilter: '' as string,
  trainRange: initRanges.train as [string, string] | null,
  validRange: initRanges.valid as [string, string] | null,
  embargoSec: 3600,
  wfaFolds: 4,
  maxGenerations: 20,
  maxTotalTokens: 200_000,
  earlyStopPatience: 5,
  requireBaselineAnchor: true,
  minExploreGenerations: 6
});

function categoryTone(cat?: ParamCategory): 'primary' | 'success' | 'warning' | 'danger' | 'info' {
  if (!cat || !(cat in PARAM_CATEGORY_META)) return 'info';
  return PARAM_CATEGORY_META[cat].tone;
}

function hydrateParamPicker(targetKeys?: string[]): void {
  const source = selectedVersion.value ?? selectedProfile.value;
  if (!source) {
    campaignParamRows.value = [];
    return;
  }
  const parsed = parseSetToParamBoundRows(source.baseSetContent || '', source.paramBounds);
  const keyFilter = targetKeys?.length ? new Set(targetKeys) : null;
  let picked = 0;
  campaignParamRows.value = parsed.map((row) => {
    let enabled: boolean;
    if (keyFilter) {
      enabled = keyFilter.has(row.key);
    } else {
      enabled = row.enabled && row.recommended !== false && picked < maxDims.value;
      if (enabled) picked++;
    }
    return { ...row, enabled };
  });
}

function pickRecommendedParams(): void {
  let count = 0;
  for (const row of campaignParamRows.value) {
    if (row.recommended !== false && count < maxDims.value) {
      row.enabled = true;
      count++;
    } else {
      row.enabled = false;
    }
  }
}

function toggleAllParams(checked: boolean): void {
  for (const row of campaignParamRows.value) {
    row.enabled = checked;
  }
}

function matchProfileForDraft(draft?: SeedCampaignDraft | null): void {
  if (draft?.profileId) {
    const byId = activeProfiles.value.find((p) => p.profileId === draft.profileId);
    if (byId) {
      form.profileId = byId.profileId;
      return;
    }
  }
  if (draft?.symbol) {
    const matched = activeProfiles.value.find((p) => p.symbol.toUpperCase() === draft.symbol.toUpperCase());
    if (matched) {
      form.profileId = matched.profileId;
      return;
    }
  }
  if (!form.profileId && activeProfiles.value.length > 0) {
    form.profileId = activeProfiles.value[0].profileId;
  }
}

async function loadVersionsForProfile(profileId: string): Promise<void> {
  if (!profileId) {
    strategyVersions.value = [];
    form.strategyVersionId = '';
    campaignParamRows.value = [];
    return;
  }
  loadingVersions.value = true;
  try {
    const list = await fetchStrategyVersions(profileId);
    strategyVersions.value = list;
    const draftVer = props.seedDraft?.strategyVersionId;
    const prof = activeProfiles.value.find((p) => p.profileId === profileId);
    const chosen =
      (draftVer && list.find((v) => v.versionId === draftVer)) ||
      (prof?.activeVersionId && list.find((v) => v.versionId === prof.activeVersionId)) ||
      list[0];
    form.strategyVersionId = chosen ? chosen.versionId : '';
    const defaultTf =
      props.seedDraft?.timeframe ||
      chosen?.defaultTimeframe ||
      prof?.defaultTimeframe ||
      availableTimeframes.value[0] ||
      'M15';
    form.selectedTimeframes = [defaultTf];
    hydrateParamPicker(props.seedDraft?.targetParamKeys);
  } catch {
    strategyVersions.value = [];
    form.strategyVersionId = '';
    hydrateParamPicker(props.seedDraft?.targetParamKeys);
  } finally {
    loadingVersions.value = false;
  }
}

watch(
  () => form.profileId,
  (pid) => {
    if (props.visible) {
      void loadVersionsForProfile(pid);
    }
  }
);

watch(
  () => form.strategyVersionId,
  () => {
    if (props.visible) {
      hydrateParamPicker(props.seedDraft?.targetParamKeys);
    }
  }
);

watch(
  () => props.visible,
  async (open) => {
    if (!open) return;
    const cfg = store.harnessConfig;
    if (cfg) {
      form.embargoSec = cfg.minEmbargoSec ?? 3600;
      form.maxGenerations = cfg.maxGenerations ?? 20;
      form.maxTotalTokens = cfg.maxTotalTokens ?? 200_000;
      form.earlyStopPatience = cfg.earlyStopPatience ?? 5;
    }
    const ranges = defaultUtcRanges();
    form.trainRange = ranges.train;
    form.validRange = ranges.valid;
    const previousProfileId = form.profileId;
    if (props.seedDraft) {
      form.campaignName = props.seedDraft.campaignName;
      form.seedDiagnosisId = props.seedDraft.diagnosisId;
      form.evolutionLevel = props.seedDraft.evolutionLevel;
      form.researchPrompt = props.seedDraft.researchPrompt || '';
      matchProfileForDraft(props.seedDraft);
    } else {
      form.researchPrompt = '';
      matchProfileForDraft(null);
    }
    // The profile watcher loads versions when the selection changes.
    if (form.profileId && form.profileId === previousProfileId) {
      await loadVersionsForProfile(form.profileId);
    }
    try {
      diagnoses.value = await fetchDiagnoses(undefined, 20);
    } catch {
      diagnoses.value = [];
    }
  }
);

async function submitCreate(): Promise<void> {
  if (!form.campaignName.trim() || !form.profileId) {
    ElMessage.warning('请填写战役名称并选择已激活的 EA Profile');
    return;
  }
  const targetTfs = form.selectedTimeframes.length ? form.selectedTimeframes : ['M15'];
  if (!form.trainRange || !form.validRange) {
    ElMessage.warning('请选择 TRAIN 与 VALID 起止日期');
    return;
  }
  const trainStartUtcMs = parseUtcDateStartMs(form.trainRange[0]);
  const trainEndUtcMs = parseUtcDateStartMs(form.trainRange[1]);
  const validStartUtcMs = parseUtcDateStartMs(form.validRange[0]);
  const validEndUtcMs = parseUtcDateStartMs(form.validRange[1]);
  const embargoMs = form.embargoSec * 1000;

  if (
    !Number.isFinite(trainStartUtcMs) ||
    !Number.isFinite(trainEndUtcMs) ||
    !Number.isFinite(validStartUtcMs) ||
    !Number.isFinite(validEndUtcMs) ||
    trainEndUtcMs <= trainStartUtcMs ||
    validEndUtcMs <= validStartUtcMs
  ) {
    ElMessage.warning('TRAIN 与 VALID 区间结束日期必须晚于开始日期');
    return;
  }
  if (validStartUtcMs < trainEndUtcMs + embargoMs) {
    ElMessage.warning(`VALID 开始时间必须晚于 TRAIN 结束时间至少 ${form.embargoSec} 秒（Purge/Embargo 隔断期）`);
    return;
  }

  let targetParamKeys: string[] | undefined;
  let paramBoundsOverride: ReturnType<typeof serializeParamBoundRows>['bounds'] | undefined;
  if (form.evolutionLevel === 'L1_SET' && campaignParamRows.value.length > 0) {
    const serialized = serializeParamBoundRows(campaignParamRows.value);
    if (serialized.error) {
      ElMessage.warning(serialized.error);
      return;
    }
    targetParamKeys = Object.keys(serialized.bounds);
    if (targetParamKeys.length > 0) {
      paramBoundsOverride = serialized.bounds;
    }
  }

  const chosenProfile = activeProfiles.value.find((p) => p.profileId === form.profileId);
  submitting.value = true;
  try {
    let lastCreated: CampaignRecord | null = null;
    for (const tf of targetTfs) {
      const name = targetTfs.length > 1 ? `${form.campaignName.trim()} [${tf}]` : form.campaignName.trim();
      lastCreated = await createCampaign({
        campaignName: name,
        profileId: form.profileId,
        strategyVersionId: form.strategyVersionId || null,
        seedDiagnosisId: form.seedDiagnosisId || null,
        symbol: chosenProfile?.symbol,
        evolutionLevel: form.evolutionLevel,
        datasetRole: 'TRAIN_VALID',
        trainStartUtcMs,
        trainEndUtcMs,
        validStartUtcMs,
        validEndUtcMs,
        embargoSec: form.embargoSec,
        wfaFolds: form.wfaFolds,
        maxGenerations: form.maxGenerations,
        regimeFilter: form.regimeFilter || null,
        timeframe: tf,
        targetParamKeys,
        paramBoundsOverride,
        researchPrompt: form.researchPrompt.trim() || null,
        researchMode: form.researchPrompt.trim() ? 'GUIDED' : 'AUTO',
        budgetConfig: {
          maxTotalTokens: form.maxTotalTokens,
          earlyStopPatience: form.earlyStopPatience,
          maxWallTimeMin: store.harnessConfig?.maxWallTimeMin ?? 120,
          requireBaselineAnchor: form.requireBaselineAnchor,
          minExploreGenerations: form.minExploreGenerations
        }
      });
    }
    form.campaignName = '';
    form.seedDiagnosisId = '';
    form.researchPrompt = '';
    ElMessage.success(
      targetTfs.length > 1
        ? `已批量创建 ${targetTfs.length} 个多周期对照战役（${targetTfs.join(' / ')}），请分别点击「启动」开始执行`
        : '战役已创建并冻结门禁快照（初始状态 CREATED，请点击「启动」开始执行）'
    );
    emit('update:visible', false);
    if (lastCreated) {
      emit('created', lastCreated);
    }
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '创建战役失败');
  } finally {
    submitting.value = false;
  }
}

defineExpose({
  form,
  campaignParamRows,
  submitCreate
});
</script>

<style scoped>
.inline-hint {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}
.hint-txt {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}
.two-col {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 0 12px;
}
.tf-selector-wrap,
.param-picker-box {
  width: 100%;
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.param-picker-hdr {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px;
}
.param-quick-actions {
  display: flex;
  align-items: center;
  gap: 6px;
}
.param-sub-desc {
  font-size: 11px;
  color: var(--el-text-color-secondary);
  line-height: 1.3;
}
.mono {
  font-variant-numeric: tabular-nums;
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
}
@media (max-width: 720px) {
  .two-col {
    grid-template-columns: 1fr;
  }
}
</style>
