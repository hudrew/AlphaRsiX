<template>
  <!-- Import from Existing MT5 Archive Dialog (Zero EA Code Modification) -->
  <el-dialog
    :model-value="mt5ArchiveDialogVisible"
    title="从已有 MT5 回测存档一键导入归因（免改 EA 源码）"
    width="560px"
    @update:model-value="$emit('update:mt5ArchiveDialogVisible', $event)"
  >
    <el-alert
      title="直接复用「MT5 策略回测」的已存档成交明细，立即生成时段、持仓时长、星期与财经日历距离归因；微结构因子（ATR 分位、5s 波动、点差）需后续嵌入埋点头文件获取。"
      type="info"
      show-icon
      :closable="false"
      style="margin-bottom: 12px"
    />
    <el-form label-width="96px" size="small">
      <el-form-item label="回测存档">
        <el-select
          v-model="archiveImportForm.archiveId"
          :loading="loadingArchives"
          filterable
          style="width: 100%"
          placeholder="选择已有的 MT5 回测存档"
        >
          <el-option
            v-for="a in mt5Archives"
            :key="a.archiveId"
            :label="`${a.name || a.eaName || a.archiveId} (${a.symbol || '--'} · ${a.totalTrades ?? '?'}笔 · PF ${a.profitFactor != null ? a.profitFactor.toFixed(2) : '--'})`"
            :value="a.archiveId"
          />
        </el-select>
      </el-form-item>
      <el-form-item label="数据角色">
        <el-select v-model="archiveImportForm.datasetRole" style="width: 220px">
          <el-option label="TRAIN (训练区)" value="TRAIN" />
          <el-option label="VALID (验证区)" value="VALID" />
          <el-option label="UNASSIGNED (未分配)" value="UNASSIGNED" />
        </el-select>
        <span class="role-hint">物理禁止导入 HOLDOUT 盲测集</span>
      </el-form-item>
      <el-form-item label="Magic 槽位">
        <el-input-number v-model="archiveImportForm.magicNumber" :min="0" :controls="false" style="width: 160px" />
      </el-form-item>
    </el-form>
    <template #footer>
      <el-button size="small" @click="$emit('update:mt5ArchiveDialogVisible', false)">取消</el-button>
      <el-button size="small" type="primary" :loading="importingArchive" @click="$emit('submit-archive-import')">
        确认导入
      </el-button>
    </template>
  </el-dialog>

  <!-- Import CSV / JSONL Dialog -->
  <el-dialog
    :model-value="importDialogVisible"
    title="导入特征快照 (CSV / JSONL)"
    width="620px"
    @update:model-value="$emit('update:importDialogVisible', $event)"
  >
    <el-form label-width="100px" size="small">
      <el-form-item label="运行模式">
        <el-radio-group v-model="importForm.runMode">
          <el-radio-button value="BACKTEST">回测 (BACKTEST)</el-radio-button>
          <el-radio-button value="LIVE">实盘 (LIVE)</el-radio-button>
          <el-radio-button value="DEMO">模拟 (DEMO)</el-radio-button>
        </el-radio-group>
      </el-form-item>
      <el-form-item label="数据角色">
        <el-select v-model="importForm.datasetRole" style="width: 220px">
          <el-option label="TRAIN (训练区)" value="TRAIN" />
          <el-option label="VALID (验证区)" value="VALID" />
          <el-option label="LIVE_OBS (实盘观察)" value="LIVE_OBS" />
          <el-option label="UNASSIGNED (未分配)" value="UNASSIGNED" />
        </el-select>
        <span class="role-hint">物理禁止导入 HOLDOUT 盲测集</span>
      </el-form-item>
      <el-form-item label="来源标识">
        <el-input v-model="importForm.sourceRefId" placeholder="例如 account_12345 或 archive_id" />
      </el-form-item>
      <el-form-item label="快照内容">
        <div style="width: 100%; display: flex; flex-direction: column; gap: 6px">
          <div style="display: flex; align-items: center; gap: 8px">
            <input
              type="file"
              accept=".csv,.jsonl,.txt"
              @change="$emit('snapshot-file-selected', $event)"
            />
            <span class="role-hint">支持自动识别 UTF-8 / UTF-16 LE BOM 文件上传或下方粘贴</span>
          </div>
          <el-input
            v-model="importForm.content"
            type="textarea"
            :rows="8"
            placeholder="粘贴 FeatureSnapshotLogger.mqh 导出的 CSV 或 JSONL 内容..."
          />
        </div>
      </el-form-item>
    </el-form>
    <template #footer>
      <el-button size="small" @click="$emit('update:importDialogVisible', false)">取消</el-button>
      <el-button size="small" type="primary" :loading="importing" @click="$emit('submit-import')">确认导入</el-button>
    </template>
  </el-dialog>
</template>

<script setup lang="ts">
import type { Mt5ArchiveLite } from '@/api/alphaRsi';

export interface AlphaRsiArchiveImportForm {
  archiveId: string;
  datasetRole: 'UNASSIGNED' | 'TRAIN' | 'VALID' | 'LIVE_OBS';
  magicNumber: number | null;
}

export interface AlphaRsiSnapshotImportForm {
  runMode: 'LIVE' | 'DEMO' | 'BACKTEST';
  datasetRole: 'UNASSIGNED' | 'TRAIN' | 'VALID' | 'LIVE_OBS';
  sourceRefId: string;
  content: string;
}

defineProps<{
  mt5ArchiveDialogVisible: boolean;
  loadingArchives: boolean;
  importingArchive: boolean;
  mt5Archives: Mt5ArchiveLite[];
  archiveImportForm: AlphaRsiArchiveImportForm;
  importDialogVisible: boolean;
  importing: boolean;
  importForm: AlphaRsiSnapshotImportForm;
}>();

defineEmits<{
  'update:mt5ArchiveDialogVisible': [value: boolean];
  'update:importDialogVisible': [value: boolean];
  'submit-archive-import': [];
  'snapshot-file-selected': [event: Event];
  'submit-import': [];
}>();
</script>

<style scoped>
.role-hint {
  margin-left: 10px;
  font-size: 11px;
  color: var(--text-tertiary);
}
</style>
