<template>
  <div class="page-section">
    <!-- TOP SUMMARY STRIP -->
    <div class="ai-kpi-strip" v-if="aiCfg">
      <div class="kpi-tile">
        <div class="kpi-lbl">全局运行模式</div>
        <div class="kpi-val-row">
          <el-tag :type="modeTagType(aiCfg.mode)" effect="dark" size="small" class="mono">
            {{ (aiCfg.mode || 'mock').toUpperCase() }}
          </el-tag>
          <span class="kpi-sub">{{ modeDesc(aiCfg.mode) }}</span>
        </div>
      </div>
      <div class="kpi-tile">
        <div class="kpi-lbl">当前激活主模型</div>
        <div class="kpi-val-row">
          <b class="mono" style="color: var(--text-primary)">{{ activeSummary?.modelName || aiCfg.activeModelId }}</b>
          <el-tag
            :type="activeSummary?.credentialReady ? 'success' : 'warning'"
            size="small"
            effect="dark"
          >
            {{ activeSummary?.credentialReady ? '凭据就绪' : '缺少密钥' }}
          </el-tag>
        </div>
        <div class="kpi-sub">{{ activeSummary?.name || '--' }}</div>
      </div>
      <div class="kpi-tile">
        <div class="kpi-lbl">模型档案库</div>
        <div class="kpi-val-row">
          <b class="mono">{{ readyModelCount }} / {{ (aiCfg.models || []).length }}</b>
          <span class="kpi-sub">已就绪 / 总档案数</span>
        </div>
        <div class="kpi-sub">支持三场景独立路由与备选降级</div>
      </div>
      <div class="kpi-tile">
        <div class="kpi-lbl">SHA-256 确定性缓存</div>
        <div class="kpi-val-row">
          <b class="mono">{{ meta?.cacheEntries ?? 0 }} 条</b>
          <span class="kpi-sub">{{ formatBytes(meta?.cacheSizeBytes || 0) }}</span>
        </div>
        <div class="kpi-sub">Prompt 时间/绝对价脱敏 + HALT 不可解除锁已激活</div>
      </div>
    </div>

    <!-- LEVEL-3 SUB-VIEW TABS (REPLACES 1275-LINE WATERFALL & DEDUPLICATES BRIEFING/NEWS) -->
    <div class="subview-switcher">
      <el-radio-group v-model="activeTab" size="small">
        <el-radio-button value="models">模型与路由</el-radio-button>
        <el-radio-button value="guardrails">缓存与护栏</el-radio-button>
        <el-radio-button value="audit">研判审计 ({{ auditRows.length }})</el-radio-button>
      </el-radio-group>
    </div>

    <!-- LEVEL-3 TAB 1: MODEL PROFILES REGISTRY + SCENARIO ROUTING -->
    <template v-if="activeTab === 'models'">
    <el-card shadow="never">
      <template #header>
        <div class="card-hdr" style="flex-wrap: wrap; gap: 8px">
          <div style="display: flex; align-items: center; gap: 10px; flex-wrap: wrap">
            <span class="card-hdr-title">AI 模型配置中心（Model Profiles）</span>
            <el-tag size="small" type="info" effect="plain" class="mono">
              隔离密钥文件: {{ secretFileShort }}
            </el-tag>
          </div>
          <div style="display: flex; gap: 8px; flex-wrap: wrap">
            <el-button size="small" @click="loadAi" :loading="loading">刷新</el-button>
            <el-button size="small" type="primary" @click="openCreateModel">＋ 新增模型配置</el-button>
          </div>
        </div>
      </template>

      <el-table v-if="aiCfg" :data="aiCfg.models || []" stripe size="small">
        <el-table-column label="模型档案" min-width="200">
          <template #default="{ row }">
            <div class="model-name-cell">
              <div style="display: flex; align-items: center; gap: 6px; flex-wrap: wrap">
                <b style="color: var(--text-primary)">{{ row.name }}</b>
                <el-tag v-if="row.id === aiCfg.activeModelId" type="success" size="small" effect="dark">主模型</el-tag>
                <el-tag v-if="row.id === aiCfg.fallbackModelId" type="warning" size="small" effect="dark">备选降级</el-tag>
                <el-tag v-if="!row.enabled" type="info" size="small">已停用</el-tag>
              </div>
              <div class="mono cell-sub">
                {{ row.id }} · <span class="vendor-pill">{{ row.vendor }}</span>
              </div>
            </div>
          </template>
        </el-table-column>

        <el-table-column label="协议 / 模型名" min-width="180">
          <template #default="{ row }">
            <div class="mono" style="color: var(--text-primary); font-weight: 600">{{ row.modelName }}</div>
            <div class="cell-sub mono">{{ row.protocol }} · {{ row.responseFormat || 'AUTO' }}</div>
          </template>
        </el-table-column>

        <el-table-column label="Endpoint" min-width="210">
          <template #default="{ row }">
            <div class="mono cell-ellipsis" :title="statusOf(row.id)?.resolvedBaseUrl || row.baseUrl">
              {{ statusOf(row.id)?.resolvedBaseUrl || row.baseUrl }}
            </div>
            <div v-if="row.baseUrlEnv" class="cell-sub mono">ENV: {{ row.baseUrlEnv }}</div>
          </template>
        </el-table-column>

        <el-table-column label="凭据状态" min-width="165">
          <template #default="{ row }">
            <el-tag :type="credTagType(statusOf(row.id))" size="small" effect="dark">
              {{ credLabel(statusOf(row.id), row) }}
            </el-tag>
            <div class="cell-sub mono" v-if="statusOf(row.id)?.maskedApiKey">
              {{ statusOf(row.id)?.maskedApiKey }}
            </div>
            <div class="cell-sub mono" v-else-if="row.apiKeyEnv">
              ENV: {{ row.apiKeyEnv }}
            </div>
          </template>
        </el-table-column>

        <el-table-column label="推理参数" width="150">
          <template #default="{ row }">
            <div class="mono" style="font-size: 11.5px; color: var(--text-secondary)">
              T={{ row.temperature }} · Max={{ row.maxTokens || 1024 }}
            </div>
            <div class="cell-sub mono">
              超时: {{ row.timeoutMs > 0 ? `${row.timeoutMs}ms` : `${aiCfg.timeoutMs}ms(继承)` }}
            </div>
          </template>
        </el-table-column>

        <el-table-column label="连通性探活" width="145">
          <template #default="{ row }">
            <template v-if="testResults[row.id]">
              <el-tooltip
                :content="testResults[row.id].ok ? `响应: ${testResults[row.id].replyPreview}` : testResults[row.id].errorMessage"
                placement="top"
              >
                <el-tag
                  :type="testResults[row.id].ok ? 'success' : 'danger'"
                  size="small"
                  effect="dark"
                  class="mono"
                >
                  {{ testResults[row.id].ok ? `OK · ${testResults[row.id].latencyMs}ms` : '连接失败' }}
                </el-tag>
              </el-tooltip>
              <div v-if="testResults[row.id].ok" class="cell-sub mono">
                JSON: {{ testResults[row.id].structuredOutputOk ? '✓ 通过' : '纯文本' }}
              </div>
            </template>
            <span v-else class="cell-sub">未测试</span>
          </template>
        </el-table-column>

        <el-table-column label="操作" width="240" fixed="right">
          <template #default="{ row }">
            <div class="op-btns">
              <el-button
                v-if="row.id !== aiCfg.activeModelId"
                size="small"
                type="success"
                plain
                :loading="activatingId === row.id"
                @click="activateModel(row.id)"
              >
                设为默认
              </el-button>
              <el-button
                size="small"
                type="primary"
                plain
                :loading="testingId === row.id"
                @click="testSavedModel(row)"
              >
                测试
              </el-button>
              <el-button size="small" @click="openEditModel(row)">编辑</el-button>
              <el-button size="small" link @click="duplicateModel(row)">复制</el-button>
              <el-button
                size="small"
                type="danger"
                link
                :disabled="(aiCfg.models || []).length <= 1"
                @click="deleteModel(row)"
              >
                删除
              </el-button>
            </div>
          </template>
        </el-table-column>
      </el-table>
    </el-card>

    <!-- ROUTING & POLICY -->
    <AiRoutingPolicyCard
      :ai-cfg="aiCfg"
      :enabled-models="enabledModels"
      :saving="saving"
      @save="saveGlobalPolicy"
    />
    </template>

    <!-- LEVEL-3 TAB 2: CACHE, GUARDRAILS & SECRET-FREE YAML -->
    <AiCacheGuardrailsPane
      v-else-if="activeTab === 'guardrails'"
      v-model:raw-yaml-text="rawYamlText"
      :meta="meta"
      :saving-yaml="savingYaml"
      @save-yaml="saveRawYaml"
      @clear-cache="clearCache"
    />

    <!-- LEVEL-3 TAB 3: COGNITION AUDIT TABLE + F5 ATTRIBUTION & RAG ARCHETYPES -->
    <AiAuditAttributionPane
      v-else
      v-model:sym-filter="symFilter"
      v-model:veto-filter="vetoFilter"
      :audit-rows="auditRows"
      :active-symbols="store.activeSymbols"
      :ai-attribution="aiAttribution"
      :rag-state="ragState"
      :rebuilding-rag="rebuildingRag"
      @rebuild-rag="rebuildRagNow"
      @refresh-analytics="loadF5Analytics"
    />

    <!-- MODAL: ADD / EDIT MODEL PROFILE -->
    <AiModelProfileDialog
      v-model:open="dialogOpen"
      :mode="dialogMode"
      :model-form="modelForm"
      :secret-draft="secretDraft"
      :presets="presets"
      :active-preset-desc="activePresetDesc"
      :candidate-model-names="candidateModelNames"
      :editing-status="editingStatus"
      :secret-placeholder="secretPlaceholder"
      :discovering="discovering"
      :testing-draft="testingDraft"
      :saving-model="savingModel"
      :draft-test-result="draftTestResult"
      @apply-preset="applyPreset"
      @discover="discoverModels"
      @test-draft="testDraftModel"
      @save="saveModelFromDialog"
    />
  </div>
