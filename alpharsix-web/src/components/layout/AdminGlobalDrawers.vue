<template>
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
        @change="(v: string | number | boolean) => store.toggleDesktopNotify(Boolean(v))"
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
</template>

<script setup lang="ts">
import { computed, reactive, ref } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { ElMessage } from 'element-plus';
import { useAlpharsixStore } from '@/stores/alpharsixStore';
import { apiRequest, TFS, tfLabel, DIR_ICON, formatUtc, formatBjt } from '@/api/client';
import type { LiveAlert } from '@/types/alpharsix';
import CopilotPagePanel from '@/components/CopilotPagePanel.vue';

const route = useRoute();
const router = useRouter();
const store = useAlpharsixStore();

const submittingTask = ref(false);
const aiFilterSym = ref('ALL');
const aiFilterTf = ref('ALL');
const alertSymFilter = ref('ALL');
const alertSevFilter = ref('ALL');

const taskForm = reactive({
  symbols: ['XAUUSD', 'EURUSD', 'USDJPY', 'GBPJPY'],
  sourceMode: 'SYNTHETIC',
  aiMode: 'mock',
  demoHours: 48,
  threads: 4,
  exportFeatures: false
});

const allInstrumentSymbols = computed(() =>
  store.instruments.length > 0
    ? store.instruments.map((i) => i.symbol)
    : ['XAUUSD', 'EURUSD', 'USDJPY', 'GBPJPY']
);

const filteredAlertList = computed(() =>
  store.activeLiveAlerts.filter((a) => {
    if (alertSymFilter.value !== 'ALL' && a.symbol !== alertSymFilter.value) return false;
    if (alertSevFilter.value !== 'ALL' && a.severity !== alertSevFilter.value) return false;
    return true;
  })
);

const filteredAiList = computed(() => {
  let rows: Array<Record<string, unknown>> = [];
  for (const [sym, list] of Object.entries(store.allAiAssessments)) {
    if (aiFilterSym.value === 'ALL' || aiFilterSym.value === sym) {
      rows = rows.concat(list);
    }
  }
  if (aiFilterTf.value !== 'ALL') {
    rows = rows.filter((x) => x.timeframe === aiFilterTf.value);
  }
  return rows.sort((a, b) => Number(b.utcTimestampMs || 0) - Number(a.utcTimestampMs || 0));
});

function goToAlertManager() {
  store.alertDrawerOpen = false;
  void router.push({ path: '/alerts', query: { tab: 'history' } });
}

function goToAiAudit() {
  store.aiDrawerOpen = false;
  void router.push({ path: '/ai-center', query: { tab: 'audit' } });
}

function jumpFromAlert(sig: LiveAlert) {
  if (sig.symbol) store.selectedChartSymbol = sig.symbol;
  if (sig.timeframe) store.selectedChartTf = sig.timeframe;
  store.alertDrawerOpen = false;
  void router.push('/chart');
}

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
  } catch (err: unknown) {
    ElMessage.error(`提交失败: ${err instanceof Error ? err.message : String(err)}`);
  } finally {
    submittingTask.value = false;
  }
}
</script>

<style scoped>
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
</style>
