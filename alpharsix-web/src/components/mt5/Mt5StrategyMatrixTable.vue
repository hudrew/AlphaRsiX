<template>
  <el-table
    :data="strategies"
    stripe
    size="small"
    height="100%"
    class="mt5-dense-table"
    empty-text="尚未配置 MT5 策略映射，请点击右上角「+ 新增映射」"
  >
    <el-table-column label="策略 / Magic" min-width="175">
      <template #default="{ row }">
        <div class="strat-name-cell">
          <div class="strat-title">{{ row.name }}</div>
          <div class="strat-sub mono">
            #{{ row.magicNumber }} · <code>{{ row.globalVarKey }}</code>
          </div>
        </div>
      </template>
    </el-table-column>

    <el-table-column label="品种与行情状态" min-width="180">
      <template #default="{ row }">
        <div class="sym-alpharsix-cell">
          <div class="sym-badge-row">
            <b class="mono">{{ row.symbol }}</b>
            <el-tag v-if="row.haltAutoPause" size="small" effect="plain" type="warning">HALT护盾</el-tag>
          </div>
          <div class="alpharsix-mini-list">
            <template v-for="tf in ['MICRO', 'M15', 'H1']" :key="tf">
              <span
                v-if="row.symbolAlpharsixs && row.symbolAlpharsixs[tf]"
                class="alpharsix-mini-pill"
                :class="`reg-tag-${row.symbolAlpharsixs[tf].alpharsix}`"
              >
                {{ tfLabel(tf) }} {{ ALPHARSIX_CN[row.symbolAlpharsixs[tf].alpharsix] || row.symbolAlpharsixs[tf].alpharsix }}
                {{ DIR_ICON[row.symbolAlpharsixs[tf].direction] || '' }}
              </span>
            </template>
          </div>
        </div>
      </template>
    </el-table-column>

    <el-table-column label="期望模式" min-width="255">
      <template #default="{ row }">
        <el-radio-group
          :model-value="row.desiredMode"
          size="small"
          :disabled="switchingId === row.strategyId"
          @change="(val: string | number | boolean | undefined) => $emit('switch-mode', row, String(val))"
        >
          <el-radio-button value="ON">开启</el-radio-button>
          <el-radio-button value="PAUSE_NEW">只平</el-radio-button>
          <el-radio-button value="OFF">关闭</el-radio-button>
          <el-radio-button value="AUTO_ALPHARSIX">联动</el-radio-button>
        </el-radio-group>
        <div v-if="row.desiredMode === 'AUTO_ALPHARSIX'" class="auto-alpharsix-hint mono">
          {{ tfLabel(row.alpharsixTimeframe) }} ∈ {{ (row.allowedAlpharsixs || []).map((r: string) => ALPHARSIX_CN[r] || r).join('/') }}
        </div>
      </template>
    </el-table-column>

    <el-table-column label="生效态 / MT5 确认" min-width="165">
      <template #default="{ row }">
        <div class="eff-cell">
          <div class="eff-row">
            <el-tag :type="modeTagType(row.effectiveMode)" size="small" effect="dark">
              {{ modeLabel(row.effectiveMode) }}
            </el-tag>
            <span class="sync-pill" :class="`sync-${row.syncStatus}`">
              <span class="sync-dot" />
              {{ syncLabel(row.syncStatus) }}
            </span>
          </div>
          <div v-if="row.effectiveReason" class="eff-reason">{{ row.effectiveReason }}</div>
        </div>
      </template>
    </el-table-column>

    <el-table-column label="持仓 / 浮盈" min-width="130" align="right">
      <template #default="{ row }">
        <div class="mono">
          <div :class="pnlClass(row.floatingPnl)" class="pnl-main">
            {{ fmtSignedMoney(row.floatingPnl) }}
          </div>
          <div class="pnl-sub">
            {{ row.openPositionsCount }}单 · 净 {{ fmtSignedNum(row.netLots, 2) }}
          </div>
        </div>
      </template>
    </el-table-column>

    <el-table-column label="今日已实现" min-width="125" align="right">
      <template #default="{ row }">
        <div class="mono">
          <div :class="pnlClass(row.todayRealizedPnl)" class="pnl-main">
            {{ fmtSignedMoney(row.todayRealizedPnl) }}
          </div>
          <div class="pnl-sub">
            {{ row.todayTrades }}笔
            <span v-if="row.todayWinRate != null">· {{ row.todayWinRate }}%</span>
          </div>
        </div>
      </template>
    </el-table-column>

    <el-table-column label="操作" width="96" fixed="right" align="right">
      <template #default="{ row }">
        <el-button link type="primary" size="small" @click="$emit('edit', row)">编辑</el-button>
        <el-button link type="danger" size="small" @click="$emit('delete', row)">删除</el-button>
      </template>
    </el-table-column>
  </el-table>
