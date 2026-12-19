<template>
  <div class="mt5-terminal-page">
    <Mt5DockWorkspace
      storage-key="alpharsix:mt5-trading-dock"
      :default-left-width="285"
      :default-bottom-height="295"
    >
      <!-- TOP STANDARD TOOLBAR -->
      <template #toolbar-left>
        <div class="conn-badge" :class="connStatusClass">
          <span class="conn-dot" :class="{ pulsing: isOnline }" />
          <span class="conn-text">{{ connStatusLabel }}</span>
        </div>

        <el-select
          v-if="accounts.length > 0"
          :model-value="selectedAccountId"
          size="small"
          style="width: 195px"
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
              <span class="mono">{{ acc.accountId }}</span>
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
          {{ activeAccount.accountMode === 'LIVE' ? 'LIVE' : 'DEMO' }}
        </el-tag>

        <span class="toolbar-sep" />

        <!-- MT5 ALGO TRADING GLOBAL SWITCH -->
        <div class="algo-switch-wrap">
          <span class="algo-lbl">Algo</span>
          <el-radio-group
            :model-value="globalMode"
            size="small"
            :disabled="savingGlobal"
            @change="onGlobalModeChange"
          >
            <el-radio-button value="ON">全部运行</el-radio-button>
            <el-radio-button value="PAUSE_NEW">只平不开</el-radio-button>
            <el-radio-button value="OFF">全局关闭</el-radio-button>
          </el-radio-group>
          <el-tooltip v-if="cfg?.controlRearmRequired" content="桥接首次连接或失联恢复后需要在线确认" placement="bottom">
            <span>
              <el-button
                size="small"
                type="warning"
                plain
                :loading="savingGlobal"
                :disabled="!cfg?.controlRearmAvailable || globalMode !== 'ON'"
                @click="onGlobalModeChange('ON', true)"
              >
                重新授权开仓
              </el-button>
            </span>
          </el-tooltip>
        </div>
      </template>

      <template #toolbar-right>
        <el-tooltip content="开启内置模拟 MT5 心跳与实时盈亏，用于未连接真机时联调体验" placement="bottom">
          <div class="mock-toggle-pill">
            <span>模拟器</span>
            <el-switch
              :model-value="mockEnabled"
              size="small"
              :loading="togglingMock"
              @change="(v: any) => onToggleMock(Boolean(v))"
            />
          </div>
        </el-tooltip>
        <el-button size="small" @click="openRiskDialog">风控</el-button>
        <el-button size="small" type="primary" plain @click="$router.push('/mt5-backtest')">策略回测</el-button>
        <el-button size="small" plain @click="openGuideDrawer">接入指南</el-button>
        <el-button size="small" :loading="store.mt5Loading" @click="store.refreshMt5Overview(undefined, false)">
          刷新
        </el-button>
      </template>

      <!-- OPTIONAL RISK / OFFLINE BANNER -->
      <template v-if="activeAccount?.dailyLossBreached || !activeAccount || !isOnline" #banner>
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
          title="尚未收到本机 MT5 Bridge 心跳。点击右上角「接入指南」部署 AlpharsixBridgeEA.mq5，或打开「模拟器」立即体验。"
        />
        <el-alert
          v-else-if="!isOnline"
          type="warning"
          show-icon
          :closable="false"
          :title="`MT5 终端 ${activeAccount.accountId} 已失联（超过 ${cfg.heartbeatTimeoutSec || 12} 秒未收到心跳）。恢复后保持只平不开，等待在线重新授权。`"
        />
      </template>

      <!-- LEFT SIDEBAR: MARKET WATCH + NAVIGATOR -->
      <template #sidebar>
        <Mt5MarketWatchPane
          :strategies="strategies"
          :symbol-exposure="symbolExposure"
          :selected-symbol="posSymbolFilter"
          @select-symbol="onMarketWatchSelect"
        />
        <Mt5NavigatorPane
          :accounts="accounts"
          :selected-account-id="selectedAccountId"
          :strategies="strategies"
          :selected-magic="posStrategyFilter"
          :switching-id="switchingId"
          @select-account="onSelectAccount"
          @select-strategy="onNavigatorSelectStrategy"
          @add-strategy="openStrategyDialog(null)"
          @edit-strategy="openStrategyDialog"
          @switch-mode="onStrategyModeChange"
        />
      </template>

      <!-- CENTER MAIN VIEWPORT: STRATEGY MATRIX & EQUITY CHART -->
      <template #main>
        <div class="main-pane">
          <div class="main-tab-strip">
            <div class="main-tab-group">
              <button
                type="button"
                class="mt5-view-tab"
                :class="{ active: mainView === 'matrix' }"
                @click="mainView = 'matrix'"
              >
                策略开关矩阵 ({{ strategies.length }})
              </button>
              <button
                type="button"
                class="mt5-view-tab"
                :class="{ active: mainView === 'chart' }"
                @click="mainView = 'chart'"
              >
                日内净值曲线 ({{ equityCurve.length }})
              </button>
            </div>
            <div class="main-tab-actions">
              <template v-if="mainView === 'matrix'">
                <el-input
                  v-model="strategyKeyword"
                  size="small"
                  clearable
                  placeholder="筛选策略 / Magic / 品种"
                  style="width: 185px"
                />
                <el-button size="small" type="primary" @click="openStrategyDialog(null)">+ 新增映射</el-button>
              </template>
              <template v-else>
                <span class="mono sub-info">
                  今日已实现
                  <b :class="pnlClass(activeAccount?.todayRealizedPnl)">
                    {{ activeAccount ? fmtSignedMoney(activeAccount.todayRealizedPnl) : '--' }}
                  </b>
                  · 浮盈
                  <b :class="pnlClass(activeAccount?.floatingPnl)">
                    {{ activeAccount ? fmtSignedMoney(activeAccount.floatingPnl) : '--' }}
                  </b>
                </span>
              </template>
            </div>
          </div>

          <!-- MAIN VIEW 1: STRATEGY SWITCH MATRIX -->
          <div v-show="mainView === 'matrix'" class="main-body">
            <el-table
              :data="filteredStrategies"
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
                    @change="(val: any) => onStrategyModeChange(row, String(val))"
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
                  <el-button link type="primary" size="small" @click="openStrategyDialog(row)">编辑</el-button>
                  <el-button link type="danger" size="small" @click="onDeleteStrategy(row)">删除</el-button>
                </template>
              </el-table-column>
            </el-table>
          </div>

          <!-- MAIN VIEW 2: INTRADAY EQUITY CURVE -->
          <div v-show="mainView === 'chart'" class="main-body chart-body">
            <div v-if="equityCurve.length === 0" class="empty-chart-box">
              <el-empty description="收到 MT5 实时心跳后将自动绘制当日浮动盈亏与累计盈亏曲线" :image-size="72" />
            </div>
            <div v-show="equityCurve.length > 0" ref="curveChartEl" class="equity-chart-box" />
          </div>
        </div>
      </template>

      <!-- BOTTOM TOOLBOX CONTENT -->
      <template #bottom>
        <!-- TOOLBOX TAB 1: TRADE (OPEN POSITIONS + MT5 CLASSIC ACCOUNT SUMMARY ROW) -->
        <div v-if="toolboxTab === 'trade'" class="toolbox-pane">
          <div class="toolbox-filter-bar">
            <div class="toolbox-filter-left">
              <span class="mono sub-info">持仓明细 {{ filteredPositions.length }} / {{ positions.length }}</span>
              <el-tag
                v-if="posSymbolFilter !== 'ALL'"
                size="small"
                closable
                @close="posSymbolFilter = 'ALL'"
              >
                品种: {{ posSymbolFilter }}
              </el-tag>
              <el-tag
                v-if="posStrategyFilter !== 'ALL'"
                size="small"
                closable
                @close="posStrategyFilter = 'ALL'"
              >
                Magic: {{ posStrategyFilter }}
              </el-tag>
            </div>
            <div class="toolbox-filter-right">
              <el-select v-model="posStrategyFilter" size="small" style="width: 145px">
                <el-option label="全部策略" value="ALL" />
                <el-option
                  v-for="st in strategies"
                  :key="st.magicNumber"
                  :label="`${st.name} (${st.magicNumber})`"
                  :value="String(st.magicNumber)"
                />
              </el-select>
              <el-select v-model="posSymbolFilter" size="small" style="width: 110px">
                <el-option label="全部品种" value="ALL" />
                <el-option v-for="sym in positionSymbols" :key="sym" :label="sym" :value="sym" />
              </el-select>
              <el-select v-model="posSideFilter" size="small" style="width: 96px">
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
                    'pnl-neg': activeAccount && activeAccount.margin > 0 && activeAccount.marginLevel < 200,
                    'pnl-pos': activeAccount && (activeAccount.margin <= 0 || activeAccount.marginLevel >= 500),
                  }"
                >
                  {{ activeAccount ? (activeAccount.margin > 0 ? `${activeAccount.marginLevel.toFixed(1)}%` : '∞') : '--' }}
                </b>
              </span>
              <span v-if="cfg.maxDailyLossUsd > 0" class="muted-text">
                日亏红线: -{{ cfg.maxDailyLossUsd }}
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

      <!-- BOTTOM TOOLBOX TABS (MT5 STYLE AT BOTTOM) -->
      <template #bottom-tabs>
        <button
          type="button"
          class="mt5-bottom-tab"
          :class="{ active: toolboxTab === 'trade' }"
          @click="selectToolboxTab('trade')"
        >
          交易 ({{ positions.length }})
        </button>
        <button
          type="button"
          class="mt5-bottom-tab"
          :class="{ active: toolboxTab === 'exposure' }"
          @click="selectToolboxTab('exposure')"
        >
          敞口 ({{ symbolExposure.length }})
        </button>
        <button
          type="button"
          class="mt5-bottom-tab"
          :class="{ active: toolboxTab === 'history' }"
          @click="selectToolboxTab('history')"
        >
          历史 ({{ closedDeals.length }})
        </button>
        <button
          type="button"
          class="mt5-bottom-tab"
          :class="{ active: toolboxTab === 'journal' }"
          @click="selectToolboxTab('journal')"
        >
          日志 ({{ auditLog.length }})
        </button>
      </template>

      <!-- STATUS BAR -->
      <template #status-left>
        <span class="mono">配置 v{{ cfg.configVersion || 1 }}</span>
        <span v-if="activeAccount" class="mono">
          {{ activeAccount.broker || activeAccount.server }} · Bridge v{{ activeAccount.bridgeVersion || '1.0' }}
        </span>
        <span>仅控启停权限 · 零远程下单风险</span>
      </template>
      <template #status-right>
        <span class="mono">
          持仓 {{ activeAccount?.openPositionsCount ?? 0 }}单 / {{ Number(activeAccount?.totalLots || 0).toFixed(2) }}手
        </span>
        <span class="mono" :class="isOnline ? 'pnl-pos' : 'pnl-neg'">
          {{ isOnline ? '● Bridge 已连接' : '○ Bridge 未连接' }}
        </span>
      </template>
    </Mt5DockWorkspace>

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
import Mt5DockWorkspace from '@/components/mt5-terminal/Mt5DockWorkspace.vue';
import Mt5MarketWatchPane from '@/components/mt5-terminal/Mt5MarketWatchPane.vue';
import Mt5NavigatorPane from '@/components/mt5-terminal/Mt5NavigatorPane.vue';

