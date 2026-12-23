<template>
  <el-card shadow="never">
    <template #header>
      <div class="card-hdr">
        <span>一次性盲测槽位锁 (HOLDOUT)</span>
        <div class="hdr-actions">
          <el-tag size="small" type="info" effect="plain">
            可用 {{ availableCount }} / 总计 {{ slots.length }}
          </el-tag>
          <el-button size="small" type="primary" plain :disabled="!isAdmin" @click="slotDialogVisible = true">
            登记封存槽位
          </el-button>
        </div>
      </div>
    </template>

    <el-table v-if="slots.length" :data="slots" size="small" stripe>
      <el-table-column prop="holdoutSlotId" label="槽位 ID" width="150" />
      <el-table-column prop="symbol" label="品种" width="85" />
      <el-table-column label="盲测区间 (UTC)" min-width="190">
        <template #default="{ row }">
          {{ fmtDate(row.windowStartUtcMs) }} ~ {{ fmtDate(row.windowEndUtcMs) }}
        </template>
      </el-table-column>
      <el-table-column label="数据指纹" width="140">
        <template #default="{ row }">
          <span class="mono">{{ row.datasetSha256.slice(0, 12) }}...</span>
        </template>
      </el-table-column>
      <el-table-column label="状态" width="110">
        <template #default="{ row }">
          <el-tag size="small" :type="row.status === 'AVAILABLE' ? 'success' : 'danger'">
            {{ row.status }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="consumedByPromotionId" label="消耗候选 ID" min-width="130" />
    </el-table>
    <el-empty v-else description="尚未登记封存的 HOLDOUT 盲测槽位（一次性消耗即废）" />

    <el-dialog v-model="slotDialogVisible" title="登记一次性 HOLDOUT 封存槽位" width="480px">
      <el-form label-width="115px" size="small">
        <el-form-item label="品种">
          <el-input v-model="slotForm.symbol" placeholder="例如 XAUUSD" />
        </el-form-item>
        <el-form-item label="盲测区间 (UTC)">
          <el-date-picker
            v-model="slotForm.range"
            type="daterange"
            value-format="YYYY-MM-DD"
            range-separator="至"
            start-placeholder="开始日期"
            end-placeholder="结束日期"
            style="width: 100%"
          />
        </el-form-item>
        <el-form-item label="数据 SHA-256">
          <el-input v-model="slotForm.datasetSha256" placeholder="64 位十六进制 SHA-256 摘要" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="slotDialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="slotSubmitting" @click="submitRegisterSlot">确认封存</el-button>
      </template>
    </el-dialog>
  </el-card>
</template>

<script setup lang="ts">
import { computed, reactive, ref } from 'vue';
import { ElMessage } from 'element-plus';
import { registerHoldoutSlot } from '@/api/alphaRsi';
import type { HoldoutSlotRecord } from '@/types/alphaRsi';

const props = defineProps<{
  slots: HoldoutSlotRecord[];
  isAdmin: boolean;
}>();

const emit = defineEmits<{
  (e: 'registered'): void;
}>();

const slotDialogVisible = ref(false);
const slotSubmitting = ref(false);
const slotForm = reactive({
  symbol: 'XAUUSD',
  range: null as [string, string] | null,
  datasetSha256: ''
});

const availableCount = computed(() => props.slots.filter((s) => s.status === 'AVAILABLE').length);

function fmtDate(utcMs: number): string {
  return utcMs ? new Date(utcMs).toISOString().slice(0, 10) : '--';
}

async function submitRegisterSlot(): Promise<void> {
  if (!slotForm.symbol.trim() || !slotForm.range || slotForm.range.length !== 2) {
    ElMessage.warning('请填写品种并选择盲测日期区间');
    return;
  }
  const sha = slotForm.datasetSha256.trim().toLowerCase();
  if (!/^[0-9a-f]{64}$/.test(sha)) {
    ElMessage.warning('请输入有效的 64 位 SHA-256 十六进制摘要');
    return;
  }
  const startMs = Date.parse(`${slotForm.range[0]}T00:00:00Z`);
  const endMs = Date.parse(`${slotForm.range[1]}T23:59:59Z`);
  slotSubmitting.value = true;
  try {
    await registerHoldoutSlot({
      symbol: slotForm.symbol.trim().toUpperCase(),
      windowStartUtcMs: startMs,
      windowEndUtcMs: endMs,
      datasetSha256: sha
    });
    slotDialogVisible.value = false;
    slotForm.datasetSha256 = '';
    ElMessage.success('HOLDOUT 封存槽位已登记');
    emit('registered');
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '登记槽位失败');
  } finally {
    slotSubmitting.value = false;
  }
}
</script>

<style scoped>
.card-hdr {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}
.hdr-actions {
  display: flex;
  align-items: center;
  gap: 8px;
}
.mono {
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
}
</style>
