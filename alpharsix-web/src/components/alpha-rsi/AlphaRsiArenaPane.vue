<template>
  <div class="arena-pane">
    <el-alert
      title="受控进化竞技场（L1 .set 变异 + 四重防过拟合门禁 + 不可擦除试错账本）"
      description="仅允许在 TRAIN_VALID 区间运行，物理禁止 HOLDOUT 盲测数据进入；每次试验强制累计 N 并计算 Deflated Penalty。"
      type="info"
      show-icon
      :closable="false"
    />

    <el-card shadow="never">
      <template #header>
        <div class="card-hdr">
          <span>进化战役列表 (t_rsi_campaign)</span>
          <div class="hdr-actions">
            <el-button size="small" :loading="loading" @click="loadAll">刷新</el-button>
            <el-button size="small" type="primary" @click="openCreateDialog">新建战役</el-button>
          </div>
        </div>
      </template>

      <el-table
        v-if="store.campaigns.length"
        :data="store.campaigns"
        size="small"
        highlight-current-row
        @current-change="onSelectCampaign"
      >
        <el-table-column prop="campaignName" label="战役名称" min-width="160" />
        <el-table-column prop="symbol" label="品种" width="90" />
        <el-table-column prop="evolutionLevel" label="层级" width="110" />
        <el-table-column label="进度" width="100">
          <template #default="{ row }">{{ row.currentGeneration }} / {{ row.maxGenerations }}</template>
        </el-table-column>
        <el-table-column prop="totalTrialsN" label="累计试错 N" width="100" />
        <el-table-column label="最佳 Fitness" width="110">
          <template #default="{ row }">
            {{ row.bestFitnessScore != null ? row.bestFitnessScore.toFixed(4) : '-' }}
          </template>
        </el-table-column>
        <el-table-column label="状态" width="110">
          <template #default="{ row }">
            <el-tag size="small" :type="row.status === 'RUNNING' ? 'success' : 'info'">{{ row.status }}</el-tag>
          </template>
        </el-table-column>
      </el-table>
      <el-empty v-else description="暂无进化战役，请先在配置页注册 EA Profile 后点击「新建战役」" />
    </el-card>

    <el-card shadow="never">
      <template #header>
        <div class="card-hdr">
          <span>不可擦除试错账本 (Trials Ledger)</span>
          <el-tag v-if="selectedCampaign" size="small" effect="plain">
            {{ selectedCampaign.campaignName }}
          </el-tag>
        </div>
      </template>
      <el-table v-if="trials.length" :data="trials" size="small">
        <el-table-column prop="trialSeqNo" label="#" width="60" />
        <el-table-column prop="generation" label="代数" width="70" />
        <el-table-column prop="mutationType" label="变异" width="95" />
        <el-table-column label="结果" width="140">
          <template #default="{ row }">
            <el-tag size="small" :type="row.finalVerdict === 'PASSED' ? 'success' : 'danger'">
              {{ row.finalVerdict }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="Fitness" width="95">
          <template #default="{ row }">{{ row.fitnessScore != null ? row.fitnessScore.toFixed(4) : '-' }}</template>
        </el-table-column>
        <el-table-column label="Deflated" width="95">
          <template #default="{ row }">{{ row.deflatedPenalty != null ? row.deflatedPenalty.toFixed(4) : '-' }}</template>
        </el-table-column>
        <el-table-column prop="rejectDetail" label="门禁/拦截说明" min-width="200" show-overflow-tooltip />
      </el-table>
      <el-empty v-else description="选择战役后展示不可擦除试错账本" />
    </el-card>

    <el-card v-if="memories.length" shadow="never">
      <template #header>
        <div class="card-hdr"><span>进化教训记忆 (t_rsi_evolution_memory)</span></div>
      </template>
      <el-table :data="memories" size="small">
        <el-table-column prop="lessonType" label="类型" width="140" />
        <el-table-column prop="summaryText" label="摘要" min-width="200" />
        <el-table-column prop="actionableRule" label="建议规则" min-width="220" />
      </el-table>
    </el-card>

    <el-dialog v-model="createVisible" title="新建受控进化战役 (TRAIN_VALID)" width="480px">
      <el-form label-width="110px" size="small">
        <el-form-item label="战役名称">
          <el-input v-model="form.campaignName" placeholder="例如：XAUUSD L1 参数高原寻优" />
        </el-form-item>
        <el-form-item label="EA Profile">
          <el-select v-model="form.profileId" style="width: 100%" placeholder="选择已注册 Profile">
            <el-option
              v-for="p in store.profiles"
              :key="p.profileId"
              :label="`${p.eaName} (${p.symbol})`"
              :value="p.profileId"
            />
          </el-select>
        </el-form-item>
        <el-form-item label="进化层级">
          <el-select v-model="form.evolutionLevel" style="width: 100%">
            <el-option label="L1_SET（参数边界寻优）" value="L1_SET" />
            <el-option label="L2_DSL（规则表达式）" value="L2_DSL" />
            <el-option label="L3_SLOT_CODE（受控槽位代码）" value="L3_SLOT_CODE" />
          </el-select>
        </el-form-item>
        <el-form-item label="WFA 折数">
          <el-input-number v-model="form.wfaFolds" :min="1" :max="12" />
        </el-form-item>
        <el-form-item label="最大代数">
          <el-input-number v-model="form.maxGenerations" :min="1" :max="200" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="createVisible = false">取消</el-button>
        <el-button type="primary" :loading="submitting" @click="submitCreate">创建</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { onMounted, reactive, ref } from 'vue';
import { ElMessage } from 'element-plus';
import { createCampaign, fetchCampaignMemories, fetchCampaignTrials } from '@/api/alphaRsi';
import { useAlphaRsiStore } from '@/stores/alphaRsiStore';
import type { CampaignRecord, EvolutionMemoryRecord, TrialRecord } from '@/types/alphaRsi';

const store = useAlphaRsiStore();
const loading = ref(false);
const submitting = ref(false);
const createVisible = ref(false);
const selectedCampaign = ref<CampaignRecord | null>(null);
const trials = ref<TrialRecord[]>([]);
const memories = ref<EvolutionMemoryRecord[]>([]);

const form = reactive({
  campaignName: '',
  profileId: '',
  evolutionLevel: 'L1_SET' as 'L1_SET' | 'L2_DSL' | 'L3_SLOT_CODE',
  wfaFolds: 4,
  maxGenerations: 20
});

async function loadAll(): Promise<void> {
  loading.value = true;
  try {
    await store.refreshArenaData();
    if (selectedCampaign.value) {
      await loadCampaignDetail(selectedCampaign.value.campaignId);
    } else if (store.campaigns.length > 0) {
      selectedCampaign.value = store.campaigns[0];
      await loadCampaignDetail(store.campaigns[0].campaignId);
    }
  } finally {
    loading.value = false;
  }
}

async function loadCampaignDetail(campaignId: string): Promise<void> {
  const [t, m] = await Promise.all([fetchCampaignTrials(campaignId), fetchCampaignMemories(campaignId)]);
  trials.value = t;
  memories.value = m;
}

function onSelectCampaign(row: CampaignRecord | null): void {
  selectedCampaign.value = row;
  if (row) {
    void loadCampaignDetail(row.campaignId);
  } else {
    trials.value = [];
    memories.value = [];
  }
}

function openCreateDialog(): void {
  if (!form.profileId && store.profiles.length > 0) {
    form.profileId = store.profiles[0].profileId;
  }
  createVisible.value = true;
}

async function submitCreate(): Promise<void> {
  if (!form.campaignName.trim() || !form.profileId) {
    ElMessage.warning('请填写战役名称并选择 EA Profile');
    return;
  }
  submitting.value = true;
  try {
    const now = Date.now();
    const day = 86_400_000;
    const created = await createCampaign({
      campaignName: form.campaignName.trim(),
      profileId: form.profileId,
      evolutionLevel: form.evolutionLevel,
      datasetRole: 'TRAIN_VALID',
      trainStartUtcMs: now - 180 * day,
      trainEndUtcMs: now - 60 * day,
      validStartUtcMs: now - 60 * day,
      validEndUtcMs: now,
      wfaFolds: form.wfaFolds,
      maxGenerations: form.maxGenerations
    });
    createVisible.value = false;
    form.campaignName = '';
    ElMessage.success('战役已创建');
    await store.refreshArenaData();
    await store.refreshHealth();
    selectedCampaign.value = created;
    await loadCampaignDetail(created.campaignId);
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '创建战役失败');
  } finally {
    submitting.value = false;
  }
}

onMounted(() => {
  void loadAll();
});
</script>

<style scoped>
.arena-pane {
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.card-hdr {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}
.hdr-actions {
  display: flex;
  gap: 8px;
}
</style>
