<template>
  <div class="chart-terminal" :class="{ fullscreen: isFullscreen, 'canvas-light': !themeStore.chartCanvasDark }">
    <!-- Keep gold context independent of the K-line chart lifecycle. -->
    <GoldCrossAssetBar v-if="isGoldChart && !isFullscreen && showCrossAssets" />
    <MacroWindBar v-if="!isFullscreen && showMacroBar" style="margin-bottom: 8px" />

    <nav v-if="!isFullscreen" class="chart-workspace-tabs" aria-label="图表模式">
      <button v-for="item in workspaceChoices" :key="item.key" type="button" class="ct-btn"
        :class="{ active: workspace === item.key }" :aria-pressed="workspace === item.key"
        @click="selectWorkspace(item.key)">{{ item.label }}</button>
    </nav>
    <ChartPeriodView v-if="workspace !== 'candles'" :mode="workspace" :symbol="store.selectedChartSymbol"
      :manifest="store.manifest" :dataset-version="store.datasetVersion" />

    <!-- 1. APPLE STOCKS PRO TOP TICKER BAR -->
    <div v-show="workspace === 'candles'" class="terminal-shell">
    <div class="ticker-bar">
      <div class="ticker-left">
        <el-select
          v-model="store.selectedChartSymbol"
          size="small"
          class="sym-select"
          style="width: 118px"
        >
          <el-option v-for="s in store.activeSymbols" :key="s" :label="s" :value="s" />
        </el-select>

        <div class="price-block mono">
          <span class="big-price" :class="priceChangeClass">
            {{ Number.isFinite(latestBar?.c) ? formatP(latestBar.c) : '—' }}
          </span>
          <div class="range-move">
            <span class="pct-pill" :class="priceChangeClass">
              已加载区间 {{ priceChangePct == null ? '—' : (priceChangePct >= 0 ? '+' : '') + priceChangePct.toFixed(2) + '%' }}
            </span>
            <span v-if="loadedRange" class="range-time">{{ loadedRange }}</span>
          </div>
        </div>

        <div class="ticker-stats mono">
          <div class="stat-item">
            <span class="st-lbl">区间最高</span>
            <span class="st-val">{{ sessionHigh != null ? formatP(sessionHigh) : '--' }}</span>
          </div>
          <div class="stat-item">
            <span class="st-lbl">区间最低</span>
            <span class="st-val">{{ sessionLow != null ? formatP(sessionLow) : '--' }}</span>
          </div>
          <div class="stat-item">
            <span class="st-lbl">筹码 POC</span>
            <span class="st-val" :style="{ color: pal.accentGold }">{{ vpData ? formatP(vpData.pocPrice) : '--' }}</span>
          </div>
          <div class="stat-item">
            <span class="st-lbl">RSI(14)</span>
            <span class="st-val" :style="{ color: rsiColor(latestBar?.rsi) }">
              {{ latestBar?.rsi != null ? latestBar.rsi.toFixed(1) : '--' }}
            </span>
          </div>
          <div class="stat-item">
            <span class="st-lbl">当前状态</span>
            <span v-if="latestBar" class="st-badge" :class="`reg-tag-${latestBar.alpharsix}`">
              {{ DIR_ICON[latestBar.dir] }} {{ ALPHARSIX_CN[latestBar.alpharsix] || latestBar.alpharsix }}
            </span>
            <span v-else class="st-val">--</span>
          </div>
          <div class="stat-item">
            <span class="st-lbl">8周期共振</span>
            <span class="st-val" :style="{ color: alignColor(liveSnap?.overallAlignmentScore) }">
              {{ liveSnap ? (liveSnap.overallAlignmentScore > 0 ? `+${liveSnap.overallAlignmentScore}` : liveSnap.overallAlignmentScore) : '--' }}
            </span>
          </div>
        </div>
      </div>

      <div class="ticker-right">
        <button
          v-if="isGoldChart && !isFullscreen"
          class="ct-btn"
          :class="{ active: showCrossAssets }"
          :aria-expanded="showCrossAssets"
          title="展开或折叠黄金关联行情"
          @click="showCrossAssets = !showCrossAssets"
        >
          {{ showCrossAssets ? '收起关联行情' : '黄金关联行情' }}
        </button>
        <button
          v-if="!isFullscreen"
          class="ct-btn"
          :class="{ active: showMacroBar }"
          :aria-expanded="showMacroBar"
          title="展开或折叠跨资产宏观风向条"
          @click="showMacroBar = !showMacroBar"
        >
          {{ showMacroBar ? '收起宏观' : '宏观风向' }}
        </button>
        <el-button size="small" @click="multiTfModalRef?.open()">多周期同屏</el-button>
        <el-button v-if="store.apiOnline" size="small" @click="openNotesDrawer">
          复盘标注{{ chartNotes.length ? ` (${chartNotes.length})` : '' }}
        </el-button>
        <el-button v-if="store.apiOnline" size="small" :type="pickingAlertPrice ? 'primary' : 'default'"
          :disabled="!latestBar || !chartBatchCurrent" @click="toggleAlertPricePick()">
          {{ pickingAlertPrice ? '点击主图选择价格' : '设置价位预警' }}
        </el-button>
        <el-button
          size="small"
          class="apple-ai-btn"
          :loading="diagnosing"
          :disabled="!chartBatchCurrent"
          @click="runOnDemandDiagnose"
        >
          ✦ AI 诊断{{ pinnedBar ? ` (${formatBjtShort(pinnedBar.t)})` : '' }}
        </el-button>
        <button
          class="ct-btn"
          :title="themeStore.chartCanvasDark ? '切换 K 线画布为霜白浅色' : '恢复 K 线画布为深空黑'"
          @click="themeStore.toggleChartCanvasDark()"
        >
          {{ themeStore.chartCanvasDark ? '深空黑' : '霜白图' }}
        </button>
        <button class="ct-btn" title="导出当前 K 线复盘高清 PNG 图" @click="exportChartPng">
          导出PNG
        </button>
        <button class="ct-btn" @click="toggleFullscreen">
          {{ isFullscreen ? '退出全屏' : '全屏' }}
        </button>
      </div>
    </div>

    <!-- 2. TIMEFRAME, OVERLAY & SUB-CHART INDICATOR BAR (BINANCE / OKX STYLE) -->
    <div class="tf-bar">
      <div class="tf-tabs">
        <button
          v-for="tf in TFS"
          :key="tf"
          class="tf-tab"
          :class="{ active: store.selectedChartTf === tf }"
          @click="selectTf(tf)"
        >
          {{ tfLabel(tf) }}
        </button>
      </div>

      <div v-if="store.selectedChartTf === 'MICRO' && microSlices.length > 1" class="sep-grp">
        <el-select v-model="selectedSlice" size="small" style="width: 118px" @change="loadChartData">
          <el-option v-for="sl in microSlices" :key="sl" :label="sl" :value="sl" />
        </el-select>
      </div>

      <div class="divider-v" />

      <!-- Main chart overlay toggles -->
      <div class="toggle-grp">
        <span class="grp-lbl">主图:</span>
        <button
          v-for="item in OVERLAY_ITEMS"
          :key="item.key"
          type="button"
          class="pill-toggle"
          :class="{ on: visibleOverlays[item.key] }"
          :aria-pressed="visibleOverlays[item.key]"
          :disabled="cleanChart"
          @click="toggleOverlay(item.key)"
        >{{ item.label }}</button>
      </div>

      <div class="divider-v" />

      <!-- Sub-chart Binance/OKX mode tabs -->
      <div class="toggle-grp">
        <span class="grp-lbl">副图:</span>
        <button
          v-for="tab in SUB_TABS"
          :key="tab.key"
          class="pill-toggle sub"
          :class="{ on: subMode === tab.key }"
          :aria-pressed="subMode === tab.key"
          @click="selectSubMode(tab.key)"
        >
          {{ tab.label }}
        </button>
      </div>

      <!-- Zoom quick range presets -->
      <div class="zoom-presets">
        <button
          v-for="option in CANDLE_WINDOW_OPTIONS"
          :key="option.value"
          type="button"
          class="range-btn"
          @click="selectWindowCount(option.value)"
        >{{ option.label }}</button>
        <button type="button" class="range-btn" :class="{ active: cleanChart }" :aria-pressed="cleanChart"
          title="临时隐藏主图指标和标注，不修改默认配置" @click="toggleCleanChart">净图</button>
        <button type="button" class="range-btn reset" title="双击图表也可复位" @click="resetView">复位</button>
        <div class="divider-v" aria-hidden="true" />
        <button
          type="button"
          class="range-btn defaults-btn"
          :class="{ configured: chartPrefs.configured }"
          :title="chartPrefs.configured ? '编辑已保存的默认指标和根数' : '设置重启后使用的默认指标和根数'"
          aria-haspopup="dialog"
          @click="indicatorDefaultsOpen = true"
        >
          <el-icon aria-hidden="true"><Setting /></el-icon>
          默认指标
        </button>
      </div>
    </div>

    <ChartIndicatorDefaultsDialog
      v-model="indicatorDefaultsOpen"
      :current="currentIndicatorPrefs"
      @saved="applySavedDefaults"
    />

    <!-- On-Demand AI Diagnosis Result Banner -->
    <div v-if="diagResult" class="diag-banner">
      <div class="diag-top">
        <div>
          <el-tag :type="diagResult.vetoRecommended ? 'warning' : 'success'" size="small" style="margin-right: 8px">
            {{ diagResult.vetoRecommended ? '灰区否决建议' : '认同量化判定' }}
          </el-tag>
          <b>{{ diagResult.symbol }} · {{ tfLabel(diagResult.timeframe) }}</b>
          <span class="mono diag-meta">
            {{ formatBjt(diagResult.utcTimestampMs) }} BJT · AI={{ ALPHARSIX_CN[diagResult.aiAlpharsix] || diagResult.aiAlpharsix }} ({{ DIR_ICON[diagResult.aiDirection] }} {{ Math.round(diagResult.aiConfidence * 100) }}%)
          </span>
        </div>
        <el-button link size="small" @click="diagResult = null">关闭 ✕</el-button>
      </div>
      <div class="diag-reason">{{ diagResult.reasoningSummary }}</div>
      <div class="diag-tags">
        <span v-for="p in diagResult.keyPatterns" :key="p" class="diag-pattern-pill">{{ p }}</span>
        <span class="mono diag-foot">
          {{ diagResult.provider }}/{{ diagResult.model }} · {{ diagResult.fromCache ? 'SHA-256 缓存命中' : `${diagResult.latencyMs}ms` }}
        </span>
      </div>
    </div>

    <MarketFeedBadge :quote="displayMarketFeed" :threshold="displayMarketThreshold" :now-ms="feedClock"
      :candle-utc-ms="latestBar?.ct || latestBar?.t" />
    <div class="chart-tools">
      <button class="ct-btn" type="button" :aria-expanded="studyToolsOpen" @click="studyToolsOpen = !studyToolsOpen">研究图层与绘图</button>
      <div v-show="studyToolsOpen" class="chart-tools-panel">
        <div class="study-actions">
          <span>关键价位</span>
          <button v-for="item in levelChoices" :key="item.key" type="button" class="pill-toggle" :class="{ on: levelGroups[item.key] }"
            :aria-pressed="levelGroups[item.key]" :disabled="cleanChart" @click="levelGroups[item.key] = !levelGroups[item.key]">{{ item.label }}</button>
          <button class="pill-toggle" type="button" :aria-pressed="showConfluence" :disabled="cleanChart" @click="showConfluence = !showConfluence">共振依据</button>
          <button class="pill-toggle" type="button" @click="applyShortStudy">应用黄金短线（不保存）</button>
        </div>
        <div v-if="levelChoices.some(item => levelGroups[item.key])" class="study-meta">
          <span v-if="!shownStudyLevels.length">当前批次暂无所选的有效参考价位。</span>
          <template v-else>
            <span>该批次已知价位（按已观测 K 线统计），仅作当前参考</span>
            <span v-for="row in shownStudyLevels" :key="row.id"
              :title="row.source + ' · ' + formatBjt(row.periodStartUtcMs) + ' 至 ' + formatBjt(row.periodEndUtcMs) + ' BJT'">
              {{ row.label }} {{ formatP(row.price) }}{{ row.state === 'IN_PROGRESS' ? '（进行中）' : '' }}
              <template v-if="latestBar && Number.isFinite(latestBar.c)"> · 距 {{ formatP(Math.abs(row.price - latestBar.c)) }}</template>
            </span>
          </template>
        </div>
        <div v-if="showConfluence" class="study-meta">
          共振区依据（该批次）
          <span v-if="!confluenceDetails.length">—</span>
          <span v-for="(zone, i) in confluenceDetails" :key="i">{{ zone }}</span>
        </div>
        <div class="study-actions">
          <span>收盘形态</span>
          <button v-for="item in patternChoices" :key="item.key" type="button" class="pill-toggle" :class="{ on: patternGroups[item.key] }"
            :aria-pressed="patternGroups[item.key]" :disabled="cleanChart" @click="patternGroups[item.key] = !patternGroups[item.key]">{{ item.label }}</button>
          <button type="button" class="pill-toggle" :aria-pressed="trendLineStudy" :disabled="cleanChart" @click="trendLineStudy = !trendLineStudy">Supertrend</button>
          <button type="button" class="pill-toggle" :aria-pressed="keltnerStudy" :disabled="cleanChart" @click="keltnerStudy = !keltnerStudy">肯特纳通道</button>
        </div>
        <p v-if="patternChoices.some(item => patternGroups[item.key])" class="study-meta" role="status">
          只按已收盘数据确认，图上最多显示最近 24 处。形态、结构和背离不是交易信号。
        </p>
        <div class="study-actions">
          <label>量价来源
            <select v-model="weightBasis" aria-label="量价来源">
              <option value="REAL_VOLUME">核验成交量</option><option value="TICK_PROXY">核验报价次数（代理）</option>
            </select>
          </label>
          <label>筹码分布
            <select v-model="profileScope" aria-label="筹码分布范围">
              <option value="none">不叠加</option><option value="visible">可见区域</option><option value="selected">手选区间</option>
            </select>
          </label>
          <template v-if="profileScope === 'selected'">
            <button type="button" class="pill-toggle" :disabled="!pinnedBar || !chartBatchCurrent" @click="selectProfilePoint('from')">选中 K 线为起点</button>
            <button type="button" class="pill-toggle" :disabled="!pinnedBar || !chartBatchCurrent" @click="selectProfilePoint('to')">选中 K 线为终点</button>
          </template>
          <label>锚定均价
            <select v-model="vwapAnchorKind" aria-label="锚定均价">
              <option value="none">不叠加</option><option value="WEEKLY">UTC 周初</option><option value="MONTHLY">UTC 月初</option><option value="MANUAL">手选锚点</option>
            </select>
          </label>
          <button v-if="vwapAnchorKind === 'MANUAL'" type="button" class="pill-toggle" :disabled="!pinnedBar || !chartBatchCurrent"
            @click="manualVwapAt = pinnedBar.t">选中 K 线为锚点</button>
          <button type="button" class="pill-toggle" :aria-pressed="showActivity" @click="showActivity = !showActivity">量能活动</button>
        </div>
        <div class="study-meta">
          <span v-if="profileScope !== 'none'">区间筹码：{{ selectedProfile?.status === 'READY'
            ? '近似 POC ' + formatP(selectedProfile.poc) + ' · VAL ' + formatP(selectedProfile.val) + ' · VAH ' + formatP(selectedProfile.vah)
            : volumeReason(selectedProfile?.reason, profileScope === 'selected' ? '请在图上选起点、终点' : '未取得可用区间') }}</span>
          <span v-if="vwapAnchorKind !== 'none'">锚定均价：{{ selectedVwap?.status === 'READY' && selectedVwap.anchorUtcMs != null
            ? formatBjt(selectedVwap.anchorUtcMs) + ' BJT 起算 · ' + (weightBasis === 'TICK_PROXY' ? '报价次数加权代理' : '成交量加权')
            : volumeReason(selectedVwap?.reason, '请先选锚点或等待合格数据') }}</span>
          <span v-if="showActivity">量能活动：{{ selectedActivity?.status === 'READY' && selectedActivity.ratio != null
            ? selectedActivity.ratio.toFixed(2) + '× 前 20 根中位数（不是主力资金流）' : volumeReason(selectedActivity?.reason, '无合格来源') }}</span>
        </div>
        <ChartDrawingToolbar ref="drawingToolbar" :symbol="store.selectedChartSymbol" :timeframe="store.selectedChartTf"
          :disabled="!chartBatchCurrent || cleanChart || workspace !== 'candles'" @change="setDrawings" @capture="captureDrawing" />
        <div v-if="isGoldChart" class="study-meta">原生双边报价：{{ nativeState.status === 'UNAVAILABLE' ? '未接入可验证的实时来源' : '不可用' }} · 点差 — · 5 秒位移 — · 10 秒位移 —</div>
      </div>
    </div>
    <div v-if="chartRefreshWarning" class="chart-refresh">
      <el-alert :title="chartRefreshWarning" type="warning" :closable="false" />
      <button v-if="publication && store.selectedChartSymbol && (store.selectedChartTf !== 'MICRO' || microSlices.length)"
        type="button" class="range-btn" @click="loadChartData">重试读取</button>
    </div>

    <!-- 3. DEEP SPACE OLED / OPTIONAL LIGHT CHART CANVAS CONTAINER -->
    <div class="canvas-shell" @dblclick="resetView">
      <!-- DataZoom-Synchronized Higher-Timeframe Top Ribbon -->
      <div v-if="visibleOverlays.ribbon" class="ribbon-strip">
        <div class="ribbon-rows">
          <div v-for="htf in ['M15', 'H1', 'H4']" :key="htf" class="ribbon-row">
            <span class="ribbon-tf mono">{{ htf }}</span>
            <div class="ribbon-track">
              <div
                v-for="(seg, idx) in computeRibbonBlocks(htf)"
                :key="idx"
                class="ribbon-seg"
                :style="{ left: seg.leftPct + '%', width: seg.widthPct + '%', background: pal.alpharsixSolid[seg.alpharsix] }"
                :title="`${htf}: ${ALPHARSIX_CN[seg.alpharsix] || seg.alpharsix} (${DIR_CN[seg.direction] || seg.direction})`"
              />
            </div>
          </div>
        </div>
      </div>

      <!-- Fixed Top-Left Live OHLC + Overlay HUD -->
      <div v-if="displayBar" class="ohlc-hud mono" :style="{ top: visibleOverlays.ribbon ? '48px' : '10px' }">
        <div class="hud-line">
          <span class="hud-time">{{ formatBjt(displayBar.t) }} BJT</span>
          <span>开 <b :class="barDirClass(displayBar)">{{ formatP(displayBar.o) }}</b></span>
          <span>高 <b :class="barDirClass(displayBar)">{{ formatP(displayBar.h) }}</b></span>
          <span>低 <b :class="barDirClass(displayBar)">{{ formatP(displayBar.l) }}</b></span>
          <span>收 <b :class="barDirClass(displayBar)">{{ formatP(displayBar.c) }}</b></span>
          <span>涨跌 <b :class="barDirClass(displayBar)">{{ formatBarDelta(displayBar) }}</b></span>
          <span>振幅 <b class="hud-dim">{{ formatBarAmp(displayBar) }}</b></span>
          <span class="hud-reg" :style="{ color: pal.alpharsixSolid[displayBar.alpharsix] || pal.axisLabel }">
            {{ DIR_ICON[displayBar.dir] }} {{ ALPHARSIX_CN[displayBar.alpharsix] || displayBar.alpharsix }} {{ Math.round(displayBar.conf * 100) }}%
          </span>
        </div>

        <div class="hud-line sub-hud">
          <template v-if="visibleOverlays.ema">
            <span :style="{ color: pal.accentGold }">EMA9: {{ formatOpt(displayBar.ema9) }}</span>
            <span :style="{ color: pal.accentPurple }">EMA21: {{ formatOpt(displayBar.ema21) }}</span>
            <span :style="{ color: pal.accentBlue }">EMA55: {{ formatOpt(displayBar.ema55) }}</span>
            <span :style="{ color: pal.accentGray }">EMA200: {{ formatOpt(displayBar.ema200) }}</span>
          </template>
          <template v-if="visibleOverlays.boll">
            <span class="hud-sep">|</span>
            <span :style="{ color: pal.accentOrange }">BOLL UP: {{ formatOpt(displayBar.bollUp) }}</span>
            <span :style="{ color: pal.accentGold }">MID: {{ formatOpt(displayBar.bollMid) }}</span>
            <span :style="{ color: pal.accentOrange }">DN: {{ formatOpt(displayBar.bollLow) }}</span>
          </template>
          <template v-if="visibleOverlays.vwap">
            <span class="hud-sep">|</span>
            <span :style="{ color: pal.accentTeal }">VWAP: {{ formatOpt(displayBar.vwap) }}</span>
          </template>
          <template v-if="visibleOverlays.vpvr && vpData">
            <span class="hud-sep">|</span>
            <span :style="{ color: pal.accentGold }">POC: {{ formatP(vpData.pocPrice) }}</span>
            <span :style="{ color: pal.accentGray }">VA: [{{ formatP(vpData.valPrice) }}, {{ formatP(vpData.vahPrice) }}]</span>
          </template>
          <template v-if="visibleOverlays.keyLevels && keyLevelsData?.bullBearPivot">
            <span class="hud-sep">|</span>
            <span :style="{ color: pal.accentPurple }">分水岭: {{ formatP(keyLevelsData.bullBearPivot) }}</span>
          </template>
          <template v-if="displayBar.bombDir && displayBar.bombDir !== 'NONE'">
            <span class="hud-sep">|</span>
            <span :style="{ color: displayBar.bombDir === 'BULLISH' ? pal.up : pal.down, fontWeight: 700 }">
              ⚡{{ displayBar.bombReason }}
            </span>
          </template>
          <span class="hud-hint">滚轮缩放 · 拖拽平移 · 双击复位 · 单击锁K线</span>
        </div>
      </div>

      <!-- Sub-Chart Floating Label Strip -->
      <div v-if="displayBar" class="sub-hud-bar mono">
        <template v-if="subMode === 'MACD'">
          <span class="sub-title">MACD(12,26,9)</span>
          <span :style="{ color: pal.accentGold }">DIF: {{ formatDec(displayBar.macd, 5) }}</span>
          <span :style="{ color: pal.accentPurple }">DEA: {{ formatDec(displayBar.macdSig, 5) }}</span>
          <span :style="{ color: (displayBar.macdHist ?? 0) >= 0 ? pal.up : pal.down }">
            HIST: {{ formatDec(displayBar.macdHist, 5) }}
          </span>
        </template>
        <template v-else-if="subMode === 'RSI'">
          <span class="sub-title">RSI(14)</span>
          <span :style="{ color: rsiColor(displayBar.rsi) }">RSI14: {{ formatDec(displayBar.rsi, 2) }}</span>
          <span :style="{ color: pal.down }">超买 &gt; 70</span>
          <span :style="{ color: pal.up }">超卖 &lt; 30</span>
        </template>
        <template v-else-if="subMode === 'KDJ'">
          <span class="sub-title">KDJ(9,3,3)</span>
          <span :style="{ color: pal.accentGold }">K: {{ formatDec(displayBar.kdjK, 2) }}</span>
          <span :style="{ color: pal.accentBlue }">D: {{ formatDec(displayBar.kdjD, 2) }}</span>
          <span :style="{ color: pal.accentPurple }">J: {{ formatDec(displayBar.kdjJ, 2) }}</span>
        </template>
        <template v-else-if="subMode === 'VOL'">
          <span class="sub-title">VOL 成交量</span>
          <span :class="barDirClass(displayBar)">量: {{ formatDec(displayBar.vol, 1) }}</span>
          <span :style="{ color: pal.accentGold }">量比: {{ formatDec(displayBar.volRatio, 2) }}x</span>
        </template>
        <template v-else-if="subMode === 'ORDERFLOW'">
          <span class="sub-title">近似订单流 ({{ displayBar.ofMode || 'BAR_PROXY' }})</span>
          <span :style="{ color: (displayBar.ofDelta ?? 0) >= 0 ? pal.up : pal.down }">
            Delta: {{ formatDec(displayBar.ofDelta, 1) }}
          </span>
          <span :style="{ color: pal.accentGold }">日内 CVD: {{ formatDec(displayBar.ofCvd, 1) }}</span>
          <span :style="{ color: pal.accentBlue }">买压比: {{ displayBar.ofBuyRatio != null ? (displayBar.ofBuyRatio * 100).toFixed(0) + '%' : '--' }}</span>
        </template>
        <template v-else-if="subMode === 'ATR'">
          <span class="sub-title">Wilder ATR(14)</span>
          <span>{{ formatDec(displayBar.atr14, 2) }} {{ isGoldChart ? 'USD／盎司' : '报价单位' }} · 当前已载入区间预热</span>
        </template>
        <template v-else>
          <span class="sub-title">量化状态特征</span>
          <span :style="{ color: pal.accentBlue }">R_ATR: {{ displayBar.atrRatio }}</span>
          <span :style="{ color: pal.up }">ER: {{ displayBar.er }}</span>
          <span :style="{ color: pal.accentGold }">ADX: {{ displayBar.adx ?? '--' }}</span>
          <span :style="{ color: pal.accentOrange }">CHOP: {{ displayBar.chop ?? '--' }}</span>
          <span :style="{ color: pal.accentPurple }">{{ store.selectedChartTf === 'MICRO' ? 'BOCPD' : 'Wick' }}: {{ displayBar.extra }}</span>
        </template>
      </div>

      <!-- Unified Single-Instance Multi-Grid ECharts Canvas (Main + VPVR + Sub 100% Locked) -->
      <div ref="chartRef" class="echarts-host" :style="{ height: chartHeight }" />
    </div>
    </div>
    <CustomAlertDialog ref="customAlertDialog" />
    <MultiTfSplitModal ref="multiTfModalRef" :symbol="store.selectedChartSymbol" :manifest="store.manifest" @focus="selectTf" />

    <!-- F7: CHART REVIEW NOTES DRAWER -->
    <el-drawer v-model="notesDrawerOpen" :title="`📝 复盘标注 · ${store.selectedChartSymbol} ${tfLabel(store.selectedChartTf)}`" size="420px">
      <div style="display: flex; flex-direction: column; gap: 10px">
        <div class="mono" style="font-size: 12px; color: var(--text-secondary)">
          锚定 K 线: {{ pinnedBar ? `${formatBjt(pinnedBar.t)} BJT · 价 ${formatP(pinnedBar.c)}` : (latestBar ? `最新 K 线 ${formatBjt(latestBar.t)} · 价 ${formatP(latestBar.c)}` : '--') }}
        </div>
        <div style="display: flex; gap: 8px">
          <el-select v-model="newNoteTag" size="small" style="width: 130px">
            <el-option label="突破确认" value="突破确认" />
            <el-option label="扫损反转" value="扫损反转" />
            <el-option label="假信号复盘" value="假信号复盘" />
            <el-option label="资金炸弹" value="资金炸弹" />
            <el-option label="复盘笔记" value="复盘笔记" />
          </el-select>
          <el-input v-model="newNoteContent" size="small" placeholder="输入复盘观察与结论..." @keyup.enter="submitChartNote" />
          <el-button size="small" type="primary" :loading="savingNote" @click="submitChartNote">保存</el-button>
        </div>

        <el-empty v-if="!chartNotes.length" description="当前品种周期暂无复盘标注" />
        <div v-else style="display: flex; flex-direction: column; gap: 8px; margin-top: 4px">
          <div
            v-for="n in chartNotes"
            :key="n.id"
            style="border: 1px solid var(--border-hairline); border-radius: 8px; padding: 8px 10px; background: var(--bg-subtle)"
          >
            <div style="display: flex; justify-content: space-between; align-items: center; margin-bottom: 4px">
              <div style="display: flex; align-items: center; gap: 6px">
                <el-tag size="small" effect="plain">{{ n.tag }}</el-tag>
                <span class="mono" style="font-size: 11px; color: var(--text-secondary)">
                  {{ formatBjt(n.barUtcMs) }} · {{ n.price }}
                </span>
              </div>
              <el-button link type="danger" size="small" @click="deleteChartNote(n.id)">删除</el-button>
            </div>
            <div style="font-size: 12.5px; color: var(--text-primary); line-height: 1.5">{{ n.content }}</div>
          </div>
        </div>
      </div>
    </el-drawer>
  </div>
