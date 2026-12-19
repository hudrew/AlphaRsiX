<template>
  <div class="config-pane">
    <!-- EA Profile Registry -->
    <el-card shadow="never">
      <template #header>
        <div class="card-hdr">
          <span>受管 EA 插槽基线登记（Core 只读哈希锁定 · 零 DLL）</span>
          <el-button size="small" type="primary" @click="profileDialogVisible = true">+ 登记 EA 基线</el-button>
        </div>
      </template>
      <el-table :data="profiles" size="small" stripe empty-text="暂未登记受管 EA，请点击右上角登记外部 .mq5 路径">
        <el-table-column prop="eaName" label="EA 名称" min-width="150" />
        <el-table-column prop="symbol" label="品种" width="90" />
        <el-table-column prop="magicNumber" label="Magic" width="100" />
        <el-table-column prop="baseMq5Path" label="源码路径（外部隔离目录）" min-width="220" show-overflow-tooltip />
        <el-table-column label="Core 锁定哈希" width="150">
          <template #default="{ row }">
            <span class="mono">{{ row.coreManifestSha256.slice(0, 12) }}...</span>
          </template>
        </el-table-column>
        <el-table-column prop="status" label="状态" width="90">
          <template #default="{ row }">
            <el-tag size="small" type="success" effect="plain">{{ row.status }}</el-tag>
          </template>
        </el-table-column>
      </el-table>
    </el-card>

    <!-- 4-Gate Harness Policy & LLM Budget -->
    <el-card shadow="never">
      <template #header>
        <div class="card-hdr">
          <span>四道硬裁判门阈值 &amp; AI 模型预算熔断配置</span>
          <el-button size="small" type="primary" :loading="savingCfg" @click="onSaveConfig">保存配置</el-button>
        </div>
      </template>
      <el-form v-if="cfgForm" label-width="170px" size="small" class="cfg-grid">
        <el-form-item label="最小 OOS 交易笔数">
          <el-input-number v-model="cfgForm.minOosTrades" :min="20" :max="1000" />
        </el-form-item>
        <el-form-item label="WFA 盈利折占比下限">
          <el-input-number v-model="cfgForm.minWfaProfitableFoldRatio" :min="0.1" :max="1" :step="0.05" :precision="2" />
        </el-form-item>
        <el-form-item label="OOS/IS 期望衰减下限">
          <el-input-number v-model="cfgForm.minOosIsExpectancyRatio" :min="0.1" :max="1" :step="0.05" :precision="2" />
        </el-form-item>
        <el-form-item label="滑点压力门 PF 下限">
          <el-input-number v-model="cfgForm.minStressPf" :min="1.0" :max="5.0" :step="0.05" :precision="2" />
        </el-form-item>
        <el-form-item label="±10% 参数高原留存下限">
          <el-input-number v-model="cfgForm.minPlateauRetention" :min="0.1" :max="1.0" :step="0.05" :precision="2" />
        </el-form-item>
        <el-form-item label="单代最大变异参数数">
          <el-input-number v-model="cfgForm.maxMutatedParams" :min="1" :max="10" />
        </el-form-item>
        <el-form-item label="战役最大进化代数">
          <el-input-number v-model="cfgForm.maxGenerations" :min="1" :max="200" />
        </el-form-item>
        <el-form-item label="早停耐心值 (连续无提升)">
          <el-input-number v-model="cfgForm.earlyStopPatience" :min="1" :max="50" />
        </el-form-item>
        <el-form-item label="默认 LLM Provider">
          <el-select v-model="cfgForm.defaultProvider" style="width: 180px">
            <el-option label="自动路由 (DeepSeek 优先)" value="auto" />
            <el-option label="DeepSeek" value="deepseek" />
            <el-option label="DashScope (通义)" value="dashscope" />
            <el-option label="OpenAI" value="openai" />
            <el-option label="OpenRouter" value="openrouter" />
            <el-option label="Ollama (本地)" value="ollama" />
            <el-option label="Mock (仅确定性统计)" value="mock" />
          </el-select>
        </el-form-item>
        <el-form-item label="指定模型名（留空默认）">
          <el-input v-model="cfgForm.defaultModel" placeholder="如 deepseek-chat / qwen-plus" style="width: 220px" />
        </el-form-item>
      </el-form>
    </el-card>

    <!-- New EA Profile Dialog -->
    <el-dialog v-model="profileDialogVisible" title="登记受管 EA 基线" width="540px">
      <el-form label-width="110px" size="small">
        <el-form-item label="EA 名称">
          <el-input v-model="profileForm.eaName" placeholder="例如 GoldBreakoutEA" />
        </el-form-item>
        <el-form-item label="交易品种">
          <el-input v-model="profileForm.symbol" placeholder="XAUUSD" />
        </el-form-item>
        <el-form-item label="Magic 槽位">
          <el-input-number v-model="profileForm.magicNumber" :min="0" :controls="false" style="width: 100%" />
        </el-form-item>
        <el-form-item label=".mq5 外部路径">
          <el-input v-model="profileForm.baseMq5Path" placeholder="例如 D:\MT5_Workspace\Experts\MyEA.mq5" />
        </el-form-item>
        <el-form-item label="基线 .set 内容">
          <el-input v-model="profileForm.baseSetContent" type="textarea" :rows="4" placeholder="可选，粘贴基线 .set 参数文本" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button size="small" @click="profileDialogVisible = false">取消</el-button>
        <el-button size="small" type="primary" :loading="savingProfile" @click="onSaveProfile">保存登记</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { onMounted, reactive, ref } from 'vue';
