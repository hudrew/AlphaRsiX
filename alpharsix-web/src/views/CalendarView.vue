<template>
  <div class="page-section">
    <!-- 1. NEXT MAJOR GOLD EVENT COUNTDOWN BANNER -->
    <div v-if="activeTab !== 'news'" class="hero-banner" :class="heroToneClass">
      <div class="hero-left">
        <div class="hero-badges">
          <el-tag effect="dark" type="danger" size="small">宏观核心驱动日历</el-tag>
          <el-tag v-if="nextEvent" effect="dark" :type="sensitivityTagType(nextEvent.goldSensitivity)" size="small">
            {{ sensitivityLabel(nextEvent.goldSensitivity) }}
          </el-tag>
          <el-tag v-if="nextEvent" effect="plain" type="info" size="small">
            {{ categoryLabel(nextEvent.category) }} · {{ nextEvent.currency }}
          </el-tag>
          <el-tag v-if="isBlackoutNow" effect="dark" type="danger" size="small">
            正在黑窗熔断保护期内
          </el-tag>
        </div>
        <div class="hero-title">
          <template v-if="nextEvent">
            {{ nextEvent.eventName }}
          </template>
          <template v-else>
            暂无待公布高危财经事件 · 点击右侧「同步公网日历」或「生成月度非农·CPI日程」
          </template>
        </div>
        <div v-if="nextEvent" class="hero-sub mono">
          <span>北京时间 {{ formatBjtFull(nextEvent.eventUtcMs) }} BJT</span>
          <span>·</span>
          <span>UTC {{ formatUtc(nextEvent.eventUtcMs) }}</span>
          <span v-if="nextEvent.forecast">· 预期 <b>{{ nextEvent.forecast }}</b></span>
          <span v-if="nextEvent.previous">· 前值 {{ nextEvent.previous }}</span>
          <span>· 影响品种: {{ (nextEvent.affectedSymbols || []).slice(0, 6).join(', ') }}</span>
        </div>
      </div>

      <div class="hero-right">
        <div v-if="nextEvent" class="countdown-box mono">
          <div class="cd-lbl">{{ countdownLabel }}</div>
          <div class="cd-val">{{ countdownText }}</div>
        </div>
        <div class="hero-actions">
          <el-button size="small" type="success" :loading="syncingFeed" @click="syncPublicFeed">
            同步公网日历
          </el-button>
          <el-button size="small" type="warning" plain :loading="seedingMacro" @click="seedMacroSchedule">
            生成非农/CPI日程
          </el-button>
          <el-button size="small" type="primary" @click="openCreateDialog()">
            + 新增大事件
          </el-button>
        </div>
      </div>
    </div>

    <!-- 2. KPI SUMMARY STRIP -->
    <div v-if="activeTab !== 'news'" class="kpi-grid">
      <div class="kpi-box">
        <div class="kpi-label">7日内重点高危事件</div>
        <div class="kpi-val" style="color: var(--apple-orange)">{{ upcoming7dGoldHighCount }}</div>
        <div class="kpi-sub">
          24小时内临近 {{ store.imminent24hGoldCount }} 条 · 总计 {{ store.calendarEvents.length }} 条日历记录
        </div>
      </div>

      <div class="kpi-box">
        <div class="kpi-label">{{ selectedSymbol }} 技术面综合评分</div>
        <div class="kpi-val" :style="{ color: biasColor(outlook?.technicalBias) }">
          {{ outlook ? `${outlook.technicalBiasScore > 0 ? '+' : ''}${outlook.technicalBiasScore}` : '--' }}
        </div>
        <div class="kpi-sub">
          {{ outlook?.technicalBiasLabel || '等待指标数据同步' }}
        </div>
      </div>

      <div class="kpi-box">
        <div class="kpi-label">8周期共振 / 蓄势收口</div>
        <div class="kpi-val" style="color: var(--apple-blue)">
          {{ outlook ? `${outlook.overallAlignmentScore > 0 ? '+' : ''}${outlook.overallAlignmentScore}` : '--' }}
          <span style="font-size: 13px; color: var(--apple-purple)">
            · {{ outlook?.squeezeTimeframes?.length || 0 }} 收口
          </span>
        </div>
        <div class="kpi-sub">
          <template v-if="outlook?.squeezeTimeframes?.length">
            BOLL收口: {{ outlook.squeezeTimeframes.join(', ') }}（变盘前兆）
          </template>
          <template v-else>
            超买 {{ outlook?.overboughtTimeframes?.length || 0 }} 周期 · 超卖 {{ outlook?.oversoldTimeframes?.length || 0 }} 周期
          </template>
        </div>
      </div>

      <div class="kpi-box">
        <div class="kpi-label">引擎黑窗联动保护</div>
        <div class="kpi-val" style="font-size: 17px; margin-top: 8px; color: var(--apple-green)">
          前 {{ Math.round((store.calendarMeta?.blackoutBeforeSec ?? 300) / 60) }}m / 后 {{ Math.round((store.calendarMeta?.blackoutAfterSec ?? 300) / 60) }}m
        </div>
        <div class="kpi-sub">
          自动同步至 <code class="mono">news_calendar.csv</code> · 黑窗期自动 HALT 静默假信号
        </div>
      </div>
    </div>

    <!-- 3. MAIN WORKSPACE TABS -->
    <el-card shadow="never" :class="{ 'news-calendar-card': activeTab === 'news' }">
      <el-tabs v-model="activeTab">
        <el-tab-pane label="黄金资讯" name="news" lazy>
          <GoldNewsPanel v-if="activeTab === 'news'" />
        </el-tab-pane>
        <!-- TAB 1: INDICATOR x CALENDAR LINKAGE & PRE-EVENT OUTLOOK -->
        <el-tab-pane label="事件前指标联动预判" name="outlook">
          <div class="outlook-toolbar">
            <div style="display: flex; align-items: center; gap: 10px; flex-wrap: wrap">
              <span class="lbl">联动品种：</span>
              <el-select v-model="selectedSymbol" size="small" style="width: 120px" @change="loadOutlook">
                <el-option v-for="sym in symbolOptions" :key="sym" :label="sym" :value="sym" />
              </el-select>

              <span class="lbl">预判目标事件：</span>
              <el-select
                v-model="selectedEventId"
                size="small"
                style="width: 380px"
                placeholder="自动选择最近高危事件"
                clearable
                @change="loadOutlook"
              >
                <el-option
                  v-for="ev in symbolRelatedEvents"
                  :key="ev.eventId"
                  :label="`[${formatBjtShort(ev.eventUtcMs)}] ${ev.importance} · ${ev.eventName}`"
                  :value="ev.eventId"
                />
              </el-select>
            </div>

            <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap">
              <el-button size="small" class="apple-ai-btn" :loading="aiLoading" :disabled="!outlook?.targetEvent" @click="runAiNewsImpact(outlook.targetEvent)">
                ✦ AI 语义冲击深度评估
              </el-button>
              <el-button size="small" plain @click="jumpToChart(selectedSymbol, 'H1')">看 H1 K线 →</el-button>
              <el-button size="small" plain @click="router.push({ path: '/indicators', query: { tab: 'radar' } })">指标雷达 →</el-button>
            </div>
          </div>

          <!-- Manual AI News Semantic Impact Simulator (migrated from AiCenterView for single source of truth) -->
          <div class="manual-sim-box">
            <span class="lbl">手动事件冲击模拟：</span>
            <el-select v-model="simForm.currency" size="small" style="width: 86px">
              <el-option v-for="c in ['USD', 'EUR', 'GBP', 'JPY', 'AUD', 'CAD', 'CHF']" :key="c" :label="c" :value="c" />
            </el-select>
            <el-input
              v-model="simForm.eventName"
              size="small"
              placeholder="输入任意事件名，如 US Non-Farm Payrolls (NFP) / CPI"
              style="flex: 1; min-width: 220px"
            />
            <el-input v-model="simForm.actual" size="small" placeholder="实值(可选)" style="width: 96px" />
            <el-input v-model="simForm.forecast" size="small" placeholder="预期(可选)" style="width: 96px" />
            <el-button size="small" type="primary" plain :loading="aiLoading" @click="runManualNewsImpact">
              模拟冲击与黑窗
            </el-button>
          </div>

          <!-- Post-event actual vs technical verification banner -->
          <div v-for="meeting in outlook?.meetingsWithoutReleaseTime || []" :key="meeting.bank + meeting.localDate" class="muted-2xs">
            {{ meeting.bank }} 决议日：{{ meeting.localDate }}（东京时间；会后公布，无固定时刻）
          </div>

          <el-alert
            v-if="outlook?.targetEvent?.source === 'TEMPLATE'"
            type="info"
            title="当前为兜底日程，建议同步真实日历"
            :closable="false"
          />
          <el-alert
            v-else-if="outlook?.postEventVerdict?.published"
            :type="outlook.postEventVerdict.alignedWithTechnical ? 'success' : 'warning'"
            show-icon
            :closable="false"
            style="margin-bottom: 12px"
            :title="outlook.postEventVerdict.summary"
          />

          <!-- AI News Impact Result Banner -->
          <div v-if="aiNewsResult" class="ai-impact-box">
            <div class="ai-impact-top">
              <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap">
                <el-tag effect="dark" :type="aiNewsResult.severity === 'EXTREME' ? 'danger' : 'warning'" size="small">
                  AI 冲击等级: {{ aiNewsResult.severity }}
                </el-tag>
                <el-tag effect="dark" type="info" size="small" class="mono">
                  建议黑窗: 前 {{ aiNewsResult.recommendedBlackoutBeforeSec }}s / 后 {{ aiNewsResult.recommendedBlackoutAfterSec }}s
                </el-tag>
                <el-tag effect="plain" size="small">
                  宏观偏向: {{ DIR_CN[aiNewsResult.macroBias] || aiNewsResult.macroBias }}
                </el-tag>
              </div>
              <el-button link size="small" @click="aiNewsResult = null">关闭 ✕</el-button>
            </div>
            <div class="ai-impact-text">{{ aiNewsResult.impactSummary }}</div>
          </div>

          <div v-if="outlook" class="outlook-grid">
            <!-- LEFT: LIVE TECHNICAL POSTURE + VPVR KEY LEVELS -->
            <div class="panel-box">
              <div class="panel-hdr">
                <span>{{ selectedSymbol }} 事件前多周期技术面态势（实时联动指标引擎）</span>
                <el-tag size="small" effect="dark" :type="outlook.technicalBias === 'BULLISH' ? 'success' : (outlook.technicalBias === 'BEARISH' ? 'danger' : 'info')">
                  {{ outlook.technicalBiasLabel }}
                </el-tag>
              </div>

              <!-- Key VPVR & Price Ladder -->
              <div class="levels-strip mono">
                <div class="lvl-card res">
                  <span class="lvl-lbl">H1 VAH 阻力位</span>
                  <span class="lvl-val">{{ fmtPrice(outlook.keyLevels?.vahResistance) }}</span>
                </div>
                <div class="lvl-card poc">
                  <span class="lvl-lbl">H1 POC 筹码中枢</span>
                  <span class="lvl-val">{{ fmtPrice(outlook.keyLevels?.pocPivot) }}</span>
                </div>
                <div class="lvl-card live">
                  <span class="lvl-lbl">当前现价</span>
                  <span class="lvl-val">{{ fmtPrice(outlook.keyLevels?.livePrice) }}</span>
                </div>
                <div class="lvl-card sup">
                  <span class="lvl-lbl">H1 VAL 支撑位</span>
                  <span class="lvl-val">{{ fmtPrice(outlook.keyLevels?.valSupport) }}</span>
                </div>
              </div>

              <div v-if="outlook.historicalImpact?.status === 'REVIEWED_HISTORY'" class="hist-impact-box">
                <div class="hist-impact-hdr">
                  <b class="hist-impact-title">历史冲击参考 · {{ outlook.historicalImpact.profileName }}</b>
                  <span class="mono hist-impact-nums">样本 {{ outlook.historicalImpact.sampleCount }} 个</span>
                </div>
                <div class="hist-impact-note">
                  15m 中位 / P90：{{ Number(outlook.historicalImpact.median15mPips).toFixed(1) }} /
                  {{ Number(outlook.historicalImpact.p9015mPips).toFixed(1) }}p ·
                  1h 中位 / P90：{{ Number(outlook.historicalImpact.median1hPips).toFixed(1) }} /
                  {{ Number(outlook.historicalImpact.p901hPips).toFixed(1) }}p ·
                  双扫率 15m / 1h：{{ Number(outlook.historicalImpact.dualSweep15mPct).toFixed(1) }}% /
                  {{ Number(outlook.historicalImpact.dualSweep1hPct).toFixed(1) }}%
                </div>
              </div>
              <div v-else class="hist-impact-note">暂无经核验的同品种、同类历史事件样本</div>

              <el-empty
                v-if="!outlook.hasLiveIndicatorData"
                description="暂无活跃指标快照，请先点击顶栏「同步免费行情」或提交回测任务"
              />
              <el-table v-else :data="outlook.timeframeBreakdown" size="small" stripe max-height="320">
                <el-table-column label="周期" width="66">
                  <template #default="{ row }"><b>{{ tfLabel(row.timeframe) }}</b></template>
                </el-table-column>
                <el-table-column label="行情状态" width="118">
                  <template #default="{ row }">
                    <span class="mini-reg" :class="`reg-tag-${row.alpharsix}`">
                      {{ DIR_ICON[row.dir] || '—' }} {{ ALPHARSIX_CN[row.alpharsix] || row.alpharsix }}
                    </span>
                  </template>
                </el-table-column>
                <el-table-column label="EMA排列" width="84">
                  <template #default="{ row }">
                    <span :class="row.emaAlignment === 'BULL_ALIGNED' ? 'c-up' : (row.emaAlignment === 'BEAR_ALIGNED' ? 'c-down' : 'c-flat')">
                      {{ row.emaAlignment === 'BULL_ALIGNED' ? '▲ 多头' : (row.emaAlignment === 'BEAR_ALIGNED' ? '▼ 空头' : '— 交织') }}
                    </span>
                  </template>
                </el-table-column>
                <el-table-column label="RSI(14)" width="76">
                  <template #default="{ row }">
                    <span class="mono" :style="{ color: rsiColor(row.rsi14) }">{{ Number(row.rsi14).toFixed(1) }}</span>
                  </template>
                </el-table-column>
                <el-table-column label="MACD柱" width="86">
                  <template #default="{ row }">
                    <span class="mono" :class="row.macdHist >= 0 ? 'c-up' : 'c-down'">
                      {{ row.macdHist >= 0 ? '+' : '' }}{{ Number(row.macdHist).toFixed(3) }}
                    </span>
                  </template>
                </el-table-column>
                <el-table-column label="BOLL/蓄势" min-width="95">
                  <template #default="{ row }">
                    <span v-if="row.bollSqueeze" class="sqz-pill">收口蓄势</span>
                    <span v-else class="mono c-flat">BW {{ Number(row.bollWidthPct).toFixed(2) }}%</span>
                  </template>
                </el-table-column>
              </el-table>
            </div>

            <!-- RIGHT: 3 SCENARIO PLAYBOOKS -->
            <div class="panel-box">
              <div class="panel-hdr">
                <span>事件前情景推演矩阵（基本面预期差 × 实时技术面）</span>
                <span v-if="outlook.targetEvent" class="mono muted-xs">
                  {{ formatBjtShort(outlook.targetEvent.eventUtcMs) }} BJT
                </span>
              </div>

              <div v-if="outlook.targetEvent" class="target-ev-strip">
                <div>
                  <b>{{ outlook.targetEvent.eventName }}</b>
                  <span class="mono muted-xs" style="margin-left: 8px">
                    预期: {{ outlook.targetEvent.forecast || '待定' }} · 前值: {{ outlook.targetEvent.previous || '--' }}
                    <template v-if="outlook.targetEvent.actual"> · 实值: <b style="color: var(--apple-blue)">{{ outlook.targetEvent.actual }}</b></template>
                  </span>
                </div>
                <el-tag size="small" effect="plain" :type="goldModeTagType(outlook.targetEvent.goldImpactMode)">
                  {{ goldModeLabel(outlook.targetEvent.goldImpactMode) }}
                </el-tag>
              </div>

              <div class="scenario-list">
                <div
                  v-for="sc in outlook.scenarios || []"
                  :key="sc.key"
                  class="scenario-card"
                  :class="`tone-${sc.tone}`"
                >
                  <div class="sc-top">
                    <span class="sc-title">{{ sc.title }}</span>
                    <el-tag
                      size="small"
                      effect="dark"
                      :type="sc.tone === 'bull' ? 'success' : (sc.tone === 'bear' ? 'danger' : 'warning')"
                    >
                      {{ sc.verdictTag }}
                    </el-tag>
                  </div>
                  <div class="sc-trigger">触发条件：{{ sc.trigger }}</div>
                  <div class="sc-body">{{ sc.analysis }}</div>
                </div>
              </div>
            </div>
          </div>
        </el-tab-pane>

        <!-- TAB 2: FULL ECONOMIC CALENDAR & MAJOR EVENTS TABLE -->
        <el-tab-pane :label="`财经事件日历 (${filteredEvents.length})`" name="calendar">
          <div class="filter-bar">
            <div class="filter-left">
              <el-switch v-model="goldOnlyFilter" active-text="仅看影响当前默认品种 (XAUUSD)" />
              <el-radio-group v-model="timeScope" size="small">
                <el-radio-button value="upcoming">即将到来</el-radio-button>
                <el-radio-button value="week">前后7天</el-radio-button>
                <el-radio-button value="all">全部记录</el-radio-button>
              </el-radio-group>
              <el-select v-model="catFilter" size="small" style="width: 138px">
                <el-option label="全部事件类型" value="ALL" />
                <el-option label="非农就业 (NFP)" value="NFP" />
                <el-option label="通胀 CPI" value="CPI" />
                <el-option label="美联储 FOMC" value="FOMC" />
                <el-option label="核心 PCE" value="PCE" />
                <el-option label="就业/初请失业金" value="JOBS" />
                <el-option label="PMI / GDP / 零售" value="PMI_GDP" />
                <el-option label="央行与购金" value="CENTRAL_BANK" />
                <el-option label="地缘/避险大事件" value="GEOPOLITICAL" />
              </el-select>
              <el-select v-model="impFilter" size="small" style="width: 112px">
                <el-option label="全部级别" value="ALL" />
                <el-option label="高危 (HIGH)" value="HIGH" />
                <el-option label="中级 (MED)" value="MEDIUM" />
                <el-option label="一般 (LOW)" value="LOW" />
              </el-select>
              <el-input v-model="searchText" size="small" placeholder="搜索非农 / CPI / 鲍威尔..." clearable style="width: 200px" />
            </div>
          </div>

          <el-table :data="filteredEvents" stripe size="small" max-height="520" empty-text="暂无匹配的财经日历事件">
            <el-table-column label="北京时间 (BJT)" width="155">
              <template #default="{ row }">
                <div class="mono" style="font-weight: 600">{{ formatBjtFull(row.eventUtcMs) }}</div>
                <div class="mono muted-2xs">{{ formatCountdownMini(row.eventUtcMs) }}</div>
              </template>
            </el-table-column>

            <el-table-column label="级别" width="84" align="center">
              <template #default="{ row }">
                <el-tag
                  size="small"
                  effect="dark"
                  :type="row.importance === 'HIGH' ? 'danger' : (row.importance === 'MEDIUM' ? 'warning' : 'info')"
                >
                  {{ row.importance === 'HIGH' ? '★★★ 高' : (row.importance === 'MEDIUM' ? '★★ 中' : '★ 低') }}
                </el-tag>
              </template>
            </el-table-column>

            <el-table-column label="币种 / 类别" width="128">
              <template #default="{ row }">
                <div style="display: flex; align-items: center; gap: 4px; flex-wrap: wrap">
                  <el-tag size="small" effect="plain" type="info">{{ row.currency }}</el-tag>
                  <el-tag size="small" type="info">{{ categoryLabel(row.category) }}</el-tag>
                </div>
              </template>
            </el-table-column>

            <el-table-column label="事件名称与传导说明" min-width="240">
              <template #default="{ row }">
                <div style="font-weight: 600; color: var(--text-primary)">{{ row.eventName }}</div>
                <div v-if="row.notes" class="muted-2xs" style="margin-top: 2px">{{ row.notes }}</div>
              </template>
            </el-table-column>

            <el-table-column label="前值 / 预期 / 实值" width="205">
              <template #default="{ row }">
                <span v-if="row.source === 'TEMPLATE'" class="muted-2xs">当前为兜底日程，建议同步真实日历</span>
                <div v-else class="val-triplet mono">
                  <span>前: {{ row.previous || '--' }}</span>
                  <span>预: <b style="color: var(--apple-orange)">{{ row.forecast || '--' }}</b></span>
                  <span>
                    实:
                    <b v-if="row.actual" style="color: var(--apple-blue)">{{ row.actual }}</b>
                    <el-button v-else link type="primary" size="small" style="padding: 0; height: auto" @click="openQuickActual(row)">
                      录入
                    </el-button>
                  </span>
                </div>
              </template>
            </el-table-column>

            <el-table-column label="黄金影响判定" width="126" align="center">
              <template #default="{ row }">
                <el-tag v-if="row.source === 'TEMPLATE'" size="small" type="info">兜底日程</el-tag>
                <el-tag
                  v-else-if="row.surpriseDirection === 'BULLISH_GOLD'"
                  size="small"
                  effect="dark"
                  type="success"
                >
                  ▲ 利多黄金
                </el-tag>
                <el-tag
                  v-else-if="row.surpriseDirection === 'BEARISH_GOLD'"
                  size="small"
                  effect="dark"
                  type="danger"
                >
                  ▼ 利空黄金
                </el-tag>
                <el-tag
                  v-else-if="row.surpriseDirection === 'NEUTRAL'"
                  size="small"
                  effect="dark"
                  type="info"
                >
                  — 符合预期
                </el-tag>
                <el-tag v-else size="small" effect="plain" :type="goldModeTagType(row.goldImpactMode)">
                  {{ goldModeShort(row.goldImpactMode) }}
                </el-tag>
              </template>
            </el-table-column>

            <el-table-column label="操作" width="210" fixed="right">
              <template #default="{ row }">
                <el-button link type="primary" size="small" @click="selectEventForOutlook(row)">联动预判</el-button>
                <el-button v-if="row.source !== 'TEMPLATE'" link size="small" style="color: var(--apple-purple)" @click="runAiNewsImpact(row)">AI评估</el-button>
                <el-button link type="warning" size="small" @click="openEditDialog(row)">编辑</el-button>
                <el-button link type="danger" size="small" @click="removeEvent(row)">删除</el-button>
              </template>
            </el-table-column>
          </el-table>
        </el-tab-pane>

        <!-- TAB 3: MACRO PLAYBOOK & QUICK PRESETS -->
        <el-tab-pane label="冲击规律与事件模板" name="guide">
          <div class="guide-grid">
            <div v-for="p in PRESETS" :key="p.key" class="guide-card">
              <div class="guide-top">
                <div>
                  <span class="guide-name">{{ p.label }}</span>
                  <el-tag size="small" effect="dark" type="danger" style="margin-left: 8px">{{ p.importance }}</el-tag>
                </div>
                <el-button size="small" type="primary" plain @click="openCreateDialog(p)">一键添加到日历</el-button>
              </div>
              <div class="guide-meta">
                <span>常规时间：{{ p.scheduleHint }}</span>
                <span>传导逻辑：{{ goldModeLabel(p.goldImpactMode) }}</span>
              </div>
              <div class="guide-desc">{{ p.notes }}</div>
            </div>
          </div>
        </el-tab-pane>
      </el-tabs>
    </el-card>

    <!-- CREATE / EDIT EVENT MODAL -->
    <el-dialog v-model="dialogOpen" :title="editingId ? '编辑财经事件 / 录入实值' : '新增宏观数据或大事件'" width="640px">
      <div v-if="!editingId" class="preset-bar">
        <span style="font-size: 12px; color: var(--text-secondary)">快捷模板：</span>
        <el-button v-for="p in PRESETS" :key="p.key" size="small" @click="applyPreset(p)">
          {{ p.shortLabel }}
        </el-button>
      </div>

      <el-form :model="form" label-position="top" size="small">
        <el-form-item label="事件名称">
          <el-input v-model="form.eventName" placeholder="如：美国非农就业人口变动 (NFP) / 中东地缘局势升级" />
        </el-form-item>

        <div class="form-row-3">
          <el-form-item label="关联币种 / 范围">
            <el-select v-model="form.currency" style="width: 100%">
              <el-option label="USD (美国·核心影响黄金)" value="USD" />
              <el-option label="GEO (地缘/避险·全市场)" value="GEO" />
              <el-option label="EUR (欧元区)" value="EUR" />
              <el-option label="GBP (英国)" value="GBP" />
              <el-option label="JPY (日本)" value="JPY" />
              <el-option label="CNY (中国/央行购金)" value="CNY" />
              <el-option label="AUD (澳大利亚)" value="AUD" />
              <el-option label="CAD (加拿大)" value="CAD" />
              <el-option label="CHF (瑞士)" value="CHF" />
            </el-select>
          </el-form-item>

          <el-form-item label="事件类别">
            <el-select v-model="form.category" style="width: 100%">
              <el-option label="非农就业 (NFP)" value="NFP" />
              <el-option label="通胀 CPI" value="CPI" />
              <el-option label="美联储 FOMC" value="FOMC" />
              <el-option label="核心 PCE" value="PCE" />
              <el-option label="就业/初请失业金" value="JOBS" />
              <el-option label="PMI / GDP / 零售" value="PMI_GDP" />
              <el-option label="央行与购金" value="CENTRAL_BANK" />
              <el-option label="地缘/避险大事件" value="GEOPOLITICAL" />
              <el-option label="其他宏观事件" value="OTHER" />
            </el-select>
          </el-form-item>

          <el-form-item label="重要级别">
            <el-select v-model="form.importance" style="width: 100%">
              <el-option label="HIGH (高危·触发黑窗)" value="HIGH" />
              <el-option label="MEDIUM (中级)" value="MEDIUM" />
              <el-option label="LOW (一般)" value="LOW" />
            </el-select>
          </el-form-item>
        </div>

        <div class="form-row-2">
          <el-form-item label="公布时间（北京时间 BJT UTC+8）">
            <el-date-picker
              v-model="form.bjtDateTime"
              type="datetime"
              format="YYYY-MM-DD HH:mm:ss"
              value-format="YYYY-MM-DD HH:mm:ss"
              placeholder="选择北京时间"
              style="width: 100%"
            />
          </el-form-item>

          <el-form-item label="黄金利多/利空传导逻辑">
            <el-select v-model="form.goldImpactMode" style="width: 100%">
              <el-option label="逆向美元型（实值>预期 利空黄金，如非农/CPI/PCE）" value="INVERSE_USD" />
              <el-option label="正向黄金型（实值>预期 利多黄金，如失业率/初请/避险）" value="DIRECT_GOLD" />
              <el-option label="双向高波型（讲话/纪要/发布会，防双向洗盘）" value="NEUTRAL_VOLATILITY" />
            </el-select>
          </el-form-item>
        </div>

        <div class="form-row-3">
          <el-form-item label="前值 (Previous)">
            <el-input v-model="form.previous" placeholder="如 190K / 2.7%" />
          </el-form-item>
          <el-form-item label="市场预期 (Forecast)">
            <el-input v-model="form.forecast" placeholder="如 185K / 2.6%" />
          </el-form-item>
          <el-form-item label="公布实值 (Actual，公布后录入)">
            <el-input v-model="form.actual" placeholder="公布后填写自动判多空" />
          </el-form-item>
        </div>

        <el-form-item label="备注与行情推演要点">
          <el-input v-model="form.notes" type="textarea" :rows="2" placeholder="记录关注分项、市场定价或避险背景" />
        </el-form-item>
      </el-form>

      <template #footer>
        <el-button @click="dialogOpen = false">取消</el-button>
        <el-button type="primary" :loading="savingEvent" @click="submitEvent">保存至日历</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, computed, watch, onMounted, onUnmounted } from 'vue';
