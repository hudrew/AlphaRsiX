<template>
  <div class="page-section">
    <!-- TOP UNIFIED HEALTH BANNER -->
    <el-card shadow="never" class="hub-banner">
      <div class="hub-banner-top">
        <div>
          <div class="hub-title">外部接口与数据源统一控制中心</div>
          <div class="hub-sub">
            集中管理 K 线行情、跨资产宏观、财经日历、AI 大模型、多通道 Webhook 及全局出网代理 ·
            敏感密钥物理隔离存储于 <code class="mono">external-secrets.local.yaml</code>
          </div>
        </div>
        <div style="display: flex; gap: 8px; flex-wrap: wrap">
          <el-button size="small" @click="loadOverview">刷新全量状态</el-button>
          <el-button
            size="small"
            type="primary"
            :loading="fullChecking"
            @click="runFullCheck"
          >
            一键全链路连通自检
          </el-button>
        </div>
      </div>

      <div class="domain-cards">
        <div class="domain-card" :class="{ active: activeTab === 'kline' }" @click="activeTab = 'kline'">
          <div class="dc-hdr">
            <span class="dc-dot" :class="dotClass(overview?.kline?.activeSource?.status)" />
            <span class="dc-name">K 线实时行情源</span>
            <el-tag v-if="overview?.kline?.autoSwitchEnabled" size="small" type="primary" effect="plain">自动切</el-tag>
          </div>
          <div class="dc-val">{{ overview?.kline?.activeSource?.name || '--' }}</div>
          <div class="dc-meta mono">
            {{ healthText(overview?.kline?.activeSource?.status) }}
            <span v-if="overview?.kline?.activeSource?.latencyMs != null"> · {{ overview.kline.activeSource.latencyMs }}ms</span>
          </div>
        </div>

        <div class="domain-card" :class="{ active: activeTab === 'macro' }" @click="activeTab = 'macro'">
          <div class="dc-hdr">
            <span class="dc-dot" :class="dotClass(activeMacroSource?.health?.status)" />
            <span class="dc-name">跨资产宏观风向源</span>
            <el-tag v-if="overview?.macro?.autoSwitchEnabled" size="small" type="primary" effect="plain">自动切</el-tag>
          </div>
          <div class="dc-val">{{ activeMacroSource?.name || '--' }}</div>
          <div class="dc-meta mono">
            TTL {{ overview?.macro?.cacheTtlSec ?? 180 }}s · {{ macroSources.length }} 个源
          </div>
        </div>

        <div class="domain-card" :class="{ active: activeTab === 'calendar' }" @click="activeTab = 'calendar'">
          <div class="dc-hdr">
            <span class="dc-dot" :class="dotClass(activeCalendarSource?.health?.status)" />
            <span class="dc-name">财经日历外部源</span>
            <el-tag v-if="overview?.calendar?.autoSwitchEnabled" size="small" type="primary" effect="plain">自动切</el-tag>
          </div>
          <div class="dc-val">{{ activeCalendarSource?.name || '--' }}</div>
          <div class="dc-meta mono">
            {{ overview?.calendar?.fallbackToSeedOnFailure ? '失败自动模板兜底' : '仅远程同步' }} · {{ calendarSources.length }} 个源
          </div>
        </div>

        <div class="domain-card" :class="{ active: activeTab === 'ai' }" @click="activeTab = 'ai'">
          <div class="dc-hdr">
            <span class="dc-dot" :class="overview?.ai?.mode === 'off' ? 'dot-DISABLED' : 'dot-HEALTHY'" />
            <span class="dc-name">AI 大模型推理接口</span>
            <el-tag size="small" effect="dark" :type="overview?.ai?.mode === 'live' ? 'success' : 'info'">
              {{ overview?.ai?.mode || 'mock' }}
            </el-tag>
          </div>
          <div class="dc-val">{{ overview?.ai?.activeModelId || '--' }}</div>
          <div class="dc-meta mono">
            备选: {{ overview?.ai?.fallbackModelId || '未设置' }} · {{ aiModels.length }} 个档案
          </div>
        </div>

        <div class="domain-card" :class="{ active: activeTab === 'webhooks' }" @click="activeTab = 'webhooks'">
          <div class="dc-hdr">
            <span class="dc-dot" :class="enabledWebhookCount > 0 ? 'dot-HEALTHY' : 'dot-UNKNOWN'" />
            <span class="dc-name">Webhook & 出网代理</span>
            <el-tag size="small" effect="plain" type="info">{{ overview?.proxy?.mode || 'ENV' }}</el-tag>
          </div>
          <div class="dc-val">{{ enabledWebhookCount }} / {{ webhookChannels.length }} 通道启用</div>
          <div class="dc-meta mono">
            代理: {{ overview?.proxy?.effectiveProxyUrl || 'DIRECT 直连' }}
          </div>
        </div>
      </div>

      <div v-if="lastFullCheck" class="check-bar mono">
        最近全链路自检 ({{ formatBjt(lastFullCheck.checkedAtUtcMs) }} BJT · 耗时 {{ lastFullCheck.elapsedMs }}ms)：
        K线 {{ lastFullCheck.kline?.healthyCount }}/{{ lastFullCheck.kline?.checkedCount }} ·
        宏观 {{ lastFullCheck.macro?.healthyCount }}/{{ lastFullCheck.macro?.checkedCount }} ·
        日历 {{ lastFullCheck.calendar?.healthyCount }}/{{ lastFullCheck.calendar?.checkedCount }} ·
        代理 {{ lastFullCheck.proxy?.ok ? `正常(${lastFullCheck.proxy.latencyMs}ms)` : `异常(${lastFullCheck.proxy?.message})` }} ·
        AI {{ lastFullCheck.ai?.ok ? '就绪' : '异常' }}
      </div>
    </el-card>

    <!-- 6-DOMAIN UNIFIED TABS -->
    <el-tabs v-model="activeTab" type="border-card" class="hub-tabs">
      <!-- TAB 1: K-LINE DATA SOURCES -->
      <el-tab-pane label="K 线行情数据源" name="kline">
        <KlineSourcesTab />
      </el-tab-pane>

      <!-- TAB 2: MACRO FACTOR SOURCES -->
      <el-tab-pane label="跨资产宏观风向源" name="macro">
        <div class="tab-body">
          <div class="toolbar-row">
            <div class="toolbar-left">
              <el-switch
                v-model="macroPolicy.autoSwitchEnabled"
                size="small"
                active-text="异常自动切换"
                inactive-text="仅手动切换"
              />
              <span class="lbl">缓存 TTL (秒)</span>
              <el-input-number v-model="macroPolicy.cacheTtlSec" :min="15" :max="3600" :step="15" size="small" style="width: 110px" />
              <el-button size="small" type="primary" :loading="savingMacroPolicy" @click="saveMacroPolicy">保存策略</el-button>
            </div>
            <div class="toolbar-right">
              <el-button size="small" type="success" plain :loading="refreshingMacro" @click="refreshMacroNow">立即刷新宏观因子</el-button>
              <el-button size="small" type="primary" @click="openMacroDialog(null)">+ 新增宏观源</el-button>
            </div>
          </div>

          <el-table :data="macroSources" stripe size="small" row-key="id">
            <el-table-column label="优先级" width="74" align="center">
              <template #default="{ row }"><el-tag size="small" effect="dark" class="mono">P{{ row.priority }}</el-tag></template>
            </el-table-column>
            <el-table-column label="数据源名称 / ID" min-width="210">
              <template #default="{ row }">
                <div style="display: flex; align-items: center; gap: 6px">
                  <b>{{ row.name }}</b>
                  <el-tag v-if="row.active" size="small" type="success" effect="dark">当前活跃</el-tag>
                </div>
                <div class="sub-mono mono">{{ row.id }} · {{ row.type }}</div>
                <div v-if="row.description" class="sub-desc">{{ row.description }}</div>
              </template>
            </el-table-column>
            <el-table-column label="接口地址 / 密钥" min-width="210">
              <template #default="{ row }">
                <div class="mono" style="font-size: 11.5px">{{ row.baseUrl }}</div>
                <div class="sub-desc">
                  <el-tag v-if="row.apiKeyConfigured" size="small" type="success" effect="plain">Key: {{ row.maskedApiKey }}</el-tag>
                  <span v-else>免 Key · 超时 {{ row.timeoutSec }}s</span>
                </div>
              </template>
            </el-table-column>
            <el-table-column label="健康状态" width="180">
              <template #default="{ row }">
                <el-tag size="small" effect="dark" :type="healthTagType(row.health?.status)">
                  {{ healthText(row.health?.status) }}
                </el-tag>
                <span v-if="row.health?.latencyMs != null" class="mono" style="margin-left: 6px; font-size: 11.5px">
                  {{ row.health.latencyMs }}ms
                </span>
                <div v-if="row.health?.message" class="sub-desc ellipsis" :title="row.health.message">
                  {{ row.health.message }}
                </div>
              </template>
            </el-table-column>
            <el-table-column label="启用" width="68" align="center">
              <template #default="{ row }">
                <el-switch :model-value="row.enabled" size="small" @change="(v: any) => toggleMacroEnabled(row, Boolean(v))" />
              </template>
            </el-table-column>
            <el-table-column label="操作" width="245" fixed="right">
              <template #default="{ row }">
                <div style="display: flex; gap: 6px">
                  <el-button v-if="!row.active" size="small" type="primary" :disabled="!row.enabled" @click="switchMacro(row.id)">实时切换</el-button>
                  <el-tag v-else size="small" type="success" effect="plain">使用中</el-tag>
                  <el-button size="small" :loading="probingKey === `macro:${row.id}`" @click="probeMacro(row.id)">探测</el-button>
                  <el-button size="small" @click="openMacroDialog(row)">编辑</el-button>
                  <el-button size="small" type="danger" plain :disabled="row.active || macroSources.length <= 1" @click="deleteMacro(row)">删除</el-button>
                </div>
              </template>
            </el-table-column>
          </el-table>
        </div>
      </el-tab-pane>

      <!-- TAB 3: ECONOMIC CALENDAR SOURCES -->
      <el-tab-pane label="财经日历数据源" name="calendar">
        <div class="tab-body">
          <div class="toolbar-row">
            <div class="toolbar-left">
              <el-switch
                v-model="calendarPolicy.autoSwitchEnabled"
                size="small"
                active-text="异常自动切换"
                inactive-text="仅手动切换"
              />
              <el-switch
                v-model="calendarPolicy.fallbackToSeedOnFailure"
                size="small"
                active-text="失败降级标准模板"
                inactive-text="不自动填充"
              />
              <el-button size="small" type="primary" :loading="savingCalPolicy" @click="saveCalendarPolicy">保存策略</el-button>
            </div>
            <div class="toolbar-right">
              <el-button size="small" type="success" plain :loading="syncingCal" @click="syncCalendarNow">立即同步日历</el-button>
              <el-button size="small" type="primary" @click="openCalDialog(null)">+ 新增日历源</el-button>
            </div>
          </div>

          <el-table :data="calendarSources" stripe size="small" row-key="id">
            <el-table-column label="优先级" width="74" align="center">
              <template #default="{ row }"><el-tag size="small" effect="dark" class="mono">P{{ row.priority }}</el-tag></template>
            </el-table-column>
            <el-table-column label="日历源名称 / ID" min-width="200">
              <template #default="{ row }">
                <div style="display: flex; align-items: center; gap: 6px">
                  <b>{{ row.name }}</b>
                  <el-tag v-if="row.active" size="small" type="success" effect="dark">当前活跃</el-tag>
                </div>
                <div class="sub-mono mono">{{ row.id }} · {{ row.type }}</div>
                <div v-if="row.description" class="sub-desc">{{ row.description }}</div>
              </template>
            </el-table-column>
            <el-table-column label="Feed URL 列表" min-width="240">
              <template #default="{ row }">
                <div v-for="(u, i) in row.urls" :key="i" class="mono" style="font-size: 11px; color: var(--text-secondary); word-break: break-all">{{ u }}</div>
              </template>
            </el-table-column>
            <el-table-column label="健康状态" width="180">
              <template #default="{ row }">
                <el-tag size="small" effect="dark" :type="healthTagType(row.health?.status)">
                  {{ healthText(row.health?.status) }}
                </el-tag>
                <span v-if="row.health?.latencyMs != null" class="mono" style="margin-left: 6px; font-size: 11.5px">
                  {{ row.health.latencyMs }}ms
                </span>
                <div v-if="row.health?.message" class="sub-desc ellipsis" :title="row.health.message">
                  {{ row.health.message }}
                </div>
              </template>
            </el-table-column>
            <el-table-column label="启用" width="68" align="center">
              <template #default="{ row }">
                <el-switch :model-value="row.enabled" size="small" @change="(v: any) => toggleCalEnabled(row, Boolean(v))" />
              </template>
            </el-table-column>
            <el-table-column label="操作" width="245" fixed="right">
              <template #default="{ row }">
                <div style="display: flex; gap: 6px">
                  <el-button v-if="!row.active" size="small" type="primary" :disabled="!row.enabled" @click="switchCalendar(row.id)">实时切换</el-button>
                  <el-tag v-else size="small" type="success" effect="plain">使用中</el-tag>
                  <el-button size="small" :loading="probingKey === `cal:${row.id}`" @click="probeCalendar(row.id)">探测</el-button>
                  <el-button size="small" @click="openCalDialog(row)">编辑</el-button>
                  <el-button size="small" type="danger" plain :disabled="row.active || calendarSources.length <= 1" @click="deleteCalendar(row)">删除</el-button>
                </div>
              </template>
            </el-table-column>
          </el-table>
        </div>
      </el-tab-pane>

      <!-- TAB 4: AI LLM ENDPOINTS QUICK CONTROL -->
      <el-tab-pane label="AI 大模型接口" name="ai">
        <div class="tab-body">
          <div class="toolbar-row">
            <div class="toolbar-left">
              <span class="lbl">运行模式</span>
              <el-select v-model="aiQuick.mode" size="small" style="width: 115px">
                <el-option v-for="m in ['mock', 'live', 'cache-only', 'off']" :key="m" :label="m" :value="m" />
              </el-select>
              <span class="lbl">主力模型</span>
              <el-select v-model="aiQuick.activeModelId" size="small" style="width: 190px">
                <el-option v-for="m in aiModels" :key="m.id" :label="`${m.name} (${m.id})`" :value="m.id" />
              </el-select>
              <span class="lbl">降级备选</span>
              <el-select v-model="aiQuick.fallbackModelId" size="small" clearable placeholder="无" style="width: 175px">
                <el-option v-for="m in aiModels" :key="m.id" :label="m.name" :value="m.id" />
              </el-select>
              <el-button size="small" type="primary" :loading="savingAiQuick" @click="saveAiQuick">应用切换</el-button>
            </div>
            <div class="toolbar-right">
              <el-button size="small" plain @click="router.push('/ai-center')">完整模型与密钥配置 →</el-button>
            </div>
          </div>

          <el-table :data="aiModels" stripe size="small" row-key="id">
            <el-table-column label="模型档案" min-width="210">
              <template #default="{ row }">
                <div style="display: flex; align-items: center; gap: 6px">
                  <b>{{ row.name }}</b>
                  <el-tag v-if="row.active" size="small" type="success" effect="dark">主力</el-tag>
                  <el-tag v-if="row.fallback" size="small" type="warning" effect="dark">降级备选</el-tag>
                </div>
                <div class="sub-mono mono">{{ row.id }} · {{ row.modelName }}</div>
              </template>
            </el-table-column>
            <el-table-column label="协议 / 厂商" width="155">
              <template #default="{ row }">
                <el-tag size="small" effect="plain">{{ row.protocol }}</el-tag>
                <span class="sub-mono" style="margin-left: 6px">{{ row.vendor }}</span>
              </template>
            </el-table-column>
            <el-table-column label="Endpoint URL" min-width="220">
              <template #default="{ row }"><code class="mono" style="font-size: 11px">{{ row.baseUrl }}</code></template>
            </el-table-column>
            <el-table-column label="凭证状态" width="150">
              <template #default="{ row }">
                <el-tag size="small" :type="row.apiKeyConfigured ? 'success' : 'warning'" effect="plain">
                  {{ row.protocol === 'OLLAMA' ? '本地免 Key' : (row.apiKeyConfigured ? `已配置 (${row.maskedApiKey})` : `缺 ${row.apiKeyEnv || 'Key'}`) }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column label="操作" width="190" fixed="right">
              <template #default="{ row }">
                <div style="display: flex; gap: 6px">
                  <el-button v-if="!row.active" size="small" type="primary" @click="quickSelectAiModel(row.id)">设为主力</el-button>
                  <el-button size="small" :loading="probingKey === `ai:${row.id}`" @click="probeAiModel(row.id)">连通测试</el-button>
                </div>
              </template>
            </el-table-column>
          </el-table>
        </div>
      </el-tab-pane>

      <!-- TAB 5: MULTI-CHANNEL WEBHOOKS -->
      <el-tab-pane label="Webhook 推送通道" name="webhooks">
        <div class="tab-body">
          <el-alert
            v-if="overview?.notificationPersistence?.healthStatus === 'DEGRADED' && overview?.notificationPersistence?.warnings?.length"
            type="error"
            show-icon
            :closable="false"
            style="margin-bottom: 10px"
            :title="`通知配置持久化降级警告：${overview.notificationPersistence.warnings.join('；')}`"
          />
          <div class="toolbar-row">
            <div class="toolbar-left">
              <el-switch
                :model-value="Boolean(overview?.webhooks?.notifyOnDataSourceFailover)"
                size="small"
                active-text="数据源自动故障切换时推送 Webhook 告警"
                inactive-text="关闭数据源切换告警推送"
                @change="(v: any) => toggleFailoverWebhook(Boolean(v))"
              />
              <el-tag
                v-if="overview?.notificationPersistence"
                size="small"
                :type="overview.notificationPersistence.durableDatabase ? 'success' : 'info'"
                effect="plain"
              >
                {{ overview.notificationPersistence.durableDatabase ? 'PostgreSQL 加密持久化' : '本地 YAML 持久化' }}
              </el-tag>
            </div>
            <div class="toolbar-right">
              <el-button size="small" type="primary" @click="openWebhookDialog(null)">+ 新增 Webhook 通道</el-button>
            </div>
          </div>

          <el-table :data="webhookChannels" stripe size="small" row-key="id">
            <el-table-column label="通道名称 / ID" min-width="200">
              <template #default="{ row }">
                <div><b>{{ row.name }}</b></div>
                <div class="sub-mono mono">{{ row.id }}</div>
                <div v-if="row.description" class="sub-desc">{{ row.description }}</div>
              </template>
            </el-table-column>
            <el-table-column label="平台" width="105">
              <template #default="{ row }"><el-tag size="small" effect="plain">{{ row.provider }}</el-tag></template>
            </el-table-column>
            <el-table-column label="Webhook 地址 / 签名" min-width="220">
              <template #default="{ row }">
                <div class="mono" style="font-size: 11px; color: var(--text-secondary); word-break: break-all">
                  {{ row.url || (row.urlEnv ? `环境变量: ${row.urlEnv}` : '(未配置 URL)') }}
                </div>
                <div class="sub-desc">
                  <el-tag v-if="row.secretConfigured" size="small" type="success" effect="plain">加签 Secret: {{ row.maskedSecret }}</el-tag>
                  <span v-else>未配置加签 Secret</span>
                </div>
              </template>
            </el-table-column>
            <el-table-column label="订阅事件" width="210">
              <template #default="{ row }">
                <div style="display: flex; gap: 4px; flex-wrap: wrap">
                  <el-tag v-if="row.notifyAlerts" size="small" type="primary" effect="dark">指标提醒</el-tag>
                  <el-tag v-if="row.notifyBriefings" size="small" type="success" effect="dark">三盘前瞻</el-tag>
                  <el-tag v-if="row.notifyFailover" size="small" type="warning" effect="dark">切源故障</el-tag>
                </div>
              </template>
            </el-table-column>
            <el-table-column label="状态" width="140">
              <template #default="{ row }">
                <el-tag size="small" effect="dark" :type="healthTagType(row.health?.status)">
                  {{ healthText(row.health?.status) }}
                </el-tag>
                <div v-if="row.health?.message" class="sub-desc ellipsis">{{ row.health.message }}</div>
              </template>
            </el-table-column>
            <el-table-column label="启用" width="68" align="center">
              <template #default="{ row }">
                <el-switch :model-value="row.enabled" size="small" @change="(v: any) => toggleWebhookEnabled(row, Boolean(v))" />
              </template>
            </el-table-column>
            <el-table-column label="操作" width="210" fixed="right">
              <template #default="{ row }">
                <div style="display: flex; gap: 6px">
                  <el-button size="small" type="success" plain :loading="probingKey === `wh:${row.id}`" @click="testWebhook(row.id)">测试推送</el-button>
                  <el-button size="small" @click="openWebhookDialog(row)">编辑</el-button>
                  <el-button size="small" type="danger" plain @click="deleteWebhook(row)">删除</el-button>
                </div>
              </template>
            </el-table-column>
          </el-table>
        </div>
      </el-tab-pane>

      <!-- TAB 6: GLOBAL OUTBOUND PROXY & NETWORK -->
      <el-tab-pane label="全局出网代理与网络" name="proxy">
        <div class="tab-body">
          <div class="proxy-grid">
            <el-form label-position="top" size="small" style="max-width: 680px">
              <div class="form-row-2">
                <el-form-item label="全局出网代理模式">
                  <el-select v-model="proxyForm.mode" style="width: 100%">
                    <el-option label="ENV（继承容器 HTTP_PROXY / HTTPS_PROXY）" value="ENV" />
                    <el-option label="CUSTOM（使用下方自定义代理地址）" value="CUSTOM" />
                    <el-option label="DIRECT（强制全模块直连）" value="DIRECT" />
                  </el-select>
                </el-form-item>
                <el-form-item label="默认连接超时 (秒)">
                  <el-input-number v-model="proxyForm.connectTimeoutSec" :min="2" :max="60" style="width: 100%" />
                </el-form-item>
              </div>
              <el-form-item v-if="proxyForm.mode === 'CUSTOM'" label="主代理地址 (Proxy URL)">
                <el-input v-model="proxyForm.proxyUrl" placeholder="http://127.0.0.1:7897" />
              </el-form-item>
              <el-form-item v-if="proxyForm.mode !== 'DIRECT'" label="多代理备选节点池 (Proxy Pool，每行一个，主节点故障自动顺延切换)">
                <el-input
                  v-model="proxyForm.proxyPoolText"
                  type="textarea"
                  :rows="3"
                  class="mono"
                  placeholder="http://127.0.0.1:7897&#10;http://127.0.0.1:7898&#10;http://127.0.0.1:10809"
                />
              </el-form-item>
              <div v-if="proxyForm.mode !== 'DIRECT'" class="form-row-2" style="margin-bottom: 10px">
                <el-switch
                  v-model="proxyForm.autoFailoverProxy"
                  size="small"
                  active-text="代理故障自动切节点池"
                  inactive-text="固定单代理"
                />
                <el-switch
                  v-model="proxyForm.fallbackDirectOnProxyFailure"
                  size="small"
                  active-text="全代理失效时尝试直连"
                  inactive-text="全代理失效即报错"
                />
              </div>
              <el-form-item label="直连白名单 NO_PROXY（逗号分隔，自动始终放行 localhost / 127.0.0.1 及国内源）">
                <el-input v-model="proxyForm.noProxyText" placeholder="localhost, 127.0.0.1, ::1, eastmoney.com, sina.com.cn" />
              </el-form-item>
              <el-form-item label="网络连通性探测目标 URL">
                <el-input v-model="proxyForm.testUrl" />
              </el-form-item>
              <div style="display: flex; gap: 10px">
                <el-button type="primary" :loading="savingProxy" @click="saveProxy">保存并热生效（全模块共享）</el-button>
                <el-button type="success" plain :loading="testingProxy" @click="runProxyTest">测试代理连通性</el-button>
              </div>
            </el-form>

            <div class="proxy-info-card">
              <div class="proxy-info-title">当前运行时网络状态</div>
              <el-descriptions :column="1" border size="small">
                <el-descriptions-item label="生效模式">
                  <el-tag size="small" effect="dark">{{ overview?.proxy?.mode || 'ENV' }}</el-tag>
                </el-descriptions-item>
                <el-descriptions-item label="当前生效代理">
                  <code class="mono">{{ overview?.proxy?.effectiveProxyUrl || '(DIRECT 直连)' }}</code>
                </el-descriptions-item>
                <el-descriptions-item label="容器环境变量">
                  <code class="mono">{{ overview?.proxy?.envHttpProxy || '(未设置)' }}</code>
                </el-descriptions-item>
                <el-descriptions-item label="代理节点池状态">
                  <template v-if="overview?.proxy?.poolStatus?.length">
                    <div v-for="(node, idx) in overview.proxy.poolStatus" :key="idx" style="display: flex; align-items: center; gap: 6px; margin-bottom: 4px">
                      <el-tag size="small" :type="node.healthy ? 'success' : 'danger'" effect="dark">
                        {{ node.active ? '当前' : (node.healthy ? '备用' : '异常') }}
                      </el-tag>
                      <code class="mono" style="font-size: 11px">{{ node.url }}</code>
                      <span v-if="node.lastLatencyMs != null" class="mono" style="font-size: 11px; color: var(--text-tertiary)">{{ node.lastLatencyMs }}ms</span>
                    </div>
                  </template>
                  <span v-else class="sub-desc">未配置多节点池（国内源与本机 MT5 自动直连）</span>
                </el-descriptions-item>
                <el-descriptions-item label="最近探测结果">
                  <template v-if="overview?.proxy?.lastTest">
                    <el-tag size="small" effect="dark" :type="overview.proxy.lastTest.ok ? 'success' : 'danger'">
                      {{ overview.proxy.lastTest.ok ? '连通正常' : '连接异常' }}
                    </el-tag>
                    <span class="mono" style="margin-left: 6px">{{ overview.proxy.lastTest.latencyMs }}ms</span>
                    <div class="sub-desc">{{ overview.proxy.lastTest.message }}</div>
                  </template>
                  <span v-else class="sub-desc">尚未探测</span>
                </el-descriptions-item>
              </el-descriptions>
              <div class="sub-desc" style="margin-top: 10px">
                修改代理模式后，K 线适配器、跨资产宏观源、财经日历源及 Webhook 推送客户端将立即共享新配置生效，无需重启 Docker 容器。
              </div>
            </div>
          </div>
        </div>
      </el-tab-pane>
    </el-tabs>

    <!-- UNIFIED CROSS-DOMAIN FAILOVER LOG -->
    <el-card v-if="failoverLog.length > 0" shadow="never">
      <template #header>
        <div class="card-hdr">
          <span class="card-hdr-title">跨域数据源切换与故障转移审计日志（K线 / 宏观 / 日历）</span>
        </div>
      </template>
      <el-table :data="failoverLog" stripe size="small" max-height="220">
        <el-table-column label="时间 (BJT)" width="145">
          <template #default="{ row }"><code class="mono">{{ formatBjt(row.timestampUtcMs) }}</code></template>
        </el-table-column>
        <el-table-column label="域" width="95">
          <template #default="{ row }"><el-tag size="small" effect="dark">{{ row.domain }}</el-tag></template>
        </el-table-column>
        <el-table-column label="切换路径" width="250">
          <template #default="{ row }">
            <code class="mono">{{ row.fromSourceId }}</code> → <code class="mono" style="color: var(--apple-green)">{{ row.toSourceId }}</code>
          </template>
        </el-table-column>
        <el-table-column prop="mode" label="模式" width="150" />
        <el-table-column prop="reason" label="原因" min-width="240" />
      </el-table>
    </el-card>

    <!-- DIALOG: MACRO SOURCE -->
    <el-dialog v-model="macroDlgOpen" :title="macroEditMode ? `编辑宏观源: ${macroForm.id}` : '新增宏观风向源'" width="560px">
      <el-form :model="macroForm" label-position="top" size="small">
        <div class="form-row-2">
          <el-form-item label="源 ID" required><el-input v-model="macroForm.id" :disabled="macroEditMode" placeholder="如 custom-macro" /></el-form-item>
          <el-form-item label="显示名称" required><el-input v-model="macroForm.name" /></el-form-item>
          <el-form-item label="类型">
            <el-select v-model="macroForm.type" style="width: 100%">
              <el-option label="EASTMONEY (国内免代理直连)" value="EASTMONEY" />
              <el-option label="YAHOO_FINANCE (海外代理)" value="YAHOO_FINANCE" />
              <el-option label="CUSTOM_HTTP" value="CUSTOM_HTTP" />
            </el-select>
          </el-form-item>
          <el-form-item label="优先级"><el-input-number v-model="macroForm.priority" :min="1" :max="999" style="width: 100%" /></el-form-item>
        </div>
        <div class="form-row-2">
          <el-form-item label="Base URL" required><el-input v-model="macroForm.baseUrl" placeholder="https://push2his.eastmoney.com" /></el-form-item>
          <el-form-item label="路由策略">
            <el-select v-model="macroForm.proxyPolicy" style="width: 100%">
              <el-option label="DIRECT（国内直连）" value="DIRECT" />
              <el-option label="PROXY（走代理池）" value="PROXY" />
              <el-option label="AUTO（自动）" value="AUTO" />
            </el-select>
          </el-form-item>
        </div>
        <div class="form-row-2">
          <el-form-item label="Bearer Token / API Key（独立落盘 secrets）">
            <el-input v-model="macroForm.apiKey" type="password" show-password placeholder="留空保持不变" />
          </el-form-item>
          <el-form-item label="超时 (秒)"><el-input-number v-model="macroForm.timeoutSec" :min="2" :max="60" style="width: 100%" /></el-form-item>
        </div>
        <el-form-item label="备注"><el-input v-model="macroForm.description" /></el-form-item>
        <el-form-item label="因子代码映射（可选，每行如 DXY=DX-Y.NYB）">
          <el-input v-model="macroForm.overridesText" type="textarea" :rows="2" class="mono" />
        </el-form-item>
        <el-switch v-model="macroForm.enabled" active-text="启用" inactive-text="禁用" />
      </el-form>
      <template #footer>
        <el-button @click="macroDlgOpen = false">取消</el-button>
        <el-button type="primary" @click="saveMacroSource">保存</el-button>
      </template>
    </el-dialog>

    <!-- DIALOG: CALENDAR SOURCE -->
    <el-dialog v-model="calDlgOpen" :title="calEditMode ? `编辑财经日历源: ${calForm.id}` : '新增财经日历源'" width="560px">
      <el-form :model="calForm" label-position="top" size="small">
        <div class="form-row-2">
          <el-form-item label="源 ID" required><el-input v-model="calForm.id" :disabled="calEditMode" placeholder="如 custom-calendar" /></el-form-item>
          <el-form-item label="显示名称" required><el-input v-model="calForm.name" /></el-form-item>
          <el-form-item label="类型">
            <el-select v-model="calForm.type" style="width: 100%">
              <el-option label="FOREX_FACTORY_JSON" value="FOREX_FACTORY_JSON" />
              <el-option label="MT5_LOCAL (本机 MT5 原生日历)" value="MT5_LOCAL" />
              <el-option label="CUSTOM_JSON" value="CUSTOM_JSON" />
            </el-select>
          </el-form-item>
          <el-form-item label="优先级"><el-input-number v-model="calForm.priority" :min="1" :max="999" style="width: 100%" /></el-form-item>
        </div>
        <el-form-item v-if="calForm.type !== 'MT5_LOCAL'" label="Feed URL 列表（每行一个 JSON 地址）" required>
          <el-input v-model="calForm.urlsText" type="textarea" :rows="3" class="mono" placeholder="https://..." />
        </el-form-item>
        <div class="form-row-2">
          <el-form-item label="路由策略">
            <el-select v-model="calForm.proxyPolicy" style="width: 100%">
              <el-option label="DIRECT（本地/国内直连）" value="DIRECT" />
              <el-option label="PROXY（走代理池）" value="PROXY" />
              <el-option label="AUTO（自动）" value="AUTO" />
            </el-select>
          </el-form-item>
          <el-form-item label="超时 (秒)"><el-input-number v-model="calForm.timeoutSec" :min="2" :max="60" style="width: 100%" /></el-form-item>
        </div>
        <el-form-item label="Bearer Token（可选，独立落盘 secrets）">
          <el-input v-model="calForm.apiKey" type="password" show-password placeholder="留空保持不变" />
        </el-form-item>
        <el-form-item label="备注"><el-input v-model="calForm.description" /></el-form-item>
        <el-switch v-model="calForm.enabled" active-text="启用" inactive-text="禁用" />
      </el-form>
      <template #footer>
        <el-button @click="calDlgOpen = false">取消</el-button>
        <el-button type="primary" @click="saveCalSource">保存</el-button>
      </template>
    </el-dialog>

    <!-- DIALOG: WEBHOOK CHANNEL -->
    <el-dialog v-model="whDlgOpen" :title="whEditMode ? `编辑 Webhook 通道: ${whForm.id}` : '新增 Webhook 推送通道'" width="560px">
      <el-form :model="whForm" label-position="top" size="small">
        <div class="form-row-2">
          <el-form-item label="通道 ID" required><el-input v-model="whForm.id" :disabled="whEditMode" placeholder="如 dingtalk-ops" /></el-form-item>
          <el-form-item label="显示名称" required><el-input v-model="whForm.name" /></el-form-item>
          <el-form-item label="推送平台">
            <el-select v-model="whForm.provider" style="width: 100%">
              <el-option label="通用 JSON (GENERIC)" value="GENERIC" />
              <el-option label="钉钉机器人 (DINGTALK)" value="DINGTALK" />
              <el-option label="飞书机器人 (FEISHU)" value="FEISHU" />
              <el-option label="企业微信 (WECOM)" value="WECOM" />
              <el-option label="Telegram 机器人 (TELEGRAM)" value="TELEGRAM" />
              <el-option label="SMTP 邮件推送 (SMTP)" value="SMTP" />
            </el-select>
          </el-form-item>
          <el-form-item label="URL 环境变量兜底名"><el-input v-model="whForm.urlEnv" placeholder="可选，如 ALERT_WEBHOOK_URL" /></el-form-item>
        </div>
        <el-form-item label="Webhook / SMTP URL"><el-input v-model="whForm.url" placeholder="钉钉/飞书/TG URL，或 smtps://smtp.qq.com:465?from=a@qq.com&to=b@qq.com" /></el-form-item>
        <el-form-item label="加签密钥 Secret / Telegram Chat ID / SMTP 授权码（可选，独立落盘 external-secrets.local.yaml）">
          <el-input v-model="whForm.secret" type="password" show-password placeholder="留空保持不变" />
        </el-form-item>
        <el-form-item label="订阅推送范围">
          <div style="display: flex; gap: 14px">
            <el-checkbox v-model="whForm.notifyAlerts">技术指标提醒</el-checkbox>
            <el-checkbox v-model="whForm.notifyBriefings">三盘 AI 前瞻</el-checkbox>
            <el-checkbox v-model="whForm.notifyFailover">数据源故障切换告警</el-checkbox>
          </div>
        </el-form-item>
        <el-form-item label="备注"><el-input v-model="whForm.description" /></el-form-item>
        <el-switch v-model="whForm.enabled" active-text="启用" inactive-text="禁用" />
      </el-form>
      <template #footer>
        <el-button @click="whDlgOpen = false">取消</el-button>
        <el-button type="primary" @click="saveWebhookChannel">保存</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, computed, onMounted } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { ElMessage, ElMessageBox } from 'element-plus';