</template>

<script setup lang="ts">
import { assessmentMarkerAnchor } from '@/utils/assessmentMarker';
import { useCopilotPageContext } from '@/composables/useCopilotPageContext';
import { ref, reactive, computed, watch, onMounted, onUnmounted, nextTick } from 'vue';
import MarketFeedBadge from '@/components/MarketFeedBadge.vue';
import type { MarketFeedQuote } from '@/utils/marketFeed';
import { usePolling } from '@/composables/usePolling';
import { createLatestRequestGuard } from '@/composables/latestRequest';
import * as echarts from '@/utils/echarts';
import { ElMessage } from 'element-plus';
import { Setting } from '@element-plus/icons-vue';
import { useAlpharsixStore } from '@/stores/alpharsixStore';
import { useThemeStore } from '@/stores/themeStore';
import { getChartPalette } from '@/styles/chartTheme';
import { apiRequest, fetchDataJson, TFS, tfLabel, ALPHARSIX_CN, DIR_ICON, DIR_CN, formatBjt } from '@/api/client';
import MacroWindBar from '@/components/MacroWindBar.vue';
import GoldCrossAssetBar from '@/components/GoldCrossAssetBar.vue';
import { isGoldChartSymbol } from '@/api/crossAssets';
import CustomAlertDialog from '@/components/CustomAlertDialog.vue';
import { dashboardAsset } from '@/utils/dashboardPublication';
import MultiTfSplitModal from '@/components/MultiTfSplitModal.vue';
import { appendKeyLevelsOverlay } from '@/components/chart/keyLevelsOverlay';
import { buildCapitalBombSeries, buildOrderFlowSubSeries } from '@/components/chart/orderFlowLayer';