import { usePolling } from '@/composables/usePolling';
import { createLatestRequestGuard } from '@/composables/latestRequest';
import { useRouter } from 'vue-router';
import { ElMessage, ElMessageBox } from 'element-plus';
import { useAlpharsixStore } from '@/stores/alpharsixStore';
import { apiRequest, tfLabel, ALPHARSIX_CN, DIR_ICON, DIR_CN, formatUtc } from '@/api/client';
import { useUrlTab } from '@/composables/useUrlTab';
import GoldNewsPanel from '@/components/GoldNewsPanel.vue';

interface EventPreset {
  key: string;
  shortLabel: string;
  label: string;
  eventName: string;
  currency: string;
  category: string;
  importance: string;
  goldImpactMode: string;
  forecast: string;
  previous: string;
  scheduleHint: string;
  notes: string;
}

const PRESETS: EventPreset[] = [
  {
    key: 'NFP',
    shortLabel: '非农 NFP',
    label: '美国非农就业人口 (NFP)',
    eventName: '美国非农就业人口变动 (US Non-Farm Payrolls / NFP)',
    currency: 'USD',
    category: 'NFP',
    importance: 'HIGH',
    goldImpactMode: 'INVERSE_USD',
    forecast: '185K',
    previous: '190K',
    scheduleHint: '每月首个周五 20:30 / 21:30 BJT',
    notes: '黄金第一波动引擎：非农大幅低于预期且失业率上升时，美元与美债收益率跳水，黄金易触发单边拉升。'
  },
  {
    key: 'CPI',
    shortLabel: '美国 CPI',
    label: '美国 CPI / 核心 CPI 通胀数据',
    eventName: '美国 CPI & 核心 CPI 消费者物价指数 (US CPI)',
    currency: 'USD',
    category: 'CPI',
    importance: 'HIGH',
    goldImpactMode: 'INVERSE_USD',
    forecast: '2.6%',
    previous: '2.7%',
    scheduleHint: '每月中旬周三 20:30 / 21:30 BJT',
    notes: '通胀粘性核心锚点：核心 CPI 超预期压制降息定价、短线利空黄金；通胀回落则迅速引爆黄金多头。'
  },
  {
    key: 'FOMC',
    shortLabel: 'FOMC 议息',
    label: '美联储 FOMC 利率决议 & 点阵图',
    eventName: '美联储 FOMC 利率决议与政策声明 (Fed Rate Decision)',
    currency: 'USD',
    category: 'FOMC',
    importance: 'HIGH',
    goldImpactMode: 'INVERSE_USD',
    forecast: '4.25%',
    previous: '4.50%',
    scheduleHint: '议息周四凌晨 02:00 / 03:00 BJT',
    notes: '决议公布瞬间极易出现双向扫损，30 分钟后的鲍威尔新闻发布会往往决定最终趋势方向。'
  },
  {
    key: 'PCE',
    shortLabel: '核心 PCE',
    label: '美国核心 PCE 物价指数',
    eventName: '美国核心 PCE 物价指数 (US Core PCE)',
    currency: 'USD',
    category: 'PCE',
    importance: 'HIGH',
    goldImpactMode: 'INVERSE_USD',
    forecast: '2.5%',
    previous: '2.6%',
    scheduleHint: '每月末周五 20:30 / 21:30 BJT',
    notes: '美联储最核心通胀指标，常在月末收周线时与 H4/D1 指标共振形成趋势延续。'
  },
  {
    key: 'CLAIMS',
    shortLabel: '初请失业金',
    label: '美国当周初请失业金人数',
    eventName: '美国当周初请失业金人数 (Initial Jobless Claims)',
    currency: 'USD',
    category: 'JOBS',
    importance: 'MEDIUM',
    goldImpactMode: 'DIRECT_GOLD',
    forecast: '220K',
    previous: '218K',
    scheduleHint: '每周四 20:30 / 21:30 BJT',
    notes: '高频就业风向标：初请人数超预期上升反映就业降温，利多黄金。'
  },
  {
    key: 'GEO',
    shortLabel: '地缘/避险事件',
    label: '地缘冲突 / 关税 / 央行购金大事件',
    eventName: '全球地缘局势升级与避险资金异动事件',
    currency: 'GEO',
    category: 'GEOPOLITICAL',
    importance: 'HIGH',
    goldImpactMode: 'DIRECT_GOLD',
    forecast: '',
    previous: '',
    scheduleHint: '突发性 / 关键外交与关税节点',
    notes: '避险情绪与主权去美元化买盘驱动：往往打破常规美元负相关，推动黄金无视超买强势上行。'
  }
];

