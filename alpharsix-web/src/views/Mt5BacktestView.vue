<template>
  <div class="page-section mt5-bt-page">
    <!-- TOP STATUS & QUICK ACTION BAR -->
    <div class="bt-toolbar">
      <div class="bt-toolbar-left">
        <div class="agent-pill" :class="overview?.agentOnline ? 'online' : 'offline'">
          <span class="dot" :class="{ pulsing: overview?.agentOnline }" />
          <span>{{ overview?.agentOnline ? 'Windows MT5 Agent 在线' : 'MT5 Agent 未连接（支持手动上传 / 模拟回测）' }}</span>
        </div>

        <el-tag size="small" :type="overview?.config?.autoArchiveEnabled ? 'success' : 'info'" effect="plain">
          自动存档: {{ overview?.config?.autoArchiveEnabled ? '已开启' : '已关闭' }}
        </el-tag>

        <span class="stats-inline mono">
          存档 <b>{{ overview?.totalArchives || 0 }}</b>
          (自动 {{ overview?.autoArchives || 0 }} · 手动 {{ overview?.manualArchives || 0 }}
          <span v-if="(overview?.stagingArchives || 0) > 0"> · 草稿 {{ overview.stagingArchives }}</span>)
          · 已 AI 诊断 <b>{{ overview?.aiReviewedArchives || 0 }}</b>
        </span>
      </div>

      <div class="bt-toolbar-right">
        <el-button size="small" type="primary" @click="openImportDialog">手动上传存档</el-button>
        <el-button size="small" @click="openAutoCfgDrawer">自动存档规则</el-button>
        <el-button size="small" plain type="primary" @click="agentGuideVisible = true">Windows Agent 指南</el-button>
        <el-button size="small" @click="$router.push('/mt5-trading')">实盘开关控制</el-button>
        <el-button size="small" :loading="loadingAll" @click="refreshAll">刷新</el-button>
      </div>
    </div>

    <!-- MAIN 5-WORKSPACE TABS -->
    <el-tabs v-model="activeTab" class="bt-main-tabs">
      <!-- ==================== TAB 1: MT5 STRATEGY TESTER RUNNER ==================== -->
      <el-tab-pane label="1. MT5 回测控制台" name="runner">
        <div class="runner-grid">
          <el-card shadow="never">
            <template #header>
              <div class="card-hdr">
                <span class="card-hdr-title">新建 MT5 Strategy Tester 回测 / 优化任务</span>
                <div class="hdr-actions">
                  <el-tag v-if="jobForm.parentArchiveId" size="small" type="warning" closable @close="jobForm.parentArchiveId = ''">
                    基于父存档复跑: {{ jobForm.parentArchiveId }}
                  </el-tag>
                  <el-switch
                    v-model="jobForm.mockRun"
                    size="small"
                    active-text="本地模拟演示"
                    inactive-text="本机真机 MT5"
                  />
                </div>
              </div>
            </template>

            <el-form :model="jobForm" label-position="top" size="small" class="tester-form">
              <div class="form-grid-3">
                <el-form-item label="EA 程序 (.ex5 路径或名称)">
                  <el-select
                    v-model="jobForm.eaPath"
                    filterable
                    allow-create
                    default-first-option
                    placeholder="选择 Agent 扫描的 .ex5 或手工输入"
                    style="width: 100%"
                  >
                    <el-option
                      v-for="ex in discoveredExperts"
                      :key="ex"
                      :label="ex"
                      :value="ex"
                    />
                  </el-select>
                </el-form-item>

                <el-form-item label="关联实盘策略（可选，用于一键同步护盾）">
                  <el-select v-model="jobForm.strategyId" clearable placeholder="不绑定" style="width: 100%">
                    <el-option
                      v-for="s in mt5LiveStrategies"
                      :key="s.strategyId"
                      :label="`${s.name} (Magic ${s.magicNumber} · ${s.symbol})`"
                      :value="s.strategyId"
                    />
                  </el-select>
                </el-form-item>

                <el-form-item label="任务 / 存档名称（留空自动命名）">
                  <el-input v-model="jobForm.name" placeholder="例如：黄金突破 v3.2 止损优化" />
                </el-form-item>
              </div>

              <div class="form-grid-3">
                <el-form-item label="交易品种（支持多选批量排队）">
                  <el-select v-model="jobForm.symbols" multiple filterable allow-create collapse-tags style="width: 100%">
                    <el-option v-for="sym in symbolChoices" :key="sym" :label="sym" :value="sym" />
                  </el-select>
                </el-form-item>

                <el-form-item label="K 线周期（支持多选批量排队）">
                  <el-select v-model="jobForm.timeframes" multiple collapse-tags style="width: 100%">
                    <el-option v-for="tf in ['M1', 'M5', 'M10', 'M15', 'M30', 'H1', 'H4', 'D1']" :key="tf" :label="tf" :value="tf" />
                  </el-select>
                </el-form-item>

                <el-form-item label="回测时间区间">
                  <div class="date-row">
                    <el-date-picker v-model="jobForm.fromDate" type="date" value-format="YYYY-MM-DD" style="width: 48%" />
                    <span>~</span>
                    <el-date-picker v-model="jobForm.toDate" type="date" value-format="YYYY-MM-DD" style="width: 48%" />
                  </div>
                  <div class="preset-btns">
                    <el-button link size="small" @click="applyDatePreset(1)">近1月</el-button>
                    <el-button link size="small" @click="applyDatePreset(3)">近3月</el-button>
                    <el-button link size="small" @click="applyDatePreset(6)">近6月</el-button>
                    <el-button link size="small" @click="applyDatePreset(12)">近1年</el-button>
                  </div>
                </el-form-item>
              </div>

              <div class="form-grid-4">
                <el-form-item label="建模模式 (Model)">
                  <el-select v-model="jobForm.model" style="width: 100%">
                    <el-option :value="4" label="基于真实报价的每次报价 (4)" />
                    <el-option :value="0" label="每次报价 (0)" />
                    <el-option :value="1" label="1 分钟 OHLC (1)" />
                    <el-option :value="2" label="仅开盘价 (2)" />
                    <el-option :value="3" label="数学计算 (3)" />
                  </el-select>
                </el-form-item>

                <el-form-item label="执行延迟 (Execution)">
                  <el-select v-model="jobForm.executionMode" style="width: 100%">
                    <el-option :value="0" label="无延迟 (0ms)" />
                    <el-option :value="20" label="固定 20ms" />
                    <el-option :value="50" label="固定 50ms" />
                    <el-option :value="120" label="固定 120ms（弱网压测）" />
                    <el-option :value="-1" label="随机延迟" />
                  </el-select>
                </el-form-item>

                <el-form-item label="点差 (0=当前历史点差)">
                  <el-input-number v-model="jobForm.spread" :min="0" :max="500" style="width: 100%" />
                </el-form-item>

                <el-form-item label="初始入金 / 杠杆">
                  <div class="date-row">
                    <el-input-number v-model="jobForm.deposit" :min="100" :step="1000" controls-position="right" style="width: 58%" />
                    <el-select v-model="jobForm.leverage" style="width: 40%">
                      <el-option value="1:50" label="1:50" />
                      <el-option value="1:100" label="1:100" />
                      <el-option value="1:200" label="1:200" />
                      <el-option value="1:500" label="1:500" />
                    </el-select>
                  </div>
                </el-form-item>
              </div>

              <div class="form-grid-4">
                <el-form-item label="优化模式 (Optimization)">
                  <el-select v-model="jobForm.optimization" style="width: 100%">
                    <el-option :value="0" label="禁用（单次回测）" />
                    <el-option :value="2" label="快速遗传算法 (推荐)" />
                    <el-option :value="1" label="慢速完整穷举" />
                    <el-option :value="3" label="所有市场报价品种" />
                  </el-select>
                </el-form-item>

                <el-form-item label="优化目标 (Criterion)">
                  <el-select v-model="jobForm.optimizationCriterion" :disabled="jobForm.optimization === 0" style="width: 100%">
                    <el-option :value="0" label="最大余额" />
                    <el-option :value="1" label="余额 × 盈利因子" />
                    <el-option :value="2" label="余额 × 预期收益" />
                    <el-option :value="3" label="余额 × (100 - 回撤)" />
                    <el-option :value="4" label="余额 × 恢复因子" />
                    <el-option :value="5" label="夏普比率" />
                    <el-option :value="6" label="自定义 OnTester()" />
                  </el-select>
                </el-form-item>

                <el-form-item label="前向验证 (Forward 防过拟合)">
                  <el-select v-model="jobForm.forwardMode" style="width: 100%">
                    <el-option :value="0" label="关闭" />
                    <el-option :value="1" label="1/2 前向盲测" />
                    <el-option :value="2" label="1/3 前向盲测 (推荐)" />
                    <el-option :value="3" label="1/4 前向盲测" />
                    <el-option :value="4" label="自定义前向日期" />
                  </el-select>
                </el-form-item>

                <el-form-item label="存档方式 & 可视化">
                  <div class="date-row">
                    <el-select v-model="jobForm.archiveMode" style="width: 58%">
                      <el-option value="AUTO" label="完成后自动存档" />
                      <el-option value="MANUAL" label="标记为手动永久档" />
                    </el-select>
                    <el-checkbox v-model="jobForm.visual">可视化</el-checkbox>
                  </div>
                </el-form-item>
              </div>

              <el-form-item v-if="jobForm.forwardMode === 4" label="自定义前向起始日期 (ForwardDate)">
                <el-date-picker v-model="jobForm.forwardDate" type="date" value-format="YYYY-MM-DD" />
              </el-form-item>
              <el-form-item v-if="canStreamCurve" label="回测净值">
                <el-checkbox v-model="jobForm.liveCurve">实时曲线（EA 已接入采样）</el-checkbox>
              </el-form-item>

              <!-- .SET PARAMETER VISUAL EDITOR -->
              <div class="set-editor-box">
                <div class="set-editor-hdr">
                  <span><b>EA 输入参数编辑器 (.set)</b> · 共 {{ jobForm.parameters.length }} 项</span>
                  <div class="hdr-actions">
                    <label class="file-btn">
                      导入 .set 文件
                      <input type="file" accept=".set,.txt" hidden @change="onUploadSetFileForRunner" />
                    </label>
                    <el-button size="small" @click="addRunnerParamRow">+ 新增参数</el-button>
                    <el-button size="small" @click="downloadRunnerSet">导出 .set</el-button>
                  </div>
                </div>

                <el-table :data="jobForm.parameters" size="small" max-height="210" empty-text="可点击「导入 .set 文件」或「新增参数」配置 EA 输入">
                  <el-table-column label="参数名" min-width="150">
                    <template #default="{ row }"><el-input v-model="row.name" size="small" class="mono" /></template>
                  </el-table-column>
                  <el-table-column label="当前值" width="110">
                    <template #default="{ row }"><el-input v-model="row.value" size="small" class="mono" /></template>
                  </el-table-column>
                  <el-table-column label="优化起点" width="90">
                    <template #default="{ row }"><el-input v-model="row.start" size="small" class="mono" /></template>
                  </el-table-column>
                  <el-table-column label="步长" width="80">
                    <template #default="{ row }"><el-input v-model="row.step" size="small" class="mono" /></template>
                  </el-table-column>
                  <el-table-column label="终点" width="90">
                    <template #default="{ row }"><el-input v-model="row.stop" size="small" class="mono" /></template>
                  </el-table-column>
                  <el-table-column label="优化" width="60" align="center">
                    <template #default="{ row }"><el-checkbox v-model="row.optimize" /></template>
                  </el-table-column>
                  <el-table-column width="60" align="center">
                    <template #default="{ $index }">
                      <el-button link type="danger" size="small" @click="jobForm.parameters.splice($index, 1)">删</el-button>
                    </template>
                  </el-table-column>
                </el-table>
              </div>

              <div class="submit-row">
                <el-input v-model="jobForm.notes" size="small" placeholder="可选：记录本次实验假设或修改说明（会写入存档备注）" style="max-width: 480px" />
                <el-button type="primary" :loading="submittingJob" @click="submitBacktestJob">
                  {{ jobForm.mockRun ? '立即运行模拟回测并存档' : `提交 ${jobForm.symbols.length * jobForm.timeframes.length} 个 MT5 回测任务` }}
                </el-button>
              </div>
            </el-form>
          </el-card>

          <!-- REALTIME JOB QUEUE -->
          <el-card shadow="never">
            <template #header>
              <div class="card-hdr">
                <span class="card-hdr-title">MT5 回测任务队列（共 {{ jobs.length }} 条）</span>
                <el-button size="small" @click="loadJobs">刷新队列</el-button>
              </div>
            </template>

            <el-table :data="jobs" size="small" stripe empty-text="暂无 MT5 回测任务">
              <el-table-column prop="name" label="任务名称" min-width="190" />
              <el-table-column label="品种 / 周期" width="120">
                <template #default="{ row }">
                  <b class="mono">{{ row.symbol }}</b> · {{ row.timeframe }}
                </template>
              </el-table-column>
              <el-table-column label="区间" width="175">
                <template #default="{ row }"><span class="mono">{{ row.fromDate }} ~ {{ row.toDate }}</span></template>
              </el-table-column>
              <el-table-column label="状态 / 进度" width="150">
                <template #default="{ row }">
                  <el-tag
                    size="small"
                    effect="dark"
                    :type="row.status === 'COMPLETED' ? 'success' : row.status === 'FAILED' ? 'danger' : row.status === 'CANCELLED' ? 'info' : 'warning'"
                  >
                    {{ jobStatusLabels[row.status] || row.status }}
                  </el-tag>
                </template>
              </el-table-column>
              <el-table-column label="执行日志" min-width="260">
                <template #default="{ row }">
                  <div class="mini-log mono">
                    {{ (row.logs || []).slice(-2).join(' | ') || row.errorMessage || '--' }}
                  </div>
                </template>
              </el-table-column>
              <el-table-column label="操作" width="290" fixed="right">
                <template #default="{ row }">
                  <el-button v-if="row.liveCurve" link type="primary" size="small" @click="openJobDrawer(row, 'curve')">
                    {{ terminalJobStatuses.includes(row.status) ? '净值曲线' : '实时曲线' }}
                  </el-button>
                  <el-button v-if="!row.mockRun && ['COMPLETED', 'FAILED', 'PARSING'].includes(row.status)"
                    link size="small" @click="openJobDrawer(row, 'files')">
                    原始文件
                  </el-button>
                  <el-button v-if="row.archiveId" link type="primary" size="small" @click="openArchiveReport(row.archiveId)">
                    查看存档
                  </el-button>
                  <el-button v-if="row.archiveId" link type="success" size="small" @click="openArchiveAi(row.archiveId)">
                    AI 分析
                  </el-button>
                  <el-button
                    v-if="['QUEUED', 'DISPATCHED', 'RUNNING'].includes(row.status)"
                    link
                    type="danger"
                    size="small"
                    @click="cancelJob(row.jobId)"
                  >
                    取消
                  </el-button>
                </template>
              </el-table-column>
            </el-table>
          </el-card>
        </div>
      </el-tab-pane>

      <!-- ==================== TAB 2: ARCHIVE LIBRARY (MANUAL & AUTO) ==================== -->
      <el-tab-pane :label="`2. 回测存档库 (${archives.length})`" name="archives">
        <el-card shadow="never">
          <template #header>
            <div class="archive-filter-bar">
              <div class="filter-left">
                <el-input v-model="archiveFilter.q" size="small" clearable placeholder="搜索存档名 / EA / 备注..." style="width: 210px" @keyup.enter="loadArchives" />
                <el-select v-model="archiveFilter.symbol" size="small" style="width: 115px" @change="loadArchives">
                  <el-option label="全部品种" value="ALL" />
                  <el-option v-for="sym in symbolChoices" :key="sym" :label="sym" :value="sym" />
                </el-select>
                <el-select v-model="archiveFilter.archiveMode" size="small" style="width: 115px" @change="loadArchives">
                  <el-option label="自动+手动" value="ALL" />
                  <el-option label="仅自动存档" value="AUTO" />
                  <el-option label="仅手动存档" value="MANUAL" />
                </el-select>
                <el-select v-model="archiveFilter.status" size="small" style="width: 115px" @change="loadArchives">
                  <el-option label="全部状态" value="ALL" />
                  <el-option label="正式存档" value="ARCHIVED" />
                  <el-option label="草稿待转正" value="STAGING" />
                </el-select>
                <el-checkbox v-model="archiveFilter.starredOnly" @change="loadArchives">仅星标</el-checkbox>
              </div>

              <div class="filter-right">
                <el-button
                  size="small"
                  type="warning"
                  plain
                  :disabled="selectedCompareIds.length < 2"
                  @click="goCompareSelected"
                >
                  A/B 对比已选 ({{ selectedCompareIds.length }})
                </el-button>
                <el-button size="small" type="primary" @click="openImportDialog">+ 手动上传建档</el-button>
              </div>
            </div>
          </template>

          <el-table
            :data="archives"
            size="small"
            stripe
            @selection-change="onArchiveSelectionChange"
            empty-text="暂无存档数据，可点击「手动上传建档」导入 MT5 HTML/XML 报告，或在控制台运行一次回测"
          >
            <el-table-column type="selection" width="40" />
            <el-table-column label="星标" width="52" align="center">
              <template #default="{ row }">
                <button class="star-btn" :class="{ active: row.starred }" @click="toggleStar(row)">
                  {{ row.starred ? '★' : '☆' }}
                </button>
              </template>
            </el-table-column>
            <el-table-column label="存档名称 / EA" min-width="230">
              <template #default="{ row }">
                <div class="arch-name-cell">
                  <a class="arch-link" @click="openArchiveReport(row.archiveId)">{{ row.name }}</a>
                  <div class="arch-sub mono">
                    {{ row.eaName }} · {{ row.symbol }} {{ row.timeframe }}
                    <span v-if="row.versionTag"> · {{ row.versionTag }}</span>
                  </div>
                </div>
              </template>
            </el-table-column>
            <el-table-column label="存档类型" width="140">
              <template #default="{ row }">
                <el-tag size="small" :type="row.archiveMode === 'MANUAL' ? 'primary' : 'success'" effect="plain">
                  {{ row.archiveMode === 'MANUAL' ? '手动' : '自动' }}
                </el-tag>
                <el-tag v-if="row.status === 'STAGING'" size="small" type="warning" style="margin-left: 4px">草稿</el-tag>
                <el-tag v-else-if="row.hasForward" size="small" type="info" style="margin-left: 4px">前向</el-tag>
              </template>
            </el-table-column>
            <el-table-column label="净利润" width="105" align="right">
              <template #default="{ row }">
                <b class="mono" :class="(row.metrics?.netProfit || 0) >= 0 ? 'pos' : 'neg'">
                  {{ fmtUsd(row.metrics?.netProfit) }}
                </b>
              </template>
            </el-table-column>
            <el-table-column label="PF" width="70" align="right">
              <template #default="{ row }"><span class="mono">{{ (row.metrics?.profitFactor || 0).toFixed(2) }}</span></template>
            </el-table-column>
            <el-table-column label="最大回撤" width="88" align="right">
              <template #default="{ row }"><span class="mono">{{ (row.metrics?.maxEquityDrawdownPct || 0).toFixed(1) }}%</span></template>
            </el-table-column>
            <el-table-column label="交易数 / 胜率" width="115" align="right">
              <template #default="{ row }">
                <span class="mono">{{ row.metrics?.totalTrades || 0 }} / {{ (row.metrics?.winRatePct || 0).toFixed(0) }}%</span>
              </template>
            </el-table-column>
            <el-table-column label="AI 诊断" width="105" align="center">
              <template #default="{ row }">
                <el-tag
                  v-if="row.latestAiGrade"
                  size="small"
                  effect="dark"
                  :type="gradeTagType(row.latestAiGrade)"
                  style="cursor: pointer"
                  @click="openArchiveAi(row.archiveId)"
                >
                  评级 {{ row.latestAiGrade }}
                </el-tag>
                <el-button v-else link type="primary" size="small" @click="openArchiveAi(row.archiveId)">去诊断</el-button>
              </template>
            </el-table-column>
            <el-table-column label="归档时间 (BJT)" width="135">
              <template #default="{ row }"><span class="mono">{{ formatBjt(row.createdAtUtcMs) }}</span></template>
            </el-table-column>
            <el-table-column label="操作" width="235" fixed="right">
              <template #default="{ row }">
                <el-button link type="primary" size="small" @click="openArchiveReport(row.archiveId)">复盘</el-button>
                <el-button link type="success" size="small" @click="openArchiveAi(row.archiveId)">AI建议</el-button>
                <el-button v-if="row.status === 'STAGING' || row.archiveMode === 'AUTO'" link type="warning" size="small" @click="promoteArchive(row)">
                  转永久档
                </el-button>
                <el-button link size="small" @click="openEditDialog(row)">编辑</el-button>
                <el-button link size="small" @click="exportArchiveZip(row.archiveId)">ZIP</el-button>
                <el-button link type="danger" size="small" @click="deleteArchive(row)">删</el-button>
              </template>
            </el-table-column>
          </el-table>
        </el-card>
      </el-tab-pane>

      <!-- ==================== TAB 3: DEEP REPORT DETAIL ==================== -->
      <el-tab-pane label="3. 深度复盘报告" name="report">
        <div v-if="!currentDetail" class="empty-hint">
          <el-empty description="请先在「回测存档库」中选择一条存档查看深度复盘报告">
            <el-button type="primary" @click="activeTab = 'archives'">前往存档库</el-button>
          </el-empty>
        </div>

        <div v-else class="detail-stack">
          <div class="detail-banner">
            <div>
              <div class="detail-title">
                {{ currentDetail.summary.name }}
                <el-tag size="small" :type="currentDetail.summary.archiveMode === 'MANUAL' ? 'primary' : 'success'" style="margin-left: 8px">
                  {{ currentDetail.summary.archiveMode === 'MANUAL' ? '手动存档' : '自动存档' }} · {{ currentDetail.summary.source }}
                </el-tag>
              </div>
              <div class="detail-meta mono">
                EA: {{ currentDetail.summary.eaName }} · {{ currentDetail.summary.symbol }} {{ currentDetail.summary.timeframe }}
                · {{ currentDetail.summary.periodRange || '--' }} · {{ currentDetail.summary.modelingMode }}
              </div>
            </div>
            <div class="hdr-actions">
              <el-button size="small" type="success" @click="activeTab = 'ai'">进入 AI 诊断与建议</el-button>
              <el-button size="small" @click="cloneArchiveToRunner">复用参数复跑</el-button>
              <el-button size="small" @click="exportArchiveZip(currentDetail.summary.archiveId)">导出归档 ZIP</el-button>
            </div>
          </div>

          <!-- KPI STRIP -->
          <div class="kpi-grid">
            <div class="kpi-card">
              <div class="kpi-lbl">总净利润</div>
              <div class="kpi-val mono" :class="currentDetail.summary.metrics.netProfit >= 0 ? 'pos' : 'neg'">
                {{ fmtUsd(currentDetail.summary.metrics.netProfit) }}
              </div>
              <div class="kpi-sub mono">毛利 {{ fmtUsd(currentDetail.summary.metrics.grossProfit) }} / 毛损 {{ fmtUsd(currentDetail.summary.metrics.grossLoss) }}</div>
            </div>
            <div class="kpi-card">
              <div class="kpi-lbl">盈利因子 (PF) / 期望</div>
              <div class="kpi-val mono">{{ currentDetail.summary.metrics.profitFactor.toFixed(2) }}</div>
              <div class="kpi-sub mono">单笔期望 {{ fmtUsd(currentDetail.summary.metrics.expectedPayoff) }}</div>
            </div>
            <div class="kpi-card">
              <div class="kpi-lbl">最大净值回撤 / MC 95%</div>
              <div class="kpi-val mono neg">{{ currentDetail.summary.metrics.maxEquityDrawdownPct.toFixed(1) }}%</div>
              <div class="kpi-sub mono">蒙特卡洛 95% 分位: {{ (currentDetail.diagnostics?.monteCarloDd95Pct || 0).toFixed(1) }}%</div>
            </div>
            <div class="kpi-card">
              <div class="kpi-lbl">恢复因子 / 夏普比率</div>
              <div class="kpi-val mono">{{ currentDetail.summary.metrics.recoveryFactor.toFixed(2) }} / {{ currentDetail.summary.metrics.sharpeRatio.toFixed(2) }}</div>
              <div class="kpi-sub mono">LR 相关性: {{ currentDetail.summary.metrics.lrCorrelation.toFixed(2) }}</div>
            </div>
            <div class="kpi-card">
              <div class="kpi-lbl">胜率 / 盈亏比</div>
              <div class="kpi-val mono">{{ currentDetail.summary.metrics.winRatePct.toFixed(1) }}% · {{ currentDetail.summary.metrics.payoffRatio.toFixed(2) }}</div>
              <div class="kpi-sub mono">总交易 {{ currentDetail.summary.metrics.totalTrades }} 笔 · 最大连亏 {{ currentDetail.summary.metrics.maxConsecutiveLosses }}</div>
            </div>
            <div class="kpi-card">
              <div class="kpi-lbl">尾部亏损 / 持仓处置比</div>
              <div class="kpi-val mono">{{ (currentDetail.diagnostics?.top5LossSharePct || 0).toFixed(1) }}%</div>
              <div class="kpi-sub mono">亏/赢持仓时长比: {{ (currentDetail.diagnostics?.holdTimeDispositionRatio || 1).toFixed(2) }}x</div>
            </div>
          </div>

          <!-- CHARTS -->
          <Mt5BacktestReportCharts
            :initial-deposit="currentDetail.summary.metrics.initialDeposit"
            :equity-curve="currentDetail.equityCurve || []"
            :diagnostics="currentDetail.diagnostics || {}"
            :optimization-passes="currentDetail.optimizationPasses || []"
          />

          <!-- ALPHARSIX ATTRIBUTION + LONG/SHORT DIAGNOSTICS -->
          <div class="two-col">
            <el-card shadow="never">
              <template #header>
                <div class="card-hdr">
                  <span class="card-hdr-title">跨引擎联动：平台 5 状态行情归因（只读对齐）</span>
                  <el-tag size="small" :type="currentDetail.alpharsixAttribution?.available ? 'success' : 'info'">
                    {{ currentDetail.alpharsixAttribution?.available
                      ? `已匹配 ${currentDetail.alpharsixAttribution.matchedTrades} 笔 (${currentDetail.alpharsixAttribution.sourceTimeframe})`
                      : '当前时间段无平台历史行情快照' }}
                  </el-tag>
                </div>
              </template>
              <el-table :data="alpharsixAttributionRows" size="small" stripe empty-text="同步或回测该时间段行情数据后可自动展示五态盈亏归因">
                <el-table-column prop="label" label="行情状态" width="115" />
                <el-table-column prop="trades" label="交易数" width="75" align="right" />
                <el-table-column label="胜率" width="80" align="right">
                  <template #default="{ row }"><span class="mono">{{ row.winRatePct }}%</span></template>
                </el-table-column>
                <el-table-column label="PF" width="75" align="right">
                  <template #default="{ row }"><span class="mono">{{ row.profitFactor }}</span></template>
                </el-table-column>
                <el-table-column label="净盈亏" align="right">
                  <template #default="{ row }">
                    <b class="mono" :class="row.netProfit >= 0 ? 'pos' : 'neg'">{{ fmtUsd(row.netProfit) }}</b>
                  </template>
                </el-table-column>
              </el-table>
            </el-card>

            <el-card shadow="never">
              <template #header>
                <span class="card-hdr-title">多空绩效对比与 .set 参数快照</span>
              </template>
              <div class="ls-grid mono">
                <div class="ls-box">
                  <div class="muted">多头 BUY ({{ currentDetail.diagnostics?.longTrades || 0 }} 笔)</div>
                  <div>胜率 <b>{{ currentDetail.diagnostics?.longWinRatePct || 0 }}%</b> · PF <b>{{ currentDetail.diagnostics?.longProfitFactor || 0 }}</b></div>
                  <div :class="(currentDetail.diagnostics?.longNetProfit || 0) >= 0 ? 'pos' : 'neg'">
                    净利 {{ fmtUsd(currentDetail.diagnostics?.longNetProfit) }}
                  </div>
                </div>
                <div class="ls-box">
                  <div class="muted">空头 SELL ({{ currentDetail.diagnostics?.shortTrades || 0 }} 笔)</div>
                  <div>胜率 <b>{{ currentDetail.diagnostics?.shortWinRatePct || 0 }}%</b> · PF <b>{{ currentDetail.diagnostics?.shortProfitFactor || 0 }}</b></div>
                  <div :class="(currentDetail.diagnostics?.shortNetProfit || 0) >= 0 ? 'pos' : 'neg'">
                    净利 {{ fmtUsd(currentDetail.diagnostics?.shortNetProfit) }}
                  </div>
                </div>
              </div>

              <el-table :data="currentDetail.parameters || []" size="small" max-height="190" style="margin-top: 10px" empty-text="未附带 .set 参数">
                <el-table-column prop="name" label="参数名" min-width="150"><template #default="{ row }"><code class="mono">{{ row.name }}</code></template></el-table-column>
                <el-table-column prop="value" label="值" width="110"><template #default="{ row }"><b class="mono">{{ row.value }}</b></template></el-table-column>
                <el-table-column label="优化区间" width="140">
                  <template #default="{ row }">
                    <span class="mono" v-if="row.start || row.stop">{{ row.start }} ~ {{ row.stop }} ({{ row.step }})</span>
                    <span class="muted" v-else>--</span>
                  </template>
                </el-table-column>
              </el-table>
            </el-card>
          </div>

          <!-- PAGINATED TRADES -->
          <el-card shadow="never">
            <template #header>
              <div class="card-hdr">
                <span class="card-hdr-title">逐笔成交明细（共 {{ tradesPage.total }} 笔）</span>
                <div class="hdr-actions">
                  <el-select v-model="tradesFilter.side" size="small" style="width: 100px" @change="loadTradesPage(1)">
                    <el-option label="多空全部" value="ALL" />
                    <el-option label="仅多单" value="BUY" />
                    <el-option label="仅空单" value="SELL" />
                  </el-select>
                  <el-select v-model="tradesFilter.outcome" size="small" style="width: 100px" @change="loadTradesPage(1)">
                    <el-option label="盈亏全部" value="ALL" />
                    <el-option label="仅盈利" value="WIN" />
                    <el-option label="仅亏损" value="LOSS" />
                  </el-select>
                </div>
              </div>
            </template>

            <el-table :data="tradesPage.items" size="small" stripe>
              <el-table-column prop="ticket" label="订单号" width="95" />
              <el-table-column label="方向" width="72">
                <template #default="{ row }">
                  <el-tag size="small" :type="row.side === 'BUY' ? 'success' : 'danger'" effect="plain">{{ row.side }}</el-tag>
                </template>
              </el-table-column>
              <el-table-column prop="volume" label="手数" width="70" align="right" />
              <el-table-column label="开仓时间 (UTC)" width="155"><template #default="{ row }"><span class="mono">{{ formatUtc(row.openTimeUtcMs) }}</span></template></el-table-column>
              <el-table-column label="平仓时间 (UTC)" width="155"><template #default="{ row }"><span class="mono">{{ formatUtc(row.closeTimeUtcMs) }}</span></template></el-table-column>
              <el-table-column label="开/平价" width="155"><template #default="{ row }"><span class="mono">{{ row.openPrice }} → {{ row.closePrice }}</span></template></el-table-column>
              <el-table-column label="净盈亏" width="105" align="right">
                <template #default="{ row }"><b class="mono" :class="row.netProfit >= 0 ? 'pos' : 'neg'">{{ fmtUsd(row.netProfit) }}</b></template>
              </el-table-column>
              <el-table-column label="结余" width="105" align="right"><template #default="{ row }"><span class="mono">{{ fmtUsd(row.balanceAfter) }}</span></template></el-table-column>
              <el-table-column prop="comment" label="备注" min-width="110" />
            </el-table>

            <div class="pager-wrap">
              <el-pagination
                small
                background
                layout="prev, pager, next, total"
                :current-page="tradesPage.page"
                :page-size="tradesPage.pageSize"
                :total="tradesPage.total"
                @current-change="loadTradesPage"
              />
            </div>
          </el-card>
        </div>
      </el-tab-pane>

      <!-- ==================== TAB 4: AI DIAGNOSIS & ACTIONABLE SUGGESTIONS ==================== -->
      <el-tab-pane label="4. AI 诊断与修改建议" name="ai">
        <div v-if="!currentDetail" class="empty-hint">
          <el-empty description="请先选择一条 MT5 回测存档进行 AI 深度诊断">
            <el-button type="primary" @click="activeTab = 'archives'">选择存档</el-button>
          </el-empty>
        </div>

        <div v-else class="detail-stack">
          <el-card shadow="never">
            <div class="ai-control-bar">
              <div class="ai-ctrl-left">
                <b>当前存档：</b>{{ currentDetail.summary.name }}
                <span class="mono muted">({{ currentDetail.summary.symbol }} {{ currentDetail.summary.timeframe }})</span>
              </div>
              <div class="ai-ctrl-right">
                <el-select v-model="aiReq.modelId" size="small" clearable placeholder="遵循 AI 场景路由" style="width: 210px">
                  <el-option label="默认（遵循 AI 中心路由）" value="" />
                  <el-option v-for="m in aiModels" :key="m.id" :label="`${m.name} (${m.modelName})`" :value="m.id" />
                </el-select>
                <el-input
                  v-model="aiReq.customFocus"
                  size="small"
                  clearable
                  placeholder="可选聚焦方向：如 压低最大回撤 / 排查美盘假突破"
                  style="width: 280px"
                />
                <el-button size="small" type="primary" :loading="runningAi" @click="triggerAiReview(false)">
                  立即 AI 诊断
                </el-button>
                <el-button size="small" :loading="runningAi" @click="triggerAiReview(true)">
                  强制重跑
                </el-button>
              </div>
            </div>
          </el-card>

          <el-empty v-if="!activeAiReview" description="该存档尚未生成 AI 诊断建议，点击右上角「立即 AI 诊断」开始分析">
            <el-button type="primary" :loading="runningAi" @click="triggerAiReview(false)">开始 AI 深度诊断</el-button>
          </el-empty>

          <template v-else>
            <!-- SUMMARY & VERDICT CARD -->
            <el-card shadow="never">
              <div class="verdict-hdr">
                <div class="verdict-badges">
                  <el-tag size="large" effect="dark" :type="gradeTagType(activeAiReview.review.overallGrade)">
                    综合评级 {{ activeAiReview.review.overallGrade }}
                  </el-tag>
                  <el-tag size="default" :type="activeAiReview.review.overfittingRisk === 'LOW' ? 'success' : activeAiReview.review.overfittingRisk === 'HIGH' ? 'danger' : 'warning'">
                    过拟合风险: {{ activeAiReview.review.overfittingRisk }}
                  </el-tag>
                  <el-tag size="default" :type="activeAiReview.review.liveReadiness === 'READY' ? 'success' : activeAiReview.review.liveReadiness === 'NOT_RECOMMENDED' ? 'danger' : 'warning'">
                    实盘就绪度: {{ activeAiReview.review.liveReadiness }}
                  </el-tag>
                  <span class="mono muted">
                    模型: {{ activeAiReview.provider }} / {{ activeAiReview.model }} ({{ activeAiReview.modeUsed }} · {{ activeAiReview.latencyMs }}ms{{ activeAiReview.fromCache ? ' · 缓存命中' : '' }})
                  </span>
                </div>

                <el-select
                  v-if="(currentDetail.aiReviews || []).length > 1"
                  v-model="selectedReviewIdx"
                  size="small"
                  style="width: 210px"
                >
                  <el-option
                    v-for="(rv, idx) in currentDetail.aiReviews"
                    :key="rv.reviewId"
                    :value="idx"
                    :label="`#${idx + 1} · 评级 ${rv.review.overallGrade} · ${formatBjt(rv.createdAtUtcMs)}`"
                  />
                </el-select>
              </div>

              <p class="exec-summary">{{ activeAiReview.review.executiveSummaryCn }}</p>

              <div class="two-col">
                <div class="list-box good">
                  <div class="list-title">策略核心优势</div>
                  <ul>
                    <li v-for="(s, i) in activeAiReview.review.strengths" :key="i">{{ s }}</li>
                  </ul>
                </div>
                <div class="list-box warn">
                  <div class="list-title">核心短板与风险源头</div>
                  <ul>
                    <li v-for="(w, i) in activeAiReview.review.weaknesses" :key="i">{{ w }}</li>
                  </ul>
                </div>
              </div>
            </el-card>

            <!-- PARAMETER SUGGESTIONS + ONE-CLICK APPLY -->
            <el-card shadow="never">
              <template #header>
                <div class="card-hdr">
                  <span class="card-hdr-title">可执行参数修改建议（勾选后可一键生成新 .set 并复跑验证）</span>
                  <div class="hdr-actions">
                    <el-button size="small" type="primary" @click="applySelectedAiParams(true)">
                      采纳选中并回填复跑
                    </el-button>
                    <el-button size="small" @click="applySelectedAiParams(false)">
                      下载修改后 .set
                    </el-button>
                  </div>
                </div>
              </template>

              <el-table
                :data="activeAiReview.review.parameterSuggestions || []"
                size="small"
                stripe
                @selection-change="(rows: any[]) => selectedAiParamNames = rows.map(r => r.paramName)"
              >
                <el-table-column type="selection" width="42" />
                <el-table-column label="优先级" width="76" align="center">
                  <template #default="{ row }">
                    <el-tag size="small" effect="dark" :type="row.priority === 'P0' ? 'danger' : row.priority === 'P1' ? 'warning' : 'info'">
                      {{ row.priority }}
                    </el-tag>
                  </template>
                </el-table-column>
                <el-table-column prop="paramName" label="参数名" width="180">
                  <template #default="{ row }"><code class="mono">{{ row.paramName }}</code></template>
                </el-table-column>
                <el-table-column label="当前 → 建议值" width="160">
                  <template #default="{ row }">
                    <span class="mono muted">{{ row.currentValue }}</span> → <b class="mono pos">{{ row.suggestedValue }}</b>
                  </template>
                </el-table-column>
                <el-table-column prop="suggestedOptRange" label="建议优化区间" width="165">
                  <template #default="{ row }"><span class="mono">{{ row.suggestedOptRange }}</span></template>
                </el-table-column>
                <el-table-column prop="expectedImpact" label="预期改善" min-width="190" />
                <el-table-column prop="rationaleCn" label="量化依据" min-width="230" />
              </el-table>
            </el-card>

            <!-- ALPHARSIX SHIELD SYNC + RISK & CODE SUGGESTIONS -->
            <div class="two-col">
              <el-card shadow="never" v-if="activeAiReview.review.alpharsixFilterSuggestion">
                <template #header>
                  <div class="card-hdr">
                    <span class="card-hdr-title">行情护盾联动建议（同步至 /mt5-trading）</span>
                    <el-tag size="small" type="success">AUTO_ALPHARSIX</el-tag>
                  </div>
                </template>
                <div class="shield-box">
                  <div><b>建议观察周期：</b><code class="mono">{{ activeAiReview.review.alpharsixFilterSuggestion.recommendedTimeframe }}</code></div>
                  <div>
                    <b>建议允许行情：</b>
                    <el-tag
                      v-for="r in activeAiReview.review.alpharsixFilterSuggestion.recommendedAllowedAlpharsixs"
                      :key="r"
                      size="small"
                      style="margin-right: 4px"
                    >
                      {{ ALPHARSIX_CN[r] || r }}
                    </el-tag>
                  </div>
                  <div><b>MICRO HALT 自动只平不开：</b>{{ activeAiReview.review.alpharsixFilterSuggestion.enableHaltAutoPause ? '强烈建议开启' : '可选' }}</div>
                  <div><b>建议单策略日亏红线：</b><b class="mono">${{ activeAiReview.review.alpharsixFilterSuggestion.recommendedDailyLossUsd }}</b></div>
                  <p class="muted">{{ activeAiReview.review.alpharsixFilterSuggestion.rationaleCn }}</p>

                  <div class="shield-sync-row">
                    <el-select v-model="shieldSyncStrategyId" size="small" placeholder="选择要同步的实盘策略" style="width: 230px">
                      <el-option
                        v-for="s in mt5LiveStrategies"
                        :key="s.strategyId"
                        :label="`${s.name} (Magic ${s.magicNumber})`"
                        :value="s.strategyId"
                      />
                    </el-select>
                    <el-checkbox v-model="shieldSwitchToAuto">同时切换为 AUTO_ALPHARSIX</el-checkbox>
                    <el-button size="small" type="primary" :loading="syncingShield" @click="syncAlpharsixShieldToLive">
                      一键同步护盾配置
                    </el-button>
                  </div>
                </div>
              </el-card>

              <el-card shadow="never">
                <template #header><span class="card-hdr-title">风控纪律、MQL5 代码改造与下一步实验计划</span></template>
                <div class="advice-block">
                  <div class="sub-t">风控改进建议</div>
                  <ul>
                    <li v-for="(x, i) in activeAiReview.review.riskControlSuggestions" :key="i">{{ x }}</li>
                  </ul>
                  <div class="sub-t">策略逻辑 / MQL5 代码建议</div>
                  <ul>
                    <li v-for="(x, i) in activeAiReview.review.codeLogicSuggestions" :key="i">{{ x }}</li>
                  </ul>
                  <div class="sub-t">下一步验证路线</div>
                  <p class="next-plan">{{ activeAiReview.review.nextExperimentPlanCn }}</p>
                </div>
              </el-card>
            </div>
          </template>
        </div>
      </el-tab-pane>

      <!-- ==================== TAB 5: MULTI-ARCHIVE A/B COMPARE ==================== -->
      <el-tab-pane label="5. 多版本 A/B 对比" name="compare">
        <el-card shadow="never">
          <div class="cmp-bar">
            <el-select
              v-model="selectedCompareIds"
              multiple
              :multiple-limit="4"
              filterable
              size="small"
              placeholder="选择 2~4 份存档进行对比"
              style="width: 560px"
            >
              <el-option
                v-for="a in archives"
                :key="a.archiveId"
                :value="a.archiveId"
                :label="`${a.name} (${a.symbol} ${a.timeframe} · PF ${(a.metrics?.profitFactor || 0).toFixed(2)})`"
              />
            </el-select>
            <el-button size="small" type="primary" :disabled="selectedCompareIds.length < 2" :loading="comparing" @click="runCompare">
              执行 A/B 指标与曲线对比
            </el-button>
            <el-button size="small" type="success" :disabled="selectedCompareIds.length < 2" :loading="comparingAi" @click="runCompareAi">
              AI 对比评审（防过拟合校验）
            </el-button>
          </div>
        </el-card>

        <div v-if="compareData" class="detail-stack" style="margin-top: 12px">
          <el-card shadow="never" v-if="compareAiResult">
            <template #header>
              <div class="card-hdr">
                <span class="card-hdr-title">AI 多版本迭代对比裁决</span>
                <span class="mono muted">{{ compareAiResult.provider }} / {{ compareAiResult.model }}</span>
              </div>
            </template>
            <p class="exec-summary">{{ compareAiResult.comparison.verdictCn }}</p>
            <p class="muted"><b>过拟合核查：</b>{{ compareAiResult.comparison.overfittingCheckCn }}</p>
            <div class="two-col" style="margin-top: 8px">
              <div class="list-box good">
                <div class="list-title">主要改进</div>
                <ul><li v-for="(x, i) in compareAiResult.comparison.keyImprovements" :key="i">{{ x }}</li></ul>
              </div>
              <div class="list-box warn">
                <div class="list-title">退化 / 风险提示</div>
                <ul><li v-for="(x, i) in compareAiResult.comparison.keyRegressions" :key="i">{{ x }}</li></ul>
              </div>
            </div>
            <p class="next-plan" style="margin-top: 8px"><b>下一步建议：</b>{{ compareAiResult.comparison.nextStepRecommendationCn }}</p>
          </el-card>

          <el-card shadow="never">
            <template #header><span class="card-hdr-title">归一化资金净值曲线叠加（基准 = 100）</span></template>
            <Mt5BacktestCompareChart :curves="compareData.curves || []" />
          </el-card>

          <el-card shadow="never">
            <template #header><span class="card-hdr-title">核心绩效指标横向对比</span></template>
            <el-table :data="compareData.archives || []" size="small" stripe>
              <el-table-column prop="name" label="存档名称" min-width="200" />
              <el-table-column label="净利润" width="110" align="right"><template #default="{ row }"><b class="mono" :class="row.metrics.netProfit >= 0 ? 'pos' : 'neg'">{{ fmtUsd(row.metrics.netProfit) }}</b></template></el-table-column>
              <el-table-column label="PF" width="75" align="right"><template #default="{ row }"><span class="mono">{{ row.metrics.profitFactor.toFixed(2) }}</span></template></el-table-column>
              <el-table-column label="最大回撤%" width="95" align="right"><template #default="{ row }"><span class="mono">{{ row.metrics.maxEquityDrawdownPct.toFixed(1) }}%</span></template></el-table-column>
              <el-table-column label="MC 95% DD" width="95" align="right"><template #default="{ row }"><span class="mono">{{ (row.monteCarloDd95Pct || 0).toFixed(1) }}%</span></template></el-table-column>
              <el-table-column label="恢复因子" width="85" align="right"><template #default="{ row }"><span class="mono">{{ row.metrics.recoveryFactor.toFixed(2) }}</span></template></el-table-column>
              <el-table-column label="夏普" width="75" align="right"><template #default="{ row }"><span class="mono">{{ row.metrics.sharpeRatio.toFixed(2) }}</span></template></el-table-column>
              <el-table-column label="交易数 / 胜率" width="115" align="right"><template #default="{ row }"><span class="mono">{{ row.metrics.totalTrades }} / {{ row.metrics.winRatePct.toFixed(0) }}%</span></template></el-table-column>
            </el-table>
          </el-card>

          <el-card shadow="never">
            <template #header><span class="card-hdr-title">.set 参数差异高亮表 (Config Diff)</span></template>
            <el-table :data="compareData.paramDiffs || []" size="small" stripe max-height="260">
              <el-table-column label="参数名" min-width="170">
                <template #default="{ row }">
                  <code class="mono">{{ row.paramName }}</code>
                  <el-tag v-if="row.changed" size="small" type="warning" style="margin-left: 6px">有变更</el-tag>
                </template>
              </el-table-column>
              <el-table-column
                v-for="a in compareData.archives || []"
                :key="a.archiveId"
                :label="a.name"
                min-width="140"
              >
                <template #default="{ row }">
                  <span class="mono" :class="{ 'diff-val': row.changed }">{{ row.values?.[a.archiveId] ?? '--' }}</span>
                </template>
              </el-table-column>
            </el-table>
          </el-card>
        </div>
      </el-tab-pane>
    </el-tabs>

    <!-- ==================== DIALOG: MANUAL UPLOAD ARCHIVE ==================== -->
    <el-dialog v-model="importDialogVisible" title="手动上传 MT5 回测报告建档" width="640px">
      <el-form :model="importForm" label-position="top" size="small">
        <div class="form-grid-2">
          <el-form-item label="存档名称（留空自动提取）">
            <el-input v-model="importForm.name" placeholder="例如：XAU 趋势策略 v2.1 全年实盘报价回测" />
          </el-form-item>
          <el-form-item label="版本标签 (可选)">
            <el-input v-model="importForm.versionTag" placeholder="如 v2.1-sl320" />
          </el-form-item>
        </div>

        <div class="form-grid-3">
          <el-form-item label="EA 名称（可自动解析）">
            <el-input v-model="importForm.eaName" placeholder="如 GoldBreakoutEA" />
          </el-form-item>
          <el-form-item label="品种（可自动解析）">
            <el-input v-model="importForm.symbol" placeholder="XAUUSD" />
          </el-form-item>
          <el-form-item label="周期（可自动解析）">
            <el-input v-model="importForm.timeframe" placeholder="H1" />
          </el-form-item>
        </div>

        <el-form-item label="1. 选择 MT5 回测报告文件（支持 MT5 HTML 中英文 / XML 优化报告 / MQL5 JSON）*">
          <input type="file" accept=".htm,.html,.xml,.json" @change="onImportReportFile" />
          <div v-if="importForm.reportFilename" class="mono muted" style="margin-top: 4px">
            已读取: {{ importForm.reportFilename }}
          </div>
        </el-form-item>

        <el-form-item label="2. 附带 .set 参数文件（可选，方便 AI 给出精准参数修改建议）">
          <input type="file" accept=".set,.txt" @change="onImportSetFile" />
          <div v-if="importForm.setFilename" class="mono muted" style="margin-top: 4px">已读取: {{ importForm.setFilename }}</div>
        </el-form-item>

        <el-form-item label="3. 附带 EA 核心 MQL5 逻辑片段（可选，帮助 AI 给出代码级优化建议）">
          <el-input v-model="importForm.eaSourceSnippet" type="textarea" :rows="4" placeholder="可粘贴 OnTick() 入场/止损/移盈核心代码片段..." class="mono" />
        </el-form-item>

        <div class="form-grid-2">
          <el-form-item label="备注说明">
            <el-input v-model="importForm.notes" placeholder="记录本次测试目的、数据源质量等" />
          </el-form-item>
          <el-form-item label="星标保护">
            <el-checkbox v-model="importForm.starred">建档后立即星标锁定（防误删）</el-checkbox>
          </el-form-item>
        </div>
      </el-form>

      <template #footer>
        <el-button @click="importDialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="importing" @click="submitManualImport">解析并手动存档</el-button>
      </template>
    </el-dialog>

    <!-- ==================== DIALOG: EDIT ARCHIVE METADATA ==================== -->
    <el-dialog v-model="editDialogVisible" title="编辑存档信息与 MQL5 代码片段" width="580px">
      <el-form :model="editForm" label-position="top" size="small">
        <el-form-item label="存档名称"><el-input v-model="editForm.name" /></el-form-item>
        <div class="form-grid-2">
          <el-form-item label="版本标签"><el-input v-model="editForm.versionTag" /></el-form-item>
          <el-form-item label="标签（逗号分隔）"><el-input v-model="editForm.tagsStr" /></el-form-item>
        </div>
        <el-form-item label="备注"><el-input v-model="editForm.notes" type="textarea" :rows="2" /></el-form-item>
        <el-form-item label="附带 MQL5 代码片段（供 AI 诊断读取）">
          <el-input v-model="editForm.eaSourceSnippet" type="textarea" :rows="5" class="mono" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="editDialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="savingEdit" @click="saveEditArchive">保存</el-button>
      </template>
    </el-dialog>

    <!-- ==================== DRAWER: AUTO ARCHIVE POLICY ==================== -->
    <el-drawer v-model="autoCfgVisible" title="MT5 回测、Agent 与曲线时区配置 (config/mt5-backtest.yaml)" size="min(520px, 94vw)">
      <el-form v-if="cfgForm" :model="cfgForm" label-position="top" size="small">
        <el-tabs v-model="cfgDrawerTab">
          <el-tab-pane label="1. 自动存档" name="archive">
            <el-form-item label="开启自动存档总开关">
              <el-switch v-model="cfgForm.autoArchiveEnabled" />
            </el-form-item>
            <el-form-item label="平台发起的 MT5 回测完成后自动存档">
              <el-switch v-model="cfgForm.autoArchiveFromAgentRuns" :disabled="!cfgForm.autoArchiveEnabled" />
            </el-form-item>
            <el-form-item label="Windows Agent 目录监听（MT5 GUI 手动测试自动归档）">
              <el-switch v-model="cfgForm.autoArchiveFromWatcher" :disabled="!cfgForm.autoArchiveEnabled" />
            </el-form-item>
            <el-form-item label="自动归档完成后后台自动触发 AI 初诊">
              <el-switch v-model="cfgForm.autoTriggerAiReview" :disabled="!cfgForm.autoArchiveEnabled" />
            </el-form-item>
            <el-form-item label="自动转正最小交易笔数（低于此值进入草稿区 STAGING）">
              <el-input-number v-model="cfgForm.autoArchiveMinTrades" :min="0" :max="1000" style="width: 100%" />
            </el-form-item>
            <el-form-item label="自动转正最小盈利因子 PF（0 表示不限）">
              <el-input-number v-model="cfgForm.autoArchiveMinProfitFactor" :min="0" :max="10" :step="0.1" :precision="2" style="width: 100%" />
            </el-form-item>
            <el-form-item label="非星标自动存档最大保留份数（星标与手动档永不清理）">
              <el-input-number v-model="cfgForm.maxAutoArchivesRetained" :min="10" :max="2000" style="width: 100%" />
            </el-form-item>
            <el-form-item label="非星标自动存档保留天数（0=永久保留）">
              <el-input-number v-model="cfgForm.autoArchiveRetentionDays" :min="0" :max="3650" style="width: 100%" />
            </el-form-item>
          </el-tab-pane>

          <el-tab-pane label="2. Agent 与曲线时区" name="agent">
            <el-form-item label="本机 Tester Agent 鉴权 Token (agentToken，留空则不校验或回退环境变量)">
              <el-input v-model="cfgForm.agentToken" type="password" show-password clearable placeholder="与 start-agent.ps1 的 -Token 一致" />
            </el-form-item>
            <el-form-item label="Agent 心跳超时判定 (秒)">
              <el-input-number v-model="cfgForm.agentHeartbeatTimeoutSec" :min="5" :max="300" style="width: 100%" />
            </el-form-item>
            <el-form-item label="实时净值曲线采样间隔 (秒)">
              <el-input-number v-model="cfgForm.curveSampleIntervalSec" :min="1" :max="3600" style="width: 100%" />
            </el-form-item>
            <el-form-item label="实时曲线券商时区模式 (curveTimeZoneMode)">
              <el-select v-model="cfgForm.curveTimeZoneMode" style="width: 100%">
                <el-option v-for="m in ['US_DST_EET', 'EU_DST_EET', 'UTC', 'FIXED_OFFSET', 'CUSTOM_ZONE_ID']" :key="m" :label="m" :value="m" />
              </el-select>
            </el-form-item>
            <el-form-item v-if="cfgForm.curveTimeZoneMode === 'FIXED_OFFSET'" label="固定 UTC 偏移小时 (curveFixedOffsetHours)">
              <el-input-number v-model="cfgForm.curveFixedOffsetHours" :min="-12" :max="14" style="width: 100%" />
            </el-form-item>
            <el-form-item v-if="cfgForm.curveTimeZoneMode === 'CUSTOM_ZONE_ID'" label="自定义 IANA 时区 ID (curveZoneId)">
              <el-input v-model="cfgForm.curveZoneId" placeholder="Europe/Helsinki" />
            </el-form-item>
          </el-tab-pane>

          <el-tab-pane label="3. 回测默认模板" name="defaults">
            <template v-if="cfgForm.defaults">
              <el-form-item label="默认回测品种 (symbol)">
                <el-input v-model="cfgForm.defaults.symbol" placeholder="XAUUSD" />
              </el-form-item>
              <el-form-item label="默认周期 (timeframe)">
                <el-select v-model="cfgForm.defaults.timeframe" style="width: 100%">
                  <el-option v-for="tf in ['M1', 'M5', 'M15', 'M30', 'H1', 'H4', 'D1']" :key="tf" :label="tf" :value="tf" />
                </el-select>
              </el-form-item>
              <el-form-item label="Tick 建模模式 (model)">
                <el-select v-model="cfgForm.defaults.model" style="width: 100%">
                  <el-option :value="4" label="4 — 基于真实报价的每次报价 (推荐)" />
                  <el-option :value="0" label="0 — 每次报价" />
                  <el-option :value="1" label="1 — 仅 1 分钟 OHLC" />
                  <el-option :value="2" label="2 — 仅开盘价" />
                </el-select>
              </el-form-item>
              <el-form-item label="默认初始入金 (deposit)">
                <el-input-number v-model="cfgForm.defaults.deposit" :min="100" :step="1000" style="width: 100%" />
              </el-form-item>
              <el-form-item label="账户币种 (currency)">
                <el-input v-model="cfgForm.defaults.currency" placeholder="USD" />
              </el-form-item>
              <el-form-item label="默认杠杆 (leverage)">
                <el-input v-model="cfgForm.defaults.leverage" placeholder="1:100" />
              </el-form-item>
              <el-form-item label="点差设置 (spread，0=使用当前/历史真实点差)">
                <el-input-number v-model="cfgForm.defaults.spread" :min="0" :max="500" style="width: 100%" />
              </el-form-item>
              <el-form-item label="可视化模式 (visual)">
                <el-switch v-model="cfgForm.defaults.visual" />
              </el-form-item>
            </template>
          </el-tab-pane>
        </el-tabs>
        <el-button type="primary" :loading="savingCfg" @click="saveAutoCfg" style="width: 100%; margin-top: 8px">保存 MT5 回测配置</el-button>
      </el-form>
    </el-drawer>
    <el-drawer v-model="jobDrawerVisible" :title="jobDrawerTitle" size="min(760px, 96vw)" destroy-on-close>
      <template v-if="selectedJob">
        <Mt5BacktestLiveCurve v-if="jobDrawerMode === 'curve' && jobDrawerVisible"
          :key="selectedJob.jobId" :job-id="selectedJob.jobId" />
        <template v-else-if="jobDrawerMode === 'files'">
          <el-alert v-if="jobFileError" :title="jobFileError" type="error" :closable="false" />
          <el-table v-else v-loading="jobFilesLoading" :data="jobFiles" size="small" empty-text="没有可下载的原始文件">
            <el-table-column prop="filename" label="原始文件名" min-width="170" />
            <el-table-column label="类型" width="96">
              <template #default="{ row }">{{ originalKindLabels[row.kind] || row.kind }}</template>
            </el-table-column>
            <el-table-column label="大小" width="90">
              <template #default="{ row }">{{ (row.size / 1024).toFixed(1) }} KB</template>
            </el-table-column>
            <el-table-column label="操作" width="76">
              <template #default="{ row }">
                <el-button link type="primary" @click="downloadJobOriginal(row)">下载</el-button>
              </template>
            </el-table-column>
          </el-table>
          <el-button v-if="selectedJob.archiveId" size="small" class="job-archive-download"
            @click="exportArchiveZip(selectedJob.archiveId, selectedJob.jobId)">
            {{ jobFiles.length ? '导出归档 ZIP' : '下载历史归档副本 ZIP' }}
          </el-button>
        </template>
      </template>
    </el-drawer>

    <!-- ==================== DRAWER: WINDOWS AGENT & MQL5 GUIDE ==================== -->
    <el-drawer v-model="agentGuideVisible" title="Windows 本机 MT5 Agent & 自动存档接入指南" size="540px">
      <div class="guide-body">
        <h4>1. 启动本机 Python 3 Agent（零第三方依赖）</h4>
        <p class="muted">在 Windows PowerShell 中运行以下命令，即可自动发现本机 MT5、执行网页端下发的回测/优化任务，并实时监听报告目录自动存档：</p>
        <pre class="code-box mono">.\scripts\mt5-tester-agent\start-agent.ps1 -Server "http://127.0.0.1:8088"</pre>

        <h4>2. MT5 GUI 手动回测也能自动存档（两种零摩擦方式）</h4>
        <ul class="guide-ul">
          <li><b>方式 A（目录监听）</b>：在 MT5 策略测试器跑完回测后，右键报告 → 保存为报告，存入 <code>~/Documents/MT5-Backtest-AutoArchive/</code>，Agent 2 秒内自动捕获并去重存档。</li>
          <li><b>方式 B（MQL5 2 行钩子，连保存报告都省去）</b>：复制 <code>scripts/mql5/AlpharsixBacktestExporter.mqh</code> 到 <code>MQL5/Include/</code>，在你的 EA 中添加：</li>
        </ul>
        <pre class="code-box mono">#include &lt;AlpharsixBacktestExporter.mqh&gt;