import ChartDrawingToolbar from '@/components/chart/ChartDrawingToolbar.vue';
import { drawingSegments, type ChartDrawing } from '@/utils/chartDrawings';
import { analyzePriceAction, type PriceActionCategory, type PriceActionKind } from '@/components/chart/priceAction';
import { readStudyLevels, type StudyLevelGroup } from '@/components/chart/referenceStudyLevels';
import { trendStudyLayers } from '@/components/chart/trendStudyLayers';
import { activityRatio, anchoredVwap, rangeVolumeProfile, type VolumeBasis, type VwapAnchor } from '@/utils/chartVolumeTools';
import { evaluateNativeQuoteDiagnostics } from '@/components/chart/nativeQuoteDiagnostics';
import ChartPeriodView from '@/components/chart/ChartPeriodView.vue';
import ChartIndicatorDefaultsDialog from '@/components/chart/ChartIndicatorDefaultsDialog.vue';
import { useChartIndicatorPrefStore } from '@/stores/chartIndicatorPrefStore';
import { OVERLAY_ITEMS, SUB_TABS, CANDLE_WINDOW_OPTIONS } from '@/config/chartIndicators';
import type { OverlayKey, SubMode, CandleWindow, ChartIndicatorPrefs } from '@/config/chartIndicators';

const store = useAlpharsixStore();
useCopilotPageContext('chart', () => ({
  symbol: store.selectedChartSymbol, timeframe: store.selectedChartTf
}));
const themeStore = useThemeStore();
const chartRef = ref<HTMLElement | null>(null);
const pal = computed(() => getChartPalette(themeStore.chartCanvasDark));
const MONO_FONT = '"SF Mono", ui-monospace, SFMono-Regular, Menlo, Consolas, monospace';
const showMacroBar = ref(false);
const showCrossAssets = ref(true);
const isGoldChart = computed(() => isGoldChartSymbol(store.selectedChartSymbol));
const selectedSlice = ref('');
const pickingAlertPrice = ref(false);
const studyToolsOpen = ref(false);
const drawingToolbar = ref<InstanceType<typeof ChartDrawingToolbar> | null>(null);
const drawings = ref<ChartDrawing[]>([]);
const drawingCapture = ref(false);
const levelChoices = [
  {key: 'day', label: '前日高低收'}, {key: 'week', label: '前周／前月'}, {key: 'session', label: '亚欧美盘'},
] as const;
const patternChoices = [
  {key: 'candles', label: 'Pin Bar／孕线／吞没'},
  {key: 'structure', label: '结构突破／扫回'},
  {key: 'breakout', label: '突破回踩'},
  {key: 'divergence', label: 'RSI／MACD 背离'},
] as const;
const levelGroups = reactive<Record<StudyLevelGroup, boolean>>({day:false,week:false,session:false});
const patternGroups = reactive<Record<PriceActionCategory, boolean>>({candles:false,structure:false,breakout:false,divergence:false});
const trendLineStudy = ref(false);
const keltnerStudy = ref(false);
const showConfluence = ref(false);
const weightBasis = ref<VolumeBasis>('REAL_VOLUME');
const profileScope = ref<'none'|'visible'|'selected'>('none');
const profileFrom = ref<number>();
const profileTo = ref<number>();
const vwapAnchorKind = ref<VwapAnchor['kind']|'none'>('none');
const manualVwapAt = ref<number>();
const showActivity = ref(false);
function selectProfilePoint(which: 'from'|'to') {
  const time = pinnedBar.value?.t;
  if (!Number.isSafeInteger(time) || !chartBatchCurrent.value) return;
  if (which === 'from') profileFrom.value = time;
  else profileTo.value = time;
}
function volumeReason(reason: string | null | undefined, fallback: string) {
  if (!reason) return fallback;
  if (['UNKNOWN_VOLUME_PROVENANCE','VOLUME_MODE_MISMATCH','MIXED_VOLUME_MODES','INVALID_VOLUME'].includes(reason)) return '暂无所选口径的核验量；不使用原有估算量代替';
  if (reason === 'ANCHOR_NOT_COVERED') return '数据未覆盖锚点';
  if (reason === 'INSUFFICIENT_BASELINE') return '预热样本不足';
  if (reason === 'INVALID_ANCHOR') return '请先选一根有效 K 线';
  return '当前区间数据不足或无法核验';
}
const nativeState = evaluateNativeQuoteDiagnostics(null, null, Date.now());
function toggleAlertPricePick() {
  if (drawingCapture.value) drawingToolbar.value?.cancel();
  pickingAlertPrice.value = !pickingAlertPrice.value;
}
function captureDrawing(value: boolean) {
  drawingCapture.value = value;
  if (value) pickingAlertPrice.value = false;
}
function setDrawings(next: ChartDrawing[]) {
  drawings.value = next;
  if (chart) renderUnifiedChart();
}
const studyLabels: Record<PriceActionKind, string> = {
  PIN_BAR:'Pin Bar', HARAMI:'孕线', INSIDE_BAR:'内包线', ENGULFING:'吞没',
  STRUCTURE_BREAK:'结构突破', SWEEP_RECLAIM:'扫回', BREAKOUT_RETEST:'突破回踩',
  RSI_DIVERGENCE:'RSI 背离', MACD_DIVERGENCE:'MACD 背离', VOLUME_PROXY_DIVERGENCE:'相对量代理背离',
};
const customAlertDialog = ref<InstanceType<typeof CustomAlertDialog> | null>(null);
const multiTfModalRef = ref<InstanceType<typeof MultiTfSplitModal> | null>(null);
const notesDrawerOpen = ref(false);
const chartNotes = ref<any[]>([]);
const noteRequests = createLatestRequestGuard();
const noteScope = computed(() => JSON.stringify([store.selectedChartSymbol, store.selectedChartTf]));
function beginNoteRequest() {
  const key = noteScope.value;
  const current = noteRequests.begin();
  return () => current() && key === noteScope.value;
}
// ECharts custom tooltip formatters return HTML. Keep review-note text out
// of the HTML markup, including the marker name used by default tooltips.
function escapeChartNoteText(value: unknown): string {
  const text = typeof value === 'string' ? value : '';
  return text.replaceAll('&', '&amp;').replaceAll('<', '&lt;')
    .replaceAll('>', '&gt;').replaceAll('"', '&quot;').replaceAll("'", '&#39;');
}
const newNoteTag = ref('复盘笔记');
const newNoteContent = ref('');
const savingNote = ref(false);

async function loadChartNotes() {
  if (!store.apiOnline || !store.selectedChartSymbol || savingNote.value) return;
  const current = beginNoteRequest();
  try {
    const res = await apiRequest(
      `/chart/notes?symbol=${encodeURIComponent(store.selectedChartSymbol)}&timeframe=${encodeURIComponent(store.selectedChartTf)}`
    );
    if (!current()) return;
    chartNotes.value = Array.isArray(res?.notes) ? res.notes : [];
    renderUnifiedChart();
  } catch {
    if (current()) chartNotes.value = [];
  }
}

function exportChartPng() {
  if (!chart) {
    ElMessage.warning('当前无可导出的图表');
    return;
  }
  try {
    const dataUrl = chart.getDataURL({
      type: 'png',
      pixelRatio: 2,
      backgroundColor: pal.value.canvasBg
    });
    const a = document.createElement('a');
    a.href = dataUrl;
    a.download = `${store.selectedChartSymbol}_${tfLabel(store.selectedChartTf)}_${new Date().toISOString().slice(0, 16).replace(/[:T]/g, '-')}.png`;
    document.body.appendChild(a);
    a.click();
    document.body.removeChild(a);
    ElMessage.success('高清复盘图表 PNG 已开始下载');
  } catch (e: any) {
    ElMessage.error(`导出失败: ${e.message}`);
  }
}

function openNotesDrawer() {
  notesDrawerOpen.value = true;
  loadChartNotes();
}

async function submitChartNote() {
  const anchor = pinnedBar.value || latestBar.value;
  if (!newNoteContent.value.trim() || !anchor || !chartBatchCurrent.value || savingNote.value) return;
  const current = beginNoteRequest();
  savingNote.value = true;
  try {
    const res = await apiRequest('/chart/notes', 'POST', {
      symbol: store.selectedChartSymbol,
      timeframe: store.selectedChartTf,
      barUtcMs: anchor.t,
      price: anchor.c,
      tag: newNoteTag.value,
      content: newNoteContent.value.trim()
    });
    if (!current()) return;
    chartNotes.value = Array.isArray(res?.notes) ? res.notes : chartNotes.value;
    newNoteContent.value = '';
    renderUnifiedChart();
    ElMessage.success('复盘标注已保存并钉在主图 K 线上');
  } catch (e: any) {
    if (current()) ElMessage.error(e.message || '保存失败');
  } finally {
    if (current()) savingNote.value = false;
  }
}

