<template>
  <div class="mt5-tester-page">
    <Mt5DockWorkspace
      storage-key="alpharsix:mt5-backtest-dock"
      :default-left-width="300"
      :default-bottom-height="315"
    >
      <!-- TOP STANDARD TOOLBAR -->
      <template #toolbar-left>
        <div class="agent-pill" :class="overview?.agentOnline ? 'online' : 'offline'">
          <span class="dot" :class="{ pulsing: overview?.agentOnline }" />
          <span>{{ overview?.agentOnline ? 'MT5 Agent 在线' : 'Agent 未连接（支持上传/模拟）' }}</span>
        </div>

        <el-tag size="small" :type="overview?.config?.autoArchiveEnabled ? 'success' : 'info'" effect="plain">
          自动存档: {{ overview?.config?.autoArchiveEnabled ? '开' : '关' }}
        </el-tag>

        <span class="stats-inline mono">
          存档 <b>{{ overview?.totalArchives || 0 }}</b>
          (自 {{ overview?.autoArchives || 0 }} · 手 {{ overview?.manualArchives || 0 }}
          <span v-if="(overview?.stagingArchives || 0) > 0"> · 草稿 {{ overview.stagingArchives }}</span>)
          · AI <b>{{ overview?.aiReviewedArchives || 0 }}</b>
        </span>
      </template>

      <template #toolbar-right>
        <el-button
          v-if="selectedCompareIds.length >= 2"
          size="small"
          type="warning"
          plain
          @click="goCompareSelected"
        >
          A/B 对比 ({{ selectedCompareIds.length }})
        </el-button>
        <el-button size="small" type="primary" @click="openImportDialog">+ 手动建档</el-button>
        <el-button size="small" plain type="primary" @click="agentGuideVisible = true">Agent 指南</el-button>
        <el-button size="small" @click="$router.push({ path: '/mt5-trading', query: { tab: 'control' } })">实盘开关</el-button>
        <el-button size="small" :loading="loadingAll" @click="refreshAll">刷新</el-button>
      </template>

      <!-- LEFT SIDEBAR: JOBS & ARCHIVES TREE -->
      <template #sidebar>
        <Mt5ArchiveTreePane
          :jobs="jobs"
          :selected-job-id="selectedJobId"
          :job-status-labels="jobStatusLabels"
          :archives="archives"
          :active-archive-id="currentDetail?.summary?.archiveId || ''"
          :selected-compare-ids="selectedCompareIds"
          :archive-filter="archiveFilter"
          :symbol-choices="symbolChoices"
          @refresh-jobs="loadJobs"
          @select-job="onSelectJobFromTree"
          @open-job-curve="onOpenJobCurveInline"
          @cancel-job="cancelJob"
          @reload-archives="loadArchives"
          @select-archive="onSelectArchiveFromTree"
          @toggle-compare="toggleCompareId"
          @go-compare="goCompareSelected"
          @toggle-star="toggleStar"
          @open-ai="openArchiveAi"
        />
      </template>

      <!-- CENTER MAIN VIEWPORT: CHARTS / LIVE CURVE / COMPARE / ARCHIVES TABLE -->
      <template #main>
        <div class="main-pane">
          <div class="main-tab-strip">
            <div class="main-tab-group">
              <button
                type="button"
                class="mt5-view-tab"
                :class="{ active: centerMode === 'chart' }"
                @click="centerMode = 'chart'"
              >
                图表与绩效
              </button>
              <button
                type="button"
                class="mt5-view-tab"
                :class="{ active: centerMode === 'live-curve' }"
                @click="centerMode = 'live-curve'"
              >
                实时净值曲线
              </button>
              <button
                type="button"
                class="mt5-view-tab"
                :class="{ active: centerMode === 'compare' }"
                @click="setCenterMode('compare')"
              >
                多版本 A/B 对比
              </button>
              <button
                type="button"
                class="mt5-view-tab"
                :class="{ active: centerMode === 'archives' }"
                @click="setCenterMode('archives')"
              >
                存档全表 ({{ archives.length }})
              </button>
            </div>

            <div v-if="centerMode === 'chart' && currentDetail?.summary" class="main-tab-actions">
              <el-button size="small" type="success" plain @click="openArchiveAi(currentDetail.summary.archiveId)">
                AI 诊断
              </el-button>
              <el-button size="small" plain @click="openArchiveReport(currentDetail.summary.archiveId)">
                完整报告抽屉
              </el-button>
              <el-button size="small" plain @click="cloneArchiveToRunner">复用参数</el-button>
              <el-button size="small" plain @click="exportArchiveZip(currentDetail.summary.archiveId)">ZIP</el-button>
            </div>
          </div>

          <!-- CENTER VIEW 1: SELECTED ARCHIVE CHARTS & KPI STRIP -->
          <div v-if="centerMode === 'chart'" class="main-scroll-body">
            <div v-if="!currentDetail?.summary" class="center-empty">
              <el-empty description="在左侧选择一份回测存档，或在底部「设置」面板点击开始运行一次回测" :image-size="72" />
            </div>
            <template v-else>
              <div class="arch-kpi-strip mono">
                <div class="kpi-item title-item">
                  <span class="kpi-lbl">{{ currentDetail.summary.eaName }}</span>
                  <b class="kpi-name">{{ currentDetail.summary.name }}</b>
                </div>
                <div class="kpi-item">
                  <span class="kpi-lbl">净利润</span>
                  <b :class="(currentDetail.summary.metrics?.netProfit || 0) >= 0 ? 'pos' : 'neg'">
                    {{ fmtUsd(currentDetail.summary.metrics?.netProfit) }}
                  </b>
                </div>
                <div class="kpi-item">
                  <span class="kpi-lbl">盈利因子 PF</span>
                  <b>{{ (currentDetail.summary.metrics?.profitFactor || 0).toFixed(2) }}</b>
                </div>
                <div class="kpi-item">
                  <span class="kpi-lbl">最大回撤</span>
                  <b class="neg">{{ (currentDetail.summary.metrics?.maxEquityDrawdownPct || 0).toFixed(1) }}%</b>
                </div>
                <div class="kpi-item">
                  <span class="kpi-lbl">夏普 / 恢复</span>
                  <b>
                    {{ (currentDetail.summary.metrics?.sharpeRatio || 0).toFixed(2) }} /
                    {{ (currentDetail.summary.metrics?.recoveryFactor || 0).toFixed(2) }}
                  </b>
                </div>
                <div class="kpi-item">
                  <span class="kpi-lbl">交易数 / 胜率</span>
                  <b>
                    {{ currentDetail.summary.metrics?.totalTrades || 0 }} /
                    {{ (currentDetail.summary.metrics?.winRatePct || 0).toFixed(0) }}%
                  </b>
                </div>
              </div>

              <div class="charts-pad">
                <Mt5BacktestReportCharts
                  :initial-deposit="currentDetail.summary.initialDeposit || 10000"
                  :equity-curve="currentDetail.equityCurve || []"
                  :diagnostics="currentDetail.diagnostics || {}"
                  :optimization-passes="currentDetail.optimizationPasses || []"
                />
              </div>
            </template>
          </div>

          <!-- CENTER VIEW 2: LIVE JOB CURVE -->
          <div v-else-if="centerMode === 'live-curve'" class="main-scroll-body charts-pad">
            <div v-if="!selectedJob" class="center-empty">
              <el-empty description="在左侧「测试任务队列」中点击支持实时曲线的任务查看进度" :image-size="72" />
            </div>
            <template v-else>
              <div class="live-job-hdr">
                <span class="mono">
                  <b>{{ selectedJob.name }}</b> · {{ selectedJob.symbol }} {{ selectedJob.timeframe }}
                  · {{ jobStatusLabels[selectedJob.status] || selectedJob.status }}
                </span>
                <div class="hdr-actions">
                  <el-button size="small" plain @click="openJobDrawer(selectedJob, 'files')">原始文件</el-button>
                  <el-button
                    v-if="selectedJob.archiveId"
                    size="small"
                    type="primary"
                    plain
                    @click="onSelectArchiveFromTree(selectedJob.archiveId)"
                  >
                    查看归档报告
                  </el-button>
                </div>
              </div>
              <Mt5BacktestLiveCurve
                v-if="selectedJob.liveCurve"
                :key="selectedJob.jobId"
                :job-id="selectedJob.jobId"
              />
              <el-empty v-else description="该任务未启用实时净值采样，可点击右上角查看原始文件或归档报告" :image-size="64" />
            </template>
          </div>

          <!-- CENTER VIEW 3: MULTI-ARCHIVE A/B COMPARE -->
          <div v-else-if="centerMode === 'compare'" class="main-scroll-body charts-pad">
            <div class="cmp-bar">
              <el-select
                v-model="selectedCompareIds"
                multiple
                :multiple-limit="4"
                filterable
                size="small"
                placeholder="选择 2~4 份存档进行对比"
                style="flex: 1; max-width: 520px"
              >
                <el-option
                  v-for="a in archives"
                  :key="a.archiveId"
                  :value="a.archiveId"
                  :label="`${a.name} (${a.symbol} ${a.timeframe} · PF ${(a.metrics?.profitFactor || 0).toFixed(2)})`"
                />
              </el-select>
              <el-button size="small" type="primary" :disabled="selectedCompareIds.length < 2" :loading="comparing" @click="runCompare">
                执行对比
              </el-button>
              <el-button size="small" type="success" :disabled="selectedCompareIds.length < 2" :loading="comparingAi" @click="runCompareAi">
                AI 评审
              </el-button>
            </div>

            <div v-if="compareData" class="detail-stack" style="margin-top: 10px">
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
                <el-table :data="compareData.archives || []" size="small" stripe class="mt5-dense-table">
                  <el-table-column prop="name" label="存档名称" min-width="190" />
                  <el-table-column label="净利润" width="105" align="right"><template #default="{ row }"><b class="mono" :class="row.metrics.netProfit >= 0 ? 'pos' : 'neg'">{{ fmtUsd(row.metrics.netProfit) }}</b></template></el-table-column>
                  <el-table-column label="PF" width="70" align="right"><template #default="{ row }"><span class="mono">{{ row.metrics.profitFactor.toFixed(2) }}</span></template></el-table-column>
                  <el-table-column label="最大回撤%" width="90" align="right"><template #default="{ row }"><span class="mono">{{ row.metrics.maxEquityDrawdownPct.toFixed(1) }}%</span></template></el-table-column>
                  <el-table-column label="MC 95% DD" width="90" align="right"><template #default="{ row }"><span class="mono">{{ (row.monteCarloDd95Pct || 0).toFixed(1) }}%</span></template></el-table-column>
                  <el-table-column label="恢复因子" width="80" align="right"><template #default="{ row }"><span class="mono">{{ row.metrics.recoveryFactor.toFixed(2) }}</span></template></el-table-column>
                  <el-table-column label="夏普" width="70" align="right"><template #default="{ row }"><span class="mono">{{ row.metrics.sharpeRatio.toFixed(2) }}</span></template></el-table-column>
                  <el-table-column label="交易数 / 胜率" width="110" align="right"><template #default="{ row }"><span class="mono">{{ row.metrics.totalTrades }} / {{ row.metrics.winRatePct.toFixed(0) }}%</span></template></el-table-column>
                </el-table>
              </el-card>

              <el-card shadow="never">
                <template #header><span class="card-hdr-title">.set 参数差异高亮表 (Config Diff)</span></template>
                <el-table :data="compareData.paramDiffs || []" size="small" stripe max-height="240" class="mt5-dense-table">
                  <el-table-column label="参数名" min-width="160">
                    <template #default="{ row }">
                      <code class="mono">{{ row.paramName }}</code>
                      <el-tag v-if="row.changed" size="small" type="warning" style="margin-left: 6px">有变更</el-tag>
                    </template>
                  </el-table-column>
                  <el-table-column
                    v-for="a in compareData.archives || []"
                    :key="a.archiveId"
                    :label="a.name"
                    min-width="130"
                  >
                    <template #default="{ row }">
                      <span class="mono" :class="{ 'diff-val': row.changed }">{{ row.values?.[a.archiveId] ?? '--' }}</span>
                    </template>
                  </el-table-column>
                </el-table>
              </el-card>
            </div>
          </div>

          <!-- CENTER VIEW 4: FULL ARCHIVE MANAGEMENT TABLE -->
          <div v-else class="main-table-body">
            <div class="archive-filter-bar">
              <div class="filter-left">
                <el-input v-model="archiveFilter.q" size="small" clearable placeholder="搜索存档名 / EA / 备注..." style="width: 195px" @keyup.enter="loadArchives" />
                <el-select v-model="archiveFilter.symbol" size="small" style="width: 105px" @change="loadArchives">
                  <el-option label="全部品种" value="ALL" />
                  <el-option v-for="sym in symbolChoices" :key="sym" :label="sym" :value="sym" />
                </el-select>
                <el-select v-model="archiveFilter.archiveMode" size="small" style="width: 105px" @change="loadArchives">
                  <el-option label="自动+手动" value="ALL" />
                  <el-option label="仅自动" value="AUTO" />
                  <el-option label="仅手动" value="MANUAL" />
                </el-select>
                <el-select v-model="archiveFilter.status" size="small" style="width: 105px" @change="loadArchives">
                  <el-option label="全部状态" value="ALL" />
                  <el-option label="正式存档" value="ARCHIVED" />
                  <el-option label="草稿" value="STAGING" />
                </el-select>
                <el-checkbox v-model="archiveFilter.starredOnly" @change="loadArchives">仅星标</el-checkbox>
              </div>
              <div class="filter-right">
                <el-button size="small" type="warning" plain :disabled="selectedCompareIds.length < 2" @click="goCompareSelected">
                  对比已选 ({{ selectedCompareIds.length }})
                </el-button>
                <el-button size="small" type="primary" @click="openImportDialog">+ 手动建档</el-button>
              </div>
            </div>

            <div class="table-fill">
              <el-table
                :data="archives"
                size="small"
                stripe
                height="100%"
                class="mt5-dense-table"
                @selection-change="onArchiveSelectionChange"
                empty-text="暂无存档数据"
              >
                <el-table-column type="selection" width="38" />
                <el-table-column label="★" width="42" align="center">
                  <template #default="{ row }">
                    <button class="star-btn" :class="{ active: row.starred }" @click="toggleStar(row)">
                      {{ row.starred ? '★' : '☆' }}
                    </button>
                  </template>
                </el-table-column>
                <el-table-column label="存档名称 / EA" min-width="210">
                  <template #default="{ row }">
                    <div class="arch-name-cell">
                      <a class="arch-link" @click="onSelectArchiveFromTree(row.archiveId)">{{ row.name }}</a>
                      <div class="arch-sub mono">
                        {{ row.eaName }} · {{ row.symbol }} {{ row.timeframe }}
                        <span v-if="row.versionTag"> · {{ row.versionTag }}</span>
                      </div>
                    </div>
                  </template>
                </el-table-column>
                <el-table-column label="类型" width="120">
                  <template #default="{ row }">
                    <el-tag size="small" :type="row.archiveMode === 'MANUAL' ? 'primary' : 'success'" effect="plain">
                      {{ row.archiveMode === 'MANUAL' ? '手动' : '自动' }}
                    </el-tag>
                    <el-tag v-if="row.status === 'STAGING'" size="small" type="warning" style="margin-left: 4px">草稿</el-tag>
                  </template>
                </el-table-column>
                <el-table-column label="净利润" width="100" align="right">
                  <template #default="{ row }">
                    <b class="mono" :class="(row.metrics?.netProfit || 0) >= 0 ? 'pos' : 'neg'">
                      {{ fmtUsd(row.metrics?.netProfit) }}
                    </b>
                  </template>
                </el-table-column>
                <el-table-column label="PF" width="66" align="right">
                  <template #default="{ row }"><span class="mono">{{ (row.metrics?.profitFactor || 0).toFixed(2) }}</span></template>
                </el-table-column>
                <el-table-column label="回撤" width="76" align="right">
                  <template #default="{ row }"><span class="mono">{{ (row.metrics?.maxEquityDrawdownPct || 0).toFixed(1) }}%</span></template>
                </el-table-column>
                <el-table-column label="交易/胜率" width="100" align="right">
                  <template #default="{ row }">
                    <span class="mono">{{ row.metrics?.totalTrades || 0 }} / {{ (row.metrics?.winRatePct || 0).toFixed(0) }}%</span>
                  </template>
                </el-table-column>
                <el-table-column label="AI" width="82" align="center">
                  <template #default="{ row }">
                    <el-tag
                      v-if="row.latestAiGrade"
                      size="small"
                      effect="dark"
                      :type="gradeTagType(row.latestAiGrade)"
                      style="cursor: pointer"
                      @click="openArchiveAi(row.archiveId)"
                    >
                      {{ row.latestAiGrade }}
                    </el-tag>
                    <el-button v-else link type="primary" size="small" @click="openArchiveAi(row.archiveId)">诊断</el-button>
                  </template>
                </el-table-column>
                <el-table-column label="归档时间" width="128">
                  <template #default="{ row }"><span class="mono">{{ formatBjt(row.createdAtUtcMs) }}</span></template>
                </el-table-column>
                <el-table-column label="操作" width="155" fixed="right" align="right">
                  <template #default="{ row }">
                    <el-button link type="primary" size="small" @click="openArchiveReport(row.archiveId)">复盘</el-button>
                    <el-button link type="success" size="small" @click="openArchiveAi(row.archiveId)">AI</el-button>
                    <el-dropdown trigger="click" size="small" @command="(cmd: string) => onArchiveMoreCmd(cmd, row)">
                      <el-button link size="small" style="margin-left: 4px">更多 ▾</el-button>
                      <template #dropdown>
                        <el-dropdown-menu>
                          <el-dropdown-item v-if="row.status === 'STAGING' || row.archiveMode === 'AUTO'" command="promote">转为永久存档</el-dropdown-item>
                          <el-dropdown-item command="edit">编辑元数据与源码</el-dropdown-item>
                          <el-dropdown-item command="zip">导出归档 ZIP</el-dropdown-item>
                          <el-dropdown-item divided command="delete" style="color: var(--apple-red)">删除存档</el-dropdown-item>
                        </el-dropdown-menu>
                      </template>
                    </el-dropdown>
                  </template>
                </el-table-column>
              </el-table>
            </div>
          </div>
        </div>
      </template>

      <!-- BOTTOM STRATEGY TESTER PANEL CONTENT -->
      <template #bottom>
        <!-- TESTER TAB 1: SETTINGS (MT5 NATIVE COMPACT FORM + START BUTTON) -->
        <div v-if="testerTab === 'settings'" class="tester-pane">
          <div class="tester-scroll">
            <el-form :model="jobForm" label-position="left" label-width="76px" size="small" class="tester-compact-form">
              <div class="tester-grid">
                <el-form-item label="EA 程序">
                  <el-select v-model="jobForm.eaPath" filterable allow-create default-first-option placeholder=".ex5 路径" style="width: 100%">
                    <el-option v-for="ex in discoveredExperts" :key="ex" :label="ex" :value="ex" />
                  </el-select>
                </el-form-item>

                <el-form-item label="交易品种">
                  <el-select v-model="jobForm.symbols" multiple filterable allow-create collapse-tags style="width: 100%">
                    <el-option v-for="sym in symbolChoices" :key="sym" :label="sym" :value="sym" />
                  </el-select>
                </el-form-item>

                <el-form-item label="K线周期">
                  <el-select v-model="jobForm.timeframes" multiple collapse-tags style="width: 100%">
                    <el-option v-for="tf in ['M1', 'M5', 'M10', 'M15', 'M30', 'H1', 'H4', 'D1']" :key="tf" :label="tf" :value="tf" />
                  </el-select>
                </el-form-item>

                <el-form-item label="日期区间">
                  <div class="inline-row">
                    <el-date-picker v-model="jobForm.fromDate" type="date" value-format="YYYY-MM-DD" style="width: 118px" />
                    <span>~</span>
                    <el-date-picker v-model="jobForm.toDate" type="date" value-format="YYYY-MM-DD" style="width: 118px" />
                    <el-button link size="small" @click="applyDatePreset(1)">1M</el-button>
                    <el-button link size="small" @click="applyDatePreset(3)">3M</el-button>
                    <el-button link size="small" @click="applyDatePreset(6)">6M</el-button>
                    <el-button link size="small" @click="applyDatePreset(12)">1Y</el-button>
                  </div>
                </el-form-item>

                <el-form-item label="建模模式">
                  <el-select v-model="jobForm.model" style="width: 100%">
                    <el-option :value="4" label="基于真实报价的每次报价 (4)" />
                    <el-option :value="0" label="每次报价 (0)" />
                    <el-option :value="1" label="1 分钟 OHLC (1)" />
                    <el-option :value="2" label="仅开盘价 (2)" />
                    <el-option :value="3" label="数学计算 (3)" />
                  </el-select>
                </el-form-item>

                <el-form-item label="执行延迟">
                  <div class="inline-row">
                    <el-select v-model="jobForm.executionMode" style="flex: 1">
                      <el-option :value="0" label="无延迟 (0ms)" />
                      <el-option :value="20" label="固定 20ms" />
                      <el-option :value="50" label="固定 50ms" />
                      <el-option :value="120" label="固定 120ms" />
                      <el-option :value="-1" label="随机延迟" />
                    </el-select>
                    <span class="mini-lbl">点差</span>
                    <el-input-number v-model="jobForm.spread" :min="0" :max="500" controls-position="right" style="width: 78px" />
                  </div>
                </el-form-item>

                <el-form-item label="入金/杠杆">
                  <div class="inline-row">
                    <el-input-number v-model="jobForm.deposit" :min="100" :step="1000" controls-position="right" style="flex: 1" />
                    <el-select v-model="jobForm.leverage" style="width: 82px">
                      <el-option value="1:50" label="1:50" />
                      <el-option value="1:100" label="1:100" />
                      <el-option value="1:200" label="1:200" />
                      <el-option value="1:500" label="1:500" />
                    </el-select>
                  </div>
                </el-form-item>

                <el-form-item label="优化模式">
                  <div class="inline-row">
                    <el-select v-model="jobForm.optimization" style="flex: 1">
                      <el-option :value="0" label="禁用（单次回测）" />
                      <el-option :value="2" label="快速遗传算法" />
                      <el-option :value="1" label="慢速完整穷举" />
                      <el-option :value="3" label="所有市场报价品种" />
                    </el-select>
                    <el-select v-model="jobForm.optimizationCriterion" :disabled="jobForm.optimization === 0" style="width: 115px">
                      <el-option :value="0" label="最大余额" />
                      <el-option :value="1" label="余额×PF" />
                      <el-option :value="4" label="余额×恢复" />
                      <el-option :value="5" label="夏普比率" />
                      <el-option :value="6" label="OnTester()" />
                    </el-select>
                  </div>
                </el-form-item>

                <el-form-item label="前向验证">
                  <div class="inline-row">
                    <el-select v-model="jobForm.forwardMode" style="flex: 1">
                      <el-option :value="0" label="关闭" />
                      <el-option :value="1" label="1/2 前向" />
                      <el-option :value="2" label="1/3 前向" />
                      <el-option :value="3" label="1/4 前向" />
                      <el-option :value="4" label="自定义日期" />
                    </el-select>
                    <el-date-picker
                      v-if="jobForm.forwardMode === 4"
                      v-model="jobForm.forwardDate"
                      type="date"
                      value-format="YYYY-MM-DD"
                      style="width: 112px"
                    />
                  </div>
                </el-form-item>

                <el-form-item label="关联策略">
                  <el-select v-model="jobForm.strategyId" clearable placeholder="不绑定" style="width: 100%">
                    <el-option
                      v-for="s in mt5LiveStrategies"
                      :key="s.strategyId"
                      :label="`${s.name} (#${s.magicNumber})`"
                      :value="s.strategyId"
                    />
                  </el-select>
                </el-form-item>

                <el-form-item label="存档/名称">
                  <div class="inline-row">
                    <el-input v-model="jobForm.name" placeholder="留空自动命名" style="flex: 1" />
                    <el-select v-model="jobForm.archiveMode" style="width: 86px">
                      <el-option value="AUTO" label="自动档" />
                      <el-option value="MANUAL" label="永久档" />
                    </el-select>
                  </div>
                </el-form-item>

                <el-form-item label="选项">
                  <div class="inline-row">
                    <el-checkbox v-model="jobForm.visual">可视化</el-checkbox>
                    <el-checkbox v-if="canStreamCurve" v-model="jobForm.liveCurve">实时曲线</el-checkbox>
                    <el-switch v-model="jobForm.mockRun" size="small" active-text="模拟" inactive-text="真机" />
                  </div>
                </el-form-item>
              </div>
            </el-form>
          </div>

          <div class="tester-start-bar">
            <div class="start-bar-left">
              <el-tag v-if="jobForm.parentArchiveId" size="small" type="warning" closable @close="jobForm.parentArchiveId = ''">
                复跑父档: {{ jobForm.parentArchiveId }}
              </el-tag>
              <el-input
                v-model="jobForm.notes"
                size="small"
                placeholder="实验假设 / 参数修改备注..."
                style="width: 280px"
              />
            </div>
            <el-button
              type="success"
              size="small"
              class="mt5-start-btn"
              :loading="submittingJob"
              @click="submitBacktestJob"
            >
              ▶ {{ jobForm.mockRun ? '开始模拟回测' : `开始 (${jobForm.symbols.length * jobForm.timeframes.length})` }}
            </el-button>
          </div>
        </div>

        <!-- TESTER TAB 2: INPUTS (.SET PARAMETER EDITOR) -->
        <div v-else-if="testerTab === 'inputs'" class="tester-pane">
          <div class="inputs-bar">
            <span class="mono sub-info">EA 输入参数 (.set) · 共 {{ jobForm.parameters.length }} 项</span>
            <div class="hdr-actions">
              <label class="file-btn">
                导入 .set
                <input type="file" accept=".set,.txt" hidden @change="onUploadSetFileForRunner" />
              </label>
              <el-button size="small" @click="addRunnerParamRow">+ 新增参数</el-button>
              <el-button size="small" @click="downloadRunnerSet">导出 .set</el-button>
            </div>
          </div>
          <div class="table-fill">
            <el-table
              :data="jobForm.parameters"
              size="small"
              height="100%"
              class="mt5-dense-table"
              empty-text="点击「导入 .set」或「+ 新增参数」"
            >
              <el-table-column label="变量名 (Variable)" min-width="160">
                <template #default="{ row }"><el-input v-model="row.name" size="small" class="mono" /></template>
              </el-table-column>
              <el-table-column label="值 (Value)" width="115">
                <template #default="{ row }"><el-input v-model="row.value" size="small" class="mono" /></template>
              </el-table-column>
              <el-table-column label="起始 (Start)" width="95">
                <template #default="{ row }"><el-input v-model="row.start" size="small" class="mono" /></template>
              </el-table-column>
              <el-table-column label="步长 (Step)" width="85">
                <template #default="{ row }"><el-input v-model="row.step" size="small" class="mono" /></template>
              </el-table-column>
              <el-table-column label="终止 (Stop)" width="95">
                <template #default="{ row }"><el-input v-model="row.stop" size="small" class="mono" /></template>
              </el-table-column>
              <el-table-column label="优化" width="58" align="center">
                <template #default="{ row }"><el-checkbox v-model="row.optimize" /></template>
              </el-table-column>
              <el-table-column width="54" align="center">
                <template #default="{ $index }">
                  <el-button link type="danger" size="small" @click="jobForm.parameters.splice($index, 1)">删</el-button>
                </template>
              </el-table-column>
            </el-table>
          </div>
        </div>

        <!-- TESTER TAB 3: BACKTEST DEALS -->
        <div v-else-if="testerTab === 'backtest'" class="tester-pane">
          <div class="inputs-bar">
            <span class="mono sub-info">
              {{ currentDetail?.summary ? `${currentDetail.summary.name} · 共 ${tradesPage.total || 0} 笔成交` : '请先在左侧选择一份回测存档' }}
            </span>
            <div class="hdr-actions">
              <el-select v-model="tradesFilter.side" size="small" style="width: 95px" @change="loadTradesPage(1)">
                <el-option label="全部方向" value="ALL" />
                <el-option label="BUY" value="BUY" />
                <el-option label="SELL" value="SELL" />
              </el-select>
              <el-select v-model="tradesFilter.outcome" size="small" style="width: 95px" @change="loadTradesPage(1)">
                <el-option label="全部盈亏" value="ALL" />
                <el-option label="仅盈利" value="WIN" />
                <el-option label="仅亏损" value="LOSS" />
              </el-select>
              <el-pagination
                v-if="tradesPage.total > 30"
                layout="prev, pager, next"
                :total="tradesPage.total"
                :page-size="30"
                :current-page="tradesPage.page"
                small
                @current-change="loadTradesPage"
              />
            </div>
          </div>
          <div class="table-fill">
            <el-table :data="tradesPage.items || []" size="small" stripe height="100%" class="mt5-dense-table" empty-text="暂无成交明细">
              <el-table-column label="开仓时间" width="135">
                <template #default="{ row }"><span class="mono">{{ row.openTime || formatBjt(row.openTimeUtcMs) }}</span></template>
              </el-table-column>
              <el-table-column label="平仓时间" width="135">
                <template #default="{ row }"><span class="mono">{{ row.closeTime || formatBjt(row.closeTimeUtcMs) }}</span></template>
              </el-table-column>
              <el-table-column prop="side" label="方向" width="68" />
              <el-table-column label="手数" width="68" align="right">
                <template #default="{ row }"><span class="mono">{{ Number(row.volume || 0).toFixed(2) }}</span></template>
              </el-table-column>
              <el-table-column label="开仓 → 平仓" min-width="145" align="right">
                <template #default="{ row }"><span class="mono">{{ row.openPrice }} → {{ row.closePrice }}</span></template>
              </el-table-column>
              <el-table-column label="净盈亏" width="110" align="right">
                <template #default="{ row }">
                  <b class="mono" :class="(row.netProfit ?? row.profit ?? 0) >= 0 ? 'pos' : 'neg'">
                    {{ fmtUsd(row.netProfit ?? row.profit) }}
                  </b>
                </template>
              </el-table-column>
              <el-table-column prop="comment" label="备注" min-width="120" show-overflow-tooltip />
            </el-table>
          </div>
        </div>

        <!-- TESTER TAB 4: WHAT-IF -->
        <div v-else-if="testerTab === 'what-if'" class="tester-scroll-pad">
          <Mt5WhatIfSimulatorPanel :jobs="jobs.filter(job => job.status === 'COMPLETED')" :archives="archives" />
        </div>

        <!-- TESTER TAB 5: PORTFOLIO -->
        <div v-else-if="testerTab === 'portfolio'" class="tester-scroll-pad">
          <Mt5PortfolioCorrelationPanel :archives="archives" :suggested-ids="selectedCompareIds" />
        </div>

        <!-- TESTER TAB 6: AGENTS & AUTO ARCHIVE SETTINGS -->
        <div v-else class="tester-scroll-pad">
          <Mt5BacktestSettingsPanel :cfg-form="cfgForm" :saving="savingCfg" @save="saveAutoCfg" />
        </div>
      </template>

      <!-- BOTTOM STRATEGY TESTER TABS (MT5 STYLE AT BOTTOM) -->
      <template #bottom-tabs>
        <button type="button" class="mt5-bottom-tab" :class="{ active: testerTab === 'settings' }" @click="selectTesterTab('settings')">
          设置 (Settings)
        </button>
        <button type="button" class="mt5-bottom-tab" :class="{ active: testerTab === 'inputs' }" @click="selectTesterTab('inputs')">
          输入参数 ({{ jobForm.parameters.length }})
        </button>
        <button type="button" class="mt5-bottom-tab" :class="{ active: testerTab === 'backtest' }" @click="selectTesterTab('backtest')">
          回测明细 ({{ tradesPage.total || 0 }})
        </button>
        <button type="button" class="mt5-bottom-tab" :class="{ active: testerTab === 'what-if' }" @click="selectTesterTab('what-if')">
          What-If 归因
        </button>
        <button type="button" class="mt5-bottom-tab" :class="{ active: testerTab === 'portfolio' }" @click="selectTesterTab('portfolio')">
          组合相关性
        </button>
        <button type="button" class="mt5-bottom-tab" :class="{ active: testerTab === 'agents' }" @click="selectTesterTab('agents')">
          代理与设置
        </button>
      </template>

      <!-- STATUS BAR -->
      <template #status-left>
        <span class="mono">Strategy Tester</span>
        <span v-if="currentDetail?.summary" class="mono">
          当前存档: {{ currentDetail.summary.name }} ({{ currentDetail.summary.symbol }} {{ currentDetail.summary.timeframe }})
        </span>
      </template>
      <template #status-right>
        <span class="mono">队列 {{ jobs.length }}</span>
        <span class="mono" :class="overview?.agentOnline ? 'pos' : 'muted'">
          {{ overview?.agentOnline ? '● Agent 在线' : '○ Agent 离线' }}
        </span>
      </template>
    </Mt5DockWorkspace>

    <!-- MASTER-DETAIL DRAWER: DEEP REPORT & AI DIAGNOSIS -->
    <Mt5BacktestDetailDrawer
      v-model:visible="detailDrawerVisible"
      v-model:mode="detailDrawerMode"
      v-model:selected-review-idx="selectedReviewIdx"
      v-model:shield-sync-strategy-id="shieldSyncStrategyId"
      v-model:shield-switch-to-auto="shieldSwitchToAuto"
      :detail="currentDetail"
      :trades-page="tradesPage"
      :trades-filter="tradesFilter"
      :ai-models="aiModels"
      :ai-req="aiReq"
      :running-ai="runningAi"
      :mt5-live-strategies="mt5LiveStrategies"
      :syncing-shield="syncingShield"
      @update:selected-ai-param-names="(v) => selectedAiParamNames = v"
      @clone-runner="cloneArchiveToRunner"
      @export-zip="exportArchiveZip"
      @load-trades="loadTradesPage"
      @trigger-ai="triggerAiReview"
      @apply-ai-params="applySelectedAiParams"
      @sync-shield="syncAlpharsixShieldToLive"
    />

    <!-- DIALOG: MANUAL UPLOAD ARCHIVE -->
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

    <!-- DIALOG: EDIT ARCHIVE METADATA -->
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

    <!-- DRAWER: JOB CURVE / ORIGINAL FILES -->
    <el-drawer v-model="jobDrawerVisible" :title="jobDrawerTitle" size="min(760px, 96vw)" destroy-on-close>
      <template v-if="selectedJob">
        <Mt5BacktestLiveCurve v-if="jobDrawerMode === 'curve' && jobDrawerVisible" :key="selectedJob.jobId" :job-id="selectedJob.jobId" />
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
          <el-button
            v-if="selectedJob.archiveId"
            size="small"
            class="job-archive-download"
            @click="exportArchiveZip(selectedJob.archiveId, selectedJob.jobId)"
          >
            {{ jobFiles.length ? '导出归档 ZIP' : '下载历史归档副本 ZIP' }}
          </el-button>
        </template>
      </template>
    </el-drawer>

    <!-- DRAWER: WINDOWS AGENT & MQL5 GUIDE -->
    <el-drawer v-model="agentGuideVisible" title="Windows 本机 MT5 Agent & 自动存档接入指南" size="540px">
      <div class="guide-body">
        <h4>1. 启动本机 Python 3 Agent（零第三方依赖）</h4>
        <p class="muted">在 Windows PowerShell 中运行以下命令，即可自动发现本机 MT5、执行网页端下发的回测/优化任务，并实时监听报告目录自动存档：</p>
        <pre class="code-box mono">{{ agentStartCommand }}</pre>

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
import { useCopilotPageContext } from '@/composables/useCopilotPageContext';
import { ref, reactive, computed, watch, onMounted } from 'vue';
import { ElMessage, ElMessageBox } from 'element-plus';
import { apiRequest, downloadApiFile, downloadTextFile, formatBjt } from '@/api/client';
import { useAlpharsixStore } from '@/stores/alpharsixStore';
import { useUrlTab } from '@/composables/useUrlTab';
import Mt5DockWorkspace from '@/components/mt5-terminal/Mt5DockWorkspace.vue';
import Mt5ArchiveTreePane from '@/components/mt5-backtest/Mt5ArchiveTreePane.vue';
import Mt5BacktestCompareChart from '@/components/mt5-backtest/Mt5BacktestCompareChart.vue';
import Mt5BacktestLiveCurve from '@/components/mt5-backtest/Mt5BacktestLiveCurve.vue';
import Mt5BacktestDetailDrawer from '@/components/mt5-backtest/Mt5BacktestDetailDrawer.vue';
import Mt5BacktestReportCharts from '@/components/mt5-backtest/Mt5BacktestReportCharts.vue';
import Mt5BacktestSettingsPanel from '@/components/mt5-backtest/Mt5BacktestSettingsPanel.vue';
import Mt5WhatIfSimulatorPanel from '@/components/mt5-backtest/Mt5WhatIfSimulatorPanel.vue';
import Mt5PortfolioCorrelationPanel from '@/components/mt5-backtest/Mt5PortfolioCorrelationPanel.vue';