import { apiRequest, formatBjt } from '@/api/client';
import { useAlpharsixStore } from '@/stores/alpharsixStore';
import KlineSourcesTab from '@/components/external-sources/KlineSourcesTab.vue';
import { healthDotClass as dotClass, healthTagType, healthLabel as healthText } from '@/utils/healthStatus';

const route = useRoute();
const router = useRouter();
const store = useAlpharsixStore();

const activeTab = ref(String(route.query.tab || 'kline'));
const overview = ref<any>(null);
const fullChecking = ref(false);
const probingKey = ref('');

const savingMacroPolicy = ref(false);
const refreshingMacro = ref(false);
const savingCalPolicy = ref(false);
const syncingCal = ref(false);
const savingAiQuick = ref(false);
const savingProxy = ref(false);
const testingProxy = ref(false);

const macroPolicy = reactive({ autoSwitchEnabled: true, cacheTtlSec: 180 });
const calendarPolicy = reactive({ autoSwitchEnabled: true, fallbackToSeedOnFailure: true });
const aiQuick = reactive({ mode: 'mock', activeModelId: '', fallbackModelId: '' });
const proxyForm = reactive({
  mode: 'ENV',
  proxyUrl: '',
  proxyPoolText: '',
  autoFailoverProxy: true,
  fallbackDirectOnProxyFailure: false,
  noProxyText: 'localhost, 127.0.0.1, ::1',
  connectTimeoutSec: 8,
  testUrl: ''
});

