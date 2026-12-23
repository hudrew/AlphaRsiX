<template>
  <el-container class="admin-container" :class="{ 'compact-workspace-shell': compactWorkspace }">
    <!-- 3-LEVEL COLLAPSIBLE ENTERPRISE ADMIN SIDEBAR -->
    <el-aside v-show="!compactWorkspace || !collapsed" id="workspace-navigation" :width="collapsed ? '64px' : '252px'" class="admin-aside">
      <div class="aside-brand" @click="router.push('/dashboard')">
        <div class="brand-logo">AX</div>
        <div v-if="!collapsed" class="brand-meta">
          <div class="brand-title">AlphaRsiX</div>
          <div class="brand-sub">量化行情与策略管理后台</div>
        </div>
      </div>

      <div v-if="!collapsed" class="aside-search">
        <el-input
          v-model="menuFilter"
          size="small"
          clearable
          placeholder="筛选菜单..."
          prefix-icon="Search"
        />
      </div>

      <div class="aside-nav" :class="{ 'has-fav-gear': showFavoriteGear }" aria-label="主导航">
        <button
          v-if="showFavoriteGear"
          type="button"
          class="fav-config-button"
          aria-label="配置常用菜单"
          aria-haspopup="dialog"
          title="配置常用菜单"
          @click="favoriteStore.openDialog()"
        >
          <el-icon aria-hidden="true"><Setting /></el-icon>
        </button>
        <el-menu
          :default-active="activeMenuKey"
          :default-openeds="openMenuKeys"
          :collapse="collapsed"
          :collapse-transition="false"
          class="admin-tree-menu"
          @select="onMenuSelect"
        >
          <!-- TOP-LEVEL FAVORITES SUB-MENU (ABOVE OVERVIEW) -->
          <el-sub-menu
            v-if="!menuFilter.trim()"
            :index="FAV_SUBMENU_INDEX"
            popper-class="fav-menu-popper"
            class="fav-sub-menu"
          >
            <template #title>
              <el-icon class="fav-star-icon"><Star /></el-icon>
              <span class="menu-item-text">常用</span>
              <span
                v-if="!collapsed && favoriteBadgeCount > 0"
                class="menu-badge mono"
                :class="favoriteBadgeTone"
              >
                {{ formatBadge(favoriteBadgeCount) }}
              </span>
            </template>

            <el-menu-item
              v-for="leaf in favoriteStore.favoriteLeaves"
              :key="toFavMenuIndex(leaf.key)"
              :index="toFavMenuIndex(leaf.key)"
              class="fav-leaf-menu-item"
            >
              <el-icon class="fav-leaf-icon"><component :is="leaf.icon" /></el-icon>
              <span class="menu-item-text">{{ leaf.label }}</span>
              <span
                v-if="leaf.badgeKey && getBadge(leaf.badgeKey) > 0"
                class="menu-badge mono"
                :class="leaf.badgeTone || 'primary'"
              >
                {{ formatBadge(getBadge(leaf.badgeKey)) }}
              </span>
            </el-menu-item>

            <div v-if="favoriteStore.favoriteLeaves.length === 0" class="fav-empty-hint">
              暂无常用菜单
            </div>

          </el-sub-menu>

          <template v-for="domain in filteredMenuTree" :key="domain.key">
            <!-- Single-level direct entry (Overview) -->
            <el-menu-item v-if="domain.leaf" :index="domain.leaf.key">
              <el-icon><component :is="domain.leaf.icon" /></el-icon>
              <template #title>
                <span class="menu-item-text">{{ domain.leaf.label }}</span>
              </template>
            </el-menu-item>

            <!-- Level 1: Business Domain -->
            <el-sub-menu v-else :index="domain.key">
              <template #title>
                <el-icon><component :is="domain.icon" /></el-icon>
                <span class="menu-item-text">{{ domain.label }}</span>
                <span
                  v-if="!collapsed && getDomainBadge(domain) > 0"
                  class="menu-badge mono"
                  :class="getDomainBadgeTone(domain)"
                >
                  {{ formatBadge(getDomainBadge(domain)) }}
                </span>
              </template>

              <!-- Level 2: Direct Leaves (2-level domain) -->
              <el-menu-item
                v-for="leaf in domain.children || []"
                :key="leaf.key"
                :index="leaf.key"
              >
                <el-icon class="branch-icon"><component :is="leaf.icon" /></el-icon>
                <span class="menu-item-text">{{ leaf.label }}</span>
                <span
                  v-if="leaf.badgeKey && getBadge(leaf.badgeKey) > 0"
                  class="menu-badge mono"
                  :class="leaf.badgeTone || 'primary'"
                >
                  {{ formatBadge(getBadge(leaf.badgeKey)) }}
                </span>
              </el-menu-item>

              <!-- Level 2: Functional Module -->
              <el-sub-menu
                v-for="branch in domain.branches || []"
                :key="branch.key"
                :index="branch.key"
              >
                <template #title>
                  <el-icon class="branch-icon"><component :is="branch.icon" /></el-icon>
                  <span class="menu-item-text">{{ branch.label }}</span>
                </template>

                <!-- Level 3: Independent Sub-View -->
                <el-menu-item
                  v-for="leaf in branch.children"
                  :key="leaf.key"
                  :index="leaf.key"
                >
                  <span class="leaf-dot" />
                  <span class="menu-item-text">{{ leaf.label }}</span>
                  <span
                    v-if="leaf.badgeKey && getBadge(leaf.badgeKey) > 0"
                    class="menu-badge mono"
                    :class="leaf.badgeTone || 'primary'"
                  >
                    {{ formatBadge(getBadge(leaf.badgeKey)) }}
                  </span>
                </el-menu-item>
              </el-sub-menu>
            </el-sub-menu>
          </template>
        </el-menu>
      </div>

      <div class="aside-footer">
        <div class="aside-status-row">
          <span class="api-dot" :class="store.apiOnline ? 'up' : 'down'" />
          <span v-if="!collapsed" class="api-text">
            {{ store.apiOnline ? `API 在线 · Java ${store.sysStatus?.javaVersion || 25}` : '离线静态模式' }}
          </span>
        </div>
        <div v-if="!collapsed" class="aside-clock mono">{{ utcClock }}</div>
      </div>
    </el-aside>

    <!-- RIGHT WORKSPACE -->
    <el-container class="right-shell">
      <!-- SLIMMED GLOBAL HEADER -->
      <el-header class="admin-header">
        <div class="hdr-left">
          <button
            class="icon-btn"
            :title="collapsed ? '展开侧边栏' : '收起侧边栏'"
            :aria-expanded="!collapsed" aria-controls="workspace-navigation"
            @click="collapsed = !collapsed"
          >
            <el-icon><Expand v-if="collapsed" /><Fold v-else /></el-icon>
          </button>

          <el-breadcrumb separator="/" class="admin-breadcrumb">
            <el-breadcrumb-item v-for="(crumb, idx) in breadcrumbs" :key="idx">
              {{ crumb }}
            </el-breadcrumb-item>
          </el-breadcrumb>

          <button
            type="button"
            class="cmd-trigger-btn"
            title="全局快捷搜索 (Ctrl+K / ⌘K)"
            @click="cmdOpen = true"
          >
            <el-icon><Search /></el-icon>
            <span class="cmd-trigger-text">快捷搜索</span>
            <kbd class="cmd-trigger-kbd">Ctrl K</kbd>
          </button>
        </div>

        <div class="hdr-right">
          <!-- REAL-TIME K-LINE STREAM PILL + 1-CLICK SYNC -->
          <div class="status-cluster">
            <el-popover placement="bottom-end" :width="356" trigger="click">
              <template #reference>
                <button
                  class="stream-pill"
                  :class="`ds-${activeDsStatus}`"
                  title="点击切换 K 线数据源、自动刷新频率或排查健康"
                >
                  <span class="live-dot" :class="{ pulsing: store.livePollSec > 0 }" />
                  <span class="stream-state">{{ store.livePollSec > 0 ? 'LIVE' : '静态' }}</span>
                  <span class="stream-sep" />
                  <span class="ds-name">{{ activeDsShortName }}</span>
                  <span v-if="store.livePollSec > 0" class="stream-rate mono">{{ store.livePollSec }}s</span>
                </button>
              </template>

              <div class="ds-pop">
                <div class="ds-pop-hdr">
                  <div>
                    <div class="ds-pop-title">实时行情流与数据源</div>
                    <div class="ds-pop-sub">
                      当前: <b>{{ activeDsName }}</b>
                      <span v-if="activeDsLatency != null" class="mono"> · {{ activeDsLatency }}ms</span>
                    </div>
                  </div>
                  <el-button
                    link
                    type="primary"
                    size="small"
                    @click="router.push({ path: '/external-sources', query: { tab: 'kline' } })"
                  >
                    管理中心 →
                  </el-button>
                </div>

                <div class="ds-pop-section">
                  <div class="ds-pop-lbl">自动轮询刷新</div>
                  <el-radio-group
                    :model-value="store.livePollSec"
                    size="small"
                    @change="(v: any) => store.setLivePollSec(Number(v))"
                  >
                    <el-radio-button :value="15">15s</el-radio-button>
                    <el-radio-button :value="30">30s</el-radio-button>
                    <el-radio-button :value="60">60s</el-radio-button>
                    <el-radio-button :value="0">暂停</el-radio-button>
                  </el-radio-group>
                </div>

                <div class="ds-pop-toggle">
                  <span>异常自动故障切换</span>
                  <el-switch
                    :model-value="autoSwitchOn"
                    size="small"
                    @change="(v: any) => store.toggleAutoSwitch(Boolean(v))"
                  />
                </div>

                <div class="ds-pop-list">
                  <div
                    v-for="src in enabledDataSources"
                    :key="src.id"
                    class="ds-pop-row"
                    :class="{ active: src.active }"
                  >
                    <div class="ds-pop-row-left">
                      <span class="ds-dot" :class="`dot-${src.health?.status || 'UNKNOWN'}`" />
                      <div>
                        <div class="ds-pop-row-name">
                          {{ src.name }}
                          <el-tag v-if="src.active" size="small" type="success" style="margin-left: 4px">活跃</el-tag>
                        </div>
                        <div class="ds-pop-row-meta mono">
                          P{{ src.priority }} · {{ src.type }}
                          <span v-if="src.health?.latencyMs != null"> · {{ src.health.latencyMs }}ms</span>
                        </div>
                      </div>
                    </div>
                    <el-button
                      v-if="!src.active"
                      size="small"
                      type="primary"
                      plain
                      :loading="store.switchingDataSource"
                      @click="store.switchDataSource(src.id, true)"
                    >
                      切换
                    </el-button>
                  </div>
                </div>

                <div class="ds-pop-foot">
                  <el-button
                    size="small"
                    :loading="store.checkingDataSources"
                    @click="store.runDataSourcesHealthCheck(false)"
                  >
                    仅检查健康
                  </el-button>
                  <el-button
                    size="small"
                    type="primary"
                    :loading="store.syncingLive"
                    @click="store.syncFreeApiNow()"
                  >
                    立即拉取 K 线
                  </el-button>
                </div>
              </div>
            </el-popover>

            <el-tooltip content="立即同步实时行情" placement="bottom">
              <button
                class="icon-btn sync-btn"
                :class="{ spinning: store.syncingLive }"
                :disabled="store.syncingLive"
                @click="store.syncFreeApiNow()"
              >
                <el-icon><Refresh /></el-icon>
              </button>
            </el-tooltip>
          </div>

          <!-- MT5 LIVE PNL MINI PILL -->
          <el-tooltip
            v-if="store.mt5ActiveAccount"
            :content="`MT5 ${store.mt5Online ? '在线' : '失联'} · 点击进入策略开关与实时盈亏`"
            placement="bottom"
          >
            <button
              class="mt5-mini-pill"
              :class="{
                offline: !store.mt5Online,
                pos: store.mt5Online && store.mt5FloatingPnl > 0,
                neg: store.mt5Online && store.mt5FloatingPnl < 0
              }"
              @click="router.push({ path: '/mt5-trading', query: { tab: 'control' } })"
            >
              <span class="mt5-mini-dot" />
              <span>MT5</span>
              <span class="mt5-mini-sep" />
              <span class="mono">{{ store.mt5OpenPositionsCount }}单</span>
              <span class="mono mt5-mini-pnl">
                {{ store.mt5FloatingPnl >= 0 ? '+' : '' }}{{ store.mt5FloatingPnl.toFixed(2) }}
              </span>
            </button>
          </el-tooltip>

          <span class="hdr-sep" />

          <!-- THEME, ALERTS INBOX, AI INBOX -->
          <el-tooltip :content="themeStore.isDark ? '切换至霜白浅色模式' : '切换至深空石墨暗黑模式'" placement="bottom">
            <button class="icon-btn" @click="themeStore.toggleTheme()">
              <el-icon><Sunny v-if="themeStore.isDark" /><Moon v-else /></el-icon>
            </button>
          </el-tooltip>

          <el-tooltip content="实时提醒收件箱" placement="bottom">
            <button class="icon-btn badge-host" @click="openAlertDrawer">
              <el-icon><Bell /></el-icon>
              <span v-if="store.unreadAlertCount > 0" class="icon-badge mono">
                {{ formatBadge(store.unreadAlertCount) }}
              </span>
            </button>
          </el-tooltip>

          <button class="ai-pill-btn" @click="store.aiDrawerOpen = true">
            <span class="ai-spark">✦</span>
            <span>AI</span>
            <span class="ai-count mono">{{ store.totalAiCount }}</span>
          </button>
        </div>
      </el-header>

      <!-- COMPACT TAGSVIEW MULTI-TAB BAR -->
      <div class="tags-view-bar" role="tablist" aria-label="已打开视图页签">
        <div class="tags-scroll">
          <button
            v-for="tag in visitedTabs"
            :key="tag.key"
            type="button"
            role="tab"
            class="tag-tab"
            :class="{ active: tag.key === activeTabKey }"
            @click="activateVisitedTab(tag)"
            @click.middle.prevent="!tag.pinned && closeTab(tag.key)"
          >
            <span class="tag-tab-dot" />
            <span class="tag-tab-label">{{ tag.label }}</span>
            <span
              v-if="!tag.pinned"
              class="tag-tab-close"
              title="关闭页签"
              @click.stop="closeTab(tag.key)"
            >
              ×
            </span>
          </button>
        </div>

        <el-dropdown trigger="click" size="small" @command="onTagAction">
          <button type="button" class="tags-more-btn" title="页签操作">
            <el-icon><ArrowDown /></el-icon>
          </button>
          <template #dropdown>
            <el-dropdown-menu>
              <el-dropdown-item command="close-others">关闭其他页签</el-dropdown-item>
              <el-dropdown-item command="close-right">关闭右侧页签</el-dropdown-item>
              <el-dropdown-item command="close-all">关闭全部非固定页签</el-dropdown-item>
            </el-dropdown-menu>
          </template>
        </el-dropdown>
      </div>

      <el-main class="admin-main">
        <router-view />
      </el-main>
    </el-container>

    <!-- CTRL+K COMMAND PALETTE -->
    <CommandPalette v-model="cmdOpen" />

    <!-- FAVORITE MENU CONFIGURATION MODAL -->
    <FavoriteMenuDialog v-model="favoriteStore.dialogOpen" />

    <!-- GLOBAL MODAL: SUBMIT NEW ENGINE BACKTEST TASK -->
    <el-dialog v-model="store.newTaskDialogOpen" title="提交引擎离线评估任务（全 8 周期）" width="620px">
      <el-form :model="taskForm" label-width="130px" label-position="top">
        <el-form-item label="选择回测品种（可多选）">
          <el-checkbox-group v-model="taskForm.symbols">
            <el-checkbox
              v-for="sym in allInstrumentSymbols"
              :key="sym"
              :label="sym"
              :value="sym"
            />
          </el-checkbox-group>
        </el-form-item>
        <div class="form-row-2">
          <el-form-item label="行情数据源">
            <el-select v-model="taskForm.sourceMode" style="width: 100%">
              <el-option label="内置多形态合成演示流 (Synthetic)" value="SYNTHETIC" />
              <el-option label="真实 MT5 Tick CSV (/data/ticks)" value="CSV" />
            </el-select>
          </el-form-item>
          <el-form-item label="AI 认知模式">
            <el-select v-model="taskForm.aiMode" style="width: 100%">
              <el-option label="mock (零外网确定性 Graph)" value="mock" />
              <el-option label="off (纯量化对照组)" value="off" />
              <el-option label="cache-only (仅命中缓存)" value="cache-only" />
              <el-option label="live (DashScope/OpenAI/Ollama)" value="live" />
            </el-select>
          </el-form-item>
          <el-form-item label="合成流模拟时长 (小时)">
            <el-input-number v-model="taskForm.demoHours" :min="4" :max="720" style="width: 100%" />
          </el-form-item>
          <el-form-item label="并行线程数 (--threads)">
            <el-input-number v-model="taskForm.threads" :min="1" :max="8" style="width: 100%" />
          </el-form-item>
        </div>
        <el-checkbox v-model="taskForm.exportFeatures">同时导出全周期特征明细 feature_snapshots.csv</el-checkbox>
      </el-form>
      <template #footer>
        <el-button @click="store.newTaskDialogOpen = false">取消</el-button>
        <el-button type="primary" :loading="submittingTask" @click="submitTask">立即提交后台执行</el-button>
      </template>
    </el-dialog>

    <!-- GLOBAL DRAWER: LIGHTWEIGHT REAL-TIME ALERTS INBOX (TOP 20) -->
    <el-drawer v-model="store.alertDrawerOpen" title="实时提醒收件箱（最近 20 条）" size="440px">
      <div class="alert-pref-bar">
        <el-switch v-model="store.alertSoundEnabled" size="small" active-text="提示音" />
        <el-switch
          :model-value="store.desktopNotifyEnabled"
          size="small"
          active-text="桌面通知"
          @change="(v: any) => store.toggleDesktopNotify(Boolean(v))"
        />
        <el-button size="small" link type="primary" style="margin-left: auto" @click="goToAlertManager">
          完整处置与胜率 →
        </el-button>
      </div>
      <div class="drawer-scope-note">
        <span v-if="store.alertConfig?.enabled === false" class="text-danger">提醒已暂停</span>
        <span v-else-if="store.alertConfig?.monitoredSymbols?.length">
          监控品种: {{ store.alertConfig.monitoredSymbols.join(', ') }}
        </span>
        <span v-else>监控范围: 全部品种</span>
      </div>
      <div class="drawer-filters">
        <el-select v-model="alertSymFilter" size="small" style="flex: 1">
          <el-option label="全部品种" value="ALL" />
          <el-option v-for="s in store.activeSymbols" :key="s" :label="s" :value="s" />
        </el-select>
        <el-select v-model="alertSevFilter" size="small" style="width: 115px">
          <el-option label="全部级别" value="ALL" />
          <el-option label="高优先级" value="HIGH" />
          <el-option label="中优先级" value="MEDIUM" />
          <el-option label="一般提示" value="INFO" />
        </el-select>
      </div>
      <div class="drawer-list">
        <el-empty v-if="filteredAlertList.length === 0" description="暂无符合条件的实时提醒" />
        <div
          v-for="sig in filteredAlertList.slice(0, 20)"
          :key="sig.alertId"
          class="alert-card"
          :class="`sev-${sig.severity}`"
          @click="jumpFromAlert(sig)"
        >
          <div class="ai-card-top">
            <div class="alert-card-title-row">
              <el-tag
                size="small"
                :type="sig.severity === 'HIGH' ? 'danger' : (sig.severity === 'MEDIUM' ? 'warning' : 'info')"
              >
                {{ sig.severity }}
              </el-tag>
              <b>{{ sig.title }}</b>
            </div>
            <el-tag v-if="sig.alpharsixAligned" size="small" type="success">顺势共振</el-tag>
          </div>
          <div class="ai-reason">{{ sig.message }}</div>
          <div class="ai-foot mono">
            {{ formatBjt(sig.utcTimestampMs) }} BJT · {{ sig.symbol }} {{ tfLabel(sig.timeframe) }} ·
            价格 {{ sig.triggerPrice }} · 点击看图 →
          </div>
        </div>
      </div>
    </el-drawer>

    <!-- GLOBAL DRAWER: LIGHTWEIGHT AI INSIGHTS INBOX (TOP 20) -->
    <el-drawer v-model="store.aiDrawerOpen" title="AI 研判动态（最近 20 条）" size="440px">
      <CopilotPagePanel :route-name="route.name" :active="store.aiDrawerOpen" />
      <div class="alert-pref-bar">
        <span class="drawer-scope-note" style="margin: 0">快速预览近期 AI 灰区复核与结构结论</span>
        <el-button size="small" link type="primary" style="margin-left: auto" @click="goToAiAudit">
          完整审计与归因 →
        </el-button>
      </div>
      <div class="drawer-filters">
        <el-select v-model="aiFilterSym" size="small" style="flex: 1">
          <el-option label="全部品种" value="ALL" />
          <el-option v-for="s in store.activeSymbols" :key="s" :label="s" :value="s" />
        </el-select>
        <el-select v-model="aiFilterTf" size="small" style="width: 120px">
          <el-option label="全部周期" value="ALL" />
          <el-option v-for="tf in TFS" :key="tf" :label="tfLabel(tf)" :value="tf" />
        </el-select>
      </div>
      <div class="drawer-list">
        <el-empty v-if="filteredAiList.length === 0" description="暂无符合条件的 AI 研判记录" />
        <div
          v-for="(item, idx) in filteredAiList.slice(0, 20)"
          :key="idx"
          class="ai-card"
          :class="{ veto: item.vetoRecommended }"
        >
          <div class="ai-card-top">
            <b>{{ item.symbol }} · {{ tfLabel(item.timeframe) }}</b>
            <el-tag :type="item.vetoRecommended ? 'warning' : 'success'" size="small">
              {{ item.vetoRecommended ? '灰区否决建议' : (item.agreeWithQuant ? '认同量化' : '结构修正') }}
            </el-tag>
          </div>
          <div class="ai-verdict">
            AI 判定: <b>{{ item.aiAlpharsix }}</b> ({{ DIR_ICON[item.aiDirection] || '—' }}) · 置信度 {{ Math.round(item.aiConfidence * 100) }}%
          </div>
          <div class="ai-tags">
            <span v-for="p in item.keyPatterns" :key="p" class="ai-pattern-pill">{{ p }}</span>
          </div>
          <div class="ai-reason">{{ item.reasoningSummary }}</div>
          <div class="ai-foot mono">
            {{ formatUtc(item.utcTimestampMs) }} UTC · {{ item.provider }}/{{ item.model }} ·
            {{ item.fromCache ? 'SHA256 缓存' : `${item.latencyMs}ms` }}
          </div>
        </div>
      </div>
    </el-drawer>

    <!-- GLOBAL MODAL: MARKDOWN REPORT PREVIEW -->
    <el-dialog v-model="store.reportDialogOpen" :title="store.reportTitle" width="880px">
      <pre class="code-block" style="max-height: 68vh">{{ store.reportMarkdown }}</pre>
    </el-dialog>
  </el-container>