void OnTesterDeinit()
{
   AlpharsixExportBacktestResult("MyStrategyEA");
}</pre>

        <h4>3. 当前已连接 Agent 详情</h4>
        <el-empty v-if="!(overview?.agents?.length)" description="暂未检测到在线的 Windows Agent" :image-size="60" />
        <div v-for="ag in overview?.agents || []" :key="ag.agentId" class="agent-card mono">
          <div><b>{{ ag.agentId }}</b> ({{ ag.hostName }}) · <el-tag size="small" :type="ag.online ? 'success' : 'info'">{{ ag.online ? 'ONLINE' : 'OFFLINE' }}</el-tag></div>
          <div class="muted">MT5: {{ ag.mt5TerminalPath || '--' }}</div>
          <div class="muted">发现 .ex5: {{ ag.expertCount }} 个 · .set: {{ ag.presetCount }} 个</div>
          <div class="muted">监听目录: {{ (ag.watchDirs || []).join(' ; ') }}</div>
        </div>
      </div>
    </el-drawer>
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, computed, watch, onMounted } from 'vue';
import { ElMessage, ElMessageBox } from 'element-plus';
import { apiRequest, downloadApiFile, downloadTextFile, formatBjt, formatUtc, ALPHARSIX_CN } from '@/api/client';
import { useAlpharsixStore } from '@/stores/alpharsixStore';
import Mt5BacktestReportCharts from '@/components/mt5-backtest/Mt5BacktestReportCharts.vue';
import Mt5BacktestCompareChart from '@/components/mt5-backtest/Mt5BacktestCompareChart.vue';
import Mt5BacktestLiveCurve from '@/components/mt5-backtest/Mt5BacktestLiveCurve.vue';