// Dialogs
const macroDlgOpen = ref(false);
const macroEditMode = ref(false);
const macroForm = reactive({ id: '', name: '', type: 'EASTMONEY', enabled: true, priority: 10, baseUrl: '', apiKey: '', timeoutSec: 8, proxyPolicy: 'DIRECT', description: '', overridesText: '' });

const calDlgOpen = ref(false);
const calEditMode = ref(false);
const calForm = reactive({ id: '', name: '', type: 'FOREX_FACTORY_JSON', enabled: true, priority: 10, urlsText: '', apiKey: '', timeoutSec: 10, proxyPolicy: 'AUTO', description: '' });

const whDlgOpen = ref(false);
const whEditMode = ref(false);
const whForm = reactive({ id: '', name: '', provider: 'GENERIC', enabled: true, url: '', urlEnv: '', secret: '', notifyAlerts: true, notifyBriefings: true, notifyFailover: true, description: '' });

const macroSources = computed<any[]>(() => overview.value?.macro?.sources || []);
const activeMacroSource = computed(() => macroSources.value.find((s) => s.active) || macroSources.value[0]);
const calendarSources = computed<any[]>(() => overview.value?.calendar?.sources || []);
const activeCalendarSource = computed(() => calendarSources.value.find((s) => s.active) || calendarSources.value[0]);
const aiModels = computed<any[]>(() => overview.value?.ai?.models || []);
const webhookChannels = computed<any[]>(() => overview.value?.webhooks?.channels || []);
const enabledWebhookCount = computed(() => webhookChannels.value.filter((c) => c.enabled).length);
const failoverLog = computed<any[]>(() => overview.value?.failoverLog || []);
const lastFullCheck = computed(() => overview.value?.lastFullCheck || null);