</template>

<script setup lang="ts">
import { reportClientIssue } from '@/utils/diagnostics';
import { ref, reactive, computed, onMounted } from 'vue';
import { ElMessage, ElMessageBox } from 'element-plus';
import { useAlpharsixStore } from '@/stores/alpharsixStore';
import { apiRequest, formatBytes } from '@/api/client';
import { useUrlTab } from '@/composables/useUrlTab';
import AiAuditAttributionPane from '@/components/ai-center/AiAuditAttributionPane.vue';
import AiCacheGuardrailsPane from '@/components/ai-center/AiCacheGuardrailsPane.vue';
import AiModelProfileDialog from '@/components/ai-center/AiModelProfileDialog.vue';
import AiRoutingPolicyCard from '@/components/ai-center/AiRoutingPolicyCard.vue';
import type {
  AiAttributionStats,
  AiAuditRow,
  AiConfig,
  AiConfigResponse,
  AiModelProfile,
  AiModelStatus,
  AiTestResult,
  AiVendorPreset,
  RagState
} from '@/components/ai-center/types';

function errMsg(e: unknown): string {
  return e instanceof Error ? e.message : String(e);
}

const store = useAlpharsixStore();
const { activeTab } = useUrlTab(['models', 'guardrails', 'audit'] as const, 'models');
const loading = ref(false);
const saving = ref(false);
const savingYaml = ref(false);
const aiCfg = ref<AiConfig | null>(null);
const meta = ref<AiConfigResponse | null>(null);
const rawYamlText = ref('');