const store = useAlpharsixStore();

const agentStartCommand = computed(() => {
  const origin = typeof window !== 'undefined' && window.location?.origin
    ? window.location.origin
    : '<ALPHARSIX_SERVER_URL>';
  return `.\\scripts\\mt5-tester-agent\\start-agent.ps1 -Server "${origin}"`;
});

const centerMode = ref<'chart' | 'live-curve' | 'compare' | 'archives'>('chart');
const testerTab = ref<'settings' | 'inputs' | 'backtest' | 'what-if' | 'portfolio' | 'agents'>('settings');

const { activeTab } = useUrlTab(['runner', 'archives', 'compare', 'what-if', 'portfolio', 'settings'] as const, 'runner', (tab) => {
  applyUrlTab(tab);
});

function applyUrlTab(tab: string) {
  if (tab === 'archives') {
    centerMode.value = 'archives';
  } else if (tab === 'compare') {
    centerMode.value = 'compare';
  } else if (tab === 'what-if') {
    testerTab.value = 'what-if';
  } else if (tab === 'portfolio') {
    testerTab.value = 'portfolio';
  } else if (tab === 'settings') {
    testerTab.value = 'agents';
    if (!cfgForm.value) syncCfgFormFromOverview();
  } else {
    testerTab.value = 'settings';
  }
}