function applyOverview(data: any) {
  overview.value = data;
  if (data?.kline) store.dataSourcesState = data.kline;
  if (data?.macro) {
    macroPolicy.autoSwitchEnabled = Boolean(data.macro.autoSwitchEnabled);
    macroPolicy.cacheTtlSec = Number(data.macro.cacheTtlSec || 180);
  }
  if (data?.calendar) {
    calendarPolicy.autoSwitchEnabled = Boolean(data.calendar.autoSwitchEnabled);
    calendarPolicy.fallbackToSeedOnFailure = Boolean(data.calendar.fallbackToSeedOnFailure);
  }
  if (data?.ai) {
    aiQuick.mode = data.ai.mode || 'mock';
    aiQuick.activeModelId = data.ai.activeModelId || '';
    aiQuick.fallbackModelId = data.ai.fallbackModelId || '';
  }
  if (data?.proxy) {
    proxyForm.mode = data.proxy.mode || 'ENV';
    proxyForm.proxyUrl = data.proxy.proxyUrl || '';
    proxyForm.proxyPoolText = (data.proxy.proxyPool || []).join('\n');
    proxyForm.autoFailoverProxy = data.proxy.autoFailoverProxy !== undefined ? Boolean(data.proxy.autoFailoverProxy) : true;
    proxyForm.fallbackDirectOnProxyFailure = Boolean(data.proxy.fallbackDirectOnProxyFailure);
    proxyForm.noProxyText = (data.proxy.noProxyHosts || []).join(', ');
    proxyForm.connectTimeoutSec = Number(data.proxy.connectTimeoutSec || 8);
    proxyForm.testUrl = data.proxy.testUrl || '';
  }
}