</template>

<script setup lang="ts">
import { ref, reactive, computed, watch, onMounted, onUnmounted } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { ElMessage } from 'element-plus';
import { useAlpharsixStore } from '@/stores/alpharsixStore';
import { useAlphaRsiStore } from '@/stores/alphaRsiStore';
import { useThemeStore } from '@/stores/themeStore';
import {
  FAV_SUBMENU_INDEX,
  fromFavMenuIndex,
  toFavMenuIndex,
  useFavoriteMenuStore,
} from '@/stores/favoriteMenuStore';
import { apiRequest, TFS, tfLabel, DIR_ICON, formatUtc, formatBjt } from '@/api/client';
import {
  ADMIN_MENU_TREE,
  buildMenuTarget,
  flattenMenuLeaves,
  resolveActiveMenu,
  type MenuBadgeKey,
  type MenuDomain,
  type MenuLeaf
} from '@/config/adminMenu';
import CommandPalette from '@/components/CommandPalette.vue';
import FavoriteMenuDialog from '@/components/FavoriteMenuDialog.vue';
import CopilotPagePanel from '@/components/CopilotPagePanel.vue';

interface VisitedTab {
  key: string;
  label: string;
  path: string;
  tab?: string;
  pinned?: boolean;
}

const route = useRoute();
const router = useRouter();
const store = useAlpharsixStore();
const alphaRsiStore = useAlphaRsiStore();
const themeStore = useThemeStore();
const favoriteStore = useFavoriteMenuStore();

