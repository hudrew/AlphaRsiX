<template>
  <el-dialog
    :model-value="open"
    :title="mode === 'create' ? '新增 AI 模型配置档案' : `编辑模型配置：${modelForm.name || modelForm.id}`"
    width="740px"
    destroy-on-close
    @update:model-value="(v: boolean) => $emit('update:open', v)"
  >
    <div class="preset-bar">
      <span class="preset-lbl">快速套用厂商模板：</span>
      <button
        v-for="p in presets"
        :key="p.vendor"
        type="button"
        class="preset-chip"
        :class="{ active: modelForm.vendor === p.vendor }"
        @click="$emit('apply-preset', p)"
      >
        {{ p.label }}
      </button>
    </div>
    <div v-if="activePresetDesc" class="preset-desc">{{ activePresetDesc }}</div>

    <el-form :model="modelForm" label-position="top" size="small" class="form-grid" style="margin-top: 10px">
      <el-form-item label="配置 ID (2~48位小写字母/数字/-/_)" required>
        <el-input
          v-model="modelForm.id"
          :disabled="mode === 'edit'"
          placeholder="例如 deepseek-reasoner / qwen-max"
          class="mono"
        />
      </el-form-item>

      <el-form-item label="显示名称" required>
        <el-input v-model="modelForm.name" placeholder="例如 DeepSeek-R1 盘前强推理" />
      </el-form-item>

      <el-form-item label="接口协议 (protocol)">
        <el-select v-model="modelForm.protocol" style="width: 100%">
          <el-option value="OPENAI_COMPATIBLE" label="OPENAI_COMPATIBLE（OpenAI / DeepSeek / 智谱 / OpenRouter / 中转站）" />
          <el-option value="DASHSCOPE" label="DASHSCOPE（阿里云百炼 / 通义千问兼容模式）" />
          <el-option value="OLLAMA" label="OLLAMA（本地私有化 Ollama 服务）" />
        </el-select>
      </el-form-item>

      <el-form-item label="模型名称 (modelName)" required>
        <div style="display: flex; gap: 6px; width: 100%">
          <el-select
            v-model="modelForm.modelName"
            filterable
            allow-create
            default-first-option
            placeholder="选择或手填模型 ID，如 qwen-plus / deepseek-chat"
            style="flex: 1"
          >
            <el-option v-for="m in candidateModelNames" :key="m" :label="m" :value="m" />
          </el-select>
          <el-button :loading="discovering" @click="$emit('discover')">拉取列表</el-button>
        </div>
      </el-form-item>

      <el-form-item label="接口地址 (Base URL)" required class="span-2">
        <el-input
          v-model="modelForm.baseUrl"
          class="mono"
          placeholder="例如 https://api.deepseek.com/v1 或 http://127.0.0.1:11434"
        />
      </el-form-item>

      <el-form-item v-if="modelForm.protocol === 'OLLAMA'" label="Base URL 环境变量（可选，优先于上方地址）">
        <el-input v-model="modelForm.baseUrlEnv" class="mono" placeholder="OLLAMA_BASE_URL" />
      </el-form-item>

      <el-form-item v-if="modelForm.protocol !== 'OLLAMA'" label="API Key 环境变量名（推荐 Docker 注入）">
        <el-input v-model="modelForm.apiKeyEnv" class="mono" placeholder="例如 DASHSCOPE_API_KEY / DEEPSEEK_API_KEY" />
      </el-form-item>

      <el-form-item v-if="modelForm.protocol !== 'OLLAMA'" label="本地直填 API Key（安全隔离存入 ai-secrets.local.yaml）">
        <el-input
          v-model="secretDraft.apiKeyInput"
          type="password"
          show-password
          autocomplete="new-password"
          :placeholder="secretPlaceholder"
        />
        <div v-if="editingStatus?.apiKeySource === 'LOCAL_SECRET'" class="secret-actions">
          <span class="cell-sub">当前使用本地隔离密钥 <code class="mono">{{ editingStatus.maskedApiKey }}</code></span>
          <el-checkbox v-model="secretDraft.clearExisting" size="small">保存时清空本地密钥</el-checkbox>
        </div>
        <div v-else-if="editingStatus?.apiKeySource === 'ENV'" class="secret-actions">
          <span class="cell-sub">当前已命中环境变量 <code class="mono">{{ modelForm.apiKeyEnv }}</code>（{{ editingStatus.maskedApiKey }}）</span>
        </div>
      </el-form-item>

      <el-form-item label="采样温度 (temperature)">
        <el-input-number v-model="modelForm.temperature" :min="0" :max="2" :step="0.05" :precision="2" style="width: 100%" />
      </el-form-item>

      <el-form-item label="最大输出 Token (maxTokens)">
        <el-input-number v-model="modelForm.maxTokens" :min="128" :max="32768" :step="256" style="width: 100%" />
      </el-form-item>

      <el-form-item label="单模型超时 (ms，0 = 继承全局)">
        <el-input-number v-model="modelForm.timeoutMs" :min="0" :max="120000" :step="500" style="width: 100%" />
      </el-form-item>

      <el-form-item label="结构化输出模式 (responseFormat)">
        <el-select v-model="modelForm.responseFormat" style="width: 100%">
          <el-option value="AUTO" label="AUTO（默认，兼容绝大多数模型）" />
          <el-option value="JSON_OBJECT" label="JSON_OBJECT（强制 JSON 对象，推荐 DeepSeek / GLM）" />
          <el-option value="JSON_SCHEMA" label="JSON_SCHEMA（严格 Schema，推荐原生 OpenAI）" />
          <el-option value="TEXT" label="TEXT（纯文本解析，兼容老旧中转站）" />
        </el-select>
      </el-form-item>

      <el-form-item label="核采样 Top-P（可选）">
        <el-input-number v-model="modelForm.topP" :min="0.05" :max="1" :step="0.05" :precision="2" style="width: 100%" />
      </el-form-item>

      <el-form-item label="启用状态 / 失败重试次数">
        <div style="display: flex; align-items: center; gap: 14px">
          <el-switch v-model="modelForm.enabled" active-text="启用" inactive-text="停用" />
          <el-input-number v-model="modelForm.maxRetries" :min="0" :max="2" style="width: 110px" />
        </div>
      </el-form-item>

      <el-form-item label="备注说明" class="span-2">
        <el-input v-model="modelForm.notes" placeholder="用途说明，例如：用于三盘前瞻长文本综合推演" />
      </el-form-item>
    </el-form>

    <div v-if="draftTestResult" class="test-banner" :class="draftTestResult.ok ? 'ok' : 'err'">
      <div class="test-banner-hdr">
        <b>{{ draftTestResult.ok ? '✓ 连通性测试通过' : '✕ 连通性测试失败' }}</b>
        <span class="mono">{{ draftTestResult.latencyMs }}ms · {{ draftTestResult.endpoint }}</span>
      </div>
      <div v-if="draftTestResult.ok" class="mono test-preview">
        结构化 JSON 检查: {{ draftTestResult.structuredOutputOk ? '通过' : '返回非标准 JSON（建议改 responseFormat=JSON_OBJECT）' }}
        | 回复预览: {{ draftTestResult.replyPreview }}
      </div>
      <div v-else class="test-err-msg">{{ draftTestResult.errorMessage }}</div>
    </div>

    <template #footer>
      <div style="display: flex; justify-content: space-between; width: 100%; align-items: center">
        <el-button type="info" plain :loading="testingDraft" @click="$emit('test-draft')">
          先测连通性
        </el-button>
        <div style="display: flex; gap: 8px">
          <el-button @click="$emit('update:open', false)">取消</el-button>
          <el-button type="primary" :loading="savingModel" @click="$emit('save')">
            保存模型配置
          </el-button>
        </div>
      </div>
    </template>
  </el-dialog>