async function loadOverview() {
  try {
    const res = await apiRequest('/external-sources/overview');
    applyOverview(res);
  } catch (e: any) {
    ElMessage.error(`加载外部接口中心失败: ${e.message}`);
  }
}

async function runFullCheck() {
  fullChecking.value = true;
  try {
    const res = await apiRequest('/external-sources/health-check', 'POST', { allowAutoSwitch: true });
    if (res?.overview) applyOverview(res.overview);
    await store.refreshSystemStatus();
    ElMessage.success(`全链路自检完成 (${res.elapsedMs}ms)`);
  } catch (e: any) {
    ElMessage.error(`全链路自检失败: ${e.message}`);
  } finally {
    fullChecking.value = false;
  }
}

// --- Macro actions ---
async function saveMacroPolicy() {
  savingMacroPolicy.value = true;
  try {
    await apiRequest('/external-sources/macro/settings', 'PUT', { ...macroPolicy });
    await loadOverview();
    ElMessage.success('宏观数据源策略已保存');
  } catch (e: any) { ElMessage.error(e.message); } finally { savingMacroPolicy.value = false; }
}
async function refreshMacroNow() {
  refreshingMacro.value = true;
  try {
    const res = await apiRequest('/macro/refresh', 'POST');
    await loadOverview();
    ElMessage.success(`宏观因子已刷新 (${res.sourceName || res.sourceId || '活跃源'})`);
  } catch (e: any) { ElMessage.error(e.message); } finally { refreshingMacro.value = false; }
}
async function switchMacro(id: string) {
  try {
    await apiRequest('/external-sources/macro/switch', 'POST', { sourceId: id, triggerRefresh: true });
    await loadOverview();
    ElMessage.success(`已实时切换宏观风向源至 ${id}`);
  } catch (e: any) { ElMessage.error(e.message); }
}
async function probeMacro(id: string) {
  probingKey.value = `macro:${id}`;
  try {
    const res = await apiRequest(`/external-sources/macro/sources/${encodeURIComponent(id)}/test`, 'POST');
    await loadOverview();
    res.ok ? ElMessage.success(`[${res.name}] ${res.message} (${res.latencyMs}ms)`) : ElMessage.warning(`[${res.name}] ${res.message}`);
  } catch (e: any) { ElMessage.error(e.message); } finally { probingKey.value = ''; }
}
async function toggleMacroEnabled(row: any, enabled: boolean) {
  try {
    await apiRequest(`/external-sources/macro/sources/${encodeURIComponent(row.id)}`, 'PUT', { ...row, enabled, apiKey: '' });
    await loadOverview();
  } catch (e: any) { ElMessage.error(e.message); }
}
function openMacroDialog(row: any | null) {
  macroEditMode.value = Boolean(row);
  macroForm.id = row?.id || '';
  macroForm.name = row?.name || '';
  macroForm.type = row?.type || 'YAHOO_FINANCE';
  macroForm.enabled = row ? Boolean(row.enabled) : true;
  macroForm.priority = row?.priority ?? 10;
  macroForm.baseUrl = row?.baseUrl || 'https://query2.finance.yahoo.com';
  macroForm.apiKey = '';
  macroForm.timeoutSec = row?.timeoutSec ?? 8;
  macroForm.proxyPolicy = row?.proxyPolicy || 'DIRECT';
  macroForm.description = row?.description || '';
  macroForm.overridesText = Object.entries(row?.factorSymbolOverrides || {}).map(([k, v]) => `${k}=${v}`).join('\n');
  macroDlgOpen.value = true;
}
async function saveMacroSource() {
  const ov: Record<string, string> = {};
  for (const line of macroForm.overridesText.split(/\r?\n/)) {
    const eq = line.indexOf('=');
    if (eq > 0) ov[line.slice(0, eq).trim().toUpperCase()] = line.slice(eq + 1).trim();
  }
  const payload = { ...macroForm, factorSymbolOverrides: ov };
  try {
    if (macroEditMode.value) {
      await apiRequest(`/external-sources/macro/sources/${encodeURIComponent(macroForm.id)}`, 'PUT', payload);
    } else {
      await apiRequest('/external-sources/macro/sources', 'POST', payload);
    }
    macroDlgOpen.value = false;
    await loadOverview();
    ElMessage.success('宏观数据源已保存');
  } catch (e: any) { ElMessage.error(e.message); }
}
async function deleteMacro(row: any) {
  try {
    await ElMessageBox.confirm(`确认删除宏观数据源「${row.name}」？`, '删除确认', { type: 'warning' });
    await apiRequest(`/external-sources/macro/sources/${encodeURIComponent(row.id)}`, 'DELETE');
    await loadOverview();
    ElMessage.success('已删除');
  } catch (e: any) { if (e !== 'cancel') ElMessage.error(e.message); }
}

