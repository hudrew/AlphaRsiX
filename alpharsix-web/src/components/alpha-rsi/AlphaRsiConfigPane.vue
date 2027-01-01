<template>
  <div class="config-pane">
    <el-alert
      title="第 5 步：底层防过拟合裁判门与 AI 模型治理（低频配置）"
      description="EA 策略登记、不可变多版本管理与 .mq5/.set 参数识别已前置到「① 策略资产与选参」；本页专注于全局安全底线、模型路由与只读红线核查。"
      type="info"
      show-icon
      :closable="false"
    />

    <!-- Card 1: Overfitting Gate Baseline (Hard Floors + Freeze on Campaign Create) -->
    <el-card shadow="never">
      <template #header>
        <div class="card-hdr">
          <span>防过拟合裁判门默认基线（安全底线约束 · 战役创建即冻结）</span>
          <el-button size="small" type="primary" :disabled="!isAdmin" :loading="savingCfg" @click="onSaveConfig">保存配置</el-button>
        </div>
      </template>
      <el-alert
        title="修改仅对后续新建战役生效，已运行战役保持创建时冻结的门禁快照；配置持久化至 alpha-rsi-harness.yaml 并记录版本历史。"
        type="info"
        show-icon
        :closable="false"
        class="cfg-alert"
      />
      <el-form v-if="cfgForm" :disabled="!isAdmin" label-width="195px" size="small" class="cfg-grid">
        <el-form-item label="最小 OOS 交易笔数">
          <div class="field-wrap">
            <el-input-number v-model="cfgForm.minOosTrades" :min="50" :max="1000" :step="10" />
            <span class="floor-hint">底线 ≥ 50（推荐 100）</span>
          </div>
        </el-form-item>
        <el-form-item label="去极值剔除比例 (Top %)">
          <div class="field-wrap">
            <el-input-number v-model="cfgForm.trimTopFraction" :min="0.01" :max="0.10" :step="0.01" :precision="2" />
            <span class="floor-hint">范围 0.01~0.10（推荐 0.02）</span>
          </div>
        </el-form-item>
        <el-form-item label="去极值最少剔除笔数">
          <div class="field-wrap">
            <el-input-number v-model="cfgForm.trimMinCount" :min="2" :max="20" :step="1" />
            <span class="floor-hint">底线 ≥ 2（推荐 3）</span>
          </div>
        </el-form-item>
        <el-form-item label="WFA 盈利折占比下限">
          <div class="field-wrap">
            <el-input-number v-model="cfgForm.minWfaProfitableFoldRatio" :min="0.50" :max="1.0" :step="0.05" :precision="2" />
            <span class="floor-hint">底线 ≥ 0.50（推荐 0.60）</span>
          </div>
        </el-form-item>
        <el-form-item label="OOS/IS 期望衰减下限">
          <div class="field-wrap">
            <el-input-number v-model="cfgForm.minOosIsExpectancyRatio" :min="0.40" :max="1.0" :step="0.05" :precision="2" />
            <span class="floor-hint">底线 ≥ 0.40（推荐 0.50）</span>
          </div>
        </el-form-item>
        <el-form-item label="滑点压力门 PF 下限">
          <div class="field-wrap">
            <el-input-number v-model="cfgForm.minStressPf" :min="1.10" :max="5.0" :step="0.05" :precision="2" />
            <span class="floor-hint">底线 ≥ 1.10（推荐 1.15）</span>
          </div>
        </el-form-item>
        <el-form-item label="±10% 参数高原留存下限">
          <div class="field-wrap">
            <el-input-number v-model="cfgForm.minPlateauRetention" :min="0.60" :max="1.0" :step="0.05" :precision="2" />
            <span class="floor-hint">底线 ≥ 0.60（推荐 0.70）</span>
          </div>
        </el-form-item>
        <el-form-item label="现役策略最大相关性上限">
          <div class="field-wrap">
            <el-input-number v-model="cfgForm.maxCorrelationExisting" :min="0.30" :max="0.80" :step="0.05" :precision="2" />
            <span class="floor-hint">上限 ≤ 0.80（推荐 0.70）</span>
          </div>
        </el-form-item>
        <el-form-item label="最小持仓隔断期 (Embargo 秒)">
          <div class="field-wrap">
            <el-input-number v-model="cfgForm.minEmbargoSec" :min="1800" :max="86400" :step="1800" />
            <span class="floor-hint">底线 ≥ 1800s（推荐 3600s）</span>
          </div>
        </el-form-item>
        <el-form-item label="滑点压力倍率 (Stress ×)">
          <div class="field-wrap">
            <el-input-number v-model="cfgForm.slippageStressMultiplier" :min="1.0" :max="5.0" :step="0.1" :precision="2" />
            <span class="floor-hint">范围 1.0~5.0（推荐 1.50x）</span>
          </div>
        </el-form-item>
        <el-form-item label="参数高原扰动幅度 (±)">
          <div class="field-wrap">
            <el-input-number v-model="cfgForm.plateauPerturbRatio" :min="0.05" :max="0.30" :step="0.01" :precision="2" />
            <span class="floor-hint">范围 0.05~0.30（推荐 0.10）</span>
          </div>
        </el-form-item>
      </el-form>
    </el-card>

    <!-- Card 2: AI Model Routing & Budget Circuit Breakers -->
    <el-card shadow="never">
      <template #header>
        <div class="card-hdr">
          <span>AI 模型路由与预算熔断（密钥仅由后端环境变量注入）</span>
          <el-button size="small" type="primary" :disabled="!isAdmin" :loading="savingCfg" @click="onSaveConfig">保存配置</el-button>
        </div>
      </template>

      <div class="provider-strip">
        <span class="strip-label">后端已就绪 Provider：</span>
        <template v-if="store.health?.aiHarnessOnline && configuredProviders.length">
          <el-tag
            v-for="p in configuredProviders"
            :key="p.id"
            size="small"
            :type="p.configured ? 'success' : 'info'"
            effect="plain"
          >
            {{ p.label }}: {{ p.configured ? '已配置' : '未配 Key' }}
          </el-tag>
        </template>
        <el-tag v-else size="small" type="warning" effect="plain">
          Python AI Harness 离线，当前将自动降级为 Java 确定性统计
        </el-tag>
      </div>

      <el-form v-if="cfgForm" :disabled="!isAdmin" label-width="195px" size="small" class="cfg-grid">
        <el-form-item label="默认 LLM Provider">
          <el-select v-model="cfgForm.defaultProvider" style="width: 220px">
            <el-option label="自动路由 (按已配置 Key 优先)" value="auto" />
            <el-option label="DeepSeek" value="deepseek" />
            <el-option label="DashScope (通义)" value="dashscope" />
            <el-option label="OpenAI" value="openai" />
            <el-option label="OpenRouter" value="openrouter" />
            <el-option label="Ollama (本地)" value="ollama" />
            <el-option label="Mock (仅确定性统计)" value="mock" />
          </el-select>
        </el-form-item>
        <el-form-item label="指定模型名（留空用默认）">
          <el-input v-model="cfgForm.defaultModel" placeholder="如 deepseek-chat / qwen-plus" style="width: 220px" />
        </el-form-item>
        <el-form-item label="单代最大变异参数数">
          <div class="field-wrap">
            <el-input-number v-model="cfgForm.maxMutatedParams" :min="1" :max="5" />
            <span class="floor-hint">上限 ≤ 5（防高维过拟合）</span>
          </div>
        </el-form-item>
        <el-form-item label="默认最大进化代数">
          <div class="field-wrap">
            <el-input-number v-model="cfgForm.maxGenerations" :min="1" :max="100" />
            <span class="floor-hint">范围 1~100（默认 20）</span>
          </div>
        </el-form-item>
        <el-form-item label="早停耐心值 (连续无提升)">
          <div class="field-wrap">
            <el-input-number v-model="cfgForm.earlyStopPatience" :min="2" :max="20" />
            <span class="floor-hint">范围 2~20（默认 5）</span>
          </div>
        </el-form-item>
        <el-form-item label="单战役 Token 预算上限">
          <div class="field-wrap">
            <el-input-number v-model="cfgForm.maxTotalTokens" :min="10000" :max="2000000" :step="20000" />
            <span class="floor-hint">范围 10k~2M</span>
          </div>
        </el-form-item>
        <el-form-item label="单战役最大运行耗时 (分钟)">
          <div class="field-wrap">
            <el-input-number v-model="cfgForm.maxWallTimeMin" :min="10" :max="480" :step="10" />
            <span class="floor-hint">范围 10~480 分钟</span>
          </div>
        </el-form-item>
        <el-form-item label="Analyst 归因诊断模型">
          <div class="field-wrap">
            <el-input v-model="roleModelsForm.analyst" placeholder="留空复用默认模型" style="width: 220px" />
            <span class="floor-hint">用于归因找规律与人工提示词协作分析</span>
          </div>
        </el-form-item>
      </el-form>
    </el-card>

    <!-- Card 3: Read-only Locked Security & Quant Redlines -->
    <el-card shadow="never">
      <template #header>
        <div class="card-hdr">
          <span>系统锁定安全红线（只读 · 不可前端关闭或绕过）</span>
          <el-tag size="small" type="danger" effect="plain">IMMUTABLE REDLINES</el-tag>
        </div>
      </template>
      <el-descriptions :column="2" size="small" border>
        <el-descriptions-item label="HOLDOUT 盲测隔离">
          <el-tag size="small" type="success" effect="plain">强制物理隔离</el-tag>
          <span class="desc-note">归因、进化战役与 RAG 记忆均禁止导入或访问 HOLDOUT，一次性消耗即废</span>
        </el-descriptions-item>
        <el-descriptions-item label="MQL5 静态安检 (Layer 2)">
          <el-tag size="small" type="success" effect="plain">7 条规则强制</el-tag>
          <span class="desc-note">禁 DLL / 禁 Slots 下单 / 禁外部逃逸 / 禁宏混淆 / 禁 shift≤0 / 禁绝对价位硬编码</span>
        </el-descriptions-item>
        <el-descriptions-item label="MT5 隔离回测模式">
          <el-tag size="small" type="success" effect="plain">Portable + Model=4</el-tag>
          <span class="desc-note">仅允许独立 Portable 真实 Tick 证据入候选池，手填指标自动拦截</span>
        </el-descriptions-item>
        <el-descriptions-item label="试错账本与多重检验">
          <el-tag size="small" type="success" effect="plain">只增不减 + 跨战役 N</el-tag>
          <span class="desc-note">t_rsi_trial 不可删除，Fitness 强制计入跨战役累计试错次数 Deflated Penalty</span>
        </el-descriptions-item>
        <el-descriptions-item label="实盘部署权限边界">
          <el-tag size="small" type="danger" effect="plain">零自动热改实盘</el-tag>
          <span class="desc-note">AI 与 Web 无下单、解除 HALT 或热推实盘权限，仅人工签发导出制品包</span>
        </el-descriptions-item>
        <el-descriptions-item label="凭据与 Prompt 治理">
          <el-tag size="small" type="info" effect="plain">后端环境变量 + 仓内版本化</el-tag>
          <span class="desc-note">API Key、内部 Token 与系统 Prompt 不进浏览器表单或前端本地存储</span>
        </el-descriptions-item>
      </el-descriptions>
    </el-card>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue';