const router = useRouter();
const store = useAlpharsixStore();

const { activeTab } = useUrlTab(['calendar', 'outlook', 'guide', 'news'] as const, 'calendar');
const selectedSymbol = ref('XAUUSD');
const selectedEventId = ref('');
const outlook = ref<any>(null);
const aiNewsResult = ref<any>(null);
const aiLoading = ref(false);
const simForm = reactive({
  currency: 'USD',
  eventName: 'US Non-Farm Payrolls (NFP)',
  actual: '',
  forecast: ''
});

const syncingFeed = ref(false);
const seedingMacro = ref(false);

// Table filters
const goldOnlyFilter = ref(true);
const timeScope = ref<'upcoming' | 'week' | 'all'>('upcoming');
const catFilter = ref('ALL');
const impFilter = ref('ALL');
const searchText = ref('');

// Create / Edit modal state
const dialogOpen = ref(false);
const editingId = ref('');
const savingEvent = ref(false);
const form = reactive({
  eventName: '',
  currency: 'USD',
  category: 'NFP',
  importance: 'HIGH',
  bjtDateTime: '',
  goldImpactMode: 'INVERSE_USD',
  previous: '',
  forecast: '',
  actual: '',
  notes: ''
});

// Live 1-second ticker for countdown
const nowMs = ref(Date.now());
let tickTimer: number | null = null;

