<template>
  <div class="config-pane">
    <!-- Card 1: Managed EA Profiles & L1 Param Bounds -->
    <el-card shadow="never">
      <template #header>
        <div class="card-hdr">
          <span>受管 EA 档案与参数边界（Core 只读哈希锁定 · 零 DLL）</span>
          <el-button size="small" type="primary" :disabled="!isAdmin" @click="openCreateProfile">+ 登记 EA 基线</el-button>
        </div>
      </template>
      <el-table :data="profiles" size="small" stripe empty-text="暂未登记受管 EA，请点击右上角登记外部 .mq5 基线">
        <el-table-column prop="eaName" label="EA 名称" min-width="140" />
        <el-table-column prop="symbol" label="品种" width="85" />
        <el-table-column prop="magicNumber" label="Magic" width="90" />
        <el-table-column label="L1 可调参数" width="105">
          <template #default="{ row }">
            <el-tag size="small" :type="countBounds(row) > 0 ? 'primary' : 'warning'" effect="plain">
              {{ countBounds(row) }} 项
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="Slots 白名单" width="105">
          <template #default="{ row }">
            <span class="mono">{{ row.evolvableSlots?.length ?? 0 }} 个文件</span>
          </template>
        </el-table-column>
        <el-table-column label="Core 锁定哈希" width="135">
          <template #default="{ row }">
            <span class="mono">{{ row.coreManifestSha256.slice(0, 12) }}...</span>
          </template>
        </el-table-column>
        <el-table-column label="当前版本" width="135">
          <template #default="{ row }">
            <el-tag v-if="row.activeVersionId" size="small" type="info" effect="plain" class="mono">
              {{ row.activeVersionId.slice(0, 12) }}
            </el-tag>
            <span v-else class="floor-hint">待固化</span>
          </template>
        </el-table-column>
        <el-table-column prop="status" label="状态" width="90">
          <template #default="{ row }">
            <el-tag size="small" :type="row.status === 'ACTIVE' ? 'success' : 'info'" effect="plain">
              {{ row.status }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="145" fixed="right">
          <template #default="{ row }">
            <el-button link type="info" size="small" @click="openVersionHistory(row)">版本</el-button>
            <el-button link type="primary" size="small" :disabled="!isAdmin" @click="openEditProfile(row)">编辑</el-button>
          </template>
        </el-table-column>
      </el-table>
    </el-card>

    <!-- Card 2: Overfitting Gate Baseline (Hard Floors + Freeze on Campaign Create) -->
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

    <!-- Card 3: AI Model Routing & Budget Circuit Breakers -->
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
            <span class="floor-hint">仅归因诊断调用 LLM；变异/红队/反思当前为确定性引擎</span>
          </div>
        </el-form-item>
      </el-form>
    </el-card>

    <!-- Card 4: Read-only Locked Security & Quant Redlines -->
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

    <!-- Create / Edit EA Profile Dialog -->
    <el-dialog
      v-model="profileDialogVisible"
      :title="profileForm.profileId ? '编辑受管 EA 档案与 L1 参数边界' : '登记受管 EA 基线'"
      width="min(780px, calc(100vw - 24px))"
    >
      <el-form label-width="115px" size="small">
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

        <el-form-item label=".mq5 相对路径">
          <el-input v-model="profileForm.baseMq5Path" placeholder="例如 Core/AlphaRsiMain.mq5（禁止绝对路径或 ..）" />
        </el-form-item>

        <el-form-item label="Core SHA-256 (跨主机)">
          <el-input
            v-model="profileForm.coreManifestSha256"
            placeholder="64 位 SHA-256（跨主机部署请在 MT5 主机执行 alpha_rsi_harness.py --print-core-sha 获取）"
          />
        </el-form-item>

        <el-form-item label="Core 只读底座">
          <div class="core-tags">
            <el-tag v-for="cf in profileForm.coreFiles" :key="cf" size="small" type="info" effect="plain">
              {{ cf }}
            </el-tag>
            <span class="floor-hint">SHA-256 锁定，AI 无权修改</span>
          </div>
        </el-form-item>

        <el-form-item label="Slots 可进化白名单">
          <el-checkbox-group v-model="profileForm.evolvableSlots">
            <el-checkbox v-for="slot in DEFAULT_SLOTS" :key="slot" :value="slot">{{ slot }}</el-checkbox>
          </el-checkbox-group>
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
              <el-button size="small" @click="onParseSet">解析 .set 生成参数边界</el-button>
              <el-button size="small" @click="onAddManualBound">+ 手动添加参数行</el-button>
              <span class="floor-hint">已启用 {{ enabledBoundCount }} / {{ boundRows.length }} 项 L1 参数</span>
            </div>
          </div>
        </el-form-item>

        <el-form-item label="L1 参数边界矩阵">
          <el-table :data="boundRows" size="small" max-height="240" border empty-text="粘贴 .set 后点击「解析」或手动添加参数边界">
            <el-table-column label="启用" width="56" align="center">
              <template #default="{ row }">
                <el-checkbox v-model="row.enabled" />
              </template>
            </el-table-column>
            <el-table-column label="参数名" min-width="155">
              <template #default="{ row }">
                <el-input v-model="row.key" size="small" placeholder="InpParamName" />
              </template>
            </el-table-column>
            <el-table-column label="基线值" width="76">
              <template #default="{ row }">
                <span class="mono">{{ row.baseValue || '-' }}</span>
              </template>
            </el-table-column>
            <el-table-column label="Min" width="96">
              <template #default="{ row }">
                <el-input-number v-model="row.min" size="small" :controls="false" style="width: 100%" />
              </template>
            </el-table-column>
            <el-table-column label="Max" width="96">
              <template #default="{ row }">
                <el-input-number v-model="row.max" size="small" :controls="false" style="width: 100%" />
              </template>
            </el-table-column>
            <el-table-column label="Step" width="84">
              <template #default="{ row }">
                <el-input-number v-model="row.step" size="small" :min="0.0001" :controls="false" style="width: 100%" />
              </template>
            </el-table-column>
            <el-table-column label="整型" width="56" align="center">
              <template #default="{ row }">
                <el-checkbox v-model="row.integer" />
              </template>
            </el-table-column>
            <el-table-column label="" width="56" align="center">
              <template #default="{ $index }">
                <el-button link type="danger" size="small" @click="boundRows.splice($index, 1)">删</el-button>
              </template>
            </el-table-column>
          </el-table>
        </el-form-item>
        <el-form-item v-if="profileForm.profileId" label="不可变版本策略">
          <div class="set-box">
            <el-checkbox v-model="profileForm.createNewVersion">
              保存为不可变新版本（源码 / Core / 参数边界 / 基础 .set 变更且已有历史战役时必须勾选）
            </el-checkbox>
            <el-input
              v-if="profileForm.createNewVersion"
              v-model="profileForm.changeReason"
              placeholder="版本变更说明（例如：更新入场逻辑或扩展参数范围；不重置族级累计试错 N）"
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

    <!-- Immutable Strategy Versions Drawer -->
    <el-drawer
      v-model="versionDrawerVisible"
      :title="`不可变策略版本历史 · ${versionDrawerProfile?.eaName || ''}`"
      size="min(760px, 95vw)"
    >
      <el-alert
        title="每个版本永久只读冻结源码清单与基础 .set；新版本不继承旧版验证成绩，也不重置策略族累计试错 N 或一次性 HOLDOUT 消耗。"
        type="info"
        show-icon
        :closable="false"
        class="cfg-alert"
      />
      <el-table
        v-loading="loadingVersionList"
        :data="versionList"
        size="small"
        stripe
        empty-text="暂无版本记录"
      >
        <el-table-column label="版本" width="70">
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
        <el-table-column prop="versionId" label="Version ID" width="150" />
        <el-table-column label="Manifest SHA" width="125">
          <template #default="{ row }">
            <span class="mono">{{ (row.manifestSha256 || '').slice(0, 12) }}...</span>
          </template>
        </el-table-column>
        <el-table-column label="Base .set SHA" width="125">
          <template #default="{ row }">
            <span class="mono">{{ (row.baseSetSha256 || '').slice(0, 12) }}...</span>
          </template>
        </el-table-column>
        <el-table-column prop="changeReason" label="变更说明" min-width="160" />
      </el-table>
    </el-drawer>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue';
import { ElMessage } from 'element-plus';
import {
  createStrategyVersion,
  fetchEaProfiles,
  fetchHarnessConfig,
  fetchStrategyVersions,
  saveEaProfile,
  saveHarnessConfig
} from '@/api/alphaRsi';
import { useAlphaRsiStore } from '@/stores/alphaRsiStore';
import type { EaProfileRecord, HarnessConfig, StrategyVersionRecord } from '@/types/alphaRsi';
import {
  parseSetToParamBoundRows,
  serializeParamBoundRows,
  type ParamBoundRow
} from '@/utils/alphaRsiSetParser';
import { readTextFileAutoEncoding } from '@/utils/fileEncoding';

const DEFAULT_CORE_FILES = ['Core/FeatureExtractor.mqh', 'Core/FeatureSnapshotLogger.mqh'];
const DEFAULT_SLOTS = ['Slots/AlphaParams.mqh', 'Slots/AlphaEntryFilter.mqh', 'Slots/AlphaExitRule.mqh'];

const store = useAlphaRsiStore();
const isAdmin = computed(() => store.isAdmin);
const profiles = ref<EaProfileRecord[]>([]);
const cfgForm = ref<HarnessConfig | null>(null);
const roleModelsForm = reactive({
  analyst: '',
  strategist: '',
  critic: '',
  reflector: ''
});
const savingCfg = ref(false);
const savingProfile = ref(false);
const profileDialogVisible = ref(false);
const versionDrawerVisible = ref(false);
const loadingVersionList = ref(false);
const versionDrawerProfile = ref<EaProfileRecord | null>(null);
const versionList = ref<StrategyVersionRecord[]>([]);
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
  baseSetContent: '',
  status: 'ACTIVE' as 'ACTIVE' | 'ARCHIVED',
  createNewVersion: false,
  changeReason: ''
});

