<template>
  <el-dialog v-model="visible" :title="ruleId ? '编辑自定义预警' : '新建自定义预警'" width="min(480px, 92vw)"
    :close-on-click-modal="!saving" :close-on-press-escape="!saving">
    <el-form label-position="top" @submit.prevent="save">
      <el-form-item label="品种">
        <el-select v-model="form.symbol" filterable>
          <el-option v-for="symbol in symbols" :key="symbol" :label="symbol" :value="symbol" />
        </el-select>
      </el-form-item>
      <el-form-item label="触发条件">
        <el-select v-model="form.conditionType">
          <el-option v-for="(label, value) in conditions" :key="value" :label="label" :value="value" />
        </el-select>
      </el-form-item>
      <el-form-item v-if="form.conditionType === 'ALPHARSIX_ENTER'" label="目标状态">
        <el-select v-model="form.targetAlpharsix">
          <el-option v-for="(label, value) in ALPHARSIX_CN" :key="value" :label="label" :value="value" />
        </el-select>
      </el-form-item>
      <el-form-item v-else-if="form.conditionType !== 'HALT_EXIT'" label="阈值">
        <el-input-number v-model="form.threshold" :controls="false" />
      </el-form-item>
      <el-form-item v-if="form.conditionType !== 'HALT_EXIT'" label="周期">
        <el-select v-model="form.timeframe">
          <el-option v-for="tf in TFS" :key="tf" :label="tfLabel(tf)" :value="tf" />
        </el-select>
      </el-form-item>
      <el-form-item label="级别">
        <el-select v-model="form.severity">
          <el-option label="高" value="HIGH" />
          <el-option label="中" value="MEDIUM" />
          <el-option label="信息" value="INFO" />
        </el-select>
      </el-form-item>
      <el-form-item label="重复触发冷却（秒）" v-if="!form.oneShot">
        <el-input-number v-model="form.cooldownSec" :min="0" :precision="0" />
      </el-form-item>
      <el-form-item label="备注"><el-input v-model="form.note" maxlength="200" /></el-form-item>
      <el-checkbox v-model="form.oneShot">触发一次后停用</el-checkbox>
      <el-checkbox v-model="form.enabled">启用规则</el-checkbox>
    </el-form>
    <template #footer>
      <el-button :disabled="saving" @click="visible = false">取消</el-button>
      <el-button type="primary" :loading="saving" @click="save">保存</el-button>
    </template>
  </el-dialog>
</template>

<script setup lang="ts">
import { computed, reactive, ref } from 'vue';
import { ElMessage } from 'element-plus';
import { apiRequest, ALPHARSIX_CN, TFS, tfLabel } from '@/api/client';
import { useAlpharsixStore } from '@/stores/alpharsixStore';
import { getErrorMessage } from '@/utils/diagnostics';

const emit = defineEmits<{ saved: [] }>();
const store = useAlpharsixStore();
const visible = ref(false);
const saving = ref(false);
const ruleId = ref('');
const conditions: Record<string, string> = {
  PRICE_ABOVE: '价格达到或高于',
  PRICE_BELOW: '价格达到或低于',
  ALIGNMENT_ABOVE: '共振分达到或高于',
  ALIGNMENT_BELOW: '共振分达到或低于',
  ALPHARSIX_ENTER: '进入指定状态',
  HALT_EXIT: '解除执行熔断'
};
const defaults = {
  symbol: '', conditionType: 'PRICE_ABOVE', threshold: undefined as number | undefined,
  timeframe: 'H1', targetAlpharsix: 'HALT', severity: 'HIGH', note: '',
  oneShot: true, enabled: true, cooldownSec: 300
};
const form = reactive({ ...defaults });
const symbols = computed(() => [...new Set([
  ...store.instruments.map((item) => item.symbol), ...store.activeSymbols, form.symbol
].filter(Boolean))].sort());

function open(rule: Partial<typeof defaults> & { id?: string } = {}) {
  const { id, ...values } = rule;
  ruleId.value = id || '';
  Object.assign(form, defaults, { symbol: store.activeSymbols[0] || symbols.value[0] || '' }, values);
  visible.value = true;
}

async function save() {
  if (saving.value) return;
  if (!form.symbol) {
    ElMessage.warning('请选择品种');
    return;
  }
  saving.value = true;
  try {
    const base = '/alerts/custom';
    await apiRequest(ruleId.value ? base + '/' + encodeURIComponent(ruleId.value) : base,
      ruleId.value ? 'PUT' : 'POST', { ...form, threshold: form.threshold ?? 0 });
    visible.value = false;
    ElMessage.success('预警规则已保存');
    emit('saved');
  } catch (error: unknown) {
    ElMessage.error(getErrorMessage(error));
  } finally {
    saving.value = false;
  }
}

defineExpose({ open });
</script>