const symbolOptions = computed(() => {
  const set = new Set<string>(['XAUUSD']);
  store.activeSymbols.forEach((s) => set.add(s));
  store.instruments.forEach((i: any) => set.add(i.symbol));
  return Array.from(set);
});

const nextEvent = computed(() => store.nextMajorGoldEvent);

const isBlackoutNow = computed(() => {
  if (!nextEvent.value) return false;
  return nowMs.value >= nextEvent.value.blackoutStartUtcMs && nowMs.value <= nextEvent.value.blackoutEndUtcMs;
});

const heroToneClass = computed(() => {
  if (isBlackoutNow.value) return 'hero-blackout';
  if (nextEvent.value && nextEvent.value.eventUtcMs - nowMs.value <= 86_400_000) return 'hero-imminent';
  return 'hero-normal';
});

const countdownLabel = computed(() => {
  if (!nextEvent.value) return '';
  if (isBlackoutNow.value) return '黑窗熔断保护中';
  return nextEvent.value.eventUtcMs >= nowMs.value ? '距离公布倒计时' : '已公布耗时';
});

const countdownText = computed(() => {
  if (!nextEvent.value) return '--';
  const diffSec = Math.floor(Math.abs(nextEvent.value.eventUtcMs - nowMs.value) / 1000);
  const d = Math.floor(diffSec / 86400);
  const h = Math.floor((diffSec % 86400) / 3600);
  const m = Math.floor((diffSec % 3600) / 60);
  const s = diffSec % 60;
  const pad = (n: number) => String(n).padStart(2, '0');
  return d > 0 ? `${d}天 ${pad(h)}:${pad(m)}:${pad(s)}` : `${pad(h)}:${pad(m)}:${pad(s)}`;
});