</template>

<script setup lang="ts">
import type { AiModelProfile, AiModelStatus, AiTestResult, AiVendorPreset } from './types';

defineProps<{
  open: boolean;
  mode: 'create' | 'edit';
  modelForm: AiModelProfile;
  secretDraft: { apiKeyInput: string; clearExisting: boolean };
  presets: AiVendorPreset[];
  activePresetDesc: string;
  candidateModelNames: string[];
  editingStatus: AiModelStatus | null;
  secretPlaceholder: string;
  discovering: boolean;
  testingDraft: boolean;
  savingModel: boolean;
  draftTestResult: AiTestResult | null;
}>();

defineEmits<{
  'update:open': [v: boolean];
  'apply-preset': [preset: AiVendorPreset];
  discover: [];
  'test-draft': [];
  save: [];
}>();
</script>

<style scoped>
.form-grid { display: grid; grid-template-columns: 1fr 1fr; gap: 10px; }
.span-2 { grid-column: span 2; }
.cell-sub { font-size: 11px; color: var(--text-tertiary); margin-top: 2px; }
.preset-bar { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; }
.preset-lbl { font-size: 12px; color: var(--text-secondary); }
.preset-chip { background: var(--bg-subtle); color: var(--text-secondary); border: 1px solid var(--border-hairline); border-radius: 999px; padding: 4px 11px; font-size: 11.5px; cursor: pointer; transition: all 0.14s ease; }
.preset-chip:hover { background: var(--bg-hover); color: var(--text-primary); }
.preset-chip.active { background: var(--apple-blue); color: #ffffff; border-color: transparent; }
.preset-desc { margin-top: 8px; font-size: 11.5px; color: var(--apple-blue); background: var(--tint-blue); border: 1px solid var(--tint-blue-border); border-radius: 9px; padding: 6px 10px; }
.secret-actions { display: flex; justify-content: space-between; align-items: center; gap: 8px; margin-top: 4px; width: 100%; flex-wrap: wrap; }
.test-banner { margin-top: 8px; padding: 10px 13px; border-radius: 10px; font-size: 12px; }
.test-banner.ok { background: var(--tint-green); border: 1px solid var(--tint-green-border); color: var(--apple-green); }
.test-banner.err { background: var(--tint-red); border: 1px solid var(--tint-red-border); color: var(--apple-red); }
.test-banner-hdr { display: flex; justify-content: space-between; gap: 8px; margin-bottom: 4px; flex-wrap: wrap; }
.test-preview { font-size: 11.5px; color: var(--text-primary); word-break: break-all; }
.test-err-msg { font-size: 11.5px; word-break: break-word; }
</style>