const symFilter = ref('ALL');
const vetoFilter = ref('ALL');

const activatingId = ref('');
const testingId = ref('');
const testResults = reactive<Record<string, AiTestResult>>({});

// Dialog state
const dialogOpen = ref(false);
const dialogMode = ref<'create' | 'edit'>('create');
const savingModel = ref(false);
const testingDraft = ref(false);
const discovering = ref(false);
const discoveredModels = ref<string[]>([]);
const draftTestResult = ref<AiTestResult | null>(null);

const modelForm = reactive<AiModelProfile>({
  id: '',
  name: '',
  protocol: 'OPENAI_COMPATIBLE',
  vendor: 'deepseek',
  enabled: true,
  modelName: '',
  baseUrl: '',
  baseUrlEnv: '',
  apiKeyEnv: '',
  temperature: 0.1,
  topP: undefined,
  maxTokens: 1024,
  timeoutMs: 0,
  maxRetries: 0,
  responseFormat: 'AUTO',
  notes: ''
});

const secretDraft = reactive({
  apiKeyInput: '',
  clearExisting: false
});

const presets = computed<AiVendorPreset[]>(() => meta.value?.presets || []);

const statusMap = computed<Record<string, AiModelStatus>>(() => {
  const m: Record<string, AiModelStatus> = {};
  for (const st of meta.value?.modelStatuses || []) {
    m[st.id] = st;
  }
  return m;
});