import { ElMessage } from 'element-plus';
import { fetchEaProfiles, fetchHarnessConfig, saveEaProfile, saveHarnessConfig } from '@/api/alphaRsi';
import type { EaProfileRecord, HarnessConfig } from '@/types/alphaRsi';

const profiles = ref<EaProfileRecord[]>([]);
const cfgForm = ref<HarnessConfig | null>(null);
const savingCfg = ref(false);
const savingProfile = ref(false);
const profileDialogVisible = ref(false);

const profileForm = reactive({
  eaName: '',
  symbol: 'XAUUSD',
  magicNumber: 202601,
  baseMq5Path: '',
  baseSetContent: ''
});

async function loadAll(): Promise<void> {
  try {
    const [p, c] = await Promise.all([fetchEaProfiles(), fetchHarnessConfig()]);
    profiles.value = p;
    cfgForm.value = { ...c };
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '加载 Harness 配置失败');
  }
}

async function onSaveConfig(): Promise<void> {
  if (!cfgForm.value) return;
  savingCfg.value = true;
  try {
    cfgForm.value = await saveHarnessConfig(cfgForm.value);
    ElMessage.success('Harness 门禁与预算配置已更新');
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '保存配置失败');
  } finally {
    savingCfg.value = false;
  }
}

async function onSaveProfile(): Promise<void> {
  if (!profileForm.eaName.trim()) {
    ElMessage.warning('请填写 EA 名称');
    return;
  }
  savingProfile.value = true;
  try {
    await saveEaProfile({
      eaName: profileForm.eaName,
      symbol: profileForm.symbol || 'XAUUSD',
      magicNumber: profileForm.magicNumber,
      baseMq5Path: profileForm.baseMq5Path,
      baseSetContent: profileForm.baseSetContent
    });
    ElMessage.success('EA 基线登记成功');
    profileDialogVisible.value = false;
    profileForm.eaName = '';
    profileForm.baseMq5Path = '';
    profileForm.baseSetContent = '';
    await loadAll();
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '登记失败');
  } finally {
    savingProfile.value = false;
  }
}

onMounted(() => {
  void loadAll();
});
</script>

<style scoped>
.config-pane {
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.cfg-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 4px 16px;
}
@media (max-width: 960px) {
  .cfg-grid {
    grid-template-columns: 1fr;
  }
}
</style>