function setCenterMode(mode: 'chart' | 'live-curve' | 'compare' | 'archives') {
  centerMode.value = mode;
  if (mode === 'compare') activeTab.value = 'compare';
  else if (mode === 'archives') activeTab.value = 'archives';
}

function selectTesterTab(tab: 'settings' | 'inputs' | 'backtest' | 'what-if' | 'portfolio' | 'agents') {
  testerTab.value = tab;
  if (tab === 'what-if') activeTab.value = 'what-if';
  else if (tab === 'portfolio') activeTab.value = 'portfolio';
  else if (tab === 'agents') {
    activeTab.value = 'settings';
    if (!cfgForm.value) syncCfgFormFromOverview();
  } else {
    activeTab.value = 'runner';
  }
}

const detailDrawerVisible = ref(false);
const detailDrawerMode = ref<'report' | 'ai'>('report');
const loadingAll = ref(false);
const overview = ref<any>(null);
const jobs = ref<any[]>([]);
const jobStatusLabels: Record<string, string> = {
  QUEUED: '排队中', DISPATCHED: '已分配', RUNNING: '运行中', PARSING: '归档中',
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
const copilotJobId = ref('');
useCopilotPageContext('mt5-backtest', () => {
  const job = jobs.value.find(item => item.jobId === copilotJobId.value && item.status === 'COMPLETED' && item.archiveId);
  return { symbol: job?.symbol || '', timeframe: job?.timeframe || '', jobId: job?.jobId };
});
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
    if (archives.value.length > 0) {
      await onSelectArchiveFromTree(archives.value[0].archiveId);
    }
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
  syncCfgFormFromOverview();
}

