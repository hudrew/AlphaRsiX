<template>
  <el-dialog
    :model-value="visible"
    title="新建受控进化战役 (TRAIN_VALID · 创建即冻结)"
    width="min(600px, calc(100vw - 24px))"
    @close="$emit('update:visible', false)"
  >
    <el-form label-width="135px" size="small">
      <el-form-item label="战役名称">
        <el-input v-model="form.campaignName" placeholder="例如：XAUUSD L1 参数高原寻优" />
      </el-form-item>
      <el-form-item label="EA Profile">
        <el-select v-model="form.profileId" style="width: 100%" placeholder="选择已激活的 EA Profile">
          <el-option
            v-for="p in activeProfiles"
            :key="p.profileId"
            :label="`${p.eaName} (${p.symbol} · ${Object.keys(p.paramBounds || {}).length} 项 L1 参数)`"
            :value="p.profileId"
          />
        </el-select>
      </el-form-item>
      <el-form-item label="不可变策略版本">
        <el-select
          v-model="form.strategyVersionId"
          style="width: 100%"
          :loading="loadingVersions"
          placeholder="默认绑定当前激活版本（创建即冻结快照）"
        >
          <el-option
            v-for="v in strategyVersions"
            :key="v.versionId"
            :label="`v${v.versionNo} · ${v.versionId} · Manifest ${(v.manifestSha256 || '').slice(0, 8)} (${v.changeReason || '基线'})`"
            :value="v.versionId"
          />
        </el-select>
        <span class="hint-txt" style="display: block; margin-top: 4px">
          战役创建后将永久冻结该版本源码/参数/门禁快照，后续新建 V+1 版本不改写历史战役，也不重置族级累计试错 N。
        </span>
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
      <el-form-item label="进化层级">
        <el-select v-model="form.evolutionLevel" style="width: 100%">
          <el-option label="L1_SET（推荐：有界 .set 参数高原寻优）" value="L1_SET" />
          <el-option label="L2_DSL（进阶：规则表达式入场过滤插槽）" value="L2_DSL" />
          <el-option label="L3_SLOT_CODE（进阶：受控出场插槽函数）" value="L3_SLOT_CODE" />
        </el-select>
      </el-form-item>
      <el-form-item label="行情五态专项 (可选)">
        <el-select v-model="form.regimeFilter" clearable style="width: 100%" placeholder="全部五态（默认）或指定单一五态专项进化">
          <el-option label="HIGH_VOL_TREND（高波动趋势）" value="HIGH_VOL_TREND" />
          <el-option label="HIGH_VOL_CHOP（高波动震荡）" value="HIGH_VOL_CHOP" />
          <el-option label="NORMAL_MOMENTUM（常规动量）" value="NORMAL_MOMENTUM" />
          <el-option label="LOW_VOL_RANGE（低波动区间）" value="LOW_VOL_RANGE" />
          <el-option label="HALT（熔断保护态）" value="HALT" />
        </el-select>
        <span
          v-if="form.regimeFilter || form.evolutionLevel !== 'L1_SET'"
          class="hint-txt"
          style="display: block; margin-top: 4px"
        >
          提示：MT5 离线回测严守零 DLL 隔离，五态标签与宏观事件距离需在 FILE_COMMON 提供离线查表文件后才生效，建议先从 L1_SET 起步。
        </span>
      </el-form-item>
      <el-form-item label="TRAIN 训练区间 (UTC)">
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
      <el-form-item label="VALID 验证区间 (UTC)">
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
      </div>
    </el-form>
    <template #footer>
      <el-button size="small" @click="$emit('update:visible', false)">取消</el-button>
      <el-button size="small" type="primary" :loading="submitting" @click="submitCreate">创建并冻结规格</el-button>
    </template>
  </el-dialog>
</template>

<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue';
import { ElMessage } from 'element-plus';
import { createCampaign, fetchDiagnoses, fetchStrategyVersions } from '@/api/alphaRsi';
import { useAlphaRsiStore } from '@/stores/alphaRsiStore';
import { formatUtcDateYmd, parseUtcDateStartMs } from '@/utils/fileEncoding';
import type { CampaignRecord, DiagnosisRecord, SeedCampaignDraft, StrategyVersionRecord } from '@/types/alphaRsi';

const DAY_MS = 86_400_000;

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
const activeProfiles = computed(() => store.profiles.filter((p) => p.status === 'ACTIVE'));
const minEmbargoFloor = computed(() => store.harnessConfig?.minEmbargoSec ?? 3600);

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
  seedDiagnosisId: '' as string,
  evolutionLevel: 'L1_SET' as 'L1_SET' | 'L2_DSL' | 'L3_SLOT_CODE',
  regimeFilter: '' as string,
  trainRange: initRanges.train as [string, string] | null,
  validRange: initRanges.valid as [string, string] | null,
  embargoSec: 3600,
  wfaFolds: 4,
  maxGenerations: 20,
  maxTotalTokens: 200_000,
  earlyStopPatience: 5
});

function matchProfileForSymbol(symbol?: string): void {
  if (symbol) {
    const matched = activeProfiles.value.find((p) => p.symbol.toUpperCase() === symbol.toUpperCase());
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
    return;
  }
  loadingVersions.value = true;
  try {
    const list = await fetchStrategyVersions(profileId);
    strategyVersions.value = list;
    const prof = activeProfiles.value.find((p) => p.profileId === profileId);
    const activeMatch = prof?.activeVersionId && list.find((v) => v.versionId === prof.activeVersionId);
    form.strategyVersionId = activeMatch ? activeMatch.versionId : (list[0]?.versionId ?? '');
  } catch {
    strategyVersions.value = [];
    form.strategyVersionId = '';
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
    if (props.seedDraft) {
      form.campaignName = props.seedDraft.campaignName;
      form.seedDiagnosisId = props.seedDraft.diagnosisId;
      form.evolutionLevel = props.seedDraft.evolutionLevel;
      matchProfileForSymbol(props.seedDraft.symbol);
    } else {
      matchProfileForSymbol();
    }
    if (form.profileId) {
      void loadVersionsForProfile(form.profileId);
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

  const chosenProfile = activeProfiles.value.find((p) => p.profileId === form.profileId);
  submitting.value = true;
  try {
    const created = await createCampaign({
      campaignName: form.campaignName.trim(),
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
      budgetConfig: {
        maxTotalTokens: form.maxTotalTokens,
        earlyStopPatience: form.earlyStopPatience,
        maxWallTimeMin: store.harnessConfig?.maxWallTimeMin ?? 120
      }
    });
    form.campaignName = '';
    form.seedDiagnosisId = '';
    ElMessage.success('战役已创建并冻结门禁快照（初始状态 CREATED，请点击「启动」开始执行）');
    emit('update:visible', false);
    emit('created', created);
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '创建战役失败');
  } finally {
    submitting.value = false;
  }
}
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
@media (max-width: 720px) {
  .two-col {
    grid-template-columns: 1fr;
  }
}
</style>