// --- Calendar actions ---
async function saveCalendarPolicy() {
  savingCalPolicy.value = true;
  try {
    await apiRequest('/external-sources/calendar/settings', 'PUT', { ...calendarPolicy });
    await loadOverview();
    ElMessage.success('财经日历策略已保存');
  } catch (e: any) { ElMessage.error(e.message); } finally { savingCalPolicy.value = false; }
}
async function syncCalendarNow() {
  syncingCal.value = true;
  try {
    const res = await apiRequest('/calendar/sync', 'POST', {});
    await loadOverview();
    await store.refreshCalendarEvents();
    ElMessage.success(res.synced ? `日历同步成功 (${res.provider}, 获取 ${res.fetchedCount} 条)` : `远程未获取到事件，已处理兜底`);
  } catch (e: any) { ElMessage.error(e.message); } finally { syncingCal.value = false; }
}
async function switchCalendar(id: string) {
  try {
    await apiRequest('/external-sources/calendar/switch', 'POST', { sourceId: id });
    await loadOverview();
    ElMessage.success(`已实时切换财经日历源至 ${id}`);
  } catch (e: any) { ElMessage.error(e.message); }
}
async function probeCalendar(id: string) {
  probingKey.value = `cal:${id}`;
  try {
    const res = await apiRequest(`/external-sources/calendar/sources/${encodeURIComponent(id)}/test`, 'POST');
    await loadOverview();
    res.ok ? ElMessage.success(`[${res.name}] ${res.message} (${res.latencyMs}ms)`) : ElMessage.warning(`[${res.name}] ${res.message}`);
  } catch (e: any) { ElMessage.error(e.message); } finally { probingKey.value = ''; }
}
async function toggleCalEnabled(row: any, enabled: boolean) {
  try {
    await apiRequest(`/external-sources/calendar/sources/${encodeURIComponent(row.id)}`, 'PUT', { ...row, enabled, apiKey: '' });
    await loadOverview();
  } catch (e: any) { ElMessage.error(e.message); }
}
function openCalDialog(row: any | null) {
  calEditMode.value = Boolean(row);
  calForm.id = row?.id || '';
  calForm.name = row?.name || '';
  calForm.type = row?.type || 'FOREX_FACTORY_JSON';
  calForm.enabled = row ? Boolean(row.enabled) : true;
  calForm.priority = row?.priority ?? 10;
  calForm.urlsText = (row?.urls || []).join('\n');
  calForm.apiKey = '';
  calForm.timeoutSec = row?.timeoutSec ?? 10;
  calForm.proxyPolicy = row?.proxyPolicy || 'AUTO';
  calForm.description = row?.description || '';
  calDlgOpen.value = true;
}
async function saveCalSource() {
  const urls = calForm.urlsText.split(/\r?\n/).map((s) => s.trim()).filter(Boolean);
  const payload = { ...calForm, urls };
  try {
    if (calEditMode.value) {
      await apiRequest(`/external-sources/calendar/sources/${encodeURIComponent(calForm.id)}`, 'PUT', payload);
    } else {
      await apiRequest('/external-sources/calendar/sources', 'POST', payload);
    }
    calDlgOpen.value = false;
    await loadOverview();
    ElMessage.success('财经日历源已保存');
  } catch (e: any) { ElMessage.error(e.message); }
}
async function deleteCalendar(row: any) {
  try {
    await ElMessageBox.confirm(`确认删除财经日历源「${row.name}」？`, '删除确认', { type: 'warning' });
    await apiRequest(`/external-sources/calendar/sources/${encodeURIComponent(row.id)}`, 'DELETE');
    await loadOverview();
    ElMessage.success('已删除');
  } catch (e: any) { if (e !== 'cancel') ElMessage.error(e.message); }
}

