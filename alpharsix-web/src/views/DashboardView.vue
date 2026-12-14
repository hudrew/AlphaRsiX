<template>
  <div class="page-section">
    <MacroWindBar />

    <div class="kpi-grid">
      <div class="kpi-box">
        <div class="kpi-label">当前活跃批次 (Active Run)</div>
        <div class="kpi-val kpi-run-id">{{ store.manifest?.runId || '暂无数据' }}</div>
        <div class="kpi-sub">
          ConfigHash: {{ store.manifest?.configHash?.slice(0, 12) || '--' }} · v{{ store.manifest?.engineVersion || '1.0.0' }}
        </div>
      </div>
      <div class="kpi-box">
        <div class="kpi-label">已配置品种 / 当前运行品种</div>
        <div class="kpi-val">
          {{ store.sysStatus?.instrumentCount ?? 12 }}
          <span class="kpi-val-muted">/ {{ symbols.length }} 运行</span>
        </div>
        <div class="kpi-sub">4 类波动画像 · 零硬编码驱动</div>
      </div>
      <div class="kpi-box">
        <div class="kpi-label">全 8 周期切态事件总数</div>
        <div class="kpi-val">{{ totalEvents.toLocaleString() }}</div>
        <div class="kpi-sub">M1(L1) + M5~H1(L2) + H4/D1(L3)</div>
      </div>
      <div class="kpi-box">
        <div class="kpi-label">AI 认知复核 / SHA-256 缓存</div>
        <div class="kpi-val kpi-ai-val">
          {{ store.totalAiCount }}
          <span class="kpi-val-muted">/ {{ store.sysStatus?.aiCacheEntries ?? 0 }} 缓存</span>
        </div>
        <div class="kpi-sub">模式: {{ store.manifest?.aiMode || store.sysStatus?.aiMode || 'mock' }} · 时间/绝对价脱敏</div>
      </div>
      <div class="kpi-box">
        <div class="kpi-label">Java 25 运行态堆内存</div>
        <div class="kpi-val">{{ store.sysStatus ? `${store.sysStatus.heapUsedMb} MB` : '--' }}</div>
        <div class="kpi-sub">
          上限 {{ store.sysStatus?.heapMaxMb ?? 1024 }} MB · 时区 {{ store.sysStatus?.timezone || 'UTC' }}
        </div>
      </div>
    </div>

    <SessionBriefingPanel />

    <CrossSymbolRadarPanel :compact="true" :max-opportunities="3" />

    <div class="grid-2">
      <el-card shadow="never">
        <template #header>
          <div class="card-hdr">
            <span class="card-hdr-title">当前活跃批次品种表现快览</span>
            <div>
              <el-button size="small" @click="store.openReport('active', 'summary')">Markdown 汇总报告</el-button>
              <el-button size="small" type="primary" @click="router.push('/matrix')">全景矩阵 →</el-button>
            </div>
          </div>
        </template>
        <el-table :data="symbols" stripe size="small" empty-text="尚未生成回测批次，请点击右上角「新建回测任务」">
          <el-table-column prop="symbol" label="品种" width="95">
            <template #default="{ row }"><b>{{ row.symbol }}</b></template>
          </el-table-column>
          <el-table-column prop="profile" label="波动画像" min-width="145">
            <template #default="{ row }"><el-tag size="small" effect="dark">{{ row.profile }}</el-tag></template>
          </el-table-column>
          <el-table-column prop="totalEvents" label="切态事件" width="85" />
          <el-table-column prop="aiAssessmentsCount" label="AI 复核" width="80" />
          <el-table-column label="快捷联动" width="185">
            <template #default="{ row }">
              <el-button link type="primary" size="small" @click="jumpChart(row.symbol)">K线</el-button>
              <el-button link type="success" size="small" @click="jumpScore(row.symbol)">评估</el-button>
              <el-button link type="info" size="small" @click="store.openReport('active', row.symbol)">报告</el-button>
            </template>
          </el-table-column>
        </el-table>
      </el-card>

      <el-card shadow="never">
        <template #header>
          <div class="card-hdr">
            <span class="card-hdr-title">最近回测任务队列</span>
            <el-button size="small" @click="router.push('/tasks')">全部任务与批次 →</el-button>
          </div>
        </template>
        <el-table :data="store.tasks.slice(0, 6)" stripe size="small" empty-text="当前无新建后台任务，已自动加载最新活跃批次">
          <el-table-column prop="taskId" label="任务ID" width="120">
            <template #default="{ row }"><code class="mono">{{ row.taskId }}</code></template>
          </el-table-column>
          <el-table-column label="状态" width="90">
            <template #default="{ row }">
              <el-tag
                size="small"
                effect="dark"
                :type="row.status === 'COMPLETED' ? 'success' : row.status === 'FAILED' ? 'danger' : 'warning'"
              >
                {{ row.status }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column label="品种">
            <template #default="{ row }">{{ (row.symbols || []).join(', ') }}</template>
          </el-table-column>
          <el-table-column prop="aiMode" label="AI模式" width="80" />
        </el-table>
      </el-card>
    </div>

    <el-card shadow="never">
      <template #header>
        <div class="card-hdr">
          <div style="display: flex; align-items: center; gap: 8px">
            <span class="card-hdr-title">近期影响黄金 (XAUUSD) 的重磅财经日历</span>
            <el-tag v-if="store.imminent24hGoldCount > 0" type="danger" size="small" effect="dark">
              24h 内有 {{ store.imminent24hGoldCount }} 个高危事件
            </el-tag>
          </div>
          <el-button size="small" type="warning" plain @click="router.push('/calendar')">
            进入日历与指标联动预判 →
          </el-button>
        </div>
      </template>
      <el-table
        :data="store.upcomingGoldEvents.slice(0, 5)"
        stripe
        size="small"
        empty-text="暂无即将到来的黄金高危事件，点击右上角进入财经日历同步"
      >
        <el-table-column label="北京时间 (BJT)" width="155">
          <template #default="{ row }"><code class="mono">{{ formatBjt(row.eventUtcMs) }}</code></template>
        </el-table-column>
        <el-table-column label="级别" width="84">
          <template #default="{ row }">
            <el-tag size="small" effect="dark" :type="row.importance === 'HIGH' ? 'danger' : 'warning'">
              {{ row.importance }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="eventName" label="财经数据 / 大事件" min-width="240" />
        <el-table-column label="前值 / 预期" width="150">
          <template #default="{ row }">
            <span class="mono">{{ row.previous || '--' }} / <b class="forecast-val">{{ row.forecast || '--' }}</b></span>
          </template>
        </el-table-column>
        <el-table-column label="黄金敏感度" width="115">
          <template #default="{ row }">
            <el-tag size="small" effect="plain" :type="row.goldSensitivity === 'EXTREME' ? 'danger' : 'warning'">
              {{ row.goldSensitivity }}
            </el-tag>
          </template>
        </el-table-column>
      </el-table>
    </el-card>

    <el-card shadow="never">
      <template #header>
        <div class="card-hdr">
          <span class="card-hdr-title">系统工程红线与双速架构护栏</span>
          <span class="hdr-sub">Vue 3 + Element Plus + ECharts · Java 25 模块化单体</span>
        </div>
      </template>
      <div class="guard-grid">
        <div class="guard-item">
          <div class="guard-title">✓ 编译期物理隔离零未来函数</div>
          <div class="guard-desc">alpharsix-engine 仅依赖 alpharsix-common，8 周期前缀不变性单测强制 bit-for-bit 一致</div>
        </div>
        <div class="guard-item">
          <div class="guard-title">✓ 双速 AI 解耦与 HALT 不可解除锁</div>
          <div class="guard-desc">onTick 零网络 IO；Spring AI Alibaba 2.0 + LangChain4j 异步复核，严禁解除量化 HALT</div>
        </div>
        <div class="guard-item">
          <div class="guard-title">✓ Prompt 时间与绝对价脱敏</div>
          <div class="guard-desc">仅传入相对步长 T-20..T0 与 ATR 归一化序列，阻断大模型记忆历史价格作弊</div>
        </div>
        <div class="guard-item">
          <div class="guard-title">✓ 三层品种继承与防过拟合纪律</div>
          <div class="guard-desc">global defaults → 4 类 InstrumentProfile → symbolOverrides，pipSize 与 rawTickSize 解耦</div>
        </div>
      </div>
    </el-card>
  </div>
</template>

<script setup lang="ts">
import { computed } from 'vue';
import { useRouter } from 'vue-router';
import { useAlpharsixStore } from '@/stores/alpharsixStore';
import { formatBjt } from '@/api/client';
import MacroWindBar from '@/components/MacroWindBar.vue';
import SessionBriefingPanel from '@/components/SessionBriefingPanel.vue';
import CrossSymbolRadarPanel from '@/components/CrossSymbolRadarPanel.vue';

const router = useRouter();
const store = useAlpharsixStore();

const symbols = computed<any[]>(() => store.manifest?.symbols || []);
const totalEvents = computed(() => symbols.value.reduce((acc, s) => acc + (s.totalEvents || 0), 0));

function jumpChart(sym: string) {
  store.selectedChartSymbol = sym;
  store.selectedChartTf = 'MICRO';
  router.push('/chart');
}

function jumpScore(sym: string) {
  store.selectedScoreSymbol = sym;
  store.selectedScoreTf = 'MICRO';
  router.push('/scorecard');
}
</script>

<style scoped>
.grid-2 { display: grid; grid-template-columns: repeat(auto-fit, minmax(460px, 1fr)); gap: 14px; }
.guard-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(240px, 1fr)); gap: 10px; }
.guard-item {
  background: var(--bg-subtle);
  border: 1px solid var(--border-hairline);
  border-radius: 12px;
  padding: 12px 14px;
}
.guard-title { color: var(--apple-green); font-weight: 600; font-size: 12.5px; margin-bottom: 4px; }
.guard-desc { color: var(--text-secondary); font-size: 11.5px; line-height: 1.5; }
.kpi-run-id { font-size: 15px; color: var(--apple-blue); word-break: break-all; }
.kpi-ai-val { color: var(--apple-purple); }
.kpi-val-muted { font-size: 13px; font-weight: 500; color: var(--text-tertiary); }
.forecast-val { color: var(--apple-orange); }
.hdr-sub { font-size: 12px; color: var(--text-tertiary); }
</style>
