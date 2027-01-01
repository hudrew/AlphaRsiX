<template>
  <!-- TOOLBOX TAB 1: TRADE (OPEN POSITIONS + MT5 CLASSIC ACCOUNT SUMMARY ROW) -->
  <div v-if="toolboxTab === 'trade'" class="toolbox-pane">
    <div class="toolbox-filter-bar">
      <div class="toolbox-filter-left">
        <span class="mono sub-info">持仓明细 {{ filteredPositions.length }} / {{ totalPositionsCount }}</span>
        <el-tag
          v-if="posSymbolFilter !== 'ALL'"
          size="small"
          closable
          @close="$emit('update:posSymbolFilter', 'ALL')"
        >
          品种: {{ posSymbolFilter }}
        </el-tag>
        <el-tag
          v-if="posStrategyFilter !== 'ALL'"
          size="small"
          closable
          @close="$emit('update:posStrategyFilter', 'ALL')"
        >
          Magic: {{ posStrategyFilter }}
        </el-tag>
      </div>
      <div class="toolbox-filter-right">
        <el-select
          :model-value="posStrategyFilter"
          size="small"
          style="width: 145px"
          @update:model-value="(v: string) => $emit('update:posStrategyFilter', v)"
        >
          <el-option label="全部策略" value="ALL" />
          <el-option
            v-for="st in strategies"
            :key="st.magicNumber"
            :label="`${st.name} (${st.magicNumber})`"
            :value="String(st.magicNumber)"
          />
        </el-select>
        <el-select
          :model-value="posSymbolFilter"
          size="small"
          style="width: 110px"
          @update:model-value="(v: string) => $emit('update:posSymbolFilter', v)"
        >
          <el-option label="全部品种" value="ALL" />
          <el-option v-for="sym in positionSymbols" :key="sym" :label="sym" :value="sym" />
        </el-select>
        <el-select
          :model-value="posSideFilter"
          size="small"
          style="width: 96px"
          @update:model-value="(v: string) => $emit('update:posSideFilter', v)"
        >
          <el-option label="全部方向" value="ALL" />
          <el-option label="BUY" value="BUY" />
          <el-option label="SELL" value="SELL" />
        </el-select>
      </div>
    </div>

    <div class="toolbox-table-wrap">
      <el-table
        :data="filteredPositions"
        stripe
        size="small"
        height="100%"
        class="mt5-dense-table"
        empty-text="当前账户暂无持仓订单"
      >
        <el-table-column prop="symbol" label="品种" width="88">
          <template #default="{ row }"><b class="mono">{{ row.symbol }}</b></template>
        </el-table-column>
        <el-table-column prop="ticket" label="订单号" width="98">
          <template #default="{ row }"><code class="mono">#{{ row.ticket }}</code></template>
        </el-table-column>
        <el-table-column label="方向" width="66">
          <template #default="{ row }">
            <span class="side-pill mono" :class="row.side === 'BUY' ? 'buy' : 'sell'">{{ row.side }}</span>
          </template>
        </el-table-column>
        <el-table-column label="手数" width="68" align="right">
          <template #default="{ row }"><span class="mono">{{ Number(row.volume).toFixed(2) }}</span></template>
        </el-table-column>
        <el-table-column label="开仓价 → 现价" min-width="145" align="right">
          <template #default="{ row }">
            <span class="mono">{{ row.openPrice }} → <b>{{ row.currentPrice }}</b></span>
          </template>
        </el-table-column>
        <el-table-column label="S / L · T / P" min-width="135" align="right">
          <template #default="{ row }">
            <span class="mono pnl-sub">{{ row.sl > 0 ? row.sl : '--' }} / {{ row.tp > 0 ? row.tp : '--' }}</span>
          </template>
        </el-table-column>
        <el-table-column label="策略 (Magic)" min-width="135" show-overflow-tooltip>
          <template #default="{ row }">
            <span>{{ row.strategyName }}</span>
            <span class="pnl-sub mono"> #{{ row.magicNumber }}</span>
          </template>
        </el-table-column>
        <el-table-column label="费用" width="95" align="right">
          <template #default="{ row }">
            <span class="mono pnl-sub">{{ fmtSignedMoney((row.swap || 0) + (row.commission || 0)) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="持仓" width="76" align="right">
          <template #default="{ row }">
            <span class="mono pnl-sub">{{ formatDuration(row.holdingSec) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="盈亏" width="125" align="right">
          <template #default="{ row }">
            <span class="mono pnl-main" :class="pnlClass(row.netPnl)">
              {{ fmtSignedMoney(row.netPnl) }}
            </span>
            <span class="mono pnl-sub" :class="pnlClass(row.pips)" style="margin-left: 4px">
              ({{ fmtSignedNum(row.pips, 1) }}p)
            </span>
          </template>
        </el-table-column>
        <el-table-column prop="comment" label="备注" min-width="95" show-overflow-tooltip />
      </el-table>
    </div>

    <!-- MT5 CLASSIC ACCOUNT SUMMARY STRIP -->
    <div class="mt5-summary-strip mono">
      <div class="summary-left">
        <span>余额: <b>{{ activeAccount ? fmtMoney(activeAccount.balance) : '--' }}</b> {{ currency }}</span>
        <span>净值: <b>{{ activeAccount ? fmtMoney(activeAccount.equity) : '--' }}</b></span>
        <span>保证金: <b>{{ activeAccount ? fmtMoney(activeAccount.margin) : '--' }}</b></span>
        <span>可用保证金: <b>{{ activeAccount ? fmtMoney(activeAccount.freeMargin) : '--' }}</b></span>
        <span>
          保证金比例:
          <b
            :class="{
              'pnl-neg': activeAccount && (activeAccount.margin ?? 0) > 0 && (activeAccount.marginLevel ?? 0) < 200,
              'pnl-pos': activeAccount && ((activeAccount.margin ?? 0) <= 0 || (activeAccount.marginLevel ?? 0) >= 500)
            }"
          >
            {{ activeAccount ? ((activeAccount.margin ?? 0) > 0 ? `${(activeAccount.marginLevel ?? 0).toFixed(1)}%` : '∞') : '--' }}
          </b>
        </span>
        <span v-if="(maxDailyLossUsd ?? 0) > 0" class="muted-text">
          日亏红线: -{{ maxDailyLossUsd }}
        </span>
      </div>
      <div class="summary-right">
        <span>
          浮盈:
          <b :class="pnlClass(activeAccount?.floatingPnl)">
            {{ activeAccount ? fmtSignedMoney(activeAccount.floatingPnl) : '--' }}
          </b>
        </span>
        <span>
          今日已实现:
          <b :class="pnlClass(activeAccount?.todayRealizedPnl)">
            {{ activeAccount ? fmtSignedMoney(activeAccount.todayRealizedPnl) : '--' }}
          </b>
        </span>
      </div>
    </div>
  </div>

  <!-- TOOLBOX TAB 2: EXPOSURE -->
  <div v-else-if="toolboxTab === 'exposure'" class="toolbox-pane">
    <div class="toolbox-table-wrap">
      <el-table
        :data="symbolExposure"
        stripe
        size="small"
        height="100%"
        class="mt5-dense-table"
        empty-text="当前无持仓敞口"
      >
        <el-table-column prop="symbol" label="品种" width="110">
          <template #default="{ row }"><b class="mono">{{ row.symbol }}</b></template>
        </el-table-column>
        <el-table-column label="多单手数 (BUY)" width="130" align="right">
          <template #default="{ row }"><span class="mono pnl-pos">{{ Number(row.buyLots || 0).toFixed(2) }}</span></template>
        </el-table-column>
        <el-table-column label="空单手数 (SELL)" width="130" align="right">
          <template #default="{ row }"><span class="mono pnl-neg">{{ Number(row.sellLots || 0).toFixed(2) }}</span></template>
        </el-table-column>
        <el-table-column label="净敞口 (Net Lots)" width="140" align="right">
          <template #default="{ row }"><b class="mono">{{ fmtSignedNum(row.netLots, 2) }}</b></template>
        </el-table-column>
        <el-table-column label="浮动盈亏" min-width="140" align="right">
          <template #default="{ row }">
            <b class="mono" :class="pnlClass(row.floatingPnl)">{{ fmtSignedMoney(row.floatingPnl) }}</b>
          </template>
        </el-table-column>
      </el-table>
    </div>
  </div>

  <!-- TOOLBOX TAB 3: HISTORY (TODAY CLOSED DEALS) -->
  <div v-else-if="toolboxTab === 'history'" class="toolbox-pane">
    <div class="toolbox-table-wrap">
      <el-table
        :data="closedDeals"
        stripe
        size="small"
        height="100%"
        class="mt5-dense-table"
        empty-text="今日暂无已平仓成交记录"
      >
        <el-table-column label="时间 (BJT)" width="135">
          <template #default="{ row }"><span class="mono">{{ formatBjt(row.closeTimeUtcMs) }}</span></template>
        </el-table-column>
        <el-table-column prop="dealTicket" label="成交号" width="98">
          <template #default="{ row }"><code class="mono">#{{ row.dealTicket }}</code></template>
        </el-table-column>
        <el-table-column prop="symbol" label="品种" width="88">
          <template #default="{ row }"><b class="mono">{{ row.symbol }}</b></template>
        </el-table-column>
        <el-table-column label="方向" width="66">
          <template #default="{ row }">
            <span class="side-pill mono" :class="row.side === 'BUY' ? 'buy' : 'sell'">{{ row.side }}</span>
          </template>
        </el-table-column>
        <el-table-column label="手数" width="68" align="right">
          <template #default="{ row }"><span class="mono">{{ Number(row.volume).toFixed(2) }}</span></template>
        </el-table-column>
        <el-table-column label="平仓价" width="95" align="right">
          <template #default="{ row }"><span class="mono">{{ row.closePrice }}</span></template>
        </el-table-column>
        <el-table-column label="策略 (Magic)" min-width="140" show-overflow-tooltip>
          <template #default="{ row }">
            {{ row.strategyName }} <span class="mono pnl-sub">#{{ row.magicNumber }}</span>
          </template>
        </el-table-column>
        <el-table-column label="净盈亏" width="120" align="right">
          <template #default="{ row }">
            <b class="mono" :class="pnlClass(row.netPnl)">{{ fmtSignedMoney(row.netPnl) }}</b>
          </template>
        </el-table-column>
        <el-table-column prop="comment" label="备注" min-width="105" show-overflow-tooltip />
      </el-table>
    </div>
    <div class="mt5-summary-strip mono">
      <div class="summary-left">
        <span>今日平仓: <b>{{ activeAccount?.todayTrades ?? closedDeals.length }}</b> 笔</span>
        <span v-if="activeAccount?.todayWinRate != null">
          胜率: <b>{{ activeAccount.todayWinRate }}%</b> ({{ activeAccount.todayWinCount }}胜/{{ activeAccount.todayLossCount }}负)
        </span>
      </div>
      <div class="summary-right">
        <span>
          今日已实现:
          <b :class="pnlClass(activeAccount?.todayRealizedPnl)">
            {{ activeAccount ? fmtSignedMoney(activeAccount.todayRealizedPnl) : '--' }}
          </b>
        </span>
        <span>
          今日合计:
          <b :class="pnlClass(activeAccount?.todayTotalPnl)">
            {{ activeAccount ? fmtSignedMoney(activeAccount.todayTotalPnl) : '--' }}
          </b>
        </span>
      </div>
    </div>
  </div>

  <!-- TOOLBOX TAB 4: JOURNAL (AUDIT LOG) -->
  <div v-else class="toolbox-pane">
    <div class="toolbox-table-wrap">
      <el-table
        :data="auditLog.slice(0, 100)"
        stripe
        size="small"
        height="100%"
        class="mt5-dense-table"
        empty-text="暂无开关控制与风控审计记录"
      >
        <el-table-column label="时间 (BJT)" width="135">
          <template #default="{ row }"><span class="mono">{{ formatBjt(row.utcMs) }}</span></template>
        </el-table-column>
        <el-table-column prop="actor" label="来源" width="110">
          <template #default="{ row }">
            <el-tag size="small" :type="row.actor === 'SYSTEM_RISK' || row.actor === 'WATCHDOG' ? 'danger' : 'info'">
              {{ row.actor }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="action" label="动作" width="140">
          <template #default="{ row }"><code class="mono">{{ row.action }}</code></template>
        </el-table-column>
        <el-table-column prop="target" label="目标" min-width="150" show-overflow-tooltip />
        <el-table-column label="状态变更" width="165">
          <template #default="{ row }">
            <span class="mono">{{ row.beforeState }} → <b>{{ row.afterState }}</b></span>
          </template>
        </el-table-column>
        <el-table-column prop="reason" label="说明" min-width="200" show-overflow-tooltip />
      </el-table>
    </div>
  </div>
</template>

<script setup lang="ts">
import { formatBjt } from '@/api/client';
import {
  fmtMoney,
  fmtSignedMoney,
  fmtSignedNum,
  formatDuration,
  pnlClass
} from './mt5Formatters';
import type {
  Mt5AuditEntry,
  Mt5ClosedDeal,
  Mt5OpenPosition,
  Mt5SymbolExposure,
  Mt5ToolboxTab,
  Mt5TradingAccount,
  Mt5TradingStrategy
} from './types';

defineProps<{
  toolboxTab: Mt5ToolboxTab;
  filteredPositions: Mt5OpenPosition[];
  totalPositionsCount: number;
  strategies: Mt5TradingStrategy[];
  positionSymbols: string[];
  posStrategyFilter: string;
  posSymbolFilter: string;
  posSideFilter: string;
  activeAccount: Mt5TradingAccount | null;
  currency: string;
  maxDailyLossUsd?: number;
  symbolExposure: Mt5SymbolExposure[];
  closedDeals: Mt5ClosedDeal[];
  auditLog: Mt5AuditEntry[];
}>();

defineEmits<{
  'update:posStrategyFilter': [v: string];
  'update:posSymbolFilter': [v: string];
  'update:posSideFilter': [v: string];
}>();
</script>

<style scoped>
.toolbox-pane { display: flex; flex-direction: column; height: 100%; min-height: 0; }
.toolbox-filter-bar { display: flex; align-items: center; justify-content: space-between; gap: 8px; padding: 4px 10px; background: var(--bg-subtle); border-bottom: 1px solid var(--border-hairline); flex-shrink: 0; flex-wrap: wrap; }
.toolbox-filter-left, .toolbox-filter-right { display: flex; align-items: center; gap: 6px; }
.toolbox-table-wrap { flex: 1; min-height: 0; overflow: hidden; }
.mt5-summary-strip { display: flex; align-items: center; justify-content: space-between; gap: 12px; padding: 5px 10px; background: var(--bg-card-2); border-top: 1px solid var(--border-strong); font-size: 11.5px; color: var(--text-secondary); flex-shrink: 0; flex-wrap: wrap; }
.summary-left, .summary-right { display: flex; align-items: center; gap: 14px; flex-wrap: wrap; }
.mt5-summary-strip b { color: var(--text-primary); }
.mt5-summary-strip b.pnl-pos { color: var(--apple-green); }
.mt5-summary-strip b.pnl-neg { color: var(--apple-red); }
.mt5-dense-table :deep(.el-table__cell) { padding: 4px 0; font-size: 12px; }
.side-pill { display: inline-block; padding: 1px 6px; border-radius: 4px; font-size: 10.5px; font-weight: 700; }
.side-pill.buy { background: var(--tint-green); color: var(--apple-green); }
.side-pill.sell { background: var(--tint-red); color: var(--apple-red); }
.pnl-main { font-weight: 600; }
.pnl-sub { font-size: 10.5px; color: var(--text-tertiary); }
.pnl-pos { color: var(--apple-green); }
.pnl-neg { color: var(--apple-red); }
.pnl-flat { color: var(--text-secondary); }
.sub-info { font-size: 11.5px; color: var(--text-secondary); }
.muted-text { color: var(--text-tertiary); }
.mono { font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace; font-variant-numeric: tabular-nums; }
</style>