// Keep chart and news workspaces usable on narrow screens.
const desktopCollapsed = ref(false);
const mobileWorkspaceCollapsed = ref(true);
const mobileMedia = typeof window.matchMedia === 'function' ? window.matchMedia('(max-width: 700px)') : undefined;
const narrowViewport = ref(mobileMedia?.matches ?? false);
const compactWorkspace = computed(() => narrowViewport.value
  && (route.path === '/chart' || ((route.path === '/calendar' || route.path === '/external-sources') && route.query.tab === 'news')));
const collapsed = computed({
  get: () => compactWorkspace.value ? mobileWorkspaceCollapsed.value : desktopCollapsed.value,
  set: (value: boolean) => {
    if (compactWorkspace.value) mobileWorkspaceCollapsed.value = value;
    else desktopCollapsed.value = value;
  },
});
function onWorkspaceViewportChange(event: MediaQueryListEvent) { narrowViewport.value = event.matches; }
watch(() => route.fullPath, () => { mobileWorkspaceCollapsed.value = true; });
const menuFilter = ref('');
const cmdOpen = ref(false);
const activeFromFavKey = ref<string | null>(null);

const utcClock = ref('--:--:-- UTC');
const submittingTask = ref(false);
const aiFilterSym = ref('ALL');
const aiFilterTf = ref('ALL');
const alertSymFilter = ref('ALL');
const alertSevFilter = ref('ALL');