import { ElMessage } from 'element-plus';
import { fetchHarnessConfig, saveHarnessConfig } from '@/api/alphaRsi';
import { useAlphaRsiStore } from '@/stores/alphaRsiStore';
import type { HarnessConfig } from '@/types/alphaRsi';

const store = useAlphaRsiStore();
const isAdmin = computed(() => store.isAdmin);
const cfgForm = ref<HarnessConfig | null>(null);
const roleModelsForm = reactive({
  analyst: '',
  strategist: '',
  critic: '',
  reflector: ''
});
const savingCfg = ref(false);

const configuredProviders = computed(() => store.health?.configuredProviders ?? []);

async function loadConfig(): Promise<void> {
  try {
    const c = await fetchHarnessConfig();
    cfgForm.value = {
      ...c,
      slippageStressMultiplier: c.slippageStressMultiplier ?? 1.5,
      plateauPerturbRatio: c.plateauPerturbRatio ?? 0.1
    };
    roleModelsForm.analyst = c.roleModels?.analyst ?? '';
    roleModelsForm.strategist = c.roleModels?.strategist ?? '';
    roleModelsForm.critic = c.roleModels?.critic ?? '';
    roleModelsForm.reflector = c.roleModels?.reflector ?? '';
    store.harnessConfig = c;
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '加载 Harness 配置失败');
  }
}