const store = useAlpharsixStore();

const activeTab = ref('runner');
const loadingAll = ref(false);
const overview = ref<any>(null);
const jobs = ref<any[]>([]);
const terminalJobStatuses = ['COMPLETED', 'FAILED', 'CANCELLED'];
const jobStatusLabels: Record<string, string> = {
  QUEUED: '排队中', DISPATCHED: '已分配', RUNNING: '运行中', PARSING: '正在归档',
  COMPLETED: '已完成', FAILED: '失败', CANCELLED: '已取消',
};
const originalKindLabels: Record<string, string> = {
  REPORT: '回测报告', FORWARD: '前向报告', SET: '运行参数', CHART: '报告图表',
};
interface JobOriginal {
  id: string;
  filename: string;
  kind: string;
  size: number;
}
const jobDrawerVisible = ref(false);
const jobDrawerMode = ref<'curve' | 'files'>('curve');
const selectedJobId = ref('');
const selectedJob = computed(() => jobs.value.find(job => job.jobId === selectedJobId.value));
const jobDrawerTitle = computed(() => `${jobDrawerMode.value === 'curve' ? '回测净值曲线' : '回测原始文件'} · ${selectedJob.value?.name || ''}`);
const jobFiles = ref<JobOriginal[]>([]);
const jobFilesLoading = ref(false);
const jobFileError = ref('');
const archives = ref<any[]>([]);
const aiModels = ref<any[]>([]);