const leafIndexMap = new Map(flattenMenuLeaves().map((leaf) => [leaf.key, leaf]));

const rawQueryTab = computed(() => {
  const t = route.query.tab;
  return Array.isArray(t) ? (t[0] || null) : (typeof t === 'string' ? t : null);
});

const resolvedMenu = computed(() => resolveActiveMenu(route.path, rawQueryTab.value));

const resolvedLeafKey = computed(() => {
  if (route.name === 'run-replay') return '/tasks?tab=queue';
  return resolvedMenu.value?.leaf.key || '/dashboard';
});

const activeMenuKey = computed(() => {
  const leafKey = resolvedLeafKey.value;
  if (
    !menuFilter.value.trim() &&
    activeFromFavKey.value === leafKey &&
    favoriteStore.isFavorite(leafKey)
  ) {
    return toFavMenuIndex(leafKey);
  }
  return leafKey;
});

const showFavoriteGear = computed(() => !collapsed.value && !menuFilter.value.trim());

watch([resolvedLeafKey, () => favoriteStore.favoriteKeys], () => {
  if (
    activeFromFavKey.value &&
    (activeFromFavKey.value !== resolvedLeafKey.value ||
      !favoriteStore.isFavorite(activeFromFavKey.value))
  ) {
    activeFromFavKey.value = null;
  }
});

const breadcrumbs = computed<string[]>(() => {
  if (route.name === 'run-replay') {
    return ['量化研究', '引擎评估', `历史回放 (${String(route.params.runId || '')})`];
  }
  const m = resolvedMenu.value;
  if (!m) return [String(route.meta.group || '工作台'), String(route.meta.title || '总览')];
  return m.branch ? [m.domain.label, m.branch.label, m.leaf.label] : [m.domain.label, m.leaf.label];
});

const filteredMenuTree = computed<MenuDomain[]>(() => {
  const q = menuFilter.value.trim().toLowerCase();
  if (!q) return ADMIN_MENU_TREE;
  const out: MenuDomain[] = [];
  for (const domain of ADMIN_MENU_TREE) {
    if (domain.leaf) {
      const hay = `${domain.label} ${domain.leaf.label} ${(domain.leaf.keywords || []).join(' ')}`.toLowerCase();
      if (hay.includes(q)) out.push(domain);
      continue;
    }
    const directChildren = (domain.children || []).filter((leaf) => {
      const hay = `${domain.label} ${leaf.label} ${(leaf.keywords || []).join(' ')}`.toLowerCase();
      return hay.includes(q);
    });
    const branches = (domain.branches || [])
      .map((branch) => {
        const children = branch.children.filter((leaf) => {
          const hay = `${domain.label} ${branch.label} ${leaf.label} ${(leaf.keywords || []).join(' ')}`.toLowerCase();
          return hay.includes(q);
        });
        return children.length ? { ...branch, children } : null;
      })
      .filter((b): b is NonNullable<typeof b> => Boolean(b));
    if (directChildren.length || branches.length) {
      out.push({
        ...domain,
        children: directChildren.length ? directChildren : undefined,
        branches: branches.length ? branches : undefined
      });
    }
  }
  return out;
});

const openMenuKeys = computed<string[]>(() => {
  if (menuFilter.value.trim()) {
    const keys: string[] = [];
    for (const d of filteredMenuTree.value) {
      if (!d.leaf) keys.push(d.key);
      for (const b of d.branches || []) keys.push(b.key);
    }
    return keys;
  }
  const keys: string[] = [FAV_SUBMENU_INDEX];
  const m = resolvedMenu.value;
  if (m && !m.domain.leaf && activeFromFavKey.value !== m.leaf.key) {
    keys.push(m.domain.key);
    if (m.branch) keys.push(m.branch.key);
  }
  return keys;
});

const favoriteBadgeCount = computed(() =>
  favoriteStore.favoriteLeaves.reduce((acc, leaf) => acc + getBadge(leaf.badgeKey), 0)
);