function statusOf(id: string): AiModelStatus | undefined {
  return statusMap.value[id];
}

const activeSummary = computed(() => meta.value?.activeModelSummary || null);

const enabledModels = computed(() => (aiCfg.value?.models || []).filter((m) => m.enabled));

const readyModelCount = computed(() =>
  (meta.value?.modelStatuses || []).filter((s) => s.credentialReady).length
);

const secretFileShort = computed(() => {
  const p = String(meta.value?.secretFilePath || 'config/ai-secrets.local.yaml');
  return p.length > 36 ? '...' + p.slice(-34) : p;
});

const editingStatus = computed<AiModelStatus | null>(() =>
  dialogMode.value === 'edit' ? (statusOf(modelForm.id) ?? null) : null
);

const activePresetDesc = computed(() => {
  const found = presets.value.find((p) => p.vendor === modelForm.vendor);
  return found?.description || '';
});

const candidateModelNames = computed(() => {
  const set = new Set<string>();
  if (modelForm.modelName) set.add(modelForm.modelName);
  for (const m of discoveredModels.value) set.add(m);
  const preset = presets.value.find((p) => p.vendor === modelForm.vendor);
  for (const m of preset?.suggestedModels || []) set.add(m);
  return Array.from(set);
});

const secretPlaceholder = computed(() => {
  if (editingStatus.value?.apiKeySource === 'LOCAL_SECRET') {
    return `已存本地密钥 (${editingStatus.value.maskedApiKey})，留空保持不变`;
  }
  if (editingStatus.value?.apiKeySource === 'ENV') {
    return `已从环境变量读取 (${editingStatus.value.maskedApiKey})，录入则覆盖`;
  }
  return '可选直填 sk-...（不写入共享 YAML，留空则读环境变量）';
});

function modeTagType(mode: string): 'success' | 'primary' | 'warning' | 'info' {
  if (mode === 'live') return 'success';
  if (mode === 'mock') return 'primary';
  if (mode === 'cache-only') return 'warning';
  return 'info';
}

function modeDesc(mode: string): string {
  if (mode === 'live') return '实时大模型推理';
  if (mode === 'mock') return '离线确定性图引擎';
  if (mode === 'cache-only') return '仅缓存回放';
  return '纯量化对照';
}

function credTagType(st?: AiModelStatus): 'info' | 'success' | 'primary' | 'warning' {
  if (!st) return 'info';
  if (st.apiKeySource === 'LOCAL_SECRET' || st.apiKeySource === 'ENV') return 'success';
  if (st.apiKeySource === 'OPTIONAL') return 'primary';
  return 'warning';
}