const currentDetail = ref<any>(null);
const selectedReviewIdx = ref(0);
const tradesPage = ref<any>({ total: 0, page: 1, pageSize: 30, items: [] });
const tradesFilter = reactive({ side: 'ALL', outcome: 'ALL' });

const archiveFilter = reactive({
  q: '',
  symbol: 'ALL',
  archiveMode: 'ALL',
  status: 'ALL',
  starredOnly: false,
});

const todayIso = new Date().toISOString().slice(0, 10);
const sixMonthsAgoIso = new Date(Date.now() - 180 * 86400_000).toISOString().slice(0, 10);

const jobForm = reactive<any>({
  name: '',
  eaPath: 'MyTrendBreakoutEA.ex5',
  strategyId: '',
  symbols: ['XAUUSD'],
  timeframes: ['H1'],
  fromDate: sixMonthsAgoIso,
  toDate: todayIso,
  model: 4,
  executionMode: 0,
  spread: 0,
  deposit: 10000,
  currency: 'USD',
  leverage: '1:100',
  forwardMode: 0,
  forwardDate: '',
  optimization: 0,
  optimizationCriterion: 6,
  visual: false,
  mockRun: true,
  liveCurve: false,
  archiveMode: 'AUTO',
  parentArchiveId: '',
  notes: '',
  parameters: [
    { name: 'InpLots', value: '0.10', start: '0.05', step: '0.05', stop: '0.30', optimize: false },
    { name: 'InpStopLossPts', value: '320', start: '200', step: '40', stop: '480', optimize: true },
    { name: 'InpTakeProfitPts', value: '520', start: '320', step: '50', stop: '800', optimize: true },
    { name: 'InpMaxSpreadPts', value: '40', start: '20', step: '5', stop: '60', optimize: false },
  ],
});
const canStreamCurve = computed(() => !jobForm.mockRun && jobForm.optimization === 0
  && jobForm.forwardMode === 0 && jobForm.model !== 3);