async function onSaveConfig(): Promise<void> {
  if (!cfgForm.value) return;
  savingCfg.value = true;
  try {
    const roleModels: Record<string, string> = {};
    for (const k of ['analyst', 'strategist', 'critic', 'reflector'] as const) {
      if (roleModelsForm[k].trim()) {
        roleModels[k] = roleModelsForm[k].trim();
      }
    }
    const saved = await saveHarnessConfig({ ...cfgForm.value, roleModels });
    cfgForm.value = {
      ...saved,
      slippageStressMultiplier: saved.slippageStressMultiplier ?? 1.5,
      plateauPerturbRatio: saved.plateauPerturbRatio ?? 0.1
    };
    store.harnessConfig = saved;
    ElMessage.success('Harness 门禁与预算配置已持久化（超出安全底线的值已自动校准）');
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '保存配置失败');
  } finally {
    savingCfg.value = false;
  }
}

onMounted(() => {
  void loadConfig();
});
</script>

<style scoped>
.config-pane {
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.cfg-alert {
  margin-bottom: 12px;
}
.cfg-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 4px 16px;
}
.field-wrap {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.floor-hint {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}
.provider-strip {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  margin-bottom: 12px;
  padding: 8px 10px;
  border-radius: 6px;
  background: var(--el-fill-color-lighter);
}
.strip-label {
  font-size: 12px;
  font-weight: 500;
  color: var(--el-text-color-regular);
}
.desc-note {
  margin-left: 8px;
  font-size: 12px;
  color: var(--el-text-color-secondary);
}
@media (max-width: 960px) {
  .cfg-grid {
    grid-template-columns: 1fr;
  }
}
</style>