async function loadJobs() {
  const res = await apiRequest('/mt5/backtest/jobs');
  jobs.value = res.jobs || [];
}

function onSelectJobFromTree(job: any) {
  selectedJobId.value = job.jobId;
  copilotJobId.value = job.jobId;
  if (job.liveCurve) {
    centerMode.value = 'live-curve';
  } else if (job.archiveId) {
    void onSelectArchiveFromTree(job.archiveId);
  } else {
    centerMode.value = 'live-curve';
  }
}

function onOpenJobCurveInline(job: any) {
  selectedJobId.value = job.jobId;
  copilotJobId.value = job.jobId;
  centerMode.value = 'live-curve';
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

async function onSelectArchiveFromTree(archiveId: string) {
  await fetchArchiveDetail(archiveId);
  centerMode.value = 'chart';
}

async function openArchiveReport(archiveId: string) {
  await fetchArchiveDetail(archiveId);
  detailDrawerMode.value = 'report';
  detailDrawerVisible.value = true;
}

async function openArchiveAi(archiveId: string) {
  await fetchArchiveDetail(archiveId);
  detailDrawerMode.value = 'ai';
  detailDrawerVisible.value = true;
}

function toggleCompareId(archiveId: string) {
  const idx = selectedCompareIds.value.indexOf(archiveId);
  if (idx >= 0) {
    selectedCompareIds.value.splice(idx, 1);
  } else if (selectedCompareIds.value.length < 4) {
    selectedCompareIds.value.push(archiveId);
  }
}

function onArchiveMoreCmd(cmd: string, row: any) {
  if (cmd === 'promote') void promoteArchive(row);
  else if (cmd === 'edit') void openEditDialog(row);
  else if (cmd === 'zip') void exportArchiveZip(row.archiveId);
  else if (cmd === 'delete') void deleteArchive(row);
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
    await onSelectArchiveFromTree(res.archiveId);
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

function syncCfgFormFromOverview() {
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
}

async function saveAutoCfg() {
  savingCfg.value = true;
  try {
    await apiRequest('/mt5/backtest/config', 'PUT', cfgForm.value);
    ElMessage.success('MT5 回测配置已保存（已归档配置版本快照）');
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
  detailDrawerVisible.value = false;
  testerTab.value = 'settings';
  activeTab.value = 'runner';
  ElMessage.info('已将该存档参数回填至底部设置与输入参数面板');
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
      detailDrawerVisible.value = false;
      testerTab.value = 'inputs';
      activeTab.value = 'runner';
      ElMessage.success(`已采纳 ${res.appliedChanges?.length || 0} 项参数建议并回填`);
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
  centerMode.value = 'compare';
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
  applyUrlTab(activeTab.value);
  await refreshAll();
  if (archives.value.length > 0 && !currentDetail.value) {
    await fetchArchiveDetail(archives.value[0].archiveId);
  }
});
</script>

<style scoped>
.mt5-tester-page {
  display: flex;
  flex-direction: column;
}

.agent-pill {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 3px 9px;
  border-radius: 999px;
  font-size: 11.5px;
  font-weight: 600;
}
.agent-pill.online {
  background: var(--tint-green);
  color: var(--apple-green);
}
.agent-pill.offline {
  background: var(--tint-gray);
  color: var(--text-secondary);
}
.agent-pill .dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: currentColor;
}
.agent-pill .dot.pulsing {
  animation: pulseDot 1.8s infinite;
}
@keyframes pulseDot {
  0%, 100% { opacity: 1; }
  50% { opacity: 0.35; }
}

.stats-inline {
  font-size: 11.5px;
  color: var(--text-secondary);
}
.stats-inline b {
  color: var(--text-primary);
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
.main-tab-actions,
.hdr-actions {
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

.main-scroll-body {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
}
.main-table-body {
  display: flex;
  flex-direction: column;
  flex: 1;
  min-height: 0;
  overflow: hidden;
}

.center-empty {
  height: 100%;
  min-height: 220px;
  display: flex;
  align-items: center;
  justify-content: center;
}

.arch-kpi-strip {
  display: flex;
  align-items: center;
  gap: 16px;
  padding: 7px 12px;
  background: var(--bg-subtle);
  border-bottom: 1px solid var(--border-hairline);
  flex-wrap: wrap;
}
.kpi-item {
  display: flex;
  flex-direction: column;
  gap: 1px;
  font-size: 12px;
}
.title-item {
  margin-right: auto;
}
.kpi-lbl {
  font-size: 10px;
  color: var(--text-tertiary);
}
.kpi-name {
  font-size: 12.5px;
  color: var(--text-primary);
}

.charts-pad {
  padding: 10px;
}

.live-job-hdr {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 8px;
  font-size: 12px;
}

.cmp-bar,
.archive-filter-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
}
.archive-filter-bar {
  padding: 6px 10px;
  background: var(--bg-subtle);
  border-bottom: 1px solid var(--border-hairline);
  flex-shrink: 0;
}
.filter-left,
.filter-right {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.table-fill {
  flex: 1;
  min-height: 0;
  overflow: hidden;
}

.tester-pane {
  display: flex;
  flex-direction: column;
  height: 100%;
  min-height: 0;
}
.tester-scroll {
  flex: 1;
  overflow-y: auto;
  padding: 8px 12px 4px;
}
.tester-scroll-pad {
  flex: 1;
  overflow-y: auto;
  padding: 10px 12px;
}

.tester-grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 4px 14px;
}
@media (max-width: 1280px) {
  .tester-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}
.tester-compact-form :deep(.el-form-item) {
  margin-bottom: 6px;
}
.tester-compact-form :deep(.el-form-item__label) {
  font-size: 11.5px;
  color: var(--text-secondary);
  padding-right: 6px;
}

.inline-row {
  display: flex;
  align-items: center;
  gap: 5px;
  width: 100%;
}
.mini-lbl {
  font-size: 11px;
  color: var(--text-tertiary);
  white-space: nowrap;
}

.tester-start-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 5px 12px;
  background: var(--bg-card-2);
  border-top: 1px solid var(--border-hairline);
  flex-shrink: 0;
}
.start-bar-left {
  display: flex;
  align-items: center;
  gap: 8px;
}
.mt5-start-btn {
  min-width: 120px;
  font-weight: 600;
}

.inputs-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 5px 10px;
  background: var(--bg-subtle);
  border-bottom: 1px solid var(--border-hairline);
  flex-shrink: 0;
}
.file-btn {
  display: inline-flex;
  align-items: center;
  height: 24px;
  padding: 0 9px;
  border-radius: 5px;
  border: 1px solid var(--border-strong);
  background: var(--bg-card);
  color: var(--text-primary);
  font-size: 12px;
  cursor: pointer;
}
.file-btn:hover {
  border-color: var(--apple-blue);
  color: var(--apple-blue);
}