const store = useAlpharsixStore();
const themeStore = useThemeStore();

const strategyKeyword = ref('');
const posStrategyFilter = ref('ALL');
const posSymbolFilter = ref('ALL');
const posSideFilter = ref('ALL');

const mainView = ref<'matrix' | 'chart'>('matrix');
const toolboxTab = ref<'trade' | 'exposure' | 'history' | 'journal'>('trade');

const { activeTab } = useUrlTab(['control', 'deals', 'audit'] as const, 'control', (tab) => {
  applyUrlTab(tab);
});

function applyUrlTab(tab: string) {
  if (tab === 'deals') {
    mainView.value = 'chart';
    toolboxTab.value = 'history';
  } else if (tab === 'audit') {
    toolboxTab.value = 'journal';
  } else {
    mainView.value = 'matrix';
    toolboxTab.value = 'trade';
  }
}

function selectToolboxTab(tab: 'trade' | 'exposure' | 'history' | 'journal') {
  toolboxTab.value = tab;
  if (tab === 'history') activeTab.value = 'deals';
  else if (tab === 'journal') activeTab.value = 'audit';
  else activeTab.value = 'control';
}

function onMarketWatchSelect(sym: string) {
  posSymbolFilter.value = sym;
  toolboxTab.value = 'trade';
}