const submittingJob = ref(false);
const runningAi = ref(false);
const aiReq = reactive({ modelId: '', customFocus: '' });
const selectedAiParamNames = ref<string[]>([]);
const shieldSyncStrategyId = ref('');
const shieldSwitchToAuto = ref(true);
const syncingShield = ref(false);

const selectedCompareIds = ref<string[]>([]);
const comparing = ref(false);
const comparingAi = ref(false);
const compareData = ref<any>(null);
const compareAiResult = ref<any>(null);

const importDialogVisible = ref(false);
const importing = ref(false);
const importForm = reactive<any>({
  name: '',
  versionTag: '',
  eaName: '',
  symbol: '',
  timeframe: '',
  reportFilename: '',
  reportBase64: '',
  setFilename: '',
  setBase64: '',
  eaSourceSnippet: '',
  notes: '',
  starred: true,
});

const editDialogVisible = ref(false);
const savingEdit = ref(false);
const editForm = reactive<any>({
  archiveId: '',
  name: '',
  versionTag: '',
  tagsStr: '',
  notes: '',
  eaSourceSnippet: '',
});

const autoCfgVisible = ref(false);
const cfgDrawerTab = ref<'archive' | 'agent' | 'defaults'>('archive');
const cfgForm = ref<any>(null);
const savingCfg = ref(false);
const agentGuideVisible = ref(false);

