<template>
  <el-card shadow="never">
    <template #header>
      <div class="card-hdr">
        <span class="card-hdr-title">场景模型路由与触发护栏策略</span>
        <el-button size="small" type="primary" :loading="saving" @click="emit('save')">
          保存策略与路由
        </el-button>
      </div>
    </template>

    <el-form v-if="aiCfg" label-position="top" size="small" class="form-grid">
      <el-form-item label="运行模式 (mode)">
        <el-select v-model="aiCfg.mode" style="width: 100%">
          <el-option value="mock" label="mock — 零外网确定性 StateGraph（默认）" />
          <el-option value="live" label="live — 真实大模型推理（超时自动降级量化）" />
          <el-option value="cache-only" label="cache-only — 仅命中 SHA-256 缓存" />
          <el-option value="off" label="off — 关闭 AI，纯量化基线对照" />
        </el-select>
      </el-form-item>

      <el-form-item label="全局默认超时降级阈值 (ms)">
        <el-input-number v-model="aiCfg.timeoutMs" :min="200" :max="120000" :step="200" style="width: 100%" />
      </el-form-item>

      <el-form-item label="备选降级模型 (Fallback)">
        <el-select v-model="aiCfg.fallbackModelId" clearable placeholder="不启用（失败直接降级量化）" style="width: 100%">
          <el-option label="不启用（失败直接降级纯量化）" value="" />
          <el-option
            v-for="m in enabledModels.filter((x) => x.id !== aiCfg.activeModelId)"
            :key="m.id"
            :value="m.id"
            :label="`${m.name} (${m.modelName})`"
          />
        </el-select>
      </el-form-item>

      <el-form-item label="Prompt 版本号">
        <el-input v-model="aiCfg.promptVersion" class="mono" />
      </el-form-item>

      <el-form-item label="场景 1：行情灰区复核 / K 线按需诊断">
        <el-select v-model="aiCfg.taskRoutes.alpharsixReviewModelId" clearable placeholder="跟随主模型" style="width: 100%">
          <el-option label="跟随主模型 (默认)" value="" />
          <el-option v-for="m in enabledModels" :key="m.id" :value="m.id" :label="`${m.name} (${m.modelName})`" />
        </el-select>
      </el-form-item>

      <el-form-item label="场景 2：财经新闻语义冲击评估">
        <el-select v-model="aiCfg.taskRoutes.newsImpactModelId" clearable placeholder="跟随主模型" style="width: 100%">
          <el-option label="跟随主模型 (默认)" value="" />
          <el-option v-for="m in enabledModels" :key="m.id" :value="m.id" :label="`${m.name} (${m.modelName})`" />
        </el-select>
      </el-form-item>

      <el-form-item label="场景 3：三盘前瞻作战计划（长超时通道，可选强推理模型）">
        <el-select v-model="aiCfg.taskRoutes.sessionBriefingModelId" clearable placeholder="跟随主模型" style="width: 100%">
          <el-option label="跟随主模型 (默认)" value="" />
          <el-option v-for="m in enabledModels" :key="m.id" :value="m.id" :label="`${m.name} (${m.modelName})`" />
        </el-select>
      </el-form-item>

      <el-form-item label="场景 4：MT5 策略回测存档深度诊断与参数建议">
        <el-select v-model="aiCfg.taskRoutes.mt5BacktestReviewModelId" clearable placeholder="跟随主模型" style="width: 100%">
          <el-option label="跟随主模型 (默认)" value="" />
          <el-option v-for="m in enabledModels" :key="m.id" :value="m.id" :label="`${m.name} (${m.modelName})`" />
        </el-select>
      </el-form-item>

      <el-form-item label="高周期收盘自动触发 AI 复核" class="span-2">
        <el-checkbox-group v-model="aiCfg.triggerOnHighTimeframeClose">
          <el-checkbox v-for="tf in ['M5', 'M10', 'M15', 'M30', 'H1', 'H4', 'D1']" :key="tf" :label="tf" :value="tf" />
        </el-checkbox-group>
      </el-form-item>

      <el-form-item label="灰区置信度下限">
        <el-input-number v-model="aiCfg.grayZoneConfidenceMin" :min="0" :max="1" :step="0.02" :precision="2" style="width: 100%" />
      </el-form-item>
      <el-form-item label="灰区置信度上限">
        <el-input-number v-model="aiCfg.grayZoneConfidenceMax" :min="0" :max="1" :step="0.02" :precision="2" style="width: 100%" />
      </el-form-item>

      <el-form-item label="允许灰区假信号否决">
        <el-switch v-model="aiCfg.allowGrayZoneVeto" active-text="启用" inactive-text="仅观察" />
      </el-form-item>
      <el-form-item label="宏观方向冲突触发复核">
        <el-switch v-model="aiCfg.triggerOnMacroConflict" active-text="启用" inactive-text="关闭" />
      </el-form-item>
    </el-form>
  </el-card>
</template>

<script setup lang="ts">
import type { AiConfig, AiModelProfile } from '@/components/ai-center/types';

defineProps<{
  aiCfg: AiConfig | null;
  enabledModels: AiModelProfile[];
  saving: boolean;
}>();

const emit = defineEmits<{
  (e: 'save'): void;
}>();
</script>

<style scoped>
.form-grid {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 10px;
}
.span-2 {
  grid-column: span 2;
}
</style>
