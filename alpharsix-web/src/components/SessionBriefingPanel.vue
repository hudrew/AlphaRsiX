<template>
  <el-card shadow="never" class="brief-card">
    <template #header>
      <div class="card-hdr" style="flex-wrap: wrap; gap: 8px">
        <div style="display: flex; align-items: center; gap: 8px">
          <span class="card-hdr-title">✦ 私人 AI 三盘前瞻作战计划（亚 / 欧 / 美盘）</span>
          <el-tag v-if="activeBrief" size="small" effect="dark" :type="biasTagType(activeBrief.marketBias)">
            {{ activeBrief.sessionLabel }} · {{ activeBrief.marketBias }}
          </el-tag>
        </div>
        <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap">
          <el-select v-model="selectedSymbol" size="small" style="width: 108px">
            <el-option v-for="s in symbolList" :key="s" :label="s" :value="s" />
          </el-select>
          <el-select v-model="selectedSession" size="small" style="width: 115px">
            <el-option label="自动时段" value="AUTO" />
            <el-option label="亚盘前瞻" value="ASIA" />
            <el-option label="欧盘前瞻" value="LONDON" />
            <el-option label="美盘前瞻" value="NEW_YORK" />
          </el-select>
          <el-checkbox v-model="pushWebhook" size="small">推送Webhook</el-checkbox>
          <el-button size="small" type="primary" :loading="generating" @click="generate(false)">
            生成前瞻
          </el-button>
          <el-button size="small" plain :loading="generating" @click="generate(true)">
            强制重算
          </el-button>
        </div>
      </div>
    </template>

    <div v-if="activeBrief" class="brief-body">
      <div class="brief-headline">
        <span class="hl-text">{{ activeBrief.headline }}</span>
        <span class="mono hl-meta">
          {{ activeBrief.generatedAtBjt }} · {{ activeBrief.generatedBy }}
          <span v-if="activeBrief.fromCache"> (缓存命中)</span>
        </span>
      </div>

      <div class="brief-macro">
        <b>🌐 宏观主线：</b>{{ activeBrief.macroThemeCn }}
      </div>

      <div v-if="(activeBrief.keyFocusPoints || []).length" class="brief-points">
        <div v-for="(pt, idx) in activeBrief.keyFocusPoints" :key="idx" class="pt-row">
          <span class="pt-idx mono">{{ idx + 1 }}</span>
          <span>{{ pt }}</span>
        </div>
      </div>

      <div class="brief-scenarios">
        <div class="scen-box bull">
          <div class="scen-title">▲ 多头情景推演</div>
          <div class="scen-text">{{ activeBrief.bullScenarioCn }}</div>
        </div>
        <div class="scen-box bear">
          <div class="scen-title">▼ 空头情景推演</div>
          <div class="scen-text">{{ activeBrief.bearScenarioCn }}</div>
        </div>
      </div>

      <div class="brief-risk">
        <b>🛡 黑窗与风控提醒：</b>{{ activeBrief.riskWarningCn }}
      </div>

      <div v-if="briefings.length > 1" class="brief-history">
        <span class="hist-lbl">历史存档：</span>
        <button
          v-for="b in briefings.slice(0, 8)"
          :key="b.briefingId"
          class="hist-pill mono"
          :class="{ active: activeBrief.briefingId === b.briefingId }"
          @click="activeBrief = b"
        >
          {{ b.dateBjt.slice(5) }} {{ b.sessionLabel.slice(0, 2) }} · {{ b.symbol }}
        </button>
      </div>
    </div>

    <div v-else class="brief-empty">
      尚未生成本时段三盘前瞻。点击右上角「生成前瞻」，系统将自动融合当前 8 周期行情状态、关键点位共振带、DXY/美债/VIX 宏观风向与今日高危日历输出专属作战计划。
    </div>
  </el-card>
</template>

<script setup lang="ts">
import { ref, computed, onMounted } from 'vue';
import { ElMessage } from 'element-plus';
import { useAlpharsixStore } from '@/stores/alpharsixStore';
import { apiRequest } from '@/api/client';
import { getErrorMessage, reportClientIssue } from '@/utils/diagnostics';
import type { SessionBriefing } from '@/types/alpharsix';

const store = useAlpharsixStore();
const briefings = ref<SessionBriefing[]>([]);
const activeBrief = ref<SessionBriefing | null>(null);
const selectedSymbol = ref('XAUUSD');
const selectedSession = ref('AUTO');
const pushWebhook = ref(false);
const generating = ref(false);

