<template>
  <el-drawer
    :model-value="modelValue"
    title="本机 Windows MT5 快速接入指南（零 DLL）"
    size="560px"
    @update:model-value="emit('update:modelValue', $event)"
  >
    <div class="guide-body">
      <el-steps direction="vertical" :active="3" finish-status="success">
        <el-step title="第一步：MT5 允许本机 WebRequest">
          <template #description>
            打开 MT5 → <b>工具 → 选项 → EA 交易</b>，勾选「允许算法交易」和「允许 WebRequest 用于列出的 URL」，添加：
            <div class="copy-line mono">
              <code>{{ snippetData?.allowedUrlEntry || 'http://127.0.0.1:8088' }}</code>
              <el-button size="small" link type="primary" @click="copyText(snippetData?.allowedUrlEntry || 'http://127.0.0.1:8088')">
                复制
              </el-button>
            </div>
          </template>
        </el-step>
        <el-step title="第二步：挂载心跳桥接 EA">
          <template #description>
            将项目中的 <code>scripts/mql5/AlpharsixBridgeEA.mq5</code> 复制到 MT5 的 <code>MQL5/Experts/</code> 编译并拖到任意一张图表。
            默认心跳地址：
            <div class="copy-line mono">
              <code>{{ snippetData?.heartbeatUrl || 'http://127.0.0.1:8088/api/mt5/bridge/heartbeat' }}</code>
              <el-button size="small" link type="primary" @click="copyText(snippetData?.heartbeatUrl || 'http://127.0.0.1:8088/api/mt5/bridge/heartbeat')">
                复制
              </el-button>
            </div>
          </template>
        </el-step>
        <el-step title="第三步：业务 EA (.mq5) 加 3 行开关判断">
          <template #description>
            将 <code>scripts/mql5/AlpharsixSwitchClient.mqh</code> 复制到 MT5 的 <code>MQL5/Include/</code>，并在业务 EA 中加入：
          </template>
        </el-step>
      </el-steps>

      <div class="snippet-header">
        <span>业务 EA 集成代码示例 (.mq5)</span>
        <el-button size="small" type="primary" plain @click="copyText(snippetData?.mql5Snippet || '')">
          一键复制代码
        </el-button>
      </div>
      <pre class="snippet-code mono">{{ snippetData?.mql5Snippet || '加载中...' }}</pre>

      <div v-if="snippetData?.strategyVarList" class="snippet-header" style="margin-top: 14px">
        <span>当前已配置策略对应的 MT5 GlobalVariable 键名</span>
      </div>
      <pre v-if="snippetData?.strategyVarList" class="snippet-code mono">{{ snippetData.strategyVarList }}</pre>
    </div>
  </el-drawer>
</template>

<script setup lang="ts">
import { ElMessage } from 'element-plus';

export interface Mt5SnippetData {
  allowedUrlEntry?: string;
  heartbeatUrl?: string;
  mql5Snippet?: string;
  strategyVarList?: string;
}

defineProps<{
  modelValue: boolean;
  snippetData: Mt5SnippetData | null;
}>();

const emit = defineEmits<{
  (e: 'update:modelValue', value: boolean): void;
}>();

async function copyText(text: string) {
  if (!text) return;
  try {
    await navigator.clipboard.writeText(text);
    ElMessage.success('已复制到剪贴板');
  } catch {
    ElMessage.warning('浏览器限制剪贴板写入，请手动选中复制');
  }
}
</script>

<style scoped>
.guide-body {
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.copy-line {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin-top: 4px;
  padding: 5px 8px;
  border-radius: 6px;
  background: var(--bg-subtle);
  border: 1px solid var(--border-hairline);
}
.snippet-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: 12.5px;
  font-weight: 600;
  color: var(--text-primary);
}
.snippet-code {
  margin: 0;
  padding: 10px 12px;
  border-radius: 8px;
  background: var(--bg-code, var(--bg-subtle));
  border: 1px solid var(--border-hairline);
  font-size: 11.5px;
  line-height: 1.5;
  overflow-x: auto;
  max-height: 280px;
}
</style>
