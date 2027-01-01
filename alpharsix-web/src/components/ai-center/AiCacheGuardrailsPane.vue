<template>
  <el-card shadow="never">
    <template #header>
      <div class="card-hdr">
        <span class="card-hdr-title">缓存、安全护栏与 YAML 源码</span>
        <div style="display: flex; gap: 8px">
          <el-button v-if="rightTab === 'yaml'" size="small" type="primary" :loading="savingYaml" @click="emit('save-yaml')">
            保存 YAML
          </el-button>
          <el-button size="small" type="danger" plain @click="emit('clear-cache')">清空缓存</el-button>
        </div>
      </div>
    </template>

    <el-tabs v-model="rightTab" class="compact-tabs">
      <el-tab-pane label="缓存与护栏" name="guardrails">
        <el-descriptions v-if="meta" :column="1" border size="small">
          <el-descriptions-item label="缓存文件路径"><code class="mono">{{ meta.cachePath }}</code></el-descriptions-item>
          <el-descriptions-item label="已缓存条目数"><b>{{ meta.cacheEntries }}</b> 条（切换模型自动隔离缓存键，二次回测 0 Token）</el-descriptions-item>
          <el-descriptions-item label="缓存占用体积">{{ formatBytes(meta.cacheSizeBytes) }}</el-descriptions-item>
          <el-descriptions-item label="本地隔离密钥文件">
            <code class="mono">{{ meta.secretFilePath }}</code>
            <el-tag :type="meta.secretFileExists ? 'success' : 'info'" size="small" style="margin-left: 8px">
              {{ meta.secretFileExists ? '已存在 (gitignored)' : '未创建（纯环境变量）' }}
            </el-tag>
          </el-descriptions-item>
          <el-descriptions-item label="DashScope 凭据">
            <el-tag :type="meta.dashscopeKeyConfigured ? 'success' : 'info'" size="small" effect="dark">
              {{ meta.dashscopeKeyConfigured ? '已就绪' : '未配置' }}
            </el-tag>
          </el-descriptions-item>
          <el-descriptions-item label="OpenAI / DeepSeek 凭据">
            <el-tag :type="meta.openaiKeyConfigured ? 'success' : 'info'" size="small" effect="dark">
              {{ meta.openaiKeyConfigured ? '已就绪' : '未配置' }}
            </el-tag>
          </el-descriptions-item>
          <el-descriptions-item label="量化级硬护栏">
            <el-tag type="success" size="small" effect="dark">Prompt 时间/绝对价脱敏 + HALT 不可解除锁已激活</el-tag>
          </el-descriptions-item>
        </el-descriptions>
      </el-tab-pane>

      <el-tab-pane label="YAML 源码 (无明文密钥)" name="yaml">
        <div class="yaml-note">
          此文件（<code>config/ai-advisor-default.yaml</code>）仅含模型结构与环境变量名，绝不存储明文 API Key。
        </div>
        <el-input
          :model-value="rawYamlText"
          type="textarea"
          :rows="14"
          class="mono yaml-editor"
          spellcheck="false"
          @update:model-value="emit('update:rawYamlText', $event)"
        />
      </el-tab-pane>
    </el-tabs>
  </el-card>
</template>

<script setup lang="ts">
import { ref } from 'vue';
import { formatBytes } from '@/api/client';
import type { AiConfigResponse } from '@/components/ai-center/types';

defineProps<{
  meta: AiConfigResponse | null;
  rawYamlText: string;
  savingYaml: boolean;
}>();

const emit = defineEmits<{
  (e: 'update:rawYamlText', val: string): void;
  (e: 'save-yaml'): void;
  (e: 'clear-cache'): void;
}>();

const rightTab = ref('guardrails');
</script>

<style scoped>
.yaml-note {
  font-size: 11.5px;
  color: var(--text-secondary);
  margin-bottom: 8px;
}
.yaml-editor :deep(textarea) {
  font-family: "SF Mono", ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
  font-size: 12px;
  line-height: 1.5;
}
</style>