const configuredProviders = computed(() => store.health?.configuredProviders ?? []);
const enabledBoundCount = computed(() => boundRows.value.filter((r) => r.enabled).length);

function countBounds(row: EaProfileRecord): number {
  return row.paramBounds ? Object.keys(row.paramBounds).length : 0;
}

async function loadAll(): Promise<void> {
  try {
    const [p, c] = await Promise.all([fetchEaProfiles(), fetchHarnessConfig()]);
    profiles.value = p;
    cfgForm.value = {
      ...c,
      slippageStressMultiplier: c.slippageStressMultiplier ?? 1.5,
      plateauPerturbRatio: c.plateauPerturbRatio ?? 0.1
    };
    roleModelsForm.analyst = c.roleModels?.analyst ?? '';
    roleModelsForm.strategist = c.roleModels?.strategist ?? '';
    roleModelsForm.critic = c.roleModels?.critic ?? '';
    roleModelsForm.reflector = c.roleModels?.reflector ?? '';
    store.profiles = p;
    store.harnessConfig = c;
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '加载 Harness 配置失败');
  }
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
  profileForm.baseSetContent = '';
  profileForm.status = 'ACTIVE';
  profileForm.createNewVersion = false;
  profileForm.changeReason = '';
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
  profileForm.baseSetContent = row.baseSetContent || '';
  profileForm.status = row.status === 'ARCHIVED' ? 'ARCHIVED' : 'ACTIVE';
  profileForm.createNewVersion = false;
  profileForm.changeReason = '';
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