async function deleteChartNote(id: string) {
  if (savingNote.value) return;
  const current = beginNoteRequest();
  savingNote.value = true;
  try {
    await apiRequest(`/chart/notes/${encodeURIComponent(id)}`, 'DELETE');
    if (!current()) return;
    chartNotes.value = chartNotes.value.filter((n) => n.id !== id);
    renderUnifiedChart();
  } catch (e: any) {
    if (current()) ElMessage.error(e.message || '删除失败');
  } finally {
    if (current()) savingNote.value = false;
  }
}

const chartPrefs = useChartIndicatorPrefStore();
const overlays = reactive({ ...chartPrefs.defaults.overlays });
const cleanChart = ref(false);
const hiddenOverlays = Object.fromEntries(OVERLAY_ITEMS.map(item => [item.key, false])) as Record<OverlayKey, boolean>;
const visibleOverlays = computed(() => cleanChart.value ? hiddenOverlays : overlays);
const subMode = ref<SubMode>(chartPrefs.defaults.subMode);
const indicatorDefaultsOpen = ref(false);
let hasManualIndicatorOverride = false;
let hasManualZoomOverride = false;
const windowPreset = ref<CandleWindow | null>(chartPrefs.defaults.candleWindow);
const isFullscreen = ref(false);
const workspaceChoices = [{ key: 'candles', label: 'K 线' }, { key: 'intraday', label: '分时' }, { key: 'long', label: '多周期研究' }] as const;
type Workspace = (typeof workspaceChoices)[number]['key'];
const workspace = ref<Workspace>('candles');
function selectWorkspace(next: Workspace) {
  if (workspace.value === next) return;
  workspace.value = next;
  pickingAlertPrice.value = false;
  if (next === 'candles') void nextTick(() => chart?.resize());
}

const payload = ref<any>(null);
const displayMarketFeed = ref<MarketFeedQuote>();
const displayMarketThreshold = ref<number>();
const feedClock = ref(Date.now());
usePolling(() => {
  feedClock.value = Date.now();
  if (chartRefreshWarning.value && !pendingChart) void loadChartData();
}, 5_000, { immediate: false });
usePolling(() => {
  if (store.apiOnline && document.visibilityState !== 'hidden') return store.refreshCalendarEvents();
}, 60_000, { immediate: false });
const zoomStartIdx = ref(0);
const zoomEndIdx = ref(0);
const hoverIdx = ref(-1);
const selectedBarIdx = ref(-1);
const diagnosing = ref(false);
const diagResult = ref<any>(null);

let chart: echarts.ECharts | null = null;
let pinnedToRight = true;
let activeChartKey = '';
let lastLoadedKey = '';
let pendingChart: { key: string; controller: AbortController } | undefined;

function cancelChartRequest() {
  pendingChart?.controller.abort();
  pendingChart = undefined;
}
const diagnosisRequests = createLatestRequestGuard();
const chartSlice = computed(() => store.selectedChartTf === 'MICRO' ? selectedSlice.value : 'all');
const publication = computed(() => store.manifest?.runId);
const chartBatchCurrent = computed(() => !!publication.value && payload.value?.runId === publication.value
  && payload.value.symbol === store.selectedChartSymbol && payload.value.timeframe === store.selectedChartTf
  && payload.value.slice === chartSlice.value);
const chartRefreshWarning = ref('');
const chartCutoff = computed(() => {
  const n = store.manifest?.updatedAtUtcMs ?? store.manifest?.createdAtUtcMs;
  return typeof n === 'number' && Number.isSafeInteger(n) && n > 0 && chartBatchCurrent.value ? n : 0;
});
const shownStudyLevels = computed(() => readStudyLevels(payload.value?.referenceLevels, chartCutoff.value)
  .filter(level => levelGroups[level.group]));
const patternMarks = computed(() => {
  const categories = patternChoices.map(option => option.key).filter(key => patternGroups[key]);
  if (!chartCutoff.value || !categories.length || cleanChart.value) return [];
  const minutes: Record<string, number> = { MICRO:1, M5:5, M10:10, M15:15, M30:30, H1:60, H4:240, D1:1440 };
  return analyzePriceAction(bars.value.slice(-2000), {categories, asOfUtcMs: chartCutoff.value,
    maxGapMs: (minutes[store.selectedChartTf] ?? 1) * 60_000 * 2});
});
const trendStudies = computed(() => {
  if (!chartCutoff.value || cleanChart.value || (!trendLineStudy.value && !keltnerStudy.value)) return [];
  const minutes: Record<string, number> = { MICRO:1, M5:5, M10:10, M15:15, M30:30, H1:60, H4:240, D1:1440 };
  return trendStudyLayers(bars.value, chartCutoff.value, (minutes[store.selectedChartTf] ?? 1) * 120_000);
});
const confluenceDetails = computed(() => {
  const data = payload.value?.keyLevels;
  if (!chartCutoff.value || !Number.isSafeInteger(data?.utcMs) || data.utcMs > chartCutoff.value
      || !Array.isArray(data?.confluenceZones)) return [];
  return data.confluenceZones.slice(0, 6).filter((zone: any) => Number.isFinite(zone.centerPrice))
    .map((zone: any) => `${formatP(zone.centerPrice)}：${typeof zone.summary === 'string' ? zone.summary.slice(0, 120) : '已聚合关键价位'}`);
});

const bars = computed<any[]>(() => payload.value?.bars || []);
const currentIndicatorPrefs = computed<ChartIndicatorPrefs>(() => {
  const visible = Math.max(1, zoomEndIdx.value - zoomStartIdx.value + 1);
  const closest = CANDLE_WINDOW_OPTIONS
    .filter(option => option.value !== 0)
    .reduce((best, option) => Math.abs(option.value - visible) < Math.abs(best.value - visible) ? option : best);
  return {
    overlays: { ...overlays },
    subMode: subMode.value,
    candleWindow: windowPreset.value ?? (visible >= bars.value.length ? 0 : closest.value),
  };
});
const vpData = computed<any>(() => payload.value?.volumeProfile || null);
const keyLevelsData = computed<any>(() => payload.value?.keyLevels || null);
const selectedProfile = computed(() => {
  if (!chartCutoff.value || profileScope.value === 'none' || !bars.value.length) return null;
  let fromIndex = zoomStartIdx.value, toIndexExclusive = zoomEndIdx.value+1;
  if (profileScope.value === 'selected') {
    const a = bars.value.findIndex(b=>b.t===profileFrom.value), b = bars.value.findIndex(b=>b.t===profileTo.value);
    if (a < 0 || b < 0) return null;
    fromIndex = Math.min(a,b); toIndexExclusive = Math.max(a,b)+1;
  }
  return rangeVolumeProfile(bars.value,{fromIndex,toIndexExclusive},chartCutoff.value,weightBasis.value);
});
const selectedVwap = computed(() => vwapAnchorKind.value === 'none' || chartCutoff.value === 0 ? null
  : anchoredVwap(bars.value,{kind:vwapAnchorKind.value,utcMs:manualVwapAt.value},chartCutoff.value,weightBasis.value));
const selectedActivity = computed(() => showActivity.value && chartCutoff.value
  ? activityRatio(bars.value,chartCutoff.value,weightBasis.value) : null);
watch([selectedProfile, selectedVwap], () => { if (chart && !cleanChart.value) void nextTick(renderUnifiedChart); });
watch(() => [noteScope.value, chartSlice.value], () => { profileFrom.value = profileTo.value = manualVwapAt.value = undefined; });

const priceDecimals = computed(() => {
  const symMeta = (store.manifest?.symbols || []).find((s: any) => s.symbol === store.selectedChartSymbol);
  if (symMeta?.pipSize != null) {
    if (symMeta.pipSize >= 0.1) return 2;
    if (symMeta.pipSize >= 0.01) return 3;
    return 5;
  }
  const c = bars.value[bars.value.length - 1]?.c ?? 1;
  return c > 50 ? 2 : 5;
});

const latestBar = computed(() => (bars.value.length ? bars.value[bars.value.length - 1] : null));
const firstBar = computed(() => (bars.value.length ? bars.value[0] : null));

const priceChangePct = computed(() => {
  const open = firstBar.value?.o;
  const close = latestBar.value?.c;
  if (!Number.isFinite(open) || open <= 0 || !Number.isFinite(close)) return null;
  const pct = ((close - open) / open) * 100;
  return Number.isFinite(pct) ? pct : null;
});
const priceChangeClass = computed(() => priceChangePct.value == null ? '' : priceChangePct.value >= 0 ? 'up' : 'down');
const loadedRange = computed(() => {
  const start = firstBar.value?.t;
  const end = latestBar.value?.t;
  if (!Number.isFinite(start) || !Number.isFinite(end) || start <= 0 || end < start) return '';
  const format = (ms: number) => new Date(ms + 8 * 3600_000).toISOString().replace('T', ' ').slice(0, 16);
  if (!Number.isFinite(new Date(end + 8 * 3600_000).valueOf())) return '';
  return start === end ? format(start) + ' BJT' : format(start) + ' 至 ' + format(end) + ' BJT';
});

const sessionHigh = computed(() => {
  if (!bars.value.length) return null;
  let hi = -Infinity;
  for (const b of bars.value) if (b.h > hi) hi = b.h;
  return hi;
});

const sessionLow = computed(() => {
  if (!bars.value.length) return null;
  let lo = Infinity;
  for (const b of bars.value) if (b.l < lo) lo = b.l;
  return lo;
});

const liveSnap = computed(() => chartBatchCurrent.value && store.matrixData?.runId === publication.value
  ? store.matrixData?.latestBySymbol?.[store.selectedChartSymbol] || null : null);

const microSlices = computed<string[]>(() => {
  const m = (store.manifest?.symbols || []).find((s: any) => s.symbol === store.selectedChartSymbol);
  return m?.microSlices || [];
});

const displayIdx = computed(() => {
  if (!bars.value.length) return -1;
  if (hoverIdx.value >= 0 && hoverIdx.value < bars.value.length) return hoverIdx.value;
  if (selectedBarIdx.value >= 0 && selectedBarIdx.value < bars.value.length) return selectedBarIdx.value;
  return bars.value.length - 1;
});

const displayBar = computed(() => (displayIdx.value >= 0 ? bars.value[displayIdx.value] : null));
const pinnedBar = computed(() =>
  selectedBarIdx.value >= 0 && selectedBarIdx.value < bars.value.length ? bars.value[selectedBarIdx.value] : null
);

const diagnosisScope = computed(() => chartBatchCurrent.value
  ? JSON.stringify([publication.value, noteScope.value, chartSlice.value, (pinnedBar.value || latestBar.value)?.t]) : '');

const chartHeight = computed(() => (isFullscreen.value ? 'calc(100vh - 188px)' : 'calc(100vh - 245px)'));

function formatP(v: number) {
  return Number(v).toFixed(priceDecimals.value);
}

function formatOpt(v: number | null | undefined) {
  return v == null || Number.isNaN(v) ? '--' : Number(v).toFixed(priceDecimals.value);
}

function formatDec(v: number | null | undefined, d: number) {
  return v == null || Number.isNaN(v) ? '--' : Number(v).toFixed(d);
}

function formatBjtShort(ms: number) {
  return formatBjt(ms).slice(6, 11);
}

function barDirClass(b: any) {
  return b.c >= b.o ? 'up' : 'down';
}

function rsiColor(v: number | undefined) {
  if (v == null) return pal.value.axisLabel;
  if (v >= 70) return pal.value.down;
  if (v <= 30) return pal.value.up;
  return pal.value.accentBlue;
}

function formatBarDelta(b: any) {
  const diff = b.c - b.o;
  const pct = b.o ? (diff / b.o) * 100 : 0;
  const sign = diff >= 0 ? '+' : '';
  return `${sign}${diff.toFixed(priceDecimals.value)} (${sign}${pct.toFixed(2)}%)`;
}

function formatBarAmp(b: any) {
  const amp = b.l ? ((b.h - b.l) / b.l) * 100 : 0;
  return `${amp.toFixed(2)}%`;
}

function alignColor(v: number | undefined) {
  if (v == null) return pal.value.axisLabel;
  if (v >= 35) return pal.value.up;
  if (v <= -35) return pal.value.down;
  return pal.value.axisLabel;
}

function selectTf(tf: string) {
  if (store.selectedChartTf === tf) return;
  store.selectedChartTf = tf;
}

function applyShortStudy() {
  hasManualIndicatorOverride = true;
  hasManualZoomOverride = true;
  cleanChart.value = false;
  for (const item of OVERLAY_ITEMS) overlays[item.key] = false;
  levelGroups.day = levelGroups.session = true;
  levelGroups.week = false;
  subMode.value = 'ATR';
  applyWindowCount(60);
  renderUnifiedChart();
}
watch([levelGroups, patternGroups, trendLineStudy, keltnerStudy], () => { void nextTick(renderUnifiedChart); }, {deep: true});

function toggleCleanChart() {
  cleanChart.value = !cleanChart.value;
  renderUnifiedChart();
}