const favoriteBadgeTone = computed<'danger' | 'primary'>(() =>
  favoriteStore.favoriteLeaves.some((leaf) => leaf.badgeTone === 'danger' && getBadge(leaf.badgeKey) > 0)
    ? 'danger'
    : 'primary'
);

function getBadge(key?: MenuBadgeKey): number {
  if (!key) return 0;
  switch (key) {
    case 'mt5Positions': return store.mt5OpenPositionsCount;
    case 'mt5BtRunning': return store.mt5BtRunningCount;
    case 'rsiRunning': return alphaRsiStore.health?.runningCampaigns ?? 0;
    case 'rsiPendingApprove': return alphaRsiStore.health?.pendingApprovals ?? 0;
    case 'imminentGold': return store.imminent24hGoldCount;
    case 'unreadAlerts': return store.unreadAlertCount;
    case 'runningTasks': return store.runningTaskCount;
    default: return 0;
  }
}

function getDomainLeaves(domain: MenuDomain): MenuLeaf[] {
  return [
    ...(domain.children || []),
    ...(domain.branches || []).flatMap((b) => b.children)
  ];
}

function getDomainBadge(domain: MenuDomain): number {
  return getDomainLeaves(domain).reduce((total, leaf) => total + getBadge(leaf.badgeKey), 0);
}

function getDomainBadgeTone(domain: MenuDomain): 'danger' | 'primary' {
  for (const leaf of getDomainLeaves(domain)) {
    if (leaf.badgeTone === 'danger' && getBadge(leaf.badgeKey) > 0) return 'danger';
  }
  return 'primary';
}

function formatBadge(n: number): string {
  return n > 99 ? '99+' : String(n);
}

function onMenuSelect(index: string) {
  const favKey = fromFavMenuIndex(index);
  if (favKey) {
    const leaf = leafIndexMap.get(favKey);
    if (leaf) {
      activeFromFavKey.value = favKey;
      void router.push(buildMenuTarget(leaf));
    }
    return;
  }
  activeFromFavKey.value = null;
  const leaf = leafIndexMap.get(index);
  if (leaf) {
    void router.push(buildMenuTarget(leaf));
  }
}

// TagsView state
const visitedTabs = ref<VisitedTab[]>([
  { key: '/dashboard', label: '工作台总览', path: '/dashboard', pinned: true }
]);

const activeTabKey = computed(() => {
  if (route.name === 'run-replay') return route.fullPath;
  return resolvedMenu.value?.leaf.key || route.path;
});

function recordCurrentTab() {
  if (route.name === 'run-replay') {
    const key = route.fullPath;
    if (!visitedTabs.value.some((t) => t.key === key)) {
      visitedTabs.value.push({
        key,
        label: `回放 ${String(route.params.runId || '').slice(0, 14)}`,
        path: route.path
      });
    }
    return;
  }
  const m = resolvedMenu.value;
  if (!m) return;
  const leaf = m.leaf;
  if (!visitedTabs.value.some((t) => t.key === leaf.key)) {
    visitedTabs.value.push({
      key: leaf.key,
      label: leaf.label,
      path: leaf.path,
      tab: leaf.tab,
      pinned: leaf.pinned
    });
  }
}

watch(() => [route.path, route.query.tab, route.params.runId], recordCurrentTab, { immediate: true });

function activateVisitedTab(tag: VisitedTab) {
  void router.push(tag.tab ? { path: tag.path, query: { tab: tag.tab } } : { path: tag.path });
}

function closeTab(key: string) {
  const idx = visitedTabs.value.findIndex((t) => t.key === key);
  if (idx < 0 || visitedTabs.value[idx].pinned) return;
  const closingActive = activeTabKey.value === key;
  visitedTabs.value.splice(idx, 1);
  if (closingActive) {
    const fallback = visitedTabs.value[Math.max(0, idx - 1)] || visitedTabs.value[0];
    if (fallback) activateVisitedTab(fallback);
  }
}

function onTagAction(cmd: string) {
  const currKey = activeTabKey.value;
  const currIdx = visitedTabs.value.findIndex((t) => t.key === currKey);
  if (cmd === 'close-others') {
    visitedTabs.value = visitedTabs.value.filter((t) => t.pinned || t.key === currKey);
  } else if (cmd === 'close-right' && currIdx >= 0) {
    visitedTabs.value = visitedTabs.value.filter((t, i) => t.pinned || i <= currIdx);
  } else if (cmd === 'close-all') {
    visitedTabs.value = visitedTabs.value.filter((t) => t.pinned);
    if (visitedTabs.value[0] && activeTabKey.value !== visitedTabs.value[0].key) {
      activateVisitedTab(visitedTabs.value[0]);
    }
  }
}

const taskForm = reactive({
  symbols: ['XAUUSD', 'EURUSD', 'USDJPY', 'GBPJPY'],
  sourceMode: 'SYNTHETIC',
  aiMode: 'mock',
  demoHours: 48,
  threads: 4,
  exportFeatures: false
});

const activeDs = computed(() => store.dataSourcesState?.activeSource || store.sysStatus?.activeKlineSource || null);
const activeDsName = computed(() => activeDs.value?.name || 'Yahoo Finance 主节点');
const activeDsShortName = computed(() => {
  const n = activeDsName.value;
  return n.length > 13 ? n.slice(0, 13) + '…' : n;
});
const activeDsStatus = computed(() => String(activeDs.value?.status || 'UNKNOWN').toLowerCase());
const activeDsLatency = computed(() => activeDs.value?.latencyMs ?? null);
const autoSwitchOn = computed(() =>
  store.dataSourcesState
    ? Boolean(store.dataSourcesState.autoSwitchEnabled)
    : Boolean(store.sysStatus?.activeKlineSource?.autoSwitchEnabled ?? true)
);
const enabledDataSources = computed<any[]>(() =>
  (store.dataSourcesState?.sources || []).filter((s: any) => s.enabled)
);
const allInstrumentSymbols = computed(() =>
  store.instruments.length > 0
    ? store.instruments.map((i: any) => i.symbol)
    : ['XAUUSD', 'EURUSD', 'USDJPY', 'GBPJPY']
);

const filteredAlertList = computed(() =>
  store.activeLiveAlerts.filter((a) => {
    if (alertSymFilter.value !== 'ALL' && a.symbol !== alertSymFilter.value) return false;
    if (alertSevFilter.value !== 'ALL' && a.severity !== alertSevFilter.value) return false;
    return true;
  })
);

function openAlertDrawer() {
  store.alertDrawerOpen = true;
  store.markAlertsRead();
}

function goToAlertManager() {
  store.alertDrawerOpen = false;
  void router.push({ path: '/alerts', query: { tab: 'history' } });
}

function goToAiAudit() {
  store.aiDrawerOpen = false;
  void router.push({ path: '/ai-center', query: { tab: 'audit' } });
}

function jumpFromAlert(sig: any) {
  store.selectedChartSymbol = sig.symbol;
  store.selectedChartTf = sig.timeframe;
  store.alertDrawerOpen = false;
  void router.push('/chart');
}

const filteredAiList = computed(() => {
  let rows: any[] = [];
  for (const [sym, list] of Object.entries(store.allAiAssessments)) {
    if (aiFilterSym.value === 'ALL' || aiFilterSym.value === sym) {
      rows = rows.concat(list);
    }
  }
  if (aiFilterTf.value !== 'ALL') {
    rows = rows.filter((x) => x.timeframe === aiFilterTf.value);
  }
  return rows.sort((a, b) => b.utcTimestampMs - a.utcTimestampMs);
});