async function onSetFileSelected(ev: Event): Promise<void> {
  const input = ev.target as HTMLInputElement;
  const file = input.files?.[0];
  if (!file) return;
  try {
    profileForm.baseSetContent = await readTextFileAutoEncoding(file);
    onParseSet();
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '读取 .set 文件失败');
  } finally {
    input.value = '';
  }
}

function onParseSet(): void {
  if (!profileForm.baseSetContent.trim()) {
    ElMessage.warning('请先粘贴基线 .set 参数文本');
    return;
  }
  const existing = serializeParamBoundRows(boundRows.value).bounds;
  const parsed = parseSetToParamBoundRows(profileForm.baseSetContent, existing);
  if (!parsed.length) {
    ElMessage.warning('未解析出数值型参数，请检查 .set 文本格式（Key=Value）');
    return;
  }
  boundRows.value = parsed;
  ElMessage.success(`已解析 ${parsed.length} 项数值参数，请勾选并核对 Min / Max / Step`);
}

function onAddManualBound(): void {
  boundRows.value.push({
    key: '',
    baseValue: '',
    enabled: true,
    min: 0.1,
    max: 1.0,
    step: 0.05,
    integer: false
  });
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
        coreManifestSha256: profileForm.coreManifestSha256.trim() || undefined
      });
      ElMessage.success(profileForm.profileId ? 'EA 档案与参数边界已更新' : 'EA 基线登记成功');
    }
    profileDialogVisible.value = false;
    await Promise.all([loadAll(), store.refreshHealth()]);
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
  void loadAll();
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
.dlg-two-col {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 0 12px;
}
.core-tags {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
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
@media (max-width: 960px) {
  .cfg-grid,
  .dlg-two-col {
    grid-template-columns: 1fr;
  }
}
</style>