function toggleOverlay(which: OverlayKey) {
  hasManualIndicatorOverride = true;
  overlays[which] = !overlays[which];
  renderUnifiedChart();
}

function selectSubMode(mode: SubMode) {
  hasManualIndicatorOverride = true;
  subMode.value = mode;
  renderUnifiedChart();
}

function applyIndicators(prefs: ChartIndicatorPrefs) {
  Object.assign(overlays, prefs.overlays);
  subMode.value = prefs.subMode;
}

function applySavedDefaults(prefs: ChartIndicatorPrefs) {
  hasManualIndicatorOverride = true;
  hasManualZoomOverride = true;
  applyIndicators(prefs);
  applyWindowCount(prefs.candleWindow);
  renderUnifiedChart();
}

function toggleFullscreen() {
  isFullscreen.value = !isFullscreen.value;
  nextTick(() => chart?.resize());
}

function setViewport(start: number, end: number, n: number) {
  zoomStartIdx.value = start;
  zoomEndIdx.value = end;
  pinnedToRight = end >= n - 2;
}

function setPresetViewport(count: CandleWindow, n: number) {
  setViewport(count === 0 ? 0 : Math.max(0, n - count), Math.max(0, n - 1), n);
}

function applyWindowCount(count: CandleWindow) {
  windowPreset.value = count;
  if (!bars.value.length) return;
  setPresetViewport(count, bars.value.length);
  chart?.dispatchAction({
    type: 'dataZoom', startValue: zoomStartIdx.value, endValue: zoomEndIdx.value
  }, { silent: true });
}

function selectWindowCount(count: CandleWindow) {
  hasManualZoomOverride = true;
  applyWindowCount(count);
}

function resetView() {
  selectWindowCount(chartPrefs.defaults.candleWindow);
}

function updateViewportForData(sameView: boolean, n: number, previousSize: number) {
  if (!n) return;
  if (windowPreset.value !== null) {
    setPresetViewport(windowPreset.value, n);
  } else if (pinnedToRight) {
    setViewport(Math.max(0, n - 1 - (zoomEndIdx.value - zoomStartIdx.value)), n - 1, n);
  } else {
    setViewport(Math.min(zoomStartIdx.value, n - 1), Math.min(zoomEndIdx.value, n - 1), n);
  }
  if (!sameView || selectedBarIdx.value < 0 || selectedBarIdx.value >= previousSize - 1
      || selectedBarIdx.value >= n) selectedBarIdx.value = n - 1;
}

async function loadChartData() {
  if (!store.selectedChartSymbol || (store.selectedChartTf === 'MICRO' && !microSlices.value.length)) {
    cancelChartRequest();
    lastLoadedKey = '';
    activeChartKey = '';
    payload.value = null;
    displayMarketFeed.value = undefined;
    displayMarketThreshold.value = undefined;
    chart?.clear();
    chartRefreshWarning.value = '当前品种和周期暂无可用的 K 线数据。';
    return;
  }
  if (store.selectedChartTf === 'MICRO') {
    const slices = microSlices.value;
    if (!slices.includes(selectedSlice.value)) {
      selectedSlice.value = slices[slices.length - 1];
    }
  }
  await fetchAndRender();
}

async function fetchAndRender() {
  const sym = store.selectedChartSymbol;
  const tf = store.selectedChartTf;
  if (!sym) return;
  const slice = chartSlice.value;
  const runId = publication.value;
  const key = JSON.stringify([sym, tf, slice]);
  const version = store.datasetVersion;
  const requestKey = JSON.stringify([runId, version, key]);
  if (pendingChart?.key === requestKey) return;
  cancelChartRequest();
  if (key !== activeChartKey) {
    activeChartKey = key;
    hasManualZoomOverride = false;
    windowPreset.value = chartPrefs.defaults.candleWindow;
  }
  if (lastLoadedKey && key !== lastLoadedKey) {
    // Never show candles from the preceding selection under the new instrument label.
    lastLoadedKey = '';
    payload.value = null;
    displayMarketFeed.value = undefined;
    displayMarketThreshold.value = undefined;
    chart?.clear();
    chartRefreshWarning.value = '';
  }

  if (!runId) return;
  if (payload.value && !chartBatchCurrent.value) chartRefreshWarning.value = '正在同步行情批次，当前仍显示上一批 K 线。';
  const file = dashboardAsset(store.manifest, `${sym}/${tf}_bars_${slice}.json`);
  const request = { key: requestKey, controller: new AbortController() };
  pendingChart = request;
  const isCurrent = () => pendingChart === request && runId === publication.value && version === store.datasetVersion
    && sym === store.selectedChartSymbol && tf === store.selectedChartTf && slice === chartSlice.value;
  const signal = request.controller.signal;
  const matches = (next: any) => next?.runId === runId && next.symbol === sym
    && next.timeframe === tf && next.slice === slice && Array.isArray(next.bars);
  try {
    let next = await fetchDataJson(file, signal);
    if (!isCurrent()) return;
    if (!matches(next)) {
      chartRefreshWarning.value = 'K 线与行情批次不一致，正在重试。';
      await new Promise(resolve => window.setTimeout(resolve, 500));
      if (!isCurrent()) return;
      next = await fetchDataJson(file, signal);
      if (!isCurrent()) return;
      if (!matches(next)) {
        chartRefreshWarning.value = payload.value ? 'K 线批次未同步，仍显示上一批 K 线。' : '当前 K 线批次未同步，请稍后重试。';
        return;
      }
    }
    const sameView = key === lastLoadedKey;
    const prevLen = bars.value.length;
    lastLoadedKey = key;
    payload.value = next;
    displayMarketFeed.value = store.manifest?.marketDataBySymbol?.[sym];
    displayMarketThreshold.value = store.manifest?.marketDataMaxStaleSec;
    feedClock.value = Date.now();
    chartRefreshWarning.value = '';
    updateViewportForData(sameView, bars.value.length, prevLen);
    await nextTick();
    if (isCurrent()) renderUnifiedChart();
  } catch {
    if (!isCurrent()) return;
    chartRefreshWarning.value = payload.value
      ? 'K 线刷新失败，仍显示上次成功加载的数据。'
      : '当前品种和周期的 K 线加载失败，请稍后重试。';
  } finally {
    if (pendingChart === request) pendingChart = undefined;
  }
}

function computeRibbonBlocks(htf: string) {
  const list = bars.value;
  const segs = payload.value?.higherTfRibbon?.[htf] || [];
  if (!list.length || !segs.length) return [];
  const iStart = Math.max(0, Math.min(list.length - 1, zoomStartIdx.value));
  const iEnd = Math.max(iStart, Math.min(list.length - 1, zoomEndIdx.value));
  const tMin = list[iStart].t;
  const tMax = Math.max(list[iEnd].ct || list[iEnd].t + 60000, tMin + 1);
  return segs
    .filter((s: any) => s.endUtcMs >= tMin && s.startUtcMs <= tMax)
    .map((s: any) => {
      const l = Math.max(0, ((s.startUtcMs - tMin) / (tMax - tMin)) * 100);
      const r = Math.min(100, ((s.endUtcMs - tMin) / (tMax - tMin)) * 100);
      return { ...s, leftPct: l, widthPct: Math.max(0.4, r - l) };
    })
    .filter((b: any) => b.widthPct > 0);
}

async function runOnDemandDiagnose() {
  const list = bars.value;
  if (!list.length || !chartBatchCurrent.value) return;
  const scope = diagnosisScope.value;
  const current = diagnosisRequests.begin();
  const isCurrent = () => current() && scope === diagnosisScope.value;
  const idx = selectedBarIdx.value >= 0 && selectedBarIdx.value < list.length
    ? selectedBarIdx.value : list.length - 1;
  const b = list[idx];
  diagnosing.value = true;
  try {
    const result = await apiRequest('/ai/diagnose', 'POST', {
      symbol: store.selectedChartSymbol,
      timeframe: store.selectedChartTf,
      utcTimestampMs: b.ct || b.t,
      alpharsix: b.alpharsix,
      direction: b.dir,
      confidence: b.conf,
      closePrice: b.c,
      spreadPips: liveSnap.value?.spreadPips ?? 1.5,
      atrRatio: b.atrRatio,
      volPercentile: b.volPct,
      efficiencyRatio: b.er,
      rangePosition: b.pos,
      adx: b.adx,
      choppinessIndex: b.chop,
      extraScore: b.extra,
      executionHaltActive: !!b.halt,
      intradayAlignmentScore: liveSnap.value?.intradayAlignmentScore ?? 0,
      macroAlignmentScore: liveSnap.value?.macroAlignmentScore ?? 0,
      overallAlignmentScore: liveSnap.value?.overallAlignmentScore ?? 0
    });
    if (!isCurrent()) return;
    diagResult.value = result;
    ElMessage.success(`已完成 ${store.selectedChartSymbol} ${tfLabel(store.selectedChartTf)} (${formatBjt(b.t)} BJT) AI 诊断`);
  } catch (e: any) {
    if (isCurrent()) ElMessage.error(`按需诊断失败: ${e.message}`);
  } finally {
    if (isCurrent()) diagnosing.value = false;
  }
}