const upcoming7dGoldHighCount = computed(() => {
  const now = nowMs.value;
  return store.calendarEvents.filter(
    (e) =>
      Array.isArray(e.affectedSymbols) &&
      e.affectedSymbols.includes('XAUUSD') &&
      e.importance === 'HIGH' &&
      e.eventUtcMs >= now - 3600_000 &&
      e.eventUtcMs <= now + 7 * 86_400_000
  ).length;
});

const symbolRelatedEvents = computed(() => {
  const sym = selectedSymbol.value;
  return store.calendarEvents.filter(
    (e) => Array.isArray(e.affectedSymbols) && e.affectedSymbols.includes(sym)
  );
});

const filteredEvents = computed(() => {
  const now = nowMs.value;
  const q = searchText.value.trim().toLowerCase();
  return store.calendarEvents.filter((e) => {
    if (goldOnlyFilter.value && !(Array.isArray(e.affectedSymbols) && e.affectedSymbols.includes('XAUUSD'))) {
      return false;
    }
    if (timeScope.value === 'upcoming' && e.eventUtcMs < now - 14_400_000) return false;
    if (timeScope.value === 'week' && (e.eventUtcMs < now - 7 * 86_400_000 || e.eventUtcMs > now + 7 * 86_400_000)) {
      return false;
    }
    if (catFilter.value !== 'ALL' && e.category !== catFilter.value) return false;
    if (impFilter.value !== 'ALL' && e.importance !== impFilter.value) return false;
    if (q) {
      const hay = `${e.eventName} ${e.currency} ${e.category} ${e.notes || ''}`.toLowerCase();
      if (!hay.includes(q)) return false;
    }
    return true;
  });
});