// --- AI quick actions ---
async function saveAiQuick() {
  savingAiQuick.value = true;
  try {
    const res = await apiRequest('/external-sources/ai/switch', 'POST', { ...aiQuick });
    applyOverview(res);
    await store.refreshSystemStatus();
    ElMessage.success('AI 运行模式与模型切换已保存生效');
  } catch (e: any) { ElMessage.error(e.message); } finally { savingAiQuick.value = false; }
}
async function quickSelectAiModel(id: string) {
  aiQuick.activeModelId = id;
  await saveAiQuick();
}
async function probeAiModel(id: string) {
  probingKey.value = `ai:${id}`;
  try {
    const res = await apiRequest(`/external-sources/ai/models/${encodeURIComponent(id)}/test`, 'POST');
    res.ok
      ? ElMessage.success(`[${id}] 模型连通正常 · ${res.latencyMs}ms`)
      : ElMessage.warning(`[${id}] 测试未通过: ${res.errorMessage || res.message || '未知错误'}`);
  } catch (e: any) { ElMessage.error(e.message); } finally { probingKey.value = ''; }
}

// --- Webhook actions ---
async function toggleFailoverWebhook(enabled: boolean) {
  try {
    await apiRequest('/external-sources/webhooks/settings', 'PUT', { notifyOnDataSourceFailover: enabled });
    await loadOverview();
    ElMessage.success(enabled ? '已开启数据源故障切换 Webhook 告警' : '已关闭数据源故障切换 Webhook 告警');
  } catch (e: any) { ElMessage.error(e.message); }
}
async function toggleWebhookEnabled(row: any, enabled: boolean) {
  try {
    await apiRequest(`/external-sources/webhooks/channels/${encodeURIComponent(row.id)}`, 'PUT', { ...row, enabled, secret: '' });
    await loadOverview();
  } catch (e: any) { ElMessage.error(e.message); }
}
async function testWebhook(id: string) {
  probingKey.value = `wh:${id}`;
  try {
    const res = await apiRequest(`/external-sources/webhooks/channels/${encodeURIComponent(id)}/test`, 'POST');
    await loadOverview();
    res.ok ? ElMessage.success(`[${res.name}] ${res.message} (${res.latencyMs}ms)`) : ElMessage.warning(`[${res.name}] ${res.message}`);
  } catch (e: any) { ElMessage.error(e.message); } finally { probingKey.value = ''; }
}
function openWebhookDialog(row: any | null) {
  whEditMode.value = Boolean(row);
  whForm.id = row?.id || '';
  whForm.name = row?.name || '';
  whForm.provider = row?.provider || 'GENERIC';
  whForm.enabled = row ? Boolean(row.enabled) : true;
  whForm.url = row?.url || '';
  whForm.urlEnv = row?.urlEnv || '';
  whForm.secret = '';
  whForm.notifyAlerts = row ? Boolean(row.notifyAlerts) : true;
  whForm.notifyBriefings = row ? Boolean(row.notifyBriefings) : true;
  whForm.notifyFailover = row ? Boolean(row.notifyFailover) : true;
  whForm.description = row?.description || '';
  whDlgOpen.value = true;
}
async function saveWebhookChannel() {
  try {
    if (whEditMode.value) {
      await apiRequest(`/external-sources/webhooks/channels/${encodeURIComponent(whForm.id)}`, 'PUT', { ...whForm });
    } else {
      await apiRequest('/external-sources/webhooks/channels', 'POST', { ...whForm });
    }
    whDlgOpen.value = false;
    await loadOverview();
    ElMessage.success('Webhook 通道已保存');
  } catch (e: any) { ElMessage.error(e.message); }
}
async function deleteWebhook(row: any) {
  try {
    await ElMessageBox.confirm(`确认删除 Webhook 通道「${row.name}」？`, '删除确认', { type: 'warning' });
    await apiRequest(`/external-sources/webhooks/channels/${encodeURIComponent(row.id)}`, 'DELETE');
    await loadOverview();
    ElMessage.success('已删除');
  } catch (e: any) { if (e !== 'cancel') ElMessage.error(e.message); }
}