function renderUnifiedChart() {
  if (!chartRef.value || !payload.value) return;
  if (!chart) {
    chart = echarts.init(chartRef.value, undefined, { renderer: 'canvas' });

    chart.on('datazoom', (evt: any) => {
      const n = bars.value.length;
      if (!n) return;
      const batch = evt.batch?.[0] ?? evt;
      let sIdx = zoomStartIdx.value;
      let eIdx = zoomEndIdx.value;
      if (batch.startValue != null && batch.endValue != null) {
        sIdx = Math.max(0, Math.floor(batch.startValue));
        eIdx = Math.min(n - 1, Math.ceil(batch.endValue));
      } else if (batch.start != null && batch.end != null) {
        sIdx = Math.max(0, Math.floor((batch.start / 100) * (n - 1)));
        eIdx = Math.min(n - 1, Math.ceil((batch.end / 100) * (n - 1)));
      }
      if (!Number.isFinite(sIdx) || !Number.isFinite(eIdx) || eIdx < sIdx) return;
      hasManualZoomOverride = true;
      windowPreset.value = null;
      setViewport(sIdx, eIdx, n);
    });

    chart.on('updateAxisPointer', (evt: any) => {
      const axInfo = evt?.axesInfo?.[0];
      if (axInfo && typeof axInfo.value === 'number') {
        hoverIdx.value = axInfo.value;
      }
    });

    chart.getZr().on('globalout', () => {
      hoverIdx.value = -1;
    });

    chart.getZr().on('click', (event) => {
      if (drawingCapture.value) {
        if (!chartBatchCurrent.value || cleanChart.value || workspace.value !== 'candles' || !chart) return;
        const pixel = [event.offsetX,event.offsetY];
        if (!chart.containPixel({ gridIndex: 0 }, pixel)) return;
        const x = Number(chart.convertFromPixel({xAxisIndex:0}, event.offsetX));
        const price = Number(chart.convertFromPixel({yAxisIndex:0}, event.offsetY));
        const timeMs = bars.value[Math.round(x)]?.t;
        if (Number.isSafeInteger(timeMs) && Number.isFinite(price) && price > 0)
          drawingToolbar.value?.addPoint({timeMs,price:Number(price.toFixed(priceDecimals.value))});
        return;
      }
      if (!pickingAlertPrice.value || !chartBatchCurrent.value || !chart) return;
      if (!chart.containPixel({ gridIndex: 0 }, [event.offsetX, event.offsetY])) return;
      const price = Number(chart.convertFromPixel({ yAxisIndex: 0 }, event.offsetY));
      if (!Number.isFinite(price) || price <= 0) return;
      pickingAlertPrice.value = false;
      customAlertDialog.value?.open({
        symbol: store.selectedChartSymbol,
        timeframe: store.selectedChartTf,
        threshold: Number(price.toFixed(priceDecimals.value)),
        conditionType: price >= latestBar.value?.c ? 'PRICE_ABOVE' : 'PRICE_BELOW'
      });
    });

    chart.on('click', (params: any) => {
      if (params && typeof params.dataIndex === 'number') {
        selectedBarIdx.value = params.dataIndex;
      }
    });
  }

  const list = bars.value;
  if (!list.length) {
    chart.clear();
    return;
  }

  const p = pal.value;
  const isDarkCanvas = themeStore.chartCanvasDark;
  const times = list.map((b) => formatBjt(b.t).slice(0, 11));
  const ohlc = list.map((b) => [b.o, b.c, b.l, b.h]);
  const last = list[list.length - 1];
  const lastIsUp = last.c >= last.o;

  // Alpharsix background bands
  const markAreas: any[] = [];
  if (visibleOverlays.value.bands) {
    let spanStart = 0;
    for (let i = 1; i <= list.length; i++) {
      if (i === list.length || list[i].alpharsix !== list[spanStart].alpharsix) {
        const reg = list[spanStart].alpharsix;
        markAreas.push([
          { xAxis: spanStart, itemStyle: { color: p.alpharsixBands[reg] || 'transparent' } },
          { xAxis: i - 1 }
        ]);
        spanStart = i;
      }
    }
  }

  // Transition & AI markers
  const markPoints: any[] = [];
  if (visibleOverlays.value.signals) {
    for (let i = 1; i < list.length; i++) {
      if (list[i].alpharsix !== list[i - 1].alpharsix && (list[i].alpharsix === 'HIGH_VOL_TREND' || list[i].alpharsix === 'HIGH_VOL_CHOP')) {
        const isBull = list[i].dir === 'BULLISH';
        const isBear = list[i].dir === 'BEARISH';
        if (isBull || isBear) {
          markPoints.push({
            coord: [i, isBull ? list[i].l : list[i].h],
            value: isBull ? '▲' : '▼',
            symbol: 'pin',
            symbolSize: 20,
            symbolRotate: isBull ? 180 : 0,
            itemStyle: { color: isBull ? p.up : p.accentOrange },
            label: { fontSize: 9, color: '#000', fontWeight: 'bold' }
          });
        }
      }
    }
    const aiNotes: any[] = payload.value.aiAssessments || [];
    const perBar = new Map<number, any>();
    for (const assessment of aiNotes) {
      const index = assessmentMarkerAnchor(list, assessment.utcTimestampMs);
      if (index < 0) continue;
      const previous = perBar.get(index);
      // One pin per candle. A veto remains visible even if a later note is informational.
      if (!previous || (assessment.vetoRecommended && !previous.vetoRecommended)
        || (Boolean(assessment.vetoRecommended) === Boolean(previous.vetoRecommended)
          && assessment.utcTimestampMs > previous.utcTimestampMs)) perBar.set(index, assessment);
    }
    for (const [index, assessment] of perBar) {
      markPoints.push({
        name: assessment.vetoRecommended ? 'AI 灰区否决建议' : 'AI 研判',
        coord: [index, list[index].h],
        value: assessment.vetoRecommended ? 'AI!' : 'AI',
        symbol: 'diamond',
        symbolSize: assessment.vetoRecommended ? 19 : 15,
        itemStyle: { color: assessment.vetoRecommended ? p.accentOrange : p.accentPurple },
        label: { fontSize: 8, color: '#fff' }
      });
    }
  }

  // F7: User review notes pinned directly onto K-line bars
  if (!cleanChart.value && chartNotes.value.length > 0 && list.length > 0) {
    for (const note of chartNotes.value) {
      let bestI = -1;
      let bestDist = Infinity;
      for (let i = 0; i < list.length; i++) {
        const d = Math.abs(list[i].t - (note.barUtcMs || 0));
        if (d < bestDist) {
          bestDist = d;
          bestI = i;
        }
      }
      if (bestI >= 0) {
        const pinPrice = note.price > 0 ? note.price : list[bestI].h;
        const safeTag = escapeChartNoteText(note.tag) || '复盘标注';
        const safeContent = escapeChartNoteText(note.content);
        const safeDetail = escapeChartNoteText(`${formatBjt(note.barUtcMs)} BJT · ${pinPrice}`);
        markPoints.push({
          name: '📝 复盘标注',
          coord: [bestI, pinPrice],
          value: '📝',
          symbol: 'pin',
          symbolSize: 24,
          itemStyle: { color: p.accentBlue },
          label: { fontSize: 10, color: '#fff' },
          tooltip: {
            formatter: () => `<b>📝 ${safeTag}</b><br/>${safeContent}<br/><span style="opacity:.75">${safeDetail}</span>`
          }
        });
      }
    }
  }

  // Live price line + optional VPVR POC horizontal reference line
  const mainMarkLines: any[] = [
    {
      yAxis: last.c,
      lineStyle: { color: lastIsUp ? p.up : p.down, type: 'dashed', width: 1 },
      label: {
        show: true,
        position: 'end',
        formatter: () => formatP(last.c),
        backgroundColor: lastIsUp ? p.up : p.down,
        color: isDarkCanvas ? '#000000' : '#ffffff',
        fontWeight: 'bold',
        fontFamily: MONO_FONT,
        fontSize: 11,
        padding: [3, 6],
        borderRadius: 4
      }
    }
  ];

  if (visibleOverlays.value.vpvr && vpData.value && vpData.value.pocPrice) {
    mainMarkLines.push({
      yAxis: vpData.value.pocPrice,
      lineStyle: { color: p.vpPoc, type: 'dotted', width: 1.2 },
      label: {
        show: true,
        position: 'insideStartTop',
        formatter: () => `POC ${formatP(vpData.value.pocPrice)}`,
        color: p.accentGold,
        backgroundColor: isDarkCanvas ? 'rgba(18, 18, 20, 0.80)' : 'rgba(255, 255, 255, 0.90)',
        fontFamily: MONO_FONT,
        fontSize: 10,
        padding: [2, 5],
        borderRadius: 4
      }
    });
  }

  if (!cleanChart.value && chartBatchCurrent.value) {
    const index = new Map<number, number>(list.map((bar,i) => [bar.t,i]));
    for (const point of patternMarks.value.slice(-24)) {
      const barIndex = index.get(point.timeUtcMs);
      if (barIndex == null) continue;
      const color = point.direction === 'BULLISH' ? p.up : point.direction === 'BEARISH' ? p.down : p.accentGray;
      markPoints.push({name: studyLabels[point.kind], coord:[barIndex, point.price], value:studyLabels[point.kind],
        symbol:'circle', symbolSize: 8, itemStyle:{color}, label:{show:false},
        tooltip:{formatter:() => `${studyLabels[point.kind]} · ${formatBjt(point.availableAtUtcMs)} BJT 确认`}});
    }
    for (const row of shownStudyLevels.value) {
      mainMarkLines.push({yAxis: row.price, lineStyle:{color: row.group === 'session' ? p.accentTeal : p.accentGold,
        type: row.state === 'IN_PROGRESS' ? 'dashed' : 'dotted', width:1},
        label:{show:true,position:'insideStartTop',formatter:() => row.label, color:p.axisLabel, fontSize:10}});
    }
    for (const segment of drawingSegments(drawings.value).slice(0, 200)) {
      const left = index.get(segment.from.timeMs), right = index.get(segment.to.timeMs);
      if (left == null || right == null || segment.from.price <= 0 || segment.to.price <= 0) continue;
      mainMarkLines.push([{coord:[left,segment.from.price]}, {coord:[right,segment.to.price],
        lineStyle:{color: segment.kind === 'fib' ? p.accentPurple : p.accentBlue}, label:{formatter:segment.label}}]);
    }
  }

  // Key Levels Confluence Zones, Bull/Bear Pivot & Liquidity Sweep Zones
  if (visibleOverlays.value.keyLevels && keyLevelsData.value) {
    appendKeyLevelsOverlay(keyLevelsData.value, formatP, markAreas, mainMarkLines, isDarkCanvas);
  }

  // Economic Calendar vertical markers (NFP / CPI / FOMC / Major Events) within chart range
  if (visibleOverlays.value.calendar && list.length > 0) {
    calendarMarkers.value.forEach((ev: any) => {
      let bestIdx = 0;
      let bestDist = Infinity;
      for (let i = 0; i < list.length; i++) {
        const d = Math.abs(list[i].t - ev.eventUtcMs);
        if (d < bestDist) {
          bestDist = d;
          bestIdx = i;
        }
      }
      const isHigh = String(ev.importance).toUpperCase() === 'HIGH';
      const shortTag = ev.category && ev.category !== 'OTHER' ? ev.category : (ev.eventName || '').slice(0, 8);
      mainMarkLines.push({
        xAxis: bestIdx,
        lineStyle: {
          color: isHigh ? p.calendarLine : p.accentBlue,
          type: 'dashed',
          width: isHigh ? 1.4 : 1
        },
        label: {
          show: true,
          position: 'insideEndTop',
          formatter: () => `★ ${shortTag}${ev.actual ? ` (${ev.actual})` : ''}`,
          color: '#ffffff',
          backgroundColor: isHigh ? p.accentOrange : p.accentBlue,
          fontFamily: MONO_FONT,
          fontWeight: 'bold',
          fontSize: 9.5,
          padding: [2, 6],
          borderRadius: 4
        }
      });
    });
  }

  const series: any[] = [
    {
      name: store.selectedChartSymbol,
      type: 'candlestick',
      xAxisIndex: 0,
      yAxisIndex: 0,
      z: 5,
      data: ohlc,
      // Keep bodies separated and preserve individual wicks at any zoom level.
      barWidth: cleanChart.value ? '54%' : '64%',
      large: false,
      itemStyle: {
        color: p.up,
        color0: p.down,
        borderColor: p.up,
        borderColor0: p.down,
        borderColorDoji: isDarkCanvas ? '#c7c7cc' : '#515158',
        borderWidth: cleanChart.value ? 1 : 1.25
      },
      markArea: { silent: true, data: markAreas },
      markPoint: { data: markPoints },
      markLine: { symbol: ['none', 'none'], silent: true, animation: false, data: mainMarkLines }
    }
  ];

  // Right-anchored VPVR Volume Profile horizontal bars
  if (visibleOverlays.value.vpvr && vpData.value?.bins?.length) {
    const bins: any[] = vpData.value.bins;
    const maxTot = Math.max(...bins.map((b) => b.total || 0), 1);
    const vpSeriesData = bins.map((b) => [0, b.low, b.high, b.buy, b.sell, b.total]);
    series.push({
      name: 'VPVR',
      type: 'custom',
      xAxisIndex: 0,
      yAxisIndex: 0,
      z: 2,
      silent: true,
      clip: true,
      renderItem: (params: any, api: any) => {
        const pLow = api.value(1);
        const pHigh = api.value(2);
        const buyV = api.value(3);
        const sellV = api.value(4);
        const totV = api.value(5);
        const yTop = api.coord([0, pHigh])[1];
        const yBot = api.coord([0, pLow])[1];
        const rectH = Math.max(1.5, Math.abs(yBot - yTop) - 1);
        const coordSys = params.coordSys;
        const maxBarW = coordSys.width * 0.18;
        const totalW = (totV / maxTot) * maxBarW;
        const buyW = totV > 0 ? totalW * (buyV / totV) : 0;
        const sellW = Math.max(0, totalW - buyW);
        const rightEdge = coordSys.x + coordSys.width;
        return {
          type: 'group',
          children: [
            {
              type: 'rect',
              shape: { x: rightEdge - totalW, y: Math.min(yTop, yBot), width: buyW, height: rectH },
              style: { fill: isDarkCanvas ? 'rgba(48, 209, 88, 0.22)' : 'rgba(36, 161, 72, 0.18)' }
            },
            {
              type: 'rect',
              shape: { x: rightEdge - sellW, y: Math.min(yTop, yBot), width: sellW, height: rectH },
              style: { fill: isDarkCanvas ? 'rgba(255, 69, 58, 0.22)' : 'rgba(224, 49, 38, 0.18)' }
            }
          ]
        };
      },
      data: vpSeriesData
    });
  }

  // Main Overlays: EMA 9 / 21 / 55 / 200
  if (visibleOverlays.value.ema) {
    series.push(
      { name: 'EMA9', type: 'line', xAxisIndex: 0, yAxisIndex: 0, z: 6, data: list.map((b) => b.ema9 ?? null), showSymbol: false, lineStyle: { width: 1.15, color: p.accentGold }, silent: true },
      { name: 'EMA21', type: 'line', xAxisIndex: 0, yAxisIndex: 0, z: 6, data: list.map((b) => b.ema21 ?? null), showSymbol: false, lineStyle: { width: 1.15, color: p.accentPurple }, silent: true },
      { name: 'EMA55', type: 'line', xAxisIndex: 0, yAxisIndex: 0, z: 6, data: list.map((b) => b.ema55 ?? null), showSymbol: false, lineStyle: { width: 1.1, color: p.accentBlue }, silent: true },
      { name: 'EMA200', type: 'line', xAxisIndex: 0, yAxisIndex: 0, z: 6, data: list.map((b) => b.ema200 ?? null), showSymbol: false, lineStyle: { width: 1.1, color: p.accentGray, type: 'dashed' }, silent: true }
    );
  }

  // Main Overlay: BOLL (20, 2)
  if (visibleOverlays.value.boll) {
    series.push(
      { name: 'BOLL_UP', type: 'line', xAxisIndex: 0, yAxisIndex: 0, z: 4, data: list.map((b) => b.bollUp ?? null), showSymbol: false, lineStyle: { width: 1, color: p.accentOrange }, silent: true },
      { name: 'BOLL_MID', type: 'line', xAxisIndex: 0, yAxisIndex: 0, z: 4, data: list.map((b) => b.bollMid ?? null), showSymbol: false, lineStyle: { width: 1, color: p.accentGold, type: 'dashed' }, silent: true },
      { name: 'BOLL_LOW', type: 'line', xAxisIndex: 0, yAxisIndex: 0, z: 4, data: list.map((b) => b.bollLow ?? null), showSymbol: false, lineStyle: { width: 1, color: p.accentOrange }, silent: true }
    );
  }

  // Main Overlay: Session VWAP
  if (visibleOverlays.value.vwap) {
    series.push({
      name: 'VWAP',
      type: 'line',
      xAxisIndex: 0,
      yAxisIndex: 0,
      z: 6,
      data: list.map((b) => b.vwap ?? null),
      showSymbol: false,
      lineStyle: { width: 1.35, color: p.accentTeal },
      silent: true
    });
  }

  if (!cleanChart.value && selectedVwap.value?.status === 'READY') {
    const match = new Map(selectedVwap.value.points.map(point => [point.t,point.value]));
    series.push({name:'锚定 VWAP',type:'line',xAxisIndex:0,yAxisIndex:0,
      showSymbol:false,connectNulls:false,data:list.map(b=>match.get(b.t) ?? null),lineStyle:{color:p.accentPurple,width:1.3}});
  }
  if (!cleanChart.value && selectedProfile.value?.status === 'READY') {
    const rows = selectedProfile.value.bins;
    const max = Math.max(1,...rows.map(row => row.volume));
    series.push({name:'区间近似筹码',type:'custom',xAxisIndex:0,yAxisIndex:0,z:2,silent:true,clip:true,
      data:rows.map(row=>[0,row.low,row.high,row.volume]),
      renderItem: (params: any, api: any) => {
        const a = api.coord([0,api.value(1)])[1], b = api.coord([0,api.value(2)])[1];
        const width = (api.value(3)/max)*params.coordSys.width*.18;
        return {type:'rect',shape:{x:params.coordSys.x+params.coordSys.width-width,y:Math.min(a,b),width,height:Math.max(1,Math.abs(a-b)-1)},
          style:{fill:isDarkCanvas?'rgba(175,105,250,0.26)':'rgba(138,71,220,0.22)'}};
      }});
  }
  // Main Overlay: Capital Bomb Bubbles
  if (visibleOverlays.value.bombs) {
    const bombSeries = buildCapitalBombSeries(list, isDarkCanvas);
    if (bombSeries) {
      series.push(bombSeries);
    }
  }

  if (trendStudies.value.length) {
    const items = [
      {name:'Supertrend (10,3)', key:'supertrend', show:trendLineStudy.value, color:p.up},
      {name:'肯特纳中线', key:'keltnerMid', show:keltnerStudy.value, color:p.accentGray},
      {name:'肯特纳上轨', key:'keltnerUpper', show:keltnerStudy.value, color:p.accentTeal},
      {name:'肯特纳下轨', key:'keltnerLower', show:keltnerStudy.value, color:p.accentTeal},
    ] as const;
    for (const item of items) if (item.show) series.push({name:item.name,type:'line',xAxisIndex:0,yAxisIndex:0,
      data:trendStudies.value.map(row => row[item.key]),lineStyle:{color:item.color,width:1.2},
      showSymbol:false,connectNulls:false,silent:true});
  }

  // Sub-chart series
  let subYMin: number | undefined = undefined;
  let subYMax: number | undefined = undefined;

  if (subMode.value === 'MACD') {
    series.push(
      {
        name: 'HIST',
        type: 'bar',
        xAxisIndex: 1,
        yAxisIndex: 1,
        barMaxWidth: 8,
        data: list.map((b) => ({
          value: b.macdHist ?? 0,
          itemStyle: { color: (b.macdHist ?? 0) >= 0 ? p.upFade : p.downFade }
        }))
      },
      { name: 'DIF', type: 'line', xAxisIndex: 1, yAxisIndex: 1, showSymbol: false, lineStyle: { width: 1.25, color: p.accentGold }, data: list.map((b) => b.macd ?? null) },
      { name: 'DEA', type: 'line', xAxisIndex: 1, yAxisIndex: 1, showSymbol: false, lineStyle: { width: 1.25, color: p.accentPurple }, data: list.map((b) => b.macdSig ?? null) }
    );
  } else if (subMode.value === 'RSI') {
    subYMin = 0;
    subYMax = 100;
    series.push({
      name: 'RSI14',
      type: 'line',
      xAxisIndex: 1,
      yAxisIndex: 1,
      showSymbol: false,
      lineStyle: { width: 1.4, color: p.accentBlue },
      data: list.map((b) => b.rsi ?? null),
      markLine: {
        symbol: ['none', 'none'],
        silent: true,
        animation: false,
        data: [
          { yAxis: 70, lineStyle: { color: p.downFade, type: 'dashed' }, label: { show: false } },
          { yAxis: 30, lineStyle: { color: p.upFade, type: 'dashed' }, label: { show: false } }
        ]
      }
    });
  } else if (subMode.value === 'KDJ') {
    series.push(
      {
        name: 'K',
        type: 'line',
        xAxisIndex: 1,
        yAxisIndex: 1,
        showSymbol: false,
        lineStyle: { width: 1.25, color: p.accentGold },
        data: list.map((b) => b.kdjK ?? null),
        markLine: {
          symbol: ['none', 'none'],
          silent: true,
          animation: false,
          data: [
            { yAxis: 80, lineStyle: { color: p.downFade, type: 'dashed' }, label: { show: false } },
            { yAxis: 20, lineStyle: { color: p.upFade, type: 'dashed' }, label: { show: false } }
          ]
        }
      },
      { name: 'D', type: 'line', xAxisIndex: 1, yAxisIndex: 1, showSymbol: false, lineStyle: { width: 1.25, color: p.accentBlue }, data: list.map((b) => b.kdjD ?? null) },
      { name: 'J', type: 'line', xAxisIndex: 1, yAxisIndex: 1, showSymbol: false, lineStyle: { width: 1.2, color: p.accentPurple }, data: list.map((b) => b.kdjJ ?? null) }
    );
  } else if (subMode.value === 'VOL') {
    series.push({
      name: 'VOL',
      type: 'bar',
      xAxisIndex: 1,
      yAxisIndex: 1,
      barMaxWidth: 10,
      data: list.map((b) => ({
        value: b.vol ?? 0,
        itemStyle: { color: b.c >= b.o ? p.upFade : p.downFade }
      }))
    });
  } else if (subMode.value === 'ATR') {
    series.push({name:'ATR14',type:'line',xAxisIndex:1,yAxisIndex:1,showSymbol:false,connectNulls:false,
      data:list.map(b => Number.isFinite(b.atr14) && b.atr14 >= 0 ? b.atr14 : null),
      lineStyle:{color:p.accentGold,width:1.3}});
  } else if (subMode.value === 'ORDERFLOW') {
    series.push(...buildOrderFlowSubSeries(list, isDarkCanvas));
  } else {
    series.push(
      { name: 'R_ATR', type: 'line', xAxisIndex: 1, yAxisIndex: 1, showSymbol: false, lineStyle: { width: 1.3, color: p.accentBlue }, data: list.map((b) => b.atrRatio) },
      { name: 'ER', type: 'line', xAxisIndex: 1, yAxisIndex: 1, showSymbol: false, lineStyle: { width: 1.3, color: p.up }, data: list.map((b) => b.er) },
      { name: 'ADX/100', type: 'line', xAxisIndex: 1, yAxisIndex: 1, showSymbol: false, lineStyle: { width: 1.2, color: p.accentGold }, data: list.map((b) => (b.adx == null ? null : +(b.adx / 100).toFixed(3))) },
      { name: 'CHOP/100', type: 'line', xAxisIndex: 1, yAxisIndex: 1, showSymbol: false, lineStyle: { width: 1.2, color: p.accentOrange }, data: list.map((b) => (b.chop == null ? null : +(b.chop / 100).toFixed(3))) }
    );
  }


  chart.setOption({
    animation: false,
    backgroundColor: p.canvasBg,
    tooltip: {
      trigger: 'axis',
      axisPointer: {
        type: 'cross',
        lineStyle: { color: p.axisPointerLine, width: 1, type: 'dashed' },
        crossStyle: { color: p.axisPointerLine, width: 1, type: 'dashed' },
        label: {
          backgroundColor: p.axisPointerLabelBg,
          borderColor: p.axisLine,
          borderWidth: 1,
          color: p.axisPointerLabelText,
          fontFamily: MONO_FONT,
          fontSize: 11
        }
      },
      formatter: () => '',
      backgroundColor: 'transparent',
      borderWidth: 0,
      extraCssText: 'box-shadow: none; pointer-events: none;'
    },
    axisPointer: { link: [{ xAxisIndex: 'all' }] },
    grid: [
      { left: 12, right: 76, top: 56, height: '59%', show: true, backgroundColor: p.canvasBg, borderWidth: 0 },
      { left: 12, right: 76, top: '75%', height: '18%', show: true, backgroundColor: p.canvasBg, borderWidth: 0 }
    ],
    xAxis: [
      {
        type: 'category',
        gridIndex: 0,
        data: times,
        boundaryGap: true,
        axisLine: { lineStyle: { color: p.axisLine } },
        axisTick: { show: false },
        axisLabel: { show: false },
        splitLine: { show: false }
      },
      {
        type: 'category',
        gridIndex: 1,
        data: times,
        boundaryGap: true,
        axisLine: { lineStyle: { color: p.axisLine } },
        axisTick: { lineStyle: { color: p.axisLine } },
        axisLabel: { color: p.axisLabel, fontSize: 10.5, fontFamily: MONO_FONT },
        splitLine: { show: true, lineStyle: { color: p.splitLine, type: 'dashed' } }
      }
    ],
    yAxis: [
      {
        scale: true,
        gridIndex: 0,
        position: 'right',
        axisLine: { show: true, lineStyle: { color: p.axisLine } },
        axisTick: { show: false },
        splitLine: { show: true, lineStyle: { color: p.splitLine, type: 'dashed' } },
        axisLabel: {
          color: p.axisLabel,
          fontSize: 11,
          fontFamily: MONO_FONT,
          formatter: (val: number) => val.toFixed(priceDecimals.value)
        }
      },
      {
        scale: subYMin == null,
        min: subYMin,
        max: subYMax,
        gridIndex: 1,
        position: 'right',
        splitNumber: 3,
        axisLine: { show: true, lineStyle: { color: p.axisLine } },
        axisTick: { show: false },
        splitLine: { show: true, lineStyle: { color: p.splitLine, type: 'dashed' } },
        axisLabel: {
          color: p.axisLabel,
          fontSize: 10,
          fontFamily: MONO_FONT
        }
      }
    ],
    dataZoom: [
      {
        type: 'inside',
        xAxisIndex: [0, 1],
        startValue: zoomStartIdx.value,
        endValue: zoomEndIdx.value,
        zoomOnMouseWheel: true,
        moveOnMouseMove: true,
        moveOnMouseWheel: false,
        preventDefaultMouseMove: true
      },
      {
        type: 'slider',
        xAxisIndex: [0, 1],
        startValue: zoomStartIdx.value,
        endValue: zoomEndIdx.value,
        bottom: 4,
        left: 12,
        right: 76,
        height: 18,
        backgroundColor: p.dataZoomBg,
        borderColor: p.dataZoomBorder,
        fillerColor: p.dataZoomFiller,
        handleStyle: { color: p.dataZoomHandle, borderColor: p.dataZoomHandle },
        dataBackground: {
          lineStyle: { color: p.axisLine, width: 1 },
          areaStyle: { color: p.splitLine }
        },
        selectedDataBackground: {
          lineStyle: { color: p.accentBlue, width: 1 },
          areaStyle: { color: p.dataZoomFiller }
        },
        textStyle: { color: p.axisLabel, fontSize: 10 }
      }
    ],
    series
  }, true);
}