const discoveredExperts = computed<string[]>(() => overview.value?.discoveredExperts || []);
const mt5LiveStrategies = computed<any[]>(() => store.mt5Overview?.strategies || []);
const symbolChoices = computed<string[]>(() =>
  store.instruments.length > 0
    ? store.instruments.map((i: any) => i.symbol)
    : ['XAUUSD', 'XAGUSD', 'EURUSD', 'GBPUSD', 'USDJPY', 'GBPJPY', 'AUDUSD']
);

const activeAiReview = computed(() => {
  const list = currentDetail.value?.aiReviews || [];
  return list[selectedReviewIdx.value] || list[0] || null;
});

const alpharsixAttributionRows = computed(() => {
  const byReg = currentDetail.value?.alpharsixAttribution?.byAlpharsix || {};
  return Object.values(byReg);
});

function fmtUsd(v: any): string {
  const n = Number(v || 0);
  return `${n >= 0 ? '+' : '-'}$${Math.abs(n).toFixed(2)}`;
}

function gradeTagType(g: string): any {
  if (g === 'A' || g === 'B') return 'success';
  if (g === 'C') return 'warning';
  return 'danger';
}

function applyDatePreset(months: number) {
  const now = new Date();
  const from = new Date(now.getTime() - months * 30 * 86400_000);
  jobForm.fromDate = from.toISOString().slice(0, 10);
  jobForm.toDate = now.toISOString().slice(0, 10);
}

function addRunnerParamRow() {
  jobForm.parameters.push({ name: 'InpNewParam', value: '0', start: '', step: '', stop: '', optimize: false });
}

function readFileAsBase64(file: File): Promise<string> {
  return new Promise((resolve, reject) => {
    const reader = new FileReader();
    reader.onload = () => resolve(String(reader.result || ''));
    reader.onerror = () => reject(new Error('读取文件失败'));
    reader.readAsDataURL(file);
  });
}