// --- Proxy actions ---
async function saveProxy() {
  savingProxy.value = true;
  try {
    const noProxyHosts = proxyForm.noProxyText.split(/[,\n]/).map((s) => s.trim()).filter(Boolean);
    const proxyPool = proxyForm.proxyPoolText.split(/[,\n]/).map((s) => s.trim()).filter(Boolean);
    await apiRequest('/external-sources/proxy', 'PUT', {
      mode: proxyForm.mode,
      proxyUrl: proxyForm.proxyUrl.trim(),
      proxyPool,
      autoFailoverProxy: proxyForm.autoFailoverProxy,
      fallbackDirectOnProxyFailure: proxyForm.fallbackDirectOnProxyFailure,
      noProxyHosts,
      connectTimeoutSec: proxyForm.connectTimeoutSec,
      testUrl: proxyForm.testUrl.trim()
    });
    await loadOverview();
    ElMessage.success('全局出网代理与节点池策略已保存并热生效');
  } catch (e: any) { ElMessage.error(e.message); } finally { savingProxy.value = false; }
}
async function runProxyTest() {
  testingProxy.value = true;
  try {
    const res = await apiRequest('/external-sources/proxy/test', 'POST', { testUrl: proxyForm.testUrl.trim() });
    await loadOverview();
    res.ok
      ? ElMessage.success(`网络连通正常 · ${res.latencyMs}ms (${res.effectiveProxy})`)
      : ElMessage.warning(`网络探测异常: ${res.message}`);
  } catch (e: any) { ElMessage.error(e.message); } finally { testingProxy.value = false; }
}

onMounted(loadOverview);
</script>

<style scoped>
.hub-banner-top {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  gap: 12px;
  margin-bottom: 14px;
  flex-wrap: wrap;
}
.hub-title { font-size: 16px; font-weight: 600; letter-spacing: -0.015em; color: var(--text-primary); }
.hub-sub { font-size: 12px; color: var(--text-secondary); margin-top: 3px; }
.domain-cards {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(200px, 1fr));
  gap: 10px;
}
.domain-card {
  background: var(--bg-subtle);
  border: 1px solid var(--border-hairline);
  border-radius: 12px;
  padding: 11px 13px;
  cursor: pointer;
  transition: border-color 0.15s ease, background-color 0.15s ease, box-shadow 0.15s ease;
}
.domain-card:hover { border-color: var(--border-strong); background: var(--bg-hover); }
.domain-card.active {
  border-color: var(--apple-blue);
  box-shadow: 0 0 0 1px var(--tint-blue-border);
  background: var(--tint-blue);
}
.dc-hdr { display: flex; align-items: center; gap: 6px; margin-bottom: 6px; }
.dc-name { font-size: 12px; color: var(--text-secondary); font-weight: 600; flex: 1; }
.dc-val { font-size: 13.5px; font-weight: 600; color: var(--text-primary); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.dc-meta { font-size: 11px; color: var(--text-tertiary); margin-top: 3px; }
.dc-dot { width: 8px; height: 8px; border-radius: 50%; flex-shrink: 0; background: var(--text-tertiary); }
.dot-HEALTHY { background: var(--apple-green); box-shadow: 0 0 6px var(--tint-green-border); }
.dot-DEGRADED { background: var(--apple-orange); }
.dot-UNHEALTHY { background: var(--apple-red); box-shadow: 0 0 6px var(--tint-red-border); }
.dot-DISABLED { background: var(--text-tertiary); }
.dot-UNKNOWN { background: var(--text-tertiary); }
.check-bar {
  margin-top: 10px;
  padding: 8px 12px;
  border-radius: 10px;
  background: var(--tint-blue);
  border: 1px solid var(--tint-blue-border);
  font-size: 11.5px;
  color: var(--apple-blue);
}
.hub-tabs {
  border: 1px solid var(--border-hairline) !important;
  background: var(--bg-card) !important;
  border-radius: 14px !important;
  overflow: hidden;
  box-shadow: var(--shadow-card);
}
.hub-tabs :deep(.el-tabs__header) {
  background: var(--bg-subtle) !important;
  border-bottom: 1px solid var(--border-hairline) !important;
}
.hub-tabs :deep(.el-tabs__item.is-active) {
  background: var(--bg-card) !important;
  border-color: var(--border-hairline) !important;
}
.tab-body { display: flex; flex-direction: column; gap: 12px; }
.toolbar-row {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  padding: 9px 12px;
  background: var(--bg-subtle);
  border: 1px solid var(--border-hairline);
  border-radius: 10px;
}
.toolbar-left, .toolbar-right { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.lbl { font-size: 12px; color: var(--text-secondary); font-weight: 500; }
.sub-mono { font-size: 11px; color: var(--text-tertiary); }
.sub-desc { font-size: 11px; color: var(--text-secondary); margin-top: 2px; }
.ellipsis { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; max-width: 170px; }
.form-row-2 { display: grid; grid-template-columns: 1fr 1fr; gap: 12px; }
.proxy-grid { display: grid; grid-template-columns: 1.3fr 1fr; gap: 16px; align-items: start; }
.proxy-info-card {
  background: var(--bg-subtle);
  border: 1px solid var(--border-hairline);
  border-radius: 12px;
  padding: 13px 15px;
}
.proxy-info-title { font-size: 13px; font-weight: 600; color: var(--text-primary); margin-bottom: 10px; }
@media (max-width: 960px) {
  .proxy-grid { grid-template-columns: 1fr; }
}
</style>