function credLabel(st: AiModelStatus | undefined, row: AiModelProfile): string {
  if (!st) return '未知';
  if (st.apiKeySource === 'LOCAL_SECRET') return '本地隔离密钥';
  if (st.apiKeySource === 'ENV') return '环境变量就绪';
  if (st.apiKeySource === 'OPTIONAL') return '免密钥 (Ollama)';
  return row.protocol === 'OLLAMA' ? '免密钥' : '未配置密钥';
}

function applyResponse(res: AiConfigResponse) {
  meta.value = res;
  const cfg = res.config;
  if (!cfg.taskRoutes) {
    cfg.taskRoutes = { alpharsixReviewModelId: '', newsImpactModelId: '', sessionBriefingModelId: '', mt5BacktestReviewModelId: '' };
  }
  if (!Array.isArray(cfg.triggerOnHighTimeframeClose)) {
    cfg.triggerOnHighTimeframeClose = ['M15', 'M30', 'H1', 'H4', 'D1'];
  }
  aiCfg.value = cfg;
  rawYamlText.value = res.rawYaml || '';
}

async function loadAi() {
  loading.value = true;
  try {
    const res = await apiRequest<AiConfigResponse>('/config/ai');
    applyResponse(res);
  } catch (e: unknown) {
    ElMessage.error(`加载 AI 配置失败: ${errMsg(e)}`);
  } finally {
    loading.value = false;
  }
}

function resetModelForm(src?: Partial<AiModelProfile>) {
  modelForm.id = src?.id || '';
  modelForm.name = src?.name || '';
  modelForm.protocol = src?.protocol || 'OPENAI_COMPATIBLE';
  modelForm.vendor = src?.vendor || 'deepseek';
  modelForm.enabled = src?.enabled !== false;
  modelForm.modelName = src?.modelName || '';
  modelForm.baseUrl = src?.baseUrl || '';
  modelForm.baseUrlEnv = src?.baseUrlEnv || '';
  modelForm.apiKeyEnv = src?.apiKeyEnv || '';
  modelForm.temperature = src?.temperature ?? 0.1;
  modelForm.topP = src?.topP ?? undefined;
  modelForm.maxTokens = src?.maxTokens ?? 1024;
  modelForm.timeoutMs = src?.timeoutMs ?? 0;
  modelForm.maxRetries = src?.maxRetries ?? 0;
  modelForm.responseFormat = src?.responseFormat || 'AUTO';
  modelForm.notes = src?.notes || '';
  secretDraft.apiKeyInput = '';
  secretDraft.clearExisting = false;
  discoveredModels.value = [];
  draftTestResult.value = null;
}

function openCreateModel() {
  dialogMode.value = 'create';
  resetModelForm();
  const defPreset = presets.value.find((p) => p.vendor === 'deepseek') || presets.value[0];
  if (defPreset) applyPreset(defPreset);
  dialogOpen.value = true;
}

function openEditModel(row: AiModelProfile) {
  dialogMode.value = 'edit';
  resetModelForm(row);
  dialogOpen.value = true;
}

function duplicateModel(row: AiModelProfile) {
  dialogMode.value = 'create';
  resetModelForm({
    ...row,
    id: suggestUniqueId(`${row.id}-copy`),
    name: `${row.name} (副本)`
  });
  dialogOpen.value = true;
}

function suggestUniqueId(base: string) {
  const clean = base.toLowerCase().replace(/[^a-z0-9_-]+/g, '-').replace(/^-+|-+$/g, '').slice(0, 40) || 'model';
  const existing = new Set((aiCfg.value?.models || []).map((m) => m.id));
  if (!existing.has(clean)) return clean;
  let i = 2;
  while (existing.has(`${clean}-${i}`)) i++;
  return `${clean}-${i}`;
}

