<template>
  <div class="page-section">
    <!-- TOP KPI SUMMARY -->
    <div class="kpi-grid">
      <div class="kpi-box">
        <div class="kpi-label">消息提醒引擎状态</div>
        <div class="kpi-val" :style="{ color: form.enabled ? 'var(--apple-green)' : 'var(--apple-red)' }">
          {{ form.enabled ? '已启用' : '已暂停' }}
        </div>
        <div class="kpi-sub">
          最低级别 {{ severityLabel(form.minSeverity) }} · 冷却 {{ form.cooldownSec }}s
        </div>
      </div>

      <div class="kpi-box">
        <div class="kpi-label">已开启提醒品种</div>
        <div class="kpi-val" style="color: var(--apple-blue)">
          {{ enabledSymbolCount }} / {{ allInstrumentRows.length }}
        </div>
        <div class="kpi-sub">
          {{ scopeMode === 'all' ? '全部品种模式（自动覆盖全量品种）' : '指定品种模式（仅对已勾选品种提醒）' }}
        </div>
      </div>

      <div class="kpi-box">
        <div class="kpi-label">生效提醒消息数</div>
        <div class="kpi-val" style="color: var(--apple-orange)">
          {{ store.activeLiveAlerts.length }}
        </div>
        <div class="kpi-sub">
          高优先级 {{ activeHighCount }} 条 · 未读 {{ store.unreadAlertCount }} 条
        </div>
      </div>

      <div class="kpi-box">
        <div class="kpi-label">推送渠道状态</div>
        <div class="kpi-val" style="font-size: 16px; margin-top: 9px">
          <el-tag size="small" :type="store.alertPopupEnabled ? 'success' : 'info'" effect="dark" style="margin-right: 5px">站内弹窗</el-tag>
          <el-tag size="small" :type="store.alertSoundEnabled ? 'success' : 'info'" effect="dark" style="margin-right: 5px">提示音</el-tag>
          <el-tag size="small" :type="form.webhookEnabled ? 'warning' : 'info'" effect="dark">Webhook</el-tag>
        </div>
        <div class="kpi-sub">
          {{ form.webhookEnabled ? 'Webhook 外部推送已开启' : 'Webhook 未启用 · 浏览器端实时提醒' }}
        </div>
      </div>
    </div>

    <el-alert
      v-if="!store.indicatorEngineEnabled"
      type="warning"
      show-icon
      :closable="false"
      title="技术指标计算总开关当前处于关闭状态，请在「技术指标雷达 → 指标参数配置」中开启后方可生成新提醒。"
    />

    <el-alert
      v-if="store.alertPersistence?.healthStatus === 'DEGRADED' && store.alertPersistence?.warnings?.length"
      type="error"
      show-icon
      :closable="false"
      :title="`通知配置持久化降级警告：${store.alertPersistence.warnings.join('；')}`"
    />

    <el-card shadow="never">
      <template #header>
        <div class="card-hdr">
          <div style="display: flex; align-items: center; gap: 10px; flex-wrap: wrap">
            <span class="card-hdr-title">消息提醒管理中心</span>
            <el-tag v-if="isDirty" type="warning" size="small" effect="dark">有未保存更改</el-tag>
            <el-tag v-else type="success" size="small" effect="plain">配置已同步</el-tag>
            <el-tag
              v-if="store.alertPersistence"
              size="small"
              :type="store.alertPersistence.durableDatabase ? 'success' : 'info'"
              effect="plain"
            >
              {{ store.alertPersistence.durableDatabase ? 'PostgreSQL 持久化' : '本地 YAML 持久化' }}
              <template v-if="store.alertPersistence.lastSavedUtcMs > 0">
                · {{ formatBjt(store.alertPersistence.lastSavedUtcMs) }}
              </template>
            </el-tag>
          </div>
          <div style="display: flex; align-items: center; gap: 10px; flex-wrap: wrap">
            <template v-if="activeTab === 'symbols' || activeTab === 'rules'">
              <el-switch
                v-model="form.enabled"
                active-text="启用消息提醒"
                inactive-text="暂停全部提醒"
              />
              <el-button size="small" :loading="saving" type="primary" @click="saveConfig(false)">
                保存提醒配置
              </el-button>
              <el-button
                size="small"
                type="success"
                plain
                :loading="savingAndSyncing"
                @click="saveConfig(true)"
              >
                保存并立即刷新行情
              </el-button>
            </template>
            <template v-else-if="activeTab === 'custom'">
              <el-button size="small" @click="store.refreshCustomAlerts()">刷新规则</el-button>
              <el-button size="small" type="primary" @click="openCreateCustomRule">+ 新建自定义预警</el-button>
            </template>
          </div>
        </div>
      </template>

      <el-tabs v-model="activeTab">
        <!-- TAB 1: MONITROED SYMBOLS SCOPE -->
        <el-tab-pane :label="`监控品种范围 (${enabledSymbolCount}/${allInstrumentRows.length})`" name="symbols">
          <div class="scope-bar">
            <div class="scope-left">
              <span class="scope-lbl">提醒范围模式：</span>
              <el-radio-group v-model="scopeMode" size="small" @change="onScopeModeChange">
                <el-radio-button value="all">监控全部品种</el-radio-button>
                <el-radio-button value="custom">仅监控指定品种</el-radio-button>
              </el-radio-group>
            </div>

            <div class="scope-actions">
              <el-button size="small" @click="selectAllSymbols">全选</el-button>
              <el-button size="small" @click="selectActiveDataSymbols">仅选当前活跃品种</el-button>
              <el-button size="small" @click="selectByAssetClass('METAL')">仅选贵金属</el-button>
              <el-button size="small" @click="selectByAssetClass('FX_MAJOR')">仅选主流直盘</el-button>
              <el-button size="small" @click="selectByAssetClass('FX_CROSS')">仅选交叉盘</el-button>
              <el-button size="small" type="danger" plain @click="clearSelectedSymbols">清空</el-button>
            </div>
          </div>

          <div class="filter-bar">
            <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap">
              <el-input
                v-model="symSearch"
                size="small"
                placeholder="搜索品种代码 (如 XAUUSD)"
                clearable
                style="width: 210px"
              />
              <el-select v-model="assetFilter" size="small" style="width: 140px">
                <el-option label="全部资产类别" value="ALL" />
                <el-option label="贵金属 (METAL)" value="METAL" />
                <el-option label="主流直盘 (FX_MAJOR)" value="FX_MAJOR" />
                <el-option label="交叉盘 (FX_CROSS)" value="FX_CROSS" />
              </el-select>
              <el-checkbox v-model="onlyEnabledRows">仅看已开启提醒品种</el-checkbox>
            </div>
            <span class="hint-text">
              关闭某品种提醒后，将不再触发站内弹窗、声音提示、桌面通知与 Webhook 推送（K 线图技术指标仍正常计算）
            </span>
          </div>

          <div v-if="scopeMode === 'custom'" class="selected-tags-strip">
            <span class="scope-lbl">当前已选提醒品种：</span>
            <template v-if="form.monitoredSymbols.length > 0">
              <el-tag
                v-for="sym in form.monitoredSymbols"
                :key="sym"
                size="small"
                effect="dark"
                closable
                @close="toggleSymbol(sym, false)"
              >
                {{ sym }}
              </el-tag>
            </template>
            <el-tag v-else size="small" type="danger" effect="plain">
              未选择任何品种（保存前请至少勾选 1 个品种，或关闭右上角总开关）
            </el-tag>
          </div>

          <el-table :data="filteredInstrumentRows" stripe size="small" max-height="490">
            <el-table-column label="开启提醒" width="105" align="center">
              <template #default="{ row }">
                <el-switch
                  :model-value="isRowEnabled(row.symbol)"
                  :disabled="!form.enabled"
                  @change="(val: any) => toggleSymbol(row.symbol, Boolean(val))"
                />
              </template>
            </el-table-column>

            <el-table-column label="品种代码" width="115">
              <template #default="{ row }">
                <b class="mono">{{ row.symbol }}</b>
              </template>
            </el-table-column>

            <el-table-column label="资产类别" width="120">
              <template #default="{ row }">
                <el-tag
                  size="small"
                  effect="plain"
                  :type="row.assetClass === 'METAL' ? 'warning' : (row.assetClass === 'FX_MAJOR' ? 'primary' : 'success')"
                >
                  {{ assetClassLabel(row.assetClass) }}
                </el-tag>
              </template>
            </el-table-column>

            <el-table-column prop="profile" label="品种画像" width="165">
              <template #default="{ row }">
                <span class="mono" style="font-size: 11.5px; color: var(--text-secondary)">{{ row.profile || '—' }}</span>
              </template>
            </el-table-column>

            <el-table-column label="行情数据状态" width="120">
              <template #default="{ row }">
                <el-tag v-if="row.hasLiveData" size="small" type="success" effect="dark">实时监控中</el-tag>
                <el-tag v-else size="small" type="info" effect="plain">未加载数据</el-tag>
              </template>
            </el-table-column>

            <el-table-column label="最近提醒数" width="110" align="center">
              <template #default="{ row }">
                <el-button
                  v-if="row.alertCount > 0"
                  link
                  type="primary"
                  size="small"
                  @click="inspectSymbolAlerts(row.symbol)"
                >
                  {{ row.alertCount }} 条
                  <span v-if="row.highCount > 0" style="color: var(--apple-red); margin-left: 3px">({{ row.highCount }} 高)</span>
                </el-button>
                <span v-else class="hint-text">0</span>
              </template>
            </el-table-column>

            <el-table-column label="最新提醒摘要" min-width="260">
              <template #default="{ row }">
                <div v-if="row.latestAlert" class="latest-brief">
                  <el-tag
                    size="small"
                    effect="dark"
                    :type="row.latestAlert.severity === 'HIGH' ? 'danger' : (row.latestAlert.severity === 'MEDIUM' ? 'warning' : 'info')"
                    style="margin-right: 6px"
                  >
                    {{ row.latestAlert.severity }}
                  </el-tag>
                  <span>{{ row.latestAlert.title }}</span>
                  <span class="mono hint-text" style="margin-left: 8px">
                    {{ formatBjt(row.latestAlert.utcTimestampMs) }} BJT
                  </span>
                </div>
                <span v-else class="hint-text">当前批次暂无触发记录</span>
              </template>
            </el-table-column>

            <el-table-column label="操作" width="145" fixed="right">
              <template #default="{ row }">
                <el-button link type="primary" size="small" @click="inspectSymbolAlerts(row.symbol)">消息</el-button>
                <el-button link type="success" size="small" @click="openChart(row.symbol, 'M15')">看K线</el-button>
              </template>
            </el-table-column>
          </el-table>
        </el-tab-pane>

        <!-- TAB 2: ALERT RULES, TIMEFRAMES & QUIET HOURS -->
        <el-tab-pane label="触发规则与免打扰" name="rules">
          <div class="rules-grid">
            <el-card shadow="never" class="sub-card">
              <template #header><span>浏览器端实时提醒偏好（即时生效并自动记住）</span></template>
              <div class="channel-list">
                <div class="channel-row">
                  <div>
                    <div class="ch-title">站内右上角弹窗提醒</div>
                    <div class="hint-text">检测到已开启品种的新信号时，在页面右上角弹出通知卡片</div>
                  </div>
                  <el-switch v-model="store.alertPopupEnabled" />
                </div>
                <div class="channel-row">
                  <div>
                    <div class="ch-title">提示音播报</div>
                    <div class="hint-text">新信号到达时播放清脆提示音</div>
                  </div>
                  <div style="display: flex; align-items: center; gap: 8px">
                    <el-button size="small" @click="store.playAlertChime(true)">试听</el-button>
                    <el-switch v-model="store.alertSoundEnabled" />
                  </div>
                </div>
                <div class="channel-row">
                  <div>
                    <div class="ch-title">系统桌面通知 (Browser Notification)</div>
                    <div class="hint-text">切出浏览器窗口时仍可在操作系统通知栏接收提醒</div>
                  </div>
                  <el-switch
                    :model-value="store.desktopNotifyEnabled"
                    @change="(v: any) => store.toggleDesktopNotify(Boolean(v))"
                  />
                </div>
              </div>
            </el-card>

            <el-card shadow="never" class="sub-card">
              <template #header><span>监控周期、优先级与防刷屏冷却</span></template>
              <el-form label-position="top" size="small">
                <div class="form-2">
                  <el-form-item label="最低提醒级别">
                    <el-select v-model="form.minSeverity" style="width: 100%">
                      <el-option label="INFO — 接收全部级别 (高/中/一般)" value="INFO" />
                      <el-option label="MEDIUM — 仅中优先级与高优先级" value="MEDIUM" />
                      <el-option label="HIGH — 仅高优先级核心信号" value="HIGH" />
                    </el-select>
                  </el-form-item>
                  <el-form-item label="同规则冷却去重 (秒)">
                    <el-input-number v-model="form.cooldownSec" :min="0" :step="30" style="width: 100%" />
                  </el-form-item>
                </div>
                <el-form-item label="监控周期（空选则监控全部 8 个周期）">
                  <el-checkbox-group v-model="form.monitoredTimeframes" class="tf-checks">
                    <el-checkbox v-for="tf in TFS" :key="tf" :value="tf">{{ tfLabel(tf) }}</el-checkbox>
                  </el-checkbox-group>
                </el-form-item>
              </el-form>
            </el-card>
          </div>

          <el-card shadow="never" class="sub-card" style="margin-top: 12px">
            <template #header><span>技术指标触发规则开关</span></template>
            <div class="rule-switches">
              <el-checkbox v-model="form.enableEmaCross">EMA 金叉 / 死叉</el-checkbox>
              <el-checkbox v-model="form.enableMacdCross">MACD 金叉 / 死叉</el-checkbox>
              <el-checkbox v-model="form.enableRsiExtreme">RSI 超买 / 超卖</el-checkbox>
              <el-checkbox v-model="form.enableKdjCross">KDJ 低位金叉 / 高位死叉</el-checkbox>
              <el-checkbox v-model="form.enableBollBreakout">布林上下轨突破</el-checkbox>
              <el-checkbox v-model="form.enableBollSqueeze">布林带极度收口 (Squeeze)</el-checkbox>
              <el-checkbox v-model="form.enablePocBreakout">VPVR 筹码 POC 突破</el-checkbox>
              <el-checkbox v-model="form.enableVolumeSpike">放量异动预警</el-checkbox>
              <el-checkbox v-model="form.enableAlpharsixResonance">行情状态 + 指标共振</el-checkbox>
              <el-checkbox v-model="form.enableCapitalBomb">⚡ 资金炸弹 / 扫损吸收异动</el-checkbox>
              <el-checkbox v-model="form.enableKeyLevelBreakout">🎯 强共振关键位突破 (KeyLevel)</el-checkbox>
              <el-checkbox v-model="form.enableLiquiditySweep">🌊 流动性扫损假突破反转 (EQH/EQL/PDH/PDL)</el-checkbox>
            </div>
            <div style="margin-top: 12px; display: flex; align-items: center; gap: 12px; flex-wrap: wrap">
              <span class="hint-text">强共振关键位最低强度门槛 (strength):</span>
              <el-input-number v-model="form.keyLevelMinStrength" :min="0" :max="100" size="small" style="width: 110px" />
              <span class="hint-text">默认 4（仅触发多因子叠加的高权重阻力/支撑带）</span>
            </div>
          </el-card>

          <el-card shadow="never" class="sub-card" style="margin-top: 12px">
            <template #header><span>夜间 / 静音免打扰时段（北京时间 UTC+8，仅静默外部 Webhook/Telegram 推送）</span></template>
            <div style="display: flex; align-items: center; gap: 16px; flex-wrap: wrap">
              <el-switch v-model="form.quietHoursEnabled" active-text="开启免打扰" inactive-text="全天候推送" />
              <div style="display: flex; align-items: center; gap: 6px; font-size: 12.5px">
                <span>开始小时</span>
                <el-input-number v-model="form.quietHoursStartBjt" :min="0" :max="23" size="small" :disabled="!form.quietHoursEnabled" style="width: 90px" />
                <span>:00 至 结束小时</span>
                <el-input-number v-model="form.quietHoursEndBjt" :min="0" :max="23" size="small" :disabled="!form.quietHoursEnabled" style="width: 90px" />
                <span>:00 (支持跨午夜如 23→7)</span>
              </div>
              <el-checkbox v-model="form.quietHoursAllowHigh" :disabled="!form.quietHoursEnabled">
                静音期仍放行 HIGH 级核心信号
              </el-checkbox>
            </div>
          </el-card>

          <el-card shadow="never" class="sub-card" style="margin-top: 12px">
            <template #header>
              <div class="card-hdr">
                <span>外部 Webhook 推送通道（单一真源：外部数据源与通道中心）</span>
                <el-button
                  size="small"
                  type="primary"
                  plain
                  @click="router.push({ path: '/external-sources', query: { tab: 'webhooks' } })"
                >
                  去管理 Webhook 通道 →
                </el-button>
              </div>
            </template>
            <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap; margin-bottom: 8px">
              <el-tag :type="form.webhookEnabled ? 'success' : 'info'" size="small" effect="plain">
                基础通道: {{ form.webhookEnabled ? '已启用' : '未启用' }}
              </el-tag>
              <el-tag
                v-for="ch in webhookChannels"
                :key="ch.id"
                size="small"
                :type="ch.enabled ? 'success' : 'info'"
                effect="plain"
              >
                {{ ch.name }} ({{ ch.type || 'WEBHOOK' }} · {{ ch.enabled ? '已启用' : '已停用' }})
              </el-tag>
              <span v-if="webhookChannels.length === 0" class="hint-text">尚未在外部接入中心配置多渠道 Webhook</span>
            </div>
            <div class="hint-text">
              所有外部推送均统一由「系统配置与运维 → 外部数据源与通道 → Webhook 推送通道」维护，并自动遵循监控品种、冷却去重、BJT 免打扰与 HALT 熔断静默红线。
            </div>
          </el-card>
        </el-tab-pane>

        <!-- TAB 3: ALERT MESSAGE LOG -->
        <el-tab-pane :label="`实时提醒消息流 (${filteredAlertLog.length})`" name="history">
          <div class="filter-bar">
            <div style="display: flex; gap: 8px; flex-wrap: wrap; align-items: center">
              <el-select v-model="logSym" size="small" style="width: 120px">
                <el-option label="全部品种" value="ALL" />
                <el-option v-for="s in logSymbolOptions" :key="s" :label="s" :value="s" />
              </el-select>
              <el-select v-model="logTf" size="small" style="width: 110px">
                <el-option label="全部周期" value="ALL" />
                <el-option v-for="tf in TFS" :key="tf" :label="tfLabel(tf)" :value="tf" />
              </el-select>
              <el-select v-model="logSev" size="small" style="width: 110px">
                <el-option label="全部级别" value="ALL" />
                <el-option label="HIGH" value="HIGH" />
                <el-option label="MEDIUM" value="MEDIUM" />
                <el-option label="INFO" value="INFO" />
              </el-select>
              <el-select v-model="logCat" size="small" style="width: 125px">
                <el-option label="全部类型" value="ALL" />
                <el-option label="趋势均线" value="TREND" />
                <el-option label="MACD动能" value="MOMENTUM" />
                <el-option label="超买超卖" value="OSCILLATOR" />
                <el-option label="布林波动" value="VOLATILITY" />
                <el-option label="量价筹码" value="VOLUME" />
                <el-option label="资金炸弹" value="ORDER_FLOW" />
                <el-option label="关键位/扫损" value="KEY_LEVEL" />
                <el-option label="自定义预警" value="CUSTOM_ALERT" />
                <el-option label="状态共振" value="RESONANCE" />
              </el-select>
              <el-input
                v-model="logKeyword"
                size="small"
                placeholder="搜索标题/详情"
                clearable
                style="width: 170px"
              />
              <el-checkbox v-model="logOnlyMonitored">仅显示已开启提醒品种</el-checkbox>
            </div>
            <el-button
              size="small"
              :disabled="store.unreadAlertCount === 0"
              @click="store.markAlertsRead()"
            >
              全部标为已读 ({{ store.unreadAlertCount }})
            </el-button>
          </div>

          <el-table :data="filteredAlertLog" stripe size="small" max-height="480" empty-text="暂无符合条件的提醒消息">
            <el-table-column label="北京时间 (UTC+8)" width="145">
              <template #default="{ row }"><code class="mono">{{ formatBjt(row.utcTimestampMs) }}</code></template>
            </el-table-column>
            <el-table-column label="级别" width="85">
              <template #default="{ row }">
                <el-tag
                  size="small"
                  effect="dark"
                  :type="row.severity === 'HIGH' ? 'danger' : (row.severity === 'MEDIUM' ? 'warning' : 'info')"
                >
                  {{ row.severity }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column label="品种 / 周期" width="125">
              <template #default="{ row }">
                <b>{{ row.symbol }}</b> · {{ tfLabel(row.timeframe) }}
              </template>
            </el-table-column>
            <el-table-column prop="title" label="信号标题" width="185" />
            <el-table-column label="行情共振" width="105">
              <template #default="{ row }">
                <el-tag size="small" :type="row.alpharsixAligned ? 'success' : 'info'" effect="plain">
                  {{ row.alpharsixAligned ? '顺势共振' : row.alpharsixContext }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column prop="message" label="触发详情" min-width="250" />
            <el-table-column label="处理状态" width="95" align="center">
              <template #default="{ row }">
                <el-tag
                  v-if="alertStateOf(row.alertId)?.status === 'ACKNOWLEDGED'"
                  size="small"
                  type="success"
                  effect="plain"
                >已确认</el-tag>
                <el-tag
                  v-else-if="alertStateOf(row.alertId)?.status === 'DISMISSED'"
                  size="small"
                  type="info"
                  effect="plain"
                >已忽略</el-tag>
                <span v-else class="hint-text">待处理</span>
              </template>
            </el-table-column>
            <el-table-column label="操作" width="165" fixed="right">
              <template #default="{ row }">
                <el-button link type="primary" size="small" @click="openChart(row.symbol, row.timeframe)">K线</el-button>
                <el-button
                  v-if="alertStateOf(row.alertId)?.status !== 'ACKNOWLEDGED'"
                  link
                  type="success"
                  size="small"
                  @click="setAlertLifecycle(row.alertId, 'ACKNOWLEDGED')"
                >确认</el-button>
                <el-button
                  v-if="alertStateOf(row.alertId)?.status !== 'DISMISSED'"
                  link
                  type="info"
                  size="small"
                  @click="setAlertLifecycle(row.alertId, 'DISMISSED')"
                >忽略</el-button>
              </template>
            </el-table-column>
          </el-table>
        </el-tab-pane>

        <!-- TAB 4: CUSTOM USER PRICE / CONDITION ALERTS -->
        <el-tab-pane :label="`自定义价位/条件预警 (${store.customAlertRules.length})`" name="custom">
          <div class="filter-bar">
            <span class="hint-text">
              支持价格突破/跌破、8 周期共振分达标、进入特定状态或解除 HALT 熔断预警（也可在 K 线图顶部点击「设置价位预警」一键落点）
            </span>
            <div style="display: flex; gap: 8px">
              <el-button size="small" @click="store.refreshCustomAlerts()">刷新规则</el-button>
              <el-button size="small" type="primary" @click="openCreateCustomRule">+ 新建自定义预警</el-button>
            </div>
          </div>

          <el-table :data="store.customAlertRules" stripe size="small" empty-text="尚未配置自定义预警，点击右上角「+ 新建自定义预警」">
            <el-table-column label="启用" width="75" align="center">
              <template #default="{ row }">
                <el-switch :model-value="Boolean(row.enabled)" size="small" @change="(v: any) => toggleCustomRule(row, Boolean(v))" />
              </template>
            </el-table-column>
            <el-table-column prop="symbol" label="品种" width="95">
              <template #default="{ row }"><b class="mono">{{ row.symbol }}</b></template>
            </el-table-column>
            <el-table-column label="触发条件" min-width="200">
              <template #default="{ row }">
                <el-tag size="small" effect="plain" style="margin-right: 6px">{{ customCondLabel(row.conditionType) }}</el-tag>
                <b class="mono">
                  {{ row.conditionType === 'ALPHARSIX_ENTER' ? row.targetAlpharsix : (row.conditionType === 'HALT_EXIT' ? 'HALT → 恢复' : row.threshold) }}
                </b>
                <span class="hint-text" style="margin-left: 6px">({{ tfLabel(row.timeframe || 'H1') }})</span>
              </template>
            </el-table-column>
            <el-table-column label="模式 / 冷却" width="130">
              <template #default="{ row }">
                <el-tag size="small" :type="row.oneShot ? 'warning' : 'success'" effect="plain">
                  {{ row.oneShot ? '单次触发' : `循环(${row.cooldownSec}s)` }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column label="已触发" width="95" align="center">
              <template #default="{ row }">
                <span class="mono">{{ row.triggerCount || 0 }} 次</span>
              </template>
            </el-table-column>
            <el-table-column prop="note" label="备注" min-width="170" />
            <el-table-column label="操作" width="125" fixed="right">
              <template #default="{ row }">
                <el-button link type="primary" size="small" @click="openEditCustomRule(row)">编辑</el-button>
                <el-button link type="danger" size="small" @click="removeCustomRule(row.id)">删除</el-button>
              </template>
            </el-table-column>
          </el-table>
        </el-tab-pane>

        <!-- TAB 5: ALERT RULE HISTORICAL QUALITY LEADERBOARD -->
        <el-tab-pane label="规则历史胜率榜" name="quality">
          <div v-if="!qualityReport || qualityReport.totalAlertsEvaluated === 0">
            <el-empty description="当前活跃批次尚无已评估的历史提醒统计，请执行一次回测或行情同步后刷新" />
          </div>
          <template v-else>
            <div class="kpi-grid" style="margin-bottom: 12px">
              <div class="kpi-box">
                <div class="kpi-label">已评估方向性信号总数</div>
                <div class="kpi-val">{{ qualityReport.totalAlertsEvaluated }}</div>
                <div class="kpi-sub">前瞻 H 根 Bar 客观胜率与 MFE/MAE 评估</div>
              </div>
              <div class="kpi-box">
                <div class="kpi-label">整体方向胜率</div>
                <div class="kpi-val" :style="{ color: qualityReport.overallWinRate >= 0.52 ? 'var(--apple-green)' : 'var(--apple-orange)' }">
                  {{ (qualityReport.overallWinRate * 100).toFixed(1) }}%
                </div>
                <div class="kpi-sub">全部启用规则综合命中率</div>
              </div>
              <div class="kpi-box">
                <div class="kpi-label">Alpharsix 顺势过滤胜率</div>
                <div class="kpi-val" style="color: var(--apple-green)">
                  {{ (qualityReport.overallAlignedWinRate * 100).toFixed(1) }}%
                </div>
                <div class="kpi-sub">与行情状态同向共振的信号胜率</div>
              </div>
              <div class="kpi-box">
                <div class="kpi-label">逆势 / 未共振信号胜率</div>
                <div class="kpi-val" style="color: var(--text-secondary)">
                  {{ (qualityReport.overallUnalignedWinRate * 100).toFixed(1) }}%
                </div>
                <div class="kpi-sub">
                  过滤增益: {{ ((qualityReport.overallAlignedWinRate - qualityReport.overallUnalignedWinRate) * 100).toFixed(1) }} pp
                </div>
              </div>
            </div>

            <el-table :data="qualityReport.byAlertType || []" stripe size="small" max-height="460">
              <el-table-column prop="alertType" label="规则类型" min-width="210">
                <template #default="{ row }"><code class="mono">{{ row.alertType }}</code></template>
              </el-table-column>
              <el-table-column prop="category" label="分类" width="110" />
              <el-table-column prop="evaluatedCount" label="样本数" width="80" align="center" />
              <el-table-column label="方向胜率" width="95" align="right">
                <template #default="{ row }">
                  <b class="mono" :style="{ color: row.winRate >= 0.55 ? 'var(--apple-green)' : (row.winRate < 0.45 ? 'var(--apple-red)' : 'inherit') }">
                    {{ (row.winRate * 100).toFixed(1) }}%
                  </b>
                </template>
              </el-table-column>
              <el-table-column label="前瞻均收益 (ATR)" width="130" align="right">
                <template #default="{ row }">
                  <span class="mono" :style="{ color: row.avgForwardRetAtr >= 0 ? 'var(--apple-green)' : 'var(--apple-red)' }">
                    {{ row.avgForwardRetAtr >= 0 ? '+' : '' }}{{ row.avgForwardRetAtr.toFixed(3) }}
                  </span>
                </template>
              </el-table-column>
              <el-table-column label="均值 MFE / MAE (ATR)" width="155" align="right">
                <template #default="{ row }">
                  <span class="mono">+{{ row.avgMfeAtr.toFixed(2) }} / -{{ row.avgMaeAtr.toFixed(2) }}</span>
                </template>
              </el-table-column>
              <el-table-column label="顺势胜率 / 过滤增益" width="165" align="right">
                <template #default="{ row }">
                  <span class="mono">
                    {{ row.alignedCount > 0 ? `${(row.alignedWinRate * 100).toFixed(1)}%` : '--' }}
                    <span v-if="row.alignedCount > 0 && row.unalignedCount > 0" :style="{ color: row.alpharsixFilterLift >= 0 ? 'var(--apple-green)' : 'var(--apple-red)' }">
                      ({{ row.alpharsixFilterLift >= 0 ? '+' : '' }}{{ (row.alpharsixFilterLift * 100).toFixed(1) }}pp)
                    </span>
                  </span>
                </template>
              </el-table-column>
              <el-table-column label="评级" width="75" align="center">
                <template #default="{ row }">
                  <el-tag
                    size="small"
                    effect="dark"
                    :type="row.qualityGrade === 'A' ? 'success' : (row.qualityGrade === 'B' ? 'primary' : (row.qualityGrade === 'C' ? 'warning' : (row.qualityGrade === 'D' ? 'danger' : 'info')))"
                  >
                    {{ row.qualityGrade }}
                  </el-tag>
                </template>
              </el-table-column>
            </el-table>
          </template>
        </el-tab-pane>
      </el-tabs>
    </el-card>
    <CustomAlertDialog ref="customAlertDialogRef" @saved="store.refreshCustomAlerts()" />
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, computed, onMounted } from 'vue';
import { useRouter } from 'vue-router';
import { ElMessage } from 'element-plus';
import { useAlpharsixStore } from '@/stores/alpharsixStore';
import { apiRequest, TFS, tfLabel, formatBjt } from '@/api/client';
import { useUrlTab } from '@/composables/useUrlTab';
import CustomAlertDialog from '@/components/CustomAlertDialog.vue';

const router = useRouter();
const store = useAlpharsixStore();

const { activeTab } = useUrlTab(['history', 'custom', 'quality', 'symbols', 'rules'] as const, 'history');
const webhookChannels = ref<any[]>([]);
const customAlertDialogRef = ref<InstanceType<typeof CustomAlertDialog> | null>(null);
const qualityReport = computed(() => store.alertQuality);
const scopeMode = ref<'all' | 'custom'>('all');
const symSearch = ref('');
const assetFilter = ref('ALL');
const onlyEnabledRows = ref(false);

const logSym = ref('ALL');
const logTf = ref('ALL');
const logSev = ref('ALL');
const logCat = ref('ALL');
const logKeyword = ref('');
const logOnlyMonitored = ref(true);

const saving = ref(false);
const savingAndSyncing = ref(false);
const savedSnapshot = ref('');

const form = reactive({
  enabled: true,
  cooldownSec: 300,
  minSeverity: 'INFO',
  monitoredSymbols: [] as string[],
  monitoredTimeframes: ['MICRO', 'M5', 'M15', 'M30', 'H1', 'H4'] as string[],
  enableEmaCross: true,
  enableMacdCross: true,
  enableRsiExtreme: true,
  enableKdjCross: true,
  enableBollBreakout: true,
  enableBollSqueeze: true,
  enablePocBreakout: true,
  enableVolumeSpike: true,
  enableAlpharsixResonance: true,
  enableCapitalBomb: true,
  enableKeyLevelBreakout: true,
  enableLiquiditySweep: true,
  keyLevelMinStrength: 45,
  quietHoursEnabled: false,
  quietHoursStartBjt: 1,
  quietHoursEndBjt: 7,
  quietHoursAllowHigh: true,
  webhookEnabled: false,
  webhookUrl: ''
});

function buildNormalizedPayload() {
  return {
    enabled: form.enabled,
    cooldownSec: Number(form.cooldownSec) || 0,
    minSeverity: form.minSeverity || 'INFO',
    monitoredSymbols: scopeMode.value === 'all' ? [] : [...form.monitoredSymbols],
    monitoredTimeframes: [...form.monitoredTimeframes],
    enableEmaCross: form.enableEmaCross,
    enableMacdCross: form.enableMacdCross,
    enableRsiExtreme: form.enableRsiExtreme,
    enableKdjCross: form.enableKdjCross,
    enableBollBreakout: form.enableBollBreakout,
    enableBollSqueeze: form.enableBollSqueeze,
    enablePocBreakout: form.enablePocBreakout,
    enableVolumeSpike: form.enableVolumeSpike,
    enableAlpharsixResonance: form.enableAlpharsixResonance,
    enableCapitalBomb: form.enableCapitalBomb,
    enableKeyLevelBreakout: form.enableKeyLevelBreakout,
    enableLiquiditySweep: form.enableLiquiditySweep,
    keyLevelMinStrength: Number(form.keyLevelMinStrength ?? 45),
    quietHoursEnabled: form.quietHoursEnabled,
    quietHoursStartBjt: Number(form.quietHoursStartBjt) || 0,
    quietHoursEndBjt: Number(form.quietHoursEndBjt) || 0,
    quietHoursAllowHigh: form.quietHoursAllowHigh,
    webhookEnabled: form.webhookEnabled,
    webhookUrl: (form.webhookUrl || '').trim()
  };
}

const isDirty = computed(() => {
  if (!savedSnapshot.value) return false;
  return JSON.stringify(buildNormalizedPayload()) !== savedSnapshot.value;
});

const allInstrumentRows = computed(() => {
  const bySym = new Map<string, any>();
  for (const inst of store.instruments) {
    if (!inst?.symbol) continue;
    const sym = String(inst.symbol).toUpperCase();
    bySym.set(sym, {
      symbol: sym,
      assetClass: inst.assetClass || 'FX_MAJOR',
      profile: inst.profile || ''
    });
  }
  const extraSyms = [...store.activeSymbols, ...form.monitoredSymbols];
  for (const raw of extraSyms) {
    const sym = String(raw || '').toUpperCase();
    if (sym && !bySym.has(sym)) {
      bySym.set(sym, { symbol: sym, assetClass: 'FX_MAJOR', profile: '' });
    }
  }

  const activeSet = new Set(store.activeSymbols.map((s) => s.toUpperCase()));
  const alertsBySym = new Map<string, any[]>();
  for (const a of store.liveAlerts) {
    const sym = String(a?.symbol || '').toUpperCase();
    if (!sym) continue;
    if (!alertsBySym.has(sym)) alertsBySym.set(sym, []);
    alertsBySym.get(sym)!.push(a);
  }

  return Array.from(bySym.values()).map((base) => {
    const symAlerts = alertsBySym.get(base.symbol) || [];
    const sorted = [...symAlerts].sort((a, b) => (b.utcTimestampMs || 0) - (a.utcTimestampMs || 0));
    return {
      ...base,
      hasLiveData: activeSet.has(base.symbol),
      alertCount: symAlerts.length,
      highCount: symAlerts.filter((x) => x.severity === 'HIGH').length,
      latestAlert: sorted[0] || null
    };
  });
});

const enabledSymbolCount = computed(() => {
  if (!form.enabled) return 0;
  if (scopeMode.value === 'all') return allInstrumentRows.value.length;
  return form.monitoredSymbols.length;
});

const activeHighCount = computed(() =>
  store.activeLiveAlerts.filter((a) => a.severity === 'HIGH').length
);

const filteredInstrumentRows = computed(() => {
  const kw = symSearch.value.trim().toUpperCase();
  return allInstrumentRows.value.filter((row) => {
    if (kw && !row.symbol.includes(kw)) return false;
    if (assetFilter.value !== 'ALL' && row.assetClass !== assetFilter.value) return false;
    if (onlyEnabledRows.value && !isRowEnabled(row.symbol)) return false;
    return true;
  });
});

const logSymbolOptions = computed(() => {
  const set = new Set<string>();
  allInstrumentRows.value.forEach((r) => set.add(r.symbol));
  store.liveAlerts.forEach((a) => {
    if (a?.symbol) set.add(String(a.symbol).toUpperCase());
  });
  return Array.from(set);
});

const filteredAlertLog = computed(() => {
  const source = logOnlyMonitored.value ? store.activeLiveAlerts : store.liveAlerts;
  const kw = logKeyword.value.trim().toLowerCase();
  return source.filter((a) => {
    if (logSym.value !== 'ALL' && a.symbol !== logSym.value) return false;
    if (logTf.value !== 'ALL' && a.timeframe !== logTf.value) return false;
    if (logSev.value !== 'ALL' && a.severity !== logSev.value) return false;
    if (logCat.value !== 'ALL' && a.category !== logCat.value) return false;
    if (kw) {
      const hay = `${a.title || ''} ${a.message || ''} ${a.symbol || ''}`.toLowerCase();
      if (!hay.includes(kw)) return false;
    }
    return true;
  });
});

function isRowEnabled(symbol: string): boolean {
  if (scopeMode.value === 'all') return true;
  return form.monitoredSymbols.includes(symbol);
}

function toggleSymbol(symbol: string, enabled: boolean) {
  const sym = symbol.toUpperCase();
  if (scopeMode.value === 'all') {
    if (!enabled) {
      // Transition seamlessly from "all" to "custom" with every other symbol selected
      scopeMode.value = 'custom';
      form.monitoredSymbols = allInstrumentRows.value
        .map((r) => r.symbol)
        .filter((s) => s !== sym);
    }
    return;
  }
  const idx = form.monitoredSymbols.indexOf(sym);
  if (enabled && idx === -1) {
    form.monitoredSymbols.push(sym);
  } else if (!enabled && idx !== -1) {
    form.monitoredSymbols.splice(idx, 1);
  }
}

function onScopeModeChange(mode: any) {
  if (mode === 'all') {
    form.monitoredSymbols = [];
  } else if (form.monitoredSymbols.length === 0) {
    // Default custom selection to currently active data symbols (or all instruments)
    form.monitoredSymbols = store.activeSymbols.length > 0
      ? [...store.activeSymbols]
      : allInstrumentRows.value.map((r) => r.symbol);
  }
}

function selectAllSymbols() {
  scopeMode.value = 'all';
  form.monitoredSymbols = [];
}

function selectActiveDataSymbols() {
  const syms = store.activeSymbols.length > 0
    ? store.activeSymbols.map((s) => s.toUpperCase())
    : allInstrumentRows.value.map((r) => r.symbol);
  scopeMode.value = 'custom';
  form.monitoredSymbols = [...new Set(syms)];
}

function selectByAssetClass(assetClass: string) {
  const matched = allInstrumentRows.value
    .filter((r) => r.assetClass === assetClass)
    .map((r) => r.symbol);
  scopeMode.value = 'custom';
  form.monitoredSymbols = matched;
}

function clearSelectedSymbols() {
  scopeMode.value = 'custom';
  form.monitoredSymbols = [];
}

function assetClassLabel(ac: string) {
  if (ac === 'METAL') return '贵金属';
  if (ac === 'FX_MAJOR') return '主流直盘';
  if (ac === 'FX_CROSS') return '交叉盘';
  return ac || '其他';
}

function severityLabel(sev: string) {
  if (sev === 'HIGH') return '仅高优先级 (HIGH)';
  if (sev === 'MEDIUM') return '中及以上 (MEDIUM+)';
  return '全部级别 (INFO+)';
}

function inspectSymbolAlerts(symbol: string) {
  logSym.value = symbol;
  if (!store.isSymbolAlertEnabled(symbol)) {
    logOnlyMonitored.value = false;
  }
  activeTab.value = 'history';
}

function openChart(sym: string, tf: string) {
  store.selectedChartSymbol = sym;
  store.selectedChartTf = tf;
  router.push('/chart');
}

function hydrateForm(alerts: any) {
  if (!alerts) return;
  form.enabled = alerts.enabled !== false;
  form.cooldownSec = typeof alerts.cooldownSec === 'number' ? alerts.cooldownSec : 300;
  form.minSeverity = alerts.minSeverity || 'INFO';
  form.monitoredSymbols = Array.isArray(alerts.monitoredSymbols)
    ? alerts.monitoredSymbols.map((s: string) => String(s).toUpperCase())
    : [];
  form.monitoredTimeframes = Array.isArray(alerts.monitoredTimeframes)
    ? [...alerts.monitoredTimeframes]
    : ['MICRO', 'M5', 'M15', 'M30', 'H1', 'H4'];
  form.enableEmaCross = alerts.enableEmaCross !== false;
  form.enableMacdCross = alerts.enableMacdCross !== false;
  form.enableRsiExtreme = alerts.enableRsiExtreme !== false;
  form.enableKdjCross = alerts.enableKdjCross !== false;
  form.enableBollBreakout = alerts.enableBollBreakout !== false;
  form.enableBollSqueeze = alerts.enableBollSqueeze !== false;
  form.enablePocBreakout = alerts.enablePocBreakout !== false;
  form.enableVolumeSpike = alerts.enableVolumeSpike !== false;
  form.enableAlpharsixResonance = alerts.enableAlpharsixResonance !== false;
  form.enableCapitalBomb = alerts.enableCapitalBomb !== false;
  form.enableKeyLevelBreakout = alerts.enableKeyLevelBreakout !== false;
  form.enableLiquiditySweep = alerts.enableLiquiditySweep !== false;
  form.keyLevelMinStrength = typeof alerts.keyLevelMinStrength === 'number' ? alerts.keyLevelMinStrength : 45;
  form.quietHoursEnabled = Boolean(alerts.quietHoursEnabled);
  form.quietHoursStartBjt = typeof alerts.quietHoursStartBjt === 'number' ? alerts.quietHoursStartBjt : 1;
  form.quietHoursEndBjt = typeof alerts.quietHoursEndBjt === 'number' ? alerts.quietHoursEndBjt : 7;
  form.quietHoursAllowHigh = alerts.quietHoursAllowHigh !== false;
  form.webhookEnabled = Boolean(alerts.webhookEnabled);
  form.webhookUrl = alerts.webhookUrl || '';

  scopeMode.value = form.monitoredSymbols.length === 0 ? 'all' : 'custom';
  savedSnapshot.value = JSON.stringify(buildNormalizedPayload());
}

async function loadAlertConfig() {
  try {
    await store.refreshAlertConfig();
    if (store.alertConfig) {
      hydrateForm(store.alertConfig);
    } else {
      savedSnapshot.value = JSON.stringify(buildNormalizedPayload());
    }
  } catch {
    savedSnapshot.value = JSON.stringify(buildNormalizedPayload());
  }
}

async function saveConfig(andSync: boolean) {
  if (form.enabled && scopeMode.value === 'custom' && form.monitoredSymbols.length === 0) {
    ElMessage.warning('指定品种模式下请至少勾选 1 个提醒品种；如需暂停全部提醒，请关闭右上角「启用消息提醒」总开关');
    return;
  }
  if (andSync) savingAndSyncing.value = true;
  else saving.value = true;

  try {
    const payload = buildNormalizedPayload();
    const res = await store.saveAlertConfig(payload);
    hydrateForm(res.alerts || payload);
    const symSummary = payload.monitoredSymbols.length === 0
      ? '全部品种'
      : `${payload.monitoredSymbols.length} 个指定品种 (${payload.monitoredSymbols.join(', ')})`;
    ElMessage.success(`消息提醒配置已保存：${payload.enabled ? symSummary : '已暂停全部提醒'}`);
    if (andSync) {
      await store.syncFreeApiNow();
    }
  } catch (e: any) {
    ElMessage.error(`保存失败: ${e.message}`);
  } finally {
    saving.value = false;
    savingAndSyncing.value = false;
  }
}

async function loadWebhookChannelsSummary() {
  try {
    const res = await apiRequest('/external-sources/overview');
    webhookChannels.value = Array.isArray(res?.webhooks?.channels) ? res.webhooks.channels : [];
  } catch {
    webhookChannels.value = [];
  }
}

function alertStateOf(alertId: string) {
  return alertId ? store.alertStates?.[alertId] : null;
}

async function setAlertLifecycle(alertId: string, status: 'ACKNOWLEDGED' | 'DISMISSED') {
  try {
    await store.ackAlerts([alertId], status);
    ElMessage.success(status === 'ACKNOWLEDGED' ? '已确认该条提醒' : '已忽略该条提醒');
  } catch (e: any) {
    ElMessage.error(e.message || '状态更新失败');
  }
}

function customCondLabel(type: string) {
  const map: Record<string, string> = {
    PRICE_ABOVE: '价格上破',
    PRICE_BELOW: '价格跌破',
    ALIGNMENT_ABOVE: '多头共振达标',
    ALIGNMENT_BELOW: '空头共振达标',
    ALPHARSIX_ENTER: '进入指定状态',
    HALT_EXIT: '解除熔断'
  };
  return map[type] || type;
}

function openCreateCustomRule() {
  customAlertDialogRef.value?.open({});
}

function openEditCustomRule(row: any) {
  customAlertDialogRef.value?.open(row);
}

async function toggleCustomRule(row: any, enabled: boolean) {
  try {
    await apiRequest(`/alerts/custom/${encodeURIComponent(row.id)}`, 'PUT', { ...row, enabled });
    await store.refreshCustomAlerts();
  } catch (e: any) {
    ElMessage.error(e.message || '切换失败');
  }
}

async function removeCustomRule(id: string) {
  try {
    await apiRequest(`/alerts/custom/${encodeURIComponent(id)}`, 'DELETE');
    ElMessage.success('自定义预警规则已删除');
    await store.refreshCustomAlerts();
  } catch (e: any) {
    ElMessage.error(e.message || '删除失败');
  }
}

onMounted(async () => {
  if (store.instruments.length === 0) {
    await store.refreshInstruments();
  }
  await Promise.all([loadAlertConfig(), store.refreshCustomAlerts(), loadWebhookChannelsSummary()]);
});
</script>

<style scoped>
.scope-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
  padding: 11px 14px;
  background: var(--bg-subtle);
  border: 1px solid var(--border-hairline);
  border-radius: 11px;
  margin-bottom: 12px;
}
.scope-left { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.scope-actions { display: flex; gap: 6px; flex-wrap: wrap; }
.scope-lbl { font-size: 12.5px; color: var(--text-primary); font-weight: 600; }

.filter-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  margin-bottom: 12px;
  flex-wrap: wrap;
}
.hint-text { font-size: 12px; color: var(--text-tertiary); }

.selected-tags-strip {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
  margin-bottom: 12px;
  padding: 9px 12px;
  background: var(--tint-blue);
  border: 1px dashed var(--tint-blue-border);
  border-radius: 10px;
}

.latest-brief { display: flex; align-items: center; flex-wrap: wrap; font-size: 12px; }

.rules-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(420px, 1fr));
  gap: 12px;
}
.sub-card { background: var(--bg-subtle) !important; }
.channel-list { display: flex; flex-direction: column; gap: 12px; }
.channel-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding-bottom: 10px;
  border-bottom: 1px solid var(--border-hairline);
}
.channel-row:last-child { padding-bottom: 0; border-bottom: none; }
.ch-title { font-size: 13px; font-weight: 600; color: var(--text-primary); margin-bottom: 2px; }

.form-2 { display: grid; grid-template-columns: 1fr 1fr; gap: 12px; }
.tf-checks { display: flex; flex-wrap: wrap; gap: 10px; }
.rule-switches { display: grid; grid-template-columns: repeat(auto-fit, minmax(210px, 1fr)); gap: 10px; }
.webhook-form { display: flex; gap: 14px; align-items: flex-start; flex-wrap: wrap; }
</style>