const onResize = () => {
  chart?.resize();
};

const onKeyDown = (e: KeyboardEvent) => {
  if (e.key === 'Escape' && isFullscreen.value) {
    isFullscreen.value = false;
    nextTick(() => chart?.resize());
  }
};

watch(() => [store.datasetVersion, noteScope.value], () => { void loadChartData(); });

watch(noteScope, () => {
  noteRequests.invalidate();
  chartNotes.value = [];
  savingNote.value = false;
  newNoteContent.value = '';
  void loadChartNotes();
});
watch(() => [noteScope.value, chartSlice.value], () => {
  pickingAlertPrice.value = false;
  hoverIdx.value = -1;
});
watch(chartBatchCurrent, current => { if (!current) pickingAlertPrice.value = false; });
watch(diagnosisScope, () => {
  diagnosisRequests.invalidate();
  diagResult.value = null;
  diagnosing.value = false;
}, { flush: 'sync' });

const calendarMarkers = computed(() => {
  const list = bars.value;
  if (!visibleOverlays.value.calendar || !list.length) return [];
  const tMin = list[0].t;
  const last = list[list.length - 1];
  return (store.calendarEvents || []).filter((event: any) =>
    event.affectedSymbols?.includes(store.selectedChartSymbol)
    && event.eventUtcMs >= tMin && event.eventUtcMs <= (last.ct ?? last.t)
  ).slice(0, 24);
});
watch(() => JSON.stringify(calendarMarkers.value.map((event: any) =>
  [event.eventId, event.eventUtcMs, event.importance, event.category, event.eventName, event.actual])),
  () => { if (chart && visibleOverlays.value.calendar) renderUnifiedChart(); });