function onGlobalKeydown(e: KeyboardEvent) {
  if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === 'k') {
    e.preventDefault();
    cmdOpen.value = !cmdOpen.value;
  }
}

let clockTimer: number | null = null;
let rsiHealthTimer: number | null = null;
const refreshRsiBadgeHealth = () => {
  if (typeof document !== 'undefined' && document.hidden) return;
  void alphaRsiStore.refreshHealth(true);
};
const onVisibilityChange = () => {
  if (typeof document !== 'undefined' && !document.hidden) {
    void alphaRsiStore.refreshHealth(true);
  }
};
onMounted(() => {
  store.bootstrap();
  void favoriteStore.loadFromServer();
  void alphaRsiStore.refreshHealth(true);
  rsiHealthTimer = window.setInterval(refreshRsiBadgeHealth, 30_000);
  if (typeof document !== 'undefined') {
    document.addEventListener('visibilitychange', onVisibilityChange);
  }
  const updateClock = () => {
    utcClock.value = new Date().toISOString().slice(11, 19) + ' UTC';
  };
  updateClock();
  clockTimer = window.setInterval(updateClock, 1000);
  window.addEventListener('keydown', onGlobalKeydown);
  mobileMedia?.addEventListener('change', onWorkspaceViewportChange);
});

onUnmounted(() => {
  if (clockTimer) clearInterval(clockTimer);
  if (rsiHealthTimer) clearInterval(rsiHealthTimer);
  if (typeof document !== 'undefined') {
    document.removeEventListener('visibilitychange', onVisibilityChange);
  }
  window.removeEventListener('keydown', onGlobalKeydown);
  mobileMedia?.removeEventListener('change', onWorkspaceViewportChange);
  store.dispose();
});

async function submitTask() {
  if (taskForm.symbols.length === 0) {
    ElMessage.warning('请至少选择一个品种');
    return;
  }
  submittingTask.value = true;
  try {
    const res = await apiRequest('/tasks', 'POST', { ...taskForm });
    ElMessage.success(`已提交后台回测任务 ${res.taskId}`);
    store.newTaskDialogOpen = false;
    store.markTasksSubmitted();
    await store.refreshRunsAndTasks();
    void router.push({ path: '/tasks', query: { tab: 'queue' } });
  } catch (e: any) {
    ElMessage.error(`提交失败: ${e.message}`);
  } finally {
    submittingTask.value = false;
  }
}
</script>

<style scoped>
.admin-container {
  height: 100vh;
  width: 100vw;
  overflow: hidden;
  background: var(--bg-canvas);
}

/* Enterprise 3-Level Collapsible Sidebar */
.admin-aside {
  background: var(--bg-sidebar);
  backdrop-filter: var(--blur-vibrancy);
  -webkit-backdrop-filter: var(--blur-vibrancy);
  border-right: 1px solid var(--border-hairline);
  display: flex;
  flex-direction: column;
  transition: width 0.2s cubic-bezier(0.25, 0.8, 0.25, 1), background-color 0.2s ease;
  user-select: none;
}

.aside-brand {
  height: 52px;
  padding: 0 14px;
  display: flex;
  align-items: center;
  gap: 10px;
  flex-shrink: 0;
  border-bottom: 1px solid var(--border-hairline);
  cursor: pointer;
}

.brand-logo {
  width: 30px;
  height: 30px;
  border-radius: 8px;
  flex-shrink: 0;
  background: linear-gradient(145deg, var(--apple-blue), var(--apple-indigo));
  color: #ffffff;
  font-weight: 700;
  font-size: 12px;
  letter-spacing: -0.02em;
  display: flex;
  align-items: center;
  justify-content: center;
  box-shadow: 0 2px 6px rgba(10, 132, 255, 0.28);
}

.brand-meta { min-width: 0; }
.brand-title {
  font-size: 13.5px;
  font-weight: 700;
  letter-spacing: -0.015em;
  color: var(--text-primary);
  white-space: nowrap;
}
.brand-sub {
  font-size: 10.5px;
  color: var(--text-tertiary);
  white-space: nowrap;
  margin-top: 1px;
}

.aside-search {
  padding: 8px 10px 4px;
  flex-shrink: 0;
}

.aside-nav {
  --nav-top-pad: 4px;
  --nav-row-height: 38px;
  --fav-gear-size: 28px;
  --fav-gear-end: 35px;
  position: relative;
  flex: 1;
  overflow-y: auto;
  overflow-x: hidden;
  padding: var(--nav-top-pad) 0 10px;
}

.admin-tree-menu {
  border-right: none !important;
  background: transparent !important;
  --el-menu-bg-color: transparent;
  --el-menu-hover-bg-color: var(--bg-hover);
  --el-menu-text-color: var(--text-secondary);
  --el-menu-active-color: var(--apple-blue);
  --el-menu-item-height: var(--nav-row-height);
  --el-menu-sub-item-height: 34px;
  --el-menu-base-level-padding: 14px;
  --el-menu-level-padding: 14px;
}

.admin-tree-menu :deep(.el-sub-menu__title) {
  font-size: 13px;
  font-weight: 600;
  color: var(--text-primary);
  height: var(--nav-row-height);
  line-height: var(--nav-row-height);
}

.admin-tree-menu :deep(.el-sub-menu .el-sub-menu__title) {
  font-size: 12.5px;
  font-weight: 500;
  color: var(--text-secondary);
  height: 34px;
  line-height: 34px;
}

.admin-tree-menu :deep(.el-menu-item) {
  font-size: 12.5px;
  font-weight: 500;
  position: relative;
  height: 34px;
  line-height: 34px;
}

.admin-tree-menu :deep(.el-menu-item.is-active) {
  background: var(--bg-active);
  color: var(--apple-blue);
  font-weight: 600;
}

.admin-tree-menu :deep(.el-menu-item.is-active::before) {
  content: '';
  position: absolute;
  left: 0;
  top: 6px;
  bottom: 6px;
  width: 3px;
  border-radius: 0 3px 3px 0;
  background: var(--apple-blue);
}

.branch-icon {
  font-size: 14px !important;
  opacity: 0.85;
}

.leaf-dot {
  width: 5px;
  height: 5px;
  border-radius: 50%;
  background: currentColor;
  opacity: 0.45;
  margin-right: 8px;
  flex-shrink: 0;
}

.admin-tree-menu :deep(.el-menu-item.is-active) .leaf-dot {
  opacity: 1;
}