async function onUploadSetFileForRunner(ev: Event) {
  const input = ev.target as HTMLInputElement;
  const file = input.files?.[0];
  if (!file) return;
  try {
    const b64 = await readFileAsBase64(file);
    const res = await apiRequest('/mt5/backtest/set/parse', 'POST', { base64: b64 });
    jobForm.parameters = res.parameters || [];
    ElMessage.success(`已解析 ${res.count} 个 .set 参数`);
  } catch (e: any) {
    ElMessage.error(`解析 .set 失败: ${e.message}`);
  } finally {
    input.value = '';
  }
}

function downloadRunnerSet() {
  const lines = ['; Exported from Market Alpharsix MT5 Backtest Workbench'];
  for (const p of jobForm.parameters || []) {
    if (!p.name) continue;
    if (p.start || p.stop || p.optimize) {
      lines.push(`${p.name}=${p.value}||${p.start || ''}||${p.step || ''}||${p.stop || ''}||${p.optimize ? 'Y' : 'N'}`);
    } else {
      lines.push(`${p.name}=${p.value}`);
    }
  }
  downloadTextFile(`${jobForm.eaPath.replace(/[^a-zA-Z0-9_-]/g, '_') || 'strategy'}.set`, lines.join('\n') + '\n');
}

async function submitBacktestJob() {
  if (!jobForm.symbols.length || !jobForm.timeframes.length) {
    ElMessage.warning('请至少选择一个品种和一个周期');
    return;
  }
  submittingJob.value = true;
  try {
    const res = await apiRequest('/mt5/backtest/jobs', 'POST', {
      ...jobForm, liveCurve: canStreamCurve.value && jobForm.liveCurve,
    });
    ElMessage.success(`已提交 ${res.count} 个 MT5 回测任务`);
    await Promise.all([loadOverview(), loadJobs(), loadArchives()]);
  } catch (e: any) {
    ElMessage.error(`提交失败: ${e.message}`);
  } finally {
    submittingJob.value = false;
  }
}

async function cancelJob(jobId: string) {
  try {
    const result = await apiRequest(`/mt5/backtest/jobs/${encodeURIComponent(jobId)}/cancel`, 'POST', {});
    if ((result.job ?? result).status === 'CANCELLED') ElMessage.success('已取消回测任务');
    else ElMessage.info('任务已进入归档或结束');
    await loadJobs();
  } catch (e: any) {
    ElMessage.error(e.message);
  }
}

async function loadOverview() {
  overview.value = await apiRequest('/mt5/backtest/overview');
  if (overview.value?.agentOnline && jobForm.mockRun) {
    jobForm.mockRun = false;
  }
}

async function loadJobs() {
  const res = await apiRequest('/mt5/backtest/jobs');
  jobs.value = res.jobs || [];
}

function openJobDrawer(job: any, mode: 'curve' | 'files') {
  selectedJobId.value = job.jobId;
  jobDrawerMode.value = mode;
  jobDrawerVisible.value = true;
}

watch(
  () => [jobDrawerVisible.value, jobDrawerMode.value, selectedJobId.value, selectedJob.value?.status],
  async ([visible, mode, id], _, onCleanup) => {
    if (!visible || mode !== 'files' || !id) return;
    let active = true;
    onCleanup(() => { active = false; });
    jobFilesLoading.value = true;
    jobFileError.value = '';
    jobFiles.value = [];
    try {
      const result = await apiRequest(`/mt5/backtest/jobs/${encodeURIComponent(String(id))}/files`);
      if (active) jobFiles.value = result.files;
    } catch {
      if (active) jobFileError.value = '读取原始文件失败，请重新打开文件列表。';
    } finally {
      if (active) jobFilesLoading.value = false;
    }
  },
);

async function downloadJobOriginal(file: JobOriginal) {
  try {
    await downloadApiFile(`/mt5/backtest/jobs/${encodeURIComponent(selectedJobId.value)}/files/${encodeURIComponent(file.id)}`, file.filename);
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : '下载原件失败');
  }
}

async function loadArchives() {
  const qs = new URLSearchParams({
    q: archiveFilter.q || '',
    symbol: archiveFilter.symbol,
    archiveMode: archiveFilter.archiveMode,
    status: archiveFilter.status,
    starredOnly: String(archiveFilter.starredOnly),
  });
  const res = await apiRequest(`/mt5/backtest/archives?${qs.toString()}`);
  archives.value = res.archives || [];
}

async function loadAiModels() {
  try {
    const res = await apiRequest('/config/ai');
    aiModels.value = (res?.config?.models || []).filter((m: any) => m.enabled);
  } catch {}
}

async function refreshAll() {
  loadingAll.value = true;
  try {
    await Promise.all([loadOverview(), loadJobs(), loadArchives(), loadAiModels()]);
    if (currentDetail.value?.summary?.archiveId) {
      await fetchArchiveDetail(currentDetail.value.summary.archiveId);
    }
  } catch (e: any) {
    ElMessage.error(`加载失败: ${e.message}`);
  } finally {
    loadingAll.value = false;
  }
}

async function fetchArchiveDetail(archiveId: string) {
  const detail = await apiRequest(`/mt5/backtest/archives/${encodeURIComponent(archiveId)}`);
  currentDetail.value = detail;
  selectedReviewIdx.value = 0;
  shieldSyncStrategyId.value = detail?.summary?.strategyId || mt5LiveStrategies.value?.[0]?.strategyId || '';
  await loadTradesPage(1);
}

async function openArchiveReport(archiveId: string) {
  await fetchArchiveDetail(archiveId);
  activeTab.value = 'report';
}

async function openArchiveAi(archiveId: string) {
  await fetchArchiveDetail(archiveId);
  activeTab.value = 'ai';
}

async function loadTradesPage(page: number) {
  const id = currentDetail.value?.summary?.archiveId;
  if (!id) return;
  const qs = new URLSearchParams({
    page: String(page),
    pageSize: '30',
    side: tradesFilter.side,
    outcome: tradesFilter.outcome,
  });
  tradesPage.value = await apiRequest(`/mt5/backtest/archives/${encodeURIComponent(id)}/trades?${qs.toString()}`);
}

async function toggleStar(row: any) {
  try {
    await apiRequest(`/mt5/backtest/archives/${encodeURIComponent(row.archiveId)}`, 'PUT', { starred: !row.starred });
    await Promise.all([loadArchives(), loadOverview()]);
  } catch (e: any) {
    ElMessage.error(e.message);
  }
}

async function promoteArchive(row: any) {
  try {
    await apiRequest(`/mt5/backtest/archives/${encodeURIComponent(row.archiveId)}/promote`, 'POST', { starred: true });
    ElMessage.success('已转为永久手动存档并星标锁定');
    await Promise.all([loadArchives(), loadOverview()]);
  } catch (e: any) {
    ElMessage.error(e.message);
  }
}

async function deleteArchive(row: any) {
  try {
    await ElMessageBox.confirm(
      row.starred
        ? `存档「${row.name}」已开启星标保护，确定强制永久删除吗？`
        : `确定删除回测存档「${row.name}」吗？`,
      '删除确认',
      { type: 'warning' }
    );
    await apiRequest(`/mt5/backtest/archives/${encodeURIComponent(row.archiveId)}?force=${row.starred ? 'true' : 'false'}`, 'DELETE');
    ElMessage.success('已删除存档');
    if (currentDetail.value?.summary?.archiveId === row.archiveId) {
      currentDetail.value = null;
    }
    await Promise.all([loadArchives(), loadOverview()]);
  } catch (e: any) {
    if (e !== 'cancel') ElMessage.error(e?.message || '删除失败');
  }
}

async function exportArchiveZip(archiveId: string, jobId?: string) {
  try {
    const query = jobId ? `?jobId=${encodeURIComponent(jobId)}` : '';
    await downloadApiFile(`/mt5/backtest/archives/${encodeURIComponent(archiveId)}/export${query}`, `mt5_archive_${archiveId}.zip`);
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : '导出归档失败');
  }
}

function openImportDialog() {
  Object.assign(importForm, {
    name: '', versionTag: '', eaName: '', symbol: '', timeframe: '',
    reportFilename: '', reportBase64: '', setFilename: '', setBase64: '',
    eaSourceSnippet: '', notes: '', starred: true,
  });
  importDialogVisible.value = true;
}

async function onImportReportFile(ev: Event) {
  const file = (ev.target as HTMLInputElement).files?.[0];
  if (!file) return;
  importForm.reportFilename = file.name;
  importForm.reportBase64 = await readFileAsBase64(file);
}

async function onImportSetFile(ev: Event) {
  const file = (ev.target as HTMLInputElement).files?.[0];
  if (!file) return;
  importForm.setFilename = file.name;
  importForm.setBase64 = await readFileAsBase64(file);
}

async function submitManualImport() {
  if (!importForm.reportBase64) {
    ElMessage.warning('请先选择 MT5 回测报告文件');
    return;
  }
  importing.value = true;
  try {
    const res = await apiRequest('/mt5/backtest/archives/import', 'POST', { ...importForm });
    ElMessage.success(`手动存档成功: ${res.archiveId}`);
    importDialogVisible.value = false;
    await Promise.all([loadOverview(), loadArchives()]);
    await openArchiveReport(res.archiveId);
  } catch (e: any) {
    ElMessage.error(`导入失败: ${e.message}`);
  } finally {
    importing.value = false;
  }
}

async function openEditDialog(row: any) {
  const detail = await apiRequest(`/mt5/backtest/archives/${encodeURIComponent(row.archiveId)}`);
  Object.assign(editForm, {
    archiveId: row.archiveId,
    name: row.name,
    versionTag: row.versionTag || '',
    tagsStr: (row.tags || []).join(', '),
    notes: row.notes || '',
    eaSourceSnippet: detail.eaSourceSnippet || '',
  });
  editDialogVisible.value = true;
}

async function saveEditArchive() {
  savingEdit.value = true;
  try {
    await apiRequest(`/mt5/backtest/archives/${encodeURIComponent(editForm.archiveId)}`, 'PUT', {
      name: editForm.name,
      versionTag: editForm.versionTag,
      tags: editForm.tagsStr.split(',').map((s: string) => s.trim()).filter(Boolean),
      notes: editForm.notes,
      eaSourceSnippet: editForm.eaSourceSnippet,
    });
    ElMessage.success('存档信息已更新');
    editDialogVisible.value = false;
    await loadArchives();
    if (currentDetail.value?.summary?.archiveId === editForm.archiveId) {
      await fetchArchiveDetail(editForm.archiveId);
    }
  } catch (e: any) {
    ElMessage.error(e.message);
  } finally {
    savingEdit.value = false;
  }
}

function openAutoCfgDrawer() {
  const raw = JSON.parse(JSON.stringify(overview.value?.config || {}));
  raw.defaults = {
    symbol: 'XAUUSD',
    timeframe: 'H1',
    model: 4,
    deposit: 10000,
    currency: 'USD',
    leverage: '1:100',
    executionMode: 0,
    spread: 0,
    forwardMode: 0,
    optimization: 0,
    optimizationCriterion: 6,
    visual: false,
    ...(raw.defaults || {}),
  };
  cfgForm.value = raw;
  cfgDrawerTab.value = 'archive';
  autoCfgVisible.value = true;
}

async function saveAutoCfg() {
  savingCfg.value = true;
  try {
    await apiRequest('/mt5/backtest/config', 'PUT', cfgForm.value);
    ElMessage.success('MT5 回测配置已保存（已归档配置版本快照）');
    autoCfgVisible.value = false;
    await loadOverview();
  } catch (e: any) {
    ElMessage.error(e.message);
  } finally {
    savingCfg.value = false;
  }
}