function formatBjtFull(utcMs: number): string {
  if (!utcMs) return '--';
  return new Date(utcMs + 8 * 3600_000).toISOString().replace('T', ' ').slice(0, 16);
}

function formatBjtShort(utcMs: number): string {
  if (!utcMs) return '--';
  return new Date(utcMs + 8 * 3600_000).toISOString().replace('T', ' ').slice(5, 16);
}

function formatCountdownMini(utcMs: number): string {
  const diffMin = Math.round((utcMs - nowMs.value) / 60_000);
  if (Math.abs(diffMin) <= 5) return '⚡ 公布窗口期';
  if (diffMin > 0) {
    if (diffMin < 60) return `${diffMin} 分钟后`;
    const h = Math.floor(diffMin / 60);
    if (h < 24) return `${h} 小时 ${diffMin % 60} 分后`;
    return `${Math.floor(h / 24)} 天 ${h % 24} 小时后`;
  }
  const agoMin = Math.abs(diffMin);
  if (agoMin < 60) return `${agoMin} 分钟前`;
  const h = Math.floor(agoMin / 60);
  if (h < 24) return `${h} 小时前`;
  return `${Math.floor(h / 24)} 天前`;
}

function fmtPrice(v: any): string {
  const n = Number(v);
  if (!Number.isFinite(n) || n <= 0) return '--';
  const dec = selectedSymbol.value.startsWith('XAU') ? 2 : (selectedSymbol.value.endsWith('JPY') ? 3 : 5);
  return n.toFixed(dec);
}

function rsiColor(v: number) {
  if (v >= 70) return 'var(--apple-red)';
  if (v <= 30) return 'var(--apple-green)';
  return 'var(--apple-blue)';
}

function biasColor(bias?: string) {
  if (bias === 'BULLISH') return 'var(--apple-green)';
  if (bias === 'BEARISH') return 'var(--apple-red)';
  return 'var(--apple-orange)';
}

function categoryLabel(cat: string): string {
  const map: Record<string, string> = {
    NFP: '非农就业',
    CPI: '通胀 CPI',
    FOMC: '美联储 FOMC',
    PCE: '核心 PCE',
    JOBS: '就业数据',
    PMI_GDP: 'PMI/增长',
    CENTRAL_BANK: '央行利率',
    GEOPOLITICAL: '地缘避险',
    OTHER: '宏观事件'
  };
  return map[cat] || cat || '宏观';
}

function sensitivityLabel(s: string): string {
  if (s === 'EXTREME') return '黄金核弹级影响';
  if (s === 'HIGH') return '黄金高敏感';
  if (s === 'MEDIUM') return '黄金中敏感';
  return '一般影响';
}

function sensitivityTagType(s: string): any {
  if (s === 'EXTREME') return 'danger';
  if (s === 'HIGH') return 'warning';
  return 'info';
}

function goldModeLabel(m: string): string {
  if (m === 'DIRECT_GOLD') return '实值高/升级 → 利多黄金';
  if (m === 'NEUTRAL_VOLATILITY') return '双向高波（看措辞鹰鸽）';
  return '实值高 → 利多美元/利空黄金';
}

function goldModeShort(m: string): string {
  if (m === 'DIRECT_GOLD') return '高值利多金';
  if (m === 'NEUTRAL_VOLATILITY') return '双向高波';
  return '高值利空金';
}

function goldModeTagType(m: string): any {
  if (m === 'DIRECT_GOLD') return 'success';
  if (m === 'NEUTRAL_VOLATILITY') return 'warning';
  return 'info';
}

const outlookRequests = createLatestRequestGuard();
async function loadOutlook(silent = false) {
  const current = outlookRequests.begin();
  try {
    const q = new URLSearchParams({ symbol: selectedSymbol.value });
    if (selectedEventId.value) q.set('eventId', selectedEventId.value);
    const next = await apiRequest(`/calendar/outlook?${q.toString()}`);
    if (!current()) return;
    outlook.value = next;
    if (!selectedEventId.value && outlook.value?.targetEvent?.eventId) {
      selectedEventId.value = outlook.value.targetEvent.eventId;
    }
  } catch (e: any) {
    if (current() && !silent) ElMessage.error(`加载指标联动预判失败: ${e.message}`);
  }
}

async function syncPublicFeed() {
  syncingFeed.value = true;
  try {
    const res = await apiRequest('/calendar/sync', 'POST', { fallbackToSeed: true });
    await store.refreshCalendarEvents();
    await loadOutlook();
    if (res.synced) {
      ElMessage.success(`已同步公网财经日历（拉取 ${res.fetchedCount} 条 · 新增 ${res.addedCount} · 更新 ${res.updatedCount}）`);
    } else {
      ElMessage.warning(`公网日历暂不可达，已自动补齐标准月度宏观日程（总计 ${res.totalCount ?? store.calendarEvents.length} 条）`);
    }
  } catch (e: any) {
    ElMessage.error(`同步财经日历失败: ${e.message}`);
  } finally {
    syncingFeed.value = false;
  }
}

async function seedMacroSchedule() {
  seedingMacro.value = true;
  try {
    const res = await apiRequest('/calendar/seed-macro', 'POST');
    await store.refreshCalendarEvents();
    await loadOutlook();
    ElMessage.success(`已生成/补齐当月及下月非农·CPI·FOMC·PCE日程（新增 ${res.addedCount} 条，共 ${res.totalCount} 条）`);
  } catch (e: any) {
    ElMessage.error(`生成日程失败: ${e.message}`);
  } finally {
    seedingMacro.value = false;
  }
}