function applyPreset(preset: AiVendorPreset) {
  modelForm.vendor = preset.vendor;
  modelForm.protocol = preset.protocol;
  modelForm.baseUrl = preset.defaultBaseUrl;
  modelForm.baseUrlEnv = preset.defaultBaseUrlEnv || '';
  modelForm.apiKeyEnv = preset.defaultApiKeyEnv || '';
  modelForm.responseFormat = preset.defaultResponseFormat || 'AUTO';
  const firstModel = (preset.suggestedModels || [])[0] || '';
  if (dialogMode.value === 'create') {
    modelForm.modelName = firstModel;
    modelForm.id = suggestUniqueId(firstModel ? `${preset.vendor}-${firstModel}` : `${preset.vendor}-custom`);
    modelForm.name = firstModel ? `${preset.label} · ${firstModel}` : preset.label;
  } else if (!modelForm.modelName && firstModel) {
    modelForm.modelName = firstModel;
  }
  discoveredModels.value = [];
  draftTestResult.value = null;
}

async function discoverModels() {
  if (!modelForm.baseUrl && !modelForm.baseUrlEnv) {
    ElMessage.warning('请先填写 Base URL');
    return;
  }
  discovering.value = true;
  try {
    const res = await apiRequest<{ ok: boolean; models?: string[]; latencyMs?: number; errorMessage?: string }>(
      '/ai/models/discover',
      'POST',
      {
        modelId: dialogMode.value === 'edit' ? modelForm.id : '',
        protocol: modelForm.protocol,
        baseUrl: modelForm.baseUrl,
        baseUrlEnv: modelForm.baseUrlEnv,
        apiKeyEnv: modelForm.apiKeyEnv,
        apiKeyInput: secretDraft.apiKeyInput
      }
    );
    if (res.ok) {
      discoveredModels.value = res.models || [];
      ElMessage.success(`成功拉取 ${discoveredModels.value.length} 个可用模型 (${res.latencyMs}ms)`);
      if (!modelForm.modelName && discoveredModels.value.length > 0) {
        modelForm.modelName = discoveredModels.value[0];
      }
    } else {
      ElMessage.warning(`拉取模型列表失败: ${res.errorMessage}`);
    }
  } catch (e: unknown) {
    ElMessage.error(`拉取失败: ${errMsg(e)}`);
  } finally {
    discovering.value = false;
  }
}

async function testDraftModel() {
  testingDraft.value = true;
  draftTestResult.value = null;
  try {
    const profilePayload = {
      ...modelForm,
      id: modelForm.id || 'draft-probe',
      topP: modelForm.topP || null
    };
    const res = await apiRequest<AiTestResult>('/ai/models/test', 'POST', {
      profile: profilePayload,
      apiKeyInput: secretDraft.apiKeyInput
    });
    draftTestResult.value = res;
    if (modelForm.id) {
      testResults[modelForm.id] = res;
    }
    if (res.ok) {
      ElMessage.success(`模型连通正常 (${res.latencyMs}ms)`);
    } else {
      ElMessage.warning(`连通性检查未通过: ${res.errorMessage}`);
    }
  } catch (e: unknown) {
    ElMessage.error(`连通性测试异常: ${errMsg(e)}`);
  } finally {
    testingDraft.value = false;
  }
}

async function testSavedModel(row: AiModelProfile) {
  testingId.value = row.id;
  try {
    const res = await apiRequest<AiTestResult>('/ai/models/test', 'POST', { modelId: row.id });
    testResults[row.id] = res;
    if (res.ok) {
      ElMessage.success(`${row.name} 连通正常 (${res.latencyMs}ms)`);
    } else {
      ElMessage.warning(`${row.name} 测试失败: ${res.errorMessage}`);
    }
  } catch (e: unknown) {
    ElMessage.error(`测试异常: ${errMsg(e)}`);
  } finally {
    testingId.value = '';
  }
}