async function triggerAiReview(forceRefresh: boolean) {
  const id = currentDetail.value?.summary?.archiveId;
  if (!id) return;
  runningAi.value = true;
  try {
    const res = await apiRequest(`/mt5/backtest/archives/${encodeURIComponent(id)}/ai-review`, 'POST', {
      modelId: aiReq.modelId,
      customFocus: aiReq.customFocus,
      forceRefresh,
    });
    ElMessage.success(res.fromCache ? '命中确定性缓存，已加载 AI 诊断报告' : `AI 诊断完成（评级 ${res.review.overallGrade}）`);
    await Promise.all([fetchArchiveDetail(id), loadArchives(), loadOverview()]);
  } catch (e: any) {
    ElMessage.error(`AI 诊断失败: ${e.message}`);
  } finally {
    runningAi.value = false;
  }
}

function cloneArchiveToRunner() {
  if (!currentDetail.value) return;
  const s = currentDetail.value.summary;
  jobForm.eaPath = s.eaPath || s.eaName;
  jobForm.strategyId = s.strategyId || '';
  jobForm.symbols = [s.symbol];
  jobForm.timeframes = [s.timeframe];
  jobForm.parentArchiveId = s.archiveId;
  jobForm.name = `${s.eaName} · ${s.symbol} ${s.timeframe} 复跑`;
  jobForm.parameters = JSON.parse(JSON.stringify(currentDetail.value.parameters || []));
  activeTab.value = 'runner';
  ElMessage.info('已将该存档参数回填至控制台');
}

async function applySelectedAiParams(fillRunner: boolean) {
  const id = currentDetail.value?.summary?.archiveId;
  if (!id) return;
  try {
    const res = await apiRequest(`/mt5/backtest/archives/${encodeURIComponent(id)}/apply-ai-params`, 'POST', {
      paramNames: selectedAiParamNames.value,
    });
    if (fillRunner) {
      const s = currentDetail.value.summary;
      jobForm.eaPath = s.eaPath || s.eaName;
      jobForm.strategyId = s.strategyId || '';
      jobForm.symbols = [s.symbol];
      jobForm.timeframes = [s.timeframe];
      jobForm.parentArchiveId = s.archiveId;
      jobForm.name = `${s.eaName} · AI调优复跑`;
      jobForm.parameters = res.parameters || [];
      jobForm.notes = `采纳 AI 参数建议: ${(res.appliedChanges || []).map((c: any) => `${c.paramName}:${c.oldValue}->${c.newValue}`).join('; ')}`;
      activeTab.value = 'runner';
      ElMessage.success(`已采纳 ${res.appliedChanges?.length || 0} 项参数建议并回填复跑表单`);
    } else {
      downloadTextFile(`${res.eaName}_${res.symbol}_ai_tuned.set`, res.setContent || '');
      ElMessage.success('已导出修改后的 .set 参数文件');
    }
  } catch (e: any) {
    ElMessage.error(e.message);
  }
}

async function syncAlpharsixShieldToLive() {
  const id = currentDetail.value?.summary?.archiveId;
  const rfs = activeAiReview.value?.review?.alpharsixFilterSuggestion;
  if (!id || !rfs) return;
  if (!shieldSyncStrategyId.value) {
    ElMessage.warning('请先选择目标实盘策略');
    return;
  }
  syncingShield.value = true;
  try {
    await apiRequest(`/mt5/backtest/archives/${encodeURIComponent(id)}/sync-alpharsix-shield`, 'POST', {
      strategyId: shieldSyncStrategyId.value,
      recommendedTimeframe: rfs.recommendedTimeframe,
      recommendedAllowedAlpharsixs: rfs.recommendedAllowedAlpharsixs,
      enableHaltAutoPause: rfs.enableHaltAutoPause,
      recommendedDailyLossUsd: rfs.recommendedDailyLossUsd,
      switchToAutoAlpharsix: shieldSwitchToAuto.value,
    });
    ElMessage.success('已同步行情护盾配置至 /mt5-trading（已保留历史配置快照）');
    await store.refreshMt5Overview(undefined, true);
  } catch (e: any) {
    ElMessage.error(`同步失败: ${e.message}`);
  } finally {
    syncingShield.value = false;
  }
}

function onArchiveSelectionChange(rows: any[]) {
  selectedCompareIds.value = rows.slice(0, 4).map((r) => r.archiveId);
}

async function goCompareSelected() {
  activeTab.value = 'compare';
  await runCompare();
}

async function runCompare() {
  if (selectedCompareIds.value.length < 2) return;
  comparing.value = true;
  compareAiResult.value = null;
  try {
    compareData.value = await apiRequest('/mt5/backtest/compare', 'POST', {
      archiveIds: selectedCompareIds.value,
    });
  } catch (e: any) {
    ElMessage.error(`对比失败: ${e.message}`);
  } finally {
    comparing.value = false;
  }
}

async function runCompareAi() {
  if (selectedCompareIds.value.length < 2) return;
  comparingAi.value = true;
  try {
    if (!compareData.value) await runCompare();
    compareAiResult.value = await apiRequest('/mt5/backtest/compare/ai-review', 'POST', {
      archiveIds: selectedCompareIds.value,
      modelId: aiReq.modelId,
    });
    ElMessage.success('AI 多版本对比评审完成');
  } catch (e: any) {
    ElMessage.error(`AI 对比失败: ${e.message}`);
  } finally {
    comparingAi.value = false;
  }
}

watch(() => store.mt5BtVersion, () => {
  loadOverview();
  loadJobs();
  loadArchives();
});

onMounted(async () => {
  await refreshAll();
  if (archives.value.length > 0 && !currentDetail.value) {
    await fetchArchiveDetail(archives.value[0].archiveId);
  }
});
</script>

<style scoped>
.job-archive-download { margin-top: 14px; }
.mt5-bt-page {
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.bt-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 10px;
  padding: 10px 14px;
  border-radius: 12px;
  background: var(--bg-surface);
  border: 1px solid var(--border-subtle);
}
.bt-toolbar-left,
.bt-toolbar-right,
.hdr-actions {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}
.agent-pill {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  padding: 4px 10px;
  border-radius: 999px;
  font-size: 12px;
  font-weight: 500;
}
.agent-pill.online {
  background: rgba(48, 209, 88, 0.14);
  color: var(--apple-green);
}
.agent-pill.offline {
  background: rgba(142, 142, 147, 0.14);
  color: var(--text-secondary);
}
.agent-pill .dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: currentColor;
}
.stats-inline {
  font-size: 12px;
  color: var(--text-secondary);
}
.runner-grid,
.detail-stack {
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.card-hdr {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}
.card-hdr-title {
  font-weight: 600;
  font-size: 13px;
}
.form-grid-2 {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 12px;
}
.form-grid-3 {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 12px;
}
.form-grid-4 {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 12px;
}
.date-row {
  display: flex;
  align-items: center;
  gap: 6px;
}
.preset-btns {
  display: flex;
  gap: 6px;
  margin-top: 2px;
}
.set-editor-box {
  margin-top: 6px;
  padding: 10px 12px;
  border-radius: 10px;
  border: 1px solid var(--border-subtle);
  background: var(--bg-elevated);
}
.set-editor-hdr {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 8px;
  font-size: 12px;
}
.file-btn {
  display: inline-flex;
  align-items: center;
  padding: 4px 10px;
  border-radius: 6px;
  border: 1px solid var(--border-subtle);
  cursor: pointer;
  font-size: 12px;
  color: var(--apple-blue);
}
.submit-row {
  margin-top: 12px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}
.mini-log {
  font-size: 11px;
  color: var(--text-secondary);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.archive-filter-bar,
.ai-control-bar,
.cmp-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px;
}
.filter-left,
.filter-right,
.ai-ctrl-right {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}
.star-btn {
  border: none;
  background: transparent;
  cursor: pointer;
  font-size: 16px;
  color: var(--text-tertiary);
}
.star-btn.active {
  color: var(--apple-orange);
}
.arch-link {
  font-weight: 600;
  color: var(--apple-blue);
  cursor: pointer;
}
.arch-sub {
  font-size: 11px;
  color: var(--text-tertiary);
}
.detail-banner {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 10px;
  padding: 12px 16px;
  border-radius: 12px;
  background: var(--bg-surface);
  border: 1px solid var(--border-subtle);
}
.detail-title {
  font-size: 16px;
  font-weight: 700;
}
.detail-meta {
  font-size: 12px;
  color: var(--text-tertiary);
  margin-top: 2px;
}
.kpi-grid {
  display: grid;
  grid-template-columns: repeat(6, minmax(0, 1fr));
  gap: 10px;
}
.kpi-card {
  padding: 12px 14px;
  border-radius: 12px;
  background: var(--bg-surface);
  border: 1px solid var(--border-subtle);
}
.kpi-lbl {
  font-size: 11px;
  color: var(--text-tertiary);
}
.kpi-val {
  font-size: 18px;
  font-weight: 700;
  margin-top: 4px;
}
.kpi-sub {
  font-size: 11px;
  color: var(--text-secondary);
  margin-top: 4px;
}
.two-col {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 12px;
}
.ls-grid {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 10px;
}
.ls-box {
  padding: 10px;
  border-radius: 8px;
  background: var(--bg-elevated);
  font-size: 12px;
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.pager-wrap {
  margin-top: 10px;
  display: flex;
  justify-content: flex-end;
}
.verdict-hdr {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 10px;
  margin-bottom: 10px;
}
.verdict-badges {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}
.exec-summary {
  font-size: 14px;
  line-height: 1.65;
  margin: 6px 0 12px;
}
.list-box {
  padding: 10px 14px;
  border-radius: 10px;
  font-size: 13px;
}
.list-box.good {
  background: rgba(48, 209, 88, 0.08);
  border: 1px solid rgba(48, 209, 88, 0.25);
}
.list-box.warn {
  background: rgba(255, 159, 10, 0.08);
  border: 1px solid rgba(255, 159, 10, 0.25);
}
.list-title {
  font-weight: 600;
  margin-bottom: 6px;
}
.list-box ul,
.advice-block ul,
.guide-ul {
  margin: 0;
  padding-left: 18px;
  line-height: 1.65;
}
.shield-box {
  display: flex;
  flex-direction: column;
  gap: 8px;
  font-size: 13px;
}
.shield-sync-row {
  margin-top: 8px;
  padding-top: 10px;
  border-top: 1px dashed var(--border-subtle);
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
}
.advice-block {
  font-size: 13px;
}
.sub-t {
  font-weight: 600;
  margin: 8px 0 4px;
}
.next-plan {
  margin: 0;
  padding: 8px 10px;
  border-radius: 8px;
  background: var(--bg-elevated);
  line-height: 1.6;
}
.diff-val {
  color: var(--apple-blue);
  font-weight: 700;
}
.code-box {
  padding: 10px 12px;
  border-radius: 8px;
  background: var(--bg-elevated);
  border: 1px solid var(--border-subtle);
  font-size: 12px;
  overflow-x: auto;
}
.agent-card {
  padding: 10px 12px;
  border-radius: 8px;
  background: var(--bg-elevated);
  margin-bottom: 8px;
  font-size: 12px;
  line-height: 1.6;
}
.pos {
  color: var(--apple-green);
}
.neg {
  color: var(--apple-red);
}
.muted {
  color: var(--text-tertiary);
}
@media (max-width: 1280px) {
  .kpi-grid {
    grid-template-columns: repeat(3, minmax(0, 1fr));
  }
  .form-grid-4 {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}
@media (max-width: 900px) {
  .form-grid-3,
  .form-grid-2,
  .two-col,
  .kpi-grid {
    grid-template-columns: 1fr;
  }
}
</style>