function onNavigatorSelectStrategy(magic: string) {
  posStrategyFilter.value = magic;
  toolboxTab.value = 'trade';
}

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
  if (!activeAccount.value) return '等待 Bridge';
  const age = activeAccount.value.heartbeatAgeSec;
  if (isOnline.value) return `在线 · ${age >= 0 ? `${age}s` : '实时'}`;
  return `失联 · ${age >= 0 ? `${age}s` : '超时'}`;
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
  if (mode === 'ON') return '运行中';
  if (mode === 'PAUSE_NEW') return '只平不开';
  return '已关闭';
}

function modeTagType(mode: string): 'success' | 'warning' | 'danger' | 'info' {
  if (mode === 'ON') return 'success';
  if (mode === 'PAUSE_NEW') return 'warning';
  return 'danger';
}

function syncLabel(status: string): string {
  if (status === 'SYNCED') return '已同步';
  if (status === 'SYNCING') return '同步中…';
  if (status === 'UNBOUND') return '待上报';
  return '离线';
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

watch([equityCurve, () => themeStore.isDark, mainView], async () => {
  if (mainView.value === 'chart') {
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
  applyUrlTab(activeTab.value);
  await store.refreshMt5Overview(undefined, false);
  await nextTick();
  if (mainView.value === 'chart') {
    renderEquityChart();
    if (curveChartEl.value && typeof ResizeObserver !== 'undefined') {
      resizeObserver = new ResizeObserver(() => curveChart?.resize());
      resizeObserver.observe(curveChartEl.value);
    }
  }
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
.mt5-terminal-page {
  display: flex;
  flex-direction: column;
}

.conn-badge {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 3px 9px;
  border-radius: 999px;
  font-size: 11.5px;
  font-weight: 600;
}
.conn-online {
  background: var(--tint-green);
  color: var(--apple-green);
}
.conn-offline {
  background: var(--tint-red);
  color: var(--apple-red);
}
.conn-idle {
  background: var(--tint-gray);
  color: var(--text-secondary);
}
.conn-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: currentColor;
}
.conn-dot.pulsing {
  animation: pulseDot 1.8s infinite;
}
@keyframes pulseDot {
  0%, 100% { opacity: 1; }
  50% { opacity: 0.35; }
}

.toolbar-sep {
  width: 1px;
  height: 18px;
  background: var(--border-strong);
  margin: 0 2px;
}

.algo-switch-wrap {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}
.algo-lbl {
  font-size: 11.5px;
  font-weight: 600;
  color: var(--text-secondary);
}

.mock-toggle-pill {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 2px 8px;
  border-radius: 999px;
  background: var(--bg-subtle);
  border: 1px solid var(--border-hairline);
  font-size: 11.5px;
  color: var(--text-secondary);
}

.acc-opt-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.main-pane {
  display: flex;
  flex-direction: column;
  height: 100%;
  min-height: 0;
}

.main-tab-strip {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  height: 34px;
  padding: 0 10px;
  background: var(--bg-card-2);
  border-bottom: 1px solid var(--border-hairline);
  flex-shrink: 0;
}

.main-tab-group,
.main-tab-actions {
  display: flex;
  align-items: center;
  gap: 6px;
}

.mt5-view-tab {
  height: 26px;
  padding: 0 10px;
  border: 1px solid transparent;
  border-radius: 6px;
  background: transparent;
  color: var(--text-secondary);
  font-size: 12px;
  font-weight: 500;
  cursor: pointer;
  transition: background 0.12s, color 0.12s;
}
.mt5-view-tab:hover {
  background: var(--bg-hover);
  color: var(--text-primary);
}
.mt5-view-tab.active {
  background: var(--bg-card);
  border-color: var(--border-strong);
  color: var(--text-primary);
  font-weight: 600;
}

.main-body {
  flex: 1;
  min-height: 0;
  overflow: hidden;
}

.chart-body {
  display: flex;
  flex-direction: column;
  padding: 6px 10px;
}

.equity-chart-box {
  width: 100%;
  flex: 1;
  min-height: 180px;
}

.empty-chart-box {
  flex: 1;
  display: flex;
  align-items: center;
  justify-content: center;
}

.toolbox-pane {
  display: flex;
  flex-direction: column;
  height: 100%;
  min-height: 0;
}

.toolbox-filter-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 4px 10px;
  background: var(--bg-subtle);
  border-bottom: 1px solid var(--border-hairline);
  flex-shrink: 0;
  flex-wrap: wrap;
}
.toolbox-filter-left,
.toolbox-filter-right {
  display: flex;
  align-items: center;
  gap: 6px;
}

.toolbox-table-wrap {
  flex: 1;
  min-height: 0;
  overflow: hidden;
}

.mt5-summary-strip {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 5px 10px;
  background: var(--bg-card-2);
  border-top: 1px solid var(--border-strong);
  font-size: 11.5px;
  color: var(--text-secondary);
  flex-shrink: 0;
  flex-wrap: wrap;
}
.summary-left,
.summary-right {
  display: flex;
  align-items: center;
  gap: 14px;
  flex-wrap: wrap;
}
.mt5-summary-strip b {
  color: var(--text-primary);
}
.mt5-summary-strip b.pnl-pos {
  color: var(--apple-green);
}
.mt5-summary-strip b.pnl-neg {
  color: var(--apple-red);
}

.mt5-bottom-tab {
  height: 24px;
  padding: 0 11px;
  border: 1px solid transparent;
  border-radius: 5px;
  background: transparent;
  color: var(--text-secondary);
  font-size: 11.5px;
  font-weight: 500;
  cursor: pointer;
  transition: background 0.12s, color 0.12s;
}
.mt5-bottom-tab:hover {
  background: var(--bg-hover);
  color: var(--text-primary);
}
.mt5-bottom-tab.active {
  background: var(--bg-card);
  border-color: var(--border-strong);
  color: var(--apple-blue);
  font-weight: 600;
}

.mt5-dense-table :deep(.el-table__cell) {
  padding: 4px 0;
  font-size: 12px;
}

.strat-name-cell {
  display: flex;
  flex-direction: column;
  gap: 1px;
}
.strat-title {
  font-weight: 600;
  color: var(--text-primary);
}
.strat-sub {
  font-size: 10.5px;
  color: var(--text-tertiary);
}

.sym-alpharsix-cell {
  display: flex;
  flex-direction: column;
  gap: 3px;
}
.sym-badge-row {
  display: flex;
  align-items: center;
  gap: 5px;
}
.alpharsix-mini-list {
  display: flex;
  flex-wrap: wrap;
  gap: 3px;
}
.alpharsix-mini-pill {
  font-size: 10px;
  padding: 1px 5px;
  border-radius: 4px;
  background: var(--bg-subtle);
  color: var(--text-secondary);
}
.reg-tag-HALT {
  background: var(--tint-red);
  color: var(--apple-red);
}
.reg-tag-HIGH_VOL_TREND {
  background: var(--tint-green);
  color: var(--apple-green);
}
.reg-tag-HIGH_VOL_CHOP {
  background: var(--tint-orange);
  color: var(--apple-orange);
}

.auto-alpharsix-hint {
  font-size: 10px;
  color: var(--text-tertiary);
  margin-top: 2px;
}

.eff-cell {
  display: flex;
  flex-direction: column;
  gap: 2px;
}
.eff-row {
  display: flex;
  align-items: center;
  gap: 6px;
}
.eff-reason {
  font-size: 10.5px;
  color: var(--text-tertiary);
}

.sync-pill {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  font-size: 11px;
  color: var(--text-secondary);
}
.sync-dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: currentColor;
}
.sync-SYNCED {
  color: var(--apple-green);
}
.sync-SYNCING {
  color: var(--apple-orange);
}
.sync-OFFLINE {
  color: var(--apple-red);
}

.side-pill {
  display: inline-block;
  padding: 1px 6px;
  border-radius: 4px;
  font-size: 10.5px;
  font-weight: 700;
}
.side-pill.buy {
  background: var(--tint-green);
  color: var(--apple-green);
}
.side-pill.sell {
  background: var(--tint-red);
  color: var(--apple-red);
}

.pnl-main {
  font-weight: 600;
}
.pnl-sub {
  font-size: 10.5px;
  color: var(--text-tertiary);
}
.pnl-pos {
  color: var(--apple-green);
}
.pnl-neg {
  color: var(--apple-red);
}
.pnl-flat {
  color: var(--text-secondary);
}

.sub-info {
  font-size: 11.5px;
  color: var(--text-secondary);
}
.muted-text {
  color: var(--text-tertiary);
}

.form-row-2 {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 12px;
}

.guide-body {
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.copy-line {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin-top: 6px;
  padding: 6px 10px;
  border-radius: 6px;
  background: var(--bg-code);
  border: 1px solid var(--border-hairline);
}
.snippet-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: 12.5px;
  font-weight: 600;
}
.snippet-code {
  margin: 0;
  padding: 10px 12px;
  border-radius: 8px;
  background: var(--bg-code);
  border: 1px solid var(--border-hairline);
  font-size: 11.5px;
  overflow-x: auto;
  white-space: pre-wrap;
}

.mono {
  font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
  font-variant-numeric: tabular-nums;
}
</style>