const symbolList = computed(() => {
  const syms = store.activeSymbols;
  return syms.length ? syms : ['XAUUSD', 'EURUSD', 'USDJPY', 'GBPJPY'];
});

function biasTagType(bias?: string) {
  if (bias === 'BULLISH') return 'success';
  if (bias === 'BEARISH') return 'danger';
  return 'warning';
}

async function loadList() {
  try {
    const res = await apiRequest<{ briefings?: SessionBriefing[] }>('/briefings');
    briefings.value = res.briefings || [];
    if (briefings.value.length && !activeBrief.value) {
      activeBrief.value = briefings.value[0];
    }
  } catch (err: unknown) {
    reportClientIssue('SessionBriefingPanel:loadList', err);
  }
}

async function generate(force: boolean) {
  generating.value = true;
  try {
    const rec = await apiRequest<SessionBriefing>('/briefings/generate', 'POST', {
      session: selectedSession.value,
      symbol: selectedSymbol.value,
      force,
      pushWebhook: pushWebhook.value
    });
    activeBrief.value = rec;
    await loadList();
    ElMessage.success(rec.fromCache ? '已命中今日同盘口前瞻缓存（如需更新请点强制重算）' : '已生成最新三盘前瞻作战计划');
  } catch (e: unknown) {
    ElMessage.error(`前瞻生成失败: ${getErrorMessage(e)}`);
  } finally {
    generating.value = false;
  }
}

onMounted(loadList);
</script>

<style scoped>
.brief-body { display: flex; flex-direction: column; gap: 12px; }
.brief-headline {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
  padding-bottom: 10px;
  border-bottom: 1px solid var(--border-hairline);
}
.hl-text { font-size: 15px; font-weight: 600; letter-spacing: -0.01em; color: var(--text-primary); }
.hl-meta { font-size: 11px; color: var(--text-tertiary); }
.brief-macro {
  font-size: 12.5px;
  color: var(--text-primary);
  background: var(--bg-subtle);
  padding: 10px 13px;
  border-radius: 10px;
  border-left: 3px solid var(--apple-blue);
  line-height: 1.55;
}
.brief-points { display: flex; flex-direction: column; gap: 6px; }
.pt-row { display: flex; align-items: flex-start; gap: 9px; font-size: 12.5px; color: var(--text-primary); line-height: 1.5; }
.pt-idx {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-width: 19px;
  height: 19px;
  border-radius: 50%;
  background: var(--tint-blue);
  color: var(--apple-blue);
  font-size: 11px;
  font-weight: 700;
  margin-top: 1px;
}
.brief-scenarios {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(280px, 1fr));
  gap: 11px;
}
.scen-box {
  padding: 11px 14px;
  border-radius: 12px;
  font-size: 12.5px;
  line-height: 1.55;
}
.scen-box.bull { background: var(--tint-green); border: 1px solid var(--tint-green-border); }
.scen-box.bear { background: var(--tint-red); border: 1px solid var(--tint-red-border); }
.scen-title { font-weight: 600; margin-bottom: 4px; }
.scen-box.bull .scen-title { color: var(--apple-green); }
.scen-box.bear .scen-title { color: var(--apple-red); }
.scen-text { color: var(--text-primary); }
.brief-risk {
  font-size: 12px;
  color: var(--apple-orange);
  background: var(--tint-orange);
  border: 1px solid var(--tint-orange-border);
  padding: 9px 12px;
  border-radius: 10px;
  line-height: 1.5;
}
.brief-history {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
  padding-top: 4px;
}
.hist-lbl { font-size: 11.5px; color: var(--text-tertiary); }
.hist-pill {
  background: var(--bg-subtle);
  color: var(--text-secondary);
  border: 1px solid var(--border-hairline);
  border-radius: 999px;
  padding: 3px 10px;
  font-size: 11px;
  cursor: pointer;
  transition: all 0.14s ease;
}
.hist-pill:hover {
  background: var(--bg-hover);
  color: var(--text-primary);
}
.hist-pill.active {
  background: var(--apple-blue);
  color: #ffffff;
  border-color: transparent;
}
.brief-empty {
  color: var(--text-secondary);
  font-size: 12.5px;
  padding: 12px 4px;
  line-height: 1.6;
}
</style>
