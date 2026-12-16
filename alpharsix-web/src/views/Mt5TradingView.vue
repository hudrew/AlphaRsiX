<template>
  <div class="page-section">
    <!-- TOP CONTROL & ACCOUNT STATUS BAR -->
    <div class="mt5-toolbar">
      <div class="mt5-toolbar-left">
        <div class="conn-badge" :class="connStatusClass">
          <span class="conn-dot" :class="{ pulsing: isOnline }" />
          <span class="conn-text">{{ connStatusLabel }}</span>
        </div>

        <el-select
          v-if="accounts.length > 0"
          :model-value="selectedAccountId"
          size="small"
          style="width: 225px"
          placeholder="选择 MT5 账户"
          @change="onSelectAccount"
        >
          <el-option
            v-for="acc in accounts"
            :key="acc.accountId"
            :value="acc.accountId"
            :label="`${acc.accountId} (${acc.accountMode})`"
          >
            <div class="acc-opt-row">
              <span>{{ acc.accountId }}</span>
              <el-tag size="small" :type="acc.accountMode === 'LIVE' ? 'danger' : 'info'" effect="dark">
                {{ acc.accountMode }}
              </el-tag>
            </div>
          </el-option>
        </el-select>

        <el-tag
          v-if="activeAccount"
          :type="activeAccount.accountMode === 'LIVE' ? 'danger' : 'info'"
          size="small"
          effect="dark"
        >
          {{ activeAccount.accountMode === 'LIVE' ? '实盘 LIVE' : '模拟 DEMO' }}
        </el-tag>

        <span v-if="activeAccount" class="acc-meta mono">
          {{ activeAccount.broker || activeAccount.server }} · Bridge v{{ activeAccount.bridgeVersion || '1.0' }}
        </span>
      </div>

      <div class="mt5-toolbar-right">
        <div class="global-mode-wrap">
          <span class="global-mode-lbl">全局总开关</span>
          <el-radio-group
            :model-value="globalMode"
            size="small"
            :disabled="savingGlobal"
            @change="onGlobalModeChange"
          >
            <el-radio-button value="ON">全部运行</el-radio-button>
            <el-radio-button value="PAUSE_NEW">全局只平不开</el-radio-button>
            <el-radio-button value="OFF">全局关闭</el-radio-button>
          </el-radio-group>
          <el-tooltip v-if="cfg?.controlRearmRequired" content="桥接首次连接或失联恢复后需要在线确认" placement="bottom">
            <span>
              <el-button size="small" type="warning" plain :loading="savingGlobal"
                :disabled="!cfg?.controlRearmAvailable || globalMode !== 'ON'"
                @click="onGlobalModeChange('ON', true)">重新授权开仓</el-button>
            </span>
          </el-tooltip>
        </div>

        <el-tooltip content="开启内置模拟 MT5 心跳与实时盈亏，用于未连接真机时联调体验" placement="bottom">
          <div class="mock-toggle-pill">
            <span>本地模拟器</span>
            <el-switch
              :model-value="mockEnabled"
              size="small"
              :loading="togglingMock"
              @change="(v: any) => onToggleMock(Boolean(v))"
            />
          </div>
        </el-tooltip>

        <el-button size="small" @click="openRiskDialog">风控设置</el-button>
        <el-button size="small" type="primary" plain @click="$router.push('/mt5-backtest')">策略回测与存档</el-button>
        <el-button size="small" type="primary" plain @click="openGuideDrawer">MT5 接入指南</el-button>
        <el-button size="small" :loading="store.mt5Loading" @click="store.refreshMt5Overview(undefined, false)">
          刷新
        </el-button>
      </div>
    </div>

    <!-- RISK / OFFLINE ALERT BANNER -->
    <el-alert
      v-if="activeAccount?.dailyLossBreached"
      type="error"
      show-icon
      :closable="false"
      title="已触发账户日内亏损保护红线：所有运行中策略的有效权限已自动降级为「只平不开 (PAUSE_NEW)」，原有持仓止损与移盈管理不受影响。"
    />
    <el-alert
      v-else-if="!activeAccount"
      type="info"
      show-icon
      :closable="false"
      title="当前尚未收到本机 MT5 Bridge 心跳。你可以点击右上角「MT5 接入指南」按 3 步部署 AlpharsixBridgeEA.mq5，或打开「本地模拟器」立即体验开关同步与实时盈亏。"
    />
    <el-alert
      v-else-if="!isOnline"
      type="warning"
      show-icon
      :closable="false"
      :title="`MT5 终端 ${activeAccount.accountId} 已失联（超过 ${cfg.heartbeatTimeoutSec || 12} 秒未收到心跳）。恢复后保持只平不开，等待在线重新授权。`"
    />

    <!-- 5 BENTO KPI CARDS -->
    <div class="kpi-grid">
      <div class="kpi-box">
        <div class="kpi-label">账户净值 / 余额 ({{ currency }})</div>
        <div class="kpi-val mono">
          {{ activeAccount ? fmtMoney(activeAccount.equity) : '--' }}
        </div>
        <div class="kpi-sub mono">
          余额 {{ activeAccount ? fmtMoney(activeAccount.balance) : '--' }}
          · 可用保证金 {{ activeAccount ? fmtMoney(activeAccount.freeMargin) : '--' }}
        </div>
      </div>

      <div class="kpi-box">
        <div class="kpi-label">当前浮动盈亏 (Floating PnL)</div>
        <div class="kpi-val mono" :class="pnlClass(activeAccount?.floatingPnl)">
          {{ activeAccount ? fmtSignedMoney(activeAccount.floatingPnl) : '--' }}
          <span v-if="activeAccount" class="kpi-pct">
            ({{ fmtSignedPct(activeAccount.floatingPnlPct) }})
          </span>
        </div>
        <div class="kpi-sub mono">
          含持仓隔夜费与手续费 · 实时推送
        </div>
      </div>

      <div class="kpi-box">
        <div class="kpi-label">今日已实现盈亏 (Realized PnL)</div>
        <div class="kpi-val mono" :class="pnlClass(activeAccount?.todayRealizedPnl)">
          {{ activeAccount ? fmtSignedMoney(activeAccount.todayRealizedPnl) : '--' }}
        </div>
        <div class="kpi-sub mono">
          今日 {{ activeAccount?.todayTrades ?? 0 }} 笔
          <span v-if="activeAccount?.todayWinRate != null">
            · 胜率 {{ activeAccount.todayWinRate }}% ({{ activeAccount.todayWinCount }}胜/{{ activeAccount.todayLossCount }}负)
          </span>
          · 合计 {{ activeAccount ? fmtSignedMoney(activeAccount.todayTotalPnl) : '--' }}
        </div>
      </div>

      <div class="kpi-box">
        <div class="kpi-label">保证金比例 (Margin Level)</div>
        <div
          class="kpi-val mono"
          :class="{
            'pnl-neg': activeAccount && activeAccount.margin > 0 && activeAccount.marginLevel < 200,
            'pnl-pos': activeAccount && (activeAccount.margin <= 0 || activeAccount.marginLevel >= 500)
          }"
        >
          {{ activeAccount ? (activeAccount.margin > 0 ? `${activeAccount.marginLevel.toFixed(1)}%` : '∞ (空仓)') : '--' }}
        </div>
        <div class="kpi-sub mono">
          已用保证金 {{ activeAccount ? fmtMoney(activeAccount.margin) : '--' }}
          · 日亏红线 {{ cfg.maxDailyLossUsd > 0 ? `-${cfg.maxDailyLossUsd} ${currency}` : '未启用' }}
        </div>
      </div>

      <div class="kpi-box">
        <div class="kpi-label">当前持仓与多空手数</div>
        <div class="kpi-val mono">
          {{ activeAccount ? `${activeAccount.openPositionsCount} 单` : '--' }}
          <span v-if="activeAccount" class="kpi-val-muted">
            / {{ Number(activeAccount.totalLots || 0).toFixed(2) }} 手
          </span>
        </div>
        <div class="kpi-sub mono">
          多 {{ Number(activeAccount?.buyLots || 0).toFixed(2) }} ·
          空 {{ Number(activeAccount?.sellLots || 0).toFixed(2) }} ·
          净 {{ fmtSignedNum(activeAccount?.netLots || 0, 2) }} 手
        </div>
      </div>
    </div>

    <!-- LEVEL-3 SUB-VIEW SWITCHER -->
    <div class="subview-bar">
      <el-radio-group v-model="activeTab" size="small">
        <el-radio-button value="control">策略开关与实时持仓</el-radio-button>
        <el-radio-button value="deals">日内净值与平仓记录 ({{ closedDeals.length }})</el-radio-button>
        <el-radio-button value="audit">开关与风控审计日志 ({{ auditLog.length }})</el-radio-button>
      </el-radio-group>
    </div>

    <!-- LEVEL-3 VIEW 1: STRATEGY SWITCH CONTROL MATRIX + LIVE POSITIONS -->
    <template v-if="activeTab === 'control'">
    <el-card shadow="never">
      <template #header>
        <div class="card-hdr">
          <div class="hdr-title-group">
            <span class="card-hdr-title">MT5 策略开关矩阵（期望态 ↔ MT5 实际态双确认）</span>
            <el-tag size="small" type="info" class="mono">配置版本 v{{ cfg.configVersion || 1 }}</el-tag>
            <el-tag size="small" type="success" plain>仅控启停权限 · 零远程下单风险</el-tag>
          </div>
          <div class="hdr-actions">
            <el-input
              v-model="strategyKeyword"
              size="small"
              clearable
              placeholder="搜索策略名 / Magic / 品种"
              style="width: 210px"
            />
            <el-button size="small" type="primary" @click="openStrategyDialog(null)">
              + 新增策略映射
            </el-button>
          </div>
        </div>
      </template>

      <el-table
        :data="filteredStrategies"
        stripe
        size="small"
        empty-text="尚未配置 MT5 策略映射，请点击右上角「新增策略映射」"
      >
        <el-table-column label="策略 / MagicNumber" min-width="195">
          <template #default="{ row }">
            <div class="strat-name-cell">
              <div class="strat-title">{{ row.name }}</div>
              <div class="strat-sub mono">
                Magic <b>{{ row.magicNumber }}</b> · <code>{{ row.globalVarKey }}</code>
              </div>
              <div v-if="row.notes" class="strat-note">{{ row.notes }}</div>
            </div>
          </template>
        </el-table-column>

        <el-table-column label="品种与实时行情状态" min-width="200">
          <template #default="{ row }">
            <div class="sym-alpharsix-cell">
              <div class="sym-badge-row">
                <b class="mono">{{ row.symbol }}</b>
                <el-tag v-if="row.haltAutoPause" size="small" effect="plain" type="warning">HALT 自动护盾</el-tag>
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
                <span
                  v-if="!row.symbolAlpharsixs || Object.keys(row.symbolAlpharsixs).length === 0"
                  class="muted-hint"
                >
                  暂无实时快照
                </span>
              </div>
            </div>
          </template>
        </el-table-column>

        <el-table-column label="策略开关模式 (期望态)" min-width="275">
          <template #default="{ row }">
            <el-radio-group
              :model-value="row.desiredMode"
              size="small"
              :disabled="switchingId === row.strategyId"
              @change="(val: any) => onStrategyModeChange(row, String(val))"
            >
              <el-radio-button value="ON">开启</el-radio-button>
              <el-radio-button value="PAUSE_NEW">只平不开</el-radio-button>
              <el-radio-button value="OFF">关闭</el-radio-button>
              <el-radio-button value="AUTO_ALPHARSIX">行情联动</el-radio-button>
            </el-radio-group>
            <div v-if="row.desiredMode === 'AUTO_ALPHARSIX'" class="auto-alpharsix-hint mono">
              周期 {{ tfLabel(row.alpharsixTimeframe) }} ∈ {{ (row.allowedAlpharsixs || []).map((r: string) => ALPHARSIX_CN[r] || r).join(' / ') }}
            </div>
          </template>
        </el-table-column>

        <el-table-column label="生效态与 MT5 同步确认" min-width="185">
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
              <div class="eff-reason">{{ row.effectiveReason }}</div>
            </div>
          </template>
        </el-table-column>

        <el-table-column label="策略持仓 / 实时浮盈" min-width="155" align="right">
          <template #default="{ row }">
            <div class="mono">
              <div :class="pnlClass(row.floatingPnl)" class="pnl-main">
                {{ fmtSignedMoney(row.floatingPnl) }}
              </div>
              <div class="pnl-sub">
                {{ row.openPositionsCount }} 单 · 净 {{ fmtSignedNum(row.netLots, 2) }} 手
              </div>
            </div>
          </template>
        </el-table-column>

        <el-table-column label="今日已实现 / 胜率" min-width="150" align="right">
          <template #default="{ row }">
            <div class="mono">
              <div :class="pnlClass(row.todayRealizedPnl)" class="pnl-main">
                {{ fmtSignedMoney(row.todayRealizedPnl) }}
              </div>
              <div class="pnl-sub">
                {{ row.todayTrades }} 笔
                <span v-if="row.todayWinRate != null"> · {{ row.todayWinRate }}%</span>
                <span v-if="row.dailyLossLimitUsd > 0"> · 限 -{{ row.dailyLossLimitUsd }}</span>
              </div>
            </div>
          </template>
        </el-table-column>

        <el-table-column label="操作" width="115" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" size="small" @click="openStrategyDialog(row)">编辑</el-button>
            <el-button link type="danger" size="small" @click="onDeleteStrategy(row)">删除</el-button>
          </template>
        </el-table-column>
      </el-table>
    </el-card>

    <!-- LIVE OPEN POSITIONS & SYMBOL EXPOSURE -->
    <el-card shadow="never">
      <template #header>
        <div class="card-hdr">
          <div class="hdr-title-group">
            <span class="card-hdr-title">实时开单持仓明细（只读实时盈亏监控）</span>
            <el-tag size="small" type="info" class="mono">
              {{ filteredPositions.length }} / {{ positions.length }} 单
            </el-tag>
          </div>
          <div class="hdr-actions">
            <el-select v-model="posStrategyFilter" size="small" style="width: 155px">
              <el-option label="全部策略" value="ALL" />
              <el-option
                v-for="st in strategies"
                :key="st.magicNumber"
                :label="`${st.name} (${st.magicNumber})`"
                :value="String(st.magicNumber)"
              />
            </el-select>
            <el-select v-model="posSymbolFilter" size="small" style="width: 120px">
              <el-option label="全部品种" value="ALL" />
              <el-option v-for="sym in positionSymbols" :key="sym" :label="sym" :value="sym" />
            </el-select>
            <el-select v-model="posSideFilter" size="small" style="width: 105px">
              <el-option label="多空全部" value="ALL" />
              <el-option label="仅多单 BUY" value="BUY" />
              <el-option label="仅空单 SELL" value="SELL" />
            </el-select>
          </div>
        </div>
      </template>

      <!-- SYMBOL NET EXPOSURE STRIP -->
      <div v-if="symbolExposure.length > 0" class="exposure-strip">
        <div v-for="ex in symbolExposure" :key="ex.symbol" class="exposure-chip">
          <span class="exp-sym mono">{{ ex.symbol }}</span>
          <span class="exp-lots mono">
            多 {{ Number(ex.buyLots).toFixed(2) }} / 空 {{ Number(ex.sellLots).toFixed(2) }}
            (净 {{ fmtSignedNum(ex.netLots, 2) }})
          </span>
          <span class="exp-pnl mono" :class="pnlClass(ex.floatingPnl)">
            {{ fmtSignedMoney(ex.floatingPnl) }}
          </span>
        </div>
      </div>

      <el-table
        :data="filteredPositions"
        stripe
        size="small"
        empty-text="当前账户暂无持仓订单"
      >
        <el-table-column prop="ticket" label="订单号" width="105">
          <template #default="{ row }"><code class="mono">#{{ row.ticket }}</code></template>
        </el-table-column>
        <el-table-column prop="symbol" label="品种" width="90">
          <template #default="{ row }"><b class="mono">{{ row.symbol }}</b></template>
        </el-table-column>
        <el-table-column label="关联策略 (Magic)" min-width="155">
          <template #default="{ row }">
            <div>{{ row.strategyName }}</div>
            <div class="pnl-sub mono">Magic {{ row.magicNumber }}</div>
          </template>
        </el-table-column>
        <el-table-column label="方向" width="76">
          <template #default="{ row }">
            <el-tag :type="row.side === 'BUY' ? 'success' : 'danger'" size="small" effect="dark">
              {{ row.side }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="手数" width="75" align="right">
          <template #default="{ row }"><span class="mono">{{ Number(row.volume).toFixed(2) }}</span></template>
        </el-table-column>
        <el-table-column label="开仓价 → 现价" min-width="160" align="right">
          <template #default="{ row }">
            <span class="mono">{{ row.openPrice }} → <b>{{ row.currentPrice }}</b></span>
          </template>
        </el-table-column>
        <el-table-column label="止损 SL / 止盈 TP" min-width="145" align="right">
          <template #default="{ row }">
            <span class="mono pnl-sub">
              {{ row.sl > 0 ? row.sl : '--' }} / {{ row.tp > 0 ? row.tp : '--' }}
            </span>
          </template>
        </el-table-column>
        <el-table-column label="费用 (隔夜+佣金)" width="125" align="right">
          <template #default="{ row }">
            <span class="mono pnl-sub">{{ fmtSignedMoney((row.swap || 0) + (row.commission || 0)) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="实时净盈亏" width="145" align="right">
          <template #default="{ row }">
            <div class="mono pnl-main" :class="pnlClass(row.netPnl)">
              {{ fmtSignedMoney(row.netPnl) }}
            </div>
            <div class="mono pnl-sub" :class="pnlClass(row.pips)">
              {{ fmtSignedNum(row.pips, 1) }} pips
            </div>
          </template>
        </el-table-column>
        <el-table-column label="持仓时长" width="95" align="right">
          <template #default="{ row }">
            <span class="mono pnl-sub">{{ formatDuration(row.holdingSec) }}</span>
          </template>
        </el-table-column>
        <el-table-column prop="comment" label="备注" min-width="115" show-overflow-tooltip />
      </el-table>
    </el-card>
    </template>

    <!-- LEVEL-3 VIEW 2: INTRADAY EQUITY CURVE + TODAY'S CLOSED DEALS -->
    <template v-else-if="activeTab === 'deals'">
      <el-card shadow="never">
        <template #header>
          <div class="card-hdr">
            <span class="card-hdr-title">日内净值与盈亏曲线</span>
            <span class="pnl-sub mono">{{ equityCurve.length }} 个心跳采样点</span>
          </div>
        </template>
        <div v-if="equityCurve.length === 0" class="empty-chart-box">
          <el-empty description="收到 MT5 实时心跳后将自动绘制当日浮动盈亏与累计盈亏曲线" />
        </div>
        <div v-show="equityCurve.length > 0" ref="curveChartEl" class="equity-chart-box" />
      </el-card>

      <el-card shadow="never">
        <template #header>
          <div class="card-hdr">
            <span class="card-hdr-title">今日已平仓记录 ({{ closedDeals.length }})</span>
          </div>
        </template>
        <el-table :data="closedDeals" stripe size="small" empty-text="今日暂无已平仓成交记录">
          <el-table-column label="平仓时间 (BJT)" width="135">
            <template #default="{ row }"><span class="mono">{{ formatBjt(row.closeTimeUtcMs) }}</span></template>
          </el-table-column>
          <el-table-column prop="dealTicket" label="成交号" width="100">
            <template #default="{ row }"><code class="mono">#{{ row.dealTicket }}</code></template>
          </el-table-column>
          <el-table-column prop="symbol" label="品种" width="88">
            <template #default="{ row }"><b class="mono">{{ row.symbol }}</b></template>
          </el-table-column>
          <el-table-column label="策略 (Magic)" min-width="150">
            <template #default="{ row }">{{ row.strategyName }} <span class="mono pnl-sub">({{ row.magicNumber }})</span></template>
          </el-table-column>
          <el-table-column label="方向" width="76">
            <template #default="{ row }">
              <el-tag :type="row.side === 'BUY' ? 'success' : 'danger'" size="small">{{ row.side }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column label="手数" width="75" align="right">
            <template #default="{ row }"><span class="mono">{{ Number(row.volume).toFixed(2) }}</span></template>
          </el-table-column>
          <el-table-column label="平仓价" width="95" align="right">
            <template #default="{ row }"><span class="mono">{{ row.closePrice }}</span></template>
          </el-table-column>
          <el-table-column label="净盈亏" width="125" align="right">
            <template #default="{ row }">
              <b class="mono" :class="pnlClass(row.netPnl)">{{ fmtSignedMoney(row.netPnl) }}</b>
            </template>
          </el-table-column>
          <el-table-column prop="comment" label="备注" min-width="110" show-overflow-tooltip />
        </el-table>
      </el-card>
    </template>

    <!-- LEVEL-3 VIEW 3: SWITCH & RISK AUDIT LOG -->
    <el-card v-else shadow="never">
      <template #header>
        <div class="card-hdr">
          <span class="card-hdr-title">开关与风控审计日志 ({{ auditLog.length }})</span>
        </div>
      </template>
      <el-table :data="auditLog.slice(0, 80)" stripe size="small" empty-text="暂无开关控制与风控审计记录">
        <el-table-column label="时间 (BJT)" width="135">
          <template #default="{ row }"><span class="mono">{{ formatBjt(row.utcMs) }}</span></template>
        </el-table-column>
        <el-table-column prop="actor" label="触发来源" width="115">
          <template #default="{ row }">
            <el-tag size="small" :type="row.actor === 'SYSTEM_RISK' || row.actor === 'WATCHDOG' ? 'danger' : 'info'">
              {{ row.actor }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="action" label="动作" width="145">
          <template #default="{ row }"><code class="mono">{{ row.action }}</code></template>
        </el-table-column>
        <el-table-column prop="target" label="目标对象" min-width="165" />
        <el-table-column label="状态变更" width="170">
          <template #default="{ row }">
            <span class="mono">{{ row.beforeState }} → <b>{{ row.afterState }}</b></span>
          </template>
        </el-table-column>
        <el-table-column prop="reason" label="原因说明" min-width="210" show-overflow-tooltip />
      </el-table>
    </el-card>

    <!-- DIALOG: ADD / EDIT STRATEGY MAPPING -->
    <el-dialog
      v-model="strategyDialogOpen"
      :title="editingStrategyId ? '编辑 MT5 策略映射' : '新增 MT5 策略映射'"
      width="560px"
    >
      <el-form :model="strategyForm" label-position="top">
        <div class="form-row-2">
          <el-form-item label="策略名称">
            <el-input v-model="strategyForm.name" placeholder="例如：黄金趋势突破 EA" />
          </el-form-item>
          <el-form-item label="MT5 MagicNumber">
            <el-input-number v-model="strategyForm.magicNumber" :min="1" :max="999999999" style="width: 100%" />
          </el-form-item>
        </div>

        <div class="form-row-2">
          <el-form-item label="绑定品种">
            <el-select v-model="strategyForm.symbol" filterable allow-create style="width: 100%">
              <el-option v-for="sym in availableSymbols" :key="sym" :label="sym" :value="sym" />
            </el-select>
          </el-form-item>
          <el-form-item label="默认开关模式">
            <el-select v-model="strategyForm.desiredMode" style="width: 100%">
              <el-option label="ON — 正常开启" value="ON" />
              <el-option label="PAUSE_NEW — 只平不开" value="PAUSE_NEW" />
              <el-option label="OFF — 关闭策略开仓" value="OFF" />
              <el-option label="AUTO_ALPHARSIX — 按行情状态自动放行" value="AUTO_ALPHARSIX" />
            </el-select>
          </el-form-item>
        </div>

        <div class="form-row-2">
          <el-form-item label="行情联动周期 (AUTO_ALPHARSIX)">
            <el-select v-model="strategyForm.alpharsixTimeframe" style="width: 100%">
              <el-option v-for="tf in TFS" :key="tf" :label="tfLabel(tf)" :value="tf" />
            </el-select>
          </el-form-item>
          <el-form-item label="单策略日亏上限 (USD，0=不限)">
            <el-input-number v-model="strategyForm.dailyLossLimitUsd" :min="0" :step="50" style="width: 100%" />
          </el-form-item>
        </div>

        <el-form-item label="AUTO_ALPHARSIX 允许开新仓的行情状态">
          <el-checkbox-group v-model="strategyForm.allowedAlpharsixs">
            <el-checkbox
              v-for="code in ['HIGH_VOL_TREND', 'NORMAL_MOMENTUM', 'LOW_VOL_RANGE', 'HIGH_VOL_CHOP']"
              :key="code"
              :value="code"
            >
              {{ ALPHARSIX_CN[code] }} ({{ code }})
            </el-checkbox>
          </el-checkbox-group>
        </el-form-item>

        <div class="form-row-2">
          <el-form-item label="绑定账户标识（留空=所有账户通用）">
            <el-input v-model="strategyForm.accountId" placeholder="例如 DEMO_123456（可留空）" />
          </el-form-item>
          <el-form-item label="MICRO HALT 自动护盾">
            <el-switch
              v-model="strategyForm.haltAutoPause"
              active-text="HALT 时自动只平不开"
              inactive-text="忽略 HALT"
            />
          </el-form-item>
        </div>

        <el-form-item label="策略备注">
          <el-input v-model="strategyForm.notes" placeholder="记录策略风格、时间框架或注意事项" />
        </el-form-item>
      </el-form>

      <template #footer>
        <el-button @click="strategyDialogOpen = false">取消</el-button>
        <el-button type="primary" :loading="savingStrategy" @click="submitStrategyForm">保存映射</el-button>
      </template>
    </el-dialog>

    <!-- DIALOG: GLOBAL RISK & BRIDGE SETTINGS -->
    <el-dialog v-model="riskDialogOpen" title="MT5 全局风控与心跳参数设置" width="480px">
      <el-form :model="riskForm" label-position="top">
        <div class="form-row-2">
          <el-form-item label="账户日亏熔断上限 (USD，0=禁用)">
            <el-input-number v-model="riskForm.maxDailyLossUsd" :min="0" :step="50" style="width: 100%" />
          </el-form-item>
          <el-form-item label="账户日亏熔断比例 (%，0=禁用)">
            <el-input-number v-model="riskForm.maxDailyLossPct" :min="0" :max="100" :step="0.5" style="width: 100%" />
          </el-form-item>
        </div>
        <el-form-item label="触及日亏红线时自动动作">
          <el-switch
            v-model="riskForm.autoPauseOnDailyLoss"
            active-text="自动降级为只平不开 (PAUSE_NEW)"
            inactive-text="仅提示不干预"
          />
        </el-form-item>
        <el-form-item label="MT5 心跳失联判定超时 (秒)">
          <el-input-number v-model="riskForm.heartbeatTimeoutSec" :min="4" :max="120" style="width: 100%" />
        </el-form-item>
        <el-form-item label="可选 Bridge 鉴权 Token（本机 127.0.0.1 可留空）">
          <el-input
            v-model="riskForm.bridgeToken"
            show-password
            placeholder="留空不修改或禁用；设置后需与 AlpharsixBridgeEA 的 InpBridgeToken 一致"
          />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="riskDialogOpen = false">取消</el-button>
        <el-button type="primary" :loading="savingGlobal" @click="submitRiskForm">保存风控配置</el-button>
      </template>
    </el-dialog>

    <!-- DRAWER: MQL5 ZERO-DLL INTEGRATION GUIDE -->
    <el-drawer v-model="guideDrawerOpen" title="本机 Windows MT5 快速接入指南（零 DLL）" size="560px">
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
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, computed, watch, onMounted, onUnmounted, nextTick } from 'vue';
import * as echarts from '@/utils/echarts';
import { ElMessage, ElMessageBox } from 'element-plus';
import { useAlpharsixStore } from '@/stores/alpharsixStore';
import { useThemeStore } from '@/stores/themeStore';
import { apiRequest, TFS, tfLabel, ALPHARSIX_CN, DIR_ICON, formatBjt } from '@/api/client';
import { useUrlTab } from '@/composables/useUrlTab';

const store = useAlpharsixStore();
const themeStore = useThemeStore();

const strategyKeyword = ref('');
const posStrategyFilter = ref('ALL');
const posSymbolFilter = ref('ALL');
const posSideFilter = ref('ALL');
const { activeTab } = useUrlTab(['control', 'deals', 'audit'] as const, 'control');

const savingGlobal = ref(false);
const togglingMock = ref(false);
const switchingId = ref('');
const savingStrategy = ref(false);

const strategyDialogOpen = ref(false);
const editingStrategyId = ref<string | null>(null);
const riskDialogOpen = ref(false);
const guideDrawerOpen = ref(false);
const snippetData = ref<any>(null);

const curveChartEl = ref<HTMLElement | null>(null);
let curveChart: echarts.ECharts | null = null;
let resizeObserver: ResizeObserver | null = null;
let fallbackPollTimer: number | null = null;

const strategyForm = reactive({
  name: '',
  magicNumber: 1003,
  symbol: 'XAUUSD',
  accountId: '',
  desiredMode: 'ON',
  haltAutoPause: true,
  alpharsixTimeframe: 'H1',
  allowedAlpharsixs: ['HIGH_VOL_TREND', 'NORMAL_MOMENTUM'] as string[],
  dailyLossLimitUsd: 200,
  notes: ''
});

const riskForm = reactive({
  maxDailyLossUsd: 500,
  maxDailyLossPct: 0,
  autoPauseOnDailyLoss: true,
  heartbeatTimeoutSec: 12,
  bridgeToken: ''
});

const overview = computed(() => store.mt5Overview || {});
const cfg = computed(() => overview.value?.config || {});
const accounts = computed<any[]>(() => overview.value?.accounts || []);
const activeAccount = computed(() => overview.value?.activeAccount || null);
const selectedAccountId = computed(() => store.mt5SelectedAccountId || activeAccount.value?.accountId || '');
const strategies = computed<any[]>(() => overview.value?.strategies || []);
const positions = computed<any[]>(() => overview.value?.positions || []);
const symbolExposure = computed<any[]>(() => overview.value?.symbolExposure || []);
const closedDeals = computed<any[]>(() => overview.value?.closedDealsToday || []);
const equityCurve = computed<any[]>(() => overview.value?.equityCurve || []);
const auditLog = computed<any[]>(() => overview.value?.auditLog || []);

const isOnline = computed(() => Boolean(activeAccount.value?.online));
const globalMode = computed(() => cfg.value?.globalMode || 'ON');
const mockEnabled = computed(() => Boolean(cfg.value?.mockEnabled));
const currency = computed(() => activeAccount.value?.currency || 'USD');

const connStatusClass = computed(() => {
  if (!activeAccount.value) return 'conn-idle';
  return isOnline.value ? 'conn-online' : 'conn-offline';
});

const connStatusLabel = computed(() => {
  if (!activeAccount.value) return '等待 MT5 Bridge 接入';
  const age = activeAccount.value.heartbeatAgeSec;
  if (isOnline.value) return `MT5 在线 · ${age >= 0 ? `${age}s 前同步` : '实时'}`;
  return `MT5 失联 · ${age >= 0 ? `${age}s 前断开` : '超时'}`;
});

const availableSymbols = computed<string[]>(() => {
  const fromInst = (store.instruments || []).map((i: any) => i.symbol);
  const base = fromInst.length > 0 ? fromInst : ['XAUUSD', 'XAGUSD', 'EURUSD', 'GBPUSD', 'USDJPY', 'GBPJPY'];
  return Array.from(new Set(base));
});

const filteredStrategies = computed(() => {
  const kw = strategyKeyword.value.trim().toLowerCase();
  if (!kw) return strategies.value;
  return strategies.value.filter(
    (s) =>
      String(s.name || '').toLowerCase().includes(kw) ||
      String(s.symbol || '').toLowerCase().includes(kw) ||
      String(s.magicNumber || '').includes(kw)
  );
});

const positionSymbols = computed<string[]>(() =>
  Array.from(new Set(positions.value.map((p) => String(p.symbol || ''))))
);

const filteredPositions = computed(() =>
  positions.value.filter((p) => {
    if (posStrategyFilter.value !== 'ALL' && String(p.magicNumber) !== posStrategyFilter.value) return false;
    if (posSymbolFilter.value !== 'ALL' && p.symbol !== posSymbolFilter.value) return false;
    if (posSideFilter.value !== 'ALL' && p.side !== posSideFilter.value) return false;
    return true;
  })
);

function pnlClass(v?: number): string {
  const n = Number(v || 0);
  if (n > 0.001) return 'pnl-pos';
  if (n < -0.001) return 'pnl-neg';
  return 'pnl-flat';
}

function fmtMoney(v?: number): string {
  const n = Number(v || 0);
  return n.toLocaleString('en-US', { minimumFractionDigits: 2, maximumFractionDigits: 2 });
}

function fmtSignedMoney(v?: number): string {
  const n = Number(v || 0);
  const sign = n > 0 ? '+' : '';
  return `${sign}${n.toLocaleString('en-US', { minimumFractionDigits: 2, maximumFractionDigits: 2 })}`;
}

function fmtSignedNum(v?: number, digits = 2): string {
  const n = Number(v || 0);
  const sign = n > 0 ? '+' : '';
  return `${sign}${n.toFixed(digits)}`;
}

function fmtSignedPct(v?: number): string {
  const n = Number(v || 0);
  const sign = n > 0 ? '+' : '';
  return `${sign}${n.toFixed(2)}%`;
}

function formatDuration(sec?: number): string {
  const s = Math.max(0, Number(sec || 0));
  if (s < 60) return `${s}s`;
  const m = Math.floor(s / 60);
  if (m < 60) return `${m}m`;
  const h = Math.floor(m / 60);
  const rm = m % 60;
  if (h < 24) return `${h}h ${rm}m`;
  const d = Math.floor(h / 24);
  return `${d}d ${h % 24}h`;
}

function modeLabel(mode: string): string {
  if (mode === 'ON') return '运行中 (ON)';
  if (mode === 'PAUSE_NEW') return '只平不开';
  return '已关闭 (OFF)';
}

function modeTagType(mode: string): 'success' | 'warning' | 'danger' | 'info' {
  if (mode === 'ON') return 'success';
  if (mode === 'PAUSE_NEW') return 'warning';
  return 'danger';
}

function syncLabel(status: string): string {
  if (status === 'SYNCED') return 'MT5 已同步';
  if (status === 'SYNCING') return '下发同步中…';
  if (status === 'UNBOUND') return '待 MT5 上报';
  return '终端离线';
}

async function onSelectAccount(accountId: string) {
  await store.refreshMt5Overview(accountId, false);
}

async function onGlobalModeChange(val: any, rearm = false) {
  const next = String(val);
  if (!rearm && next === globalMode.value) return;
  if (next === 'ON' || next === 'OFF') {
    try {
      await ElMessageBox.confirm(
        next === 'ON'
          ? '是否按当前策略配置为已同步的在线账户恢复开仓权限？'
          : '是否关闭所有策略的开仓权限？已有持仓保护继续执行。',
        next === 'ON' ? '确认授权开仓' : '确认全局关闭',
        { type: 'warning', confirmButtonText: '确认', cancelButtonText: '取消' }
      );
    } catch {
      return;
    }
  }
  savingGlobal.value = true;
  try {
    await store.updateMt5GlobalSettings({
      globalMode: next,
      reason: rearm ? '控制台确认已同步终端重新授权开仓' : `控制台将全局总开关切换为 ${next}`
    });
    ElMessage.success(`全局开关已更新为 ${modeLabel(next)}，等待 MT5 Bridge 1~2 秒内同步`);
  } catch (e: any) {
    ElMessage.error(`切换失败: ${e.message}`);
  } finally {
    savingGlobal.value = false;
  }
}

async function onStrategyModeChange(row: any, nextMode: string) {
  if (nextMode === row.desiredMode) return;
  switchingId.value = row.strategyId;
  try {
    await store.setMt5StrategyMode(row.strategyId, nextMode, `切换 ${row.name} 为 ${nextMode}`);
    ElMessage.success(`已下发 ${row.name} (Magic ${row.magicNumber}) → ${nextMode}`);
  } catch (e: any) {
    ElMessage.error(`策略切换失败: ${e.message}`);
  } finally {
    switchingId.value = '';
  }
}

function openStrategyDialog(row: any | null) {
  if (row) {
    editingStrategyId.value = row.strategyId;
    strategyForm.name = row.name || '';
    strategyForm.magicNumber = Number(row.magicNumber || 1001);
    strategyForm.symbol = row.symbol || 'XAUUSD';
    strategyForm.accountId = row.accountId || '';
    strategyForm.desiredMode = row.desiredMode || 'ON';
    strategyForm.haltAutoPause = row.haltAutoPause !== false;
    strategyForm.alpharsixTimeframe = row.alpharsixTimeframe || 'H1';
    strategyForm.allowedAlpharsixs = Array.isArray(row.allowedAlpharsixs) ? [...row.allowedAlpharsixs] : ['HIGH_VOL_TREND'];
    strategyForm.dailyLossLimitUsd = Number(row.dailyLossLimitUsd || 0);
    strategyForm.notes = row.notes || '';
  } else {
    editingStrategyId.value = null;
    const maxMagic = strategies.value.reduce((m, s) => Math.max(m, Number(s.magicNumber || 1000)), 1000);
    strategyForm.name = '';
    strategyForm.magicNumber = maxMagic + 1;
    strategyForm.symbol = 'XAUUSD';
    strategyForm.accountId = '';
    strategyForm.desiredMode = 'ON';
    strategyForm.haltAutoPause = true;
    strategyForm.alpharsixTimeframe = 'H1';
    strategyForm.allowedAlpharsixs = ['HIGH_VOL_TREND', 'NORMAL_MOMENTUM'];
    strategyForm.dailyLossLimitUsd = 200;
    strategyForm.notes = '';
  }
  strategyDialogOpen.value = true;
}

async function submitStrategyForm() {
  if (!strategyForm.name.trim()) {
    ElMessage.warning('请填写策略名称');
    return;
  }
  savingStrategy.value = true;
  try {
    await store.saveMt5Strategy({ ...strategyForm }, editingStrategyId.value || undefined);
    strategyDialogOpen.value = false;
    ElMessage.success(editingStrategyId.value ? '策略映射已更新' : '策略映射已新增');
  } catch (e: any) {
    ElMessage.error(`保存失败: ${e.message}`);
  } finally {
    savingStrategy.value = false;
  }
}

async function onDeleteStrategy(row: any) {
  try {
    await ElMessageBox.confirm(
      `确认移除策略「${row.name}」(Magic ${row.magicNumber}) 的控制映射？不会影响 MT5 上已有的真实持仓。`,
      '移除策略确认',
      { type: 'warning', confirmButtonText: '确认移除', cancelButtonText: '取消' }
    );
  } catch {
    return;
  }
  try {
    await store.deleteMt5Strategy(row.strategyId);
    ElMessage.success('策略映射已移除');
  } catch (e: any) {
    ElMessage.error(`移除失败: ${e.message}`);
  }
}

function openRiskDialog() {
  riskForm.maxDailyLossUsd = Number(cfg.value?.maxDailyLossUsd ?? 500);
  riskForm.maxDailyLossPct = Number(cfg.value?.maxDailyLossPct ?? 0);
  riskForm.autoPauseOnDailyLoss = cfg.value?.autoPauseOnDailyLoss !== false;
  riskForm.heartbeatTimeoutSec = Number(cfg.value?.heartbeatTimeoutSec ?? 12);
  riskForm.bridgeToken = '';
  riskDialogOpen.value = true;
}

async function submitRiskForm() {
  savingGlobal.value = true;
  try {
    const patch: Record<string, any> = {
      maxDailyLossUsd: riskForm.maxDailyLossUsd,
      maxDailyLossPct: riskForm.maxDailyLossPct,
      autoPauseOnDailyLoss: riskForm.autoPauseOnDailyLoss,
      heartbeatTimeoutSec: riskForm.heartbeatTimeoutSec,
      reason: '更新 MT5 全局风控与心跳参数'
    };
    if (riskForm.bridgeToken.trim()) {
      patch.bridgeToken = riskForm.bridgeToken.trim();
    }
    await store.updateMt5GlobalSettings(patch);
    riskDialogOpen.value = false;
    ElMessage.success('风控设置已保存并写入 mt5-strategies.yaml');
  } catch (e: any) {
    ElMessage.error(`保存失败: ${e.message}`);
  } finally {
    savingGlobal.value = false;
  }
}

async function onToggleMock(enabled: boolean) {
  togglingMock.value = true;
  try {
    await store.toggleMt5Mock(enabled);
    ElMessage.success(enabled ? '已启动内置本地模拟 MT5 推流器' : '已关闭本地模拟推流器');
  } catch (e: any) {
    ElMessage.error(`操作失败: ${e.message}`);
  } finally {
    togglingMock.value = false;
  }
}

async function openGuideDrawer() {
  guideDrawerOpen.value = true;
  try {
    snippetData.value = await apiRequest('/mt5/mql5-snippet');
  } catch {}
}

async function copyText(text: string) {
  if (!text) return;
  try {
    await navigator.clipboard.writeText(text);
    ElMessage.success('已复制到剪贴板');
  } catch {
    ElMessage.warning('浏览器限制剪贴板写入，请手动选中复制');
  }
}

function renderEquityChart() {
  if (!curveChartEl.value || equityCurve.value.length === 0) return;
  if (!curveChart) {
    curveChart = echarts.init(curveChartEl.value);
  }
  const dark = themeStore.isDark;
  const times = equityCurve.value.map((p) => formatBjt(p.utcMs).slice(6));
  const floatVals = equityCurve.value.map((p) => Number(p.floatingPnl || 0));
  const totalVals = equityCurve.value.map((p) => Number(p.totalDailyPnl || 0));

  curveChart.setOption({
    animation: false,
    tooltip: {
      trigger: 'axis',
      backgroundColor: dark ? 'rgba(28,28,30,0.94)' : 'rgba(255,255,255,0.96)',
      borderColor: dark ? 'rgba(255,255,255,0.12)' : 'rgba(0,0,0,0.1)',
      textStyle: { color: dark ? '#f5f5f7' : '#1d1d1f', fontSize: 12 }
    },
    legend: {
      top: 4,
      right: 10,
      textStyle: { color: dark ? '#a1a1a6' : '#6e6e73', fontSize: 11.5 }
    },
    grid: { left: 56, right: 20, top: 34, bottom: 26 },
    xAxis: {
      type: 'category',
      data: times,
      axisLine: { lineStyle: { color: dark ? 'rgba(255,255,255,0.14)' : 'rgba(0,0,0,0.14)' } },
      axisLabel: { color: dark ? '#8e8e93' : '#6e6e73', fontSize: 11 }
    },
    yAxis: {
      type: 'value',
      splitLine: { lineStyle: { color: dark ? 'rgba(255,255,255,0.06)' : 'rgba(0,0,0,0.06)' } },
      axisLabel: { color: dark ? '#8e8e93' : '#6e6e73', fontSize: 11, formatter: '{value}' }
    },
    series: [
      {
        name: `当日累计盈亏 (${currency.value})`,
        type: 'line',
        smooth: true,
        showSymbol: false,
        data: totalVals,
        lineStyle: { width: 2.2, color: dark ? '#0a84ff' : '#007aff' },
        areaStyle: { color: dark ? 'rgba(10,132,255,0.14)' : 'rgba(0,122,255,0.10)' }
      },
      {
        name: `当前浮动盈亏 (${currency.value})`,
        type: 'line',
        smooth: true,
        showSymbol: false,
        data: floatVals,
        lineStyle: { width: 1.8, color: dark ? '#30d158' : '#24a148', type: 'dashed' }
      }
    ]
  });
}

watch([equityCurve, () => themeStore.isDark, activeTab], async () => {
  if (activeTab.value === 'deals') {
    await nextTick();
    if (curveChart && curveChartEl.value && curveChart.getDom() !== curveChartEl.value) {
      curveChart.dispose();
      curveChart = null;
    }
    renderEquityChart();
    if (curveChartEl.value && typeof ResizeObserver !== 'undefined') {
      resizeObserver?.disconnect();
      resizeObserver = new ResizeObserver(() => curveChart?.resize());
      resizeObserver.observe(curveChartEl.value);
    }
    curveChart?.resize();
  }
});

onMounted(async () => {
  await store.refreshMt5Overview(undefined, false);
  await nextTick();
  renderEquityChart();
  if (curveChartEl.value && typeof ResizeObserver !== 'undefined') {
    resizeObserver = new ResizeObserver(() => curveChart?.resize());
    resizeObserver.observe(curveChartEl.value);
  }
  // Lightweight fallback polling in case SSE reconnects
  fallbackPollTimer = window.setInterval(() => {
    if (!store.sseConnected && store.apiOnline) {
      store.refreshMt5Overview(undefined, true);
    }
  }, 3000);
});

onUnmounted(() => {
  if (fallbackPollTimer !== null) {
    clearInterval(fallbackPollTimer);
    fallbackPollTimer = null;
  }
  resizeObserver?.disconnect();
  curveChart?.dispose();
  curveChart = null;
});
</script>

<style scoped>
.mt5-toolbar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
  padding: 12px 16px;
  background: var(--bg-card);
  border: 1px solid var(--border-hairline);
  border-radius: var(--radius-card);
  box-shadow: var(--shadow-card);
}
.mt5-toolbar-left,
.mt5-toolbar-right {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}

.conn-badge {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  padding: 4px 11px;
  border-radius: var(--radius-pill);
  font-size: 12px;
  font-weight: 600;
  border: 1px solid var(--border-color);
  background: var(--bg-subtle);
}
.conn-badge.conn-online {
  background: var(--tint-green);
  border-color: var(--tint-green-border);
  color: var(--apple-green);
}
.conn-badge.conn-offline {
  background: var(--tint-red);
  border-color: var(--tint-red-border);
  color: var(--apple-red);
}
.conn-badge.conn-idle {
  color: var(--text-secondary);
}
.conn-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: currentColor;
}
.conn-dot.pulsing {
  animation: mt5-pulse 1.8s infinite;
}
@keyframes mt5-pulse {
  0%, 100% { opacity: 1; transform: scale(1); }
  50% { opacity: 0.45; transform: scale(0.85); }
}

.acc-opt-row {
  display: flex;
  justify-content: space-between;
  align-items: center;
  width: 100%;
}
.acc-meta {
  font-size: 11.5px;
  color: var(--text-tertiary);
}

.global-mode-wrap {
  display: inline-flex;
  align-items: center;
  gap: 8px;
}
.global-mode-lbl {
  font-size: 12px;
  font-weight: 600;
  color: var(--text-secondary);
}
.mock-toggle-pill {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  padding: 3px 10px;
  border-radius: var(--radius-pill);
  background: var(--bg-subtle);
  border: 1px solid var(--border-hairline);
  font-size: 12px;
  color: var(--text-secondary);
}

.kpi-pct {
  font-size: 13px;
  font-weight: 600;
  margin-left: 4px;
}
.kpi-val-muted {
  font-size: 14px;
  font-weight: 500;
  color: var(--text-secondary);
}

.pnl-pos { color: var(--apple-green); }
.pnl-neg { color: var(--apple-red); }
.pnl-flat { color: var(--text-primary); }
.pnl-main { font-weight: 700; font-size: 13px; }
.pnl-sub { font-size: 11px; color: var(--text-tertiary); }

.hdr-title-group,
.hdr-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.strat-name-cell { display: flex; flex-direction: column; gap: 2px; }
.strat-title { font-weight: 600; color: var(--text-primary); font-size: 13px; }
.strat-sub { font-size: 11px; color: var(--text-secondary); }
.strat-note { font-size: 11px; color: var(--text-tertiary); }

.sym-alpharsix-cell { display: flex; flex-direction: column; gap: 5px; }
.sym-badge-row { display: flex; align-items: center; gap: 6px; }
.alpharsix-mini-list { display: flex; gap: 4px; flex-wrap: wrap; }
.alpharsix-mini-pill {
  font-size: 10.5px;
  font-weight: 600;
  padding: 1px 6px;
  border-radius: 5px;
  line-height: 1.45;
}
.muted-hint { font-size: 11px; color: var(--text-tertiary); }
.auto-alpharsix-hint { font-size: 10.5px; color: var(--text-tertiary); margin-top: 4px; }

.eff-cell { display: flex; flex-direction: column; gap: 4px; }
.eff-row { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; }
.eff-reason { font-size: 11px; color: var(--text-tertiary); }

.sync-pill {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  font-size: 11px;
  font-weight: 600;
  padding: 2px 7px;
  border-radius: var(--radius-pill);
  border: 1px solid var(--border-hairline);
}
.sync-dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: currentColor;
}
.sync-SYNCED { background: var(--tint-green); color: var(--apple-green); border-color: var(--tint-green-border); }
.sync-SYNCING { background: var(--tint-orange); color: var(--apple-orange); border-color: var(--tint-orange-border); }
.sync-OFFLINE { background: var(--tint-red); color: var(--apple-red); border-color: var(--tint-red-border); }
.sync-UNBOUND { background: var(--tint-gray); color: var(--text-secondary); border-color: var(--tint-gray-border); }

.exposure-strip {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
  margin-bottom: 12px;
}
.exposure-chip {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  padding: 5px 11px;
  border-radius: var(--radius-md);
  background: var(--bg-subtle);
  border: 1px solid var(--border-hairline);
  font-size: 12px;
}
.exp-sym { font-weight: 700; color: var(--text-primary); }
.exp-lots { color: var(--text-secondary); font-size: 11.5px; }
.exp-pnl { font-weight: 700; }

.equity-chart-box {
  width: 100%;
  height: 290px;
}
.empty-chart-box {
  padding: 12px 0;
}

.form-row-2 {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 12px;
}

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
  margin-top: 6px;
  padding: 6px 10px;
  background: var(--bg-code);
  border: 1px solid var(--border-hairline);
  border-radius: 8px;
  font-size: 12px;
}
.snippet-header {
  display: flex;
  justify-content: space-between;
  align-items: center;
  font-size: 12.5px;
  font-weight: 600;
  color: var(--text-primary);
}
.snippet-code {
  margin: 0;
  padding: 12px 14px;
  border-radius: 10px;
  background: var(--bg-code);
  border: 1px solid var(--border-hairline);
  color: var(--text-primary);
  font-size: 11.5px;
  line-height: 1.55;
  overflow-x: auto;
  white-space: pre-wrap;
}
</style>