</template>

<script setup lang="ts">
import { ALPHARSIX_CN, DIR_ICON, tfLabel } from '@/api/client';
import {
  fmtSignedMoney,
  fmtSignedNum,
  modeLabel,
  modeTagType,
  pnlClass,
  syncLabel
} from './mt5Formatters';
import type { Mt5TradingStrategy } from './types';

defineProps<{
  strategies: Mt5TradingStrategy[];
  switchingId: string;
}>();

defineEmits<{
  'switch-mode': [row: Mt5TradingStrategy, nextMode: string];
  edit: [row: Mt5TradingStrategy];
  delete: [row: Mt5TradingStrategy];
}>();
</script>

<style scoped>
.mt5-dense-table :deep(.el-table__cell) { padding: 4px 0; font-size: 12px; }
.mt5-dense-table :deep(th.el-table-fixed-column--right) {
  background: var(--bg-card-2) !important;
  z-index: 3 !important;
  box-shadow: -4px 0 8px -6px rgba(0, 0, 0, 0.14);
}
.mt5-dense-table :deep(td.el-table-fixed-column--right) {
  background: var(--bg-card) !important;
  z-index: 2 !important;
}
.strat-name-cell { display: flex; flex-direction: column; gap: 1px; }
.strat-title { font-weight: 600; color: var(--text-primary); }
.strat-sub { font-size: 10.5px; color: var(--text-tertiary); }
.sym-alpharsix-cell { display: flex; flex-direction: column; gap: 3px; }
.sym-badge-row { display: flex; align-items: center; gap: 5px; }
.alpharsix-mini-list { display: flex; flex-wrap: wrap; gap: 3px; }
.alpharsix-mini-pill { font-size: 10px; padding: 1px 5px; border-radius: 4px; background: var(--bg-subtle); color: var(--text-secondary); }
.reg-tag-HALT { background: var(--tint-red); color: var(--apple-red); }
.reg-tag-HIGH_VOL_TREND { background: var(--tint-green); color: var(--apple-green); }
.reg-tag-HIGH_VOL_CHOP { background: var(--tint-orange); color: var(--apple-orange); }
.auto-alpharsix-hint { font-size: 10px; color: var(--text-tertiary); margin-top: 2px; }
.eff-cell { display: flex; flex-direction: column; gap: 2px; }
.eff-row { display: flex; align-items: center; gap: 6px; }
.eff-reason { font-size: 10.5px; color: var(--text-tertiary); }
.sync-pill { display: inline-flex; align-items: center; gap: 4px; font-size: 11px; color: var(--text-secondary); }
.sync-dot { width: 6px; height: 6px; border-radius: 50%; background: currentColor; }
.sync-SYNCED { color: var(--apple-green); }
.sync-SYNCING { color: var(--apple-orange); }
.sync-OFFLINE { color: var(--apple-red); }
.pnl-main { font-weight: 600; }
.pnl-sub { font-size: 10.5px; color: var(--text-tertiary); }
.pnl-pos { color: var(--apple-green); }
.pnl-neg { color: var(--apple-red); }
.pnl-flat { color: var(--text-secondary); }
.mono { font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace; font-variant-numeric: tabular-nums; }
</style>