async function runAiNewsImpact(ev: any) {
  if (!ev) return;
  aiLoading.value = true;
  try {
    aiNewsResult.value = await apiRequest('/ai/news-impact', 'POST', {
      symbol: selectedSymbol.value,
      currency: ev.currency || 'USD',
      country: ev.country || 'US',
      importance: ev.importance || 'HIGH',
      eventName: ev.eventName,
      eventUtcMs: ev.eventUtcMs,
      actual: ev.actual || '',
      forecast: ev.forecast || '',
      previous: ev.previous || ''
    });
    activeTab.value = 'outlook';
  } catch (e: any) {
    ElMessage.error(`AI 冲击评估失败: ${e.message}`);
  } finally {
    aiLoading.value = false;
  }
}

async function runManualNewsImpact() {
  if (!simForm.eventName.trim()) {
    ElMessage.warning('请输入要评估的财经事件名称');
    return;
  }
  await runAiNewsImpact({
    currency: simForm.currency,
    eventName: simForm.eventName.trim(),
    actual: simForm.actual,
    forecast: simForm.forecast,
    importance: 'HIGH'
  });
}

function selectEventForOutlook(ev: any) {
  selectedEventId.value = ev.eventId;
  activeTab.value = 'outlook';
  loadOutlook();
}

function jumpToChart(sym: string, tf: string) {
  store.selectedChartSymbol = sym;
  store.selectedChartTf = tf;
  router.push('/chart');
}

function toBjtInputString(utcMs: number): string {
  return new Date(utcMs + 8 * 3600_000).toISOString().replace('T', ' ').slice(0, 19);
}

function bjtInputToUtcMs(bjtStr: string): number {
  const normalized = bjtStr.trim().replace(' ', 'T') + '+08:00';
  return Date.parse(normalized);
}

function applyPreset(p: EventPreset) {
  form.eventName = p.eventName;
  form.currency = p.currency;
  form.category = p.category;
  form.importance = p.importance;
  form.goldImpactMode = p.goldImpactMode;
  form.forecast = p.forecast;
  form.previous = p.previous;
  form.notes = p.notes;
}

function openCreateDialog(preset?: EventPreset) {
  editingId.value = '';
  const defaultUtc = Date.now() + 24 * 3600_000;
  form.eventName = '';
  form.currency = 'USD';
  form.category = 'NFP';
  form.importance = 'HIGH';
  form.bjtDateTime = toBjtInputString(defaultUtc);
  form.goldImpactMode = 'INVERSE_USD';
  form.previous = '';
  form.forecast = '';
  form.actual = '';
  form.notes = '';
  if (preset) applyPreset(preset);
  dialogOpen.value = true;
}

function openEditDialog(ev: any) {
  editingId.value = ev.eventId;
  form.eventName = ev.eventName;
  form.currency = ev.currency;
  form.category = ev.category;
  form.importance = ev.importance;
  form.bjtDateTime = toBjtInputString(ev.eventUtcMs);
  form.goldImpactMode = ev.goldImpactMode;
  form.previous = ev.previous || '';
  form.forecast = ev.forecast || '';
  form.actual = ev.actual || '';
  form.notes = ev.notes || '';
  dialogOpen.value = true;
}

async function openQuickActual(ev: any) {
  try {
    const { value } = await ElMessageBox.prompt(
      `请输入「${ev.eventName}」公布实值（预期 ${ev.forecast || '--'}，前值 ${ev.previous || '--'}），录入后将自动判定利多/利空黄金并更新联动预判：`,
      '快捷录入公布实值',
      { inputPlaceholder: '例如 160K / 2.4% / 4.3%', confirmButtonText: '保存并判定', cancelButtonText: '取消' }
    );
    await apiRequest(`/calendar/events/${encodeURIComponent(ev.eventId)}`, 'PUT', {
      eventId: ev.eventId,
      eventUtcMs: ev.eventUtcMs,
      currency: ev.currency,
      country: ev.country,
      importance: ev.importance,
      eventName: ev.eventName,
      actual: String(value || '').trim(),
      forecast: ev.forecast || '',
      previous: ev.previous || '',
      category: ev.category,
      goldImpactMode: ev.goldImpactMode,
      source: 'MANUAL',
      notes: ev.notes || ''
    });
    ElMessage.success('已录入公布实值并自动计算黄金多空影响');
    await store.refreshCalendarEvents();
    selectedEventId.value = ev.eventId;
    await loadOutlook();
  } catch (e: any) {
    if (e !== 'cancel') ElMessage.error(`录入失败: ${e.message}`);
  }
}

async function submitEvent() {
  if (!form.eventName.trim()) {
    ElMessage.warning('请输入事件名称');
    return;
  }
  const utcMs = bjtInputToUtcMs(form.bjtDateTime);
  if (!Number.isFinite(utcMs)) {
    ElMessage.warning('请选择有效的北京时间');
    return;
  }
  savingEvent.value = true;
  try {
    const payload = {
      eventId: editingId.value || undefined,
      eventUtcMs: utcMs,
      currency: form.currency,
      importance: form.importance,
      eventName: form.eventName.trim(),
      actual: form.actual.trim(),
      forecast: form.forecast.trim(),
      previous: form.previous.trim(),
      category: form.category,
      goldImpactMode: form.goldImpactMode,
      source: 'MANUAL',
      notes: form.notes.trim()
    };
    if (editingId.value) {
      await apiRequest(`/calendar/events/${encodeURIComponent(editingId.value)}`, 'PUT', payload);
      ElMessage.success('财经事件已更新并写入 news_calendar.csv');
    } else {
      const res = await apiRequest('/calendar/events', 'POST', payload);
      ElMessage.success('已新增财经大事件并同步至引擎黑窗配置');
      if (res?.event?.eventId) selectedEventId.value = res.event.eventId;
    }
    dialogOpen.value = false;
    await store.refreshCalendarEvents();
    await loadOutlook();
  } catch (e: any) {
    ElMessage.error(`保存失败: ${e.message}`);
  } finally {
    savingEvent.value = false;
  }
}

async function removeEvent(ev: any) {
  try {
    await ElMessageBox.confirm(`确认删除事件「${ev.eventName}」？`, '删除确认', { type: 'warning' });
    await apiRequest(`/calendar/events/${encodeURIComponent(ev.eventId)}`, 'DELETE');
    ElMessage.success('已删除事件');
    if (selectedEventId.value === ev.eventId) selectedEventId.value = '';
    await store.refreshCalendarEvents();
    await loadOutlook();
  } catch (e: any) {
    if (e !== 'cancel') ElMessage.error(`删除失败: ${e.message}`);
  }
}

watch(
  () => store.datasetVersion,
  () => {
    loadOutlook();
  }
);

usePolling(async () => {
  if (activeTab.value === 'news' || !store.apiOnline || document.visibilityState === 'hidden') return;
  await store.refreshCalendarEvents();
  await loadOutlook(true);
}, 60_000, { immediate: false });

onMounted(async () => {
  tickTimer = window.setInterval(() => {
    nowMs.value = Date.now();
  }, 1000);
  if (activeTab.value !== 'news') {
    await store.refreshCalendarEvents();
    await loadOutlook();
  }
});

watch(activeTab, async (next, previous) => {
  if (previous !== 'news' || next === 'news') return;
  await store.refreshCalendarEvents();
  await loadOutlook();
});