.fav-star-icon {
  color: var(--apple-orange, #ff9f0a);
}

.fav-leaf-icon {
  font-size: 14px !important;
  opacity: 0.85;
}

.fav-empty-hint {
  padding: 6px 16px 8px 38px;
  font-size: 11.5px;
  color: var(--text-tertiary);
}

.has-fav-gear :deep(.fav-sub-menu > .el-sub-menu__title) {
  padding-inline-end: calc(var(--fav-gear-end) + var(--fav-gear-size) + 4px);
}

.fav-config-button {
  position: absolute;
  z-index: 1;
  inset-block-start: calc(var(--nav-top-pad) + (var(--nav-row-height) - var(--fav-gear-size)) / 2);
  inset-inline-end: var(--fav-gear-end);
  display: grid;
  place-items: center;
  width: var(--fav-gear-size);
  height: var(--fav-gear-size);
  padding: 0;
  border: 0;
  border-radius: 6px;
  background: transparent;
  color: var(--text-secondary);
  cursor: pointer;
}
.fav-config-button .el-icon { font-size: 14px; }
.fav-config-button:hover,
.fav-config-button:focus-visible {
  background: var(--bg-hover);
  color: var(--apple-blue);
}
.fav-config-button:focus-visible { outline: 2px solid currentColor; outline-offset: -2px; }

.menu-item-text {
  flex: 1;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.menu-badge {
  font-size: 10px;
  font-weight: 600;
  line-height: 1;
  padding: 2px 6px;
  border-radius: 999px;
  margin-left: 6px;
  margin-right: 14px;
}
.menu-badge.danger {
  background: var(--tint-red);
  color: var(--apple-red);
}
.menu-badge.primary {
  background: var(--tint-blue);
  color: var(--apple-blue);
}

.aside-footer {
  padding: 9px 14px 11px;
  border-top: 1px solid var(--border-hairline);
  display: flex;
  flex-direction: column;
  gap: 3px;
  flex-shrink: 0;
}
.aside-status-row {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 11.5px;
  color: var(--text-secondary);
}
.aside-clock {
  font-size: 11px;
  color: var(--text-tertiary);
  padding-left: 16px;
}
.api-dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  flex-shrink: 0;
}
.api-dot.up {
  background: var(--apple-green);
  box-shadow: 0 0 8px var(--tint-green-border);
}
.api-dot.down { background: var(--apple-red); }
.api-text { white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }

/* Right Workspace & Header */
.right-shell {
  min-width: 0;
  display: flex;
  flex-direction: column;
  background: var(--bg-canvas);
}

.admin-header {
  height: 52px;
  background: var(--bg-toolbar);
  backdrop-filter: var(--blur-vibrancy);
  -webkit-backdrop-filter: var(--blur-vibrancy);
  border-bottom: 1px solid var(--border-hairline);
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 0 16px;
  z-index: 20;
}

.hdr-left {
  display: flex;
  align-items: center;
  gap: 10px;
  min-width: 0;
}

.admin-breadcrumb {
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.cmd-trigger-btn {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  height: 28px;
  padding: 0 9px;
  border-radius: 8px;
  border: 1px solid var(--border-hairline);
  background: var(--bg-subtle);
  color: var(--text-tertiary);
  font-size: 12px;
  cursor: pointer;
  margin-left: 4px;
  transition: background-color 0.14s ease, border-color 0.14s ease, color 0.14s ease;
}
.cmd-trigger-btn:hover {
  background: var(--bg-hover);
  border-color: var(--border-strong);
  color: var(--text-primary);
}
.cmd-trigger-kbd {
  font-size: 10px;
  padding: 1px 5px;
  border-radius: 4px;
  background: var(--bg-card);
  border: 1px solid var(--border-hairline);
  color: var(--text-tertiary);
}

.hdr-right {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-shrink: 0;
}

.hdr-sep {
  width: 1px;
  height: 18px;
  background: var(--border-hairline);
  margin: 0 2px;
}

/* TagsView Bar */
.tags-view-bar {
  height: 34px;
  background: var(--bg-card);
  border-bottom: 1px solid var(--border-hairline);
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 0 12px;
  gap: 8px;
  flex-shrink: 0;
}
.tags-scroll {
  display: flex;
  align-items: center;
  gap: 6px;
  overflow-x: auto;
  scrollbar-width: none;
  flex: 1;
  min-width: 0;
}
.tags-scroll::-webkit-scrollbar { display: none; }
.tag-tab {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  height: 24px;
  padding: 0 9px;
  border-radius: 6px;
  border: 1px solid var(--border-hairline);
  background: var(--bg-subtle);
  color: var(--text-secondary);
  font-size: 11.5px;
  font-weight: 500;
  white-space: nowrap;
  cursor: pointer;
  transition: background-color 0.12s ease, border-color 0.12s ease, color 0.12s ease;
}
.tag-tab:hover {
  background: var(--bg-hover);
  color: var(--text-primary);
}
.tag-tab.active {
  background: var(--tint-blue);
  border-color: var(--tint-blue-border);
  color: var(--apple-blue);
  font-weight: 600;
}
.tag-tab-dot {
  width: 5px;
  height: 5px;
  border-radius: 50%;
  background: transparent;
}
.tag-tab.active .tag-tab-dot {
  background: var(--apple-blue);
}
.tag-tab-close {
  font-size: 13px;
  line-height: 1;
  opacity: 0.6;
  padding: 0 2px;
  border-radius: 4px;
}
.tag-tab-close:hover {
  opacity: 1;
  background: var(--bg-hover);
}
.tags-more-btn {
  width: 24px;
  height: 24px;
  border-radius: 6px;
  border: 1px solid var(--border-hairline);
  background: var(--bg-subtle);
  color: var(--text-secondary);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  cursor: pointer;
}
.tags-more-btn:hover {
  background: var(--bg-hover);
  color: var(--text-primary);
}

.icon-btn {
  position: relative;
  width: 30px;
  height: 30px;
  border-radius: 8px;
  border: 1px solid var(--border-hairline);
  background: var(--bg-subtle);
  color: var(--text-secondary);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  cursor: pointer;
  font-size: 15px;
  transition: background-color 0.15s ease, color 0.15s ease, border-color 0.15s ease, transform 0.1s ease;
}
.icon-btn:hover {
  background: var(--bg-hover);
  color: var(--text-primary);
  border-color: var(--border-strong);
}
.icon-btn:active { transform: scale(0.95); }
.sync-btn.spinning .el-icon { animation: spin360 0.9s linear infinite; }
@keyframes spin360 { from { transform: rotate(0deg); } to { transform: rotate(360deg); } }

.icon-badge {
  position: absolute;
  top: -5px;
  right: -5px;
  min-width: 16px;
  height: 16px;
  padding: 0 4px;
  border-radius: 999px;
  background: var(--apple-red);
  color: #ffffff;
  font-size: 10px;
  font-weight: 700;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  line-height: 1;
}

.status-cluster { display: inline-flex; align-items: center; gap: 6px; }
.stream-pill {
  height: 30px;
  display: inline-flex;
  align-items: center;
  gap: 7px;
  padding: 0 11px;
  border-radius: 999px;
  background: var(--bg-subtle);
  border: 1px solid var(--border-hairline);
  color: var(--text-primary);
  font-size: 12px;
  cursor: pointer;
  transition: background-color 0.15s ease, border-color 0.15s ease;
}
.stream-pill:hover { background: var(--bg-hover); border-color: var(--border-strong); }
.stream-pill.ds-healthy { border-color: var(--tint-green-border); }
.stream-pill.ds-degraded { border-color: var(--tint-orange-border); }
.stream-pill.ds-unhealthy { border-color: var(--tint-red-border); }

.live-dot { width: 7px; height: 7px; border-radius: 50%; background: var(--text-tertiary); flex-shrink: 0; }
.live-dot.pulsing {
  background: var(--apple-green);
  box-shadow: 0 0 8px var(--tint-green-border);
  animation: livePulse 1.8s ease-in-out infinite;
}
@keyframes livePulse { 0%, 100% { opacity: 1; transform: scale(1); } 50% { opacity: 0.4; transform: scale(0.84); } }
.stream-state { font-size: 11px; font-weight: 700; letter-spacing: 0.03em; color: var(--apple-green); }
.stream-sep { width: 1px; height: 12px; background: var(--border-color); }
.ds-name { font-weight: 500; max-width: 118px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; color: var(--text-primary); }
.stream-rate { font-size: 10.5px; color: var(--text-tertiary); }

.ai-pill-btn {
  height: 30px;
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 0 11px;
  border-radius: 8px;
  background: var(--tint-purple);
  border: 1px solid var(--tint-purple-border);
  color: var(--apple-purple);
  font-size: 12px;
  font-weight: 600;
  cursor: pointer;
  transition: filter 0.15s ease, transform 0.1s ease;
}
.ai-pill-btn:hover { filter: brightness(1.1); }
.ai-pill-btn:active { transform: scale(0.97); }
.ai-spark { font-size: 12px; }
.ai-count { font-size: 11px; opacity: 0.85; }

.compact-workspace-shell .admin-aside {
  position: fixed;
  inset: 52px auto 0 0;
  z-index: 21;
  max-width: calc(100vw - 36px);
  box-shadow: var(--shadow-card);
}
.compact-workspace-shell .admin-main { padding: 10px; }
.compact-workspace-shell .admin-header { padding: 0 8px; gap: 6px; }
.compact-workspace-shell .hdr-left,
.compact-workspace-shell .hdr-right { gap: 4px; }
.compact-workspace-shell .status-cluster,
.compact-workspace-shell .mt5-mini-pill { display: none; }
.compact-workspace-shell .admin-breadcrumb { min-width: 0; }
.compact-workspace-shell .hdr-left > .icon-btn,
.compact-workspace-shell .cmd-trigger-btn { flex-shrink: 0; }

.admin-main {
  background: var(--bg-canvas);
  padding: 16px 20px;
  overflow-y: auto;
}

/* Popover & Drawer Internals */
.ds-pop { display: flex; flex-direction: column; gap: 11px; }
.ds-pop-hdr {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  border-bottom: 1px solid var(--border-hairline);
  padding-bottom: 9px;
}
.ds-pop-title { font-weight: 600; font-size: 13.5px; color: var(--text-primary); }
.ds-pop-sub { font-size: 11.5px; color: var(--text-secondary); margin-top: 2px; }
.ds-pop-section { display: flex; justify-content: space-between; align-items: center; gap: 8px; }
.ds-pop-lbl { font-size: 12px; color: var(--text-secondary); font-weight: 500; }
.ds-pop-toggle {
  display: flex;
  justify-content: space-between;
  align-items: center;
  padding: 8px 10px;
  border-radius: 10px;
  background: var(--bg-subtle);
  border: 1px solid var(--border-hairline);
  font-size: 12px;
  color: var(--text-primary);
}
.ds-pop-list { display: flex; flex-direction: column; gap: 6px; max-height: 220px; overflow-y: auto; }
.ds-pop-row {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
  padding: 8px 10px;
  border-radius: 10px;
  background: var(--bg-subtle);
  border: 1px solid var(--border-hairline);
}
.ds-pop-row.active { border-color: var(--tint-green-border); background: var(--tint-green); }
.ds-pop-row-left { display: flex; align-items: center; gap: 8px; min-width: 0; }
.ds-dot { width: 7px; height: 7px; border-radius: 50%; flex-shrink: 0; background: var(--text-tertiary); }
.dot-HEALTHY { background: var(--apple-green); box-shadow: 0 0 6px var(--tint-green-border); }
.dot-DEGRADED { background: var(--apple-orange); }
.dot-UNHEALTHY { background: var(--apple-red); box-shadow: 0 0 6px var(--tint-red-border); }
.dot-DISABLED { background: var(--text-tertiary); }
.ds-pop-row-name { font-size: 12.5px; font-weight: 600; color: var(--text-primary); }
.ds-pop-row-meta { font-size: 10.5px; color: var(--text-secondary); }
.ds-pop-foot {
  display: flex;
  justify-content: space-between;
  gap: 8px;
  padding-top: 8px;
  border-top: 1px solid var(--border-hairline);
}

.form-row-2 { display: grid; grid-template-columns: 1fr 1fr; gap: 12px; }
.drawer-filters { display: flex; gap: 8px; margin-bottom: 12px; }
.drawer-list { display: flex; flex-direction: column; gap: 10px; }
.text-danger { color: var(--apple-red); font-weight: 600; }

.ai-card {
  background: var(--bg-card);
  border: 1px solid var(--border-hairline);
  border-radius: 12px;
  padding: 12px 14px;
}
.ai-card.veto { border-color: var(--tint-orange-border); }
.ai-card-top { display: flex; justify-content: space-between; align-items: center; gap: 8px; margin-bottom: 6px; }
.ai-verdict { font-size: 12.5px; color: var(--text-primary); margin-bottom: 6px; }
.ai-tags { display: flex; gap: 6px; flex-wrap: wrap; margin-bottom: 6px; }
.ai-pattern-pill {
  font-size: 11px;
  font-weight: 600;
  padding: 2px 8px;
  border-radius: 6px;
  background: var(--tint-purple);
  color: var(--apple-purple);
  border: 1px solid var(--tint-purple-border);
}
.ai-reason { font-size: 12.5px; color: var(--text-secondary); line-height: 1.5; }
.ai-foot { font-size: 10.5px; color: var(--text-tertiary); margin-top: 7px; }

.alert-pref-bar {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-bottom: 10px;
  padding-bottom: 10px;
  border-bottom: 1px solid var(--border-hairline);
}
.drawer-scope-note { font-size: 11.5px; color: var(--text-secondary); margin-bottom: 10px; }
.alert-card {
  background: var(--bg-card);
  border: 1px solid var(--border-hairline);
  border-left: 3px solid var(--apple-blue);
  border-radius: 11px;
  padding: 10px 13px;
  cursor: pointer;
  transition: border-color 0.14s ease, background-color 0.14s ease, transform 0.12s ease;
}
.alert-card:hover { background: var(--bg-hover); border-color: var(--border-strong); transform: translateY(-1px); }
.alert-card.sev-HIGH { border-left-color: var(--apple-red); }
.alert-card.sev-MEDIUM { border-left-color: var(--apple-orange); }
.alert-card-title-row { display: flex; align-items: center; gap: 7px; color: var(--text-primary); }

.mt5-mini-pill {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  height: 28px;
  padding: 0 10px;
  border-radius: var(--radius-pill);
  border: 1px solid var(--border-color);
  background: var(--bg-subtle);
  color: var(--text-primary);
  font-size: 11.5px;
  font-weight: 600;
  cursor: pointer;
  transition: background-color 0.14s ease, border-color 0.14s ease;
}
.mt5-mini-pill:hover { background: var(--bg-hover); border-color: var(--border-strong); }
.mt5-mini-dot { width: 7px; height: 7px; border-radius: 50%; background: var(--apple-green); }
.mt5-mini-pill.offline { border-color: var(--tint-red-border); background: var(--tint-red); }
.mt5-mini-pill.offline .mt5-mini-dot { background: var(--apple-red); }
.mt5-mini-sep { width: 1px; height: 11px; background: var(--border-strong); }
.mt5-mini-pill.pos .mt5-mini-pnl { color: var(--apple-green); }
.mt5-mini-pill.neg .mt5-mini-pnl { color: var(--apple-red); }

@media (max-width: 1180px) {
  .cmd-trigger-text,
  .cmd-trigger-kbd { display: none; }
}
</style>

<style>
.fav-menu-popper .fav-empty-hint {
  padding: 8px 16px;
  font-size: 12px;
  color: var(--text-tertiary);
}

.fav-menu-popper .fav-leaf-icon {
  font-size: 14px;
  margin-right: 8px;
}

.fav-menu-popper .menu-badge {
  font-size: 10px;
  font-weight: 600;
  line-height: 1;
  padding: 2px 6px;
  border-radius: 999px;
  margin-left: 8px;
}

.fav-menu-popper .menu-badge.danger {
  background: var(--tint-red);
  color: var(--apple-red);
}

.fav-menu-popper .menu-badge.primary {
  background: var(--tint-blue);
  color: var(--apple-blue);
}
</style>