.mt5-bottom-tab {
  height: 24px;
  padding: 0 10px;
  border: 1px solid transparent;
  border-radius: 5px;
  background: transparent;
  color: var(--text-secondary);
  font-size: 11.5px;
  font-weight: 500;
  cursor: pointer;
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

.star-btn {
  border: 0;
  background: transparent;
  cursor: pointer;
  color: var(--text-tertiary);
  font-size: 14px;
}
.star-btn.active {
  color: var(--apple-yellow);
}
.arch-link {
  color: var(--apple-blue);
  cursor: pointer;
  font-weight: 500;
}
.arch-link:hover {
  text-decoration: underline;
}
.arch-sub {
  font-size: 10.5px;
  color: var(--text-tertiary);
}

.detail-stack {
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.card-hdr {
  display: flex;
  align-items: center;
  justify-content: space-between;
}
.card-hdr-title {
  font-weight: 600;
  font-size: 13px;
}
.two-col {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px;
}
.list-box {
  padding: 8px 12px;
  border-radius: 8px;
  font-size: 12px;
}
.list-box.good {
  background: var(--tint-green);
}
.list-box.warn {
  background: var(--tint-orange);
}
.list-title {
  font-weight: 600;
  margin-bottom: 4px;
}
.diff-val {
  color: var(--apple-orange);
  font-weight: 600;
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

.job-archive-download {
  margin-top: 12px;
}
.guide-body {
  display: flex;
  flex-direction: column;
  gap: 10px;
  font-size: 13px;
}
.code-box {
  margin: 0;
  padding: 10px 12px;
  border-radius: 8px;
  background: var(--bg-code);
  border: 1px solid var(--border-hairline);
  font-size: 11.5px;
  overflow-x: auto;
  white-space: pre-wrap;
}
.agent-card {
  padding: 8px 10px;
  border-radius: 8px;
  background: var(--bg-subtle);
  border: 1px solid var(--border-hairline);
  font-size: 11.5px;
  display: flex;
  flex-direction: column;
  gap: 3px;
}

.pos { color: var(--apple-green); }
.neg { color: var(--apple-red); }
.muted,
.sub-info {
  font-size: 11.5px;
  color: var(--text-secondary);
}
.mono {
  font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
  font-variant-numeric: tabular-nums;
}
</style>