watch(() => themeStore.chartCanvasDark, () => {
  renderUnifiedChart();
});

let mounted = false;
async function loadInitialChartDefaults() {
  const loaded = await chartPrefs.loadFromServer();
  if (!loaded || !mounted) return;
  if (!hasManualIndicatorOverride) applyIndicators(chartPrefs.defaults);
  if (!hasManualZoomOverride) applyWindowCount(chartPrefs.defaults.candleWindow);
  renderUnifiedChart();
}

onMounted(() => {
  mounted = true;
  window.addEventListener('resize', onResize);
  window.addEventListener('keydown', onKeyDown);
  void loadChartData();
  void loadInitialChartDefaults();
  void loadChartNotes();
});

onUnmounted(() => {
  mounted = false;
  cancelChartRequest();
  noteRequests.invalidate();
  diagnosisRequests.invalidate();
  window.removeEventListener('resize', onResize);
  window.removeEventListener('keydown', onKeyDown);
  chart?.dispose();
});
</script>

<style scoped>
.chart-terminal {
  --ct-bg: #08080a;
  --ct-bar: #121214;
  --ct-surface: rgba(255, 255, 255, 0.06);
  --ct-surface-hover: rgba(255, 255, 255, 0.11);
  --ct-border: rgba(255, 255, 255, 0.09);
  --ct-text: #f5f5f7;
  --ct-muted: #8e8e93;
  --ct-dim: #d1d1d6;
  --ct-up: #30d158;
  --ct-down: #ff453a;
  --ct-up-bg: rgba(48, 209, 88, 0.15);
  --ct-down-bg: rgba(255, 69, 58, 0.15);
  --ct-accent: #0a84ff;
  --ct-accent-bg: rgba(10, 132, 255, 0.18);
  --ct-accent-border: rgba(10, 132, 255, 0.42);
  --ct-gold: #ffd60a;
  --ct-gold-bg: rgba(255, 214, 10, 0.14);
  --ct-gold-border: rgba(255, 214, 10, 0.38);
  --ct-hud-bg: rgba(14, 14, 16, 0.68);
  display: flex;
  flex-direction: column;
}

.chart-terminal.canvas-light {
  --ct-bg: #ffffff;
  --ct-bar: #fbfbfd;
  --ct-surface: rgba(0, 0, 0, 0.045);
  --ct-surface-hover: rgba(0, 0, 0, 0.085);
  --ct-border: rgba(0, 0, 0, 0.08);
  --ct-text: #1d1d1f;
  --ct-muted: #6e6e73;
  --ct-dim: #3a3a3c;
  --ct-up: #24a148;
  --ct-down: #e03126;
  --ct-up-bg: rgba(52, 199, 89, 0.14);
  --ct-down-bg: rgba(255, 59, 48, 0.12);
  --ct-accent: #007aff;
  --ct-accent-bg: rgba(0, 122, 255, 0.12);
  --ct-accent-border: rgba(0, 122, 255, 0.32);
  --ct-gold: #b47b00;
  --ct-gold-bg: rgba(255, 149, 0, 0.13);
  --ct-gold-border: rgba(217, 119, 6, 0.34);
  --ct-hud-bg: rgba(255, 255, 255, 0.78);
}

.chart-tools { padding: 7px 12px; border-top: 1px solid var(--ct-border); color: var(--ct-text); }
.chart-tools-panel { margin-top: 8px; display: grid; gap: 8px; }
.study-actions, .study-meta { display: flex; flex-wrap: wrap; align-items: center; gap: 5px 9px; }
.study-actions label { font-size: 11px; color: var(--ct-muted); }
.study-actions select { background: var(--ct-bar); color: var(--ct-text); border: 1px solid var(--ct-border); padding: 4px; border-radius: 4px; }
.study-actions > span { color: var(--ct-muted); font-size: 11px; }
.study-meta { color: var(--ct-dim); font-size: 11px; margin: 0; }
.chart-workspace-tabs { display: flex; flex-wrap: wrap; gap: 6px; margin-block: 8px; }
.chart-workspace-tabs .active { outline: 1px solid var(--ct-accent); }
.terminal-shell {
  display: flex;
  flex-direction: column;
  background: var(--ct-bg);
  border: 1px solid var(--ct-border);
  border-radius: 14px;
  overflow: hidden;
  box-shadow: var(--shadow-card);
}

.terminal-shell :deep(.el-select__wrapper) {
  background: var(--ct-surface) !important;
  box-shadow: 0 0 0 1px var(--ct-border) inset !important;
  color: var(--ct-text) !important;
}

.terminal-shell :deep(.el-select__selected-item) {
  color: var(--ct-text) !important;
}

.chart-terminal.fullscreen {
  position: fixed;
  inset: 0;
  z-index: 2000;
  background: var(--ct-bg);
}

.chart-terminal.fullscreen .terminal-shell {
  border-radius: 0;
  border: none;
  height: 100%;
}

.ticker-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 10px 14px;
  background: var(--ct-bar);
  border-bottom: 1px solid var(--ct-border);
  flex-wrap: wrap;
}
.ticker-left { display: flex; align-items: center; gap: 14px; flex-wrap: wrap; }
.ticker-right { display: flex; align-items: center; gap: 7px; flex-wrap: wrap; min-width: 0; }

.price-block { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.range-move { display: flex; flex-direction: column; align-items: flex-start; gap: 2px; }
.range-time { color: var(--ct-muted); font-size: 10.5px; line-height: 1.35; }
.chart-refresh { display: flex; align-items: center; gap: 8px; }
.chart-refresh .range-btn { flex-shrink: 0; }
.pill-toggle:disabled { opacity: .55; cursor: default; }
.range-btn.active { border-color: var(--ct-accent-border); color: var(--ct-accent); background: var(--ct-accent-bg); }
.big-price { font-size: 21px; font-weight: 700; letter-spacing: -0.02em; }
.pct-pill { font-size: 11.5px; font-weight: 600; padding: 2px 7px; border-radius: 6px; }
.up { color: var(--ct-up); }
.down { color: var(--ct-down); }
.pct-pill.up { background: var(--ct-up-bg); }
.pct-pill.down { background: var(--ct-down-bg); }

.ticker-stats { display: flex; align-items: center; gap: 16px; flex-wrap: wrap; }
.stat-item { display: flex; flex-direction: column; gap: 1px; }
.st-lbl { font-size: 10.5px; color: var(--ct-muted); }
.st-val { font-size: 12.5px; color: var(--ct-text); font-weight: 600; }
.st-badge { font-size: 11px; padding: 1px 7px; border-radius: 6px; font-weight: 600; }

.ct-btn {
  height: 26px;
  padding: 0 10px;
  border-radius: 7px;
  background: var(--ct-surface);
  border: 1px solid var(--ct-border);
  color: var(--ct-dim);
  font-size: 11.5px;
  font-weight: 500;
  cursor: pointer;
  transition: all 0.14s ease;
}
.ct-btn:hover {
  background: var(--ct-surface-hover);
  color: var(--ct-text);
}

.tf-bar {
  display: flex;
  align-items: center;
  gap: 9px;
  padding: 7px 14px;
  background: var(--ct-bar);
  border-bottom: 1px solid var(--ct-border);
  flex-wrap: wrap;
}
.tf-tabs {
  display: inline-flex;
  align-items: center;
  gap: 2px;
  padding: 2px;
  border-radius: 9px;
  background: var(--ct-surface);
}
.tf-tab {
  background: transparent;
  border: none;
  color: var(--ct-muted);
  font-size: 11.5px;
  font-weight: 600;
  padding: 4px 8px;
  border-radius: 7px;
  cursor: pointer;
  transition: all 0.14s ease;
}
.tf-tab:hover { color: var(--ct-text); }
.tf-tab.active {
  color: #ffffff;
  background: var(--ct-accent);
  box-shadow: 0 1px 3px rgba(0, 122, 255, 0.30);
}

.divider-v { width: 1px; height: 16px; background: var(--ct-border); }
.toggle-grp { display: flex; align-items: center; gap: 4px; flex-wrap: wrap; }
.grp-lbl { font-size: 11px; color: var(--ct-muted); font-weight: 500; }

.pill-toggle {
  background: var(--ct-surface);
  border: 1px solid transparent;
  color: var(--ct-muted);
  font-size: 11px;
  font-weight: 500;
  padding: 3px 8px;
  border-radius: 7px;
  cursor: pointer;
  transition: all 0.14s ease;
}
.pill-toggle:hover { background: var(--ct-surface-hover); color: var(--ct-text); }
.pill-toggle.on {
  background: var(--ct-gold-bg);
  border-color: var(--ct-gold-border);
  color: var(--ct-gold);
  font-weight: 600;
}
.pill-toggle.sub.on {
  background: var(--ct-accent-bg);
  border-color: var(--ct-accent-border);
  color: var(--ct-accent);
  font-weight: 600;
}

.zoom-presets { margin-left: auto; display: flex; align-items: center; justify-content: flex-end; gap: 4px; flex-wrap: wrap; }
.range-btn {
  background: var(--ct-surface);
  border: 1px solid var(--ct-border);
  color: var(--ct-muted);
  font-size: 11px;
  padding: 3px 8px;
  border-radius: 7px;
  cursor: pointer;
  transition: all 0.14s ease;
}
.range-btn:hover { color: var(--ct-text); background: var(--ct-surface-hover); }
.range-btn.reset { color: var(--ct-dim); }
.defaults-btn { display: inline-flex; align-items: center; gap: 4px; white-space: nowrap; }
.defaults-btn.configured { color: var(--ct-accent); border-color: var(--ct-accent-border); }

.diag-banner {
  padding: 11px 14px;
  background: var(--tint-purple);
  border-bottom: 1px solid var(--tint-purple-border);
  color: var(--ct-text);
}
.diag-top { display: flex; justify-content: space-between; align-items: center; }
.diag-meta { margin-left: 8px; color: var(--ct-muted); font-size: 11.5px; }
.diag-reason { margin-top: 6px; font-size: 12.5px; color: var(--ct-dim); line-height: 1.5; }
.diag-tags { margin-top: 6px; display: flex; gap: 6px; flex-wrap: wrap; align-items: center; }
.diag-pattern-pill {
  font-size: 11px;
  font-weight: 600;
  padding: 2px 8px;
  border-radius: 6px;
  background: var(--tint-purple);
  border: 1px solid var(--tint-purple-border);
  color: var(--apple-purple);
}
.diag-foot { font-size: 11px; color: var(--ct-muted); margin-left: auto; }

.canvas-shell {
  position: relative;
  background: var(--ct-bg);
  width: 100%;
}

.ribbon-strip {
  padding: 7px 76px 5px 12px;
  background: var(--ct-bg);
  border-bottom: 1px solid var(--ct-border);
}
.ribbon-rows { display: flex; flex-direction: column; gap: 3px; }
.ribbon-row { display: flex; align-items: center; gap: 8px; }
.ribbon-tf { width: 28px; font-size: 10.5px; color: var(--ct-muted); font-weight: 600; }
.ribbon-track {
  position: relative;
  flex: 1;
  height: 7px;
  background: var(--ct-surface);
  border-radius: 999px;
  overflow: hidden;
}
.ribbon-seg { position: absolute; top: 0; bottom: 0; opacity: 0.88; }

.ohlc-hud {
  position: absolute;
  left: 14px;
  right: 84px;
  z-index: 10;
  pointer-events: none;
  display: flex;
  flex-direction: column;
  gap: 3px;
}
.hud-line {
  display: inline-flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  font-size: 11.5px;
  color: var(--ct-muted);
  background: var(--ct-hud-bg);
  backdrop-filter: blur(8px);
  -webkit-backdrop-filter: blur(8px);
  padding: 2px 8px;
  border-radius: 6px;
  width: fit-content;
  max-width: 100%;
}
.hud-time { color: var(--ct-text); font-weight: 600; }
.hud-dim { color: var(--ct-dim); }
.hud-reg { font-weight: 700; }
.sub-hud { font-size: 11px; }
.hud-sep { color: var(--ct-border); }
.hud-hint { margin-left: 8px; font-size: 10.5px; color: var(--ct-muted); opacity: 0.78; }

.sub-hud-bar {
  position: absolute;
  left: 14px;
  top: 72%;
  z-index: 10;
  pointer-events: none;
  display: inline-flex;
  align-items: center;
  gap: 12px;
  font-size: 11px;
  color: var(--ct-muted);
  background: var(--ct-hud-bg);
  backdrop-filter: blur(8px);
  -webkit-backdrop-filter: blur(8px);
  padding: 2px 8px;
  border-radius: 6px;
}
.sub-title { color: var(--ct-text); font-weight: 600; }

.echarts-host {
  width: 100%;
  min-height: 520px;
  background: var(--ct-bg);
}
@media (max-width: 700px) {
  .ticker-bar, .tf-bar { padding-inline: 8px; }
  .tf-tabs { flex-wrap: wrap; min-width: 0; }
  .ticker-right :deep(.el-button + .el-button) { margin-left: 0; }
}
</style>