async function saveModelFromDialog() {
  if (!modelForm.id?.trim() || !modelForm.modelName?.trim() || !modelForm.baseUrl?.trim()) {
    ElMessage.warning('请完整填写配置 ID、模型名称与 Base URL');
    return;
  }
  if (!aiCfg.value) return;
  savingModel.value = true;
  try {
    const clonedCfg: AiConfig = JSON.parse(JSON.stringify(aiCfg.value));
    const list: AiModelProfile[] = clonedCfg.models || [];
    const entry: AiModelProfile = {
      ...modelForm,
      id: modelForm.id.trim().toLowerCase(),
      topP: modelForm.topP ? Number(modelForm.topP) : null
    };
    const idx = list.findIndex((m) => m.id === entry.id);
    if (dialogMode.value === 'create') {
      if (idx >= 0) {
        ElMessage.error(`配置 ID "${entry.id}" 已存在，请更换其他 ID`);
        return;
      }
      list.push(entry);
    } else {
      if (idx >= 0) list[idx] = entry;
      else list.push(entry);
    }
    clonedCfg.models = list;

    const secretUpdates: Record<string, string> = {};
    const clearSecretIds: string[] = [];
    if (secretDraft.apiKeyInput && secretDraft.apiKeyInput.trim()) {
      secretUpdates[entry.id] = secretDraft.apiKeyInput.trim();
    } else if (secretDraft.clearExisting) {
      clearSecretIds.push(entry.id);
    }

    const res = await apiRequest<AiConfigResponse>('/config/ai', 'PUT', {
      config: clonedCfg,
      secretUpdates,
      clearSecretIds
    });
    applyResponse(res);
    dialogOpen.value = false;
    ElMessage.success(`模型配置「${entry.name}」已保存`);
    await store.refreshSystemStatus();
  } catch (e: unknown) {
    ElMessage.error(`保存模型失败: ${errMsg(e)}`);
  } finally {
    savingModel.value = false;
  }
}

async function activateModel(modelId: string) {
  activatingId.value = modelId;
  try {
    const res = await apiRequest<AiConfigResponse>('/ai/models/activate', 'POST', { modelId, target: 'ACTIVE' });
    applyResponse(res);
    ElMessage.success(`已切换默认主模型为 ${modelId}`);
    await store.refreshSystemStatus();
  } catch (e: unknown) {
    ElMessage.error(`切换失败: ${errMsg(e)}`);
  } finally {
    activatingId.value = '';
  }
}

async function deleteModel(row: AiModelProfile) {
  if (!aiCfg.value) return;
  try {
    await ElMessageBox.confirm(
      `确认删除模型配置「${row.name}」(${row.id})？关联的本地隔离密钥也将同步清除。`,
      '删除模型配置',
      { type: 'warning' }
    );
    const clonedCfg: AiConfig = JSON.parse(JSON.stringify(aiCfg.value));
    clonedCfg.models = (clonedCfg.models || []).filter((m) => m.id !== row.id);
    const res = await apiRequest<AiConfigResponse>('/config/ai', 'PUT', {
      config: clonedCfg,
      clearSecretIds: [row.id]
    });
    applyResponse(res);
    ElMessage.success(`已删除模型配置 ${row.id}`);
    await store.refreshSystemStatus();
  } catch (e: unknown) {
    if (e !== 'cancel') ElMessage.error(`删除失败: ${errMsg(e)}`);
  }
}

async function saveGlobalPolicy() {
  saving.value = true;
  try {
    const res = await apiRequest<AiConfigResponse>('/config/ai', 'PUT', { config: aiCfg.value });
    applyResponse(res);
    ElMessage.success('AI 策略与场景路由已保存至 config/ai-advisor-default.yaml');
    await store.refreshSystemStatus();
  } catch (e: unknown) {
    ElMessage.error(`保存失败: ${errMsg(e)}`);
  } finally {
    saving.value = false;
  }
}

