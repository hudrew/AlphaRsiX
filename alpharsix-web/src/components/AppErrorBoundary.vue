<template>
  <div v-if="capturedError" class="error-boundary-panel" role="alert">
    <el-card shadow="never" class="error-boundary-card">
      <div class="error-boundary-title">当前页面模块渲染异常</div>
      <div class="error-boundary-desc">
        已隔离本次视图错误，不会影响其他功能菜单或后端运行状态。你可以点击重试重新挂载当前视图，或切换至其他页面。
      </div>
      <div class="error-boundary-detail mono">{{ capturedError.message }}</div>
      <div class="error-boundary-actions">
        <el-button size="small" type="primary" @click="resetBoundary">重试加载当前视图</el-button>
      </div>
    </el-card>
  </div>
  <slot v-else />
</template>

<script setup lang="ts">
import { onErrorCaptured, ref, watch } from 'vue';
import { reportClientIssue } from '@/utils/diagnostics';

const props = defineProps<{
  resetKey?: string | number;
}>();

const capturedError = ref<Error | null>(null);

watch(
  () => props.resetKey,
  () => {
    capturedError.value = null;
  }
);

onErrorCaptured((err, _instance, info) => {
  const normalized = err instanceof Error ? err : new Error(String(err));
  capturedError.value = normalized;
  reportClientIssue('AppErrorBoundary', normalized, { info, resetKey: props.resetKey });
  return false;
});

function resetBoundary(): void {
  capturedError.value = null;
}
</script>

<style scoped>
.error-boundary-panel {
  padding: 20px 0;
}
.error-boundary-card {
  border-left: 3px solid #ef4444;
}
.error-boundary-title {
  font-size: 15px;
  font-weight: 600;
  color: var(--text-primary);
  margin-bottom: 6px;
}
.error-boundary-desc {
  font-size: 12.5px;
  color: var(--text-secondary);
  line-height: 1.55;
  margin-bottom: 10px;
}
.error-boundary-detail {
  font-size: 12px;
  color: #ef4444;
  background: rgba(239, 68, 68, 0.08);
  padding: 8px 10px;
  border-radius: 6px;
  margin-bottom: 12px;
  word-break: break-word;
}
.error-boundary-actions {
  display: flex;
  justify-content: flex-start;
}
</style>