onUnmounted(() => {
  outlookRequests.invalidate();
  if (tickTimer !== null) clearInterval(tickTimer);
});
</script>

<style scoped>
@media (max-width: 700px) {
  .news-calendar-card :deep(.el-card__body) { padding: 9px; }
}

.hero-banner {
  background: var(--bg-card);
  border: 1px solid var(--border-hairline);
  border-left: 4px solid var(--apple-orange);
  border-radius: 14px;
  box-shadow: var(--shadow-card);
  padding: 15px 20px;
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 16px;
  flex-wrap: wrap;
}
.hero-banner.hero-imminent {
  border-left-color: var(--apple-orange);
  background: linear-gradient(135deg, var(--tint-orange), var(--bg-card) 60%);
}
.hero-banner.hero-blackout {
  border-left-color: var(--apple-red);
  background: linear-gradient(135deg, var(--tint-red), var(--bg-card) 60%);
}
.hero-left { flex: 1; min-width: 300px; }
.hero-badges { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; margin-bottom: 6px; }
.hero-title { font-size: 16px; font-weight: 600; letter-spacing: -0.015em; color: var(--text-primary); margin-bottom: 4px; }
.hero-sub { font-size: 12px; color: var(--text-secondary); display: flex; gap: 8px; flex-wrap: wrap; }
.hero-right { display: flex; align-items: center; gap: 14px; flex-wrap: wrap; }
.countdown-box {
  background: var(--bg-subtle);
  border: 1px solid var(--border-hairline);
  border-radius: 11px;
  padding: 8px 15px;
  text-align: center;
  min-width: 148px;
}
.cd-lbl { font-size: 10.5px; color: var(--text-tertiary); }
.cd-val { font-size: 17px; font-weight: 700; color: var(--apple-orange); margin-top: 2px; }
.hero-actions { display: flex; gap: 8px; flex-wrap: wrap; }

.outlook-toolbar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  margin-bottom: 10px;
}
.manual-sim-box {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  padding: 9px 12px;
  margin-bottom: 12px;
  border-radius: 10px;
  background: var(--bg-subtle);
  border: 1px solid var(--border-hairline);
}
.lbl { font-size: 12px; color: var(--text-secondary); font-weight: 500; }
.muted-xs { font-size: 11.5px; color: var(--text-secondary); }
.muted-2xs { font-size: 11px; color: var(--text-tertiary); }

.ai-impact-box {
  background: var(--tint-purple);
  border: 1px solid var(--tint-purple-border);
  border-radius: 12px;
  padding: 11px 14px;
  margin-bottom: 12px;
}
.ai-impact-top { display: flex; justify-content: space-between; align-items: center; margin-bottom: 6px; }
.ai-impact-text { font-size: 12.5px; color: var(--text-primary); line-height: 1.55; }

.hist-impact-box {
  margin: 4px 0;
  padding: 10px 12px;
  background: var(--bg-card);
  border: 1px solid var(--border-hairline);
  border-radius: 10px;
  font-size: 12px;
}
.hist-impact-hdr { display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 6px; margin-bottom: 4px; }
.hist-impact-title { color: var(--apple-orange); }
.hist-impact-nums { color: var(--apple-blue); }
.hist-surprise { color: var(--apple-green); margin-left: 6px; }
.hist-impact-note { color: var(--text-secondary); line-height: 1.5; }

.sqz-pill {
  display: inline-block;
  font-size: 11px;
  font-weight: 600;
  padding: 2px 8px;
  border-radius: 6px;
  background: var(--tint-purple);
  color: var(--apple-purple);
  border: 1px solid var(--tint-purple-border);
}

.outlook-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(460px, 1fr));
  gap: 14px;
}
.panel-box {
  background: var(--bg-subtle);
  border: 1px solid var(--border-hairline);
  border-radius: 12px;
  padding: 13px 14px;
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.panel-hdr {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
  font-size: 13px;
  font-weight: 600;
  color: var(--text-primary);
}
.levels-strip {
  display: grid;
  grid-template-columns: repeat(4, 1fr);
  gap: 8px;
}
.lvl-card {
  background: var(--bg-card);
  border: 1px solid var(--border-hairline);
  border-radius: 10px;
  padding: 8px 10px;
  display: flex;
  flex-direction: column;
  gap: 2px;
}
.lvl-card.res { border-top: 2px solid var(--apple-red); }
.lvl-card.poc { border-top: 2px solid var(--apple-orange); }
.lvl-card.live { border-top: 2px solid var(--apple-blue); }
.lvl-card.sup { border-top: 2px solid var(--apple-green); }
.lvl-lbl { font-size: 10.5px; color: var(--text-tertiary); }
.lvl-val { font-size: 13.5px; font-weight: 700; color: var(--text-primary); }

.mini-reg {
  display: inline-block;
  font-size: 11px;
  padding: 2px 7px;
  border-radius: 6px;
  white-space: nowrap;
}
.c-up { color: var(--apple-green); font-weight: 600; }
.c-down { color: var(--apple-red); font-weight: 600; }
.c-flat { color: var(--text-secondary); }

.target-ev-strip {
  background: var(--bg-card);
  border: 1px solid var(--border-hairline);
  border-radius: 10px;
  padding: 9px 12px;
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  font-size: 12.5px;
  color: var(--text-primary);
}
.scenario-list { display: flex; flex-direction: column; gap: 10px; }
.scenario-card {
  background: var(--bg-card);
  border: 1px solid var(--border-hairline);
  border-left: 3px solid var(--apple-blue);
  border-radius: 11px;
  padding: 11px 13px;
}
.scenario-card.tone-bull { border-left-color: var(--apple-green); }
.scenario-card.tone-bear { border-left-color: var(--apple-red); }
.scenario-card.tone-warn { border-left-color: var(--apple-orange); }
.sc-top { display: flex; justify-content: space-between; align-items: center; gap: 8px; margin-bottom: 4px; }
.sc-title { font-size: 13px; font-weight: 600; color: var(--text-primary); }
.sc-trigger { font-size: 11.5px; color: var(--text-secondary); margin-bottom: 5px; }
.sc-body { font-size: 12.5px; color: var(--text-primary); line-height: 1.55; }

.filter-bar { margin-bottom: 12px; }
.filter-left { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.val-triplet { display: flex; gap: 8px; font-size: 11.5px; flex-wrap: wrap; }

.guide-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(360px, 1fr));
  gap: 12px;
}
.guide-card {
  background: var(--bg-subtle);
  border: 1px solid var(--border-hairline);
  border-radius: 12px;
  padding: 13px 15px;
  display: flex;
  flex-direction: column;
  gap: 7px;
}
.guide-top { display: flex; justify-content: space-between; align-items: center; gap: 8px; }
.guide-name { font-size: 13.5px; font-weight: 600; color: var(--text-primary); }
.guide-meta { display: flex; gap: 12px; flex-wrap: wrap; font-size: 11.5px; color: var(--apple-orange); }
.guide-desc { font-size: 12px; color: var(--text-secondary); line-height: 1.55; }

.preset-bar { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; margin-bottom: 12px; }
.form-row-2 { display: grid; grid-template-columns: 1fr 1fr; gap: 10px; }
.form-row-3 { display: grid; grid-template-columns: repeat(3, 1fr); gap: 10px; }
</style>