async function saveRawYaml() {
  savingYaml.value = true;
  try {
    const res = await apiRequest<AiConfigResponse>('/config/ai', 'PUT', { rawYaml: rawYamlText.value });
    applyResponse(res);
    ElMessage.success('YAML 配置校验通过并已原子落盘');
    await store.refreshSystemStatus();
  } catch (e: unknown) {
    ElMessage.error(`YAML 保存失败: ${errMsg(e)}`);
  } finally {
    savingYaml.value = false;
  }
}

async function clearCache() {
  try {
    await ElMessageBox.confirm('确认清空本地 SHA-256 AI 确定性缓存文件？', '清理确认', { type: 'warning' });
    await apiRequest('/ai/cache', 'DELETE');
    ElMessage.success('已清空 SHA-256 AI 缓存');
    await loadAi();
    await store.refreshSystemStatus();
  } catch (e: unknown) {
    if (e !== 'cancel') ElMessage.error(errMsg(e));
  }
}

const auditRows = computed<AiAuditRow[]>(() => {
  let rows: AiAuditRow[] = [];
  for (const [sym, list] of Object.entries(store.allAiAssessments)) {
    if (symFilter.value === 'ALL' || symFilter.value === sym) {
      rows = rows.concat(list as unknown as AiAuditRow[]);
    }
  }
  if (vetoFilter.value === 'VETO') rows = rows.filter((r) => r.vetoRecommended);
  if (vetoFilter.value === 'AGREE') rows = rows.filter((r) => r.agreeWithQuant);
  return rows.sort((a, b) => b.utcTimestampMs - a.utcTimestampMs);
});

const aiAttribution = ref<AiAttributionStats | null>(null);
const ragState = ref<RagState>({ totalCount: 0, empiricalCount: 0, archetypes: [] });
const rebuildingRag = ref(false);

async function rebuildRagNow() {
  rebuildingRag.value = true;
  try {
    const res = await apiRequest<RagState>('/ai/rag/rebuild', 'POST', {});
    ragState.value = res;
    ElMessage.success(`IS 实证 RAG 重建完成：共提取 ${res.builtCount || 0} 条实证原型（零 OOS 泄露）`);
  } catch (e: unknown) {
    ElMessage.error(`重建失败: ${errMsg(e)}`);
  } finally {
    rebuildingRag.value = false;
  }
}

async function loadF5Analytics() {
  try {
    const [attrRes, ragRes] = await Promise.all([
      apiRequest<{ attribution?: AiAttributionStats }>('/ai/attribution').catch(() => null),
      apiRequest<RagState>('/ai/rag').catch(() => null)
    ]);
    aiAttribution.value = attrRes?.attribution || null;
    if (ragRes) ragState.value = ragRes;
  } catch (err: unknown) {
    reportClientIssue('AiCenterView:loadF5Analytics', err);
  }
}

onMounted(() => {
  loadAi();
  loadF5Analytics();
});
</script>

<style scoped>
.ai-kpi-strip {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(220px, 1fr));
  gap: 12px;
}
.kpi-tile {
  background: var(--bg-card);
  border: 1px solid var(--border-hairline);
  border-radius: var(--radius-card);
  box-shadow: var(--shadow-card);
  padding: 14px 16px;
  display: flex;
  flex-direction: column;
  gap: 5px;
}
.kpi-lbl { font-size: 11.5px; color: var(--text-secondary); font-weight: 500; }
.kpi-val-row { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; font-size: 14px; color: var(--text-primary); }
.kpi-sub { font-size: 11px; color: var(--text-tertiary); }

.model-name-cell { display: flex; flex-direction: column; gap: 2px; }
.cell-sub { font-size: 11px; color: var(--text-tertiary); margin-top: 2px; }
.cell-ellipsis { max-width: 240px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; font-size: 11.5px; color: var(--text-secondary); }
.vendor-pill { color: var(--apple-blue); }
.op-btns { display: flex; align-items: center; gap: 4px; flex-wrap: wrap; }
</style>
